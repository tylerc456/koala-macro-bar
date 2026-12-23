package com.koalamacrobar.overlay

import com.koalamacrobar.explore.DriveAuthException
import com.koalamacrobar.explore.DriveFileRef
import com.koalamacrobar.explore.DriveFolder
import com.koalamacrobar.explore.ExploreDriveGateway
import com.koalamacrobar.explore.VoiceAskRecording
import com.koalamacrobar.explore.VoiceAskUploader
import com.koalamacrobar.relay.RelayBundleUploader
import com.koalamacrobar.relay.RelayUploadResult
import com.koalamacrobar.service.CapturedScreenshot
import com.koalamacrobar.sync.HandoffCapture
import com.koalamacrobar.sync.HandoffRecord
import com.koalamacrobar.sync.InstructionsUploadTarget
import kotlinx.coroutines.test.runTest
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.io.IOException

class InstructionsPadUploaderTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    @Test
    fun uploadsToBothExploreSessionAndInstructionsInboxThenDeletesLocalAudio() = runTest {
        val audioFile = File(tempFolder.newFolder("rec"), "prompt.m4a").apply {
            writeBytes(byteArrayOf(10, 20, 30, 40, 50))
        }
        val drive = FakeExploreDrive()
        val inbox = FakeInboxTarget()
        val uploader = createUploader(drive, inbox)

        val outcome = uploader.upload(
            recording = VoiceAskRecording(
                audioFile = audioFile,
                durationMs = 6_250L,
                createdAtIso = "2026-12-23T02:10:00Z"
            ),
            bridgeFolderId = "bridge_1"
        )

        assertTrue("Expected Success, got $outcome", outcome is InstructionsPadUploadOutcome.Success)
        val result = (outcome as InstructionsPadUploadOutcome.Success).result
        assertEquals("2026-12-23-0210", result.voiceAskResult.sessionFolder.name)
        assertEquals("file_1", result.voiceAskResult.audioFileId)
        assertEquals("instructions-pad-20261223-021000.m4a", result.inboxAudioFileName)
        assertEquals("inbox_audio_1", result.inboxAudioFileId)
        assertEquals("2026-12-23T02:10:00Z", result.uploadedAtIso)

        // Explore session got prompt.m4a + ask.json + screenshot
        assertEquals(
            listOf("prompt.m4a", "ask.json", "step-001.jpg", "step-001.json"),
            drive.uploadedNames
        )
        // instructions-inbox got audio copy + metadata JSON referencing the Explore session
        assertEquals(listOf("instructions-pad-20261223-021000.m4a"), inbox.uploadedFiles)
        assertEquals(listOf("instructions-pad-20261223-021000.json"), inbox.uploadedTexts.keys.toList())
        val meta = JSONObject(inbox.uploadedTexts["instructions-pad-20261223-021000.json"]!!)
        assertEquals("instructions_pad", meta.getString("source"))
        assertEquals("m4a", meta.getString("upload_kind"))
        assertEquals("2026-12-23-0210", meta.getString("explore_session"))
        assertEquals(6_250L, meta.getLong("duration_ms"))
        assertEquals(5L, meta.getLong("audio_size"))

        // Local audio cleaned up only after both succeeded
        assertFalse(audioFile.exists())
    }

    @Test
    fun inboxFailurePreservesLocalAudioAndRetrySkipsExploreDuplicate() = runTest {
        val audioFile = File(tempFolder.newFolder("rec_retry"), "prompt.m4a").apply {
            writeBytes(byteArrayOf(1, 2, 3, 4, 5, 6, 7))
        }
        val drive = FakeExploreDrive()
        val inbox = FakeInboxTarget(failFileUpload = true)
        val uploader = createUploader(drive, inbox)
        val recording = VoiceAskRecording(
            audioFile = audioFile,
            durationMs = 4_000L,
            createdAtIso = "2026-12-23T02:10:00Z"
        )

        val first = uploader.upload(recording = recording, bridgeFolderId = "bridge_1")
        assertTrue("Expected Failure on inbox error, got $first", first is InstructionsPadUploadOutcome.Failure)
        val failure = first as InstructionsPadUploadOutcome.Failure
        assertFalse(failure.isAuthError)
        assertTrue("Original audio must remain intact on inbox failure", audioFile.exists())
        assertEquals(1, drive.createdSessionCount)

        // Retry with fixed inbox: Explore upload must NOT re-run
        inbox.failFileUpload = false
        val second = uploader.upload(
            recording = recording,
            bridgeFolderId = "bridge_1",
            initialState = failure.retryState
        )
        assertTrue("Expected Success on retry, got $second", second is InstructionsPadUploadOutcome.Success)
        assertEquals("Explore session must not be duplicated on retry", 1, drive.createdSessionCount)
        assertEquals(1, inbox.uploadedFiles.size)
        assertEquals(1, inbox.uploadedTexts.size)
        assertFalse("Original audio deleted after retry succeeds", audioFile.exists())
    }

    @Test
    fun inboxAuthExceptionSetsAuthErrorFlagAndKeepsAudio() = runTest {
        val audioFile = File(tempFolder.newFolder("rec_auth"), "prompt.m4a").apply {
            writeBytes(byteArrayOf(9, 8, 7))
        }
        val drive = FakeExploreDrive()
        val inbox = FakeInboxTarget(throwAuthError = true)
        val uploader = createUploader(drive, inbox)

        val outcome = uploader.upload(
            recording = VoiceAskRecording(
                audioFile = audioFile,
                durationMs = 2_000L,
                createdAtIso = "2026-12-23T02:10:00Z"
            ),
            bridgeFolderId = "bridge_1"
        )

        assertTrue(outcome is InstructionsPadUploadOutcome.Failure)
        assertTrue((outcome as InstructionsPadUploadOutcome.Failure).isAuthError)
        assertTrue(audioFile.exists())
    }

    @Test
    fun relaySuccessSkipsDriveAndReturnsBundleId() = runTest {
        val audioFile = File(tempFolder.newFolder("rec_relay"), "prompt.m4a").apply {
            writeBytes(byteArrayOf(1, 2, 3))
        }
        val drive = FakeExploreDrive()
        val inbox = FakeInboxTarget()
        val relay = FakeRelay()
        val outcome = createUploader(drive, inbox, relay).upload(
            recording = VoiceAskRecording(audioFile, 3_000L, "2026-12-23T02:10:00Z"),
            bridgeFolderId = "bridge_1"
        )
        assertTrue(outcome is InstructionsPadUploadOutcome.Success)
        val result = (outcome as InstructionsPadUploadOutcome.Success).result
        assertEquals("relay-bundle-1", result.relayBundleId)
        assertEquals(1, relay.uploadCount)
        assertEquals(0, drive.createdSessionCount)
        assertTrue(inbox.uploadedFiles.isEmpty())
        assertFalse(audioFile.exists())
    }

    @Test
    fun relayFailureFallsBackToDrive() = runTest {
        val audioFile = File(tempFolder.newFolder("rec_relay_fb"), "prompt.m4a").apply {
            writeBytes(byteArrayOf(4, 5, 6))
        }
        val drive = FakeExploreDrive()
        val inbox = FakeInboxTarget()
        val relay = FakeRelay(fail = true)
        val outcome = createUploader(drive, inbox, relay).upload(
            recording = VoiceAskRecording(audioFile, 3_000L, "2026-12-23T02:10:00Z"),
            bridgeFolderId = "bridge_1"
        )
        assertTrue(outcome is InstructionsPadUploadOutcome.Success)
        val result = (outcome as InstructionsPadUploadOutcome.Success).result
        assertEquals(null, result.relayBundleId)
        assertEquals(1, relay.uploadCount)
        assertEquals(1, drive.createdSessionCount)
        assertEquals(1, inbox.uploadedFiles.size)
        assertFalse(audioFile.exists())
    }

    private class FakeRelay(private val fail: Boolean = false) : RelayBundleUploader {
        var uploadCount = 0
        var lastMetadataJson: String? = null
        var lastBundleEntries: List<String> = emptyList()
        override suspend fun uploadBundle(bundleFile: File, metadataJson: String): RelayUploadResult {
            uploadCount++
            lastMetadataJson = metadataJson
            lastBundleEntries = java.util.zip.ZipFile(bundleFile).use { zip ->
                zip.entries().toList().map { it.name }
            }
            if (fail) throw IOException("Simulated relay outage")
            assertTrue(bundleFile.exists() && bundleFile.length() > 0L)
            return RelayUploadResult("relay-bundle-1", bundleFile.length())
        }

        override suspend fun isResultReady(bundleId: String): Boolean = false
    }

    @Test
    fun layoutCleanupUploadsSongAndMetadataWithoutAudio() = runTest {
        val drive = FakeExploreDrive()
        val inbox = FakeInboxTarget()
        val songFile = File(tempFolder.newFolder("handoff"), "My Song.koala").apply {
            writeBytes(byteArrayOf(1, 2, 3))
        }
        val uploader = InstructionsPadUploader(
            voiceAskUploader = VoiceAskUploader(
                drive = drive,
                screenshotCapture = { Result.failure(IllegalStateException("unused")) },
                tempDir = tempFolder.newFolder("shots_cleanup"),
                appVersion = "v1.0.0",
                nowMs = { 1_797_991_800_000L },
                nowIso = { "2026-12-23T02:10:00Z" },
                sessionFolderNameFormatter = { "2026-12-23-0210" }
            ),
            inboxTarget = inbox,
            tempDir = tempFolder.newFolder("pad_tmp_cleanup"),
            deviceName = "Pixel Test",
            appVersion = "v1.0.0",
            nowMs = { 1_797_991_800_000L },
            captureCurrentSong = {
                HandoffCapture(
                    HandoffRecord("My Song.koala", "doc1", 1L, "md5", 3L),
                    songFile
                )
            }
        )
        val outcome = uploader.uploadLayoutCleanup()
        assertTrue("Expected Success, got $outcome", outcome is LayoutCleanupUploadOutcome.Success)
        val result = (outcome as LayoutCleanupUploadOutcome.Success).result
        assertEquals("My Song.koala", result.handoffSongName)
        assertEquals("layout-cleanup-20261223-021000.json", result.metadataFileName)
        assertEquals(1, inbox.uploadedFiles.size)
        assertTrue(inbox.uploadedFiles.single().endsWith("My Song.koala"))
        val meta = JSONObject(inbox.uploadedTexts[result.metadataFileName]!!)
        assertEquals("layout_cleanup", meta.getString("instruction_type"))
        assertEquals("My Song.koala", meta.getString("publish_back_as"))
        assertFalse(meta.has("audio_file"))
        assertEquals(0, drive.createdSessionCount)
    }

    @Test
    fun layoutCleanupMetadataSerialization() {
        val meta = JSONObject(
            InstructionsPadUploader.serializeLayoutCleanupMetadata(
                createdAtIso = "2026-12-23T02:10:00Z",
                uploadedAtIso = "2026-12-23T02:10:00Z",
                device = "Pixel",
                appVersion = "v1",
                handoffSongName = "Beat.koala",
                handoffSongFile = "handoff-x-Beat.koala"
            )
        )
        assertEquals("layout_cleanup", meta.getString("instruction_type"))
        assertEquals("Beat.koala", meta.getString("handoff_song_name"))
    }

    @Test
    fun textInstructionRelaySuccessSkipsDriveNoAudio() = runTest {
        val drive = FakeExploreDrive()
        val inbox = FakeInboxTarget()
        val relay = FakeRelay()
        val songFile = File(tempFolder.newFolder("handoff_text"), "Beat.koala").apply {
            writeBytes(byteArrayOf(1, 2, 3))
        }
        val uploader = InstructionsPadUploader(
            voiceAskUploader = VoiceAskUploader(
                drive = drive,
                screenshotCapture = { Result.failure(IllegalStateException("unused")) },
                tempDir = tempFolder.newFolder("shots_text"),
                appVersion = "v1.0.0",
                nowMs = { 1_797_991_800_000L },
                nowIso = { "2026-12-23T02:10:00Z" },
                sessionFolderNameFormatter = { "2026-12-23-0210" }
            ),
            inboxTarget = inbox,
            tempDir = tempFolder.newFolder("pad_tmp_text"),
            deviceName = "Pixel Test",
            appVersion = "v1.0.0",
            nowMs = { 1_797_991_800_000L },
            captureCurrentSong = {
                HandoffCapture(HandoffRecord("Beat.koala", "doc1", 1L, "md5", 3L), songFile)
            },
            relayUploaderProvider = { relay }
        )
        val outcome = uploader.uploadTextInstruction("  Add a gritty bassline  ")
        assertTrue("Expected Success, got $outcome", outcome is LayoutCleanupUploadOutcome.Success)
        val result = (outcome as LayoutCleanupUploadOutcome.Success).result
        assertEquals("relay-bundle-1", result.relayBundleId)
        assertEquals("Beat.koala", result.handoffSongName)
        assertTrue(inbox.uploadedFiles.isEmpty() && inbox.uploadedTexts.isEmpty())
        assertEquals(0, drive.createdSessionCount)
        val meta = JSONObject(relay.lastMetadataJson!!)
        assertEquals("text", meta.getString("instruction_type"))
        assertEquals("Add a gritty bassline", meta.getString("instruction_text"))
        assertFalse(meta.has("audio_file"))
        assertTrue(relay.lastBundleEntries.contains("metadata.json"))
        assertTrue(relay.lastBundleEntries.none { it.endsWith(".m4a") })
        assertTrue(relay.lastBundleEntries.any { it.endsWith("Beat.koala") })
    }

    @Test
    fun textInstructionRelayFailureFallsBackToDrive() = runTest {
        val drive = FakeExploreDrive()
        val inbox = FakeInboxTarget()
        val relay = FakeRelay(fail = true)
        val songFile = File(tempFolder.newFolder("handoff_text_fb"), "Beat.koala").apply {
            writeBytes(byteArrayOf(1, 2, 3))
        }
        val uploader = InstructionsPadUploader(
            voiceAskUploader = VoiceAskUploader(
                drive = drive,
                screenshotCapture = { Result.failure(IllegalStateException("unused")) },
                tempDir = tempFolder.newFolder("shots_text_fb"),
                appVersion = "v1.0.0",
                nowMs = { 1_797_991_800_000L },
                nowIso = { "2026-12-23T02:10:00Z" },
                sessionFolderNameFormatter = { "2026-12-23-0210" }
            ),
            inboxTarget = inbox,
            tempDir = tempFolder.newFolder("pad_tmp_text_fb"),
            deviceName = "Pixel Test",
            appVersion = "v1.0.0",
            nowMs = { 1_797_991_800_000L },
            captureCurrentSong = {
                HandoffCapture(HandoffRecord("Beat.koala", "doc1", 1L, "md5", 3L), songFile)
            },
            relayUploaderProvider = { relay }
        )
        val outcome = uploader.uploadTextInstruction("Keep drums, add chords")
        assertTrue("Expected Success, got $outcome", outcome is LayoutCleanupUploadOutcome.Success)
        val result = (outcome as LayoutCleanupUploadOutcome.Success).result
        assertEquals(null, result.relayBundleId)
        assertEquals("text-instruction-20261223-021000.json", result.metadataFileName)
        assertEquals(1, inbox.uploadedFiles.size)
        val meta = JSONObject(inbox.uploadedTexts[result.metadataFileName]!!)
        assertEquals("text", meta.getString("instruction_type"))
        assertEquals("Keep drums, add chords", meta.getString("instruction_text"))
    }

    @Test
    fun textInstructionBlankRejected() = runTest {
        val outcome = createUploader(FakeExploreDrive(), FakeInboxTarget())
            .uploadTextInstruction("   ")
        assertTrue(outcome is LayoutCleanupUploadOutcome.Failure)
    }

    private fun createUploader(
        drive: FakeExploreDrive,
        inbox: FakeInboxTarget,
        relay: RelayBundleUploader? = null
    ): InstructionsPadUploader {
        // 2026-12-23T02:10:00Z in epoch ms
        val fixedEpochMs = 1_798_013_400_000L - 6 * 3_600_000L
        val voiceAskUploader = VoiceAskUploader(
            drive = drive,
            screenshotCapture = { outFile ->
                outFile.parentFile?.mkdirs()
                outFile.writeBytes(byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 0x01))
                Result.success(CapturedScreenshot(outFile, 1080, 2340))
            },
            tempDir = tempFolder.newFolder("shots_${System.nanoTime()}"),
            appVersion = "v1.0.0",
            nowMs = { fixedEpochMs },
            nowIso = { "2026-12-23T02:10:00Z" },
            sessionFolderNameFormatter = { "2026-12-23-0210" }
        )
        return InstructionsPadUploader(
            voiceAskUploader = voiceAskUploader,
            inboxTarget = inbox,
            tempDir = tempFolder.newFolder("pad_tmp_${System.nanoTime()}"),
            deviceName = "Pixel Test",
            appVersion = "v1.0.0",
            nowMs = { 1_797_991_800_000L }, // 2026-12-23T02:10:00Z
            relayUploaderProvider = relay?.let { { it } }
        )
    }

    private class FakeExploreDrive : ExploreDriveGateway {
        var createdSessionCount = 0
        val uploadedNames = mutableListOf<String>()

        override suspend fun listFolders(limit: Int): List<DriveFolder> = emptyList()
        override suspend fun getFolder(folderId: String): DriveFolder = DriveFolder(folderId, "Agent Bridge")
        override suspend fun findOrCreateFolder(name: String, parentId: String?): DriveFolder =
            DriveFolder("folder_$name", name)

        override suspend fun createUniqueSessionFolder(exploreFolderId: String, baseName: String): DriveFolder {
            createdSessionCount++
            return DriveFolder("sess_$createdSessionCount", baseName)
        }

        override suspend fun uploadFile(
            parentId: String,
            fileName: String,
            mimeType: String,
            file: File
        ): String {
            uploadedNames += fileName
            return "file_${uploadedNames.size}"
        }

        override suspend fun uploadText(
            parentId: String,
            fileName: String,
            mimeType: String,
            content: String
        ): String {
            uploadedNames += fileName
            return "text_${uploadedNames.size}"
        }

        override suspend fun findFileByName(parentId: String, fileName: String): DriveFileRef? = null
        override suspend fun downloadText(fileId: String): String = ""
    }

    private class FakeInboxTarget(
        var failFileUpload: Boolean = false,
        var throwAuthError: Boolean = false
    ) : InstructionsUploadTarget {
        val uploadedFiles = mutableListOf<String>()
        val uploadedTexts = linkedMapOf<String, String>()

        override suspend fun resolveInboxFolderId(): String {
            if (throwAuthError) throw DriveAuthException("Token expired")
            return "inbox_folder_1"
        }

        override suspend fun uploadFile(
            parentId: String,
            fileName: String,
            mimeType: String,
            file: File
        ): String {
            if (throwAuthError) throw DriveAuthException("Token expired")
            if (failFileUpload) throw IOException("Simulated inbox network error")
            uploadedFiles += fileName
            return "inbox_audio_${uploadedFiles.size}"
        }

        override suspend fun uploadText(
            parentId: String,
            fileName: String,
            mimeType: String,
            content: String
        ): String {
            uploadedTexts[fileName] = content
            return "inbox_meta_${uploadedTexts.size}"
        }
    }
}
