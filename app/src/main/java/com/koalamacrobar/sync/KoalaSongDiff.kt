package com.koalamacrobar.sync

import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.File
import java.security.MessageDigest
import java.util.Locale
import java.util.zip.ZipEntry
import java.util.zip.ZipFile

/**
 * Pure JVM archive inspection helper for `.koala` songs used by canonical hot-swap replacement.
 *
 * Design choice — preserving Tyler's local INSTRUCTIONS pad audio:
 * Macro Bar relies on **upload-first + Mark re-publish** rather than mutating/re-packing Mark's
 * downloaded `.koala` zip on-device:
 * 1. [KoalaSongSyncer] always runs [KoalaInstructionsUploader] BEFORE downloading or replacing
 *    any local `.koala` file, so any local INSTRUCTIONS recording is uploaded to
 *    `Agent Bridge/instructions-inbox/` while the local copy is still intact.
 * 2. Re-injecting local audio directly into Mark's newly downloaded `.koala` zip risks
 *    `sampleId` collisions, stale waveform/pad metadata, or re-planting an already-processed
 *    instruction onto Mark's fresh revision.
 * 3. Safety net: if a canonical song has local modifications *beyond* the INSTRUCTIONS pad, OR
 *    if the local INSTRUCTIONS pad recording could not be uploaded before replacement, Macro Bar
 *    writes a verified timestamped backup (`<Song>-backup-YYYYMMDD-HHMM.koala`) in Koala's songs
 *    folder before replacing the canonical file in place.
 */
object KoalaSongDiff {

    private const val SAMPLER_JSON_SUFFIX = "sampler/sampler.json"
    private const val MAX_SAMPLER_JSON_BYTES = 4L * 1024L * 1024L

    /**
     * Computes a deterministic SHA-256 fingerprint of all content in [koalaZipFile] EXCEPT the
     * INSTRUCTIONS pad entry in `sampler/sampler.json`, its corresponding sample entry in
     * `samples[]`, and its audio file (`sampler/<sampleId>.*`).
     *
     * Comparing this hash between a downloaded canonical baseline and a locally modified copy lets
     * [KoalaSongSyncer] distinguish "edited only the INSTRUCTIONS pad" from "local edits beyond
     * the INSTRUCTIONS pad" (BPM, sequences, other pads, effects, `song.json`, etc.).
     *
     * Returns `null` if [koalaZipFile] is missing, empty, or not a readable zip archive. Callers
     * should treat `null` conservatively (create a timestamped backup when content differs).
     */
    fun computeNonInstructionHash(
        koalaZipFile: File,
        targetLabel: String = KoalaSyncConstants.INSTRUCTIONS_PAD_LABEL
    ): String? {
        if (!koalaZipFile.exists() || koalaZipFile.length() <= 0L) return null

        val zip = try {
            ZipFile(koalaZipFile)
        } catch (_: Throwable) {
            return null
        }

        return zip.use { archive ->
            val entries = archive.entries().asSequence()
                .filter { !it.isDirectory }
                .map { normalizePath(it.name) to it }
                .sortedBy { it.first }
                .toList()

            val samplerPair = entries.firstOrNull { (norm, _) ->
                norm.equals(SAMPLER_JSON_SUFFIX, ignoreCase = true) ||
                    norm.endsWith("/$SAMPLER_JSON_SUFFIX", ignoreCase = true)
            }

            var normalizedSamplerJson: String? = null
            val excludedAudioPrefixes = mutableSetOf<String>()

            if (samplerPair != null) {
                val (samplerNormPath, samplerEntry) = samplerPair
                val samplerDirPrefix = extractDirectoryPrefix(samplerNormPath)
                val samplerText = try {
                    readEntryTextLimited(archive, samplerEntry, MAX_SAMPLER_JSON_BYTES)
                } catch (_: Throwable) {
                    return@use null
                }
                val root = try {
                    JSONObject(samplerText)
                } catch (_: Throwable) {
                    return@use null
                }

                val instructionResult = stripInstructionsFromSamplerJson(root, targetLabel)
                normalizedSamplerJson = canonicalizeJson(instructionResult.strippedRoot)
                instructionResult.excludedSampleIds.forEach { sampleId ->
                    excludedAudioPrefixes += "${samplerDirPrefix}$sampleId.".lowercase(Locale.US)
                }
            }

            val digest = MessageDigest.getInstance("SHA-256")
            val buf = ByteArray(64 * 1024)

            for ((normPath, entry) in entries) {
                val lowerPath = normPath.lowercase(Locale.US)
                if (samplerPair != null && normPath == samplerPair.first) {
                    digest.update("JSON:".toByteArray(Charsets.UTF_8))
                    digest.update(lowerPath.toByteArray(Charsets.UTF_8))
                    digest.update(0)
                    digest.update(normalizedSamplerJson.orEmpty().toByteArray(Charsets.UTF_8))
                    digest.update(0)
                    continue
                }
                if (excludedAudioPrefixes.any { prefix -> lowerPath.startsWith(prefix) }) {
                    continue
                }

                digest.update("FILE:".toByteArray(Charsets.UTF_8))
                digest.update(lowerPath.toByteArray(Charsets.UTF_8))
                digest.update(0)
                archive.getInputStream(entry).use { input ->
                    while (true) {
                        val n = input.read(buf)
                        if (n < 0) break
                        digest.update(buf, 0, n)
                    }
                }
                digest.update(0)
            }

            digest.digest().joinToString("") { "%02x".format(it) }
        }
    }

    private data class StrippedSampler(
        val strippedRoot: JSONObject,
        val excludedSampleIds: Set<Int>
    )

    private fun stripInstructionsFromSamplerJson(
        root: JSONObject,
        targetLabel: String
    ): StrippedSampler {
        val pads = root.optJSONArray("pads") ?: return StrippedSampler(root, emptySet())
        val recordedSampleIds = collectRecordedSampleIds(root)

        val instructionPadIndices = mutableSetOf<Int>()
        for (i in 0 until pads.length()) {
            val pad = pads.optJSONObject(i) ?: continue
            val label = pad.optString("label", "").trim()
            if (label.equals(targetLabel, ignoreCase = true)) {
                instructionPadIndices += i
            }
        }
        if (instructionPadIndices.isEmpty()) {
            for (i in 0 until pads.length()) {
                val pad = pads.optJSONObject(i) ?: continue
                val padIndex = optIntFlexible(pad, "pad")
                if (padIndex != KoalaSyncConstants.INSTRUCTIONS_FALLBACK_PAD_INDEX) continue
                val label = pad.optString("label", "").trim()
                val sampleId = optIntFlexible(pad, "sampleId")
                if (label.isEmpty() || (sampleId != null && sampleId in recordedSampleIds)) {
                    instructionPadIndices += i
                }
            }
        }

        if (instructionPadIndices.isEmpty()) {
            return StrippedSampler(root, emptySet())
        }

        val instructionSampleIds = mutableSetOf<Int>()
        val otherPadSampleIds = mutableSetOf<Int>()
        val keptPads = JSONArray()
        for (i in 0 until pads.length()) {
            val pad = pads.optJSONObject(i)
            val sampleId = pad?.let { optIntFlexible(it, "sampleId") }
            if (i in instructionPadIndices) {
                if (sampleId != null && sampleId > 0) {
                    instructionSampleIds += sampleId
                }
            } else {
                if (sampleId != null && sampleId > 0) {
                    otherPadSampleIds += sampleId
                }
                keptPads.put(pads.get(i))
            }
        }

        // Only exclude sample IDs not referenced by any other pad.
        val exclusivelyInstructionSampleIds = instructionSampleIds - otherPadSampleIds

        val stripped = JSONObject(root.toString())
        stripped.put("pads", keptPads)

        val samples = stripped.optJSONArray("samples")
        if (samples != null && exclusivelyInstructionSampleIds.isNotEmpty()) {
            val keptSamples = JSONArray()
            for (i in 0 until samples.length()) {
                val sample = samples.optJSONObject(i)
                val id = sample?.let { optIntFlexible(it, "id") }
                if (id != null && id in exclusivelyInstructionSampleIds) continue
                keptSamples.put(samples.get(i))
            }
            stripped.put("samples", keptSamples)
        }

        return StrippedSampler(stripped, exclusivelyInstructionSampleIds)
    }

    private fun canonicalizeJson(value: Any?): String = when (value) {
        null, JSONObject.NULL -> "null"
        is JSONObject -> {
            val keys = value.keys().asSequence().toList().sorted()
            keys.joinToString(prefix = "{", postfix = "}", separator = ",") { key ->
                "${JSONObject.quote(key)}:${canonicalizeJson(value.opt(key))}"
            }
        }
        is JSONArray -> {
            (0 until value.length()).joinToString(prefix = "[", postfix = "]", separator = ",") { i ->
                canonicalizeJson(value.opt(i))
            }
        }
        is String -> JSONObject.quote(value)
        is Boolean, is Number -> value.toString()
        else -> JSONObject.quote(value.toString())
    }

    private fun readEntryTextLimited(zip: ZipFile, entry: ZipEntry, maxBytes: Long): String {
        val out = ByteArrayOutputStream()
        var total = 0L
        zip.getInputStream(entry).use { input ->
            val buf = ByteArray(16 * 1024)
            while (true) {
                val n = input.read(buf)
                if (n < 0) break
                total += n
                if (total > maxBytes) {
                    throw IllegalStateException("${entry.name} exceeds $maxBytes byte limit")
                }
                out.write(buf, 0, n)
            }
        }
        return out.toString(Charsets.UTF_8.name())
    }

    private fun normalizePath(name: String): String {
        var cleaned = name.replace('\\', '/')
        while (cleaned.startsWith("./")) cleaned = cleaned.removePrefix("./")
        while (cleaned.startsWith("/")) cleaned = cleaned.removePrefix("/")
        return cleaned
    }

    private fun extractDirectoryPrefix(normalizedSamplerJsonPath: String): String {
        val slash = normalizedSamplerJsonPath.lastIndexOf('/')
        return if (slash >= 0) normalizedSamplerJsonPath.substring(0, slash + 1) else ""
    }

    private fun collectRecordedSampleIds(root: JSONObject): Set<Int> {
        val samples = root.optJSONArray("samples") ?: return emptySet()
        val ids = mutableSetOf<Int>()
        for (i in 0 until samples.length()) {
            val sample = samples.optJSONObject(i) ?: continue
            val id = optIntFlexible(sample, "id") ?: continue
            val source = sample.optJSONObject("metadata")?.optString("source", "")?.trim().orEmpty()
            if (source.equals("Recorded", ignoreCase = true)) {
                ids += id
            }
        }
        return ids
    }

    private fun optIntFlexible(obj: JSONObject, key: String): Int? {
        if (!obj.has(key) || obj.isNull(key)) return null
        val raw = obj.opt(key) ?: return null
        return when (raw) {
            is Number -> raw.toInt()
            is String -> raw.trim().toIntOrNull()
            else -> null
        }
    }
}
