package com.koalamacrobar.sync

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

class KoalaInstructionsExtractorTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    @Test
    fun extractsNonSilentWavFromInstructionsPadWithRealKoalaSchema() {
        val wav = buildPcm16Wav(shortArrayOf(0, 1200, -2400, 3200, -1500, 0))
        val samplerJson = """
            {
              "pads": [
                {"pad": "12", "label": "KICK", "sampleId": 1, "start": 0, "end": 100, "type": "sample"},
                {"pad": "15", "label": "  instructions ", "sampleId": 7, "color": "#FACC15", "start": 0, "end": 6, "type": "sample"}
              ],
              "samples": [
                {"id": 1, "metadata": {"source": "Imported"}},
                {"id": 7, "metadata": {"source": "Recorded"}}
              ]
            }
        """.trimIndent()
        val koala = writeZip(
            "song.koala",
            mapOf(
                "song.json" to """{"name":"Test"}""".toByteArray(),
                "sampler/sampler.json" to samplerJson.toByteArray(),
                "sampler/1.wav" to buildPcm16Wav(shortArrayOf(500, -500)),
                "sampler/7.wav" to wav
            )
        )
        val outAudio = File(tempFolder.root, "extracted.wav")

        val result = KoalaInstructionsExtractor.extract(koala, outAudio)
        assertTrue("Expected ExtractedAudio, got $result", result is InstructionExtractionResult.ExtractedAudio)
        val extracted = result as InstructionExtractionResult.ExtractedAudio
        assertEquals("instructions", extracted.padLabel)
        assertEquals(15, extracted.padIndex)
        assertEquals(7, extracted.sampleId)
        assertEquals("wav", extracted.extension)
        assertEquals(KoalaSyncConstants.WAV_MIME_TYPE, extracted.mimeType)
        assertEquals(wav.size.toLong(), extracted.audioSize)
        assertArrayEquals(wav, outAudio.readBytes())
        assertEquals(KoalaSongSyncer.md5Hex(outAudio), extracted.audioMd5)
    }

    @Test
    fun handlesNumericPadIndexAndReversedZipEntryOrder() {
        val wav = buildPcm16Wav(shortArrayOf(0, 0, 500, -400))
        val samplerJson = """
            {
              "pads": [
                {"pad": 3, "label": "INSTRUCTIONS", "sampleId": "2", "start": 0, "end": 4}
              ]
            }
        """.trimIndent()
        // WAV appears BEFORE sampler.json in zip archive
        val koala = writeZip(
            "reversed.koala",
            linkedMapOf(
                "sampler/2.wav" to wav,
                "sampler/sampler.json" to samplerJson.toByteArray()
            )
        )
        val outAudio = File(tempFolder.root, "out.wav")

        val result = KoalaInstructionsExtractor.extract(koala, outAudio)
        assertTrue(result is InstructionExtractionResult.ExtractedAudio)
        val extracted = result as InstructionExtractionResult.ExtractedAudio
        assertEquals(3, extracted.padIndex)
        assertEquals(2, extracted.sampleId)
    }

    @Test
    fun returnsNoInstructionsPadWhenLabelAbsent() {
        val samplerJson = """
            {
              "pads": [
                {"pad": "12", "label": "KICK", "sampleId": 1, "start": 0, "end": 100}
              ]
            }
        """.trimIndent()
        val koala = writeZip(
            "regular.koala",
            mapOf(
                "sampler/sampler.json" to samplerJson.toByteArray(),
                "sampler/1.wav" to buildPcm16Wav(shortArrayOf(1000, -1000))
            )
        )
        val outAudio = File(tempFolder.root, "out.wav")

        val result = KoalaInstructionsExtractor.extract(koala, outAudio)
        assertEquals(InstructionExtractionResult.NoInstructionsPad, result)
        assertFalse(outAudio.exists())
    }

    @Test
    fun rejectsDigitalSilencePcm16PlaceholderWav() {
        val silentWav = buildPcm16Wav(ShortArray(2048) { 0 })
        val samplerJson = """
            {
              "pads": [
                {"pad": 15, "label": "INSTRUCTIONS", "sampleId": 9, "start": 0, "end": 2048}
              ]
            }
        """.trimIndent()
        val koala = writeZip(
            "silent.koala",
            mapOf(
                "sampler/sampler.json" to samplerJson.toByteArray(),
                "sampler/9.wav" to silentWav
            )
        )
        val outAudio = File(tempFolder.root, "out.wav")

        val result = KoalaInstructionsExtractor.extract(koala, outAudio)
        assertTrue("Expected EmptyAudio for digital silence, got $result", result is InstructionExtractionResult.EmptyAudio)
        assertTrue((result as InstructionExtractionResult.EmptyAudio).reason.contains("silence"))
        assertFalse(outAudio.exists())
    }

    @Test
    fun rejectsEmptyZeroDataChunkWavAndZeroByteWav() {
        val zeroDataWav = buildPcm16Wav(ShortArray(0))
        val samplerJson = """
            {
              "pads": [
                {"pad": 15, "label": "INSTRUCTIONS", "sampleId": 4, "start": 0, "end": 0}
              ]
            }
        """.trimIndent()
        val koala1 = writeZip(
            "empty-data.koala",
            mapOf(
                "sampler/sampler.json" to samplerJson.toByteArray(),
                "sampler/4.wav" to zeroDataWav
            )
        )
        val res1 = KoalaInstructionsExtractor.extract(koala1, File(tempFolder.root, "out1.wav"))
        assertTrue(res1 is InstructionExtractionResult.EmptyAudio)

        val koala2 = writeZip(
            "zero-bytes.koala",
            mapOf(
                "sampler/sampler.json" to samplerJson.toByteArray(),
                "sampler/4.wav" to ByteArray(0)
            )
        )
        val res2 = KoalaInstructionsExtractor.extract(koala2, File(tempFolder.root, "out2.wav"))
        assertTrue(res2 is InstructionExtractionResult.EmptyAudio)
    }

    @Test
    fun rejectsSilentFloat32WavAndAcceptsAudibleFloat32Wav() {
        val silentFloat = buildFloat32Wav(FloatArray(512) { 0.0f })
        val audibleFloat = buildFloat32Wav(floatArrayOf(0.0f, 0.0f, 0.02f, -0.015f))
        val samplerJson = """{"pads":[{"pad":15,"label":"INSTRUCTIONS","sampleId":1,"start":0,"end":512}]}"""

        val silentKoala = writeZip(
            "silent-f32.koala",
            mapOf("sampler/sampler.json" to samplerJson.toByteArray(), "sampler/1.wav" to silentFloat)
        )
        assertTrue(
            KoalaInstructionsExtractor.extract(silentKoala, File(tempFolder.root, "f1.wav"))
                is InstructionExtractionResult.EmptyAudio
        )

        val audibleKoala = writeZip(
            "audible-f32.koala",
            mapOf("sampler/sampler.json" to samplerJson.toByteArray(), "sampler/1.wav" to audibleFloat)
        )
        assertTrue(
            KoalaInstructionsExtractor.extract(audibleKoala, File(tempFolder.root, "f2.wav"))
                is InstructionExtractionResult.ExtractedAudio
        )
    }

    @Test
    fun extractsNonWavAudioExtensionSuchAsFlac() {
        val flacBytes = "fLaC-fake-encoded-audio-payload".toByteArray()
        val samplerJson = """{"pads":[{"pad":15,"label":"INSTRUCTIONS","sampleId":5,"start":0,"end":44100}]}"""
        val koala = writeZip(
            "flac-song.koala",
            mapOf("sampler/sampler.json" to samplerJson.toByteArray(), "sampler/5.flac" to flacBytes)
        )
        val outAudio = File(tempFolder.root, "out.audio")

        val result = KoalaInstructionsExtractor.extract(koala, outAudio)
        assertTrue(result is InstructionExtractionResult.ExtractedAudio)
        val extracted = result as InstructionExtractionResult.ExtractedAudio
        assertEquals("flac", extracted.extension)
        assertEquals("audio/flac", extracted.mimeType)
        assertArrayEquals(flacBytes, outAudio.readBytes())
    }

    @Test
    fun fallsBackToWholeSongWhenPadHasFramesButSampleFileMissing() {
        val samplerJson = """{"pads":[{"pad":15,"label":"INSTRUCTIONS","sampleId":8,"start":0,"end":48000}]}"""
        val koala = writeZip(
            "missing-entry.koala",
            mapOf("sampler/sampler.json" to samplerJson.toByteArray())
        )
        val result = KoalaInstructionsExtractor.extract(koala, File(tempFolder.root, "out.wav"))
        assertTrue("Expected FallbackWholeSong, got $result", result is InstructionExtractionResult.FallbackWholeSong)
        val fallback = result as InstructionExtractionResult.FallbackWholeSong
        assertEquals(8, fallback.sampleId)
        assertEquals(15, fallback.padIndex)
    }

    @Test
    fun returnsParseErrorOnCorruptZipFile() {
        val corrupt = File(tempFolder.root, "corrupt.koala").apply {
            writeBytes("not-a-zip-file".toByteArray())
        }
        val result = KoalaInstructionsExtractor.extract(corrupt, File(tempFolder.root, "out.wav"))
        assertTrue("Expected ParseError, got $result", result is InstructionExtractionResult.ParseError)
    }

    @Test
    fun fallsBackToUnnamedPad0WhenNoInstructionsLabelPresent() {
        val wav = buildPcm16Wav(shortArrayOf(0, 900, -1800, 1400))
        val samplerJson = """
            {
              "pads": [
                {"pad": 0, "label": "", "sampleId": 3, "start": 0, "end": 4},
                {"pad": 1, "label": "SNARE", "sampleId": 4, "start": 0, "end": 4}
              ],
              "samples": [
                {"id": 3, "metadata": {"source": "Recorded"}},
                {"id": 4, "metadata": {"source": "Imported"}}
              ]
            }
        """.trimIndent()
        val koala = writeZip(
            "pad0-fallback.koala",
            mapOf(
                "sampler/sampler.json" to samplerJson.toByteArray(),
                "sampler/3.wav" to wav,
                "sampler/4.wav" to buildPcm16Wav(shortArrayOf(500, -500))
            )
        )
        val outAudio = File(tempFolder.root, "pad0.wav")

        val result = KoalaInstructionsExtractor.extract(koala, outAudio)
        assertTrue("Expected ExtractedAudio via pad0 fallback, got $result", result is InstructionExtractionResult.ExtractedAudio)
        val extracted = result as InstructionExtractionResult.ExtractedAudio
        assertEquals(KoalaSyncConstants.INSTRUCTIONS_PAD0_FALLBACK_LABEL, extracted.padLabel)
        assertEquals(0, extracted.padIndex)
        assertEquals(3, extracted.sampleId)
        assertArrayEquals(wav, outAudio.readBytes())
    }

    @Test
    fun fallsBackToRecordedPad0EvenWhenLabeledAndIgnoresImportedLabeledPad0() {
        val wav = buildPcm16Wav(shortArrayOf(200, -900, 1200, -600))
        val recordedJson = """
            {
              "pads": [
                {"pad": 0, "label": "VOICE NOTE", "sampleId": 5, "start": 0, "end": 4}
              ],
              "samples": [
                {"id": 5, "metadata": {"source": "Recorded"}}
              ]
            }
        """.trimIndent()
        val recordedKoala = writeZip(
            "pad0-recorded.koala",
            mapOf("sampler/sampler.json" to recordedJson.toByteArray(), "sampler/5.wav" to wav)
        )
        val recordedRes = KoalaInstructionsExtractor.extract(recordedKoala, File(tempFolder.root, "rec.wav"))
        assertTrue(recordedRes is InstructionExtractionResult.ExtractedAudio)
        assertEquals("VOICE NOTE", (recordedRes as InstructionExtractionResult.ExtractedAudio).padLabel)

        val importedJson = """
            {
              "pads": [
                {"pad": 0, "label": "KICK", "sampleId": 6, "start": 0, "end": 4}
              ],
              "samples": [
                {"id": 6, "metadata": {"source": "Imported"}}
              ]
            }
        """.trimIndent()
        val importedKoala = writeZip(
            "pad0-imported.koala",
            mapOf("sampler/sampler.json" to importedJson.toByteArray(), "sampler/6.wav" to wav)
        )
        assertEquals(
            InstructionExtractionResult.NoInstructionsPad,
            KoalaInstructionsExtractor.extract(importedKoala, File(tempFolder.root, "imp.wav"))
        )
    }

    // ---- Helpers -----------------------------------------------------------------------

    private fun writeZip(fileName: String, entries: Map<String, ByteArray>): File {
        val file = File(tempFolder.root, fileName)
        ZipOutputStream(file.outputStream()).use { zos ->
            for ((name, bytes) in entries) {
                zos.putNextEntry(ZipEntry(name))
                zos.write(bytes)
                zos.closeEntry()
            }
        }
        return file
    }

    companion object {
        fun buildPcm16Wav(samples: ShortArray, sampleRate: Int = 44100): ByteArray {
            val dataBytes = samples.size * 2
            val buf = ByteBuffer.allocate(44 + dataBytes).order(ByteOrder.LITTLE_ENDIAN)
            buf.put("RIFF".toByteArray(Charsets.US_ASCII))
            buf.putInt(36 + dataBytes)
            buf.put("WAVE".toByteArray(Charsets.US_ASCII))
            buf.put("fmt ".toByteArray(Charsets.US_ASCII))
            buf.putInt(16) // PCM fmt chunk size
            buf.putShort(1) // PCM
            buf.putShort(1) // mono
            buf.putInt(sampleRate)
            buf.putInt(sampleRate * 2)
            buf.putShort(2) // block align
            buf.putShort(16) // bits per sample
            buf.put("data".toByteArray(Charsets.US_ASCII))
            buf.putInt(dataBytes)
            for (s in samples) buf.putShort(s)
            return buf.array()
        }

        fun buildFloat32Wav(samples: FloatArray, sampleRate: Int = 44100): ByteArray {
            val dataBytes = samples.size * 4
            val buf = ByteBuffer.allocate(44 + dataBytes).order(ByteOrder.LITTLE_ENDIAN)
            buf.put("RIFF".toByteArray(Charsets.US_ASCII))
            buf.putInt(36 + dataBytes)
            buf.put("WAVE".toByteArray(Charsets.US_ASCII))
            buf.put("fmt ".toByteArray(Charsets.US_ASCII))
            buf.putInt(16)
            buf.putShort(3) // IEEE float
            buf.putShort(1) // mono
            buf.putInt(sampleRate)
            buf.putInt(sampleRate * 4)
            buf.putShort(4)
            buf.putShort(32)
            buf.put("data".toByteArray(Charsets.US_ASCII))
            buf.putInt(dataBytes)
            for (f in samples) buf.putFloat(f)
            return buf.array()
        }

        fun buildKoalaZipBytes(entries: Map<String, ByteArray>): ByteArray {
            val baos = ByteArrayOutputStream()
            ZipOutputStream(baos).use { zos ->
                for ((name, bytes) in entries) {
                    zos.putNextEntry(ZipEntry(name))
                    zos.write(bytes)
                    zos.closeEntry()
                }
            }
            return baos.toByteArray()
        }
    }
}
