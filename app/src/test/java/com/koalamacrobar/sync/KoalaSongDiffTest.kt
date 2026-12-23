package com.koalamacrobar.sync

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class KoalaSongDiffTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    @Test
    fun hashIgnoresInstructionsPadAudioAndSampleIdChanges() {
        val kickWav = KoalaInstructionsExtractorTest.buildPcm16Wav(shortArrayOf(0, 1200, -1200))
        val silentInstr = KoalaInstructionsExtractorTest.buildPcm16Wav(ShortArray(64) { 0 })
        val recordedInstr = KoalaInstructionsExtractorTest.buildPcm16Wav(shortArrayOf(0, 5000, -4500, 3000))

        val baselineZip = File(tempFolder.root, "baseline.koala").apply {
            writeBytes(
                KoalaInstructionsExtractorTest.buildKoalaZipBytes(
                    mapOf(
                        "song.json" to """{"name":"MarkVMHouse","bpm":124}""".toByteArray(),
                        "sampler/sampler.json" to """
                            {
                              "pads": [
                                {"pad": 1, "label": "KICK", "sampleId": 1, "start": 0, "end": 3},
                                {"pad": 15, "label": "INSTRUCTIONS", "sampleId": 7, "start": 0, "end": 64}
                              ],
                              "samples": [
                                {"id": 1, "metadata": {"source": "Imported"}},
                                {"id": 7, "metadata": {"source": "Recorded"}}
                              ]
                            }
                        """.trimIndent().toByteArray(),
                        "sampler/1.wav" to kickWav,
                        "sampler/7.wav" to silentInstr
                    )
                )
            )
        }

        // Tyler re-records ONLY the INSTRUCTIONS pad (even with a new sampleId = 12 and new length).
        val instrOnlyEditedZip = File(tempFolder.root, "instr-only.koala").apply {
            writeBytes(
                KoalaInstructionsExtractorTest.buildKoalaZipBytes(
                    mapOf(
                        "song.json" to """{"name":"MarkVMHouse","bpm":124}""".toByteArray(),
                        "sampler/sampler.json" to """
                            {
                              "samples": [
                                {"id": 1, "metadata": {"source": "Imported"}},
                                {"id": 12, "metadata": {"source": "Recorded"}}
                              ],
                              "pads": [
                                {"label": "KICK", "pad": 1, "sampleId": 1, "start": 0, "end": 3},
                                {"pad": 15, "label": "INSTRUCTIONS", "sampleId": 12, "start": 0, "end": 4}
                              ]
                            }
                        """.trimIndent().toByteArray(),
                        "sampler/1.wav" to kickWav,
                        "sampler/12.wav" to recordedInstr
                    )
                )
            )
        }

        val h1 = KoalaSongDiff.computeNonInstructionHash(baselineZip)
        val h2 = KoalaSongDiff.computeNonInstructionHash(instrOnlyEditedZip)
        assertNotNull(h1)
        assertEquals("Editing only INSTRUCTIONS pad should keep non-instruction hash equal", h1, h2)
    }

    @Test
    fun hashChangesWhenSongJsonOrOtherPadsAreModified() {
        val kickWav1 = KoalaInstructionsExtractorTest.buildPcm16Wav(shortArrayOf(0, 1200, -1200))
        val kickWav2 = KoalaInstructionsExtractorTest.buildPcm16Wav(shortArrayOf(0, 3200, -3200))
        val instrWav = KoalaInstructionsExtractorTest.buildPcm16Wav(shortArrayOf(0, 900, -900))

        val baseSampler = """
            {
              "pads": [
                {"pad": 0, "label": "KICK", "sampleId": 1, "start": 0, "end": 3},
                {"pad": 15, "label": "INSTRUCTIONS", "sampleId": 7, "start": 0, "end": 3}
              ],
              "samples": [
                {"id": 1, "metadata": {"source": "Imported"}},
                {"id": 7, "metadata": {"source": "Recorded"}}
              ]
            }
        """.trimIndent().toByteArray()

        val base = File(tempFolder.root, "base.koala").apply {
            writeBytes(
                KoalaInstructionsExtractorTest.buildKoalaZipBytes(
                    mapOf(
                        "song.json" to """{"name":"MarkVMHouse","bpm":124}""".toByteArray(),
                        "sampler/sampler.json" to baseSampler,
                        "sampler/1.wav" to kickWav1,
                        "sampler/7.wav" to instrWav
                    )
                )
            )
        }
        val bpmChanged = File(tempFolder.root, "bpm.koala").apply {
            writeBytes(
                KoalaInstructionsExtractorTest.buildKoalaZipBytes(
                    mapOf(
                        "song.json" to """{"name":"MarkVMHouse","bpm":128}""".toByteArray(),
                        "sampler/sampler.json" to baseSampler,
                        "sampler/1.wav" to kickWav1,
                        "sampler/7.wav" to instrWav
                    )
                )
            )
        }
        val kickChanged = File(tempFolder.root, "kick.koala").apply {
            writeBytes(
                KoalaInstructionsExtractorTest.buildKoalaZipBytes(
                    mapOf(
                        "song.json" to """{"name":"MarkVMHouse","bpm":124}""".toByteArray(),
                        "sampler/sampler.json" to baseSampler,
                        "sampler/1.wav" to kickWav2,
                        "sampler/7.wav" to instrWav
                    )
                )
            )
        }

        val hBase = KoalaSongDiff.computeNonInstructionHash(base)
        val hBpm = KoalaSongDiff.computeNonInstructionHash(bpmChanged)
        val hKick = KoalaSongDiff.computeNonInstructionHash(kickChanged)

        assertNotNull(hBase)
        assertNotEquals("BPM edit must change non-instruction hash", hBase, hBpm)
        assertNotEquals("Other pad audio edit must change non-instruction hash", hBase, hKick)
    }

    @Test
    fun returnsNullSafelyForNonZipFiles() {
        val raw = File(tempFolder.root, "not-a-zip.koala").apply {
            writeBytes("not a zip archive".toByteArray())
        }
        assertNull(KoalaSongDiff.computeNonInstructionHash(raw))
    }
}
