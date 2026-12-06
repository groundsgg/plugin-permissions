package gg.grounds.permissions

import java.time.Clock
import java.time.Instant
import java.util.Collections
import java.util.LinkedHashSet
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

enum class PermissionDecision {
    ALLOW,
    DENY,
    UNSET,
}

interface Permissions {
    fun permissionDecision(playerId: UUID, permission: String): PermissionDecision

    fun permissionDecision(
        playerId: UUID,
        permission: String,
        scope: PermissionCheckScope,
    ): PermissionDecision

    fun hasPermission(playerId: UUID, permission: String): Boolean =
        permissionDecision(playerId, permission) == PermissionDecision.ALLOW

    fun hasPermission(playerId: UUID, permission: String, scope: PermissionCheckScope): Boolean =
        permissionDecision(playerId, permission, scope) == PermissionDecision.ALLOW

    fun snapshot(playerId: UUID): PermissionSnapshot?
}

/**
 * Where a permission is being checked.
 *
 * `environment` is orthogonal to the two server dimensions: it names the deployment this server
 * belongs to (`stage`, `prod`), not what it runs. A server therefore usually carries all three, and
 * a grant may pin any one.
 */
data class PermissionCheckScope(
    val serverType: String? = null,
    val server: String? = null,
    val environment: String? = null,
) {
    companion object {
        fun global(): PermissionCheckScope = PermissionCheckScope()

        fun serverType(serverType: String): PermissionCheckScope =
            PermissionCheckScope(serverType = serverType)

        fun server(server: String, serverType: String): PermissionCheckScope =
            PermissionCheckScope(serverType = serverType, server = server)

        fun serverOnly(server: String): PermissionCheckScope = PermissionCheckScope(server = server)

        fun environment(environment: String): PermissionCheckScope =
            PermissionCheckScope(environment = environment)
    }
}

class InMemoryPermissionSnapshots(initialSnapshots: Map<UUID, PermissionSnapshot> = emptyMap()) {
    @Volatile private var snapshots = ConcurrentHashMap(initialSnapshots.toImmutableSnapshots())

    fun get(playerId: UUID): PermissionSnapshot? = snapshots[playerId]

    @Synchronized
    fun all(): Map<UUID, PermissionSnapshot> = Collections.unmodifiableMap(HashMap(snapshots))

    fun put(snapshot: PermissionSnapshot) {
        val frozen = snapshot.toImmutableSnapshot()
        synchronized(this) { snapshots[snapshot.playerId] = frozen }
    }

    /** Compare by identity so an equal policy from a newer login also wins. */
    @Synchronized
    internal fun replaceIfCurrent(
        expected: PermissionSnapshot?,
        frozen: PermissionSnapshot,
    ): Boolean {
        if (snapshots[frozen.playerId] !== expected) return false
        snapshots[frozen.playerId] = frozen
        return true
    }

    @Synchronized
    internal fun removeIfCurrent(expected: PermissionSnapshot) {
        if (snapshots[expected.playerId] === expected) snapshots.remove(expected.playerId)
    }

    @Synchronized
    fun replaceAll(replacementSnapshots: Map<UUID, PermissionSnapshot>) {
        snapshots = ConcurrentHashMap(replacementSnapshots.toImmutableSnapshots())
    }

    /**
     * Publish the whole merge atomically while retaining immutable entries from concurrent logins.
     */
    @Synchronized
    fun merge(
        refreshed: Map<UUID, PermissionSnapshot>,
        isStale: (UUID, PermissionSnapshot) -> Boolean,
    ) {
        val updated = ConcurrentHashMap(snapshots)
        updated.putAll(refreshed.toImmutableSnapshots())
        updated.entries.removeIf { (id, value) -> isStale(id, value) }
        snapshots = updated
    }
}

class SnapshotPermissions(
    private val snapshots: InMemoryPermissionSnapshots,
    private val defaultScope: PermissionCheckScope = PermissionCheckScope.global(),
    private val clock: Clock = Clock.systemUTC(),
) : Permissions {
    constructor(
        snapshots: Map<UUID, PermissionSnapshot>,
        defaultScope: PermissionCheckScope = PermissionCheckScope.global(),
        clock: Clock = Clock.systemUTC(),
    ) : this(InMemoryPermissionSnapshots(snapshots), defaultScope, clock)

    override fun permissionDecision(playerId: UUID, permission: String): PermissionDecision {
        return permissionDecision(playerId, permission, defaultScope)
    }

    override fun permissionDecision(
        playerId: UUID,
        permission: String,
        scope: PermissionCheckScope,
    ): PermissionDecision {
        val snapshot = snapshots.get(playerId) ?: return PermissionDecision.UNSET
        return permissionDecision(snapshot, permission, scope, clock.instant())
    }

    override fun snapshot(playerId: UUID): PermissionSnapshot? = snapshots.get(playerId)

    fun permissionDecision(
        snapshot: PermissionSnapshot,
        permission: String,
        scope: PermissionCheckScope = defaultScope,
        now: Instant = clock.instant(),
    ): PermissionDecision {
        if (!snapshot.expiresAt.isAfter(now)) {
            return PermissionDecision.UNSET
        }

        val candidate =
            (snapshot.allowPatterns + snapshot.denyPatterns)
                .asSequence()
                .filterNot { it.isExpired(now) }
                .filter { PermissionPatterns.matches(it.pattern, permission) }
                .mapNotNull { grant -> grant.toCandidate(scope) }
                .maxWithOrNull(
                    compareBy<PermissionCandidate> { it.scopeSpecificity }
                        .thenBy { it.sourceSpecificity }
                        .thenBy { it.patternSpecificity }
                        .thenBy { it.effectSpecificity }
                )

        return when (candidate?.grant?.effect) {
            PermissionEffect.ALLOW -> PermissionDecision.ALLOW
            PermissionEffect.DENY -> PermissionDecision.DENY
            null -> PermissionDecision.UNSET
        }
    }

    fun hasPermission(
        snapshot: PermissionSnapshot,
        permission: String,
        scope: PermissionCheckScope = defaultScope,
        now: Instant = clock.instant(),
    ): Boolean = permissionDecision(snapshot, permission, scope, now) == PermissionDecision.ALLOW

    private fun PermissionGrant.toCandidate(scope: PermissionCheckScope): PermissionCandidate? {
        val scopeSpecificity = this.scope.specificityFor(scope) ?: return null
        return PermissionCandidate(
            grant = this,
            scopeSpecificity = scopeSpecificity,
            sourceSpecificity =
                when (source) {
                    PermissionGrantSource.ROLE -> 0
                    PermissionGrantSource.PLAYER -> 1
                },
            patternSpecificity = PermissionPatterns.specificity(pattern),
            effectSpecificity =
                when (effect) {
                    PermissionEffect.ALLOW -> 0
                    PermissionEffect.DENY -> 1
                },
        )
    }

    // Least to most specific: an environment names a whole deployment, a
    // server type names a workload inside it, a server names one instance.
    // Mirrors PolicyEngine.specificityFor in service-permissions — the two
    // must agree or an admin preview disagrees with the running server.
    private fun PermissionScope.specificityFor(scope: PermissionCheckScope): Int? =
        when (kind) {
            PermissionScopeKind.GLOBAL -> 0
            PermissionScopeKind.ENVIRONMENT -> if (value == scope.environment) 1 else null
            PermissionScopeKind.SERVER_TYPE -> if (value == scope.serverType) 2 else null
            PermissionScopeKind.SERVER -> if (value == scope.server) 3 else null
        }

    private fun PermissionGrant.isExpired(now: Instant): Boolean =
        expiresAt?.let { !it.isAfter(now) } ?: false
}

object PermissionPatterns {
    fun matches(pattern: String, permission: String): Boolean =
        when {
            pattern == "*" -> true
            pattern.endsWith(".*") -> {
                val prefix = pattern.removeSuffix("*")
                permission.startsWith(prefix) && permission.length > prefix.length
            }
            else -> pattern == permission
        }

    fun specificity(pattern: String): Int =
        when {
            pattern == "*" -> 0
            pattern.endsWith(".*") -> 1_000 + pattern.removeSuffix(".*").length
            else -> 2_000 + pattern.length
        }
}

private data class PermissionCandidate(
    val grant: PermissionGrant,
    val scopeSpecificity: Int,
    val sourceSpecificity: Int,
    val patternSpecificity: Int,
    val effectSpecificity: Int,
)

private fun Map<UUID, PermissionSnapshot>.toImmutableSnapshots(): Map<UUID, PermissionSnapshot> =
    Collections.unmodifiableMap(mapValues { (_, snapshot) -> snapshot.toImmutableSnapshot() })

internal fun PermissionSnapshot.toImmutableSnapshot(): PermissionSnapshot =
    copy(
        allowPatterns = allowPatterns.freezeGrants(),
        denyPatterns = denyPatterns.freezeGrants(),
        roleKeys = roleKeys.toImmutableSet(),
        roleMetadata = roleMetadata.toImmutableList(),
    )

private fun <T> Collection<T>.toImmutableList(): List<T> = Collections.unmodifiableList(toList())

private fun <T> Collection<T>.toImmutableSet(): Set<T> =
    Collections.unmodifiableSet(toCollection(LinkedHashSet()))

private fun List<PermissionGrant>.freezeGrants(): List<PermissionGrant> =
    Collections.unmodifiableList(
        map { grant ->
            val origin = grant.origin
            if (origin == null) grant
            else
                grant.copy(
                    origin = origin.copy(inheritedPath = origin.inheritedPath.toImmutableList())
                )
        }
    )
