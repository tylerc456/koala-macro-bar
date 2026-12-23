package com.koalamacrobar.sync

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.withTimeout
import java.io.File
import java.io.IOException
import java.security.MessageDigest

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
 * Pulls `.koala` songs from Drive into Koala's songs folder.
 *
 * Write protocol per song: download to app cache and verify size (and MD5 when Drive provides
 * one) → create `<name>.partial` → write + verify byte count → rename to `<name>`. If rename is
 * unsupported: delete the partial, write `<name>` directly, verify again. Any failure cleans up
 * what Macro Bar created and reports the song as failed.
 */
class KoalaSongSyncer(
    private val folder: KoalaSongsFolder,
    private val source: KoalaSongSource,
    private val store: SyncRecordStore,
    private val folderKey: String,
    private val cacheDir: File,
    private val clock: () -> Long = System::currentTimeMillis,
    private val authTimeoutMs: Long = KoalaSyncConstants.AUTH_TIMEOUT_MS,
    private val listTimeoutMs: Long = KoalaSyncConstants.LIST_TIMEOUT_MS,
    private val downloadTimeoutMs: Long = KoalaSyncConstants.DOWNLOAD_TIMEOUT_MS,
    private val instructionsTarget: InstructionsUploadTarget? = null,
    private val instructionStore: InstructionUploadStore? = null,
    private val deviceName: String = "Android",
    private val appVersion: String? = null,
    private val uploadTimeoutMs: Long = KoalaSyncConstants.UPLOAD_TIMEOUT_MS,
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

        // Phase 3: List Drive .koala files.
        log("Drive: listing .koala files…")
        val driveFiles = try {
            runTimed(listTimeoutMs, "Drive file list") { source.listSongs() }
        } catch (e: CancellationException) {
            throw e
        } catch (t: Throwable) {
            return fatal(startedAt, "Could not list Drive folder: ${describeThrowable(t)}", t)
        }
        log("Drive: ${driveFiles.size} .koala file(s) found")

        // Phase 4: Plan & execute per file.
        val plan = KoalaSyncPlanner.plan(driveFiles, local, store.records(folderKey))
        for (item in plan) {
            val result = when (item) {
                is PlannedItem.NoAction -> SyncItemResult(item.name, item.outcome, item.detail)
                is PlannedItem.Download -> execute(item.drive, existing = null, local = local, restoring = item.restoring)
                is PlannedItem.Replace -> execute(item.drive, existing = item.existing, local = local, restoring = false)
            }
            log("${result.outcome.name.lowercase()}: ${result.name} — ${result.detail}")
            items += result
        }

        // Phase 5: Scan Koala songs for INSTRUCTIONS pad audio and upload to Drive instructions-inbox.
        // Never blocks or invalidates Phase 4 downloads if upload fails.
        val uploadRunResult = if (instructionsTarget != null && instructionStore != null) {
            log("Instructions: scanning Koala/songs for INSTRUCTIONS pads…")
            try {
                val refreshedLocal = runCatching { folder.listChildren() }.getOrElse { local }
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
                    localEntries = refreshedLocal,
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
        log(
            "Sync done: ${report.named(SyncOutcome.DOWNLOADED).size} downloaded, " +
                "${report.named(SyncOutcome.REPLACED).size} replaced, " +
                "${report.named(SyncOutcome.ALREADY_SYNCED).size} already synced, " +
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

    private suspend fun execute(
        drive: DriveSongFile,
        existing: FolderEntry?,
        local: List<FolderEntry>,
        restoring: Boolean
    ): SyncItemResult {
        val expectedSize = drive.size ?: return SyncItemResult(drive.name, SyncOutcome.SKIPPED, "Drive size unknown")
        val notes = mutableListOf<String>()
        cacheDir.mkdirs()
        val cacheFile = File(cacheDir, "dl-" + drive.id.replace(Regex("[^A-Za-z0-9_-]"), "_") + ".tmp")
        try {
            // 1. Download to app cache and verify before touching Koala's folder at all.
            val actionVerb = if (existing != null) "Downloading replacement" else "Downloading"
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

            // 2. Write into Koala's songs folder.
            log("Writing ${drive.name} to Koala/songs…")
            val finalDocId = writeVerified(drive.name, cacheFile, expectedSize, existing, local, notes)

            // 3. Record ownership using the provider's own listing values.
            val entry = runCatching { folder.listChildren() }.getOrNull()
                ?.let { list -> list.firstOrNull { it.documentId == finalDocId } ?: list.firstOrNull { it.name == drive.name } }
                ?: throw SyncFailure("written file is not visible in the songs folder listing")
            store.upsert(
                SyncedSongRecord(
                    folderKey = folderKey,
                    localName = drive.name,
                    documentId = entry.documentId,
                    driveFileId = drive.id,
                    driveName = drive.name,
                    driveMd5 = drive.md5Checksum,
                    driveModifiedTime = drive.modifiedTime,
                    driveSize = expectedSize,
                    localSize = entry.size ?: expectedSize,
                    localLastModified = entry.lastModified,
                    syncedAtMs = clock()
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

            val base = when {
                existing != null -> "changed in Drive; replaced Macro Bar's copy"
                restoring -> "restored (Macro Bar synced it before but it was missing from Koala)"
                else -> "new"
            }
            return SyncItemResult(
                name = drive.name,
                outcome = if (existing != null) SyncOutcome.REPLACED else SyncOutcome.DOWNLOADED,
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

        // Replace: remove Macro Bar's previous (verified unmodified) copy only now.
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
            throw SyncFailure("wrote $written bytes to $label but Drive size is $expectedSize")
        }
        val readBack = runCatching { folder.readBackSize(documentId) }
        val reported = runCatching { folder.reportedSize(documentId) }.getOrNull()
        val verifiedSize = readBack.getOrNull() ?: reported
            ?: throw SyncFailure(
                "could not verify $label size (read-back: " +
                    readBack.exceptionOrNull()?.let { describeThrowable(it) } + ", provider size not reported)"
            )
        if (verifiedSize != expectedSize) {
            throw SyncFailure("$label size is $verifiedSize bytes but Drive size is $expectedSize")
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
