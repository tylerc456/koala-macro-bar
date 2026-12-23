package com.koalamacrobar.sync

import android.content.Context
import android.content.SharedPreferences
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/** Snapshot of the granted Koala tree, as resolved right after the picker returned. */
data class KoalaGrant(
    val treeUri: String,
    val treeName: String?,
    val authority: String?,
    val songsDocumentId: String?,
    val songsName: String?,
    val songsFlags: String?,
    val detail: String?
) {
    /** Sync records are scoped to this key so they never apply to a different folder. */
    val folderKey: String?
        get() = songsDocumentId?.let { "${authority.orEmpty()}::$it" }
}

/**
 * SharedPreferences-backed storage for Koala Sync: the persisted tree grant, the last probe
 * result, records of songs Macro Bar itself wrote, pending temp files, and a short log.
 */
class KoalaSyncPreferences(context: Context) : SyncRecordStore, InstructionUploadStore {

    private val prefs: SharedPreferences =
        context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    private val lock = Any()

    // ---- Grant -------------------------------------------------------------------------

    fun loadGrant(): KoalaGrant? {
        val uri = prefs.getString(KEY_TREE_URI, null)?.takeIf { it.isNotBlank() } ?: return null
        return KoalaGrant(
            treeUri = uri,
            treeName = prefs.getString(KEY_TREE_NAME, null),
            authority = prefs.getString(KEY_TREE_AUTHORITY, null),
            songsDocumentId = prefs.getString(KEY_SONGS_DOC_ID, null),
            songsName = prefs.getString(KEY_SONGS_NAME, null),
            songsFlags = prefs.getString(KEY_SONGS_FLAGS, null),
            detail = prefs.getString(KEY_GRANT_DETAIL, null)
        )
    }

    fun saveGrant(grant: KoalaGrant) {
        prefs.edit()
            .putString(KEY_TREE_URI, grant.treeUri)
            .putString(KEY_TREE_NAME, grant.treeName)
            .putString(KEY_TREE_AUTHORITY, grant.authority)
            .putString(KEY_SONGS_DOC_ID, grant.songsDocumentId)
            .putString(KEY_SONGS_NAME, grant.songsName)
            .putString(KEY_SONGS_FLAGS, grant.songsFlags)
            .putString(KEY_GRANT_DETAIL, grant.detail)
            .apply()
        clearProbe()
    }

    /** Clears grant, probe result, last sync summary, ownership records, and pending temp files. */
    fun clearGrantAndState() = synchronized(lock) {
        prefs.edit()
            .remove(KEY_TREE_URI)
            .remove(KEY_TREE_NAME)
            .remove(KEY_TREE_AUTHORITY)
            .remove(KEY_SONGS_DOC_ID)
            .remove(KEY_SONGS_NAME)
            .remove(KEY_SONGS_FLAGS)
            .remove(KEY_GRANT_DETAIL)
            .remove(KEY_PROBE_VERDICT)
            .remove(KEY_PROBE_TEXT)
            .remove(KEY_PROBE_FOLDER_KEY)
            .remove(KEY_PROBE_AT)
            .remove(KEY_LAST_SYNC_AT)
            .remove(KEY_LAST_SYNC_SUMMARY)
            .remove(KEY_RECORDS)
            .remove(KEY_INSTRUCTION_RECORDS)
            .remove(KEY_PENDING)
            .commit()
        Unit
    }

    // ---- Probe -------------------------------------------------------------------------

    fun saveProbe(folderKey: String, report: ProbeReport, atMs: Long) {
        prefs.edit()
            .putString(KEY_PROBE_VERDICT, report.verdict.name)
            .putString(KEY_PROBE_TEXT, report.format())
            .putString(KEY_PROBE_FOLDER_KEY, folderKey)
            .putLong(KEY_PROBE_AT, atMs)
            .apply()
    }

    fun probeVerdict(): ProbeVerdict? =
        prefs.getString(KEY_PROBE_VERDICT, null)?.let { runCatching { ProbeVerdict.valueOf(it) }.getOrNull() }

    fun probeText(): String? = prefs.getString(KEY_PROBE_TEXT, null)

    fun probeFolderKey(): String? = prefs.getString(KEY_PROBE_FOLDER_KEY, null)

    fun probeAtMs(): Long = prefs.getLong(KEY_PROBE_AT, 0L)

    private fun clearProbe() {
        prefs.edit()
            .remove(KEY_PROBE_VERDICT)
            .remove(KEY_PROBE_TEXT)
            .remove(KEY_PROBE_FOLDER_KEY)
            .remove(KEY_PROBE_AT)
            .apply()
    }

    // ---- Last sync ---------------------------------------------------------------------

    var lastSyncAtMs: Long
        get() = prefs.getLong(KEY_LAST_SYNC_AT, 0L)
        set(value) {
            prefs.edit().putLong(KEY_LAST_SYNC_AT, value).apply()
        }

    var lastSyncSummary: String?
        get() = prefs.getString(KEY_LAST_SYNC_SUMMARY, null)
        set(value) {
            prefs.edit().putString(KEY_LAST_SYNC_SUMMARY, value).apply()
        }

    /**
     * Auto-reload updated song in Koala after sync completes.
     * Defaults ON (only triggers when Koala is foreground; OFF otherwise).
     */
    var autoReloadAfterSync: Boolean
        get() = prefs.getBoolean(KEY_AUTO_RELOAD_AFTER_SYNC, DEFAULT_AUTO_RELOAD_AFTER_SYNC)
        set(value) {
            prefs.edit().putBoolean(KEY_AUTO_RELOAD_AFTER_SYNC, value).apply()
        }

    // ---- SyncRecordStore ---------------------------------------------------------------

    override fun records(folderKey: String): List<SyncedSongRecord> = synchronized(lock) {
        allRecords().filter { it.folderKey == folderKey }
    }

    override fun upsert(record: SyncedSongRecord) = synchronized(lock) {
        val updated = allRecords().filterNot {
            it.folderKey == record.folderKey && it.localName.equals(record.localName, ignoreCase = true)
        } + record
        prefs.edit().putString(KEY_RECORDS, KoalaSyncJson.encodeRecords(updated)).commit()
        Unit
    }

    override fun pendingPartials(folderKey: String): Set<String> = synchronized(lock) {
        KoalaSyncJson.decodePending(prefs.getString(KEY_PENDING, null))
            .filter { it.first == folderKey }
            .map { it.second }
            .toSet()
    }

    override fun addPendingPartial(folderKey: String, name: String) = synchronized(lock) {
        val set = KoalaSyncJson.decodePending(prefs.getString(KEY_PENDING, null)) + (folderKey to name)
        prefs.edit().putString(KEY_PENDING, KoalaSyncJson.encodePending(set)).commit()
        Unit
    }

    override fun removePendingPartial(folderKey: String, name: String) = synchronized(lock) {
        val set = KoalaSyncJson.decodePending(prefs.getString(KEY_PENDING, null)) - (folderKey to name)
        prefs.edit().putString(KEY_PENDING, KoalaSyncJson.encodePending(set)).commit()
        Unit
    }

    fun recordCount(folderKey: String?): Int = if (folderKey == null) 0 else records(folderKey).size

    // ---- InstructionUploadStore --------------------------------------------------------

    override fun instructionRecords(folderKey: String): List<InstructionSyncRecord> = synchronized(lock) {
        allInstructionRecords().filter { it.folderKey == folderKey }
    }

    override fun upsertInstructionRecord(record: InstructionSyncRecord) = synchronized(lock) {
        val updated = allInstructionRecords().filterNot {
            it.folderKey == record.folderKey && it.songName.equals(record.songName, ignoreCase = true)
        } + record
        prefs.edit()
            .putString(KEY_INSTRUCTION_RECORDS, KoalaSyncJson.encodeInstructionRecords(updated))
            .commit()
        Unit
    }

    fun uploadedInstructionCount(folderKey: String?): Int =
        if (folderKey == null) 0 else instructionRecords(folderKey).count { it.uploadedAtMs > 0L }

    private fun allRecords(): List<SyncedSongRecord> =
        KoalaSyncJson.decodeRecords(prefs.getString(KEY_RECORDS, null))

    private fun allInstructionRecords(): List<InstructionSyncRecord> =
        KoalaSyncJson.decodeInstructionRecords(prefs.getString(KEY_INSTRUCTION_RECORDS, null))

    // ---- Log ---------------------------------------------------------------------------

    fun appendLog(message: String) = synchronized(lock) {
        val stamp = SimpleDateFormat("MM-dd HH:mm:ss", Locale.US).format(Date())
        val lines = (logLines() + message.lines().mapIndexed { i, line ->
            if (i == 0) "$stamp $line" else "               $line"
        }).takeLast(MAX_LOG_LINES)
        prefs.edit().putString(KEY_LOG, KoalaSyncJson.encodeLines(lines)).apply()
    }

    fun logLines(): List<String> = KoalaSyncJson.decodeLines(prefs.getString(KEY_LOG, null))

    fun clearLog() {
        prefs.edit().remove(KEY_LOG).apply()
    }

    companion object {
        private const val PREFS_NAME = "koala_sync_prefs"
        private const val KEY_TREE_URI = "tree_uri"
        private const val KEY_TREE_NAME = "tree_name"
        private const val KEY_TREE_AUTHORITY = "tree_authority"
        private const val KEY_SONGS_DOC_ID = "songs_doc_id"
        private const val KEY_SONGS_NAME = "songs_name"
        private const val KEY_SONGS_FLAGS = "songs_flags"
        private const val KEY_GRANT_DETAIL = "grant_detail"
        private const val KEY_PROBE_VERDICT = "probe_verdict"
        private const val KEY_PROBE_TEXT = "probe_text"
        private const val KEY_PROBE_FOLDER_KEY = "probe_folder_key"
        private const val KEY_PROBE_AT = "probe_at"
        private const val KEY_LAST_SYNC_AT = "last_sync_at"
        private const val KEY_LAST_SYNC_SUMMARY = "last_sync_summary"
        private const val KEY_AUTO_RELOAD_AFTER_SYNC = "auto_reload_after_sync"
        private const val KEY_RECORDS = "synced_records"
        private const val KEY_INSTRUCTION_RECORDS = "instruction_records"
        private const val KEY_PENDING = "pending_partials"
        private const val KEY_LOG = "log_lines"
        const val DEFAULT_AUTO_RELOAD_AFTER_SYNC = true
        const val MAX_LOG_LINES = 150
    }
}
