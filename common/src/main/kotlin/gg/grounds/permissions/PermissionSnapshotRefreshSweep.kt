package gg.grounds.permissions

import java.time.Clock
import java.time.Instant
import java.util.UUID
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CompletionException
import java.util.concurrent.Executors
import java.util.concurrent.FutureTask
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import org.slf4j.LoggerFactory

/** Captures the concrete connection. Both callbacks run on the platform's publication thread. */
class PermissionRefreshSession(
    val playerId: UUID,
    val isCurrent: () -> Boolean,
    val onRefreshed: () -> Unit = {},
)

/**
 * Prepared refresh result. The sweep commits an active policy and its fallback under the same
 * ownership check. A missing-player reply only clears the fallback. Closing a discarded result
 * releases its pending cache entry.
 */
class FetchedPermissionSnapshot
internal constructor(
    val snapshot: PermissionSnapshot?,
    internal val publishIfCurrent: (() -> Boolean) -> Boolean,
    private val discard: () -> Unit,
) : AutoCloseable {
    constructor(
        snapshot: PermissionSnapshot?,
        accepted: () -> Unit = {},
    ) : this(snapshot, { publish -> publish().also { if (it) accepted() } }, {})

    val accepted: () -> Unit = { use { publishIfCurrent { true } } }

    override fun close() = discard()
}

/** Run on an asynchronous scheduler. Only four workers drain one finite roster per sweep. */
class PermissionSnapshotRefreshSweep(
    private val snapshots: InMemoryPermissionSnapshots,
    private val onlineSessions: () -> Collection<PermissionRefreshSession>,
    private val fetch: (UUID) -> FetchedPermissionSnapshot?,
    private val runOnOwner: (() -> Unit) -> Unit = { it() },
    private val clock: Clock = Clock.systemUTC(),
) : AutoCloseable {
    constructor(
        snapshots: InMemoryPermissionSnapshots,
        onlinePlayerIds: () -> Set<UUID>,
        fetchSnapshot: (UUID) -> PermissionSnapshot?,
        clock: Clock = Clock.systemUTC(),
        onSnapshotRefreshed: (UUID) -> Unit = {},
    ) : this(
        snapshots,
        {
            onlinePlayerIds().map { id ->
                PermissionRefreshSession(
                    id,
                    { id in onlinePlayerIds() },
                    { onSnapshotRefreshed(id) },
                )
            }
        },
        { id -> fetchSnapshot(id)?.let(::FetchedPermissionSnapshot) },
        { it() },
        clock,
    )

    private val running = AtomicBoolean()
    private val workers =
        Executors.newThreadPerTaskExecutor(
            Thread.ofVirtual().name("permissions-refresh-", 0).factory()
        )
    private val lifecycle = Any()
    @Volatile private var closed = false

    fun run() {
        if (closed || !running.compareAndSet(false, true)) return
        try {
            val now = clock.instant()
            val current = snapshots.all()
            val online = onlineSessions()
            val ids = online.mapTo(HashSet()) { it.playerId }
            current.forEach { (id, snapshot) ->
                if (id !in ids && !snapshot.expiresAt.isAfter(now))
                    synchronized(lifecycle) { if (!closed) snapshots.removeIfCurrent(snapshot) }
            }
            val due =
                online
                    .filter { current[it.playerId]?.refreshAfter?.isAfter(now) != true }
                    .sortedBy { current[it.playerId]?.expiresAt ?: Instant.MIN }
            val cursor = AtomicInteger()
            val jobs =
                (0 until minOf(MAX_WORKERS, due.size)).map {
                    CompletableFuture.runAsync(
                        {
                            while (!closed && !Thread.currentThread().isInterrupted) {
                                val session = due.getOrNull(cursor.getAndIncrement()) ?: break
                                refresh(session, current[session.playerId])
                            }
                        },
                        workers,
                    )
                }
            CompletableFuture.allOf(*jobs.toTypedArray()).join()
        } catch (e: RejectedExecutionException) {
            if (!closed) throw e
        } catch (e: CompletionException) {
            if (!closed) throw e
        } finally {
            running.set(false)
        }
    }

    private fun refresh(session: PermissionRefreshSession, expected: PermissionSnapshot?) {
        fetch(session.playerId)?.use { result ->
            if (closed) return
            val frozen = result.snapshot?.toImmutableSnapshot()
            if (frozen != null && frozen.playerId != session.playerId) return
            val publication = FutureTask {
                if (!session.isCurrent()) return@FutureTask
                val accepted =
                    synchronized(lifecycle) {
                        !closed &&
                            result.publishIfCurrent {
                                when {
                                    frozen == null -> snapshots.get(session.playerId) === expected
                                    !frozen.expiresAt.isAfter(clock.instant()) -> false
                                    else -> snapshots.replaceIfCurrent(expected, frozen)
                                }
                            }
                    }
                if (accepted && frozen != null && !closed) {
                    try {
                        session.onRefreshed()
                    } catch (error: RuntimeException) {
                        logger.error(
                            "Permission refresh notification failed (playerId={}, exceptionType={})",
                            session.playerId,
                            error.javaClass.name,
                            error,
                        )
                    }
                }
            }
            runOnOwner { publication.run() }
            // A stalled owner holds this worker, bounding queued owner callbacks as well.
            publication.get()
        }
    }

    override fun close() {
        synchronized(lifecycle) { closed = true }
        workers.shutdownNow()
    }

    private companion object {
        val logger = LoggerFactory.getLogger(PermissionSnapshotRefreshSweep::class.java)
        const val MAX_WORKERS = 4
    }
}
