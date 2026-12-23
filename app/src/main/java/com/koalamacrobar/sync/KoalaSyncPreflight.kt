package com.koalamacrobar.sync

/** Specific preflight reason why Koala Sync cannot start yet. */
enum class SyncBlockReason(
    /** True when the fix is in the Drive / Explore section rather than the Koala Sync grant/probe controls. */
    val focusDriveAuth: Boolean = false,
    /** True when the card should highlight the message as an error (red) rather than a setup reminder (amber). */
    val isSevere: Boolean = false
) {
    GRANT_MISSING,
    PERMISSION_LOST(isSevere = true),
    SONGS_FOLDER_MISSING(isSevere = true),
    PROBE_NOT_RUN,
    PROBE_READ_ONLY(isSevere = true),
    PROBE_FAILED(isSevere = true),
    NOT_SIGNED_IN(focusDriveAuth = true),
    MISSING_READONLY_SCOPE(focusDriveAuth = true)
}

/** Point-in-time snapshot of all Koala Sync prerequisites, decoupled from Android APIs for unit testing. */
data class KoalaSyncReadinessSnapshot(
    val grant: KoalaGrant?,
    val hasPersistedPermission: Boolean,
    val probeFolderKey: String?,
    val probeVerdict: ProbeVerdict?,
    val driveSignedIn: Boolean,
    val hasReadOnlyScope: Boolean
)

sealed interface KoalaSyncPreflightResult {
    data class Ready(
        val grant: KoalaGrant,
        val songsDocumentId: String,
        val folderKey: String
    ) : KoalaSyncPreflightResult

    data class Blocked(
        val reason: SyncBlockReason,
        val title: String,
        val message: String,
        val cardMessage: String
    ) : KoalaSyncPreflightResult
}

/**
 * Single source of truth for Koala Sync readiness checks (SAF grant, persisted permission,
 * songs folder resolution, write probe verdict, Google Drive sign-in, and `drive.readonly` scope).
 *
 * Used identically by both the MainActivity Koala Sync card and the Floating Pill SYNC button.
 */
object KoalaSyncPreflight {

    fun evaluate(snapshot: KoalaSyncReadinessSnapshot): KoalaSyncPreflightResult {
        val grant = snapshot.grant
        if (grant == null) {
            return KoalaSyncPreflightResult.Blocked(
                reason = SyncBlockReason.GRANT_MISSING,
                title = "Koala Folder Not Granted",
                message = "Grant the Koala root folder in Macro Bar before syncing.",
                cardMessage = "Sync disabled: tap 'Grant Koala folder' and pick the Koala root."
            )
        }

        if (!snapshot.hasPersistedPermission) {
            return KoalaSyncPreflightResult.Blocked(
                reason = SyncBlockReason.PERMISSION_LOST,
                title = "Folder Permission Lost",
                message = "Persisted Koala folder permission was lost. Open Macro Bar and grant it again.",
                cardMessage = "Sync disabled: persisted folder permission was lost. Tap 'Grant Koala folder' again."
            )
        }

        val songsId = grant.songsDocumentId
        val folderKey = grant.folderKey
        if (songsId == null || folderKey == null) {
            return KoalaSyncPreflightResult.Blocked(
                reason = SyncBlockReason.SONGS_FOLDER_MISSING,
                title = "Songs Folder Not Found",
                message = "No 'songs' folder found in the granted tree. Open Macro Bar and grant the Koala root.",
                cardMessage = "Sync disabled: no 'songs' folder found inside the granted tree."
            )
        }

        val probeMatchesGrant = snapshot.probeFolderKey == folderKey
        val effectiveVerdict = if (probeMatchesGrant) snapshot.probeVerdict else null
        when (effectiveVerdict) {
            null -> return KoalaSyncPreflightResult.Blocked(
                reason = SyncBlockReason.PROBE_NOT_RUN,
                title = "Write Probe Required",
                message = "Run 'Test write' in Macro Bar and confirm it passes before syncing.",
                cardMessage = "Sync disabled: tap 'Test write' first to check if Koala's provider accepts writes."
            )
            ProbeVerdict.READ_ONLY -> return KoalaSyncPreflightResult.Blocked(
                reason = SyncBlockReason.PROBE_READ_ONLY,
                title = "Koala Folder Read-Only",
                message = "Write probe failed: Koala's provider refused writes. Open Macro Bar for details.",
                cardMessage = "Sync disabled: Koala's provider refused writes (read-only). See Write Probe below."
            )
            ProbeVerdict.FAILED -> return KoalaSyncPreflightResult.Blocked(
                reason = SyncBlockReason.PROBE_FAILED,
                title = "Write Probe Failed",
                message = "Write probe did not pass. Open Macro Bar to inspect and re-run 'Test write'.",
                cardMessage = "Sync disabled: write probe did not pass. See Write Probe below."
            )
            ProbeVerdict.PASSED -> Unit
        }

        if (!snapshot.driveSignedIn) {
            return KoalaSyncPreflightResult.Blocked(
                reason = SyncBlockReason.NOT_SIGNED_IN,
                title = "Google Sign-In Required",
                message = "Not signed in to Google Drive. Open Macro Bar and sign in first.",
                cardMessage = "Write probe passed. Sign in to Google Drive in the Explore Mode section below to enable Sync."
            )
        }

        if (!snapshot.hasReadOnlyScope) {
            return KoalaSyncPreflightResult.Blocked(
                reason = SyncBlockReason.MISSING_READONLY_SCOPE,
                title = "Drive Scope Missing",
                message = "Missing 'drive.readonly' scope to read .koala files. Open Macro Bar, enable it, and sign in.",
                cardMessage = "Sync disabled: 'drive.readonly' scope is required to read Mark's .koala files. Check 'Include drive.readonly' under Explore Mode below and tap Sign In."
            )
        }

        return KoalaSyncPreflightResult.Ready(
            grant = grant,
            songsDocumentId = songsId,
            folderKey = folderKey
        )
    }
}
