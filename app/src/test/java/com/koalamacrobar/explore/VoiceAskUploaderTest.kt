package com.koalamacrobar.explore

import com.koalamacrobar.service.CapturedScreenshot
import kotlinx.coroutines.test.runTest
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.io.IOException

class VoiceAskUploaderTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    @Test
    fun serializeAskMetadataMatchesRequiredSchemaAndFormatsDurations() {
        val json = VoiceAskJsonCodec.serializeAskMetadata(
            VoiceAskMetadata(
                createdAt = "2026-12-22T21:45:00Z",
                durationMs = 8_420L,
                appVersion = "v1.0.0 (build 39)"
            )
        )
        val obj = JSONObject(json)
        assertEquals("voice-ask", obj.getString("type"))
        assertEquals("2026-12-22T21:45:00Z", obj.getString("created_at"))
        assertEquals(8_420L, obj.getLong("duration_ms"))
        assertEquals("v1.0.0 (build 39)", obj.getString("app_version"))

        assertEquals("0:00", VoiceAskJsonCodec.formatDuration(0L))
        assertEquals("0:09", VoiceAskJsonCodec.formatDuration(9_500L))
        assertEquals("2:00", VoiceAskJsonCodec.formatDuration(120_000L))
        assertEquals("0:07 / 2:00", VoiceAskJsonCodec.formatElapsedWithCap(7_100L))
        assertEquals("2:00 / 2:00", VoiceAskJsonCodec.formatElapsedWithCap(150_000L))
    }

    @Test
    fun uploadsPromptAskJsonAndInitialScreenshotInOrderAndDeletesLocalAudio() = runTest {
        val audioFile = File(tempFolder.newFolder("audio"), "prompt.m4a").apply {
            writeBytes(byteArrayOf(0x00, 0x01, 0x02, 0x03, 0x04))
        }
        val drive = FakeVoiceAskDrive()
        val events = mutableListOf<String>()

        val uploader = VoiceAskUploader(
            drive = drive,
            screenshotCapture = { outFile ->
                events.add("capture")
                outFile.parentFile?.mkdirs()
                outFile.writeBytes(byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 0x01))
                Result.success(CapturedScreenshot(outFile, 1080, 2340))
            },
            tempDir = tempFolder.newFolder("shots"),
            appVersion = "v1.0.0",
            nowMs = { 1_797_996_872_000L },
            nowIso = { "2026-12-22T21:40:00Z" },
            sessionFolderNameFormatter = { "2026-12-22-2140" }
        )

        val outcome = uploader.upload(
            recording = VoiceAskRecording(
                audioFile = audioFile,
                durationMs = 5_400L,
                createdAtIso = "2026-12-22T21:39:55Z"
            ),
            bridgeFolderId = "bridge_root",
            onBeforeScreenshot = { events.add("hide_panel") },
            onAfterScreenshot = { events.add("show_panel") }
        )

        assertTrue("Expected Success, got $outcome", outcome is VoiceAskUploadOutcome.Success)
        val result = (outcome as VoiceAskUploadOutcome.Success).result
        assertEquals("2026-12-22-2140", result.sessionFolder.name)
        assertTrue(result.screenshotUploaded)
        assertEquals(1080, result.screenWidth)
        assertEquals(2340, result.screenHeight)

        // Panel hidden before screenshot and restored after.
        assertEquals(listOf("hide_panel", "capture", "show_panel"), events)

        // Upload order ensures audio & screenshot are ready before metadata files appear.
        assertEquals(
            listOf("prompt.m4a", "ask.json", "step-001.jpg", "step-001.json"),
            drive.uploadOrder
        )
        assertEquals("audio/mp4", drive.uploadedMimeTypes["prompt.m4a"])
        assertEquals("application/json", drive.uploadedMimeTypes["ask.json"])
        assertEquals("image/jpeg", drive.uploadedMimeTypes["step-001.jpg"])
        assertEquals("application/json", drive.uploadedMimeTypes["step-001.json"])

        val askJson = JSONObject(drive.uploadedTexts["ask.json"]!!)
        assertEquals("voice-ask", askJson.getString("type"))
        assertEquals("2026-12-22T21:39:55Z", askJson.getString("created_at"))
        assertEquals(5_400L, askJson.getLong("duration_ms"))
        assertEquals("v1.0.0", askJson.getString("app_version"))

        val step1Json = JSONObject(drive.uploadedTexts["step-001.json"]!!)
        assertEquals(1, step1Json.getInt("step"))
        assertEquals(1080, step1Json.getInt("screen_w"))
        assertEquals(2340, step1Json.getInt("screen_h"))
        assertEquals("voice-ask", step1Json.getString("last_action"))

        // Local audio is deleted once upload is confirmed.
        assertFalse("Local prompt.m4a should be cleaned up after confirmation", audioFile.exists())
    }

    @Test
    fun uploadFailureKeepsLocalAudioAndRetryResumesWithoutDuplicateFolderOrAudio() = runTest {
        val audioFile = File(tempFolder.newFolder("audio_retry"), "prompt.m4a").apply {
            writeBytes(byteArrayOf(1, 2, 3, 4, 5, 6))
        }
        val drive = FakeVoiceAskDrive(failUploadOnFileName = "ask.json")
        val uploader = VoiceAskUploader(
            drive = drive,
            screenshotCapture = { outFile ->
                outFile.parentFile?.mkdirs()
                outFile.writeBytes(byteArrayOf(7, 8, 9))
                Result.success(CapturedScreenshot(outFile, 1080, 2340))
            },
            tempDir = tempFolder.newFolder("shots_retry"),
            appVersion = "v1.0.0",
            nowIso = { "2026-12-22T21:41:00Z" },
            sessionFolderNameFormatter = { "2026-12-22-2141" }
        )

        val recording = VoiceAskRecording(
            audioFile = audioFile,
            durationMs = 4_200L,
            createdAtIso = "2026-12-22T21:40:55Z"
        )

        val firstOutcome = uploader.upload(recording = recording, bridgeFolderId = "bridge_root")
        assertTrue(firstOutcome is VoiceAskUploadOutcome.Failure)
        val failure = firstOutcome as VoiceAskUploadOutcome.Failure

        // Audio MUST remain on disk until upload confirms!
        assertTrue("Local audio must be preserved on upload failure", audioFile.exists())
        assertEquals(1, drive.createdSessionFolders.size)
        assertTrue(failure.retryState.audioUploaded)
        assertFalse(failure.retryState.askJsonUploaded)

        // Now clear simulated failure and retry with preserved retryState.
        drive.failUploadOnFileName = null
        val secondOutcome = uploader.upload(
            recording = recording,
            bridgeFolderId = "bridge_root",
            initialState = failure.retryState
        )

        assertTrue("Expected retry Success, got $secondOutcome", secondOutcome is VoiceAskUploadOutcome.Success)
        assertEquals(1, drive.createdSessionFolders.size)
        assertEquals(
            listOf("prompt.m4a", "ask.json", "step-001.jpg", "step-001.json"),
            drive.uploadOrder
        )
        assertFalse("Local audio should be deleted once retry confirms", audioFile.exists())
    }

    @Test
    fun fallsBackToDefaultExploreFolderIdWhenBridgeFolderNotConfigured() = runTest {
        val audioFile = File(tempFolder.newFolder("audio_fallback"), "prompt.m4a").apply {
            writeBytes(byteArrayOf(10, 20, 30))
        }
        val drive = FakeVoiceAskDrive()
        val uploader = VoiceAskUploader(
            drive = drive,
            screenshotCapture = null,
            tempDir = tempFolder.newFolder("shots_fallback"),
            appVersion = "v1.0.0",
            sessionFolderNameFormatter = { "2026-12-22-2142" }
        )

        val outcome = uploader.upload(
            recording = VoiceAskRecording(
                audioFile = audioFile,
                durationMs = 2_000L,
                createdAtIso = "2026-12-22T21:42:00Z"
            ),
            bridgeFolderId = null
        )

        assertTrue(outcome is VoiceAskUploadOutcome.Success)
        assertEquals(
            VoiceAskConstants.DEFAULT_EXPLORE_FOLDER_ID,
            drive.lastCreateSessionExploreFolderId
        )
    }

    @Test
    fun succeedsWithoutScreenshotWhenAccessibilityCaptureFails() = runTest {
        val audioFile = File(tempFolder.newFolder("audio_noshot"), "prompt.m4a").apply {
            writeBytes(byteArrayOf(1, 2, 3))
        }
        val drive = FakeVoiceAskDrive()
        val uploader = VoiceAskUploader(
            drive = drive,
            screenshotCapture = { Result.failure(IllegalStateException("Accessibility off")) },
            tempDir = tempFolder.newFolder("shots_noshot"),
            appVersion = "v1.0.0",
            sessionFolderNameFormatter = { "2026-12-22-2143" }
        )

        val outcome = uploader.upload(
            recording = VoiceAskRecording(
                audioFile = audioFile,
                durationMs = 3_000L,
                createdAtIso = "2026-12-22T21:43:00Z"
            ),
            bridgeFolderId = "bridge_root"
        )

        assertTrue(outcome is VoiceAskUploadOutcome.Success)
        val result = (outcome as VoiceAskUploadOutcome.Success).result
        assertFalse(result.screenshotUploaded)
        assertNull(result.screenWidth)
        assertNull(result.screenHeight)
        assertEquals(listOf("prompt.m4a", "ask.json"), drive.uploadOrder)
        assertFalse(audioFile.exists())
    }

    @Test
    fun failsCleanlyWhenAudioFileMissingOrEmpty() = runTest {
        val missingFile = File(tempFolder.newFolder("audio_missing"), "prompt.m4a")
        val drive = FakeVoiceAskDrive()
        val uploader = VoiceAskUploader(
            drive = drive,
            screenshotCapture = null,
            tempDir = tempFolder.newFolder("shots_missing"),
            appVersion = "v1.0.0"
        )

        val outcome = uploader.upload(
            recording = VoiceAskRecording(
                audioFile = missingFile,
                durationMs = 1_000L,
                createdAtIso = "2026-12-22T21:44:00Z"
            ),
            bridgeFolderId = "bridge_root"
        )

        assertTrue(outcome is VoiceAskUploadOutcome.Failure)
        assertTrue(drive.uploadOrder.isEmpty())
    }

    private class FakeVoiceAskDrive(
        var failUploadOnFileName: String? = null
    ) : ExploreDriveGateway {
        val createdSessionFolders = mutableListOf<DriveFolder>()
        val uploadOrder = mutableListOf<String>()
        val uploadedTexts = linkedMapOf<String, String>()
        val uploadedMimeTypes = linkedMapOf<String, String>()
        var lastCreateSessionExploreFolderId: String? = null

        override suspend fun listFolders(limit: Int): List<DriveFolder> = emptyList()
        override suspend fun getFolder(folderId: String): DriveFolder = DriveFolder(folderId, "folder")

        override suspend fun findOrCreateFolder(name: String, parentId: String?): DriveFolder =
            DriveFolder("explore_under_$parentId", name)

        override suspend fun createUniqueSessionFolder(
            exploreFolderId: String,
            baseName: String
        ): DriveFolder {
            lastCreateSessionExploreFolderId = exploreFolderId
            val folder = DriveFolder("session_${createdSessionFolders.size + 1}", baseName)
            createdSessionFolders.add(folder)
            return folder
        }

        override suspend fun uploadFile(
            parentId: String,
            fileName: String,
            mimeType: String,
            file: File
        ): String {
            if (failUploadOnFileName == fileName) {
                throw IOException("Simulated network drop uploading $fileName")
            }
            uploadOrder.add(fileName)
            uploadedMimeTypes[fileName] = mimeType
            return "file_$fileName"
        }

        override suspend fun uploadText(
            parentId: String,
            fileName: String,
            mimeType: String,
            content: String
        ): String {
            if (failUploadOnFileName == fileName) {
                throw IOException("Simulated network drop uploading $fileName")
            }
            uploadOrder.add(fileName)
            uploadedTexts[fileName] = content
            uploadedMimeTypes[fileName] = mimeType
            return "file_$fileName"
        }

        override suspend fun findFileByName(parentId: String, fileName: String): DriveFileRef? = null
        override suspend fun downloadText(fileId: String): String = ""
    }
}
