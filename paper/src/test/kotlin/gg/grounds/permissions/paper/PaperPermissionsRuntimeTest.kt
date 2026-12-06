package gg.grounds.permissions.paper

import gg.grounds.permissions.FetchedPermissionSnapshot
import gg.grounds.permissions.InMemoryPermissionSnapshots
import gg.grounds.permissions.PermissionEffect
import gg.grounds.permissions.PermissionGrant
import gg.grounds.permissions.PermissionGrantSource
import gg.grounds.permissions.PermissionScope
import gg.grounds.permissions.PermissionSnapshot
import gg.grounds.permissions.Permissions
import gg.grounds.permissions.catalog.ManifestOrigin
import gg.grounds.permissions.catalog.PermissionManifest
import gg.grounds.permissions.client.ManifestRegistrationScheduler
import gg.grounds.permissions.client.PermissionManifestRegistrationResult
import gg.grounds.permissions.client.PermissionRuntimeClient
import gg.grounds.permissions.client.PermissionSnapshotContext
import gg.grounds.permissions.client.RegistrationDelayScheduler
import gg.grounds.permissions.client.ScheduledRegistration
import gg.grounds.permissions.client.SnapshotFailureReason
import gg.grounds.permissions.client.SnapshotUnavailableException
import java.nio.file.Path
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.time.ZoneOffset
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.slf4j.helpers.NOPLogger

class PaperPermissionsRuntimeTest {
    @org.junit.jupiter.api.io.TempDir lateinit var manifestDirectory: Path

    @Test
    fun `registers loaded and late plugins once and closes discovery on stop`() {
        val platform = RecordingPlatform()
        platform.origins += manifestOrigin("first-plugin")
        val client = Client { snapshot(UUID.randomUUID()) }
        val queue = ManifestQueue()
        val runtime = runtime(platform, environment(), client, manifestQueue = queue)
        runtime.start()
        assertTrue(client.manifestSources.isEmpty())
        queue.drain()
        assertEquals(listOf("first-plugin"), client.manifestSources)
        platform.origins += manifestOrigin("late-plugin")
        requireNotNull(platform.pluginEnabled).invoke()
        queue.drain()
        requireNotNull(platform.pluginEnabled).invoke()
        queue.drain()
        assertEquals(listOf("first-plugin", "late-plugin"), client.manifestSources)
        runtime.stop()
        assertTrue(queue.closed)
        assertTrue(platform.pluginEnabledClose.closed)
    }

    @Test
    fun `startup failure closes manifest scheduler and discovery listener`() {
        val platform = RecordingPlatform()
        val queue = ManifestQueue()
        val runtime =
            runtime(
                platform,
                environment(),
                manifestQueue = queue,
                invalidationStarter = { _, _, _, _, _, _, _ ->
                    error("invalidation startup failed")
                },
            )
        assertThrows(IllegalStateException::class.java) { runtime.start() }
        assertTrue(queue.closed)
        assertTrue(platform.pluginEnabledClose.closed)
        assertNull(platform.permissions)
    }

    @Test
    fun `stop prevents pending manifest requests`() {
        val platform = RecordingPlatform()
        platform.origins += manifestOrigin("first-plugin")
        val client = Client { snapshot(UUID.randomUUID()) }
        val queue = ManifestQueue()
        val runtime = runtime(platform, environment(), client, manifestQueue = queue)
        runtime.start()
        runtime.stop()
        queue.drain()
        assertTrue(client.manifestSources.isEmpty())
    }

    private fun manifestOrigin(source: String): ManifestOrigin {
        val root = manifestDirectory.resolve(source)
        val resource = root.resolve(PermissionManifest.RESOURCE_PATH)
        java.nio.file.Files.createDirectories(resource.parent)
        java.nio.file.Files.writeString(
            resource,
            """{"source":"$source","permissions":[{"key":"$source.use","label":"Use plugin","description":"Allows use.","supportedScopes":["GLOBAL"]}]}""",
        )
        return ManifestOrigin(
            source,
            "1.0.0",
            java.net.URLClassLoader(arrayOf(root.toUri().toURL()), null),
        )
    }

    @Test
    fun `disabled configuration does not install a runtime`() {
        val platform = RecordingPlatform()
        runtime(platform, emptyMap()).start()
        assertNull(platform.permissions)
        assertFalse(platform.validated)
    }

    @Test
    fun `async pre-login succeeds and stores a snapshot`() {
        val id = UUID.randomUUID()
        val expected = snapshot(id)
        val platform = RecordingPlatform()
        val runtime = runtime(platform, environment(), Client { expected })
        runtime.start()
        assertTrue(requireNotNull(platform.preLogin).invoke(id).allowed)
        assertEquals(expected, runtime.snapshotForTest(id))
    }

    @Test
    fun `async pre-login denies unavailable snapshots`() {
        val platform = RecordingPlatform()
        runtime(
                platform,
                environment(),
                Client { throw SnapshotUnavailableException(SnapshotFailureReason.UNAVAILABLE) },
            )
            .start()
        assertFalse(requireNotNull(platform.preLogin).invoke(UUID.randomUUID()).allowed)
    }

    @Test
    fun `login injects only after a successful pre-login snapshot`() {
        val id = UUID.randomUUID()
        val platform = RecordingPlatform()
        val runtime =
            runtime(
                platform,
                environment(),
                Client { snapshot(id, allowPatterns = listOf(grant("*"))) },
            )
        runtime.start()
        val player = TestPermissionPlayer(id)
        assertFalse(requireNotNull(platform.login).invoke(player).allowed)
        assertTrue(requireNotNull(platform.preLogin).invoke(id).allowed)
        assertTrue(requireNotNull(platform.login).invoke(player).allowed)
        assertEquals(listOf(player), platform.injected)
    }

    @Test
    fun `login denies when injection fails`() {
        val id = UUID.randomUUID()
        val platform =
            RecordingPlatform(injectionFailure = IllegalStateException("inaccessible perm field"))
        val runtime = runtime(platform, environment(), Client { snapshot(id) })
        runtime.start()
        requireNotNull(platform.preLogin).invoke(id)
        assertFalse(requireNotNull(platform.login).invoke(TestPermissionPlayer(id)).allowed)
        assertTrue(platform.injected.isEmpty())
    }

    @Test
    fun `runtime publishes common permissions service`() {
        val platform = RecordingPlatform()
        runtime(platform, environment()).start()
        assertNotNull(platform.permissions)
        assertTrue(platform.validated)
    }

    @Test
    fun `snapshot refresh updates commands without reinjecting`() {
        val id = UUID.randomUUID()
        val old = snapshot(id, refreshAfter = NOW.minusSeconds(1))
        val fresh = snapshot(id, 2, allowPatterns = listOf(grant("*")))
        var calls = 0
        val platform = RecordingPlatform(setOf(id))
        val runtime = runtime(platform, environment(), Client { if (calls++ == 0) old else fresh })
        runtime.start()
        val player = TestPermissionPlayer(id)
        requireNotNull(platform.preLogin).invoke(id)
        requireNotNull(platform.login).invoke(player)
        requireNotNull(platform.refresh).invoke()
        assertEquals(fresh, runtime.snapshotForTest(id))
        assertEquals(listOf(player), platform.injected)
        assertEquals(listOf(id), platform.refreshed)
    }

    @Test
    fun `first four command update failures preserve all twelve published snapshots and fallbacks`() {
        val players = (1L..12L).map { TestPermissionPlayer(UUID(0, it)) }
        val count = AtomicInteger()
        val accepted = ConcurrentHashMap.newKeySet<UUID>()
        val platform = RecordingPlatform(players.map { it.playerId }.toSet())
        platform.commandUpdate = {
            if (count.incrementAndGet() <= 4) error("test command update failed")
        }
        var refreshing = false
        val client = Client { id ->
            if (refreshing) snapshot(id, 2) else snapshot(id, refreshAfter = NOW)
        }
        client.accepted = { accepted.add(it) }
        val runtime = runtime(platform, environment(), client)
        runtime.start()
        players.forEach {
            requireNotNull(platform.preLogin)(it.playerId)
            requireNotNull(platform.login)(it)
        }
        refreshing = true
        try {
            requireNotNull(platform.refresh).invoke()
            assertEquals(12, count.get())
            assertEquals(players.map { it.playerId }.toSet(), accepted)
            assertTrue(players.all { runtime.snapshotForTest(it.playerId)?.policyVersion == 2L })
        } finally {
            runtime.stop()
        }
    }

    @Test
    fun `held refresh cannot update replacement session while healthy player receives commands`() {
        val held = TestPermissionPlayer(UUID(0, 1))
        val healthy = TestPermissionPlayer(UUID(0, 2))
        val waiting = CountDownLatch(1)
        val release = CountDownLatch(1)
        val queued = LinkedBlockingQueue<() -> Unit>()
        val platform = RecordingPlatform(setOf(held.playerId, healthy.playerId))
        var refreshing = false
        val runtime =
            runtime(
                platform,
                environment(),
                Client { id ->
                    if (!refreshing) snapshot(id, refreshAfter = NOW)
                    else {
                        if (id == held.playerId) {
                            waiting.countDown()
                            release.await()
                        }
                        snapshot(id, 2)
                    }
                },
            )
        runtime.start()
        listOf(held, healthy).forEach {
            requireNotNull(platform.preLogin)(it.playerId)
            requireNotNull(platform.login)(it)
        }
        refreshing = true
        platform.owner = { queued.add(it) }
        val runner = Thread.startVirtualThread(requireNotNull(platform.refresh))
        try {
            assertTrue(waiting.await(2, TimeUnit.SECONDS))
            requireNotNull(queued.poll(2, TimeUnit.SECONDS)).invoke()
            assertEquals(2L, runtime.snapshotForTest(healthy.playerId)?.policyVersion)
            assertEquals(listOf(healthy.playerId), platform.refreshed)
            release.countDown()
            val oldCallback = requireNotNull(queued.poll(2, TimeUnit.SECONDS))
            val replacement = TestPermissionPlayer(held.playerId)
            requireNotNull(platform.login)(replacement)
            oldCallback()
            runner.join(2000)
            assertFalse(runner.isAlive)
            assertEquals(1L, runtime.snapshotForTest(held.playerId)?.policyVersion)
            assertEquals(listOf(healthy.playerId), platform.refreshed)
        } finally {
            release.countDown()
            platform.owner = { it() }
            runtime.stop()
        }
    }

    @Test
    fun `successful invalidation refreshes commands without reinjecting`() {
        val id = UUID.randomUUID()
        val platform = RecordingPlatform(setOf(id))
        var callback: ((UUID) -> Unit)? = null
        var snapshots: InMemoryPermissionSnapshots? = null
        val runtime =
            runtime(platform, environment(true), Client { snapshot(id) }) {
                _,
                store,
                _,
                _,
                _,
                _,
                refreshed ->
                snapshots = store
                callback = refreshed
                Closeable()
            }
        runtime.start()
        val player = TestPermissionPlayer(id)
        requireNotNull(platform.preLogin).invoke(id)
        requireNotNull(platform.login).invoke(player)
        snapshots!!.put(snapshot(id, 2, allowPatterns = listOf(grant("*"))))
        callback!!.invoke(id)
        assertEquals(listOf(player), platform.injected)
        assertEquals(listOf(id), platform.refreshed)
    }

    @Test
    fun `replacement closes the previous NATS invalidation lifecycle`() {
        val platform = RecordingPlatform()
        val handles = mutableListOf<Closeable>()
        val runtime =
            runtime(
                platform,
                environment(true),
                invalidationStarter = { _, _, _, _, _, _, _ -> Closeable().also(handles::add) },
            )
        runtime.start()
        runtime.start()
        assertTrue(handles.first().closed)
        runtime.stop()
        assertTrue(handles.last().closed)
    }

    @Test
    fun `quit retires player before removing its snapshot`() {
        val id = UUID.randomUUID()
        val player = TestPermissionPlayer(id)
        val platform = RecordingPlatform()
        val runtime = runtime(platform, environment(), Client { snapshot(id) })
        runtime.start()
        requireNotNull(platform.preLogin).invoke(id)
        requireNotNull(platform.login).invoke(player)
        requireNotNull(platform.quit).invoke(player)
        assertEquals(listOf(player), platform.retired)
        assertNotNull(platform.snapshotDuringRetirement)
        assertNull(runtime.snapshotForTest(id))
    }

    @Test
    fun `delayed quit retires an old session while preserving a reconnected session`() {
        val id = UUID.randomUUID()
        val oldSession = TestPermissionPlayer(id)
        val newSession = TestPermissionPlayer(id)
        val platform = RecordingPlatform()
        val runtime = runtime(platform, environment(), Client { snapshot(id) })
        runtime.start()
        requireNotNull(platform.preLogin).invoke(id)
        requireNotNull(platform.login).invoke(oldSession)
        requireNotNull(platform.preLogin).invoke(id)
        requireNotNull(platform.login).invoke(newSession)

        requireNotNull(platform.quit).invoke(oldSession)

        assertEquals(listOf(oldSession, newSession), platform.injected)
        assertEquals(listOf(oldSession), platform.retired)
        assertNotNull(runtime.snapshotForTest(id))
    }

    @Test
    fun `startup injects an online player fail-closed when its snapshot is unavailable`() {
        val id = UUID.randomUUID()
        val player = TestPermissionPlayer(id)
        val platform = RecordingPlatform(onlinePlayers = setOf(player))
        val runtime =
            runtime(
                platform,
                environment(),
                Client { throw SnapshotUnavailableException(SnapshotFailureReason.UNAVAILABLE) },
            )

        runtime.start()

        assertEquals(listOf(player), platform.injected)
        assertNull(runtime.snapshotForTest(id))
        assertFalse(requireNotNull(platform.permissions).hasPermission(id, "grounds.anything"))
    }

    @Test
    fun `restart reinjects an online player with a valid snapshot`() {
        val id = UUID.randomUUID()
        val player = TestPermissionPlayer(id)
        val onlinePlayers = mutableSetOf<PaperPermissionPlayer>()
        val platform = RecordingPlatform(onlinePlayers = onlinePlayers)
        val runtime = runtime(platform, environment(), Client { snapshot(id) })
        runtime.start()
        requireNotNull(platform.preLogin).invoke(id)
        requireNotNull(platform.login).invoke(player)
        onlinePlayers += player

        runtime.start()

        assertEquals(listOf(player, player), platform.injected)
        assertTrue(platform.restoredAll)
    }

    @Test
    fun `login rollback retires and clears a later disallowed session`() {
        val id = UUID.randomUUID()
        val player = TestPermissionPlayer(id)
        val platform = RecordingPlatform()
        val runtime = runtime(platform, environment(), Client { snapshot(id) })
        runtime.start()
        requireNotNull(platform.preLogin).invoke(id)
        requireNotNull(platform.login).invoke(player)

        requireNotNull(platform.loginRollback).invoke(player)

        assertEquals(listOf(player), platform.retired)
        assertNull(runtime.snapshotForTest(id))
        requireNotNull(platform.preLogin).invoke(id)
        assertTrue(requireNotNull(platform.login).invoke(TestPermissionPlayer(id)).allowed)
    }

    @Test
    fun `shutdown restores all permissions and closes platform hooks`() {
        val platform = RecordingPlatform()
        val runtime = runtime(platform, environment())
        runtime.start()
        runtime.stop()
        assertTrue(
            platform.pre.closed &&
                platform.loginClose.closed &&
                platform.quitClose.closed &&
                platform.refreshClose.closed &&
                platform.restoredAll &&
                platform.unpublished
        )
    }

    @Test
    fun `shutdown unpublishes even when restoration fails`() {
        val platform = RecordingPlatform(restoreFailure = IllegalStateException("foreign provider"))
        val runtime = runtime(platform, environment())
        runtime.start()

        runtime.stop()

        assertTrue(platform.unpublished)
        assertTrue(platform.restoredAll)
    }

    private fun runtime(
        platform: RecordingPlatform,
        environment: Map<String, String>,
        client: Client = Client { snapshot(UUID.randomUUID()) },
        manifestQueue: ManifestQueue? = null,
        invalidationStarter:
            (
                gg.grounds.permissions.invalidation.PermissionSnapshotInvalidationConfig?,
                InMemoryPermissionSnapshots,
                PermissionRuntimeClient,
                PermissionSnapshotContext,
                (UUID) -> Boolean,
                org.slf4j.Logger,
                (UUID) -> Unit,
            ) -> AutoCloseable? =
            { _, _, _, _, _, _, _ ->
                null
            },
    ) =
        PaperPermissionsRuntime(
            { environment },
            PaperPermissionRuntimeClientFactory { _, _ -> client },
            PaperPermissionInvalidationStarter(invalidationStarter),
            platform,
            NOPLogger.NOP_LOGGER,
            Clock.fixed(NOW, ZoneOffset.UTC),
            manifestSchedulerFactory = { runtimeClient ->
                if (manifestQueue == null) ManifestRegistrationScheduler(runtimeClient)
                else ManifestRegistrationScheduler(runtimeClient, manifestQueue)
            },
        )

    private fun environment(nats: Boolean = false) = buildMap {
        put("PERMISSIONS_SERVICE_URL", "http://permissions:8080")
        put("PERMISSIONS_TOKEN_FILE", "/var/run/token")
        if (nats) put("NATS_URL", "nats://nats:4222")
    }

    private fun snapshot(
        playerId: UUID,
        version: Long = 1,
        refreshAfter: Instant = NOW.plusSeconds(300),
        allowPatterns: List<PermissionGrant> = emptyList(),
    ) =
        PermissionSnapshot(
            playerId,
            version,
            NOW.minusSeconds(30),
            refreshAfter,
            NOW.plusSeconds(3600),
            allowPatterns,
            emptyList(),
            emptySet(),
            emptyList(),
        )

    private fun grant(pattern: String) =
        PermissionGrant(
            PermissionEffect.ALLOW,
            pattern,
            PermissionScope.global(),
            PermissionGrantSource.ROLE,
        )

    private companion object {
        val NOW: Instant = Instant.parse("2026-08-23T12:00:00Z")
    }
}

private class TestPermissionPlayer(override val playerId: UUID) : PaperPermissionPlayer {
    override val session: Any = this
}

private class RecordingPlatform(
    private val players: Set<UUID> = emptySet(),
    private val injectionFailure: RuntimeException? = null,
    private val onlinePlayers: Set<PaperPermissionPlayer> = emptySet(),
    private val restoreFailure: RuntimeException? = null,
) : PaperPermissionPlatform {
    val origins = mutableListOf<ManifestOrigin>()
    var pluginEnabled: (() -> Unit)? = null
    val pluginEnabledClose = Closeable()

    override fun permissionManifestOrigins(): List<ManifestOrigin> = origins.toList()

    override fun registerPluginEnabled(handler: () -> Unit): AutoCloseable =
        pluginEnabledClose.also { pluginEnabled = handler }

    var preLogin: ((UUID) -> PermissionLoginResult)? = null
    var login: ((PaperPermissionPlayer) -> PermissionLoginResult)? = null
    var loginRollback: ((PaperPermissionPlayer) -> Unit)? = null
    var quit: ((PaperPermissionPlayer) -> Unit)? = null
    var refresh: (() -> Unit)? = null
    var permissions: Permissions? = null
    var unpublished = false
    var validated = false
    val injected = mutableListOf<PaperPermissionPlayer>()
    val refreshed = mutableListOf<UUID>()
    val retired = mutableListOf<PaperPermissionPlayer>()
    var snapshotDuringRetirement: PermissionSnapshot? = null
    var restoredAll = false
    val pre = Closeable()
    val loginClose = Closeable()
    val quitClose = Closeable()
    val refreshClose = Closeable()

    override fun onlinePlayerIds() = players

    override fun onlinePlayers() = onlinePlayers

    override fun validateInjection() {
        validated = true
    }

    override fun registerPreLogin(handler: (UUID) -> PermissionLoginResult) =
        pre.also { preLogin = handler }

    override fun registerPlayerLogin(handler: (PaperPermissionPlayer) -> PermissionLoginResult) =
        loginClose.also { login = handler }

    override fun registerPlayerLoginRollback(handler: (PaperPermissionPlayer) -> Unit) =
        loginClose.also { loginRollback = handler }

    override fun registerQuit(handler: (PaperPermissionPlayer) -> Unit) =
        quitClose.also { quit = handler }

    override fun scheduleRefresh(intervalSeconds: Long, task: () -> Unit) =
        refreshClose.also { refresh = task }

    override fun publish(permissions: Permissions) {
        this.permissions = permissions
    }

    override fun unpublish() {
        unpublished = true
        permissions = null
    }

    override fun injectPermissions(player: PaperPermissionPlayer, permissions: Permissions) {
        injectionFailure?.let { throw it }
        injected += player
    }

    override fun isCurrent(player: PaperPermissionPlayer) =
        injected.lastOrNull { it.playerId == player.playerId } === player

    var commandUpdate: (UUID) -> Unit = { refreshed += it }

    override fun refreshPermissions(player: PaperPermissionPlayer) {
        commandUpdate(player.playerId)
    }

    override fun retirePermissions(player: PaperPermissionPlayer) {
        retired += player
        snapshotDuringRetirement = permissions?.snapshot(player.playerId)
    }

    override fun restoreAllPermissions() {
        restoredAll = true
        restoreFailure?.let { throw it }
    }

    var owner: ((() -> Unit) -> Unit) = { it() }

    override fun runOnServerThread(task: () -> Unit) = owner(task)
}

private class Closeable : AutoCloseable {
    var closed = false

    override fun close() {
        closed = true
    }
}

private class Client(private val fetch: (UUID) -> PermissionSnapshot) : PermissionRuntimeClient {
    var accepted: (UUID) -> Unit = {}

    override fun fetchForRefresh(playerId: UUID, context: PermissionSnapshotContext) =
        FetchedPermissionSnapshot(fetch(playerId)) { accepted(playerId) }

    val manifestSources = mutableListOf<String>()

    override fun fetchSnapshot(playerId: UUID, context: PermissionSnapshotContext) = fetch(playerId)

    override fun registerManifest(
        manifest: PermissionManifest,
        sourceVersion: String,
        context: PermissionSnapshotContext,
    ): PermissionManifestRegistrationResult {
        manifestSources += manifest.source
        return PermissionManifestRegistrationResult.Accepted
    }
}

private class ManifestQueue : RegistrationDelayScheduler {
    private val tasks = ArrayDeque<() -> Unit>()
    var closed = false

    override fun schedule(delay: Duration, task: () -> Unit): ScheduledRegistration {
        tasks.add(task)
        return ScheduledRegistration { tasks.remove(task) }
    }

    fun drain() {
        while (tasks.isNotEmpty()) tasks.removeFirst().invoke()
    }

    override fun close() {
        closed = true
        tasks.clear()
    }
}
