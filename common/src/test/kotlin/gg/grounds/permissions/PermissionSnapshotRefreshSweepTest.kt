package gg.grounds.permissions

import java.time.Clock
import java.time.Instant
import java.time.ZoneOffset
import java.util.UUID
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.CountDownLatch
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertSame
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class PermissionSnapshotRefreshSweepTest {
    private val now = Instant.parse("2026-06-28T12:00:00Z")
    private val clock = Clock.fixed(now, ZoneOffset.UTC)
    private val playerId = UUID.fromString("f39f6265-f481-4c90-8dd8-4d334b82f937")

    @Test
    fun refetchesSnapshotPastRefreshAfterForOnlinePlayer() {
        val stale = snapshot(refreshAfter = now.minusSeconds(1))
        val refreshed = snapshot(policyVersion = 2)
        val snapshots = InMemoryPermissionSnapshots(mapOf(playerId to stale))
        val sweep = sweep(snapshots, online = setOf(playerId), fetch = { refreshed })

        sweep.run()

        assertEquals(refreshed, snapshots.get(playerId))
    }

    @Test
    fun fetchesSnapshotForOnlinePlayerWithNoExistingSnapshot() {
        val fetched = snapshot()
        val snapshots = InMemoryPermissionSnapshots()
        val sweep = sweep(snapshots, online = setOf(playerId), fetch = { fetched })

        sweep.run()

        assertEquals(fetched, snapshots.get(playerId))
    }

    @Test
    fun leavesSnapshotBeforeRefreshAfterUntouched() {
        val fresh = snapshot(refreshAfter = now.plusSeconds(60))
        val snapshots = InMemoryPermissionSnapshots(mapOf(playerId to fresh))
        val sweep = sweep(snapshots, online = setOf(playerId), fetch = { fail() })

        sweep.run()

        assertEquals(fresh, snapshots.get(playerId))
    }

    @Test
    fun keepsExistingSnapshotWhenFetchFailsForOnlinePlayer() {
        val stale = snapshot(refreshAfter = now.minusSeconds(1))
        val snapshots = InMemoryPermissionSnapshots(mapOf(playerId to stale))
        val sweep = sweep(snapshots, online = setOf(playerId), fetch = { null })

        sweep.run()

        assertEquals(stale, snapshots.get(playerId))
    }

    @Test
    fun keepsOfflinePlayerWithUnexpiredSnapshot() {
        val stillValid = snapshot(expiresAt = now.plusSeconds(60))
        val snapshots = InMemoryPermissionSnapshots(mapOf(playerId to stillValid))
        val sweep = sweep(snapshots, online = emptySet(), fetch = { fail() })

        sweep.run()

        assertEquals(stillValid, snapshots.get(playerId))
    }

    @Test
    fun dropsOfflinePlayerWithExpiredSnapshot() {
        val expired = snapshot(expiresAt = now.minusSeconds(1))
        val snapshots = InMemoryPermissionSnapshots(mapOf(playerId to expired))
        val sweep = sweep(snapshots, online = emptySet(), fetch = { fail() })

        sweep.run()

        assertNull(snapshots.get(playerId))
    }

    @Test
    fun keepsSnapshotWrittenByALoginThatRacedTheSweep() {
        val latecomer = UUID.fromString("b1a2c3d4-e5f6-4a7b-8c9d-0e1f2a3b4c5d")
        val stale = snapshot(refreshAfter = now.minusSeconds(1))
        val snapshots = InMemoryPermissionSnapshots(mapOf(playerId to stale))
        val sweep =
            sweep(
                snapshots,
                online = setOf(playerId),
                fetch = {
                    // The login lands mid-sweep: after the sweep sampled the online players and the
                    // current map, but before it writes its result back.
                    snapshots.put(snapshot(playerId = latecomer))
                    snapshot(policyVersion = 2)
                },
            )

        sweep.run()

        assertNotNull(snapshots.get(latecomer))
    }

    @Test
    fun healthyPlayerIsPublishedWhileAnEarlierFetchIsHeld() {
        val other = UUID.randomUUID()
        val snapshots = InMemoryPermissionSnapshots()
        val held = CountDownLatch(1)
        val released = CountDownLatch(1)
        val published = CountDownLatch(1)
        val sweep =
            PermissionSnapshotRefreshSweep(
                snapshots,
                { linkedSetOf(playerId, other) },
                { id ->
                    if (id == playerId) {
                        held.countDown()
                        released.await()
                    }
                    snapshot(playerId = id)
                },
                clock,
                { if (it == other) published.countDown() },
            )
        val runner = Thread.startVirtualThread(sweep::run)
        try {
            assertTrue(held.await(2, TimeUnit.SECONDS))
            assertTrue(
                published.await(1, TimeUnit.SECONDS),
                "healthy player waited for the held fetch",
            )
            assertEquals(snapshot(playerId = other), snapshots.get(other))
        } finally {
            released.countDown()
            runner.join()
        }
    }

    @Test
    fun replacingOneSnapshotReusesUnchangedGrantsAndSnapshotIdentity() {
        val ids = (1L..1024).map { UUID(0, it) }
        val path = mutableListOf("staff")
        val grant =
            PermissionGrant(
                PermissionEffect.ALLOW,
                "chat.send",
                PermissionScope.global(),
                PermissionGrantSource.ROLE,
                origin =
                    PermissionGrantOrigin(
                        PermissionGrantOriginKind.DIRECT_ROLE,
                        inheritedPath = path,
                    ),
            )
        val originals =
            ids.associateWith { snapshot(playerId = it).copy(allowPatterns = listOf(grant)) }
        val snapshots = InMemoryPermissionSnapshots(originals)
        val before = snapshots.all()
        path.clear()
        snapshots.put(snapshot(playerId = ids.first(), policyVersion = 2))
        for (id in ids.drop(1)) {
            assertSame(before[id], snapshots.get(id))
            assertEquals(
                listOf("staff"),
                snapshots.get(id)!!.allowPatterns.single().origin!!.inheritedPath,
            )
        }
        assertEquals(1L, before[ids.first()]!!.policyVersion)
    }

    @Test
    fun racingInvalidationKeepsItsSnapshotForTheSamePlayer() {
        val latest = snapshot(policyVersion = 3)
        val snapshots = InMemoryPermissionSnapshots()
        sweep(snapshots, setOf(playerId)) {
                snapshots.put(latest)
                snapshot(policyVersion = 2)
            }
            .run()
        assertEquals(latest, snapshots.get(playerId))
    }

    @Test
    fun fourWorkersVisitEveryDueConnectionOncePerSweepEvenWhenEveryFetchFails() {
        val ids = (1L..128).map { UUID(0, it) }
        val snapshots =
            InMemoryPermissionSnapshots(
                ids.associateWith {
                    snapshot(
                        playerId = it,
                        refreshAfter = now,
                        expiresAt = now.plusSeconds(it.leastSignificantBits),
                    )
                }
            )
        val started = ConcurrentLinkedQueue<UUID>()
        val firstFour = CountDownLatch(4)
        val release = CountDownLatch(1)
        val active = AtomicInteger()
        val peak = AtomicInteger()
        val sweep =
            sweep(snapshots, ids.reversed().toSet()) { id ->
                started += id
                peak.accumulateAndGet(active.incrementAndGet(), ::maxOf)
                firstFour.countDown()
                release.await()
                active.decrementAndGet()
                null
            }
        try {
            val runner = Thread.startVirtualThread(sweep::run)
            assertTrue(firstFour.await(2, TimeUnit.SECONDS))
            sweep.run()
            assertEquals(ids.take(4).toSet(), started.toSet())
            release.countDown()
            runner.join(2000)
            sweep.run()
            assertEquals(ids.associateWith { 2 }, started.groupingBy { it }.eachCount())
            assertEquals(4, peak.get())
        } finally {
            release.countDown()
            sweep.close()
        }
    }

    @Test
    fun queuedOwnerWorkIsBoundedAndCannotPublishAfterClose() {
        val ids = (1L..128).map { UUID(0, it) }
        val store = InMemoryPermissionSnapshots()
        val queued = LinkedBlockingQueue<() -> Unit>()
        val fetched = AtomicInteger()
        val sweep =
            PermissionSnapshotRefreshSweep(
                snapshots = store,
                onlineSessions = { ids.map { PermissionRefreshSession(it, { true }) } },
                fetch = {
                    fetched.incrementAndGet()
                    FetchedPermissionSnapshot(snapshot(playerId = it))
                },
                clock = clock,
                runOnOwner = { queued.add(it) },
            )
        val runner = Thread.startVirtualThread(sweep::run)
        try {
            val callbacks = (1..4).map { requireNotNull(queued.poll(2, TimeUnit.SECONDS)) }
            sweep.run()
            assertEquals(4, fetched.get())
            sweep.close()
            callbacks.forEach { it() }
            runner.join(2000)
            assertTrue(!runner.isAlive)
            assertTrue(store.all().isEmpty())
            assertTrue(queued.isEmpty())
        } finally {
            sweep.close()
        }
    }

    @Test
    fun completedOwnerActionCannotWriteFallbackAfterClose() {
        val cacheWritesAfterClose = AtomicInteger()
        val writes = AtomicInteger()
        val closed = AtomicBoolean()
        lateinit var refresh: PermissionSnapshotRefreshSweep
        refresh =
            PermissionSnapshotRefreshSweep(
                snapshots = InMemoryPermissionSnapshots(),
                onlineSessions = { listOf(PermissionRefreshSession(playerId, { true })) },
                fetch = {
                    FetchedPermissionSnapshot(snapshot()) {
                        writes.incrementAndGet()
                        if (closed.get()) cacheWritesAfterClose.incrementAndGet()
                    }
                },
                runOnOwner = { publish ->
                    publish()
                    refresh.close()
                    closed.set(true)
                },
                clock = clock,
            )
        refresh.run()
        assertEquals(0, cacheWritesAfterClose.get())
        assertEquals(
            1,
            writes.get(),
            "An accepted active snapshot must have its fallback before shutdown",
        )
    }

    private fun fail(): Nothing = throw AssertionError("fetchSnapshot should not be called")

    private fun sweep(
        snapshots: InMemoryPermissionSnapshots,
        online: Set<UUID>,
        fetch: (UUID) -> PermissionSnapshot?,
    ): PermissionSnapshotRefreshSweep =
        PermissionSnapshotRefreshSweep(
            snapshots = snapshots,
            onlinePlayerIds = { online },
            fetchSnapshot = fetch,
            clock = clock,
        )

    private fun snapshot(
        policyVersion: Long = 1,
        refreshAfter: Instant = now.plusSeconds(300),
        expiresAt: Instant = now.plusSeconds(600),
        playerId: UUID = this.playerId,
    ): PermissionSnapshot =
        PermissionSnapshot(
            playerId = playerId,
            policyVersion = policyVersion,
            issuedAt = now.minusSeconds(30),
            refreshAfter = refreshAfter,
            expiresAt = expiresAt,
            allowPatterns = emptyList(),
            denyPatterns = emptyList(),
            roleKeys = emptySet(),
            roleMetadata = emptyList(),
        )
}
