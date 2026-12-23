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

    /**
     * Generic binary MIME type. Using a specific type (or a zip type) risks the provider
     * appending an extension such as `.zip` or `.bin` to the display name.
     */
    const val WRITE_MIME_TYPE = "application/octet-stream"

    const val AUTH_TIMEOUT_MS = 30_000L
    const val LIST_TIMEOUT_MS = 30_000L
    const val DOWNLOAD_TIMEOUT_MS = 60_000L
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
 * A song Macro Bar itself wrote into Koala's songs folder. Ownership of a local file is only
 * assumed when its name, document ID, and size (and last-modified, when reported) still match.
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
    val syncedAtMs: Long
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
    val detail: String
)

data class SyncReport(
    val startedAtMs: Long,
    val finishedAtMs: Long,
    val driveFileCount: Int,
    val items: List<SyncItemResult>,
    val fatalError: String? = null
) {
    fun named(vararg outcomes: SyncOutcome): List<SyncItemResult> =
        items.filter { it.outcome in outcomes }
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
