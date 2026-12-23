package com.koalamacrobar.sync

import com.koalamacrobar.explore.DriveHttpException
import kotlinx.coroutines.test.runTest
import org.json.JSONObject
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.InputStream
import java.security.MessageDigest

class KoalaInstructionsUploaderTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    @Test
    fun uploadsExtractedWavAndMetadataThenSkipsUnchangedOnSecondSyncWithoutReadingFile() = runTest {
        val wav = KoalaInstructionsExtractorTest.buildPcm16Wav(shortArrayOf(0, 800, -1600, 2400))
        val songBytes = buildSongWithInstructions(wav, padLabel = "INSTRUCTIONS", sampleId = 7)
        val folder = ReadTrackingSongsFolder()
        folder.seed("MarkVM House 4.koala", songBytes, lastModified = 1_766_440_000_000L)

        val target = FakeInstructionsUploadTarget()
        val store = InMemoryInstructionStore()
        var now = 1_766_440_100_000L
        val uploader = KoalaInstructionsUploader(
            folder = folder,
            target = target,
            store = store,
            folderKey = "koala::songs",
            cacheDir = tempFolder.newFolder(),
            deviceName = "Samsung SM-S916U (Android 15)",
            appVersion = "1.0.0 (#48)",
            clock = { now }
        )

        // First sync: extracts WAV and uploads audio first, then metadata JSON.
        val first = uploader.run(folder.listChildren(), emptyList())
        assertNull(first.error)
        assertEquals(1, first.items.size)
        val uploadedItem = first.items.single()
        assertEquals(InstructionUploadOutcome.UPLOADED, uploadedItem.outcome)
        assertEquals("MarkVM House 4.koala", uploadedItem.songName)
        assertTrue(uploadedItem.uploadedFileName!!.startsWith("instructions-MarkVM-House-4-"))
        assertTrue(uploadedItem.uploadedFileName!!.endsWith(".wav"))

        assertEquals(listOf("resolveInbox", "uploadFile", "uploadText"), target.callOrder)
        assertEquals(1, target.uploadedFiles.size)
        assertEquals(1, target.uploadedTexts.size)
        val uploadedAudio = target.uploadedFiles.single()
        assertEquals("inbox-folder-id", uploadedAudio.parentId)
        assertEquals(KoalaSyncConstants.WAV_MIME_TYPE, uploadedAudio.mimeType)
        assertArrayEquals(wav, uploadedAudio.bytes)

        val uploadedMeta = target.uploadedTexts.single()
        assertEquals("inbox-folder-id", uploadedMeta.parentId)
        assertEquals(KoalaSyncConstants.JSON_MIME_TYPE, uploadedMeta.mimeType)
        assertEquals(uploadedAudio.fileName.replace(".wav", ".json"), uploadedMeta.fileName)

        val metaJson = JSONObject(uploadedMeta.content)
        assertEquals("MarkVM House 4.koala", metaJson.getString("song_name"))
        assertEquals("2025-12-22T21:46:40Z", metaJson.getString("modified_time"))
        assertEquals("2025-12-22T21:48:20Z", metaJson.getString("uploaded_at"))
        assertEquals("Samsung SM-S916U (Android 15)", metaJson.getString("device"))
        assertEquals("wav", metaJson.getString("upload_kind"))
        assertEquals(uploadedAudio.fileName, metaJson.getString("audio_file"))
        assertEquals("INSTRUCTIONS", metaJson.getString("pad_label"))
        assertEquals(15, metaJson.getInt("pad_index"))
        assertEquals(7, metaJson.getInt("sample_id"))
        assertEquals(wav.size.toLong(), metaJson.getLong("audio_size"))
        assertEquals("1.0.0 (#48)", metaJson.getString("app_version"))

        // Read-only safety guarantee: zero mutating calls on KoalaSongsFolder.
        assertTrue("Uploader must never mutate KoalaSongsFolder", folder.mutatingOperations.isEmpty())

        // Second sync with unchanged song: must NOT re-upload and must NOT even re-open the file!
        folder.readCount = 0
        target.callOrder.clear()
        now += 60_000L
        val second = uploader.run(folder.listChildren(), emptyList())
        assertNull(second.error)
        assertEquals(1, second.items.size)
        assertEquals(InstructionUploadOutcome.UNCHANGED, second.items.single().outcome)
        assertEquals(0, folder.readCount)
        assertTrue("No Drive calls should occur when unchanged", target.callOrder.isEmpty())
    }

    @Test
    fun skipsReuploadWhenOtherSongDataChangesButInstructionsAudioMatchesAndUploadsNewTake() = runTest {
        val take1 = KoalaInstructionsExtractorTest.buildPcm16Wav(shortArrayOf(0, 1000, -1000, 500))
        val take2 = KoalaInstructionsExtractorTest.buildPcm16Wav(shortArrayOf(0, 4000, -3500, 2200, -1100))

        val folder = ReadTrackingSongsFolder()
        val docId = folder.seed(
            "Jam.koala",
            buildSongWithInstructions(take1, extraSongMeta = "bpm:120"),
            lastModified = 1_000L
        )
        val target = FakeInstructionsUploadTarget()
        val store = InMemoryInstructionStore()
        var now = 2_000L
        val uploader = KoalaInstructionsUploader(
            folder = folder,
            target = target,
            store = store,
            folderKey = "koala::songs",
            cacheDir = tempFolder.newFolder(),
            clock = { now }
        )

        // Upload take 1.
        val r1 = uploader.run(folder.listChildren(), emptyList())
        assertEquals(1, r1.items.count { it.outcome == InstructionUploadOutcome.UPLOADED })
        assertEquals(1, target.uploadedFiles.size)

        // Edit BPM only (same INSTRUCTIONS WAV bytes, new file size + modified time).
        folder.replaceInPlace(docId, buildSongWithInstructions(take1, extraSongMeta = "bpm:124-longer"), lastModified = 5_000L)
        now = 6_000L
        val r2 = uploader.run(folder.listChildren(), emptyList())
        assertEquals(0, r2.items.count { it.outcome == InstructionUploadOutcome.UPLOADED })
        assertEquals(1, r2.items.count { it.outcome == InstructionUploadOutcome.UNCHANGED })
        assertEquals(1, target.uploadedFiles.size)

        // Record new take into INSTRUCTIONS pad -> MUST upload!
        folder.replaceInPlace(docId, buildSongWithInstructions(take2, extraSongMeta = "bpm:124-longer"), lastModified = 9_000L)
        now = 10_000L
        val r3 = uploader.run(folder.listChildren(), emptyList())
        assertEquals(1, r3.items.count { it.outcome == InstructionUploadOutcome.UPLOADED })
        assertEquals(2, target.uploadedFiles.size)
        assertArrayEquals(take2, target.uploadedFiles.last().bytes)
    }

    @Test
    fun neverUploadsUntouchedDownloadedSongOrDownloadedBaselinePlaceholderPad() = runTest {
        val markPlaceholderCue = KoalaInstructionsExtractorTest.buildPcm16Wav(shortArrayOf(0, 900, -900))
        val markSongBytes = buildSongWithInstructions(markPlaceholderCue, extraSongMeta = "v1")
        val tylerVoiceNote = KoalaInstructionsExtractorTest.buildPcm16Wav(shortArrayOf(0, 7000, -6500, 5000))

        val folder = ReadTrackingSongsFolder()
        val source = InMemoryDownloadSource(mapOf("drv-1" to ("MarkSong.koala" to markSongBytes)))
        val syncStore = InMemorySyncStore()
        val instructionStore = InMemoryInstructionStore()
        val target = FakeInstructionsUploadTarget()
        var now = 1_766_440_000_000L

        val syncer = KoalaSongSyncer(
            folder = folder,
            source = source,
            store = syncStore,
            folderKey = "koala::songs",
            cacheDir = tempFolder.newFolder(),
            clock = { now },
            instructionsTarget = target,
            instructionStore = instructionStore
        )

        // Sync 1: downloads MarkSong.koala (which already has a non-silent placeholder cue on INSTRUCTIONS).
        // Must NOT upload Mark's own song back to Mark!
        val s1 = syncer.run()
        assertEquals(1, s1.named(SyncOutcome.DOWNLOADED).size)
        assertEquals(0, s1.uploadNamed(InstructionUploadOutcome.UPLOADED).size)
        assertTrue(target.uploadedFiles.isEmpty())

        // Tyler changes BPM in Koala without recording new instructions -> baseline audioMd5 prevents upload!
        val docId = folder.listChildren().single().documentId
        folder.replaceInPlace(docId, buildSongWithInstructions(markPlaceholderCue, extraSongMeta = "v1-bpm-tweaked"), lastModified = 50_000L)
        now += 10_000L
        val s2 = syncer.run()
        assertEquals(0, s2.uploadNamed(InstructionUploadOutcome.UPLOADED).size)
        assertTrue(target.uploadedFiles.isEmpty())

        // Tyler records his hum into the INSTRUCTIONS pad and saves -> uploads immediately!
        folder.replaceInPlace(docId, buildSongWithInstructions(tylerVoiceNote, extraSongMeta = "v1-recorded"), lastModified = 90_000L)
        now += 10_000L
        val s3 = syncer.run()
        assertEquals(1, s3.uploadNamed(InstructionUploadOutcome.UPLOADED).size)
        assertEquals(1, target.uploadedFiles.size)
        assertArrayEquals(tylerVoiceNote, target.uploadedFiles.single().bytes)
    }

    @Test
    fun fallsBackToUploadingWholeKoalaWhenSampleEntryMissing() = runTest {
        val songBytes = KoalaInstructionsExtractorTest.buildKoalaZipBytes(
            mapOf(
                "sampler/sampler.json" to """{"pads":[{"pad":15,"label":"INSTRUCTIONS","sampleId":9,"start":0,"end":44100}]}""".toByteArray()
            )
        )
        val folder = ReadTrackingSongsFolder()
        folder.seed("FallbackSong.koala", songBytes, lastModified = 1_766_440_000_000L)
        val target = FakeInstructionsUploadTarget()
        val store = InMemoryInstructionStore()

        val uploader = KoalaInstructionsUploader(
            folder = folder,
            target = target,
            store = store,
            folderKey = "koala::songs",
            cacheDir = tempFolder.newFolder(),
            clock = { 1_766_440_500_000L }
        )

        val res = uploader.run(folder.listChildren(), emptyList())
        assertNull(res.error)
        assertEquals(1, res.items.size)
        assertEquals(InstructionUploadOutcome.UPLOADED, res.items.single().outcome)
        assertTrue(target.uploadedFiles.single().fileName.endsWith(".koala"))
        assertArrayEquals(songBytes, target.uploadedFiles.single().bytes)

        val meta = JSONObject(target.uploadedTexts.single().content)
        assertEquals("koala", meta.getString("upload_kind"))
        assertTrue(meta.getString("fallback_reason").contains("not found"))
    }

    @Test
    fun upload403ScopeErrorIsDiagnosedClearlyAndNeverBlocksDownloads() = runTest {
        val newMarkSong = KoalaInstructionsExtractorTest.buildKoalaZipBytes(
            mapOf("sampler/sampler.json" to """{"pads":[]}""".toByteArray())
        )
        val tylerRecording = KoalaInstructionsExtractorTest.buildPcm16Wav(shortArrayOf(0, 2000, -2000))
        val tylerSong = buildSongWithInstructions(tylerRecording)

        val folder = ReadTrackingSongsFolder()
        folder.seed("TylerIdea.koala", tylerSong, lastModified = 1_766_440_000_000L)

        val source = InMemoryDownloadSource(mapOf("drv-new" to ("FreshMarkSong.koala" to newMarkSong)))
        val failingTarget = object : InstructionsUploadTarget {
            override suspend fun resolveInboxFolderId(): String {
                throw DriveHttpException(
                    statusCode = 403,
                    responseBody = """{"error":{"code":403,"message":"Insufficient Permission","errors":[{"reason":"insufficientPermissions"}]}}"""
                )
            }
            override suspend fun uploadFile(parentId: String, fileName: String, mimeType: String, file: File): String =
                error("should not reach")
            override suspend fun uploadText(parentId: String, fileName: String, mimeType: String, content: String): String =
                error("should not reach")
        }

        val syncer = KoalaSongSyncer(
            folder = folder,
            source = source,
            store = InMemorySyncStore(),
            folderKey = "koala::songs",
            cacheDir = tempFolder.newFolder(),
            instructionsTarget = failingTarget,
            instructionStore = InMemoryInstructionStore()
        )

        val report = syncer.run()
        // Download MUST succeed even though upload threw HTTP 403!
        assertNull(report.fatalError)
        assertEquals(1, report.named(SyncOutcome.DOWNLOADED).size)
        assertEquals("FreshMarkSong.koala", report.named(SyncOutcome.DOWNLOADED).single().name)
        assertTrue(folder.listChildren().any { it.name == "FreshMarkSong.koala" })

        // Upload error MUST be surfaced clearly with scope guidance.
        assertNotNull(report.uploadError)
        assertTrue(report.hasFailures)
        assertTrue(report.uploadError!!.contains("HTTP 403"))
        assertTrue(report.uploadError!!.contains("drive.readonly"))
        assertTrue(report.uploadError!!.contains("drive.file"))
    }

    @Test
    fun sanitizeSongNameHandlesSpacesAndSpecialCharacters() {
        assertEquals("MarkVM-House-4", KoalaInstructionsUploader.sanitizeSongName("MarkVM House 4.koala"))
        assertEquals("My_Beat-2", KoalaInstructionsUploader.sanitizeSongName("My_Beat!@#2.KOALA"))
        assertEquals("song", KoalaInstructionsUploader.sanitizeSongName("...koala"))
    }

    // ---- Test doubles & helpers --------------------------------------------------------

    private fun buildSongWithInstructions(
        wav: ByteArray,
        padLabel: String = "INSTRUCTIONS",
        sampleId: Int = 7,
        extraSongMeta: String = "default"
    ): ByteArray {
        val samplerJson = """
            {
              "pads": [
                {"pad": "15", "label": "$padLabel", "sampleId": $sampleId, "start": 0, "end": ${wav.size}}
              ]
            }
        """.trimIndent()
        return KoalaInstructionsExtractorTest.buildKoalaZipBytes(
            mapOf(
                "song.json" to """{"name":"Test","meta":"$extraSongMeta"}""".toByteArray(),
                "sampler/sampler.json" to samplerJson.toByteArray(),
                "sampler/$sampleId.wav" to wav
            )
        )
    }

    private data class UploadedFileRecord(val parentId: String, val fileName: String, val mimeType: String, val bytes: ByteArray)
    private data class UploadedTextRecord(val parentId: String, val fileName: String, val mimeType: String, val content: String)

    private class FakeInstructionsUploadTarget : InstructionsUploadTarget {
        val callOrder = mutableListOf<String>()
        val uploadedFiles = mutableListOf<UploadedFileRecord>()
        val uploadedTexts = mutableListOf<UploadedTextRecord>()
        private var seq = 1

        override suspend fun resolveInboxFolderId(): String {
            callOrder += "resolveInbox"
            return "inbox-folder-id"
        }

        override suspend fun uploadFile(parentId: String, fileName: String, mimeType: String, file: File): String {
            callOrder += "uploadFile"
            uploadedFiles += UploadedFileRecord(parentId, fileName, mimeType, file.readBytes())
            return "file-${seq++}"
        }

        override suspend fun uploadText(parentId: String, fileName: String, mimeType: String, content: String): String {
            callOrder += "uploadText"
            uploadedTexts += UploadedTextRecord(parentId, fileName, mimeType, content)
            return "meta-${seq++}"
        }
    }

    private class ReadTrackingSongsFolder : KoalaSongsFolder {
        private data class Stored(var name: String, var bytes: ByteArray, var mod: Long)
        private val docs = LinkedHashMap<String, Stored>()
        private var seq = 1
        private var modClock = 10_000L
        var readCount = 0
        val mutatingOperations = mutableListOf<String>()

        fun seed(name: String, bytes: ByteArray, lastModified: Long = modClock++): String {
            val id = "seed-${seq++}"
            docs[id] = Stored(name, bytes.copyOf(), lastModified)
            return id
        }

        fun replaceInPlace(documentId: String, bytes: ByteArray, lastModified: Long) {
            docs.getValue(documentId).apply {
                this.bytes = bytes.copyOf()
                this.mod = lastModified
            }
        }

        override fun listChildren(): List<FolderEntry> = docs.map { (id, s) ->
            FolderEntry(id, s.name, KoalaSyncConstants.WRITE_MIME_TYPE, s.bytes.size.toLong(), s.mod, 0x46, false)
        }

        override fun openInputStream(documentId: String): InputStream {
            readCount++
            return ByteArrayInputStream(docs.getValue(documentId).bytes)
        }

        override fun createFile(name: String, mimeType: String): CreatedDocument {
            mutatingOperations += "create:$name"
            val id = "doc-${seq++}"
            docs[id] = Stored(name, ByteArray(0), modClock++)
            return CreatedDocument(id, name)
        }

        override fun write(documentId: String, input: InputStream): Long {
            mutatingOperations += "write:$documentId"
            val out = ByteArrayOutputStream()
            input.copyTo(out)
            val data = out.toByteArray()
            docs.getValue(documentId).apply {
                bytes = data
                mod = modClock++
            }
            return data.size.toLong()
        }

        override fun reportedSize(documentId: String): Long? = docs[documentId]?.bytes?.size?.toLong()
        override fun readBackSize(documentId: String): Long = docs.getValue(documentId).bytes.size.toLong()
        override fun displayName(documentId: String): String? = docs[documentId]?.name
        override fun flags(documentId: String): Int = 0x46

        override fun rename(documentId: String, newName: String): String {
            mutatingOperations += "rename:$newName"
            docs.getValue(documentId).name = newName
            return documentId
        }

        override fun delete(documentId: String) {
            mutatingOperations += "delete:$documentId"
            docs.remove(documentId)
        }
    }

    private class InMemoryDownloadSource(
        initial: Map<String, Pair<String, ByteArray>>
    ) : KoalaSongSource {
        private val files = initial.toMutableMap()

        override suspend fun listSongs(): List<DriveSongFile> = files.map { (id, pair) ->
            val (name, bytes) = pair
            val md5 = MessageDigest.getInstance("MD5").digest(bytes).joinToString("") { "%02x".format(it) }
            DriveSongFile(id, name, bytes.size.toLong(), md5, "2026-12-22T12:00:00Z")
        }

        override suspend fun download(file: DriveSongFile, dest: File): Long {
            val bytes = files.getValue(file.id).second
            dest.writeBytes(bytes)
            return bytes.size.toLong()
        }
    }

    private class InMemorySyncStore : SyncRecordStore {
        private val records = mutableListOf<SyncedSongRecord>()
        private val pending = LinkedHashSet<Pair<String, String>>()

        override fun records(folderKey: String): List<SyncedSongRecord> =
            records.filter { it.folderKey == folderKey }

        override fun upsert(record: SyncedSongRecord) {
            records.removeAll {
                it.folderKey == record.folderKey && it.localName.equals(record.localName, ignoreCase = true)
            }
            records += record
        }

        override fun pendingPartials(folderKey: String): Set<String> =
            pending.filter { it.first == folderKey }.map { it.second }.toSet()

        override fun addPendingPartial(folderKey: String, name: String) {
            pending += folderKey to name
        }

        override fun removePendingPartial(folderKey: String, name: String) {
            pending -= folderKey to name
        }
    }

    private class InMemoryInstructionStore : InstructionUploadStore {
        private val records = mutableListOf<InstructionSyncRecord>()

        override fun instructionRecords(folderKey: String): List<InstructionSyncRecord> =
            records.filter { it.folderKey == folderKey }

        override fun upsertInstructionRecord(record: InstructionSyncRecord) {
            records.removeAll {
                it.folderKey == record.folderKey && it.songName.equals(record.songName, ignoreCase = true)
            }
            records += record
        }
    }
}
