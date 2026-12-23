package com.koalamacrobar.sync

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.util.zip.ZipEntry
import java.util.zip.ZipFile
import java.util.zip.ZipOutputStream

class KoalaThreeWayMergeTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    // -------------------------------------------------------------------------------------
    // Synthetic .koala builder. Defaults describe the shared base song; each test overrides
    // only the units it exercises.
    // -------------------------------------------------------------------------------------

    private fun pad(index: Int, label: String, sampleId: Int, vol: Double = 0.8): JSONObject =
        JSONObject()
            .put("pad", index)
            .put("label", label)
            .put("sampleId", sampleId)
            .put("vol", vol)
            .put("start", 0)
            .put("end", 100)
            .put("type", "sample")

    private fun sample(id: Int, source: String = "Imported"): JSONObject =
        JSONObject().put("id", id).put("metadata", JSONObject().put("source", source))

    private fun sequence(noteNum: Int): JSONObject =
        JSONObject().put(
            "noteSequence",
            JSONObject().put(
                "pattern",
                JSONObject().put(
                    "notes",
                    JSONArray().put(
                        JSONObject().put("num", noteNum).put("timeOffset", 0).put("length", 1024)
                    )
                )
            )
        )

    private fun bus(name: String, volume: Double): JSONObject =
        JSONObject()
            .put("name", name)
            .put("volume", volume)
            .put("mute", false)
            .put("solo", false)
            .put("chain", JSONArray().put(JSONObject.NULL))

    private fun koala(
        name: String,
        songName: String = "MergeTest",
        bpm: Double = 124.0,
        sequences: List<JSONObject> = listOf(sequence(12)),
        pads: List<JSONObject> = listOf(pad(12, "KICK", 1)),
        samples: List<JSONObject> = listOf(sample(1)),
        audio: Map<Int, ByteArray> = mapOf(1 to "kick-base".toByteArray()),
        buses: List<JSONObject> = listOf(bus("BUS A", 0.0), bus("BUS B", 0.0)),
        masterVolume: Double = 0.0,
        extraEntries: Map<String, ByteArray> = emptyMap()
    ): File {
        val entries = linkedMapOf<String, ByteArray>()
        entries["song.json"] = JSONObject()
            .put("name", songName).put("selectedPad", 12).toString().toByteArray()
        entries["sequence.json"] = JSONObject()
            .put("bpm", bpm)
            .put("beatsPerBar", 4)
            .put("currSequenceId", 0)
            .put("sequences", JSONArray().apply { sequences.forEach { put(it) } })
            .toString().toByteArray()
        entries["sampler/sampler.json"] = JSONObject()
            .put("pads", JSONArray().apply { pads.forEach { put(it) } })
            .put("samples", JSONArray().apply { samples.forEach { put(it) } })
            .toString().toByteArray()
        entries["mixer.json"] = JSONObject()
            .put("buses", JSONArray().apply { buses.forEach { put(it) } })
            .put("master", bus("MAIN", masterVolume))
            .toString().toByteArray()
        audio.forEach { (id, bytes) -> entries["sampler/$id.wav"] = bytes }
        entries.putAll(extraEntries)

        val file = File(tempFolder.root, name)
        ZipOutputStream(file.outputStream()).use { zip ->
            entries.forEach { (path, bytes) ->
                zip.putNextEntry(ZipEntry(path))
                zip.write(bytes)
                zip.closeEntry()
            }
        }
        return file
    }

    private fun readEntries(file: File): Map<String, ByteArray> =
        ZipFile(file).use { zip ->
            zip.entries().asSequence().filter { !it.isDirectory }
                .associate { it.name to zip.getInputStream(it).readBytes() }
        }

    private fun readJson(file: File, path: String): JSONObject =
        JSONObject(String(readEntries(file).getValue(path), Charsets.UTF_8))

    private fun padsByIndex(file: File): Map<Int, JSONObject> {
        val pads = readJson(file, "sampler/sampler.json").getJSONArray("pads")
        return (0 until pads.length()).associate {
            val pad = pads.getJSONObject(it)
            pad.getInt("pad") to pad
        }
    }

    private fun merge(base: File, yours: File, mine: File): Pair<File, KoalaThreeWayMerge.MergeReport> {
        val out = File(tempFolder.root, "merged-${System.nanoTime()}.koala")
        return out to KoalaThreeWayMerge.merge(base, yours, mine, out)
    }

    // -------------------------------------------------------------------------------------
    // Required cases
    // -------------------------------------------------------------------------------------

    @Test
    fun mineOnlyPadIsApplied() {
        val base = koala("base.koala")
        val yours = koala("yours.koala")
        val mine = koala(
            "mine.koala",
            pads = listOf(pad(12, "KICK", 1), pad(13, "SNARE", 2)),
            samples = listOf(sample(1), sample(2)),
            audio = mapOf(1 to "kick-base".toByteArray(), 2 to "snare-mine".toByteArray())
        )

        val (out, report) = merge(base, yours, mine)

        assertTrue(report.conflicts.isEmpty())
        assertTrue(report.appliedMine.any { it.contains("pad 13") })
        val pads = padsByIndex(out)
        assertEquals("SNARE", pads.getValue(13).getString("label"))
        assertEquals(2, pads.getValue(13).getInt("sampleId"))
        assertEquals("snare-mine", String(readEntries(out).getValue("sampler/2.wav")))
        assertEquals(0, report.alternatePads)
    }

    @Test
    fun yoursOnlySequenceIsKept() {
        val base = koala("base.koala")
        val yours = koala("yours.koala", sequences = listOf(sequence(12), sequence(13)))
        val mine = koala("mine.koala")

        val (out, report) = merge(base, yours, mine)

        assertTrue(report.conflicts.isEmpty())
        assertTrue(report.keptYours.any { it.contains("sequence 1") })
        val sequences = readJson(out, "sequence.json").getJSONArray("sequences")
        assertEquals(2, sequences.length())
        val secondNote = sequences.getJSONObject(1)
            .getJSONObject("noteSequence").getJSONObject("pattern")
            .getJSONArray("notes").getJSONObject(0)
        assertEquals(13, secondNote.getInt("num"))
    }

    @Test
    fun bothChangedPadConflictsAndMineBecomesAlternate() {
        val base = koala("base.koala")
        val yours = koala(
            "yours.koala",
            pads = listOf(pad(12, "KICK", 1, vol = 0.9)),
            audio = mapOf(1 to "kick-yours".toByteArray())
        )
        val mine = koala(
            "mine.koala",
            pads = listOf(pad(12, "KICK", 1, vol = 0.5)),
            audio = mapOf(1 to "kick-mine".toByteArray())
        )

        val (out, report) = merge(base, yours, mine)

        assertEquals(1, report.alternatePads)
        assertTrue(report.conflicts.any { it.contains("pad 12") && it.contains("alternate") })
        val pads = padsByIndex(out)
        // Yours wins in place, with yours' audio untouched.
        assertEquals(0.9, pads.getValue(12).getDouble("vol"), 0.0001)
        assertEquals(1, pads.getValue(12).getInt("sampleId"))
        assertEquals("kick-yours", String(readEntries(out).getValue("sampler/1.wav")))
        // Mine survives on the lowest free slot with a remapped sampleId and its own audio.
        val alternate = pads.values.single { it.getString("label") == "KICK (Mark)" }
        assertEquals(0, alternate.getInt("pad"))
        assertEquals(0.5, alternate.getDouble("vol"), 0.0001)
        val alternateSampleId = alternate.getInt("sampleId")
        assertTrue(alternateSampleId != 1)
        assertEquals(
            "kick-mine",
            String(readEntries(out).getValue("sampler/$alternateSampleId.wav"))
        )
        val sampleIds = readJson(out, "sampler/sampler.json").getJSONArray("samples")
            .let { arr -> (0 until arr.length()).map { arr.getJSONObject(it).getInt("id") } }
        assertTrue(alternateSampleId in sampleIds)
    }

    @Test
    fun bothChangedMixerBusConflictsAndYoursWins() {
        val base = koala("base.koala")
        val yours = koala("yours.koala", buses = listOf(bus("BUS A", -3.0), bus("BUS B", 0.0)))
        val mine = koala(
            "mine.koala",
            buses = listOf(bus("BUS A", 2.0), bus("BUS B", 0.0)),
            masterVolume = -1.0 // mine-only master change still applies
        )

        val (out, report) = merge(base, yours, mine)

        assertTrue(report.conflicts.any { it.contains("mixer bus 0") })
        assertTrue(report.appliedMine.any { it.contains("mixer master") })
        assertEquals(0, report.alternatePads)
        assertEquals(0, report.alternateSequences)
        val mixer = readJson(out, "mixer.json")
        assertEquals(-3.0, mixer.getJSONArray("buses").getJSONObject(0).getDouble("volume"), 0.0001)
        assertEquals(-1.0, mixer.getJSONObject("master").getDouble("volume"), 0.0001)
    }

    @Test
    fun scalarBpmConflictKeepsYours() {
        val base = koala("base.koala", bpm = 124.0)
        val yours = koala("yours.koala", bpm = 128.0)
        val mine = koala("mine.koala", bpm = 120.0, songName = "MergeTest Mark")

        val (out, report) = merge(base, yours, mine)

        assertTrue(report.conflicts.any { it.contains("sequence.json:bpm") })
        assertEquals(128.0, readJson(out, "sequence.json").getDouble("bpm"), 0.0001)
        // Mine-only scalar in song.json applies alongside the conflict.
        assertTrue(report.appliedMine.any { it.contains("song.json:name") })
        assertEquals("MergeTest Mark", readJson(out, "song.json").getString("name"))
    }

    @Test
    fun identicalInputsProduceNoConflictsOrChanges() {
        val base = koala("base.koala", extraEntries = mapOf("bg.png" to "png".toByteArray()))
        val yours = koala("yours.koala", extraEntries = mapOf("bg.png" to "png".toByteArray()))
        val mine = koala("mine.koala", extraEntries = mapOf("bg.png" to "png".toByteArray()))

        val (out, report) = merge(base, yours, mine)

        assertTrue(report.conflicts.isEmpty())
        assertTrue(report.appliedMine.isEmpty())
        assertTrue(report.keptYours.isEmpty())
        assertEquals(0, report.alternatePads)
        assertEquals(0, report.alternateSequences)
        assertEquals(124.0, readJson(out, "sequence.json").getDouble("bpm"), 0.0001)
        assertEquals(setOf(12), padsByIndex(out).keys)
        assertEquals("png", String(readEntries(out).getValue("bg.png")))
    }

    // -------------------------------------------------------------------------------------
    // Extra coverage: non-conflicting edits from both sides, sequence alternate, id collision
    // -------------------------------------------------------------------------------------

    @Test
    fun nonConflictingEditsFromBothSidesMerge() {
        val base = koala("base.koala")
        val yours = koala("yours.koala", pads = listOf(pad(12, "KICK", 1, vol = 0.95)))
        val mine = koala("mine.koala", sequences = listOf(sequence(12), sequence(14)))

        val (out, report) = merge(base, yours, mine)

        assertTrue(report.conflicts.isEmpty())
        assertTrue(report.keptYours.any { it.contains("pad 12") })
        assertTrue(report.appliedMine.any { it.contains("sequence 1") })
        assertEquals(0.95, padsByIndex(out).getValue(12).getDouble("vol"), 0.0001)
        assertEquals(2, readJson(out, "sequence.json").getJSONArray("sequences").length())
    }

    @Test
    fun bothChangedSequenceAppendsMineAsAlternate() {
        val base = koala("base.koala", sequences = listOf(sequence(12)))
        val yours = koala("yours.koala", sequences = listOf(sequence(13)))
        val mine = koala("mine.koala", sequences = listOf(sequence(14)))

        val (out, report) = merge(base, yours, mine)

        assertEquals(1, report.alternateSequences)
        assertTrue(report.conflicts.any { it.contains("sequence 0") })
        val sequences = readJson(out, "sequence.json").getJSONArray("sequences")
        assertEquals(2, sequences.length())
        fun firstNoteNum(index: Int) = sequences.getJSONObject(index)
            .getJSONObject("noteSequence").getJSONObject("pattern")
            .getJSONArray("notes").getJSONObject(0).getInt("num")
        assertEquals(13, firstNoteNum(0)) // yours in place
        assertEquals(14, firstNoteNum(1)) // mine appended
    }

    @Test
    fun minePadWithCollidingSampleIdIsRemapped() {
        val base = koala("base.koala")
        // Both sides independently claimed sampleId 2 for different new pads.
        val yours = koala(
            "yours.koala",
            pads = listOf(pad(12, "KICK", 1), pad(14, "HAT", 2)),
            samples = listOf(sample(1), sample(2)),
            audio = mapOf(1 to "kick-base".toByteArray(), 2 to "hat-yours".toByteArray())
        )
        val mine = koala(
            "mine.koala",
            pads = listOf(pad(12, "KICK", 1), pad(13, "SNARE", 2)),
            samples = listOf(sample(1), sample(2)),
            audio = mapOf(1 to "kick-base".toByteArray(), 2 to "snare-mine".toByteArray())
        )

        val (out, report) = merge(base, yours, mine)

        assertTrue(report.conflicts.isEmpty())
        val pads = padsByIndex(out)
        // Yours' HAT keeps sampleId 2 and its audio; mine's SNARE is remapped, not overwritten.
        assertEquals(2, pads.getValue(14).getInt("sampleId"))
        assertEquals("hat-yours", String(readEntries(out).getValue("sampler/2.wav")))
        val snareSampleId = pads.getValue(13).getInt("sampleId")
        assertTrue(snareSampleId != 2)
        assertEquals("snare-mine", String(readEntries(out).getValue("sampler/$snareSampleId.wav")))
    }
}
