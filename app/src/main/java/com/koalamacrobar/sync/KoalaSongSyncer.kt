package com.koalamacrobar.sync

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.withTimeout
import java.io.File
import java.io.IOException
import java.security.MessageDigest
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone

/** Persistence for what Macro Bar itself has written into a given songs folder. */
interface SyncRecordStore {
    fun records(folderKey: String): List<SyncedSongRecord>
    fun upsert(record: SyncedSongRecord)
    fun pendingPartials(folderKey: String): Set<String>
    fun addPendingPartial(folderKey: String, name: String)
    fun removePendingPartial(folderKey: String, name: String)
}

private class SyncFailure(message: String) : Exception(message)

/**
 * Pulls `.koala` songs from Drive into Koala's songs folder and uploads local `INSTRUCTIONS` pad
 * audio to Drive `instructions-inbox`.
 *
 * Execution order (upload-first canonical hot-swap):
 * 1. Drive auth check.
 * 2. Local Koala songs folder listing + cleanup of Macro Bar's own interrupted `.partial` files.
 * 3. **Upload-first**: scan local `.koala` songs for `INSTRUCTIONS` pad audio and upload to Drive
 *    `Agent Bridge/instructions-inbox/` BEFORE any local canonical song is replaced. Upload errors
 *    are diagnosed and reported without blocking downloads/replaces.
 * 4. List Drive `.koala` files (deduped by canonical name, newest `modifiedTime` wins).
 * 5. Download new songs and replace tracked Mark-published canonical songs in place even if the
 *    local copy was modified. Foreign songs (not tracked as Mark-published) are never overwritten.
 *    If a modified canonical copy has edits beyond the `INSTRUCTIONS` pad (or un-uploaded
 *    `INSTRUCTIONS` audio), a verified timestamped backup (`<Song>-backup-YYYYMMDD-HHMM.koala`)
 *    is created in Koala's songs folder BEFORE replacing the canonical file.
 *
 * Write protocol per file: verify source bytes → create `<name>.partial` → write + verify byte
 * count → rename to `<name>` (falling back to direct write if rename is unsupported).
 */
class KoalaSongSyncer(
    private val folder: KoalaSongsFolder,
    private val source: KoalaSongSource,
    private val store: SyncRecordStore,
    private val folderKey: String,
    private val cacheDir: File,
    private val clock: () -> Long = System::currentTimeMillis,
    private val timeZone: TimeZone = TimeZone.getDefault(),
    private val authTimeoutMs: Long = KoalaSyncConstants.AUTH_TIMEOUT_MS,
    private val listTimeoutMs: Long = KoalaSyncConstants.LIST_TIMEOUT_MS,
    private val downloadTimeoutMs: Long = KoalaSyncConstants.DOWNLOAD_TIMEOUT_MS,
    private val instructionsTarget: InstructionsUploadTarget? = null,
    private val instructionStore: InstructionUploadStore? = null,
    private val deviceName: String = "Android",
    private val appVersion: String? = null,
    private val uploadTimeoutMs: Long = KoalaSyncConstants.UPLOAD_TIMEOUT_MS,
    private val handoffStore: CurrentSongHandoffStore? = null,
    private val log: (String) -> Unit = {}
) {

    suspend fun run(): SyncReport {
        val startedAt = clock()
        val items = mutableListOf<SyncItemResult>()

        // Phase 1: Drive auth check.
        log("Auth: checking Drive access token…")
        try {
            runTimed(authTimeoutMs, "Drive auth") { source.checkAuth() }
            log("Auth: OK")
        } catch (e: CancellationException) {
            throw e
        } catch (t: Throwable) {
            return fatal(startedAt, "Drive auth failed: ${describeThrowable(t)}", t)
        }

        // Phase 2: Local Koala songs folder listing.
        log("Koala folder: listing songs…")
        val initialListing = try {
            folder.listChildren()
        } catch (t: Throwable) {
            return fatal(startedAt, "Could not list Koala's songs folder: ${describeThrowable(t)}", t)
        }
        val local = cleanUpPendingPartials(initialListing)
        log("Koala folder: ${local.size} entr${if (local.size == 1) "y" else "ies"}")

        // Phase 3 (Upload-first): Scan local Koala songs for INSTRUCTIONS pad audio and upload
        // to Drive instructions-inbox BEFORE any canonical song is replaced in place.
        // Never blocks or invalidates Drive downloads if upload fails.
        val uploadRunResult = if (instructionsTarget != null && instructionStore != null) {
            log("Instructions: scanning Koala/songs for INSTRUCTIONS pads (upload-first)…")
            try {
                val uploader = KoalaInstructionsUploader(
                    folder = folder,
                    target = instructionsTarget,
                    store = instructionStore,
                    folderKey = folderKey,
                    cacheDir = cacheDir,
                    deviceName = deviceName,
                    appVersion = appVersion,
                    clock = clock,
                    uploadTimeoutMs = uploadTimeoutMs,
                    log = log
                )
                uploader.run(
                    localEntries = local,
                    syncedRecords = store.records(folderKey)
                )
            } catch (e: CancellationException) {
                throw e
            } catch (t: Throwable) {
                val diagnosed = KoalaInstructionsUploader.diagnoseUploadError(t)
                log("Instructions upload error: $diagnosed")
                InstructionsUploadRunResult(emptyList(), error = diagnosed)
            }
        } else {
            InstructionsUploadRunResult(emptyList())
        }
        val uploadOutcomeBySong = uploadRunResult.items.associate {
            it.songName.lowercase(Locale.US) to it.outcome
        }

        // Phase 4: List Drive .koala files.
        log("Drive: listing .koala files…")
        val driveFiles = try {
            runTimed(listTimeoutMs, "Drive file list") { source.listSongs() }
        } catch (e: CancellationException) {
            throw e
        } catch (t: Throwable) {
            return fatal(startedAt, "Could not list Drive folder: ${describeThrowable(t)}", t)
        }
        log("Drive: ${driveFiles.size} .koala file(s) found")

        // Phase 5: Plan & execute per Drive file.
        val plan = KoalaSyncPlanner.plan(driveFiles, local, store.records(folderKey))
        val knownLocalNamesLower = local.map { it.name.lowercase(Locale.US) }.toMutableSet()
        val handoff = handoffStore?.load()
        for (item in plan) {
            val handoffDrive = driveFiles
                .filter { handoff != null && it.name.equals(handoff.record.songName, ignoreCase = true) }
                .let { KoalaSyncPlanner.sortDriveDuplicatesNewestFirst(it).firstOrNull() }
            val result = if (handoff != null && handoffDrive != null &&
                item.name.equals(handoff.record.songName, ignoreCase = true) &&
                item !is PlannedItem.Download
            ) {
                executeHandoffMerge(handoff, handoffDrive, local, knownLocalNamesLower)
            } else when (item) {
                is PlannedItem.NoAction -> SyncItemResult(item.name, item.outcome, item.detail)
                is PlannedItem.Download -> executeDownload(
                    drive = item.drive,
                    local = local,
                    restoring = item.restoring,
                    knownLocalNamesLower = knownLocalNamesLower
                )
                is PlannedItem.Replace -> executeReplace(
                    item = item,
                    local = local,
                    knownLocalNamesLower = knownLocalNamesLower,
                    uploadOutcome = uploadOutcomeBySong[item.name.lowercase(Locale.US)]
                )
            }
            log("${result.outcome.name.lowercase()}: ${result.name} — ${result.detail}")
            items += result
        }

        val report = SyncReport(
            startedAtMs = startedAt,
            finishedAtMs = clock(),
            driveFileCount = driveFiles.size,
            items = items,
            uploadItems = uploadRunResult.items,
            uploadError = uploadRunResult.error
        )
        val uploadedCount = report.uploadNamed(InstructionUploadOutcome.UPLOADED).size
        val uploadFailedCount = report.uploadNamed(InstructionUploadOutcome.FAILED).size
        val backupCount = report.items.count { it.backupFileName != null }
        log(
            "Sync done: ${report.named(SyncOutcome.DOWNLOADED).size} downloaded, " +
                "${report.named(SyncOutcome.REPLACED).size} replaced" +
                (if (backupCount > 0) " ($backupCount backup${if (backupCount == 1) "" else "s"})" else "") +
                ", ${report.named(SyncOutcome.ALREADY_SYNCED).size} already synced, " +
                "${report.named(SyncOutcome.SKIPPED).size} skipped, " +
                "${report.named(SyncOutcome.FAILED).size} failed, " +
                "$uploadedCount instructions uploaded" +
                (if (uploadFailedCount > 0) ", $uploadFailedCount upload failed" else "") +
                (if (report.uploadError != null) " (upload error)" else "")
        )
        return report
    }

    private suspend fun <T> runTimed(timeoutMs: Long, label: String, block: suspend () -> T): T {
        return try {
            withTimeout(timeoutMs) { block() }
        } catch (e: TimeoutCancellationException) {
            val seconds = (timeoutMs + 999L) / 1000L
            throw IOException("$label timed out after ${seconds}s", e)
        }
    }

    private fun fatal(startedAt: Long, message: String, cause: Throwable? = null): SyncReport {
        log("ERROR: $message")
        return SyncReport(startedAt, clock(), 0, emptyList(), fatalError = message).also {
            if (cause != null) lastFatalCause = cause
        }
    }

    /** The exception behind the last fatal error, so the UI can offer auth recovery. */
    var lastFatalCause: Throwable? = null
        private set

    /**
     * Deletes `.partial` files that Macro Bar itself created in an earlier interrupted sync.
     * Only names recorded as pending are touched; any other `.partial` file is left alone.
     */
    private fun cleanUpPendingPartials(listing: List<FolderEntry>): List<FolderEntry> {
        val pending = store.pendingPartials(folderKey)
        if (pending.isEmpty()) return listing
        val remaining = listing.toMutableList()
        for (name in pending) {
            val entry = listing.firstOrNull { it.name == name && !it.isDirectory }
            if (entry == null) {
                store.removePendingPartial(folderKey, name)
                continue
            }
            try {
                folder.delete(entry.documentId)
                remaining.remove(entry)
                store.removePendingPartial(folderKey, name)
                log("cleaned up leftover '$name' from an interrupted sync")
            } catch (t: Throwable) {
                log("could not delete leftover '$name': ${describeThrowable(t)}")
            }
        }
        return remaining
    }

    private suspend fun executeDownload(
        drive: DriveSongFile,
        local: List<FolderEntry>,
        restoring: Boolean,
        knownLocalNamesLower: MutableSet<String>
    ): SyncItemResult {
        val expectedSize = drive.size ?: return SyncItemResult(drive.name, SyncOutcome.SKIPPED, "Drive size unknown")
        val notes = mutableListOf<String>()
        cacheDir.mkdirs()
        val cacheFile = File(cacheDir, "dl-" + drive.id.replace(Regex("[^A-Za-z0-9_-]"), "_") + ".tmp")
        try {
            downloadAndVerifyToCache(drive, cacheFile, expectedSize, actionVerb = "Downloading")

            log("Writing ${drive.name} to Koala/songs…")
            val finalDocId = writeVerified(drive.name, cacheFile, expectedSize, existing = null, local = local, notes = notes)
            knownLocalNamesLower += drive.name.lowercase(Locale.US)

            val entry = recordCanonicalOwnership(drive, finalDocId, cacheFile, expectedSize)

            val base = if (restoring) {
                "restored (Macro Bar synced it before but it was missing from Koala)"
            } else {
                "new"
            }
            return SyncItemResult(
                name = entry.name,
                outcome = SyncOutcome.DOWNLOADED,
                detail = (listOf("$base, ${formatBytes(expectedSize)}") + notes).joinToString("; "),
                driveModifiedTime = drive.modifiedTime
            )
        } catch (e: CancellationException) {
            throw e
        } catch (f: SyncFailure) {
            return SyncItemResult(drive.name, SyncOutcome.FAILED, (listOf(f.message.orEmpty()) + notes).joinToString("; "))
        } catch (t: Throwable) {
            return SyncItemResult(drive.name, SyncOutcome.FAILED, (listOf(describeThrowable(t)) + notes).joinToString("; "))
        } finally {
            cacheFile.delete()
        }
    }

    private sealed interface LocalBackupDecision {
        data object NoBackupNeeded : LocalBackupDecision
        data object InstructionsOnlyUploaded : LocalBackupDecision
        data class BackupRequired(
            val reason: String,
            val localFile: File,
            val localSize: Long
        ) : LocalBackupDecision
    }

    private suspend fun executeReplace(
        item: PlannedItem.Replace,
        local: List<FolderEntry>,
        knownLocalNamesLower: MutableSet<String>,
        uploadOutcome: InstructionUploadOutcome?
    ): SyncItemResult {
        val drive = item.drive
        val existing = item.existing
        val expectedSize = drive.size ?: return SyncItemResult(drive.name, SyncOutcome.SKIPPED, "Drive size unknown")
        val notes = mutableListOf<String>()
        cacheDir.mkdirs()
        val safeId = drive.id.replace(Regex("[^A-Za-z0-9_-]"), "_")
        val cacheFile = File(cacheDir, "dl-$safeId.tmp")
        val localSnapshotFile = File(cacheDir, "backup-src-$safeId.tmp")
        try {
            // 1. Download Mark's new revision to app cache and verify before touching Koala's folder.
            downloadAndVerifyToCache(drive, cacheFile, expectedSize, actionVerb = "Downloading replacement")

            // 2. If the canonical song was modified locally, inspect whether a timestamped backup
            //    is required before replacing it in place.
            val backupDecision = inspectLocalBeforeReplace(
                item = item,
                localSnapshotFile = localSnapshotFile,
                uploadOutcome = uploadOutcome
            )

            var createdBackupName: String? = null
            if (backupDecision is LocalBackupDecision.BackupRequired) {
                val backupName = buildBackupFileName(
                    songName = drive.name,
                    epochMs = clock(),
                    existingNamesLower = knownLocalNamesLower,
                    timeZone = timeZone
                )
                log("Backing up modified canonical '${existing.name}' -> '$backupName' (${backupDecision.reason})…")
                try {
                    writeVerified(
                        targetName = backupName,
                        cacheFile = backupDecision.localFile,
                        expectedSize = backupDecision.localSize,
                        existing = null,
                        local = local,
                        notes = notes
                    )
                    knownLocalNamesLower += backupName.lowercase(Locale.US)
                    createdBackupName = backupName
                    log("Backup created: $backupName (${formatBytes(backupDecision.localSize)})")
                } catch (f: SyncFailure) {
                    throw SyncFailure("could not create backup '$backupName' before replacing: ${f.message}")
                }
            }

            // 3. Replace canonical copy in place.
            log("Writing ${drive.name} to Koala/songs…")
            val finalDocId = writeVerified(drive.name, cacheFile, expectedSize, existing = existing, local = local, notes = notes)
            knownLocalNamesLower += drive.name.lowercase(Locale.US)

            // 4. Update canonical ownership record + non-instruction hash + baseline INSTRUCTIONS hash.
            recordCanonicalOwnership(drive, finalDocId, cacheFile, expectedSize)

            val base = when {
                createdBackupName != null ->
                    "replaced modified canonical (backup: $createdBackupName)"
                backupDecision is LocalBackupDecision.InstructionsOnlyUploaded ->
                    "replaced modified canonical (INSTRUCTIONS uploaded)"
                item.localModificationReason != null ->
                    "replaced modified canonical copy"
                else ->
                    "changed in Drive; replaced Macro Bar's copy"
            }
            return SyncItemResult(
                name = drive.name,
                outcome = SyncOutcome.REPLACED,
                detail = (listOf("$base, ${formatBytes(expectedSize)}") + notes).joinToString("; "),
                driveModifiedTime = drive.modifiedTime,
                backupFileName = createdBackupName
            )
        } catch (e: CancellationException) {
            throw e
        } catch (f: SyncFailure) {
            return SyncItemResult(drive.name, SyncOutcome.FAILED, (listOf(f.message.orEmpty()) + notes).joinToString("; "))
        } catch (t: Throwable) {
            return SyncItemResult(drive.name, SyncOutcome.FAILED, (listOf(describeThrowable(t)) + notes).joinToString("; "))
        } finally {
            cacheFile.delete()
            localSnapshotFile.delete()
        }
    }

    /**
     * Return leg of current-song handoff: three-way merge base (handoff copy) / yours
     * (phone now) / mine (Mark's Drive return). Always timestamped backup of yours first;
     * conflicts keep yours, mine preserved as -mark-alt song + in-song alternates.
     */
    private suspend fun executeHandoffMerge(
        handoff: HandoffCapture,
        drive: DriveSongFile,
        local: List<FolderEntry>,
        knownLocalNamesLower: MutableSet<String>
    ): SyncItemResult {
        val existing = local.firstOrNull {
            it.name.equals(handoff.record.songName, ignoreCase = true) && !it.isDirectory
        } ?: return SyncItemResult(drive.name, SyncOutcome.SKIPPED, "handoff song missing locally")
        val expectedSize = drive.size
            ?: return SyncItemResult(drive.name, SyncOutcome.SKIPPED, "Drive size unknown")
        val notes = mutableListOf<String>()
        cacheDir.mkdirs()
        val safeId = drive.id.replace(Regex("[^A-Za-z0-9_-]"), "_")
        val mineFile = File(cacheDir, "handoff-mine-$safeId.tmp")
        val yoursFile = File(cacheDir, "handoff-yours-$safeId.tmp")
        val mergedFile = File(cacheDir, "handoff-merged-$safeId.tmp")
        try {
            downloadAndVerifyToCache(drive, mineFile, expectedSize, actionVerb = "Downloading Mark's return")
            val (yoursSize, _) = copyLocalWithMd5(existing.documentId, yoursFile)
            val backupName = buildBackupFileName(drive.name, clock(), knownLocalNamesLower, timeZone)
            writeVerified(backupName, yoursFile, yoursSize, existing = null, local = local, notes = notes)
            knownLocalNamesLower += backupName.lowercase(Locale.US)

            val report = KoalaThreeWayMerge.merge(handoff.baseFile, yoursFile, mineFile, mergedFile)
            var altName: String? = null
            if (report.conflicts.isNotEmpty()) {
                val stamp = SimpleDateFormat("yyyyMMdd-HHmmss", Locale.US)
                    .apply { timeZone = this@KoalaSongSyncer.timeZone }.format(Date(clock()))
                altName = drive.name.dropLast(KoalaSyncConstants.SONG_EXTENSION.length) +
                    "-mark-alt-$stamp" + KoalaSyncConstants.SONG_EXTENSION
                writeVerified(altName, mineFile, expectedSize, existing = null, local = local, notes = notes)
                knownLocalNamesLower += altName.lowercase(Locale.US)
            }
            val mergedSize = mergedFile.length()
            val finalDocId = writeVerified(drive.name, mergedFile, mergedSize, existing, local, notes)
            recordCanonicalOwnership(drive, finalDocId, mergedFile, mergedSize)
            handoffStore?.clear()
            val detail = buildString {
                append("three-way merge (backup: $backupName")
                if (altName != null) append(", Mark alternate: $altName")
                append("); applied Mark: ${report.appliedMine.size}, kept yours: ${report.keptYours.size}")
                if (report.conflicts.isNotEmpty()) {
                    append("; conflicts kept yours: ${report.conflicts.joinToString()}")
                }
                if (notes.isNotEmpty()) append("; " + notes.joinToString("; "))
            }
            log(detail)
            return SyncItemResult(drive.name, SyncOutcome.REPLACED, detail, drive.modifiedTime, backupName)
        } catch (e: CancellationException) {
            throw e
        } catch (f: SyncFailure) {
            return SyncItemResult(drive.name, SyncOutcome.FAILED, f.message.orEmpty())
        } catch (t: Throwable) {
            return SyncItemResult(drive.name, SyncOutcome.FAILED, describeThrowable(t))
        } finally {
            mineFile.delete(); yoursFile.delete(); mergedFile.delete()
        }
    }

    private fun inspectLocalBeforeReplace(
        item: PlannedItem.Replace,
        localSnapshotFile: File,
        uploadOutcome: InstructionUploadOutcome?
    ): LocalBackupDecision {
        if (item.localModificationReason == null) {
            return LocalBackupDecision.NoBackupNeeded
        }

        val (localSize, localMd5) = try {
            copyLocalWithMd5(item.existing.documentId, localSnapshotFile)
        } catch (_: UnsupportedOperationException) {
            log("Note: songs folder does not support reading local file for diff/backup inspection")
            return LocalBackupDecision.NoBackupNeeded
        } catch (t: Throwable) {
            throw SyncFailure("could not read modified local copy before replacing: ${describeThrowable(t)}")
        }

        // Metadata/timestamp changed, but exact bytes match last synced Drive copy.
        val recordMd5 = item.record.driveMd5
        if (!recordMd5.isNullOrBlank() && localMd5.equals(recordMd5, ignoreCase = true)) {
            return LocalBackupDecision.NoBackupNeeded
        }

        val baselineNonInstrHash = item.record.nonInstructionContentHash
        val localNonInstrHash = KoalaSongDiff.computeNonInstructionHash(localSnapshotFile)

        val onlyInstructionsModified = baselineNonInstrHash != null &&
            localNonInstrHash != null &&
            localNonInstrHash == baselineNonInstrHash

        if (!onlyInstructionsModified) {
            return LocalBackupDecision.BackupRequired(
                reason = "local edits beyond INSTRUCTIONS pad",
                localFile = localSnapshotFile,
                localSize = localSize
            )
        }

        // Only the INSTRUCTIONS pad changed. If uploaded (now or previously), no backup is needed.
        if (uploadOutcome == InstructionUploadOutcome.UPLOADED ||
            uploadOutcome == InstructionUploadOutcome.UNCHANGED
        ) {
            return LocalBackupDecision.InstructionsOnlyUploaded
        }

        // Verify whether the local INSTRUCTIONS pad actually holds un-uploaded non-silent audio.
        val tempAudio = File(cacheDir, "check-instr-${System.nanoTime()}.tmp")
        try {
            return when (val extracted = KoalaInstructionsExtractor.extract(localSnapshotFile, tempAudio)) {
                InstructionExtractionResult.NoInstructionsPad,
                is InstructionExtractionResult.EmptyAudio -> LocalBackupDecision.NoBackupNeeded
                is InstructionExtractionResult.ExtractedAudio -> {
                    val existingInstrRec = instructionStore?.instructionRecords(folderKey)
                        ?.firstOrNull { it.songName.equals(item.name, ignoreCase = true) }
                    if (existingInstrRec?.audioMd5 != null &&
                        existingInstrRec.audioMd5.equals(extracted.audioMd5, ignoreCase = true)
                    ) {
                        LocalBackupDecision.NoBackupNeeded
                    } else {
                        LocalBackupDecision.BackupRequired(
                            reason = "un-uploaded local INSTRUCTIONS recording",
                            localFile = localSnapshotFile,
                            localSize = localSize
                        )
                    }
                }
                is InstructionExtractionResult.FallbackWholeSong,
                is InstructionExtractionResult.ParseError -> LocalBackupDecision.BackupRequired(
                    reason = "un-uploaded local INSTRUCTIONS recording",
                    localFile = localSnapshotFile,
                    localSize = localSize
                )
            }
        } finally {
            runCatching { tempAudio.delete() }
        }
    }

    private fun copyLocalWithMd5(documentId: String, dest: File): Pair<Long, String> {
        dest.parentFile?.mkdirs()
        val digest = MessageDigest.getInstance("MD5")
        var total = 0L
        folder.openInputStream(documentId).use { input ->
            dest.outputStream().use { output ->
                val buf = ByteArray(64 * 1024)
                while (true) {
                    val n = input.read(buf)
                    if (n < 0) break
                    digest.update(buf, 0, n)
                    output.write(buf, 0, n)
                    total += n
                }
            }
        }
        val md5 = digest.digest().joinToString("") { "%02x".format(it) }
        return total to md5
    }

    private suspend fun downloadAndVerifyToCache(
        drive: DriveSongFile,
        cacheFile: File,
        expectedSize: Long,
        actionVerb: String
    ) {
        log("$actionVerb ${drive.name} (${formatBytes(expectedSize)})…")
        val downloaded = try {
            runTimed(downloadTimeoutMs, "Download ${drive.name}") {
                source.download(drive, cacheFile)
            }
        } catch (e: CancellationException) {
            throw e
        } catch (t: Throwable) {
            throw SyncFailure("download failed: ${describeThrowable(t)}")
        }
        if (downloaded != expectedSize || cacheFile.length() != expectedSize) {
            throw SyncFailure("download size $downloaded bytes does not match Drive size $expectedSize")
        }
        drive.md5Checksum?.takeIf { it.isNotBlank() }?.let { expectedMd5 ->
            val actual = md5Hex(cacheFile)
            if (!actual.equals(expectedMd5, ignoreCase = true)) {
                throw SyncFailure("download MD5 $actual does not match Drive MD5 $expectedMd5")
            }
        }
    }

    private fun recordCanonicalOwnership(
        drive: DriveSongFile,
        finalDocId: String,
        cacheFile: File,
        expectedSize: Long
    ): FolderEntry {
        val entry = runCatching { folder.listChildren() }.getOrNull()
            ?.let { list -> list.firstOrNull { it.documentId == finalDocId } ?: list.firstOrNull { it.name == drive.name } }
            ?: throw SyncFailure("written file is not visible in the songs folder listing")
        val nonInstructionHash = KoalaSongDiff.computeNonInstructionHash(cacheFile)
        store.upsert(
            SyncedSongRecord(
                folderKey = folderKey,
                localName = drive.name,
                documentId = entry.documentId,
                driveFileId = drive.id,
                driveName = drive.name,
                driveMd5 = drive.md5Checksum ?: md5Hex(cacheFile),
                driveModifiedTime = drive.modifiedTime,
                driveSize = expectedSize,
                localSize = entry.size ?: expectedSize,
                localLastModified = entry.lastModified,
                syncedAtMs = clock(),
                nonInstructionContentHash = nonInstructionHash
            )
        )
        // Record any baseline INSTRUCTIONS pad audio MD5 from Mark's freshly downloaded song
        // so future non-instruction edits in Koala don't falsely upload Mark's placeholder pad.
        if (instructionStore != null) {
            KoalaInstructionsUploader.recordDownloadedBaseline(
                store = instructionStore,
                folderKey = folderKey,
                entry = entry,
                downloadedCacheFile = cacheFile,
                cacheDir = cacheDir
            )
        }
        return entry
    }

    /** Returns the final document ID. Throws [SyncFailure] after cleaning up on any problem. */
    private fun writeVerified(
        targetName: String,
        cacheFile: File,
        expectedSize: Long,
        existing: FolderEntry?,
        local: List<FolderEntry>,
        notes: MutableList<String>
    ): String {
        val partialName = targetName + KoalaSyncConstants.PARTIAL_SUFFIX
        local.firstOrNull { it.name.equals(partialName, ignoreCase = true) }?.let {
            throw SyncFailure("'${it.name}' already exists and was not created by Macro Bar; not touching it")
        }

        // Partial: create → write → verify.
        store.addPendingPartial(folderKey, partialName)
        val partial = try {
            folder.createFile(partialName, KoalaSyncConstants.WRITE_MIME_TYPE)
        } catch (t: Throwable) {
            store.removePendingPartial(folderKey, partialName)
            throw SyncFailure("could not create '$partialName': ${describeThrowable(t)}")
        }
        val partialActualName = partial.displayName ?: runCatching { folder.displayName(partial.documentId) }.getOrNull()
        if (partialActualName != null && partialActualName != partialName) {
            // Track the actual name so an interrupted run can still clean it up.
            store.addPendingPartial(folderKey, partialActualName)
            store.removePendingPartial(folderKey, partialName)
            notes += "provider named the temp file '$partialActualName'"
        }
        val trackedPartialName = partialActualName ?: partialName

        try {
            writeAndVerify(partial.documentId, cacheFile, expectedSize, "temp file")
        } catch (f: SyncFailure) {
            cleanUpPartial(partial.documentId, trackedPartialName, notes)
            throw f
        }

        // Replace: remove previous canonical copy only after the replacement partial is verified.
        if (existing != null) {
            try {
                folder.delete(existing.documentId)
            } catch (t: Throwable) {
                cleanUpPartial(partial.documentId, trackedPartialName, notes)
                throw SyncFailure("could not remove the previous copy: ${describeThrowable(t)}")
            }
        }
        val previousRemovedNote = if (existing != null) " (previous copy was already removed; next sync will re-download)" else ""

        // Rename partial → final, or fall back to writing the final name directly.
        val finalDocId = try {
            folder.rename(partial.documentId, targetName).also {
                store.removePendingPartial(folderKey, trackedPartialName)
            }
        } catch (renameError: Throwable) {
            notes += "rename unsupported (${describeThrowable(renameError)}); wrote final name directly"
            try {
                folder.delete(partial.documentId)
                store.removePendingPartial(folderKey, trackedPartialName)
            } catch (t: Throwable) {
                throw SyncFailure(
                    "rename failed and the temp file '$trackedPartialName' could not be deleted: " +
                        describeThrowable(t) + previousRemovedNote
                )
            }
            val direct = try {
                folder.createFile(targetName, KoalaSyncConstants.WRITE_MIME_TYPE)
            } catch (t: Throwable) {
                throw SyncFailure("could not create '$targetName': ${describeThrowable(t)}$previousRemovedNote")
            }
            try {
                writeAndVerify(direct.documentId, cacheFile, expectedSize, "final file")
            } catch (f: SyncFailure) {
                val removed = runCatching { folder.delete(direct.documentId) }.isSuccess
                throw SyncFailure(
                    f.message +
                        (if (removed) " (incomplete file removed)" else " (incomplete file could NOT be removed)") +
                        previousRemovedNote
                )
            }
            direct.documentId
        }

        // Exact name check: some providers append an extension based on MIME type.
        val finalName = runCatching { folder.displayName(finalDocId) }.getOrNull()
            ?: runCatching { folder.listChildren().firstOrNull { it.documentId == finalDocId }?.name }.getOrNull()
        if (finalName != targetName) {
            val removed = runCatching { folder.delete(finalDocId) }.isSuccess
            throw SyncFailure(
                "provider changed the file name to '${finalName ?: "<unknown>"}' instead of '$targetName'" +
                    (if (removed) " (removed it)" else " (could NOT remove it)") + previousRemovedNote
            )
        }
        return finalDocId
    }

    private fun writeAndVerify(documentId: String, cacheFile: File, expectedSize: Long, label: String) {
        val written = try {
            cacheFile.inputStream().use { folder.write(documentId, it) }
        } catch (t: Throwable) {
            throw SyncFailure("writing $label failed: ${describeThrowable(t)}")
        }
        if (written != expectedSize) {
            throw SyncFailure("wrote $written bytes to $label but expected $expectedSize")
        }
        val readBack = runCatching { folder.readBackSize(documentId) }
        val reported = runCatching { folder.reportedSize(documentId) }.getOrNull()
        val verifiedSize = readBack.getOrNull() ?: reported
            ?: throw SyncFailure(
                "could not verify $label size (read-back: " +
                    readBack.exceptionOrNull()?.let { describeThrowable(it) } + ", provider size not reported)"
            )
        if (verifiedSize != expectedSize) {
            throw SyncFailure("$label size is $verifiedSize bytes but expected $expectedSize")
        }
    }

    private fun cleanUpPartial(documentId: String, name: String, notes: MutableList<String>) {
        try {
            folder.delete(documentId)
            store.removePendingPartial(folderKey, name)
            notes += "temp file removed"
        } catch (t: Throwable) {
            notes += "temp file '$name' could NOT be removed (${describeThrowable(t)}); will retry cleanup on next sync"
        }
    }

    companion object {
        /**
         * Builds a collision-safe timestamped backup filename in Koala's songs folder:
         * `<SongBase>-backup-YYYYMMDD-HHMM.koala` (adding seconds / numeric suffix if that exact
         * backup filename already exists).
         */
        internal fun buildBackupFileName(
            songName: String,
            epochMs: Long,
            existingNamesLower: Set<String> = emptySet(),
            timeZone: TimeZone = TimeZone.getDefault()
        ): String {
            val base = if (songName.endsWith(KoalaSyncConstants.SONG_EXTENSION, ignoreCase = true)) {
                songName.dropLast(KoalaSyncConstants.SONG_EXTENSION.length)
            } else {
                songName
            }.ifBlank { "song" }

            val minuteFmt = SimpleDateFormat("yyyyMMdd-HHmm", Locale.US).apply { this.timeZone = timeZone }
            val minuteStamp = minuteFmt.format(Date(epochMs))
            val primary = "$base${KoalaSyncConstants.BACKUP_INFIX}$minuteStamp${KoalaSyncConstants.SONG_EXTENSION}"
            if (primary.lowercase(Locale.US) !in existingNamesLower) {
                return primary
            }

            val secondFmt = SimpleDateFormat("yyyyMMdd-HHmmss", Locale.US).apply { this.timeZone = timeZone }
            val secondStamp = secondFmt.format(Date(epochMs))
            val withSeconds = "$base${KoalaSyncConstants.BACKUP_INFIX}$secondStamp${KoalaSyncConstants.SONG_EXTENSION}"
            if (withSeconds.lowercase(Locale.US) !in existingNamesLower) {
                return withSeconds
            }

            var suffix = 2
            while (true) {
                val numbered = "$base${KoalaSyncConstants.BACKUP_INFIX}$secondStamp-$suffix${KoalaSyncConstants.SONG_EXTENSION}"
                if (numbered.lowercase(Locale.US) !in existingNamesLower) {
                    return numbered
                }
                suffix++
            }
        }

        fun md5Hex(file: File): String {
            val digest = MessageDigest.getInstance("MD5")
            file.inputStream().use { input ->
                val buf = ByteArray(64 * 1024)
                while (true) {
                    val n = input.read(buf)
                    if (n < 0) break
                    digest.update(buf, 0, n)
                }
            }
            return digest.digest().joinToString("") { "%02x".format(it) }
        }

        fun formatBytes(bytes: Long): String = when {
            bytes >= 1024L * 1024L -> String.format("%.1f MB", bytes / (1024.0 * 1024.0))
            bytes >= 1024L -> String.format("%.1f KB", bytes / 1024.0)
            else -> "$bytes B"
        }
    }
}
