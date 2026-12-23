package com.koalamacrobar.explore

import com.koalamacrobar.service.CapturedScreenshot
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.io.IOException

@OptIn(ExperimentalCoroutinesApi::class)
class VoiceAskCoordinatorTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    @Test
    fun showsNeedsMicPermissionWithoutStartingRecorder() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val recorder = FakeVoiceRecorder()
        val coordinator = createCoordinator(
            dispatcher = dispatcher,
            recorder = recorder,
            hasMicPermission = { false }
        )

        coordinator.openAndStartRecording()

        assertTrue(coordinator.state.value is VoiceAskPanelState.NeedsMicPermission)
        assertEquals(0, recorder.startCount)
        coordinator.destroy()
    }

    @Test
    fun showsNeedsDriveSetupWhenNotSignedIn() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val recorder = FakeVoiceRecorder()
        val coordinator = createCoordinator(
            dispatcher = dispatcher,
            recorder = recorder,
            isDriveConfigured = { false }
        )

        coordinator.openAndStartRecording()

        assertTrue(coordinator.state.value is VoiceAskPanelState.NeedsDriveSetup)
        assertEquals(0, recorder.startCount)
        coordinator.destroy()
    }

    @Test
    fun recordsStopsUploadsConfirmsExploreHandoffAndAutoDismisses() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val recorder = FakeVoiceRecorder(recordedDurationMs = 4_500L)
        val drive = FakeCoordinatorDrive()
        var micFgsAcquired = 0
        var micFgsReleased = 0
        var confirmedResult: VoiceAskUploadResult? = null

        val coordinator = createCoordinator(
            dispatcher = dispatcher,
            recorder = recorder,
            drive = drive,
            onAcquireMicForeground = {
                micFgsAcquired++
                Result.success(Unit)
            },
            onReleaseMicForeground = { micFgsReleased++ },
            onUploadConfirmed = { confirmedResult = it }
        )

        coordinator.openAndStartRecording()
        assertTrue(coordinator.state.value is VoiceAskPanelState.Recording)
        assertEquals(1, micFgsAcquired)
        assertEquals(1, recorder.startCount)

        coordinator.stopAndSend()
        advanceUntilIdle()

        assertEquals(1, micFgsReleased)
        assertEquals("2026-12-22-2150", confirmedResult?.sessionFolder?.name)
        assertTrue(confirmedResult?.screenshotUploaded == true)
        // Auto-dismissed after sent delay
        assertEquals(VoiceAskPanelState.Hidden, coordinator.state.value)
        assertFalse(coordinator.pendingAudioFile().exists())
        coordinator.destroy()
    }

    @Test
    fun autoStopsAtTwoMinuteCapAndAllowsSend() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        var fakeClockMs = 1_000L
        val recorder = FakeVoiceRecorder(recordedDurationMs = 120_000L)
        var micFgsReleased = 0
        var confirmedResult: VoiceAskUploadResult? = null

        val coordinator = createCoordinator(
            dispatcher = dispatcher,
            recorder = recorder,
            onReleaseMicForeground = { micFgsReleased++ },
            onUploadConfirmed = { confirmedResult = it },
            nowMs = { fakeClockMs },
            sleepFn = { ms -> fakeClockMs += ms },
            maxRecordingDurationMs = 1_000L,
            timerTickMs = 500L
        )

        coordinator.openAndStartRecording()
        advanceUntilIdle()

        // Timer auto-stopped at max duration and released microphone FGS immediately.
        assertTrue(
            "Expected Recorded state after auto-stop, got ${coordinator.state.value}",
            coordinator.state.value is VoiceAskPanelState.Recorded
        )
        assertEquals(1, micFgsReleased)
        assertTrue(coordinator.pendingAudioFile().exists())

        // User taps Send -> uploads the auto-stopped recording.
        coordinator.stopAndSend()
        advanceUntilIdle()

        assertEquals("2026-12-22-2150", confirmedResult?.sessionFolder?.name)
        assertEquals(VoiceAskPanelState.Hidden, coordinator.state.value)
        coordinator.destroy()
    }

    @Test
    fun uploadFailureRetainsLocalAudioAndRetrySucceeds() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val recorder = FakeVoiceRecorder(recordedDurationMs = 3_200L)
        val drive = FakeCoordinatorDrive(failNextUpload = true)
        var confirmedCount = 0

        val coordinator = createCoordinator(
            dispatcher = dispatcher,
            recorder = recorder,
            drive = drive,
            onUploadConfirmed = { confirmedCount++ }
        )

        coordinator.openAndStartRecording()
        coordinator.stopAndSend()
        advanceUntilIdle()

        assertTrue(coordinator.state.value is VoiceAskPanelState.UploadError)
        assertEquals(0, confirmedCount)
        assertTrue(
            "Audio file must stay on disk after failed upload",
            coordinator.pendingAudioFile().exists()
        )

        // Retry now succeeds without re-recording.
        drive.failNextUpload = false
        coordinator.retry()
        advanceUntilIdle()

        assertEquals(1, confirmedCount)
        assertEquals(1, recorder.startCount)
        assertEquals(VoiceAskPanelState.Hidden, coordinator.state.value)
        assertFalse(coordinator.pendingAudioFile().exists())
        coordinator.destroy()
    }

    @Test
    fun cancelStopsRecordingReleasesMicAndDeletesLocalFile() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val recorder = FakeVoiceRecorder()
        var micFgsReleased = 0

        val coordinator = createCoordinator(
            dispatcher = dispatcher,
            recorder = recorder,
            onReleaseMicForeground = { micFgsReleased++ }
        )

        coordinator.openAndStartRecording()
        assertTrue(coordinator.pendingAudioFile().exists())

        coordinator.cancel()

        assertEquals(VoiceAskPanelState.Hidden, coordinator.state.value)
        assertTrue(recorder.cancelled)
        assertEquals(1, micFgsReleased)
        assertFalse(coordinator.pendingAudioFile().exists())
        coordinator.destroy()
    }

    @Test
    fun recorderOnAutoStopCallbackTransitionsToRecordedAndPreservesAudio() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val recorder = FakeVoiceRecorder(recordedDurationMs = 120_000L)
        var micFgsReleased = 0

        val coordinator = createCoordinator(
            dispatcher = dispatcher,
            recorder = recorder,
            onReleaseMicForeground = { micFgsReleased++ }
        )

        coordinator.openAndStartRecording()
        assertTrue(coordinator.state.value is VoiceAskPanelState.Recording)

        recorder.triggerAutoStop()
        advanceUntilIdle()

        assertTrue(coordinator.state.value is VoiceAskPanelState.Recorded)
        assertEquals(1, micFgsReleased)
        assertTrue(coordinator.pendingAudioFile().exists())
        coordinator.destroy()
    }

    @Test
    fun fgsPromotionSecurityExceptionSurfacesRecordingErrorWithoutCrash() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val recorder = FakeVoiceRecorder()

        val coordinator = createCoordinator(
            dispatcher = dispatcher,
            recorder = recorder,
            onAcquireMicForeground = {
                Result.failure(SecurityException("Background microphone FGS blocked"))
            }
        )

        coordinator.openAndStartRecording()

        val state = coordinator.state.value
        assertTrue(state is VoiceAskPanelState.RecordingError)
        assertTrue((state as VoiceAskPanelState.RecordingError).message.contains("Background microphone"))
        assertEquals(0, recorder.startCount)
        coordinator.destroy()
    }

    private fun kotlinx.coroutines.test.TestScope.createCoordinator(
        dispatcher: kotlinx.coroutines.CoroutineDispatcher,
        recorder: FakeVoiceRecorder,
        drive: FakeCoordinatorDrive = FakeCoordinatorDrive(),
        hasMicPermission: () -> Boolean = { true },
        isDriveConfigured: () -> Boolean = { true },
        onAcquireMicForeground: () -> Result<Unit> = { Result.success(Unit) },
        onReleaseMicForeground: () -> Unit = {},
        onUploadConfirmed: (VoiceAskUploadResult) -> Unit = {},
        nowMs: () -> Long = { 1_000L },
        sleepFn: suspend (Long) -> Unit = { kotlinx.coroutines.delay(it) },
        maxRecordingDurationMs: Long = VoiceAskConstants.MAX_RECORDING_DURATION_MS,
        timerTickMs: Long = VoiceAskConstants.TIMER_TICK_INTERVAL_MS
    ): VoiceAskCoordinator {
        val uploader = VoiceAskUploader(
            drive = drive,
            screenshotCapture = { outFile ->
                outFile.parentFile?.mkdirs()
                outFile.writeBytes(byteArrayOf(1, 2, 3))
                Result.success(CapturedScreenshot(outFile, 1080, 2340))
            },
            tempDir = tempFolder.newFolder("coord_shots_${System.nanoTime()}"),
            appVersion = "v1.0.0",
            nowMs = nowMs,
            nowIso = { "2026-12-22T21:50:00Z" },
            sessionFolderNameFormatter = { "2026-12-22-2150" }
        )

        return VoiceAskCoordinator(
            scope = this,
            recorder = recorder,
            uploader = uploader,
            storageDir = tempFolder.newFolder("coord_audio_${System.nanoTime()}"),
            hasMicPermission = hasMicPermission,
            isDriveConfigured = isDriveConfigured,
            getBridgeFolderId = { "bridge_root" },
            onAcquireMicForeground = onAcquireMicForeground,
            onReleaseMicForeground = onReleaseMicForeground,
            onUploadConfirmed = onUploadConfirmed,
            ioDispatcher = dispatcher,
            nowMs = nowMs,
            nowIso = { "2026-12-22T21:50:00Z" },
            sleepFn = sleepFn,
            maxRecordingDurationMs = maxRecordingDurationMs,
            timerTickMs = timerTickMs,
            sentDismissDelayMs = 100L
        )
    }

    private class FakeVoiceRecorder(
        private val recordedDurationMs: Long = 2_500L
    ) : VoiceRecorder {
        override var isRecording: Boolean = false
        var startCount: Int = 0
        var cancelled: Boolean = false
        private var currentFile: File? = null
        private var autoStopCallback: (() -> Unit)? = null

        override fun start(
            outputFile: File,
            maxDurationMs: Long,
            onAutoStop: () -> Unit,
            onError: (String) -> Unit
        ): Result<Unit> {
            startCount++
            outputFile.parentFile?.mkdirs()
            outputFile.writeBytes(byteArrayOf(0x11, 0x22, 0x33, 0x44))
            currentFile = outputFile
            autoStopCallback = onAutoStop
            isRecording = true
            return Result.success(Unit)
        }

        fun triggerAutoStop() {
            autoStopCallback?.invoke()
        }

        override fun stop(): Result<Long> {
            isRecording = false
            return Result.success(recordedDurationMs)
        }

        override fun cancel() {
            isRecording = false
            cancelled = true
            currentFile?.delete()
        }

        override fun release() {
            isRecording = false
        }
    }

    private class FakeCoordinatorDrive(
        var failNextUpload: Boolean = false
    ) : ExploreDriveGateway {
        override suspend fun listFolders(limit: Int): List<DriveFolder> = emptyList()
        override suspend fun getFolder(folderId: String): DriveFolder = DriveFolder(folderId, "folder")
        override suspend fun findOrCreateFolder(name: String, parentId: String?): DriveFolder =
            DriveFolder("explore_id", name)

        override suspend fun createUniqueSessionFolder(
            exploreFolderId: String,
            baseName: String
        ): DriveFolder = DriveFolder("session_id", baseName)

        override suspend fun uploadFile(
            parentId: String,
            fileName: String,
            mimeType: String,
            file: File
        ): String {
            if (failNextUpload) {
                throw IOException("Offline")
            }
            return "file_$fileName"
        }

        override suspend fun uploadText(
            parentId: String,
            fileName: String,
            mimeType: String,
            content: String
        ): String {
            if (failNextUpload) {
                throw IOException("Offline")
            }
            return "file_$fileName"
        }

        override suspend fun findFileByName(parentId: String, fileName: String): DriveFileRef? = null
        override suspend fun downloadText(fileId: String): String = ""
    }
}
