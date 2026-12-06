package gg.grounds.permissions.client

import gg.grounds.permissions.FetchedPermissionSnapshot
import gg.grounds.permissions.PermissionSnapshot
import gg.grounds.permissions.catalog.PermissionManifest
import java.util.UUID

interface PermissionRuntimeClient {
    fun fetchSnapshot(playerId: UUID, context: PermissionSnapshotContext): PermissionSnapshot

    fun fetchForRefresh(
        playerId: UUID,
        context: PermissionSnapshotContext,
    ): FetchedPermissionSnapshot = FetchedPermissionSnapshot(fetchSnapshot(playerId, context))

    fun registerManifest(
        manifest: PermissionManifest,
        sourceVersion: String,
        context: PermissionSnapshotContext,
    ): PermissionManifestRegistrationResult
}

sealed interface PermissionManifestRegistrationResult {
    data object Accepted : PermissionManifestRegistrationResult

    data class RetryableFailure(
        val reason: String,
        val statusCode: Int? = null,
        val requestId: String? = null,
    ) : PermissionManifestRegistrationResult

    data class TerminalFailure(
        val reason: String,
        val statusCode: Int? = null,
        val requestId: String? = null,
    ) : PermissionManifestRegistrationResult
}
