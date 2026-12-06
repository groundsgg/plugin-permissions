package gg.grounds.permissions.client

import gg.grounds.permissions.FetchedPermissionSnapshot
import gg.grounds.permissions.PermissionSnapshot
import java.time.Clock
import java.time.Instant
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.PriorityBlockingQueue
import java.util.concurrent.locks.ReentrantLock

class SnapshotCache {
    private val snapshots = ConcurrentHashMap<UUID, PermissionSnapshot>()
    // A definitive put/remove invalidates outstanding refreshes even when the cache was empty.
    // Only the latest unfinished refresh needs an identity. Idle and removed UUIDs retain none.
    private val refreshes = mutableMapOf<UUID, Refresh>()
    private val expirations =
        PriorityBlockingQueue<Expiration>(11, compareBy<Expiration> { it.expiresAt })
    private val evictionLock = ReentrantLock()

    fun put(snapshot: PermissionSnapshot, now: Instant) {
        evictExpired(now)
        if (!snapshot.expiresAt.isAfter(now)) {
            remove(snapshot.playerId)
            return
        }
        val cached = snapshot.cacheCopy()
        synchronized(this) {
            refreshes.remove(snapshot.playerId)
            store(cached)
        }
    }

    private fun store(cached: PermissionSnapshot) {
        snapshots[cached.playerId] = cached
        expirations.add(Expiration(cached.playerId, cached.expiresAt))
    }

    @Synchronized
    internal fun beginRefresh(playerId: UUID): Refresh =
        Refresh(playerId).also { refreshes[playerId] = it }

    internal inner class Refresh(private val playerId: UUID) : AutoCloseable {
        fun prepare(snapshot: PermissionSnapshot?, clock: Clock): FetchedPermissionSnapshot {
            evictExpired(clock.instant())
            // Freeze the fallback on the fetch worker, before entering either publication lock.
            val cached = snapshot?.cacheCopy()
            return FetchedPermissionSnapshot(
                snapshot,
                { publish ->
                    synchronized(this@SnapshotCache) {
                        if (
                            refreshes[playerId] !== this ||
                                (cached != null && !cached.expiresAt.isAfter(clock.instant())) ||
                                !publish()
                        )
                            return@synchronized false
                        refreshes.remove(playerId)
                        if (cached == null) snapshots.remove(playerId) else store(cached)
                        true
                    }
                },
                ::close,
            )
        }

        override fun close() {
            synchronized(this@SnapshotCache) { refreshes.remove(playerId, this) }
        }
    }

    fun valid(playerId: UUID, now: Instant): PermissionSnapshot? {
        evictExpired(now)
        // Observe an in-progress active-policy/fallback publication as a single cache commit.
        val snapshot = synchronized(this) { snapshots[playerId] } ?: return null
        if (!snapshot.expiresAt.isAfter(now)) {
            snapshots.remove(playerId, snapshot)
            return null
        }
        return snapshot.cacheCopy()
    }

    @Synchronized
    fun remove(playerId: UUID) {
        refreshes.remove(playerId)
        snapshots.remove(playerId)
    }

    private fun evictExpired(now: Instant) {
        if (!evictionLock.tryLock()) return
        try {
            while (true) {
                if (expirations.peek()?.expiresAt?.isAfter(now) != false) return
                val expiration = expirations.poll() ?: return
                snapshots.computeIfPresent(expiration.playerId) { _, snapshot ->
                    snapshot.takeIf { it.expiresAt.isAfter(now) }
                }
            }
        } finally {
            evictionLock.unlock()
        }
    }

    private data class Expiration(val playerId: UUID, val expiresAt: Instant)
}

private fun PermissionSnapshot.cacheCopy(): PermissionSnapshot =
    copy(
        allowPatterns = allowPatterns.toList(),
        denyPatterns = denyPatterns.toList(),
        roleKeys = roleKeys.toSet(),
        roleMetadata = roleMetadata.toList(),
    )
