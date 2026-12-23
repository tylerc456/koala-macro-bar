package com.koalamacrobar.sync

import java.time.Instant
import java.time.OffsetDateTime
import java.util.Locale

/** What the syncer intends to do with one Drive file. Pure data, computed before any write. */
sealed interface PlannedItem {
    val name: String

    /** Song does not exist in Koala's songs folder: download it under its exact name. */
    data class Download(
        override val name: String,
        val drive: DriveSongFile,
        val restoring: Boolean
    ) : PlannedItem

    /**
     * Song is tracked as a Mark-published canonical song (previously downloaded from Agent Bridge)
     * and the Drive file changed: replace in place even if the local copy was modified.
     *
     * When [localModificationReason] is non-null, [KoalaSongSyncer] inspects the local copy after
     * uploading INSTRUCTIONS pad audio and creates a timestamped backup if local edits exist
     * beyond the INSTRUCTIONS pad (or if local INSTRUCTIONS audio could not be uploaded).
     */
    data class Replace(
        override val name: String,
        val drive: DriveSongFile,
        val existing: FolderEntry,
        val record: SyncedSongRecord,
        val localModificationReason: String? = null
    ) : PlannedItem

    data class NoAction(
        override val name: String,
        val outcome: SyncOutcome,
        val detail: String
    ) : PlannedItem
}

/**
 * Decides, per Drive file, whether it is new, changed, or already synced, enforcing the
 * Koala Sync canonical hot-swap & safety rules:
 * - Deduplicate Drive files sharing the same canonical name (case-insensitive): pick the newest
 *   `modifiedTime` and ignore/skip older duplicates with a clear reason.
 * - Never overwrite a foreign local song Macro Bar did not track as Mark-published canonical.
 * - For songs Macro Bar tracks as Mark-published canonical, replace in place when Drive has a
 *   newer/different revision even if the local copy was modified (upload-first + backup safety
 *   runs in [KoalaSongSyncer]).
 * - When Drive has NOT changed since the last sync, keep local edits untouched (`ALREADY_SYNCED`).
 */
object KoalaSyncPlanner {

    fun plan(
        driveFiles: List<DriveSongFile>,
        localEntries: List<FolderEntry>,
        records: List<SyncedSongRecord>
    ): List<PlannedItem> {
        val localByName = localEntries.groupBy { it.name.lowercase(Locale.US) }
        val recordByName = records.associateBy { it.localName.lowercase(Locale.US) }
        val result = mutableListOf<PlannedItem>()

        // Drive allows several files with the same canonical name; pick newest modifiedTime, ignore older.
        val byName = driveFiles.groupBy { it.name.lowercase(Locale.US) }
        for ((_, group) in byName.toSortedMap()) {
            val sorted = sortDriveDuplicatesNewestFirst(group)
            val chosen = sorted.first()
            sorted.drop(1).forEach { older ->
                result += PlannedItem.NoAction(
                    older.name,
                    SyncOutcome.SKIPPED,
                    "older Drive duplicate (id ${older.id.take(10)}…); newest copy used instead"
                )
            }
            val key = chosen.name.lowercase(Locale.US)
            result += planOne(chosen, localByName[key].orEmpty(), recordByName[key])
        }
        return result
    }

    /**
     * Sorts Drive files sharing a canonical name newest-first by parsed RFC3339/ISO-8601
     * `modifiedTime`, falling back to raw timestamp string and deterministic ID ordering.
     */
    fun sortDriveDuplicatesNewestFirst(group: List<DriveSongFile>): List<DriveSongFile> {
        if (group.size <= 1) return group
        return group.sortedWith(
            compareByDescending<DriveSongFile> { parseDriveModifiedEpochMs(it.modifiedTime) ?: Long.MIN_VALUE }
                .thenByDescending { it.modifiedTime.orEmpty() }
                .thenByDescending { it.id }
        )
    }

    internal fun parseDriveModifiedEpochMs(modifiedTime: String?): Long? {
        val trimmed = modifiedTime?.trim()?.takeIf { it.isNotEmpty() } ?: return null
        return runCatching { Instant.parse(trimmed).toEpochMilli() }.getOrNull()
            ?: runCatching { OffsetDateTime.parse(trimmed).toInstant().toEpochMilli() }.getOrNull()
    }

    internal fun validateName(name: String): String? {
        if (name.isBlank()) return "blank file name"
        if (!name.endsWith(KoalaSyncConstants.SONG_EXTENSION, ignoreCase = true)) {
            return "not a ${KoalaSyncConstants.SONG_EXTENSION} file"
        }
        if (name.length <= KoalaSyncConstants.SONG_EXTENSION.length) return "missing song name before extension"
        if (name.contains('/') || name.contains('\u0000')) return "file name contains '/' or NUL"
        if (name.startsWith(".")) return "hidden file names are not synced"
        return null
    }

    private fun planOne(
        drive: DriveSongFile,
        locals: List<FolderEntry>,
        record: SyncedSongRecord?
    ): PlannedItem {
        validateName(drive.name)?.let { problem ->
            return PlannedItem.NoAction(drive.name, SyncOutcome.SKIPPED, "invalid name: $problem")
        }
        if (drive.size == null) {
            return PlannedItem.NoAction(
                drive.name,
                SyncOutcome.SKIPPED,
                "Drive did not report a size, so the download could not be verified"
            )
        }

        if (locals.isEmpty()) {
            return PlannedItem.Download(drive.name, drive, restoring = record != null)
        }

        if (locals.size > 1 || locals.first().isDirectory) {
            return PlannedItem.NoAction(
                drive.name,
                SyncOutcome.SKIPPED,
                "already exists in Koala (${locals.joinToString { "'${it.name}'" }}); not created by Macro Bar"
            )
        }
        val local = locals.first()

        // Foreign song: never overwrite songs not tracked as Mark-published canonical.
        if (record == null) {
            return PlannedItem.NoAction(
                drive.name,
                SyncOutcome.SKIPPED,
                "skipped, already exists" +
                    (if (local.name != drive.name) " as '${local.name}'" else "") +
                    " (foreign song, not created by Macro Bar)"
            )
        }

        val localModReason = ownershipProblem(local, record)

        if (sameContent(drive, record)) {
            val detail = if (localModReason == null) {
                "already synced"
            } else {
                "already synced (Drive unchanged; keeping local edits)"
            }
            return PlannedItem.NoAction(drive.name, SyncOutcome.ALREADY_SYNCED, detail)
        }

        // Tracked Mark-published canonical song with a newer/updated Drive copy:
        // hot-swap replace in place even if the local copy was modified.
        return PlannedItem.Replace(
            name = drive.name,
            drive = drive,
            existing = local,
            record = record,
            localModificationReason = localModReason
        )
    }

    /** Returns null if [local] is still exactly the file Macro Bar wrote, else a reason. */
    internal fun ownershipProblem(local: FolderEntry, record: SyncedSongRecord): String? {
        if (local.documentId != record.documentId) return "its document ID changed"
        if (local.size != null && local.size != record.localSize) {
            return "its size changed (${record.localSize} → ${local.size} bytes)"
        }
        if (local.lastModified != null && record.localLastModified != null &&
            local.lastModified != record.localLastModified
        ) {
            return "it was modified"
        }
        return null
    }

    internal fun sameContent(drive: DriveSongFile, record: SyncedSongRecord): Boolean {
        if (drive.size != record.driveSize) return false
        val driveMd5 = drive.md5Checksum
        val recordMd5 = record.driveMd5
        if (!driveMd5.isNullOrBlank() && !recordMd5.isNullOrBlank()) {
            return driveMd5.equals(recordMd5, ignoreCase = true)
        }
        return drive.id == record.driveFileId && drive.modifiedTime == record.driveModifiedTime
    }
}
