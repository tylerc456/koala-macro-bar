package com.koalamacrobar.sync

import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.security.MessageDigest
import java.util.Locale
import java.util.zip.ZipEntry
import java.util.zip.ZipFile
import kotlin.math.abs

/** Result of inspecting a `.koala` archive for an `INSTRUCTIONS` pad with non-empty audio. */
sealed interface InstructionExtractionResult {
    /** Found a populated, non-silent INSTRUCTIONS pad and extracted its audio to [audioFile]. */
    data class ExtractedAudio(
        val padLabel: String,
        val padIndex: Int?,
        val sampleId: Int,
        val entryName: String,
        val extension: String,
        val mimeType: String,
        val audioFile: File,
        val audioSize: Long,
        val audioMd5: String
    ) : InstructionExtractionResult

    /**
     * Found an INSTRUCTIONS pad that appears to have audio, but extracting the audio entry
     * directly was not possible — callers should fall back to uploading the whole `.koala` file
     * so Mark can extract server-side.
     */
    data class FallbackWholeSong(
        val padLabel: String,
        val padIndex: Int?,
        val sampleId: Int?,
        val reason: String
    ) : InstructionExtractionResult

    /** Found an INSTRUCTIONS pad, but its audio is missing, zero-length, or pure digital silence. */
    data class EmptyAudio(
        val padLabel: String,
        val reason: String
    ) : InstructionExtractionResult

    /** Valid `.koala` archive with no pad labeled INSTRUCTIONS. */
    data object NoInstructionsPad : InstructionExtractionResult

    /** Could not read or parse the `.koala` archive (e.g. truncated or mid-save file). */
    data class ParseError(val reason: String) : InstructionExtractionResult
}

/**
 * Pure JVM extractor for Koala Sampler `.koala` song archives.
 *
 * Reads `sampler/sampler.json` inside the `.koala` zip, locates any pad labeled `INSTRUCTIONS`
 * (case-insensitive, trimmed), extracts its referenced `sampler/<sampleId>.wav` (or other audio
 * extension) to a caller-provided temp file, computes MD5, and verifies the audio is non-empty
 * and non-silent. Never modifies the input `.koala` file.
 */
object KoalaInstructionsExtractor {

    private const val SAMPLER_JSON_SUFFIX = "sampler/sampler.json"
    private const val MAX_SAMPLER_JSON_BYTES = 4L * 1024L * 1024L
    private const val MAX_EXTRACTED_AUDIO_BYTES = 100L * 1024L * 1024L

    private val SUPPORTED_AUDIO_EXTENSIONS = listOf("wav", "flac", "m4a", "mp3", "ogg", "aif", "aiff")

    fun extract(
        koalaZipFile: File,
        outputAudioFile: File,
        targetLabel: String = KoalaSyncConstants.INSTRUCTIONS_PAD_LABEL
    ): InstructionExtractionResult {
        if (!koalaZipFile.exists() || koalaZipFile.length() <= 0L) {
            return InstructionExtractionResult.ParseError("song file is missing or empty")
        }

        val zip = try {
            ZipFile(koalaZipFile)
        } catch (t: Throwable) {
            return InstructionExtractionResult.ParseError("not a valid .koala zip archive: ${describeThrowable(t)}")
        }

        zip.use { archive ->
            val entries = archive.entries().asSequence().filter { !it.isDirectory }.toList()
            val samplerEntry = entries.firstOrNull { entry ->
                val norm = normalizePath(entry.name)
                norm.equals(SAMPLER_JSON_SUFFIX, ignoreCase = true) ||
                    norm.endsWith("/$SAMPLER_JSON_SUFFIX", ignoreCase = true)
            } ?: return InstructionExtractionResult.NoInstructionsPad

            val samplerText = try {
                readEntryTextLimited(archive, samplerEntry, MAX_SAMPLER_JSON_BYTES)
            } catch (t: Throwable) {
                return InstructionExtractionResult.ParseError(
                    "could not read ${samplerEntry.name}: ${describeThrowable(t)}"
                )
            }

            val root = try {
                JSONObject(samplerText)
            } catch (t: Throwable) {
                return InstructionExtractionResult.ParseError(
                    "invalid sampler.json: ${describeThrowable(t)}"
                )
            }

            val pads = root.optJSONArray("pads") ?: return InstructionExtractionResult.NoInstructionsPad
            val matchingPads = mutableListOf<JSONObject>()
            for (i in 0 until pads.length()) {
                val pad = pads.optJSONObject(i) ?: continue
                val label = pad.optString("label", "").trim()
                if (label.equals(targetLabel, ignoreCase = true)) {
                    matchingPads += pad
                }
            }
            var usedPad0Fallback = false
            if (matchingPads.isEmpty()) {
                val recordedSampleIds = collectRecordedSampleIds(root)
                for (i in 0 until pads.length()) {
                    val pad = pads.optJSONObject(i) ?: continue
                    val padIndex = optIntFlexible(pad, "pad")
                    if (padIndex != KoalaSyncConstants.INSTRUCTIONS_FALLBACK_PAD_INDEX) continue
                    val label = pad.optString("label", "").trim()
                    val sampleId = optIntFlexible(pad, "sampleId")
                    if (label.isEmpty() || (sampleId != null && sampleId in recordedSampleIds)) {
                        matchingPads += pad
                        usedPad0Fallback = true
                    }
                }
            }
            if (matchingPads.isEmpty()) {
                return InstructionExtractionResult.NoInstructionsPad
            }

            val samplerDirPrefix = extractDirectoryPrefix(normalizePath(samplerEntry.name))
            var fallbackCandidate: InstructionExtractionResult.FallbackWholeSong? = null
            var emptyCandidate: InstructionExtractionResult.EmptyAudio? = null

            for (pad in matchingPads) {
                val defaultLabel = if (usedPad0Fallback) KoalaSyncConstants.INSTRUCTIONS_PAD0_FALLBACK_LABEL else targetLabel
                val label = pad.optString("label", "").trim().ifEmpty { defaultLabel }
                val padIndex = optIntFlexible(pad, "pad")
                val sampleId = optIntFlexible(pad, "sampleId")
                val startFrame = optLongFlexible(pad, "start") ?: 0L
                val endFrame = optLongFlexible(pad, "end") ?: 0L
                val hasFrames = endFrame > startFrame

                if (sampleId == null || sampleId <= 0) {
                    if (hasFrames && fallbackCandidate == null) {
                        fallbackCandidate = InstructionExtractionResult.FallbackWholeSong(
                            padLabel = label,
                            padIndex = padIndex,
                            sampleId = sampleId,
                            reason = "INSTRUCTIONS pad has frames ($startFrame..$endFrame) but no valid sampleId"
                        )
                    } else if (emptyCandidate == null) {
                        emptyCandidate = InstructionExtractionResult.EmptyAudio(
                            padLabel = label,
                            reason = "INSTRUCTIONS pad has no sampleId"
                        )
                    }
                    continue
                }

                val audioEntry = findSampleEntry(entries, samplerDirPrefix, sampleId)
                if (audioEntry == null) {
                    if (hasFrames && fallbackCandidate == null) {
                        fallbackCandidate = InstructionExtractionResult.FallbackWholeSong(
                            padLabel = label,
                            padIndex = padIndex,
                            sampleId = sampleId,
                            reason = "sample entry ${samplerDirPrefix}$sampleId.* not found in .koala archive"
                        )
                    } else if (emptyCandidate == null) {
                        emptyCandidate = InstructionExtractionResult.EmptyAudio(
                            padLabel = label,
                            reason = "no audio file for sampleId $sampleId"
                        )
                    }
                    continue
                }

                val ext = extensionOf(audioEntry.name)
                val (audioSize, audioMd5) = try {
                    extractEntryWithMd5(archive, audioEntry, outputAudioFile, MAX_EXTRACTED_AUDIO_BYTES)
                } catch (t: Throwable) {
                    runCatching { outputAudioFile.delete() }
                    if (fallbackCandidate == null) {
                        fallbackCandidate = InstructionExtractionResult.FallbackWholeSong(
                            padLabel = label,
                            padIndex = padIndex,
                            sampleId = sampleId,
                            reason = "failed extracting ${audioEntry.name}: ${describeThrowable(t)}"
                        )
                    }
                    continue
                }

                if (audioSize <= 0L) {
                    runCatching { outputAudioFile.delete() }
                    if (emptyCandidate == null) {
                        emptyCandidate = InstructionExtractionResult.EmptyAudio(
                            padLabel = label,
                            reason = "${audioEntry.name} is empty (0 bytes)"
                        )
                    }
                    continue
                }

                if (ext == "wav") {
                    when (val wavCheck = inspectWavAudio(outputAudioFile)) {
                        is WavInspection.Empty -> {
                            runCatching { outputAudioFile.delete() }
                            if (emptyCandidate == null) {
                                emptyCandidate = InstructionExtractionResult.EmptyAudio(label, wavCheck.reason)
                            }
                            continue
                        }
                        is WavInspection.Silent -> {
                            runCatching { outputAudioFile.delete() }
                            if (emptyCandidate == null) {
                                emptyCandidate = InstructionExtractionResult.EmptyAudio(label, wavCheck.reason)
                            }
                            continue
                        }
                        WavInspection.HasAudio -> Unit
                    }
                }

                return InstructionExtractionResult.ExtractedAudio(
                    padLabel = label,
                    padIndex = padIndex,
                    sampleId = sampleId,
                    entryName = audioEntry.name,
                    extension = ext,
                    mimeType = mimeTypeForExtension(ext),
                    audioFile = outputAudioFile,
                    audioSize = audioSize,
                    audioMd5 = audioMd5
                )
            }

            return fallbackCandidate
                ?: emptyCandidate
                ?: InstructionExtractionResult.EmptyAudio(targetLabel, "INSTRUCTIONS pad has no non-empty audio")
        }
    }

    internal sealed interface WavInspection {
        data object HasAudio : WavInspection
        data class Empty(val reason: String) : WavInspection
        data class Silent(val reason: String) : WavInspection
    }

    /**
     * Inspects a WAV file's RIFF/WAVE chunks to distinguish real recordings from empty WAV headers
     * or digital-silence placeholders (e.g. a silent placeholder pad created when generating a song).
     */
    internal fun inspectWavAudio(wavFile: File): WavInspection {
        val fileLen = wavFile.length()
        if (fileLen < 12L) {
            return WavInspection.Empty("WAV file too small ($fileLen bytes)")
        }

        RandomAccessFile(wavFile, "r").use { raf ->
            val header = ByteArray(12)
            raf.readFully(header)
            val riff = String(header, 0, 4, Charsets.US_ASCII)
            val wave = String(header, 8, 4, Charsets.US_ASCII)
            if (riff != "RIFF" || wave != "WAVE") {
                // Not a standard RIFF/WAVE container; do not drop audio on an unexpected container.
                return WavInspection.HasAudio
            }

            var audioFormat = -1
            var bitsPerSample = -1
            var dataOffset = -1L
            var dataSize = -1L

            var pos = 12L
            val chunkHeader = ByteArray(8)
            while (pos + 8L <= fileLen) {
                raf.seek(pos)
                raf.readFully(chunkHeader)
                val chunkId = String(chunkHeader, 0, 4, Charsets.US_ASCII)
                val rawChunkSize = ByteBuffer.wrap(chunkHeader, 4, 4)
                    .order(ByteOrder.LITTLE_ENDIAN)
                    .int.toLong() and 0xFFFF_FFFFL
                val payloadStart = pos + 8L
                val clampedSize = rawChunkSize.coerceAtMost((fileLen - payloadStart).coerceAtLeast(0L))

                when (chunkId) {
                    "fmt " -> {
                        if (clampedSize >= 16L) {
                            val fmtLen = clampedSize.coerceAtMost(40L).toInt()
                            val fmtBytes = ByteArray(fmtLen)
                            raf.readFully(fmtBytes)
                            val bb = ByteBuffer.wrap(fmtBytes).order(ByteOrder.LITTLE_ENDIAN)
                            val rawFormat = bb.getShort(0).toInt() and 0xFFFF
                            bitsPerSample = bb.getShort(14).toInt() and 0xFFFF
                            audioFormat = if (rawFormat == 0xFFFE && fmtLen >= 26) {
                                // WAVE_FORMAT_EXTENSIBLE: first 2 bytes of SubFormat GUID give base format.
                                bb.getShort(24).toInt() and 0xFFFF
                            } else {
                                rawFormat
                            }
                        }
                    }
                    "data" -> {
                        dataOffset = payloadStart
                        dataSize = clampedSize
                        break
                    }
                }

                // RIFF chunks are word-aligned (padded with 1 byte if chunk size is odd).
                val padded = rawChunkSize + (rawChunkSize and 1L)
                if (padded < 0L) break
                pos = payloadStart + padded
            }

            if (dataOffset < 0L || dataSize <= 0L) {
                return WavInspection.Empty("WAV file has no audio samples (0 data bytes)")
            }

            val bytesPerSample = when {
                audioFormat == 1 && bitsPerSample == 8 -> 1
                audioFormat == 1 && bitsPerSample == 16 -> 2
                audioFormat == 1 && bitsPerSample == 24 -> 3
                audioFormat == 1 && bitsPerSample == 32 -> 4
                audioFormat == 3 && bitsPerSample == 32 -> 4
                else -> return WavInspection.HasAudio // Non-PCM/compressed WAV with non-zero data
            }

            val usableBytes = (dataSize / bytesPerSample) * bytesPerSample
            if (usableBytes <= 0L) {
                return WavInspection.Empty("WAV data chunk shorter than one sample")
            }

            raf.seek(dataOffset)
            val bufSize = (16 * 1024 / bytesPerSample) * bytesPerSample
            val buf = ByteArray(bufSize)
            var remaining = usableBytes
            while (remaining > 0L) {
                val toRead = minOf(remaining, buf.size.toLong()).toInt()
                val read = raf.read(buf, 0, toRead)
                if (read <= 0) break
                val alignedRead = (read / bytesPerSample) * bytesPerSample
                if (hasNonSilentSample(buf, alignedRead, audioFormat, bitsPerSample)) {
                    return WavInspection.HasAudio
                }
                remaining -= read.toLong()
            }

            return WavInspection.Silent("INSTRUCTIONS pad WAV contains only silence")
        }
    }

    private fun hasNonSilentSample(
        buf: ByteArray,
        length: Int,
        audioFormat: Int,
        bitsPerSample: Int
    ): Boolean {
        return when {
            audioFormat == 1 && bitsPerSample == 8 -> {
                for (i in 0 until length) {
                    val v = (buf[i].toInt() and 0xFF) - 128
                    if (abs(v) > 1) return true
                }
                false
            }
            audioFormat == 1 && bitsPerSample == 16 -> {
                var i = 0
                while (i + 1 < length) {
                    val sample = ((buf[i + 1].toInt() shl 8) or (buf[i].toInt() and 0xFF)).toShort().toInt()
                    if (abs(sample) > 4) return true
                    i += 2
                }
                false
            }
            audioFormat == 1 && bitsPerSample == 24 -> {
                var i = 0
                while (i + 2 < length) {
                    val raw = (buf[i].toInt() and 0xFF) or
                        ((buf[i + 1].toInt() and 0xFF) shl 8) or
                        (buf[i + 2].toInt() shl 16)
                    if (abs(raw) > 1024) return true
                    i += 3
                }
                false
            }
            audioFormat == 1 && bitsPerSample == 32 -> {
                var i = 0
                while (i + 3 < length) {
                    val raw = (buf[i].toInt() and 0xFF) or
                        ((buf[i + 1].toInt() and 0xFF) shl 8) or
                        ((buf[i + 2].toInt() and 0xFF) shl 16) or
                        (buf[i + 3].toInt() shl 24)
                    if (abs(raw.toLong()) > 262_144L) return true
                    i += 4
                }
                false
            }
            audioFormat == 3 && bitsPerSample == 32 -> {
                val bb = ByteBuffer.wrap(buf, 0, length).order(ByteOrder.LITTLE_ENDIAN)
                var i = 0
                while (i + 3 < length) {
                    val f = bb.getFloat(i)
                    if (f.isFinite() && abs(f) > 0.00015f) return true
                    i += 4
                }
                false
            }
            else -> true
        }
    }

    private fun findSampleEntry(
        entries: List<ZipEntry>,
        samplerDirPrefix: String,
        sampleId: Int
    ): ZipEntry? {
        val preferred = "${samplerDirPrefix}$sampleId.wav"
        entries.firstOrNull { normalizePath(it.name).equals(preferred, ignoreCase = true) }?.let { return it }

        for (ext in SUPPORTED_AUDIO_EXTENSIONS) {
            val candidate = "${samplerDirPrefix}$sampleId.$ext"
            entries.firstOrNull { normalizePath(it.name).equals(candidate, ignoreCase = true) }?.let { return it }
        }
        return null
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

    private fun extractEntryWithMd5(
        zip: ZipFile,
        entry: ZipEntry,
        dest: File,
        maxBytes: Long
    ): Pair<Long, String> {
        dest.parentFile?.mkdirs()
        val digest = MessageDigest.getInstance("MD5")
        var total = 0L
        zip.getInputStream(entry).use { input ->
            dest.outputStream().use { output ->
                val buf = ByteArray(64 * 1024)
                while (true) {
                    val n = input.read(buf)
                    if (n < 0) break
                    total += n
                    if (total > maxBytes) {
                        throw IllegalStateException("${entry.name} exceeds $maxBytes byte extraction limit")
                    }
                    digest.update(buf, 0, n)
                    output.write(buf, 0, n)
                }
            }
        }
        val md5 = digest.digest().joinToString("") { "%02x".format(it) }
        return total to md5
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

    private fun extensionOf(name: String): String {
        val dot = name.lastIndexOf('.')
        if (dot < 0 || dot == name.lastIndex) return "wav"
        return name.substring(dot + 1).lowercase(Locale.US)
    }

    private fun mimeTypeForExtension(ext: String): String = when (ext) {
        "wav" -> KoalaSyncConstants.WAV_MIME_TYPE
        "flac" -> "audio/flac"
        "m4a" -> "audio/mp4"
        "mp3" -> "audio/mpeg"
        "ogg" -> "audio/ogg"
        "aif", "aiff" -> "audio/aiff"
        else -> KoalaSyncConstants.WRITE_MIME_TYPE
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

    private fun optLongFlexible(obj: JSONObject, key: String): Long? {
        if (!obj.has(key) || obj.isNull(key)) return null
        val raw = obj.opt(key) ?: return null
        return when (raw) {
            is Number -> raw.toLong()
            is String -> raw.trim().toLongOrNull()
            else -> null
        }
    }
}
