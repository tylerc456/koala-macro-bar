package com.koalamacrobar.sync

import org.json.JSONObject
import java.io.File
import java.util.Locale

/**
 * Current-song handoff: when Tyler taps the smart pad, Macro Bar captures the song he is
 * actually working on (most recently modified `.koala` in Koala/songs, excluding Macro Bar
 * backups/partials), keeps a local BASE copy, and uploads that song with the instructions
 * audio. Mark edits that song and publishes it back under the same name; on return sync,
 * [KoalaThreeWayMerge] merges base / yours (phone now) / mine (Mark's return) so edits Tyler
 * made while Mark worked are not lost.
 */
data class HandoffRecord(
    val songName: String,
    val documentId: String,
    val capturedAtMs: Long,
    val baseMd5: String,
    val baseSize: Long
)

data class HandoffCapture(
    val record: HandoffRecord,
    val baseFile: File
)

class CurrentSongHandoffStore(private val dir: File) {
    private val baseFile get() = File(dir, "base.koala")
    private val recordFile get() = File(dir, "record.json")

    fun save(record: HandoffRecord, songBytes: File) {
        dir.mkdirs()
        songBytes.copyTo(baseFile, overwrite = true)
        recordFile.writeText(
            JSONObject()
                .put("song_name", record.songName)
                .put("document_id", record.documentId)
                .put("captured_at_ms", record.capturedAtMs)
                .put("base_md5", record.baseMd5)
                .put("base_size", record.baseSize)
                .toString()
        )
    }

    fun load(): HandoffCapture? {
        if (!baseFile.exists() || baseFile.length() <= 0L || !recordFile.exists()) return null
        return runCatching {
            val json = JSONObject(recordFile.readText())
            HandoffCapture(
                record = HandoffRecord(
                    songName = json.getString("song_name"),
                    documentId = json.optString("document_id"),
                    capturedAtMs = json.optLong("captured_at_ms"),
                    baseMd5 = json.optString("base_md5"),
                    baseSize = json.optLong("base_size")
                ),
                baseFile = baseFile
            )
        }.getOrNull()
    }

    fun clear() {
        runCatching { baseFile.delete() }
        runCatching { recordFile.delete() }
    }
}

object CurrentSongDetector {
    /** Most recently modified real song; backups, partials and hidden files never count. */
    fun detect(entries: List<FolderEntry>): FolderEntry? = entries
        .filter { entry ->
            !entry.isDirectory &&
                entry.name.endsWith(KoalaSyncConstants.SONG_EXTENSION, ignoreCase = true) &&
                !entry.name.startsWith(".") &&
                !entry.name.endsWith(KoalaSyncConstants.PARTIAL_SUFFIX, ignoreCase = true) &&
                !KoalaSyncConstants.isBackupSongName(entry.name) &&
                !entry.name.contains("-mark-alt", ignoreCase = true)
        }
        .maxWithOrNull(
            compareBy<FolderEntry> { it.lastModified ?: Long.MIN_VALUE }
                .thenBy { it.name.lowercase(Locale.US) }
        )

    /** Copy [entry] out of the SAF songs folder into [dest]; returns size to MD5. */
    fun copyOut(folder: KoalaSongsFolder, entry: FolderEntry, dest: File): Pair<Long, String> {
        dest.parentFile?.mkdirs()
        var total = 0L
        folder.openInputStream(entry.documentId).use { input ->
            dest.outputStream().use { output ->
                val buf = ByteArray(64 * 1024)
                while (true) {
                    val n = input.read(buf)
                    if (n < 0) break
                    output.write(buf, 0, n)
                    total += n
                }
            }
        }
        require(total > 0L) { "current song '${entry.name}' copied as empty" }
        return total to KoalaSongSyncer.md5Hex(dest)
    }
}
