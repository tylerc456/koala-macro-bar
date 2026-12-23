package com.koalamacrobar.sync

import org.json.JSONArray
import org.json.JSONObject

/** JSON encoding for Koala Sync's local bookkeeping (sync records and pending temp files). */
object KoalaSyncJson {

    fun encodeRecords(records: List<SyncedSongRecord>): String {
        val arr = JSONArray()
        records.forEach { r ->
            arr.put(
                JSONObject().apply {
                    put("folderKey", r.folderKey)
                    put("localName", r.localName)
                    put("documentId", r.documentId)
                    put("driveFileId", r.driveFileId)
                    put("driveName", r.driveName)
                    putOpt("driveMd5", r.driveMd5)
                    putOpt("driveModifiedTime", r.driveModifiedTime)
                    put("driveSize", r.driveSize)
                    put("localSize", r.localSize)
                    putOpt("localLastModified", r.localLastModified)
                    put("syncedAtMs", r.syncedAtMs)
                    putOpt("nonInstructionContentHash", r.nonInstructionContentHash)
                }
            )
        }
        return arr.toString()
    }

    fun decodeRecords(json: String?): List<SyncedSongRecord> {
        if (json.isNullOrBlank()) return emptyList()
        val arr = runCatching { JSONArray(json) }.getOrNull() ?: return emptyList()
        val out = ArrayList<SyncedSongRecord>(arr.length())
        for (i in 0 until arr.length()) {
            val o = arr.optJSONObject(i) ?: continue
            val record = runCatching {
                SyncedSongRecord(
                    folderKey = o.getString("folderKey"),
                    localName = o.getString("localName"),
                    documentId = o.getString("documentId"),
                    driveFileId = o.getString("driveFileId"),
                    driveName = o.optString("driveName", o.getString("localName")),
                    driveMd5 = o.optStringOrNull("driveMd5"),
                    driveModifiedTime = o.optStringOrNull("driveModifiedTime"),
                    driveSize = o.getLong("driveSize"),
                    localSize = o.getLong("localSize"),
                    localLastModified = if (o.has("localLastModified") && !o.isNull("localLastModified")) {
                        o.getLong("localLastModified")
                    } else {
                        null
                    },
                    syncedAtMs = o.optLong("syncedAtMs", 0L),
                    nonInstructionContentHash = o.optStringOrNull("nonInstructionContentHash")
                )
            }.getOrNull()
            if (record != null) out += record
        }
        return out
    }

    fun encodeInstructionRecords(records: List<InstructionSyncRecord>): String {
        val arr = JSONArray()
        records.forEach { r ->
            arr.put(
                JSONObject().apply {
                    put("folderKey", r.folderKey)
                    put("songName", r.songName)
                    put("documentId", r.documentId)
                    put("localSize", r.localSize)
                    putOpt("localLastModified", r.localLastModified)
                    put("songMd5", r.songMd5)
                    putOpt("audioMd5", r.audioMd5)
                    put("hasInstructions", r.hasInstructions)
                    put("uploadedAtMs", r.uploadedAtMs)
                    putOpt("driveAudioFileId", r.driveAudioFileId)
                    putOpt("driveMetadataFileId", r.driveMetadataFileId)
                    putOpt("driveAudioFileName", r.driveAudioFileName)
                }
            )
        }
        return arr.toString()
    }

    fun decodeInstructionRecords(json: String?): List<InstructionSyncRecord> {
        if (json.isNullOrBlank()) return emptyList()
        val arr = runCatching { JSONArray(json) }.getOrNull() ?: return emptyList()
        val out = ArrayList<InstructionSyncRecord>(arr.length())
        for (i in 0 until arr.length()) {
            val o = arr.optJSONObject(i) ?: continue
            val record = runCatching {
                InstructionSyncRecord(
                    folderKey = o.getString("folderKey"),
                    songName = o.getString("songName"),
                    documentId = o.getString("documentId"),
                    localSize = o.getLong("localSize"),
                    localLastModified = if (o.has("localLastModified") && !o.isNull("localLastModified")) {
                        o.getLong("localLastModified")
                    } else {
                        null
                    },
                    songMd5 = o.getString("songMd5"),
                    audioMd5 = o.optStringOrNull("audioMd5"),
                    hasInstructions = o.optBoolean("hasInstructions", false),
                    uploadedAtMs = o.optLong("uploadedAtMs", 0L),
                    driveAudioFileId = o.optStringOrNull("driveAudioFileId"),
                    driveMetadataFileId = o.optStringOrNull("driveMetadataFileId"),
                    driveAudioFileName = o.optStringOrNull("driveAudioFileName")
                )
            }.getOrNull()
            if (record != null) out += record
        }
        return out
    }

    /** Pending partials are stored as a list of {folderKey, name} pairs. */
    fun encodePending(pending: Set<Pair<String, String>>): String {
        val arr = JSONArray()
        pending.forEach { (key, name) ->
            arr.put(JSONObject().put("folderKey", key).put("name", name))
        }
        return arr.toString()
    }

    fun decodePending(json: String?): Set<Pair<String, String>> {
        if (json.isNullOrBlank()) return emptySet()
        val arr = runCatching { JSONArray(json) }.getOrNull() ?: return emptySet()
        val out = LinkedHashSet<Pair<String, String>>()
        for (i in 0 until arr.length()) {
            val o = arr.optJSONObject(i) ?: continue
            val key = o.optStringOrNull("folderKey") ?: continue
            val name = o.optStringOrNull("name") ?: continue
            out += key to name
        }
        return out
    }

    fun encodeLines(lines: List<String>): String = JSONArray().apply { lines.forEach { put(it) } }.toString()

    fun decodeLines(json: String?): List<String> {
        if (json.isNullOrBlank()) return emptyList()
        val arr = runCatching { JSONArray(json) }.getOrNull() ?: return emptyList()
        return (0 until arr.length()).mapNotNull { arr.optString(it, null) }
    }

    private fun JSONObject.optStringOrNull(key: String): String? =
        if (has(key) && !isNull(key)) optString(key).takeIf { it.isNotEmpty() } else null
}
