package com.koalamacrobar.sync

import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.math.BigDecimal
import java.security.MessageDigest
import java.util.zip.ZipEntry
import java.util.zip.ZipFile
import java.util.zip.ZipOutputStream

/**
 * Pure Kotlin/JVM three-way merge for `.koala` song archives. No Android APIs, no syncer or
 * uploader involvement: given three files it writes a fourth and reports what happened.
 *
 * Sides: [base] is the last common ancestor, [yours] is Tyler's phone copy, [mine] is Mark's
 * copy. Merge units, each compared by canonical JSON (sorted keys, normalized numbers) or by
 * content hash for binary entries:
 *
 * - Sampler pads by pad index (`sampler/sampler.json` `pads[]`), together with the referenced
 *   `samples[]` metadata and `sampler/<sampleId>.*` audio. `sampleId` itself is excluded from
 *   comparison, so a pure renumbering is not a change.
 * - Sequences by index (`sequence.json` `sequences[]`).
 * - Mixer buses by index plus `master` (`mixer.json`, which may be absent on any side).
 * - Every other top-level key of `song.json` / `sequence.json` (bpm, name, ...) as a scalar
 *   unit, and likewise leftover keys of `sampler.json` / `mixer.json`.
 * - Every remaining zip entry (bg.png, unreferenced audio, ...) by path.
 *
 * Per unit: changed only by mine -> applied; changed only by yours -> kept; changed by both
 * to the same value -> taken silently; changed by both differently (including delete-vs-edit
 * and add-vs-add) -> conflict. Yours always wins a conflict in place. Where possible mine's
 * version is preserved as an alternate: a conflicting pad is copied to the lowest free pad
 * slot (0-63) with label suffix " (Mark)" and a remapped `sampleId` (fresh sample metadata +
 * audio entry), and a conflicting sequence is appended after the existing sequences.
 *
 * Sample-id safety: pads sourced from yours keep their ids; pads sourced from mine keep their
 * id only if it is unclaimed or already holds identical sample content, otherwise they are
 * remapped to a fresh id so audio is never silently overwritten. Orphaned sample metadata /
 * audio from yours is left in place (harmless in Koala) rather than pruned.
 *
 * A structured JSON file that fails to parse on any side falls back to being merged as one
 * opaque zip entry by path.
 */
object KoalaThreeWayMerge {

    data class MergeReport(
        val conflicts: List<String>,
        val appliedMine: List<String>,
        val keptYours: List<String>,
        val alternatePads: Int,
        val alternateSequences: Int
    )

    private const val SONG_JSON = "song.json"
    private const val SEQUENCE_JSON = "sequence.json"
    private const val MIXER_JSON = "mixer.json"
    private const val SAMPLER_JSON_SUFFIX = "sampler/sampler.json"
    private const val MAX_PAD_INDEX = 63 // banks A-D, 16 pads each
    private const val ALTERNATE_LABEL_SUFFIX = " (Mark)"

    fun merge(base: File, yours: File, mine: File, out: File): MergeReport {
        val baseArchive = readArchive(base)
        val yoursArchive = readArchive(yours)
        val mineArchive = readArchive(mine)
        val archives = listOf(baseArchive, yoursArchive, mineArchive)

        val report = ReportBuilder()
        val output = LinkedHashMap(yoursArchive.entries)

        // Locate structured files. sampler.json may carry a directory prefix; the rest live
        // at the zip root in every observed .koala.
        val samplerPath = archives.firstNotNullOfOrNull { archive ->
            archive.entries.keys.firstOrNull {
                it.equals(SAMPLER_JSON_SUFFIX, ignoreCase = true) ||
                    it.endsWith("/$SAMPLER_JSON_SUFFIX", ignoreCase = true)
            }
        }
        val samplerDir = samplerPath?.removeSuffix("sampler.json").orEmpty()

        fun structured(path: String?): JSONObject? {
            if (path == null) return null
            // Structured only if every present copy parses; otherwise opaque entry merge.
            var anyPresent = false
            for (archive in archives) {
                val bytes = archive.entries[path] ?: continue
                anyPresent = true
                parseJsonObject(bytes) ?: return null
            }
            if (!anyPresent) return null
            return parseJsonObject(yoursArchive.entries[path]) ?: JSONObject()
        }

        val songOut = structured(SONG_JSON)
        val sequenceOut = structured(SEQUENCE_JSON)
        val mixerOut = structured(MIXER_JSON)
        val samplerOut = structured(samplerPath)
        val structuredPaths = mutableSetOf<String>()
        if (songOut != null) structuredPaths += SONG_JSON
        if (sequenceOut != null) structuredPaths += SEQUENCE_JSON
        if (mixerOut != null) structuredPaths += MIXER_JSON
        if (samplerOut != null && samplerPath != null) structuredPaths += samplerPath

        fun jsonOf(archive: Archive, path: String?): JSONObject? =
            path?.let { archive.entries[it] }?.let { parseJsonObject(it) }

        // ---- Sampler pads (also decides which audio entries are pad-owned) -------------
        val padSets = archives.map { archive ->
            if (samplerOut == null) emptyMap() else parsePads(archive, jsonOf(archive, samplerPath), samplerDir)
        }
        val ownedAudioPaths = padSets.flatMap { pads -> pads.values.mapNotNull { it.audioPath } }.toSet()

        // ---- Opaque zip entries by path -------------------------------------------------
        val otherPaths = archives.flatMap { it.entries.keys }.toSet()
            .filter { it !in structuredPaths && it !in ownedAudioPaths }
            .sorted()
        for (path in otherPaths) {
            val b = baseArchive.entries[path]?.let { sha256(it) }
            val y = yoursArchive.entries[path]?.let { sha256(it) }
            val m = mineArchive.entries[path]?.let { sha256(it) }
            when (decide(b, y, m)) {
                Decision.SAME -> Unit
                Decision.MINE -> {
                    val bytes = mineArchive.entries[path]
                    if (bytes == null) output.remove(path) else output[path] = bytes
                    report.appliedMine += "entry $path"
                }
                Decision.YOURS -> report.keptYours += "entry $path"
                Decision.CONFLICT -> report.conflicts += "entry $path: both changed; kept yours"
            }
        }

        // ---- Scalar top-level keys ------------------------------------------------------
        fun mergeScalars(path: String, outJson: JSONObject?, excludeKeys: Set<String>) {
            if (outJson == null) return
            val jsons = archives.map { jsonOf(it, path) }
            val keys = jsons.flatMap { json -> json?.keys()?.asSequence()?.toList().orEmpty() }
                .toSet().filter { it !in excludeKeys }.sorted()
            for (key in keys) {
                fun fingerprint(json: JSONObject?): String? =
                    if (json == null || !json.has(key)) null else canonical(json.opt(key))
                val label = "$path:$key"
                when (decide(fingerprint(jsons[0]), fingerprint(jsons[1]), fingerprint(jsons[2]))) {
                    Decision.SAME -> Unit
                    Decision.MINE -> {
                        val mineJson = jsons[2]
                        if (mineJson == null || !mineJson.has(key)) {
                            outJson.remove(key)
                        } else {
                            outJson.put(key, deepCopyValue(mineJson.opt(key)))
                        }
                        report.appliedMine += label
                    }
                    Decision.YOURS -> report.keptYours += label
                    Decision.CONFLICT -> report.conflicts += "$label: both changed; kept yours"
                }
            }
        }
        mergeScalars(SONG_JSON, songOut, emptySet())
        mergeScalars(SEQUENCE_JSON, sequenceOut, setOf("sequences"))
        mergeScalars(MIXER_JSON, mixerOut, setOf("buses", "master"))
        if (samplerPath != null) mergeScalars(samplerPath, samplerOut, setOf("pads", "samples"))

        // ---- Sequences by index ---------------------------------------------------------
        if (sequenceOut != null) {
            val arrays = archives.map { jsonOf(it, SEQUENCE_JSON)?.optJSONArray("sequences") }
            val chosen = mutableListOf<Any>()
            val alternates = mutableListOf<Any>()
            val alternateConflictLabels = mutableListOf<String>()
            val count = arrays.maxOf { it?.length() ?: 0 }
            for (index in 0 until count) {
                fun element(array: JSONArray?): Any? =
                    if (array == null || index >= array.length()) null else array.opt(index)
                val b = element(arrays[0]); val y = element(arrays[1]); val m = element(arrays[2])
                val label = "sequence $index"
                when (decide(canonicalOrNull(b), canonicalOrNull(y), canonicalOrNull(m))) {
                    Decision.SAME -> if (y != null) chosen += deepCopyValue(y)
                    Decision.MINE -> {
                        if (m != null) chosen += deepCopyValue(m)
                        report.appliedMine += label
                    }
                    Decision.YOURS -> {
                        if (y != null) chosen += deepCopyValue(y)
                        report.keptYours += label
                    }
                    Decision.CONFLICT -> {
                        if (y != null) chosen += deepCopyValue(y)
                        if (m != null) {
                            alternates += deepCopyValue(m)
                            report.alternateSequences++
                            alternateConflictLabels += label
                        } else {
                            report.conflicts += "$label: both changed; kept yours, mine had deleted it"
                        }
                    }
                }
            }
            alternateConflictLabels.forEachIndexed { ordinal, label ->
                report.conflicts += "$label: both changed; kept yours, " +
                    "mine appended as sequence ${chosen.size + ordinal}"
            }
            val mergedSequences = JSONArray()
            (chosen + alternates).forEach { mergedSequences.put(it) }
            sequenceOut.put("sequences", mergedSequences)
            // Keep currSequenceId pointing at a real sequence after deletions/appends.
            val curr = optIntFlexible(sequenceOut, "currSequenceId")
            if (curr != null && mergedSequences.length() > 0 && curr >= mergedSequences.length()) {
                sequenceOut.put("currSequenceId", mergedSequences.length() - 1)
            }
        }

        // ---- Mixer buses by index + master ----------------------------------------------
        if (mixerOut != null) {
            val mixerJsons = archives.map { jsonOf(it, MIXER_JSON) }
            val busArrays = mixerJsons.map { it?.optJSONArray("buses") }
            val chosenBuses = mutableListOf<Any?>()
            val count = busArrays.maxOf { it?.length() ?: 0 }
            for (index in 0 until count) {
                fun element(array: JSONArray?): Any? =
                    if (array == null || index >= array.length()) null else array.opt(index)
                val b = element(busArrays[0]); val y = element(busArrays[1]); val m = element(busArrays[2])
                val name = listOf(y, m, b).firstNotNullOfOrNull {
                    (it as? JSONObject)?.optString("name")?.takeIf { name -> name.isNotBlank() }
                }
                val label = if (name != null) "mixer bus $index ($name)" else "mixer bus $index"
                when (decide(canonicalOrNull(b), canonicalOrNull(y), canonicalOrNull(m))) {
                    Decision.SAME -> chosenBuses += y?.let { deepCopyValue(it) }
                    Decision.MINE -> {
                        chosenBuses += m?.let { deepCopyValue(it) }
                        report.appliedMine += label
                    }
                    Decision.YOURS -> {
                        chosenBuses += y?.let { deepCopyValue(it) }
                        report.keptYours += label
                    }
                    Decision.CONFLICT -> {
                        chosenBuses += y?.let { deepCopyValue(it) }
                        report.conflicts += "$label: both changed; kept yours"
                    }
                }
            }
            while (chosenBuses.isNotEmpty() && chosenBuses.last() == null) {
                chosenBuses.removeAt(chosenBuses.lastIndex)
            }
            if (chosenBuses.isEmpty()) {
                mixerOut.remove("buses")
            } else {
                val buses = JSONArray()
                chosenBuses.forEach { buses.put(it ?: JSONObject.NULL) }
                mixerOut.put("buses", buses)
            }

            fun master(json: JSONObject?): Any? =
                if (json == null || !json.has("master") || json.isNull("master")) null else json.opt("master")
            val bMaster = master(mixerJsons[0]); val yMaster = master(mixerJsons[1]); val mMaster = master(mixerJsons[2])
            when (decide(canonicalOrNull(bMaster), canonicalOrNull(yMaster), canonicalOrNull(mMaster))) {
                Decision.SAME -> Unit
                Decision.MINE -> {
                    if (mMaster == null) mixerOut.remove("master") else mixerOut.put("master", deepCopyValue(mMaster))
                    report.appliedMine += "mixer master"
                }
                Decision.YOURS -> report.keptYours += "mixer master"
                Decision.CONFLICT -> report.conflicts += "mixer master: both changed; kept yours"
            }
        }

        // ---- Pads: decide winners, place alternates, assign sample ids ------------------
        if (samplerOut != null && samplerPath != null) {
            val chosenPads = mutableListOf<ChosenPad>()
            val alternateCandidates = mutableListOf<PadUnit>()
            val indices = padSets.flatMap { it.keys }.toSet().sorted()
            for (index in indices) {
                val b = padSets[0][index]; val y = padSets[1][index]; val m = padSets[2][index]
                when (decide(b?.fingerprint, y?.fingerprint, m?.fingerprint)) {
                    Decision.SAME -> if (y != null) chosenPads += ChosenPad(index, y, fromMine = false)
                    Decision.MINE -> {
                        if (m != null) chosenPads += ChosenPad(index, m, fromMine = true)
                        report.appliedMine += padLabel(index, m ?: b)
                    }
                    Decision.YOURS -> {
                        if (y != null) chosenPads += ChosenPad(index, y, fromMine = false)
                        report.keptYours += padLabel(index, y ?: b)
                    }
                    Decision.CONFLICT -> {
                        if (y != null) chosenPads += ChosenPad(index, y, fromMine = false)
                        if (m != null) {
                            alternateCandidates += m
                        } else {
                            report.conflicts += "${padLabel(index, y)}: both changed; " +
                                "kept yours, mine had deleted it"
                        }
                    }
                }
            }

            val usedSlots = chosenPads.map { it.index }.toMutableSet()
            for (candidate in alternateCandidates) {
                val freeSlot = (0..MAX_PAD_INDEX).firstOrNull { it !in usedSlots }
                if (freeSlot == null) {
                    report.conflicts += "${padLabel(candidate.index, candidate)}: both changed; " +
                        "kept yours, no free pad slot for mine"
                } else {
                    usedSlots += freeSlot
                    val alternateLabel = candidate.label.ifBlank { "PAD ${candidate.index}" } +
                        ALTERNATE_LABEL_SUFFIX
                    chosenPads += ChosenPad(
                        index = freeSlot,
                        unit = candidate,
                        fromMine = true,
                        isAlternate = true,
                        labelOverride = alternateLabel
                    )
                    report.alternatePads++
                    report.conflicts += "${padLabel(candidate.index, candidate)}: both changed; " +
                        "kept yours, mine saved as alternate pad $freeSlot ($alternateLabel)"
                }
            }

            writePadsAndSamples(
                chosenPads = chosenPads,
                yoursSampler = jsonOf(yoursArchive, samplerPath),
                samplerDir = samplerDir,
                samplerOut = samplerOut,
                output = output
            )
        }

        // ---- Write structured JSON back into the entry map ------------------------------
        fun putJson(path: String, json: JSONObject?) {
            if (json != null) output[path] = json.toString().toByteArray(Charsets.UTF_8)
        }
        putJson(SONG_JSON, songOut)
        putJson(SEQUENCE_JSON, sequenceOut)
        if (samplerPath != null) putJson(samplerPath, samplerOut)
        if (mixerOut != null) {
            // Absent mixer.json means "no mixer FX" in Koala; don't invent an empty one.
            if (mixerOut.length() == 0) output.remove(MIXER_JSON) else putJson(MIXER_JSON, mixerOut)
        }

        writeArchive(out, output)
        return report.build()
    }

    // -------------------------------------------------------------------------------------
    // Pads / samples
    // -------------------------------------------------------------------------------------

    private class PadUnit(
        val index: Int,
        val padJson: JSONObject,
        val sampleId: Int?,
        val sampleJson: JSONObject?,
        val audioPath: String?,
        val audioBytes: ByteArray?,
        val fingerprint: String
    ) {
        val label: String get() = padJson.optString("label", "").trim()
        /** Sample metadata + audio identity, independent of the numeric id. */
        val sampleFingerprint: String
            get() = canonical(sampleJson?.let { withoutKey(it, "id") }) + "|" +
                (audioBytes?.let { sha256(it) } ?: "no-audio")
    }

    private class ChosenPad(
        val index: Int,
        val unit: PadUnit,
        val fromMine: Boolean,
        val isAlternate: Boolean = false,
        val labelOverride: String? = null
    )

    private fun parsePads(archive: Archive, samplerJson: JSONObject?, samplerDir: String): Map<Int, PadUnit> {
        val pads = samplerJson?.optJSONArray("pads") ?: return emptyMap()
        val samplesById = mutableMapOf<Int, JSONObject>()
        val samples = samplerJson.optJSONArray("samples")
        if (samples != null) {
            for (i in 0 until samples.length()) {
                val sample = samples.optJSONObject(i) ?: continue
                val id = optIntFlexible(sample, "id") ?: continue
                samplesById[id] = sample
            }
        }
        val result = LinkedHashMap<Int, PadUnit>()
        for (i in 0 until pads.length()) {
            val pad = pads.optJSONObject(i) ?: continue
            val index = optIntFlexible(pad, "pad") ?: i
            val sampleId = optIntFlexible(pad, "sampleId")?.takeIf { it > 0 }
            val audioPath = sampleId?.let { findAudioPath(archive, samplerDir, it) }
            val audioBytes = audioPath?.let { archive.entries[it] }
            val sampleJson = sampleId?.let { samplesById[it] }
            val padForFingerprint = withoutKey(pad, "sampleId").apply { put("pad", index) }
            val fingerprint = canonical(padForFingerprint) + "|" +
                canonical(sampleJson?.let { withoutKey(it, "id") }) + "|" +
                (audioBytes?.let { sha256(it) } ?: "no-audio")
            result[index] = PadUnit(index, pad, sampleId, sampleJson, audioPath, audioBytes, fingerprint)
        }
        return result
    }

    private fun findAudioPath(archive: Archive, samplerDir: String, sampleId: Int): String? {
        val prefix = "$samplerDir$sampleId."
        val candidates = archive.entries.keys.filter { it.startsWith(prefix, ignoreCase = true) }
        return candidates.firstOrNull { it.endsWith(".wav", ignoreCase = true) }
            ?: candidates.sorted().firstOrNull()
    }

    private fun writePadsAndSamples(
        chosenPads: List<ChosenPad>,
        yoursSampler: JSONObject?,
        samplerDir: String,
        samplerOut: JSONObject,
        output: LinkedHashMap<String, ByteArray>
    ) {
        // Start from yours' sample pool (orphans included) and yours' audio entries, which
        // are already in [output]. Mine-sourced pads add/remap on top of that.
        val outputSamples = LinkedHashMap<Int, JSONObject>()
        val yoursSamples = yoursSampler?.optJSONArray("samples")
        if (yoursSamples != null) {
            for (i in 0 until yoursSamples.length()) {
                val sample = yoursSamples.optJSONObject(i) ?: continue
                val id = optIntFlexible(sample, "id") ?: continue
                outputSamples[id] = JSONObject(sample.toString())
            }
        }
        // id -> sample content fingerprint already occupying that id in the output.
        val claimed = mutableMapOf<Int, String>()
        for ((id, sample) in outputSamples) {
            val audioPath = output.keys.firstOrNull {
                it.startsWith("$samplerDir$id.", ignoreCase = true)
            }
            claimed[id] = canonical(withoutKey(sample, "id")) + "|" +
                (audioPath?.let { sha256(output.getValue(it)) } ?: "no-audio")
        }
        // Yours-sourced pads claim their ids even if samples[] metadata is missing, and
        // orphan audio files claim theirs, so a mine-sourced pad can never overwrite them.
        for (chosen in chosenPads) {
            if (!chosen.fromMine) {
                chosen.unit.sampleId?.let { claimed.putIfAbsent(it, chosen.unit.sampleFingerprint) }
            }
        }
        for (audioId in outputAudioIds(output, samplerDir)) {
            claimed.putIfAbsent(audioId, "orphan-audio")
        }
        var nextSampleId = (claimed.keys + outputAudioIds(output, samplerDir)).maxOrNull()?.plus(1) ?: 1

        val padsOut = JSONArray()
        // Yours-sourced pads claim their ids first; mine-sourced pads remap on collision.
        val ordered = chosenPads.sortedWith(compareBy({ it.fromMine }, { it.index }))
        val padJsonByIndex = mutableMapOf<Int, JSONObject>()
        for (chosen in ordered) {
            val unit = chosen.unit
            val padJson = JSONObject(unit.padJson.toString())
            padJson.put("pad", chosen.index)
            if (chosen.labelOverride != null) padJson.put("label", chosen.labelOverride)

            val desiredId = unit.sampleId
            if (desiredId != null && chosen.fromMine) {
                val occupant = claimed[desiredId]
                val assignedId = if (!chosen.isAlternate &&
                    (occupant == null || occupant == unit.sampleFingerprint)
                ) {
                    desiredId
                } else {
                    nextSampleId++
                }
                if (unit.sampleJson != null) {
                    outputSamples[assignedId] =
                        JSONObject(unit.sampleJson.toString()).apply { put("id", assignedId) }
                }
                if (unit.audioBytes != null) {
                    val extension = unit.audioPath?.substringAfterLast('.', "wav") ?: "wav"
                    output["$samplerDir$assignedId.$extension"] = unit.audioBytes
                }
                claimed[assignedId] = unit.sampleFingerprint
                if (assignedId >= nextSampleId) nextSampleId = assignedId + 1
                padJson.put("sampleId", assignedId)
            }
            padJsonByIndex[chosen.index] = padJson
        }
        padJsonByIndex.keys.sorted().forEach { padsOut.put(padJsonByIndex.getValue(it)) }
        samplerOut.put("pads", padsOut)

        val samplesOut = JSONArray()
        outputSamples.keys.sorted().forEach { samplesOut.put(outputSamples.getValue(it)) }
        samplerOut.put("samples", samplesOut)
    }

    private fun outputAudioIds(output: Map<String, ByteArray>, samplerDir: String): Set<Int> =
        output.keys.mapNotNull { path ->
            if (!path.startsWith(samplerDir, ignoreCase = true)) return@mapNotNull null
            path.removePrefix(samplerDir).substringBefore('.').toIntOrNull()
        }.toSet()

    private fun padLabel(index: Int, unit: PadUnit?): String {
        val label = unit?.label.orEmpty()
        return if (label.isBlank()) "pad $index" else "pad $index ($label)"
    }

    // -------------------------------------------------------------------------------------
    // Three-way decision + canonical JSON
    // -------------------------------------------------------------------------------------

    private enum class Decision { SAME, MINE, YOURS, CONFLICT }

    /** Fingerprints are null when the unit is absent on that side. */
    private fun decide(base: String?, yours: String?, mine: String?): Decision = when {
        yours == mine -> Decision.SAME
        base == yours -> Decision.MINE
        base == mine -> Decision.YOURS
        else -> Decision.CONFLICT
    }

    private fun canonicalOrNull(value: Any?): String? = value?.let { canonical(it) }

    /** Deterministic JSON: sorted object keys, numbers normalized (124 == 124.0). */
    private fun canonical(value: Any?): String = when (value) {
        null, JSONObject.NULL -> "null"
        is JSONObject -> value.keys().asSequence().toList().sorted()
            .joinToString(prefix = "{", postfix = "}", separator = ",") { key ->
                "${JSONObject.quote(key)}:${canonical(value.opt(key))}"
            }
        is JSONArray -> (0 until value.length())
            .joinToString(prefix = "[", postfix = "]", separator = ",") { canonical(value.opt(it)) }
        is String -> JSONObject.quote(value)
        is Boolean -> value.toString()
        is Number -> try {
            BigDecimal(value.toString()).stripTrailingZeros().toPlainString()
        } catch (_: NumberFormatException) {
            value.toString()
        }
        else -> JSONObject.quote(value.toString())
    }

    private fun withoutKey(json: JSONObject, key: String): JSONObject =
        JSONObject(json.toString()).apply { remove(key) }

    private fun deepCopyValue(value: Any?): Any = when (value) {
        is JSONObject -> JSONObject(value.toString())
        is JSONArray -> JSONArray(value.toString())
        null -> JSONObject.NULL
        else -> value
    }

    private fun optIntFlexible(obj: JSONObject, key: String): Int? {
        if (!obj.has(key) || obj.isNull(key)) return null
        return when (val raw = obj.opt(key)) {
            is Number -> raw.toInt()
            is String -> raw.trim().toIntOrNull()
            else -> null
        }
    }

    // -------------------------------------------------------------------------------------
    // Zip IO
    // -------------------------------------------------------------------------------------

    private class Archive(val entries: LinkedHashMap<String, ByteArray>)

    private fun readArchive(file: File): Archive {
        require(file.isFile) { "Koala archive not found: ${file.path}" }
        val entries = LinkedHashMap<String, ByteArray>()
        ZipFile(file).use { zip ->
            for (entry in zip.entries()) {
                if (entry.isDirectory) continue
                entries[normalizePath(entry.name)] = zip.getInputStream(entry).use { it.readBytes() }
            }
        }
        return Archive(entries)
    }

    private fun writeArchive(out: File, entries: Map<String, ByteArray>) {
        out.parentFile?.mkdirs()
        val tmp = File(out.parentFile ?: File("."), out.name + ".merge-tmp")
        ZipOutputStream(tmp.outputStream().buffered()).use { zip ->
            for ((path, bytes) in entries.toSortedMap()) {
                val entry = ZipEntry(path).apply {
                    method = ZipEntry.DEFLATED
                    time = 315_532_800_000L // 1980-01-01, deterministic output
                }
                zip.putNextEntry(entry)
                zip.write(bytes)
                zip.closeEntry()
            }
        }
        if (!tmp.renameTo(out)) {
            tmp.copyTo(out, overwrite = true)
            tmp.delete()
        }
    }

    private fun normalizePath(name: String): String {
        var cleaned = name.replace('\\', '/')
        while (cleaned.startsWith("./")) cleaned = cleaned.removePrefix("./")
        while (cleaned.startsWith("/")) cleaned = cleaned.removePrefix("/")
        return cleaned
    }

    private fun parseJsonObject(bytes: ByteArray?): JSONObject? {
        if (bytes == null) return null
        return try {
            JSONObject(String(bytes, Charsets.UTF_8))
        } catch (_: Throwable) {
            null
        }
    }

    private fun sha256(bytes: ByteArray): String =
        MessageDigest.getInstance("SHA-256").digest(bytes)
            .joinToString("") { "%02x".format(it) }

    private class ReportBuilder {
        val conflicts = mutableListOf<String>()
        val appliedMine = mutableListOf<String>()
        val keptYours = mutableListOf<String>()
        var alternatePads = 0
        var alternateSequences = 0

        fun build() = MergeReport(
            conflicts = conflicts.toList(),
            appliedMine = appliedMine.toList(),
            keptYours = keptYours.toList(),
            alternatePads = alternatePads,
            alternateSequences = alternateSequences
        )
    }
}
