package gg.grounds.permissions.minestom

import gg.grounds.modules.ServiceRegistry
import gg.grounds.modules.qualifiedServiceKey
import gg.grounds.permissions.InMemoryPermissionSnapshots
import gg.grounds.permissions.PermissionRefreshSession
import gg.grounds.permissions.PermissionSnapshot
import gg.grounds.permissions.catalog.PermissionManifest
import gg.grounds.permissions.client.PermissionManifestRegistrationResult
import gg.grounds.permissions.client.PermissionRuntimeClient
import gg.grounds.permissions.client.PermissionSnapshotContext
import gg.grounds.permissions.invalidation.PermissionSnapshotInvalidationConfig
import gg.grounds.runtime.GroundsServerContext
import gg.grounds.runtime.PlayerPrefetch
import gg.grounds.runtime.ServerType
import java.net.InetSocketAddress
import java.net.SocketAddress
import java.time.Instant
import java.util.UUID
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import net.minestom.server.MinecraftServer
import net.minestom.server.entity.Player
import net.minestom.server.event.Event
import net.minestom.server.event.EventNode
import net.minestom.server.network.ConnectionManager
import net.minestom.server.network.ConnectionState
import net.minestom.server.network.packet.server.SendablePacket
import net.minestom.server.network.player.GameProfile
import net.minestom.server.network.player.PlayerConnection
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertSame
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.mockito.kotlin.any
import org.mockito.kotlin.doAnswer
import org.mockito.kotlin.doReturn
import org.mockito.kotlin.eq
import org.mockito.kotlin.mock
import org.mockito.kotlin.never
import org.mockito.kotlin.verify
import org.mockito.kotlin.whenever

class GroundsPermissionsModuleLifecycleTest {
    @Test
    fun `keeps the public no-argument module constructor`() {
        assertNotNull(GroundsPermissionsModule::class.java.getConstructor())
    }

    @Test
    fun `install composes the runtime and passes its real dependencies to invalidations`() {
        val captures = mutableListOf<MinestomInvalidationCapture>()
        val handle = MinestomLifecycleHandle()
        val fixture = fixture { config, snapshots, client, context, logger, _ ->
            captures += MinestomInvalidationCapture(config, snapshots, client, context, logger)
            handle
        }

        fixture.module.install(fixture.context)

        val capture = captures.single()
        assertEquals("nats://nats.nats.svc.cluster.local:4222", capture.config?.natsUrl)
        assertTrue(capture.snapshots.all().isEmpty())
        assertSame(fixture.client, capture.client)
        assertEquals("lobby", capture.context.serverType)
        assertEquals("lobby-1", capture.context.serverId)
        assertNotNull(capture.logger)

        fixture.module.stop()
        assertTrue(handle.closed)
    }

    @Test
    fun `install registers the snapshot prefetch for pushed match rosters`() {
        val fixture = fixture { _, _, _, _, _, _ -> null }

        fixture.module.install(fixture.context)

        verify(fixture.services)
            .register(
                eq(qualifiedServiceKey<PlayerPrefetch>(GroundsPermissionsModule.MODULE_ID)),
                any<PlayerPrefetch>(),
            )
        fixture.module.stop()
    }

    @Test
    fun `reinstall closes the previous invalidation handle before creating the next`() {
        val events = mutableListOf<String>()
        var installation = 0
        val fixture = fixture { _, _, _, _, _, _ ->
            installation++
            val current = installation
            events += "create-$current"
            MinestomLifecycleHandle { events += "close-$current" }
        }

        fixture.module.install(fixture.context)
        fixture.module.install(fixture.context)
        fixture.module.stop()
        fixture.module.stop()

        assertEquals(listOf("create-1", "close-1", "create-2", "close-2"), events)
    }

    @Test
    fun `stop during composition closes the invalidation handle returned after stop`() {
        val starterEntered = CountDownLatch(1)
        val releaseStarter = CountDownLatch(1)
        val handle = MinestomLifecycleHandle()
        val fixture = fixture { _, _, _, _, _, _ ->
            starterEntered.countDown()
            check(releaseStarter.await(5, TimeUnit.SECONDS))
            handle
        }

        Executors.newVirtualThreadPerTaskExecutor().use { executor ->
            val installation = executor.submit { fixture.module.install(fixture.context) }
            assertTrue(starterEntered.await(5, TimeUnit.SECONDS))

            fixture.module.stop()
            releaseStarter.countDown()
            installation.get(5, TimeUnit.SECONDS)
        }

        assertTrue(handle.closed)
    }

    @Test
    fun `failure in later manifest setup never starts invalidation resources`() {
        var starterCalls = 0
        val fixture = fixture { _, _, _, _, _, _ ->
            starterCalls++
            MinestomLifecycleHandle()
        }
        whenever(fixture.context.activeModuleProviders).thenThrow(IllegalStateException("failed"))

        assertThrows(IllegalStateException::class.java) { fixture.module.install(fixture.context) }
        assertEquals(0, starterCalls)

        fixture.module.stop()
    }

    @Test
    fun `periodic refresh publishes healthy player and rejects disconnected session while fetch is held`() {
        val held = UUID(0, 1)
        val healthy = UUID(0, 2)
        val current = AtomicBoolean(true)
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val fetched = CountDownLatch(1)
        val published = CountDownLatch(1)
        lateinit var store: InMemoryPermissionSnapshots
        val fixture = fixture { _, snapshots, _, _, _, _ ->
            store = snapshots
            null
        }
        fixture.intervalSeconds = 1
        fixture.runtimePlatform.sessions =
            listOf(
                PermissionRefreshSession(
                    held,
                    {
                        fetched.countDown()
                        current.get()
                    },
                ),
                PermissionRefreshSession(healthy, { true }, published::countDown),
            )
        fixture.client.fetch = { id ->
            if (id == held) {
                entered.countDown()
                release.await()
            }
            val now = Instant.now()
            PermissionSnapshot(
                id,
                2,
                now,
                now.plusSeconds(60),
                now.plusSeconds(120),
                emptyList(),
                emptyList(),
                emptySet(),
                emptyList(),
            )
        }
        fixture.module.install(fixture.context)
        try {
            assertTrue(entered.await(3, TimeUnit.SECONDS))
            assertTrue(published.await(2, TimeUnit.SECONDS))
            assertEquals(2L, store.get(healthy)?.policyVersion)
            current.set(false)
            release.countDown()
            assertTrue(fetched.await(2, TimeUnit.SECONDS))
            assertNull(store.get(held))
        } finally {
            release.countDown()
            fixture.module.stop()
        }
    }

    @Test
    fun `session adapter checks connection identity and both protocol directions`() {
        if (MinecraftServer.process() == null) MinecraftServer.init()
        val manager = mock<ConnectionManager>()
        val player = mock<Player>()
        val connection = mock<PlayerConnection>()
        val id = UUID.randomUUID()
        whenever(manager.onlinePlayers).thenReturn(setOf(player))
        whenever(player.uuid).thenReturn(id)
        whenever(player.playerConnection).thenReturn(connection)
        whenever(manager.getPlayer(connection)).thenReturn(player)
        whenever(connection.isOnline).thenReturn(true)
        whenever(connection.clientState).thenReturn(ConnectionState.PLAY)
        whenever(connection.serverState).thenReturn(ConnectionState.PLAY)
        val session = onlinePermissionSessions(manager).single()
        assertTrue(session.isCurrent())
        verify(manager).getPlayer(connection)
        verify(manager, never()).getOnlinePlayerByUuid(id)
        whenever(connection.clientState).thenReturn(ConnectionState.CONFIGURATION)
        assertFalse(session.isCurrent())
        whenever(connection.clientState).thenReturn(ConnectionState.PLAY)
        whenever(connection.serverState).thenReturn(ConnectionState.CONFIGURATION)
        assertFalse(session.isCurrent())
        whenever(connection.serverState).thenReturn(ConnectionState.PLAY)
        whenever(manager.getPlayer(connection)).thenReturn(null)
        assertFalse(session.isCurrent())
        verify(manager).onlinePlayers
    }

    @Test
    fun `real manager revokes PLAY membership before remove or protocol state changes`() {
        if (MinecraftServer.process() == null) MinecraftServer.init()
        val manager = ConnectionManager()
        val id = UUID.randomUUID()

        fun join(): Player {
            val connection =
                object : PlayerConnection() {
                    override fun sendPacket(packet: SendablePacket) {}

                    override fun getRemoteAddress(): SocketAddress = InetSocketAddress(0)
                }
            connection.clientState = ConnectionState.PLAY
            connection.serverState = ConnectionState.PLAY
            val player = mock<Player>()
            whenever(player.uuid).thenReturn(id)
            whenever(player.playerConnection).thenReturn(connection)
            whenever(player.isOnline).thenReturn(true)
            whenever(player.UNSAFE_init()).thenReturn(CompletableFuture.completedFuture(null))
            manager.setPlayerProvider { _, _ -> player }
            Executors.newVirtualThreadPerTaskExecutor().use { login ->
                login
                    .submit<Player> { manager.createPlayer(connection, GameProfile(id, "fixture")) }
                    .get(2, TimeUnit.SECONDS)
            }
            manager.transitionConfigToPlay(player)
            manager.updateWaitingPlayers()
            return player
        }

        val player = join()
        val original = onlinePermissionSessions(manager).single()
        assertTrue(original.isCurrent())
        var checkedRemoval = false
        doAnswer {
                assertFalse(player in manager.onlinePlayers)
                assertTrue(player in manager.configPlayers)
                assertSame(player, manager.getPlayer(player.playerConnection))
                assertEquals(ConnectionState.PLAY, player.playerConnection.clientState)
                assertEquals(ConnectionState.PLAY, player.playerConnection.serverState)
                assertFalse(
                    original.isCurrent(),
                    "player already left the authoritative PLAY roster",
                )
                checkedRemoval = true
                null
            }
            .whenever(player)
            .remove(false)
        manager.transitionPlayToConfig(player)
        manager.updateWaitingPlayers()
        assertTrue(checkedRemoval)
        assertTrue(onlinePermissionSessions(manager).isEmpty())

        manager.transitionConfigToPlay(player)
        manager.updateWaitingPlayers()
        assertTrue(onlinePermissionSessions(manager).single().isCurrent())
        val previous = onlinePermissionSessions(manager).single()
        manager.removePlayer(player.playerConnection)
        val replacement = join()
        assertEquals(player.uuid, replacement.uuid)
        assertFalse(previous.isCurrent())
        assertTrue(onlinePermissionSessions(manager).single().isCurrent())
    }

    private fun fixture(
        starter:
            (
                PermissionSnapshotInvalidationConfig?,
                InMemoryPermissionSnapshots,
                PermissionRuntimeClient,
                PermissionSnapshotContext,
                org.slf4j.Logger,
                (UUID) -> Unit,
            ) -> AutoCloseable?
    ): MinestomCompositionFixture = MinestomCompositionFixture(starter)
}

private class MinestomCompositionFixture(
    starter:
        (
            PermissionSnapshotInvalidationConfig?,
            InMemoryPermissionSnapshots,
            PermissionRuntimeClient,
            PermissionSnapshotContext,
            org.slf4j.Logger,
            (UUID) -> Unit,
        ) -> AutoCloseable?
) {
    var intervalSeconds = 3600
    val client = MinestomCompositionClient()
    val runtimePlatform = RecordingMinestomRuntimePlatform()
    val services: ServiceRegistry = mock()
    val context: GroundsServerContext = mock {
        on { serverType } doReturn ServerType.LOBBY
        on { services } doReturn services
        on { activeModuleProviders } doReturn emptyList()
        on { eventNode(any()) } doReturn EventNode.all("permissions-test")
    }
    val module =
        GroundsPermissionsModule(
            environmentProvider = { configuredEnvironment() },
            runtimeClientFactory = MinestomPermissionRuntimeClientFactory { _, _ -> client },
            snapshotInvalidationStarter = MinestomPermissionSnapshotInvalidationStarter(starter),
            runtimePlatform = runtimePlatform,
        )

    private fun configuredEnvironment(): Map<String, String> =
        mapOf(
            "PERMISSIONS_SERVICE_URL" to "http://service-permissions-runtime:8080",
            "PERMISSIONS_TOKEN_FILE" to "/var/run/secrets/grounds/permissions-token",
            "GROUNDS_PERMISSION_SERVER_TYPE" to "lobby",
            "GROUNDS_PERMISSION_SERVER_ID" to "lobby-1",
            "PERMISSIONS_REFRESH_INTERVAL_SECONDS" to intervalSeconds.toString(),
            "NATS_URL" to "nats://nats.nats.svc.cluster.local:4222",
        )
}

private data class MinestomInvalidationCapture(
    val config: PermissionSnapshotInvalidationConfig?,
    val snapshots: InMemoryPermissionSnapshots,
    val client: PermissionRuntimeClient,
    val context: PermissionSnapshotContext,
    val logger: org.slf4j.Logger,
)

private class MinestomCompositionClient : PermissionRuntimeClient {
    var fetch: (UUID) -> PermissionSnapshot = { error("Unexpected snapshot fetch") }

    override fun fetchSnapshot(
        playerId: UUID,
        context: PermissionSnapshotContext,
    ): PermissionSnapshot = fetch(playerId)

    override fun registerManifest(
        manifest: PermissionManifest,
        sourceVersion: String,
        context: PermissionSnapshotContext,
    ): PermissionManifestRegistrationResult = PermissionManifestRegistrationResult.Accepted
}

private class RecordingMinestomRuntimePlatform : MinestomPermissionRuntimePlatform {
    val eventNodes = mutableSetOf<EventNode<Event>>()

    var sessions = emptyList<PermissionRefreshSession>()

    override fun onlineSessions() = sessions

    override fun onlinePlayerIds(): Set<UUID> = emptySet()

    override fun addEventNode(node: EventNode<Event>) {
        eventNodes += node
    }

    override fun removeEventNode(node: EventNode<Event>) {
        eventNodes -= node
    }
}

private class MinestomLifecycleHandle(private val onClose: () -> Unit = {}) : AutoCloseable {
    var closed = false

    override fun close() {
        check(!closed)
        closed = true
        onClose()
    }
}
