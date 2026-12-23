package com.koalamacrobar.sync

import java.io.File
import java.io.InputStream

object KoalaSyncConstants {
    /** Google Drive "Agent Bridge" folder that Mark uploads generated `.koala` songs into. */
    const val AGENT_BRIDGE_FOLDER_ID = "1e9Ec8AqY0oTV2QugN0xSzvsLWNI7n-bH"

    const val SONG_EXTENSION = ".koala"
    const val SONGS_FOLDER_NAME = "songs"
    const val PROBE_FILE_NAME = ".macrobar-probe"
    const val PARTIAL_SUFFIX = ".partial"
    const val BACKUP_INFIX = "-backup-"

    private val BACKUP_FILE_REGEX =
        Regex("""-backup-\d{8}-\d{4}(?:\d{2})?(?:-\d+)?\.koala$""", RegexOption.IGNORE_CASE)

    /** True if [fileName] is a timestamped backup snapshot created by Macro Bar. */
    fun isBackupSongName(fileName: String): Boolean = BACKUP_FILE_REGEX.containsMatchIn(fileName)

    /** Drive subfolder under Agent Bridge where INSTRUCTIONS pad audio + metadata are uploaded. */
    const val INSTRUCTIONS_INBOX_FOLDER_NAME = "instructions-inbox"
    const val INSTRUCTIONS_PAD_LABEL = "INSTRUCTIONS"
    const val INSTRUCTIONS_FALLBACK_PAD_INDEX = 0
    const val INSTRUCTIONS_PAD0_FALLBACK_LABEL = "pad0"
    const val INSTRUCTIONS_FILE_PREFIX = "instructions-"

    /** App-wide custom background image written to Koala's root SAF directory. */
    const val HALO_BG_FILE_NAME = "bg.png"
    const val PNG_MIME_TYPE = "image/png"

    /**
     * Generic binary MIME type. Using a specific type (or a zip type) risks the provider
     * appending an extension such as `.zip` or `.bin` to the display name.
     */
    const val WRITE_MIME_TYPE = "application/octet-stream"
    const val WAV_MIME_TYPE = "audio/wav"
    const val JSON_MIME_TYPE = "application/json"

    const val AUTH_TIMEOUT_MS = 30_000L
    const val LIST_TIMEOUT_MS = 30_000L
    const val DOWNLOAD_TIMEOUT_MS = 60_000L
    const val UPLOAD_TIMEOUT_MS = 60_000L
}

/** A child document inside Koala's songs folder, as reported by the DocumentsProvider. */
data class FolderEntry(
    val documentId: String,
    val name: String,
    val mimeType: String?,
    val size: Long?,
    val lastModified: Long?,
    val flags: Int,
    val isDirectory: Boolean
)

/** Result of creating a document: providers may silently change the requested name. */
data class CreatedDocument(
    val documentId: String,
    val displayName: String?
)

/**
 * Minimal view of Koala's songs folder. The Android implementation wraps
 * `DocumentsContract`; tests use an in-memory fake.
 *
 * Every mutating call either succeeds or throws; implementations must not swallow errors.
 */
interface KoalaSongsFolder {
    /** Provider flags on the songs directory itself (e.g. FLAG_DIR_SUPPORTS_CREATE), or null. */
    fun folderFlags(): Int? = null
    fun listChildren(): List<FolderEntry>
    fun createFile(name: String, mimeType: String): CreatedDocument
    /** Truncates and writes [input] into the document. Returns the number of bytes written. */
    fun write(documentId: String, input: InputStream): Long
    /** Opens the document for reading. Never modifies the file. */
    fun openInputStream(documentId: String): InputStream {
        throw UnsupportedOperationException("openInputStream is not implemented")
    }
    /** Size as reported by the provider metadata, or null if it does not report one. */
    fun reportedSize(documentId: String): Long?
    /** Size obtained by opening the document and counting bytes. */
    fun readBackSize(documentId: String): Long
    fun displayName(documentId: String): String?
    fun flags(documentId: String): Int?
    /** Renames and returns the (possibly new) document ID. Throws if unsupported. */
    fun rename(documentId: String, newName: String): String
    /** Deletes the document. Throws if unsupported or failed. */
    fun delete(documentId: String)
}

/** `.koala` file metadata as listed from Drive. */
data class DriveSongFile(
    val id: String,
    val name: String,
    val size: Long?,
    val md5Checksum: String?,
    val modifiedTime: String?
)

interface KoalaSongSource {
    /** Verifies Drive auth token availability before listing. Default no-op for in-memory fakes. */
    suspend fun checkAuth() {}
    suspend fun listSongs(): List<DriveSongFile>
    /** Downloads [file] into [dest], returning the byte count written. */
    suspend fun download(file: DriveSongFile, dest: File): Long
}

/**
 * A song Macro Bar itself wrote into Koala's songs folder (tracked as Mark-published canonical).
 *
 * [nonInstructionContentHash] fingerprints everything in the `.koala` archive except the
 * `INSTRUCTIONS` pad + its audio so canonical hot-swap can detect local edits beyond the
 * `INSTRUCTIONS` pad and preserve them in a timestamped backup before replacing in place.
 */
data class SyncedSongRecord(
    val folderKey: String,
    val localName: String,
    val documentId: String,
    val driveFileId: String,
    val driveName: String,
    val driveMd5: String?,
    val driveModifiedTime: String?,
    val driveSize: Long,
    val localSize: Long,
    val localLastModified: Long?,
    val syncedAtMs: Long,
    val nonInstructionContentHash: String? = null
)

enum class SyncOutcome {
    DOWNLOADED,
    REPLACED,
    ALREADY_SYNCED,
    SKIPPED,
    FAILED
}

data class SyncItemResult(
    val name: String,
    val outcome: SyncOutcome,
    val detail: String,
    val driveModifiedTime: String? = null,
    val backupFileName: String? = null
)

enum class InstructionUploadOutcome {
    UPLOADED,
    UNCHANGED,
    SKIPPED,
    FAILED
}

data class InstructionUploadItemResult(
    val songName: String,
    val outcome: InstructionUploadOutcome,
    val detail: String,
    val uploadedFileName: String? = null,
    val uploadedFileId: String? = null,
    val uploadedAtIso: String? = null
)

/**
 * Local tracking record for a song inspected or uploaded by the INSTRUCTIONS upload sync.
 *
 * Tracks song name, document ID, size, last-modified timestamp, full `.koala` MD5, and extracted
 * INSTRUCTIONS audio MD5 so unchanged songs (and unmodified Mark-downloaded baseline pads) are
 * never re-uploaded.
 */
data class InstructionSyncRecord(
    val folderKey: String,
    val songName: String,
    val documentId: String,
    val localSize: Long,
    val localLastModified: Long?,
    val songMd5: String,
    val audioMd5: String?,
    val hasInstructions: Boolean,
    val uploadedAtMs: Long,
    val driveAudioFileId: String? = null,
    val driveMetadataFileId: String? = null,
    val driveAudioFileName: String? = null
)

/** Drive upload surface for the `instructions-inbox` subfolder under Agent Bridge. */
interface InstructionsUploadTarget {
    suspend fun resolveInboxFolderId(): String
    suspend fun uploadFile(parentId: String, fileName: String, mimeType: String, file: File): String
    suspend fun uploadText(parentId: String, fileName: String, mimeType: String, content: String): String
}

/** Persistence for INSTRUCTIONS pad scan/upload tracking, scoped by [folderKey]. */
interface InstructionUploadStore {
    fun instructionRecords(folderKey: String): List<InstructionSyncRecord>
    fun upsertInstructionRecord(record: InstructionSyncRecord)
}

data class SyncReport(
    val startedAtMs: Long,
    val finishedAtMs: Long,
    val driveFileCount: Int,
    val items: List<SyncItemResult>,
    val fatalError: String? = null,
    val uploadItems: List<InstructionUploadItemResult> = emptyList(),
    val uploadError: String? = null
) {
    fun named(vararg outcomes: SyncOutcome): List<SyncItemResult> =
        items.filter { it.outcome in outcomes }

    fun uploadNamed(vararg outcomes: InstructionUploadOutcome): List<InstructionUploadItemResult> =
        uploadItems.filter { it.outcome in outcomes }

    val hasFailures: Boolean
        get() = fatalError != null ||
            uploadError != null ||
            named(SyncOutcome.FAILED).isNotEmpty() ||
            uploadNamed(InstructionUploadOutcome.FAILED).isNotEmpty()
}

enum class ProbeVerdict {
    /** Create, write, size check, and delete all worked; sync may be enabled. */
    PASSED,
    /** The provider refused to create or write files. Sync stays disabled. */
    READ_ONLY,
    /** Some other step failed (e.g. size mismatch, delete unsupported). Sync stays disabled. */
    FAILED
}

data class ProbeStep(
    val name: String,
    val ok: Boolean,
    val detail: String
)

data class ProbeReport(
    val verdict: ProbeVerdict,
    val steps: List<ProbeStep>,
    val summary: String
) {
    fun format(): String = buildString {
        append("Verdict: ").append(verdict.name).append('\n')
        append(summary).append('\n')
        steps.forEach { step ->
            append(if (step.ok) "  [ok]   " else "  [FAIL] ")
            append(step.name).append(": ").append(step.detail).append('\n')
        }
    }.trimEnd()
}

internal fun describeThrowable(t: Throwable): String {
    val name = t::class.java.name
    val msg = t.message?.takeIf { it.isNotBlank() }
    return if (msg != null) "$name: $msg" else name
}
