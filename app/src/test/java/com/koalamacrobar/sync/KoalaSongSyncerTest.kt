package com.koalamacrobar.sync

import com.koalamacrobar.explore.DriveHttpException
import kotlinx.coroutines.delay
import kotlinx.coroutines.test.runTest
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
import java.time.Instant
import java.util.TimeZone

class KoalaSongSyncerTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    @Test
    fun downloadsNewSongViaPartialAndRenameThenSecondSyncIsNoOp() = runTest {
        val payload = "PK\u0003\u0004fake-koala-song-zip".toByteArray()
        val folder = InMemorySongsFolder()
        val source = InMemorySongSource(mapOf("drv-1" to ("MarkVMLofi.koala" to payload)))
        val store = InMemoryRecordStore()
        val syncer = KoalaSongSyncer(folder, source, store, "koala::songs", tempFolder.newFolder())

        val first = syncer.run()
        assertNull(first.fatalError)
        assertEquals(1, first.items.size)
        assertEquals(SyncOutcome.DOWNLOADED, first.items.single().outcome)
        assertEquals(listOf("MarkVMLofi.koala"), folder.names())
        assertArrayEquals(payload, folder.bytesByName("MarkVMLofi.koala"))
        assertTrue(folder.operations.any { it.startsWith("create:MarkVMLofi.koala.partial") })
        assertTrue(folder.operations.any { it == "rename:MarkVMLofi.koala" })

        // Immediate second sync: nothing duplicated, reports already synced.
        folder.operations.clear()
        val second = syncer.run()
        assertEquals(SyncOutcome.ALREADY_SYNCED, second.items.single().outcome)
        assertEquals(listOf("MarkVMLofi.koala"), folder.names())
        assertTrue("No writes should occur on repeat sync", folder.operations.isEmpty())
    }

    @Test
    fun fallsBackToDirectWriteWhenRenameIsUnsupported() = runTest {
        val payload = "koala-bytes-direct".toByteArray()
        val folder = InMemorySongsFolder(renameError = UnsupportedOperationException("no rename"))
        val source = InMemorySongSource(mapOf("drv-1" to ("DirectSong.koala" to payload)))
        val store = InMemoryRecordStore()
        val syncer = KoalaSongSyncer(folder, source, store, "koala::songs", tempFolder.newFolder())

        val report = syncer.run()
        assertEquals(SyncOutcome.DOWNLOADED, report.items.single().outcome)
        assertTrue(report.items.single().detail.contains("rename unsupported"))
        assertEquals(listOf("DirectSong.koala"), folder.names())
        assertArrayEquals(payload, folder.bytesByName("DirectSong.koala"))
        assertTrue(store.pendingPartials("koala::songs").isEmpty())
    }

    @Test
    fun neverOverwritesUserSongAndReplacesOnlyMacroBarSong() = runTest {
        val userBytes = "USER_ORIGINAL_SONG".toByteArray()
        val markV1 = "MARK_V1_DATA".toByteArray()
        val markV2 = "MARK_V2_UPDATED_DATA".toByteArray()

        val folder = InMemorySongsFolder()
        folder.seed("UserSong.koala", userBytes)

        val source = InMemorySongSource(
            mutableMapOf(
                "drv-user" to ("UserSong.koala" to "DIFFERENT_DRIVE_VERSION".toByteArray()),
                "drv-mark" to ("MarkSong.koala" to markV1)
            )
        )
        val store = InMemoryRecordStore()
        val syncer = KoalaSongSyncer(folder, source, store, "koala::songs", tempFolder.newFolder())

        val first = syncer.run()
        val byName1 = first.items.associateBy { it.name }
        assertEquals(SyncOutcome.SKIPPED, byName1.getValue("UserSong.koala").outcome)
        assertTrue(byName1.getValue("UserSong.koala").detail.contains("skipped, already exists"))
        assertEquals(SyncOutcome.DOWNLOADED, byName1.getValue("MarkSong.koala").outcome)
        assertArrayEquals(userBytes, folder.bytesByName("UserSong.koala"))
        assertArrayEquals(markV1, folder.bytesByName("MarkSong.koala"))

        // Update Mark's song in Drive; UserSong stays untouched, MarkSong is replaced.
        source.files["drv-mark"] = "MarkSong.koala" to markV2
        val second = syncer.run()
        val byName2 = second.items.associateBy { it.name }
        assertEquals(SyncOutcome.SKIPPED, byName2.getValue("UserSong.koala").outcome)
        assertEquals(SyncOutcome.REPLACED, byName2.getValue("MarkSong.koala").outcome)
        assertArrayEquals(userBytes, folder.bytesByName("UserSong.koala"))
        assertArrayEquals(markV2, folder.bytesByName("MarkSong.koala"))
    }

    @Test
    fun modifiedCanonicalWithNonInstructionEditsIsReplacedAndCreatesTimestampedBackup() = runTest {
        val kickWav = KoalaInstructionsExtractorTest.buildPcm16Wav(shortArrayOf(0, 1200, -1200))
        val silentInstr = KoalaInstructionsExtractorTest.buildPcm16Wav(ShortArray(64) { 0 })
        val markV1 = buildKoalaSong(bpm = 124, kickWav = kickWav, instrWav = silentInstr)
        val tylerBpmEdit = buildKoalaSong(bpm = 128, kickWav = kickWav, instrWav = silentInstr)
        val markV2 = buildKoalaSong(bpm = 126, kickWav = kickWav, instrWav = silentInstr)

        val folder = InMemorySongsFolder()
        val source = InMemorySongSource(mutableMapOf("drv-house" to ("MarkVMHouse.koala" to markV1)))
        val store = InMemoryRecordStore()
        val fixedTimeMs = Instant.parse("2026-12-23T06:15:00Z").toEpochMilli()
        val syncer = KoalaSongSyncer(
            folder = folder,
            source = source,
            store = store,
            folderKey = "koala::songs",
            cacheDir = tempFolder.newFolder(),
            clock = { fixedTimeMs },
            timeZone = TimeZone.getTimeZone("UTC")
        )

        // 1. Initial download tracks MarkVMHouse.koala as Mark-published canonical.
        val first = syncer.run()
        assertEquals(SyncOutcome.DOWNLOADED, first.items.single().outcome)
        assertNotNull(store.records("koala::songs").single().nonInstructionContentHash)

        // 2. Tyler modifies BPM locally in Koala (edit beyond INSTRUCTIONS pad).
        folder.modifyByName("MarkVMHouse.koala", tylerBpmEdit)

        // 3. Mark publishes updated MarkVMHouse.koala v2 to Agent Bridge.
        source.files["drv-house"] = "MarkVMHouse.koala" to markV2

        // 4. Sync replaces MarkVMHouse.koala in place AND keeps timestamped backup of Tyler's edits.
        val second = syncer.run()
        val item = second.items.single()
        val expectedBackup = "MarkVMHouse-backup-20261223-0615.koala"
        assertEquals(SyncOutcome.REPLACED, item.outcome)
        assertEquals(expectedBackup, item.backupFileName)
        assertTrue(item.detail.contains(expectedBackup))
        assertArrayEquals("Canonical copy must be updated to Mark v2", markV2, folder.bytesByName("MarkVMHouse.koala"))
        assertTrue("Backup file must exist in Koala folder", folder.names().contains(expectedBackup))
        assertArrayEquals("Backup must preserve Tyler's exact local edits", tylerBpmEdit, folder.bytesByName(expectedBackup))
        assertEquals("Backup must not be tracked as a canonical Drive record", 1, store.records("koala::songs").size)

        // Status overlay and full report must surface the replacement and backup filename clearly.
        val overlay = KoalaSyncFormatter.formatOverlaySummary(second)
        assertTrue(overlay.contains("1 replaced (1 backup)"))
        assertTrue(overlay.contains("• replaced MarkVMHouse.koala:"))
        assertTrue(overlay.contains(expectedBackup))
        val fullReport = KoalaSyncFormatter.formatReport(second, timeZone = TimeZone.getTimeZone("UTC"))
        assertTrue(fullReport.contains("Backups kept in Koala/songs:"))
        assertTrue(fullReport.contains(expectedBackup))
    }

    @Test
    fun instructionsUploadRunsBeforeCanonicalReplaceAndSkipsUnnecessaryBackup() = runTest {
        val kickWav = KoalaInstructionsExtractorTest.buildPcm16Wav(shortArrayOf(0, 1200, -1200))
        val silentInstr = KoalaInstructionsExtractorTest.buildPcm16Wav(ShortArray(64) { 0 })
        val tylerRecording = KoalaInstructionsExtractorTest.buildPcm16Wav(shortArrayOf(0, 6000, -5500, 4000))
        val markV1 = buildKoalaSong(bpm = 124, kickWav = kickWav, instrWav = silentInstr)
        val tylerInstrOnly = buildKoalaSong(bpm = 124, kickWav = kickWav, instrWav = tylerRecording, instrSampleId = 12)
        val markV2 = buildKoalaSong(bpm = 126, kickWav = kickWav, instrWav = silentInstr)

        val timeline = mutableListOf<String>()
        val folder = InMemorySongsFolder(timeline = timeline)
        val source = InMemorySongSource(
            initial = mutableMapOf("drv-house" to ("MarkVMHouse.koala" to markV1)),
            timeline = timeline
        )
        val syncStore = InMemoryRecordStore()
        val instrStore = InMemoryInstructionStore()
        val uploadTarget = RecordingUploadTarget(timeline)
        val fixedTimeMs = Instant.parse("2026-12-23T06:20:00Z").toEpochMilli()

        val syncer = KoalaSongSyncer(
            folder = folder,
            source = source,
            store = syncStore,
            folderKey = "koala::songs",
            cacheDir = tempFolder.newFolder(),
            clock = { fixedTimeMs },
            timeZone = TimeZone.getTimeZone("UTC"),
            instructionsTarget = uploadTarget,
            instructionStore = instrStore
        )

        // 1. Download canonical MarkVMHouse.koala v1.
        val first = syncer.run()
        assertEquals(SyncOutcome.DOWNLOADED, first.items.single().outcome)
        assertTrue(uploadTarget.uploadedAudioBytes.isEmpty())

        // 2. Tyler records ONLY into the INSTRUCTIONS pad locally; Mark also publishes v2 in Drive.
        folder.modifyByName("MarkVMHouse.koala", tylerInstrOnly)
        source.files["drv-house"] = "MarkVMHouse.koala" to markV2
        timeline.clear()

        // 3. Sync MUST upload Tyler's local INSTRUCTIONS audio BEFORE downloading/replacing MarkVMHouse.koala!
        val second = syncer.run()
        assertNull(second.fatalError)
        assertNull(second.uploadError)
        assertEquals(1, second.uploadNamed(InstructionUploadOutcome.UPLOADED).size)
        assertEquals(1, uploadTarget.uploadedAudioBytes.size)
        assertArrayEquals("Uploaded WAV must be Tyler's local recording", tylerRecording, uploadTarget.uploadedAudioBytes.single())

        val uploadAudioIdx = timeline.indexOf("upload:audio")
        val uploadMetaIdx = timeline.indexOf("upload:meta")
        val downloadIdx = timeline.indexOf("download:MarkVMHouse.koala")
        val deleteIdx = timeline.indexOf("delete:MarkVMHouse.koala")
        assertTrue("Expected upload:audio in $timeline", uploadAudioIdx >= 0)
        assertTrue("Expected upload:meta in $timeline", uploadMetaIdx > uploadAudioIdx)
        assertTrue("Expected download after upload in $timeline", downloadIdx > uploadMetaIdx)
        assertTrue("Expected delete old canonical after download in $timeline", deleteIdx > downloadIdx)

        val replaceItem = second.items.single()
        assertEquals(SyncOutcome.REPLACED, replaceItem.outcome)
        assertNull("INSTRUCTIONS-only edit already uploaded should not create backup clutter", replaceItem.backupFileName)
        assertTrue(replaceItem.detail.contains("INSTRUCTIONS uploaded"))
        assertEquals(listOf("MarkVMHouse.koala"), folder.names())
        assertArrayEquals(markV2, folder.bytesByName("MarkVMHouse.koala"))
    }

    @Test
    fun modifiedCanonicalCreatesBackupSafetyNetWhenInstructionsUploadFails() = runTest {
        val kickWav = KoalaInstructionsExtractorTest.buildPcm16Wav(shortArrayOf(0, 1200, -1200))
        val silentInstr = KoalaInstructionsExtractorTest.buildPcm16Wav(ShortArray(64) { 0 })
        val tylerRecording = KoalaInstructionsExtractorTest.buildPcm16Wav(shortArrayOf(0, 7000, -6000, 3500))
        val markV1 = buildKoalaSong(bpm = 124, kickWav = kickWav, instrWav = silentInstr)
        val tylerInstrOnly = buildKoalaSong(bpm = 124, kickWav = kickWav, instrWav = tylerRecording)
        val markV2 = buildKoalaSong(bpm = 126, kickWav = kickWav, instrWav = silentInstr)

        val folder = InMemorySongsFolder()
        val source = InMemorySongSource(mutableMapOf("drv-house" to ("MarkVMHouse.koala" to markV1)))
        val syncStore = InMemoryRecordStore()
        val instrStore = InMemoryInstructionStore()
        val failingTarget = object : InstructionsUploadTarget {
            override suspend fun resolveInboxFolderId(): String {
                throw DriveHttpException(503, "Service Unavailable")
            }
            override suspend fun uploadFile(parentId: String, fileName: String, mimeType: String, file: File): String =
                error("should not reach")
            override suspend fun uploadText(parentId: String, fileName: String, mimeType: String, content: String): String =
                error("should not reach")
        }
        val fixedTimeMs = Instant.parse("2026-12-23T06:25:00Z").toEpochMilli()

        val syncer = KoalaSongSyncer(
            folder = folder,
            source = source,
            store = syncStore,
            folderKey = "koala::songs",
            cacheDir = tempFolder.newFolder(),
            clock = { fixedTimeMs },
            timeZone = TimeZone.getTimeZone("UTC"),
            instructionsTarget = failingTarget,
            instructionStore = instrStore
        )

        syncer.run()
        folder.modifyByName("MarkVMHouse.koala", tylerInstrOnly)
        source.files["drv-house"] = "MarkVMHouse.koala" to markV2

        val report = syncer.run()
        val item = report.items.single()
        val expectedBackup = "MarkVMHouse-backup-20261223-0625.koala"
        assertNotNull("Upload failure should be reported", report.uploadError)
        assertEquals(SyncOutcome.REPLACED, item.outcome)
        assertEquals("Un-uploaded INSTRUCTIONS recording must be backed up before replace", expectedBackup, item.backupFileName)
        assertArrayEquals(markV2, folder.bytesByName("MarkVMHouse.koala"))
        assertArrayEquals(tylerInstrOnly, folder.bytesByName(expectedBackup))
    }

    @Test
    fun backupFileIsIgnoredBySubsequentInstructionsUploadScan() = runTest {
        val kickWav = KoalaInstructionsExtractorTest.buildPcm16Wav(shortArrayOf(0, 1200, -1200))
        val tylerRecording = KoalaInstructionsExtractorTest.buildPcm16Wav(shortArrayOf(0, 6000, -5500, 4000))
        val backupSongBytes = buildKoalaSong(bpm = 128, kickWav = kickWav, instrWav = tylerRecording)

        val folder = InMemorySongsFolder()
        folder.seed("MarkVMHouse-backup-20261223-0615.koala", backupSongBytes)
        val uploadTarget = RecordingUploadTarget(mutableListOf())
        val syncer = KoalaSongSyncer(
            folder = folder,
            source = InMemorySongSource(emptyMap()),
            store = InMemoryRecordStore(),
            folderKey = "koala::songs",
            cacheDir = tempFolder.newFolder(),
            instructionsTarget = uploadTarget,
            instructionStore = InMemoryInstructionStore()
        )

        val report = syncer.run()
        assertTrue("Backup files must never be re-uploaded as instructions", report.uploadItems.isEmpty())
        assertTrue(uploadTarget.uploadedAudioBytes.isEmpty())
    }

    @Test
    fun duplicateDriveNamesNewestModifiedTimeWinsAndOlderIgnored() = runTest {
        val oldestBytes = "OLDEST_V1".toByteArray()
        val middleBytes = "MIDDLE_V2".toByteArray()
        val newestBytes = "NEWEST_V3_WINNER".toByteArray()
        val newerV4Bytes = "NEWER_V4_HOTSWAP".toByteArray()

        val folder = InMemorySongsFolder()
        val source = MultiVersionSongSource(
            mutableListOf(
                Triple("drv-old", "MarkVMHouse.koala", oldestBytes to "2026-12-23T05:00:00Z"),
                Triple("drv-new", "MarkVMHouse.koala", newestBytes to "2026-12-23T06:00:00.500Z"),
                Triple("drv-mid", "markvmhouse.koala", middleBytes to "2026-12-23T06:00:00Z")
            )
        )
        val store = InMemoryRecordStore()
        val syncer = KoalaSongSyncer(folder, source, store, "koala::songs", tempFolder.newFolder())

        val first = syncer.run()
        assertEquals(1, first.named(SyncOutcome.DOWNLOADED).size)
        assertEquals(2, first.named(SyncOutcome.SKIPPED).size)
        assertTrue(first.named(SyncOutcome.SKIPPED).all { it.detail.contains("older Drive duplicate") })
        assertEquals(listOf("MarkVMHouse.koala"), folder.names())
        assertArrayEquals(newestBytes, folder.bytesByName("MarkVMHouse.koala"))

        // Another duplicate arrives with an even newer modifiedTime -> replaces canonical in place.
        source.entries += Triple("drv-v4", "MarkVMHouse.koala", newerV4Bytes to "2026-12-23T06:05:00Z")
        val second = syncer.run()
        assertEquals(1, second.named(SyncOutcome.REPLACED).size)
        assertEquals(3, second.named(SyncOutcome.SKIPPED).size)
        assertArrayEquals(newerV4Bytes, folder.bytesByName("MarkVMHouse.koala"))
    }

    @Test
    fun failsAndCleansUpWhenProviderAppendsExtension() = runTest {
        val payload = "koala-bytes".toByteArray()
        val folder = InMemorySongsFolder(nameMangler = { name ->
            if (name.endsWith(".koala")) "$name.bin" else name
        })
        val source = InMemorySongSource(mapOf("drv-1" to ("Mangled.koala" to payload)))
        val store = InMemoryRecordStore()
        val syncer = KoalaSongSyncer(folder, source, store, "koala::songs", tempFolder.newFolder())

        val report = syncer.run()
        assertEquals(SyncOutcome.FAILED, report.items.single().outcome)
        assertTrue(report.items.single().detail.contains("Mangled.koala.bin"))
        assertTrue("Mangled file should be cleaned up", folder.names().isEmpty())
        assertTrue("Failed sync must not record ownership", store.records("koala::songs").isEmpty())
    }

    @Test
    fun cleansUpPartialOnWriteSizeMismatch() = runTest {
        val payload = "0123456789".toByteArray()
        val folder = InMemorySongsFolder(truncateWriteTo = 4)
        val source = InMemorySongSource(mapOf("drv-1" to ("Short.koala" to payload)))
        val store = InMemoryRecordStore()
        val syncer = KoalaSongSyncer(folder, source, store, "koala::songs", tempFolder.newFolder())

        val report = syncer.run()
        assertEquals(SyncOutcome.FAILED, report.items.single().outcome)
        assertTrue("Partial must be cleaned up on failure", folder.names().isEmpty())
        assertTrue(store.pendingPartials("koala::songs").isEmpty())
        assertTrue(store.records("koala::songs").isEmpty())
    }

    @Test
    fun cleansUpOnlyTrackedPendingPartialsFromInterruptedSync() = runTest {
        val folder = InMemorySongsFolder()
        folder.seed("OldCrash.koala.partial", "half".toByteArray())
        folder.seed("NotOurs.koala.partial", "keep-me".toByteArray())

        val store = InMemoryRecordStore()
        store.addPendingPartial("koala::songs", "OldCrash.koala.partial")

        val source = InMemorySongSource(emptyMap())
        val syncer = KoalaSongSyncer(folder, source, store, "koala::songs", tempFolder.newFolder())

        syncer.run()
        assertFalse(folder.names().contains("OldCrash.koala.partial"))
        assertTrue("Untracked partial must never be deleted", folder.names().contains("NotOurs.koala.partial"))
        assertTrue(store.pendingPartials("koala::songs").isEmpty())
    }

    @Test
    fun failsBeforeTouchingKoalaFolderWhenDownloadMd5Mismatches() = runTest {
        val payload = "good-bytes".toByteArray()
        val folder = InMemorySongsFolder()
        val source = InMemorySongSource(
            mapOf("drv-1" to ("Corrupt.koala" to payload)),
            reportedMd5Override = "00000000000000000000000000000000"
        )
        val store = InMemoryRecordStore()
        val syncer = KoalaSongSyncer(folder, source, store, "koala::songs", tempFolder.newFolder())

        val report = syncer.run()
        assertEquals(SyncOutcome.FAILED, report.items.single().outcome)
        assertTrue(report.items.single().detail.contains("MD5"))
        assertTrue("Koala folder should not be mutated on download error", folder.operations.isEmpty())
    }

    @Test
    fun logsAllPhasesInOrderFromAuthToDone() = runTest {
        val payload = "koala-bytes".toByteArray()
        val folder = InMemorySongsFolder()
        val source = InMemorySongSource(mapOf("drv-1" to ("Beat.koala" to payload)))
        val store = InMemoryRecordStore()
        val logs = mutableListOf<String>()
        val syncer = KoalaSongSyncer(
            folder = folder,
            source = source,
            store = store,
            folderKey = "koala::songs",
            cacheDir = tempFolder.newFolder(),
            log = { logs += it }
        )

        val report = syncer.run()
        assertNull(report.fatalError)
        assertTrue("Expected auth phase log in $logs", logs.any { it.startsWith("Auth: checking") })
        assertTrue("Expected auth OK log in $logs", logs.any { it == "Auth: OK" })
        assertTrue("Expected Koala folder log in $logs", logs.any { it.startsWith("Koala folder:") })
        assertTrue("Expected Drive count log in $logs", logs.any { it.contains("1 .koala file(s) found") })
        assertTrue("Expected Downloading log in $logs", logs.any { it.startsWith("Downloading Beat.koala") })
        assertTrue("Expected Writing log in $logs", logs.any { it.startsWith("Writing Beat.koala") })
        assertTrue("Expected outcome log in $logs", logs.any { it.startsWith("downloaded: Beat.koala") })
        assertTrue("Expected Sync done log in $logs", logs.last().startsWith("Sync done:"))
    }

    @Test
    fun timesOutOnHungDriveAuthAndReportsFailure() = runTest {
        val folder = InMemorySongsFolder()
        val source = object : KoalaSongSource {
            override suspend fun checkAuth() {
                delay(60_000)
            }
            override suspend fun listSongs(): List<DriveSongFile> = emptyList()
            override suspend fun download(file: DriveSongFile, dest: File): Long = 0L
        }
        val logs = mutableListOf<String>()
        val syncer = KoalaSongSyncer(
            folder = folder,
            source = source,
            store = InMemoryRecordStore(),
            folderKey = "koala::songs",
            cacheDir = tempFolder.newFolder(),
            authTimeoutMs = 1_000L,
            log = { logs += it }
        )

        val report = syncer.run()
        assertNotNull(report.fatalError)
        assertTrue("Expected timeout message, got: ${report.fatalError}", report.fatalError!!.contains("timed out"))
        assertTrue(logs.any { it.contains("ERROR:") && it.contains("timed out") })
    }

    @Test
    fun timesOutOnHungDriveListAndReportsFailure() = runTest {
        val folder = InMemorySongsFolder()
        val source = object : KoalaSongSource {
            override suspend fun listSongs(): List<DriveSongFile> {
                delay(60_000)
                return emptyList()
            }
            override suspend fun download(file: DriveSongFile, dest: File): Long = 0L
        }
        val logs = mutableListOf<String>()
        val syncer = KoalaSongSyncer(
            folder = folder,
            source = source,
            store = InMemoryRecordStore(),
            folderKey = "koala::songs",
            cacheDir = tempFolder.newFolder(),
            listTimeoutMs = 1_000L,
            log = { logs += it }
        )

        val report = syncer.run()
        assertNotNull(report.fatalError)
        assertTrue("Expected timeout message, got: ${report.fatalError}", report.fatalError!!.contains("timed out"))
        assertTrue(logs.any { it.contains("ERROR:") && it.contains("timed out") })
    }

    @Test
    fun timesOutOnHungFileDownloadAndContinuesRemainingFiles() = runTest {
        val goodPayload = "good-song-bytes".toByteArray()
        val goodMd5 = MessageDigest.getInstance("MD5").digest(goodPayload).joinToString("") { "%02x".format(it) }
        val folder = InMemorySongsFolder()
        val source = object : KoalaSongSource {
            override suspend fun listSongs(): List<DriveSongFile> = listOf(
                DriveSongFile("drv-slow", "A_Hung.koala", 100L, null, "2026-12-22T12:00:00Z"),
                DriveSongFile("drv-good", "B_Good.koala", goodPayload.size.toLong(), goodMd5, "2026-12-22T12:00:00Z")
            )
            override suspend fun download(file: DriveSongFile, dest: File): Long {
                if (file.id == "drv-slow") {
                    delay(120_000)
                }
                dest.writeBytes(goodPayload)
                return goodPayload.size.toLong()
            }
        }
        val store = InMemoryRecordStore()
        val syncer = KoalaSongSyncer(
            folder = folder,
            source = source,
            store = store,
            folderKey = "koala::songs",
            cacheDir = tempFolder.newFolder(),
            downloadTimeoutMs = 1_000L
        )

        val report = syncer.run()
        assertNull(report.fatalError)
        val byName = report.items.associateBy { it.name }
        assertEquals(SyncOutcome.FAILED, byName.getValue("A_Hung.koala").outcome)
        assertTrue(byName.getValue("A_Hung.koala").detail.contains("timed out"))
        assertEquals(SyncOutcome.DOWNLOADED, byName.getValue("B_Good.koala").outcome)
        assertEquals(listOf("B_Good.koala"), folder.names())
    }

    // ---- Test doubles & helpers --------------------------------------------------------

    private fun buildKoalaSong(
        bpm: Int,
        kickWav: ByteArray,
        instrWav: ByteArray,
        instrSampleId: Int = 7
    ): ByteArray {
        val samplerJson = """
            {
              "pads": [
                {"pad": 1, "label": "KICK", "sampleId": 1, "start": 0, "end": ${kickWav.size}},
                {"pad": 15, "label": "INSTRUCTIONS", "sampleId": $instrSampleId, "start": 0, "end": ${instrWav.size}}
              ],
              "samples": [
                {"id": 1, "metadata": {"source": "Imported"}},
                {"id": $instrSampleId, "metadata": {"source": "Recorded"}}
              ]
            }
        """.trimIndent()
        return KoalaInstructionsExtractorTest.buildKoalaZipBytes(
            mapOf(
                "song.json" to """{"name":"MarkVMHouse","bpm":$bpm}""".toByteArray(),
                "sampler/sampler.json" to samplerJson.toByteArray(),
                "sampler/1.wav" to kickWav,
                "sampler/$instrSampleId.wav" to instrWav
            )
        )
    }

    private class RecordingUploadTarget(
        private val timeline: MutableList<String>
    ) : InstructionsUploadTarget {
        val uploadedAudioBytes = mutableListOf<ByteArray>()
        private var seq = 1

        override suspend fun resolveInboxFolderId(): String {
            timeline += "upload:resolveInbox"
            return "inbox-id"
        }

        override suspend fun uploadFile(parentId: String, fileName: String, mimeType: String, file: File): String {
            timeline += "upload:audio"
            uploadedAudioBytes += file.readBytes()
            return "audio-${seq++}"
        }

        override suspend fun uploadText(parentId: String, fileName: String, mimeType: String, content: String): String {
            timeline += "upload:meta"
            return "meta-${seq++}"
        }
    }

    private class InMemorySongsFolder(
        private val renameError: Throwable? = null,
        private val nameMangler: (String) -> String = { it },
        private val truncateWriteTo: Int? = null,
        private val timeline: MutableList<String>? = null
    ) : KoalaSongsFolder {

        private data class Stored(var name: String, var bytes: ByteArray, var mod: Long)
        private val docs = LinkedHashMap<String, Stored>()
        private var seq = 1
        private var modClock = 10_000L
        val operations = mutableListOf<String>()

        fun seed(name: String, bytes: ByteArray): String {
            val id = "seed-${seq++}"
            docs[id] = Stored(name, bytes.copyOf(), modClock++)
            return id
        }

        fun modifyByName(name: String, newBytes: ByteArray) {
            val entry = docs.values.first { it.name == name }
            entry.bytes = newBytes.copyOf()
            entry.mod = modClock++
        }

        fun names(): List<String> = docs.values.map { it.name }
        fun bytesByName(name: String): ByteArray = docs.values.first { it.name == name }.bytes

        override fun listChildren(): List<FolderEntry> = docs.map { (id, s) ->
            FolderEntry(id, s.name, KoalaSyncConstants.WRITE_MIME_TYPE, s.bytes.size.toLong(), s.mod, 0x46, false)
        }

        override fun openInputStream(documentId: String): InputStream =
            ByteArrayInputStream(docs.getValue(documentId).bytes)

        override fun createFile(name: String, mimeType: String): CreatedDocument {
            val actual = nameMangler(name)
            operations += "create:$actual"
            val id = "doc-${seq++}"
            docs[id] = Stored(actual, ByteArray(0), modClock++)
            return CreatedDocument(id, actual)
        }

        override fun write(documentId: String, input: InputStream): Long {
            val out = ByteArrayOutputStream()
            input.copyTo(out)
            val all = out.toByteArray()
            val stored = if (truncateWriteTo != null) all.copyOf(truncateWriteTo.coerceAtMost(all.size)) else all
            docs.getValue(documentId).apply {
                bytes = stored
                mod = modClock++
            }
            operations += "write:${stored.size}"
            return stored.size.toLong()
        }

        override fun reportedSize(documentId: String): Long? = docs[documentId]?.bytes?.size?.toLong()
        override fun readBackSize(documentId: String): Long = docs.getValue(documentId).bytes.size.toLong()
        override fun displayName(documentId: String): String? = docs[documentId]?.name
        override fun flags(documentId: String): Int = 0x46

        override fun rename(documentId: String, newName: String): String {
            renameError?.let { throw it }
            val actual = nameMangler(newName)
            docs.getValue(documentId).name = actual
            operations += "rename:$actual"
            timeline?.add("rename:$actual")
            return documentId
        }

        override fun delete(documentId: String) {
            val removed = docs.remove(documentId)
            val label = removed?.name ?: documentId
            operations += "delete:$label"
            timeline?.add("delete:$label")
        }
    }

    private class InMemorySongSource(
        initial: Map<String, Pair<String, ByteArray>>,
        private val reportedMd5Override: String? = null,
        private val timeline: MutableList<String>? = null
    ) : KoalaSongSource {
        val files = initial.toMutableMap()

        override suspend fun listSongs(): List<DriveSongFile> = files.map { (id, pair) ->
            val (name, bytes) = pair
            val md5 = reportedMd5Override ?: MessageDigest.getInstance("MD5")
                .digest(bytes).joinToString("") { "%02x".format(it) }
            DriveSongFile(id, name, bytes.size.toLong(), md5, "2026-12-22T12:00:00Z")
        }

        override suspend fun download(file: DriveSongFile, dest: File): Long {
            timeline?.add("download:${file.name}")
            val bytes = files.getValue(file.id).second
            dest.writeBytes(bytes)
            return bytes.size.toLong()
        }
    }

    private class MultiVersionSongSource(
        val entries: MutableList<Triple<String, String, Pair<ByteArray, String>>>
    ) : KoalaSongSource {
        override suspend fun listSongs(): List<DriveSongFile> = entries.map { (id, name, dataAndMod) ->
            val (bytes, modTime) = dataAndMod
            val md5 = MessageDigest.getInstance("MD5").digest(bytes).joinToString("") { "%02x".format(it) }
            DriveSongFile(id, name, bytes.size.toLong(), md5, modTime)
        }

        override suspend fun download(file: DriveSongFile, dest: File): Long {
            val bytes = entries.first { it.first == file.id }.third.first
            dest.writeBytes(bytes)
            return bytes.size.toLong()
        }
    }

    private class InMemoryRecordStore : SyncRecordStore {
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
