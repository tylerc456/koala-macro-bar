package com.koalamacrobar.sync

import com.koalamacrobar.explore.DriveHttpException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.withTimeout
import org.json.JSONObject
import java.io.File
import java.io.IOException
import java.security.MessageDigest
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone

/** Metadata uploaded alongside each instructions audio (or fallback `.koala`) file in Drive. */
data class KoalaInstructionsMetadata(
    val songName: String,
    val modifiedTime: String?,
    val uploadedAt: String,
    val device: String,
    val uploadKind: String,
    val audioFile: String,
    val padLabel: String,
    val padIndex: Int?,
    val sampleId: Int?,
    val audioSize: Long,
    val audioMd5: String,
    val songSize: Long,
    val songMd5: String,
    val appVersion: String? = null,
    val fallbackReason: String? = null
) {
    fun toJson(): String = JSONObject().apply {
        put("song_name", songName)
        if (modifiedTime != null) put("modified_time", modifiedTime) else put("modified_time", JSONObject.NULL)
        put("uploaded_at", uploadedAt)
        put("device", device)
        put("upload_kind", uploadKind)
        put("audio_file", audioFile)
        put("pad_label", padLabel)
        if (padIndex != null) put("pad_index", padIndex)
        if (sampleId != null) put("sample_id", sampleId)
        put("audio_size", audioSize)
        put("audio_md5", audioMd5)
        put("song_size", songSize)
        put("song_md5", songMd5)
        if (!appVersion.isNullOrBlank()) put("app_version", appVersion)
        if (!fallbackReason.isNullOrBlank()) put("fallback_reason", fallbackReason)
    }.toString(2) + "\n"
}

/** Result of the upload phase inside a Koala Sync run. */
data class InstructionsUploadRunResult(
    val items: List<InstructionUploadItemResult>,
    val error: String? = null
)

/**
 * Scans Koala's `songs` folder (read-only) for `.koala` songs containing an `INSTRUCTIONS` pad
 * with non-empty, non-silent audio, extracts the pad audio on-device (falling back to the whole
 * `.koala` if extraction fails), and uploads it plus metadata JSON to Drive's
 * `Agent Bridge/instructions-inbox/` subfolder.
 *
 * Safety invariants:
 * - Read-only against [KoalaSongsFolder]: NEVER creates, writes, renames, or deletes anything
 *   on the phone.
 * - Never uploads untouched songs freshly downloaded by Macro Bar (checked via [SyncedSongRecord]
 *   and downloaded baseline `audioMd5`).
 * - Tracks song name, document ID, size, modified time, song MD5, and audio MD5 locally so
 *   unchanged songs are never re-uploaded.
 * - Uploads audio first, metadata JSON second, and records local state only after both succeed.
 */
class KoalaInstructionsUploader(
    private val folder: KoalaSongsFolder,
    private val target: InstructionsUploadTarget,
    private val store: InstructionUploadStore,
    private val folderKey: String,
    private val cacheDir: File,
    private val deviceName: String = "Android",
    private val appVersion: String? = null,
    private val clock: () -> Long = System::currentTimeMillis,
    private val uploadTimeoutMs: Long = KoalaSyncConstants.UPLOAD_TIMEOUT_MS,
    private val log: (String) -> Unit = {}
) {

    suspend fun run(
        localEntries: List<FolderEntry>,
        syncedRecords: List<SyncedSongRecord>
    ): InstructionsUploadRunResult {
        val candidates = localEntries
            .filter { isCandidateSong(it) }
            .sortedWith(
                compareByDescending<FolderEntry> { it.lastModified ?: Long.MIN_VALUE }
                    .thenBy { it.name.lowercase(Locale.US) }
            )

        if (candidates.isEmpty()) {
            log("Instructions: no local .koala songs to scan")
            return InstructionsUploadRunResult(emptyList())
        }

        val syncedByName = syncedRecords.associateBy { it.localName.lowercase(Locale.US) }
        val existingByName = store.instructionRecords(folderKey)
            .associateBy { it.songName.lowercase(Locale.US) }

        val items = mutableListOf<InstructionUploadItemResult>()
        var inboxFolderId: String? = null
        var inspectedCount = 0
        var skippedFastCount = 0

        for (entry in candidates) {
            val key = entry.name.lowercase(Locale.US)
            val syncedRec = syncedByName[key]
            val existingRec = existingByName[key]

            // Fast path 1: unmodified song that Macro Bar itself downloaded from Mark.
            if (syncedRec != null && KoalaSyncPlanner.ownershipProblem(entry, syncedRec) == null) {
                skippedFastCount++
                continue
            }

            // Fast path 2: already scanned/uploaded and provider metadata is unchanged.
            if (existingRec != null && isMetadataUnchanged(entry, existingRec)) {
                skippedFastCount++
                if (existingRec.uploadedAtMs > 0L) {
                    items += InstructionUploadItemResult(
                        songName = entry.name,
                        outcome = InstructionUploadOutcome.UNCHANGED,
                        detail = "unchanged since last upload"
                    )
                }
                continue
            }

            inspectedCount++
            cacheDir.mkdirs()
            val safeTag = sanitizeSongName(entry.name)
            val tempSongFile = File(cacheDir, "scan-$safeTag.koala.tmp")
            val tempAudioFile = File(cacheDir, "scan-$safeTag.audio.tmp")

            try {
                val (songSize, songMd5) = try {
                    copyFromFolderWithMd5(entry.documentId, tempSongFile)
                } catch (t: Throwable) {
                    val msg = "could not read '${entry.name}': ${describeThrowable(t)}"
                    log("Instructions: $msg")
                    items += InstructionUploadItemResult(entry.name, InstructionUploadOutcome.FAILED, msg)
                    continue
                }

                // Byte-identical content even though metadata (e.g. timestamp) changed.
                if (existingRec != null && existingRec.songMd5.equals(songMd5, ignoreCase = true)) {
                    store.upsertInstructionRecord(
                        existingRec.copy(
                            documentId = entry.documentId,
                            localSize = entry.size ?: songSize,
                            localLastModified = entry.lastModified
                        )
                    )
                    if (existingRec.uploadedAtMs > 0L) {
                        items += InstructionUploadItemResult(
                            songName = entry.name,
                            outcome = InstructionUploadOutcome.UNCHANGED,
                            detail = "song content unchanged (MD5 match)"
                        )
                    }
                    continue
                }

                when (val extracted = KoalaInstructionsExtractor.extract(tempSongFile, tempAudioFile)) {
                    InstructionExtractionResult.NoInstructionsPad -> {
                        store.upsertInstructionRecord(
                            InstructionSyncRecord(
                                folderKey = folderKey,
                                songName = entry.name,
                                documentId = entry.documentId,
                                localSize = entry.size ?: songSize,
                                localLastModified = entry.lastModified,
                                songMd5 = songMd5,
                                audioMd5 = null,
                                hasInstructions = false,
                                uploadedAtMs = 0L
                            )
                        )
                    }

                    is InstructionExtractionResult.EmptyAudio -> {
                        log("Instructions: ${entry.name} — ${extracted.reason} (skipped)")
                        store.upsertInstructionRecord(
                            InstructionSyncRecord(
                                folderKey = folderKey,
                                songName = entry.name,
                                documentId = entry.documentId,
                                localSize = entry.size ?: songSize,
                                localLastModified = entry.lastModified,
                                songMd5 = songMd5,
                                audioMd5 = null,
                                hasInstructions = false,
                                uploadedAtMs = 0L
                            )
                        )
                    }

                    is InstructionExtractionResult.ParseError -> {
                        val msg = "could not inspect .koala: ${extracted.reason}"
                        log("Instructions: ${entry.name} — $msg")
                        items += InstructionUploadItemResult(entry.name, InstructionUploadOutcome.FAILED, msg)
                    }

                    is InstructionExtractionResult.ExtractedAudio -> {
                        if (existingRec?.audioMd5 != null &&
                            existingRec.audioMd5.equals(extracted.audioMd5, ignoreCase = true)
                        ) {
                            store.upsertInstructionRecord(
                                existingRec.copy(
                                    documentId = entry.documentId,
                                    localSize = entry.size ?: songSize,
                                    localLastModified = entry.lastModified,
                                    songMd5 = songMd5
                                )
                            )
                            log("Instructions: ${entry.name} — INSTRUCTIONS pad audio unchanged (skipped)")
                            if (existingRec.uploadedAtMs > 0L) {
                                items += InstructionUploadItemResult(
                                    songName = entry.name,
                                    outcome = InstructionUploadOutcome.UNCHANGED,
                                    detail = "INSTRUCTIONS pad audio unchanged"
                                )
                            }
                            continue
                        }

                        val resolvedInboxId = inboxFolderId ?: try {
                            log("Instructions: resolving Drive folder '${KoalaSyncConstants.INSTRUCTIONS_INBOX_FOLDER_NAME}'…")
                            runTimed(uploadTimeoutMs, "Resolve instructions-inbox folder") {
                                target.resolveInboxFolderId()
                            }.also { inboxFolderId = it }
                        } catch (e: CancellationException) {
                            throw e
                        } catch (t: Throwable) {
                            val diagnosed = diagnoseUploadError(t)
                            log("Instructions upload error: $diagnosed")
                            return InstructionsUploadRunResult(items = items, error = diagnosed)
                        }

                        val uploadResult = uploadExtractedAudio(
                            inboxFolderId = resolvedInboxId,
                            entry = entry,
                            songSize = songSize,
                            songMd5 = songMd5,
                            extracted = extracted
                        )
                        if (uploadResult.fatalInboxError != null) {
                            log("Instructions upload error: ${uploadResult.fatalInboxError}")
                            return InstructionsUploadRunResult(items = items, error = uploadResult.fatalInboxError)
                        }
                        items += uploadResult.item!!
                    }

                    is InstructionExtractionResult.FallbackWholeSong -> {
                        val resolvedInboxId = inboxFolderId ?: try {
                            log("Instructions: resolving Drive folder '${KoalaSyncConstants.INSTRUCTIONS_INBOX_FOLDER_NAME}'…")
                            runTimed(uploadTimeoutMs, "Resolve instructions-inbox folder") {
                                target.resolveInboxFolderId()
                            }.also { inboxFolderId = it }
                        } catch (e: CancellationException) {
                            throw e
                        } catch (t: Throwable) {
                            val diagnosed = diagnoseUploadError(t)
                            log("Instructions upload error: $diagnosed")
                            return InstructionsUploadRunResult(items = items, error = diagnosed)
                        }

                        val uploadResult = uploadWholeSongFallback(
                            inboxFolderId = resolvedInboxId,
                            entry = entry,
                            tempSongFile = tempSongFile,
                            songSize = songSize,
                            songMd5 = songMd5,
                            fallback = extracted
                        )
                        if (uploadResult.fatalInboxError != null) {
                            log("Instructions upload error: ${uploadResult.fatalInboxError}")
                            return InstructionsUploadRunResult(items = items, error = uploadResult.fatalInboxError)
                        }
                        items += uploadResult.item!!
                    }
                }
            } finally {
                runCatching { tempAudioFile.delete() }
                runCatching { tempSongFile.delete() }
            }
        }

        val uploadedCount = items.count { it.outcome == InstructionUploadOutcome.UPLOADED }
        val failedCount = items.count { it.outcome == InstructionUploadOutcome.FAILED }
        log(
            "Instructions scan done: $inspectedCount inspected, $skippedFastCount unchanged/skipped, " +
                "$uploadedCount uploaded, $failedCount failed"
        )
        return InstructionsUploadRunResult(items = items)
    }

    private data class SingleUploadAttempt(
        val item: InstructionUploadItemResult? = null,
        val fatalInboxError: String? = null
    )

    private suspend fun uploadExtractedAudio(
        inboxFolderId: String,
        entry: FolderEntry,
        songSize: Long,
        songMd5: String,
        extracted: InstructionExtractionResult.ExtractedAudio
    ): SingleUploadAttempt {
        val nowMs = clock()
        val baseName = buildUploadBaseName(entry.name, nowMs)
        val audioFileName = "$baseName.${extracted.extension}"
        val metadataFileName = "$baseName.json"

        log("Uploading instructions ${entry.name} -> $audioFileName (${KoalaSongSyncer.formatBytes(extracted.audioSize)})…")
        return try {
            val audioFileId = runTimed(uploadTimeoutMs, "Upload $audioFileName") {
                target.uploadFile(inboxFolderId, audioFileName, extracted.mimeType, extracted.audioFile)
            }
            val uploadedAtIso = formatIsoUtc(nowMs)
            val metadata = KoalaInstructionsMetadata(
                songName = entry.name,
                modifiedTime = entry.lastModified?.let { formatIsoUtc(it) },
                uploadedAt = uploadedAtIso,
                device = deviceName,
                uploadKind = extracted.extension,
                audioFile = audioFileName,
                padLabel = extracted.padLabel,
                padIndex = extracted.padIndex,
                sampleId = extracted.sampleId,
                audioSize = extracted.audioSize,
                audioMd5 = extracted.audioMd5,
                songSize = songSize,
                songMd5 = songMd5,
                appVersion = appVersion
            )
            val metadataFileId = runTimed(uploadTimeoutMs, "Upload $metadataFileName") {
                target.uploadText(inboxFolderId, metadataFileName, KoalaSyncConstants.JSON_MIME_TYPE, metadata.toJson())
            }

            store.upsertInstructionRecord(
                InstructionSyncRecord(
                    folderKey = folderKey,
                    songName = entry.name,
                    documentId = entry.documentId,
                    localSize = entry.size ?: songSize,
                    localLastModified = entry.lastModified,
                    songMd5 = songMd5,
                    audioMd5 = extracted.audioMd5,
                    hasInstructions = true,
                    uploadedAtMs = nowMs,
                    driveAudioFileId = audioFileId,
                    driveMetadataFileId = metadataFileId,
                    driveAudioFileName = audioFileName
                )
            )
            val detail = "pad '${extracted.padLabel}', ${KoalaSongSyncer.formatBytes(extracted.audioSize)} -> $audioFileName"
            log("uploaded instructions: ${entry.name} — $detail")
            SingleUploadAttempt(
                item = InstructionUploadItemResult(
                    songName = entry.name,
                    outcome = InstructionUploadOutcome.UPLOADED,
                    detail = detail,
                    uploadedFileName = audioFileName,
                    uploadedFileId = audioFileId,
                    uploadedAtIso = uploadedAtIso
                )
            )
        } catch (e: CancellationException) {
            throw e
        } catch (t: Throwable) {
            if (isScopeOrPermissionError(t)) {
                return SingleUploadAttempt(fatalInboxError = diagnoseUploadError(t))
            }
            val diagnosed = diagnoseUploadError(t)
            log("failed instructions upload: ${entry.name} — $diagnosed")
            SingleUploadAttempt(
                item = InstructionUploadItemResult(
                    songName = entry.name,
                    outcome = InstructionUploadOutcome.FAILED,
                    detail = diagnosed
                )
            )
        }
    }

    private suspend fun uploadWholeSongFallback(
        inboxFolderId: String,
        entry: FolderEntry,
        tempSongFile: File,
        songSize: Long,
        songMd5: String,
        fallback: InstructionExtractionResult.FallbackWholeSong
    ): SingleUploadAttempt {
        val nowMs = clock()
        val baseName = buildUploadBaseName(entry.name, nowMs)
        val koalaFileName = "$baseName${KoalaSyncConstants.SONG_EXTENSION}"
        val metadataFileName = "$baseName.json"

        log(
            "Uploading whole .koala fallback ${entry.name} -> $koalaFileName " +
                "(${KoalaSongSyncer.formatBytes(songSize)}; ${fallback.reason})…"
        )
        return try {
            val songFileId = runTimed(uploadTimeoutMs, "Upload $koalaFileName") {
                target.uploadFile(inboxFolderId, koalaFileName, KoalaSyncConstants.WRITE_MIME_TYPE, tempSongFile)
            }
            val uploadedAtIso = formatIsoUtc(nowMs)
            val metadata = KoalaInstructionsMetadata(
                songName = entry.name,
                modifiedTime = entry.lastModified?.let { formatIsoUtc(it) },
                uploadedAt = uploadedAtIso,
                device = deviceName,
                uploadKind = "koala",
                audioFile = koalaFileName,
                padLabel = fallback.padLabel,
                padIndex = fallback.padIndex,
                sampleId = fallback.sampleId,
                audioSize = songSize,
                audioMd5 = songMd5,
                songSize = songSize,
                songMd5 = songMd5,
                appVersion = appVersion,
                fallbackReason = fallback.reason
            )
            val metadataFileId = runTimed(uploadTimeoutMs, "Upload $metadataFileName") {
                target.uploadText(inboxFolderId, metadataFileName, KoalaSyncConstants.JSON_MIME_TYPE, metadata.toJson())
            }

            store.upsertInstructionRecord(
                InstructionSyncRecord(
                    folderKey = folderKey,
                    songName = entry.name,
                    documentId = entry.documentId,
                    localSize = entry.size ?: songSize,
                    localLastModified = entry.lastModified,
                    songMd5 = songMd5,
                    audioMd5 = null,
                    hasInstructions = true,
                    uploadedAtMs = nowMs,
                    driveAudioFileId = songFileId,
                    driveMetadataFileId = metadataFileId,
                    driveAudioFileName = koalaFileName
                )
            )
            val detail = "whole .koala fallback (${KoalaSongSyncer.formatBytes(songSize)}) -> $koalaFileName"
            log("uploaded instructions: ${entry.name} — $detail")
            SingleUploadAttempt(
                item = InstructionUploadItemResult(
                    songName = entry.name,
                    outcome = InstructionUploadOutcome.UPLOADED,
                    detail = detail,
                    uploadedFileName = koalaFileName,
                    uploadedFileId = songFileId,
                    uploadedAtIso = uploadedAtIso
                )
            )
        } catch (e: CancellationException) {
            throw e
        } catch (t: Throwable) {
            if (isScopeOrPermissionError(t)) {
                return SingleUploadAttempt(fatalInboxError = diagnoseUploadError(t))
            }
            val diagnosed = diagnoseUploadError(t)
            log("failed instructions upload: ${entry.name} — $diagnosed")
            SingleUploadAttempt(
                item = InstructionUploadItemResult(
                    songName = entry.name,
                    outcome = InstructionUploadOutcome.FAILED,
                    detail = diagnosed
                )
            )
        }
    }

    private fun copyFromFolderWithMd5(documentId: String, dest: File): Pair<Long, String> {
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

    private suspend fun <T> runTimed(timeoutMs: Long, label: String, block: suspend () -> T): T {
        return try {
            withTimeout(timeoutMs) { block() }
        } catch (e: TimeoutCancellationException) {
            val seconds = (timeoutMs + 999L) / 1000L
            throw IOException("$label timed out after ${seconds}s", e)
        }
    }

    companion object {
        /**
         * Records a downloaded song's baseline INSTRUCTIONS pad audio MD5 (if Mark included a
         * non-silent placeholder audio on the INSTRUCTIONS pad). That way, if Tyler later edits
         * other pads or BPM and saves without recording new instructions, the placeholder is not
         * uploaded back to Mark.
         */
        fun recordDownloadedBaseline(
            store: InstructionUploadStore,
            folderKey: String,
            entry: FolderEntry,
            downloadedCacheFile: File,
            cacheDir: File
        ) {
            val tempAudio = File(cacheDir, "baseline-${System.nanoTime()}.tmp")
            try {
                val songMd5 = KoalaSongSyncer.md5Hex(downloadedCacheFile)
                val extracted = KoalaInstructionsExtractor.extract(downloadedCacheFile, tempAudio)
                val baselineAudioMd5 = (extracted as? InstructionExtractionResult.ExtractedAudio)?.audioMd5
                store.upsertInstructionRecord(
                    InstructionSyncRecord(
                        folderKey = folderKey,
                        songName = entry.name,
                        documentId = entry.documentId,
                        localSize = entry.size ?: downloadedCacheFile.length(),
                        localLastModified = entry.lastModified,
                        songMd5 = songMd5,
                        audioMd5 = baselineAudioMd5,
                        hasInstructions = false,
                        uploadedAtMs = 0L
                    )
                )
            } catch (_: Throwable) {
                // Baseline tracking is best-effort; never fail a song download over it.
            } finally {
                runCatching { tempAudio.delete() }
            }
        }

        internal fun isCandidateSong(entry: FolderEntry): Boolean {
            if (entry.isDirectory) return false
            val name = entry.name
            if (name.isBlank() || name.startsWith(".")) return false
            if (name.endsWith(KoalaSyncConstants.PARTIAL_SUFFIX, ignoreCase = true)) return false
            if (KoalaSyncConstants.isBackupSongName(name)) return false
            if (!name.endsWith(KoalaSyncConstants.SONG_EXTENSION, ignoreCase = true)) return false
            return name.length > KoalaSyncConstants.SONG_EXTENSION.length
        }

        internal fun isMetadataUnchanged(entry: FolderEntry, record: InstructionSyncRecord): Boolean {
            if (entry.documentId != record.documentId) return false
            if (entry.size == null || entry.size != record.localSize) return false
            if (entry.lastModified == null || record.localLastModified == null) return false
            return entry.lastModified == record.localLastModified
        }

        fun sanitizeSongName(songFileName: String): String {
            val withoutExt = if (songFileName.endsWith(KoalaSyncConstants.SONG_EXTENSION, ignoreCase = true)) {
                songFileName.dropLast(KoalaSyncConstants.SONG_EXTENSION.length)
            } else {
                songFileName
            }
            val cleaned = withoutExt
                .replace(Regex("[^A-Za-z0-9_-]+"), "-")
                .replace(Regex("-{2,}"), "-")
                .trim('-', '_')
                .take(60)
            return cleaned.ifEmpty { "song" }
        }

        fun buildUploadBaseName(songFileName: String, epochMs: Long): String =
            "${KoalaSyncConstants.INSTRUCTIONS_FILE_PREFIX}${sanitizeSongName(songFileName)}-${formatFileTimestamp(epochMs)}"

        fun formatFileTimestamp(epochMs: Long): String {
            val fmt = SimpleDateFormat("yyyyMMdd-HHmmss", Locale.US)
            fmt.timeZone = TimeZone.getTimeZone("UTC")
            return fmt.format(Date(epochMs))
        }

        fun formatIsoUtc(epochMs: Long): String {
            val fmt = SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss'Z'", Locale.US)
            fmt.timeZone = TimeZone.getTimeZone("UTC")
            return fmt.format(Date(epochMs))
        }

        internal fun isScopeOrPermissionError(t: Throwable): Boolean {
            val http = findDriveHttpException(t) ?: return false
            return http.statusCode == 403 || http.statusCode == 401
        }

        /**
         * Diagnoses Drive upload errors clearly, with explicit guidance when HTTP 403 indicates
         * `drive.readonly` / missing `drive.file` scope or folder write restrictions.
         */
        fun diagnoseUploadError(t: Throwable): String {
            val http = findDriveHttpException(t)
            if (http != null) {
                if (http.statusCode == 403) {
                    val bodyLower = http.responseBody.lowercase(Locale.US)
                    val looksLikeScope = bodyLower.contains("insufficientpermissions") ||
                        bodyLower.contains("insufficient_scope") ||
                        bodyLower.contains("access_token_scope_insufficient") ||
                        bodyLower.contains("insufficientfilepermissions") ||
                        bodyLower.contains("forbidden")
                    return if (looksLikeScope) {
                        "Drive upload blocked (HTTP 403): OAuth token lacks write permission for " +
                            "Agent Bridge/${KoalaSyncConstants.INSTRUCTIONS_INBOX_FOLDER_NAME} " +
                            "(drive.readonly alone cannot upload; drive.file scope and folder write access are required). " +
                            "Sign out and Sign In again under Explore Mode to refresh scopes."
                    } else {
                        "Drive upload refused (HTTP 403): ${http.responseBody.take(200)}"
                    }
                }
                if (http.statusCode == 401) {
                    return "Drive upload unauthorized (HTTP 401): sign in again under Explore Mode."
                }
            }
            return describeThrowable(t)
        }

        private fun findDriveHttpException(t: Throwable?): DriveHttpException? {
            var cur = t
            var depth = 0
            while (cur != null && depth < 8) {
                if (cur is DriveHttpException) return cur
                cur = cur.cause
                depth++
            }
            return null
        }
    }
}
