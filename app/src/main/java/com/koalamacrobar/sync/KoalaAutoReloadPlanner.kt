package com.koalamacrobar.sync

import java.time.Instant
import java.util.Locale

/**
 * Pure, unit-testable decision logic for post-sync Koala auto-reload:
 * 1. Whether to trigger an auto-reload after a completed sync.
 * 2. Which updated song to reload when multiple songs were downloaded/replaced.
 * 3. Whether the SAVE/DISCARD dialog may be auto-discarded without risking unsaved work.
 */
object KoalaAutoReloadPlanner {

    private val VERSIONED_SUFFIX_REGEX =
        Regex("""(?:[\s_-]*(?:v?\d+|copy|old|bak|backup)|\s*\(\d+\))$""", RegexOption.IGNORE_CASE)

    fun decide(
        report: SyncReport,
        autoReloadEnabled: Boolean,
        isKoalaForeground: Boolean,
        isAccessibilityConnected: Boolean,
        forceAttempt: Boolean = false,
        isConflictingAutomationActive: Boolean = false,
        syncedRecords: List<SyncedSongRecord> = emptyList()
    ): AutoReloadDecision {
        if (report.fatalError != null) {
            return AutoReloadDecision.Skip(
                reason = AutoReloadSkipReason.SYNC_FAILED,
                detail = "Sync ended with a fatal error"
            )
        }

        val updatedItems = report.named(SyncOutcome.DOWNLOADED, SyncOutcome.REPLACED)
        val selection = selectTargetSong(
            updatedItems = updatedItems,
            fallbackSyncedRecords = if (forceAttempt) syncedRecords else emptyList()
        ) ?: return AutoReloadDecision.Skip(
            reason = AutoReloadSkipReason.NO_UPDATED_SONGS,
            detail = "No songs were downloaded or replaced"
        )

        if (!autoReloadEnabled && !forceAttempt) {
            return AutoReloadDecision.Skip(
                reason = AutoReloadSkipReason.SETTING_DISABLED,
                detail = "Auto-reload after sync is turned off"
            )
        }

        if (!isKoalaForeground) {
            return AutoReloadDecision.Skip(
                reason = AutoReloadSkipReason.KOALA_NOT_FOREGROUND,
                detail = "Koala is not in the foreground"
            )
        }

        if (!isAccessibilityConnected) {
            return AutoReloadDecision.Skip(
                reason = AutoReloadSkipReason.ACCESSIBILITY_NOT_CONNECTED,
                detail = "Accessibility service is not connected"
            )
        }

        if (isConflictingAutomationActive) {
            return AutoReloadDecision.Skip(
                reason = AutoReloadSkipReason.CONFLICTING_AUTOMATION_ACTIVE,
                detail = "Another Macro Bar automation is currently active"
            )
        }

        return AutoReloadDecision.Reload(
            plan = AutoReloadPlan(
                targetSongName = selection.first,
                targetDisplayName = KoalaReloadConstants.stripKoalaExtension(selection.first),
                otherUpdatedSongs = selection.second,
                forced = forceAttempt
            )
        )
    }

    /**
     * Picks the single best song to reload when one or more songs were updated:
     * 1. Most recently modified in Drive (`driveModifiedTime` descending).
     * 2. Replaced in-place (`REPLACED`) ahead of newly downloaded (`DOWNLOADED`).
     * 3. Canonical song name (without trailing version/copy suffix such as `4` or `_v2`).
     * 4. Shorter base name, then alphabetical for determinism.
     *
     * When [updatedItems] is empty and [fallbackSyncedRecords] is non-empty (long-press forced
     * reload), picks the most recently modified/synced tracked song.
     */
    fun selectTargetSong(
        updatedItems: List<SyncItemResult>,
        fallbackSyncedRecords: List<SyncedSongRecord> = emptyList()
    ): Pair<String, List<String>>? {
        if (updatedItems.isNotEmpty()) {
            val ranked = updatedItems.sortedWith(
                compareByDescending<SyncItemResult> { parseIsoEpochMs(it.driveModifiedTime) ?: Long.MIN_VALUE }
                    .thenByDescending { it.outcome == SyncOutcome.REPLACED }
                    .thenByDescending { isCanonicalSongName(it.name) }
                    .thenBy { KoalaReloadConstants.stripKoalaExtension(it.name).length }
                    .thenBy { it.name.lowercase(Locale.US) }
            )
            val chosen = ranked.first().name
            val others = ranked.drop(1).map { it.name }
            return chosen to others
        }

        if (fallbackSyncedRecords.isNotEmpty()) {
            val ranked = fallbackSyncedRecords.sortedWith(
                compareByDescending<SyncedSongRecord> {
                    parseIsoEpochMs(it.driveModifiedTime) ?: it.syncedAtMs
                }
                    .thenByDescending { it.syncedAtMs }
                    .thenByDescending { isCanonicalSongName(it.localName) }
                    .thenBy { it.localName.lowercase(Locale.US) }
            )
            return ranked.first().localName to emptyList()
        }

        return null
    }

    /**
     * Safety guard for Koala's SAVE SONG / DISCARD CHANGES / CANCEL prompt.
     *
     * Auto-tapping DISCARD is allowed ONLY when:
     * 1. Koala's currently open song is known and matches the song being reloaded, AND
     * 2. That exact song's INSTRUCTIONS upload succeeded (`InstructionUploadOutcome.UPLOADED`)
     *    during THIS sync with no upload error or failure.
     *
     * In every other situation, auto-reload MUST stop and ask Tyler so unsaved work is never
     * discarded silently.
     */
    fun evaluateDiscardGuard(
        targetSongName: String,
        currentKoalaSongName: String?,
        report: SyncReport
    ): DiscardGuardDecision {
        val targetNorm = KoalaReloadConstants.normalizeSongName(targetSongName)
        val targetDisplay = KoalaReloadConstants.stripKoalaExtension(targetSongName)

        if (currentKoalaSongName.isNullOrBlank()) {
            return DiscardGuardDecision.StopAndAskUser(
                reason = DiscardDenyReason.CURRENT_SONG_UNKNOWN,
                detail = "Unsaved changes in Koala (current song name could not be confirmed). " +
                    "Choose SAVE or DISCARD in Koala to finish reloading $targetDisplay."
            )
        }

        val currentNorm = KoalaReloadConstants.normalizeSongName(currentKoalaSongName)
        val currentDisplay = KoalaReloadConstants.stripKoalaExtension(currentKoalaSongName)
        if (currentNorm != targetNorm) {
            return DiscardGuardDecision.StopAndAskUser(
                reason = DiscardDenyReason.DIFFERENT_SONG_OPEN,
                detail = "Unsaved changes in '$currentDisplay' (different from '$targetDisplay'). " +
                    "Choose SAVE or DISCARD in Koala before loading $targetDisplay."
            )
        }

        if (report.uploadError != null) {
            return DiscardGuardDecision.StopAndAskUser(
                reason = DiscardDenyReason.INSTRUCTIONS_UPLOAD_FAILED,
                detail = "INSTRUCTIONS upload reported an error in this sync. " +
                    "Review and choose SAVE or DISCARD in Koala manually."
            )
        }

        val matchingUploadItems = report.uploadItems.filter {
            KoalaReloadConstants.normalizeSongName(it.songName) == targetNorm
        }
        if (matchingUploadItems.any { it.outcome == InstructionUploadOutcome.FAILED }) {
            return DiscardGuardDecision.StopAndAskUser(
                reason = DiscardDenyReason.INSTRUCTIONS_UPLOAD_FAILED,
                detail = "INSTRUCTIONS upload for '$targetDisplay' failed in this sync. " +
                    "Choose SAVE or DISCARD in Koala manually."
            )
        }

        val uploadedInThisSync = matchingUploadItems.any {
            it.outcome == InstructionUploadOutcome.UPLOADED
        }
        if (!uploadedInThisSync) {
            return DiscardGuardDecision.StopAndAskUser(
                reason = DiscardDenyReason.INSTRUCTIONS_NOT_UPLOADED,
                detail = "Unsaved changes in '$targetDisplay' were not uploaded as INSTRUCTIONS in this sync. " +
                    "Choose SAVE or DISCARD in Koala manually."
            )
        }

        return DiscardGuardDecision.AllowDiscard
    }

    fun isCanonicalSongName(songName: String): Boolean {
        val base = KoalaReloadConstants.stripKoalaExtension(songName)
        if (base.isEmpty()) return false
        return !VERSIONED_SUFFIX_REGEX.containsMatchIn(base)
    }

    fun formatReloadOverlayMessage(
        syncOverlaySummary: String,
        result: KoalaReloadResult
    ): String {
        val othersNote = formatOthersSuffix(result.plan.otherUpdatedSongs)
        val sep = if (syncOverlaySummary.contains('\n')) "\n" else " • "
        return when (result) {
            is KoalaReloadResult.Succeeded -> {
                val verificationTag = when (val v = result.verification) {
                    is ReloadVerification.Verified -> " (${v.detail})"
                    ReloadVerification.Unverified -> " (unverified)"
                }
                val discardTag = if (result.autoDiscardedDirtyState) " [discarded synced draft]" else ""
                "$syncOverlaySummary${sep}Reloaded ${result.plan.targetDisplayName}$verificationTag$discardTag$othersNote"
            }
            is KoalaReloadResult.NeedsUserConfirmation -> {
                "${result.detail}$othersNote"
            }
            is KoalaReloadResult.Failed -> {
                "${result.overlayMessage}$othersNote"
            }
            is KoalaReloadResult.Cancelled -> {
                "$syncOverlaySummary${sep}Reload cancelled$othersNote"
            }
        }
    }

    fun formatOthersSuffix(otherUpdatedSongs: List<String>): String {
        if (otherUpdatedSongs.isEmpty()) return ""
        val names = otherUpdatedSongs.map { KoalaReloadConstants.stripKoalaExtension(it) }
        val preview = if (names.size <= 3) {
            names.joinToString(", ")
        } else {
            names.take(3).joinToString(", ") + " +${names.size - 3} more"
        }
        return " | Also updated: $preview"
    }

    internal fun parseIsoEpochMs(isoTimestamp: String?): Long? {
        if (isoTimestamp.isNullOrBlank()) return null
        return runCatching { Instant.parse(isoTimestamp.trim()).toEpochMilli() }.getOrNull()
    }
}
