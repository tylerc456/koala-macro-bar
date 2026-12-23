package com.koalamacrobar.sync

/** What the syncer intends to do with one Drive file. Pure data, computed before any write. */
sealed interface PlannedItem {
    val name: String

    /** Song does not exist in Koala's songs folder: download it under its exact name. */
    data class Download(
        override val name: String,
        val drive: DriveSongFile,
        val restoring: Boolean
    ) : PlannedItem

    /** Macro Bar's own, unmodified copy exists but the Drive file changed: replace only it. */
    data class Replace(
        override val name: String,
        val drive: DriveSongFile,
        val existing: FolderEntry,
        val record: SyncedSongRecord
    ) : PlannedItem

    data class NoAction(
        override val name: String,
        val outcome: SyncOutcome,
        val detail: String
    ) : PlannedItem
}

/**
 * Decides, per Drive file, whether it is new, changed, or already synced, enforcing the
 * Koala Sync safety rules:
 * - Never touch a local song Macro Bar did not itself create (or that changed since it did).
 * - Replace only songs Macro Bar previously synced whose Drive copy changed.
 */
object KoalaSyncPlanner {

    fun plan(
        driveFiles: List<DriveSongFile>,
        localEntries: List<FolderEntry>,
        records: List<SyncedSongRecord>
    ): List<PlannedItem> {
        val localByName = localEntries.groupBy { it.name.lowercase() }
        val recordByName = records.associateBy { it.localName.lowercase() }
        val result = mutableListOf<PlannedItem>()

        // Drive allows several files with the same name; only the newest one is used.
        val byName = driveFiles.groupBy { it.name.lowercase() }
        for ((_, group) in byName.toSortedMap()) {
            val sorted = group.sortedByDescending { it.modifiedTime.orEmpty() }
            val chosen = sorted.first()
            sorted.drop(1).forEach { older ->
                result += PlannedItem.NoAction(
                    older.name,
                    SyncOutcome.SKIPPED,
                    "duplicate name in Drive (id ${older.id.take(10)}…); newest copy used instead"
                )
            }
            result += planOne(chosen, localByName[chosen.name.lowercase()].orEmpty(), recordByName[chosen.name.lowercase()])
        }
        return result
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

        if (record == null) {
            return PlannedItem.NoAction(
                drive.name,
                SyncOutcome.SKIPPED,
                "skipped, already exists" +
                    (if (local.name != drive.name) " as '${local.name}'" else "") +
                    " (not created by Macro Bar)"
            )
        }

        ownershipProblem(local, record)?.let { problem ->
            return PlannedItem.NoAction(
                drive.name,
                SyncOutcome.SKIPPED,
                "skipped, already exists and $problem since Macro Bar synced it; not overwriting"
            )
        }

        if (local.name != drive.name) {
            // Same name ignoring case; we only ever write the exact Drive name.
            return PlannedItem.NoAction(
                drive.name,
                SyncOutcome.SKIPPED,
                "skipped, Koala has '${local.name}' (different letter case)"
            )
        }

        return if (sameContent(drive, record)) {
            PlannedItem.NoAction(drive.name, SyncOutcome.ALREADY_SYNCED, "already synced")
        } else {
            PlannedItem.Replace(drive.name, drive, local, record)
        }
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
