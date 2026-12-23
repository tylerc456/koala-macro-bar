package com.koalamacrobar.overlay

import com.koalamacrobar.explore.DriveFolder
import com.koalamacrobar.explore.EmailWakePingPayload
import com.koalamacrobar.explore.EmailWakePingSender
import com.koalamacrobar.explore.VoiceAskRecording
import com.koalamacrobar.explore.VoiceAskUploadResult
import com.koalamacrobar.explore.VoiceRecorder
import com.koalamacrobar.explore.WakePingOutcome
import com.koalamacrobar.sync.DriveSongFile
import com.koalamacrobar.sync.SyncedSongRecord
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.delay
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

@OptIn(ExperimentalCoroutinesApi::class)
class InstructionsPadControllerTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    @Test
    fun fullLoopIdleSyncRecordUploadWorkingReadyReloadBackToIdle() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val recorder = FakePadRecorder(durationMs = 5_200L, amplitude = 16_000)
        val uploader = FakePadUploader()
        var currentDriveSongs = listOf(song("Beat1.koala", id = "d1", size = 1000, md5 = "aaa"))
        val syncedRecords = mutableListOf(synced("Beat1.koala", driveId = "d1", size = 1000, md5 = "aaa"))
        var preRecordSyncCalls = 0
        var readySyncCalls = 0
        var exploreStarted = 0
        var exploreStopped = 0
        var micAcquired = 0
        var micReleased = 0

        val controller = createController(
            dispatcher = dispatcher,
            recorder = recorder,
            uploader = uploader,
            runPreRecordSync = {
                preRecordSyncCalls++
                PadSyncOutcome.Succeeded
            },
            runReadySyncAndReload = { onPhase ->
                readySyncCalls++
                onPhase("Reloading Beat1…", true)
                syncedRecords.clear()
                syncedRecords += synced("Beat1.koala", driveId = "d1", size = 2000, md5 = "bbb")
                PadReadySyncOutcome.Succeeded("1 replaced • Reloaded Beat1")
            },
            listDriveSongs = { Result.success(currentDriveSongs) },
            getSyncedRecords = { syncedRecords.toList() },
            onAcquireMicForeground = {
                micAcquired++
                Result.success(Unit)
            },
            onReleaseMicForeground = { micReleased++ },
            onStartExplorePolling = { exploreStarted++ },
            onStopExplorePolling = { exploreStopped++ },
            pollIntervalMs = 30_000L,
            recordingTickMs = 200L
        )

        // 1. Starts in INSTRUCTIONS idle
        assertEquals(InstructionsPadState.Idle, controller.state.value)

        // 2. Tap in IDLE -> pre-record sync -> RECORDING
        controller.onPadTapped()
        runCurrent()
        assertEquals(1, preRecordSyncCalls)
        assertEquals(1, micAcquired)
        assertEquals(1, recorder.startCount)
        assertTrue("Expected Recording, got ${controller.state.value}", controller.state.value is InstructionsPadState.Recording)

        // Advance one recording tick to verify elapsed + amplitude update
        advanceTimeBy(250L)
        runCurrent()
        val recState = controller.state.value as InstructionsPadState.Recording
        assertTrue("Expected non-zero amplitude", recState.amplitude > 0f)

        // 3. Tap in RECORDING -> stops recording -> uploads -> starts Explore -> WORKING
        controller.onPadTapped()
        runCurrent()
        assertEquals(1, micReleased)
        assertEquals(1, uploader.uploadCalls)
        assertEquals(1, exploreStarted)
        assertTrue("Expected Working, got ${controller.state.value}", controller.state.value is InstructionsPadState.Working)

        // 4. First poll: Drive unchanged -> stays WORKING
        advanceTimeBy(30_000L)
        runCurrent()
        assertTrue(controller.state.value is InstructionsPadState.Working)

        // 5. Mark publishes updated Beat1.koala -> next poll transitions to READY
        currentDriveSongs = listOf(song("Beat1.koala", id = "d1", size = 2000, md5 = "bbb"))
        advanceTimeBy(30_000L)
        runCurrent()
        val ready = controller.state.value as? InstructionsPadState.Ready
        assertTrue("Expected Ready, got ${controller.state.value}", ready != null)
        assertEquals(listOf("Beat1.koala"), ready!!.changedSongNames)

        // 6. Tap in READY -> does NOT record; stops Explore, runs sync + auto-reload -> back to IDLE
        controller.onPadTapped()
        advanceUntilIdle()
        assertEquals(1, readySyncCalls)
        assertEquals(1, exploreStopped)
        assertEquals("Tap in READY must never start recording", 1, recorder.startCount)
        assertEquals(InstructionsPadState.Idle, controller.state.value)

        controller.destroy()
    }

    @Test
    fun readyPollingRunsOnlyInWorkingAndKoalaForegroundIsDebounced() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        var driveListCalls = 0
        var driveSongs = listOf(song("Track.koala", id = "d1", size = 500, md5 = "m1"))
        val syncedRecords = listOf(synced("Track.koala", driveId = "d1", size = 500, md5 = "m1"))
        var stillWorkingFeedbacks = 0

        val controller = createController(
            dispatcher = dispatcher,
            recorder = FakePadRecorder(),
            uploader = FakePadUploader(),
            listDriveSongs = {
                driveListCalls++
                Result.success(driveSongs)
            },
            getSyncedRecords = { syncedRecords },
            onStillWorkingFeedback = { stillWorkingFeedbacks++ },
            pollIntervalMs = 45_000L,
            foregroundCheckMinIntervalMs = 5_000L
        )

        // Idle: foregrounding Koala and advancing time must NOT poll Drive
        controller.onKoalaForegrounded()
        advanceTimeBy(120_000L)
        runCurrent()
        assertEquals("Idle state must not poll Drive", 0, driveListCalls)

        // Enter WORKING via tap -> record -> stop
        controller.onPadTapped()
        runCurrent()
        controller.onPadTapped()
        runCurrent()
        assertTrue(controller.state.value is InstructionsPadState.Working)
        val baselineCalls = driveListCalls // 1 baseline snapshot call
        assertEquals(1, baselineCalls)

        // Immediate Koala foreground within debounce window (5s) -> skipped
        advanceTimeBy(2_000L)
        controller.onKoalaForegrounded()
        runCurrent()
        assertEquals(baselineCalls, driveListCalls)

        // After 5s debounce window -> Koala foreground triggers Drive check
        advanceTimeBy(4_000L)
        controller.onKoalaForegrounded()
        runCurrent()
        assertEquals(baselineCalls + 1, driveListCalls)
        assertTrue(controller.state.value is InstructionsPadState.Working)

        // User tap while WORKING triggers immediate check + still-working feedback
        controller.onPadTapped()
        runCurrent()
        assertEquals(baselineCalls + 2, driveListCalls)
        assertEquals(1, stillWorkingFeedbacks)

        // Now Mark uploads a new song -> Koala foreground after debounce transitions to READY
        driveSongs = listOf(
            song("Track.koala", id = "d1", size = 500, md5 = "m1"),
            song("Track_v2.koala", id = "d2", size = 700, md5 = "m2")
        )
        advanceTimeBy(6_000L)
        controller.onKoalaForegrounded()
        runCurrent()
        assertTrue(controller.state.value is InstructionsPadState.Ready)
        val callsAtReady = driveListCalls

        // Once in READY, further time passes & foreground events must NOT poll Drive
        advanceTimeBy(180_000L)
        controller.onKoalaForegrounded()
        runCurrent()
        assertEquals("Ready state must stop polling Drive", callsAtReady, driveListCalls)

        controller.destroy()
    }

    @Test
    fun missingDriveAndMicPrerequisitesEnterErrorAndMicGrantResumesFlow() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        var driveReady = false
        var micGranted = false
        var driveSetupOpened = 0
        var micRequested = 0
        var shownError: InstructionsPadState.Error? = null

        val controller = createController(
            dispatcher = dispatcher,
            recorder = FakePadRecorder(),
            uploader = FakePadUploader(),
            isDriveConfigured = { driveReady },
            hasMicPermission = { micGranted },
            onOpenDriveSetup = { driveSetupOpened++ },
            onRequestMicPermission = { micRequested++ },
            onShowErrorDetail = { shownError = it }
        )

        // Drive not configured -> DRIVE_SETUP error
        controller.onPadTapped()
        val driveErr = controller.state.value as InstructionsPadState.Error
        assertEquals(PadErrorKind.DRIVE_SETUP, driveErr.kind)
        assertEquals(PadRetryAction.OPEN_DRIVE_SETUP, driveErr.retryAction)

        // Tap in ERROR invokes error detail callback
        controller.onPadTapped()
        assertEquals(driveErr, shownError)
        controller.retryFromError()
        assertEquals(1, driveSetupOpened)

        // Dismiss error -> back to Idle
        controller.dismissError()
        assertEquals(InstructionsPadState.Idle, controller.state.value)

        // Drive ready, Mic missing -> MIC_PERMISSION error
        driveReady = true
        controller.onPadTapped()
        val micErr = controller.state.value as InstructionsPadState.Error
        assertEquals(PadErrorKind.MIC_PERMISSION, micErr.kind)
        assertEquals(PadRetryAction.OPEN_MIC_PERMISSION, micErr.retryAction)

        // Retry requests mic permission; grant automatically resumes sync -> recording
        controller.retryFromError()
        assertEquals(1, micRequested)
        micGranted = true
        controller.onMicPermissionGranted()
        runCurrent()
        assertTrue(
            "Expected Recording after mic grant, got ${controller.state.value}",
            controller.state.value is InstructionsPadState.Recording
        )

        controller.destroy()
    }

    @Test
    fun preRecordSyncBlockedOffersRecordAnywayAndRetry() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        var syncAttempt = 0
        val controller = createController(
            dispatcher = dispatcher,
            recorder = FakePadRecorder(),
            uploader = FakePadUploader(),
            runPreRecordSync = {
                syncAttempt++
                if (syncAttempt == 1) {
                    PadSyncOutcome.Blocked(
                        title = "Grant Koala folder",
                        message = "Pick Koala root first",
                        focusDriveAuth = false
                    )
                } else {
                    PadSyncOutcome.Failed("Network down")
                }
            }
        )

        controller.onPadTapped()
        runCurrent()
        val blockedErr = controller.state.value as InstructionsPadState.Error
        assertEquals(PadErrorKind.SYNC_BLOCKED, blockedErr.kind)
        assertEquals(PadRetryAction.OPEN_SYNC_SETUP, blockedErr.retryAction)

        // Record anyway bypasses blocked pre-record sync and starts recording
        controller.recordAnywayFromError()
        runCurrent()
        assertTrue(controller.state.value is InstructionsPadState.Recording)

        controller.stopAll()
        assertEquals(InstructionsPadState.Idle, controller.state.value)

        // Second tap hits SYNC_FAILED -> retry retries pre-record sync
        controller.onPadTapped()
        runCurrent()
        val failedErr = controller.state.value as InstructionsPadState.Error
        assertEquals(PadErrorKind.SYNC_FAILED, failedErr.kind)
        assertEquals(PadRetryAction.PRE_RECORD_SYNC, failedErr.retryAction)

        controller.retryFromError()
        runCurrent()
        assertEquals(3, syncAttempt)

        controller.destroy()
    }

    @Test
    fun uploadFailurePreservesAudioAndRetrySucceedsWithoutRerecording() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val recorder = FakePadRecorder(durationMs = 3_000L)
        val partialRetryState = InstructionsPadUploadState(inboxFolderId = "inbox_123")
        val uploader = FakePadUploader(
            outcomes = ArrayDeque(
                listOf(
                    InstructionsPadUploadOutcome.Failure(
                        message = "Temporary 503",
                        retryState = partialRetryState
                    ),
                    InstructionsPadUploadOutcome.Success(
                        InstructionsPadUploadResult(
                            voiceAskResult = VoiceAskUploadResult(
                                sessionFolder = DriveFolder("sess_1", "2026-12-23-0200"),
                                screenshotUploaded = true,
                                screenWidth = 1080,
                                screenHeight = 2340
                            ),
                            inboxAudioFileName = "instructions-pad-20261223-020000.m4a"
                        )
                    )
                )
            )
        )

        val controller = createController(
            dispatcher = dispatcher,
            recorder = recorder,
            uploader = uploader
        )

        controller.onPadTapped()
        runCurrent()
        controller.onPadTapped()
        runCurrent()

        val err = controller.state.value as InstructionsPadState.Error
        assertEquals(PadErrorKind.UPLOAD_FAILED, err.kind)
        assertEquals(PadRetryAction.UPLOAD_RECORDING, err.retryAction)
        assertTrue("Saved audio should remain on disk for retry", controller.pendingAudioFile().exists())
        assertEquals("inbox_123", err.savedUploadState?.inboxFolderId)

        // Retry uploads using saved recording and saved partial retry state
        controller.retryFromError()
        runCurrent()
        assertEquals(1, recorder.startCount)
        assertEquals(2, uploader.uploadCalls)
        assertEquals("inbox_123", uploader.lastInitialState?.inboxFolderId)
        assertTrue(controller.state.value is InstructionsPadState.Working)

        controller.destroy()
    }

    @Test
    fun autoStopsAtMaxDurationAndUploadsAutomatically() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val recorder = FakePadRecorder(durationMs = 1_000L)
        val uploader = FakePadUploader()

        val controller = createController(
            dispatcher = dispatcher,
            recorder = recorder,
            uploader = uploader,
            maxRecordingDurationMs = 1_000L,
            recordingTickMs = 250L
        )

        controller.onPadTapped()
        runCurrent()
        assertTrue(controller.state.value is InstructionsPadState.Recording)

        advanceTimeBy(1_200L)
        runCurrent()
        assertEquals(1, uploader.uploadCalls)
        assertTrue(controller.state.value is InstructionsPadState.Working)

        controller.destroy()
    }

    @Test
    fun readySyncFailureEntersErrorAndRetryCompletesReturnToIdle() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        var readyAttempts = 0
        var driveSongs = listOf(song("Song.koala", id = "d1", size = 100, md5 = "aaa"))
        val syncedRecords = listOf(synced("Song.koala", driveId = "d1", size = 100, md5 = "aaa"))

        val controller = createController(
            dispatcher = dispatcher,
            recorder = FakePadRecorder(),
            uploader = FakePadUploader(),
            listDriveSongs = { Result.success(driveSongs) },
            getSyncedRecords = { syncedRecords },
            runReadySyncAndReload = {
                readyAttempts++
                if (readyAttempts == 1) {
                    PadReadySyncOutcome.Failed("Reload timed out", isReloadOnlyFailure = true)
                } else {
                    PadReadySyncOutcome.NeedsUserConfirmation("Save or Discard in Koala")
                }
            },
            pollIntervalMs = 10_000L
        )

        // Move to WORKING then READY
        controller.onPadTapped()
        runCurrent()
        controller.onPadTapped()
        runCurrent()
        driveSongs = listOf(song("Song.koala", id = "d1", size = 200, md5 = "bbb"))
        advanceTimeBy(10_000L)
        runCurrent()
        assertTrue(controller.state.value is InstructionsPadState.Ready)

        // First tap fails reload -> RELOAD_FAILED error
        controller.onPadTapped()
        runCurrent()
        val err = controller.state.value as InstructionsPadState.Error
        assertEquals(PadErrorKind.RELOAD_FAILED, err.kind)
        assertEquals(PadRetryAction.READY_SYNC, err.retryAction)

        // Retry returns NeedsUserConfirmation -> cleanly returns pad to Idle
        controller.retryFromError()
        runCurrent()
        assertEquals(2, readyAttempts)
        assertEquals(InstructionsPadState.Idle, controller.state.value)

        controller.destroy()
    }

    @Test
    fun wakePingFiresAfterUploadWithExpectedMetadataAndSuccessKeepsWorkingState() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val capturedPayloads = mutableListOf<EmailWakePingPayload>()
        val wakePingSender = object : EmailWakePingSender {
            override suspend fun sendWakePing(payload: EmailWakePingPayload): WakePingOutcome {
                capturedPayloads += payload
                return WakePingOutcome.Sent(
                    messageId = "msg_1",
                    recipient = "mark88@muse.ai",
                    attempts = 1
                )
            }
        }

        val controller = createController(
            dispatcher = dispatcher,
            recorder = FakePadRecorder(durationMs = 4_500L),
            uploader = FakePadUploader(),
            wakePingSender = wakePingSender,
            getActiveSongName = { "MarkVMHouse.koala" }
        )

        controller.onPadTapped()
        runCurrent()
        controller.onPadTapped()
        runCurrent()

        assertTrue("Expected Working after upload + wake ping", controller.state.value is InstructionsPadState.Working)
        assertEquals(1, capturedPayloads.size)
        val payload = capturedPayloads.single()
        assertEquals("inbox_audio_default", payload.driveFileId)
        assertEquals("instructions-pad-20261223-020000.m4a", payload.driveFileName)
        assertEquals("2026-12-23T02:00:00Z", payload.timestampIso)
        assertEquals("MarkVMHouse.koala", payload.songName)
        assertEquals("2026-12-23-0200", payload.exploreSessionId)

        controller.destroy()
    }

    @Test
    fun wakePingFailureShowsPadErrorStateWhileUploadAndDrivePollingStillCount() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        var pingCalls = 0
        var shouldFailPing = true
        var driveSongs = listOf(song("Track.koala", id = "d1", size = 100, md5 = "aaa"))
        val syncedRecords = listOf(synced("Track.koala", driveId = "d1", size = 100, md5 = "aaa"))
        var exploreStarted = 0

        val wakePingSender = object : EmailWakePingSender {
            override suspend fun sendWakePing(payload: EmailWakePingPayload): WakePingOutcome {
                pingCalls++
                return if (shouldFailPing) {
                    WakePingOutcome.Failed("Network down", isAuthError = false, attempts = 2)
                } else {
                    WakePingOutcome.Sent("msg_retry_ok", "mark88@muse.ai", attempts = 1)
                }
            }
        }

        val controller = createController(
            dispatcher = dispatcher,
            recorder = FakePadRecorder(),
            uploader = FakePadUploader(),
            listDriveSongs = { Result.success(driveSongs) },
            getSyncedRecords = { syncedRecords },
            onStartExplorePolling = { exploreStarted++ },
            wakePingSender = wakePingSender,
            getActiveSongName = { "Track.koala" },
            pollIntervalMs = 20_000L
        )

        // Upload succeeds -> Explore starts -> wake ping fails -> pad shows WAKE_PING_FAILED error
        controller.onPadTapped()
        runCurrent()
        controller.onPadTapped()
        runCurrent()

        assertEquals(1, exploreStarted)
        assertEquals(1, pingCalls)
        val err = controller.state.value as? InstructionsPadState.Error
        assertTrue("Expected Error state for failed wake ping, got ${controller.state.value}", err != null)
        assertEquals(PadErrorKind.WAKE_PING_FAILED, err!!.kind)
        assertEquals(PadRetryAction.RETRY_WAKE_PING, err.retryAction)
        assertTrue("Upload must still count on wake ping failure", err.uploadStillCounts)

        // Dismissing wake-ping error returns to Working (NOT Idle) so polling continues.
        controller.dismissError()
        assertTrue("Dismissing wake ping error must return to Working", controller.state.value is InstructionsPadState.Working)

        // Trigger another failure & test Retry Ping
        controller.stopAll()
        controller.onPadTapped()
        runCurrent()
        controller.onPadTapped()
        runCurrent()
        assertTrue(controller.state.value is InstructionsPadState.Error)

        // Even while showing WAKE_PING_FAILED, Mark updating Drive STILL transitions straight to READY!
        driveSongs = listOf(song("Track.koala", id = "d1", size = 250, md5 = "bbb"))
        advanceTimeBy(20_000L)
        runCurrent()
        assertTrue(
            "Drive polling must keep running during WAKE_PING_FAILED and transition to Ready",
            controller.state.value is InstructionsPadState.Ready
        )

        // Also verify retryFromError re-sends ping and stays in Working when it succeeds
        controller.stopAll()
        driveSongs = listOf(song("Track.koala", id = "d1", size = 100, md5 = "aaa"))
        controller.onPadTapped()
        runCurrent()
        controller.onPadTapped()
        runCurrent()
        assertTrue(controller.state.value is InstructionsPadState.Error)
        shouldFailPing = false
        controller.retryFromError()
        runCurrent()
        assertTrue("Retry ping success should return to Working", controller.state.value is InstructionsPadState.Working)

        controller.destroy()
    }

    @Test
    fun wakePingAuthErrorOffersOpenDriveSetupWhileUploadStillCounts() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val wakePingSender = object : EmailWakePingSender {
            override suspend fun sendWakePing(payload: EmailWakePingPayload): WakePingOutcome =
                WakePingOutcome.Failed("Gmail send scope missing", isAuthError = true, attempts = 1)
        }

        val controller = createController(
            dispatcher = dispatcher,
            recorder = FakePadRecorder(),
            uploader = FakePadUploader(),
            wakePingSender = wakePingSender
        )

        controller.onPadTapped()
        runCurrent()
        controller.onPadTapped()
        runCurrent()

        val err = controller.state.value as InstructionsPadState.Error
        assertEquals(PadErrorKind.WAKE_PING_FAILED, err.kind)
        assertEquals(PadRetryAction.OPEN_DRIVE_SETUP, err.retryAction)
        assertTrue(err.uploadStillCounts)

        controller.destroy()
    }

    @Test
    fun normalizeAmplitudeIsMonotonicAndClamped() {
        assertEquals(0f, InstructionsPadController.normalizeAmplitude(0), 0.0001f)
        assertEquals(0f, InstructionsPadController.normalizeAmplitude(-50), 0.0001f)
        val low = InstructionsPadController.normalizeAmplitude(1_500)
        val mid = InstructionsPadController.normalizeAmplitude(12_000)
        val high = InstructionsPadController.normalizeAmplitude(32_767)
        assertTrue(low in 0.1f..0.4f)
        assertTrue(mid > low && mid < high)
        assertEquals(1f, high, 0.0001f)
    }

    // ---- Helpers -----------------------------------------------------------------------

    private fun TestScope.createController(
        dispatcher: kotlinx.coroutines.CoroutineDispatcher,
        recorder: VoiceRecorder,
        uploader: InstructionsPadAudioUploader,
        hasMicPermission: () -> Boolean = { true },
        isDriveConfigured: () -> Boolean = { true },
        runPreRecordSync: suspend (onPhase: (String) -> Unit) -> PadSyncOutcome = { PadSyncOutcome.Succeeded },
        runReadySyncAndReload: suspend (onPhase: (String, Boolean) -> Unit) -> PadReadySyncOutcome = {
            PadReadySyncOutcome.Succeeded("OK")
        },
        listDriveSongs: suspend () -> Result<List<DriveSongFile>> = { Result.success(emptyList()) },
        getSyncedRecords: () -> List<SyncedSongRecord> = { emptyList() },
        onAcquireMicForeground: () -> Result<Unit> = { Result.success(Unit) },
        onReleaseMicForeground: () -> Unit = {},
        onStartExplorePolling: (VoiceAskUploadResult) -> Unit = {},
        onStopExplorePolling: () -> Unit = {},
        onShowErrorDetail: (InstructionsPadState.Error) -> Unit = {},
        onRequestMicPermission: () -> Unit = {},
        onOpenDriveSetup: () -> Unit = {},
        onOpenSyncSetup: () -> Unit = {},
        onStillWorkingFeedback: () -> Unit = {},
        wakePingSender: EmailWakePingSender? = null,
        getActiveSongName: () -> String? = { null },
        pollIntervalMs: Long = 30_000L,
        foregroundCheckMinIntervalMs: Long = 5_000L,
        maxRecordingDurationMs: Long = 120_000L,
        recordingTickMs: Long = 150L
    ): InstructionsPadController = InstructionsPadController(
        scope = CoroutineScope(dispatcher),
        recorder = recorder,
        uploader = uploader,
        storageDir = tempFolder.newFolder("pad_audio_${System.nanoTime()}"),
        hasMicPermission = hasMicPermission,
        isDriveConfigured = isDriveConfigured,
        getBridgeFolderId = { "bridge_folder" },
        runPreRecordSync = runPreRecordSync,
        runReadySyncAndReload = runReadySyncAndReload,
        listDriveSongs = listDriveSongs,
        getSyncedRecords = getSyncedRecords,
        onAcquireMicForeground = onAcquireMicForeground,
        onReleaseMicForeground = onReleaseMicForeground,
        onStartExplorePolling = onStartExplorePolling,
        onStopExplorePolling = onStopExplorePolling,
        onShowErrorDetail = onShowErrorDetail,
        onRequestMicPermission = onRequestMicPermission,
        onOpenDriveSetup = onOpenDriveSetup,
        onOpenSyncSetup = onOpenSyncSetup,
        onStillWorkingFeedback = onStillWorkingFeedback,
        wakePingSender = wakePingSender,
        getActiveSongName = getActiveSongName,
        ioDispatcher = dispatcher,
        nowMs = { testScheduler.currentTime },
        nowIso = { "2026-12-23T02:00:00Z" },
        sleepFn = { ms -> delay(ms) },
        pollIntervalMs = pollIntervalMs,
        foregroundCheckMinIntervalMs = foregroundCheckMinIntervalMs,
        maxRecordingDurationMs = maxRecordingDurationMs,
        recordingTickMs = recordingTickMs
    )

    private fun song(name: String, id: String, size: Long, md5: String, mod: String = "2026-12-23T02:00:00Z") =
        DriveSongFile(id = id, name = name, size = size, md5Checksum = md5, modifiedTime = mod)

    private fun synced(name: String, driveId: String, size: Long, md5: String, mod: String = "2026-12-23T02:00:00Z") =
        SyncedSongRecord(
            folderKey = "koala::songs",
            localName = name,
            documentId = "doc_$name",
            driveFileId = driveId,
            driveName = name,
            driveSize = size,
            driveMd5 = md5,
            driveModifiedTime = mod,
            localSize = size,
            localLastModified = 1000L,
            syncedAtMs = 1000L
        )

    private class FakePadRecorder(
        private val durationMs: Long = 3_500L,
        private val amplitude: Int = 8_000
    ) : VoiceRecorder {
        var startCount = 0
        var cancelCount = 0
        private var recording = false
        private var currentOutput: File? = null

        override val isRecording: Boolean get() = recording

        override fun start(
            outputFile: File,
            maxDurationMs: Long,
            onAutoStop: () -> Unit,
            onError: (String) -> Unit
        ): Result<Unit> {
            startCount++
            recording = true
            currentOutput = outputFile
            outputFile.parentFile?.mkdirs()
            outputFile.writeBytes(byteArrayOf(0x01, 0x02, 0x03, 0x04))
            return Result.success(Unit)
        }

        override fun stop(): Result<Long> {
            recording = false
            return Result.success(durationMs)
        }

        override fun cancel() {
            cancelCount++
            recording = false
            currentOutput?.delete()
        }

        override fun release() {
            recording = false
        }

        override fun maxAmplitude(): Int = if (recording) amplitude else 0
    }

    @Test
    fun layoutCleanupUploadsWithoutRecordingAndEntersWorking() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val recorder = FakePadRecorder()
        val uploader = FakePadUploader()
        val pingPayloads = mutableListOf<EmailWakePingPayload>()
        val controller = createController(
            dispatcher = dispatcher,
            recorder = recorder,
            uploader = uploader,
            wakePingSender = object : EmailWakePingSender {
                override suspend fun sendWakePing(payload: EmailWakePingPayload): WakePingOutcome {
                    pingPayloads += payload
                    return WakePingOutcome.Sent("m1", "mark88@muse.ai", 1)
                }
            }
        )
        controller.startLayoutCleanup()
        // Working state polls indefinitely; advanceUntilIdle would never return.
        runCurrent()
        assertEquals(1, uploader.layoutCleanupCalls)
        assertEquals(0, recorder.startCount)
        assertTrue(controller.state.value is InstructionsPadState.Working)
        assertEquals("layout_cleanup", pingPayloads.single().instructionType)
        controller.destroy()
    }

    @Test
    fun textInstructionUploadsWithoutRecordingAndEntersWorking() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val recorder = FakePadRecorder()
        val uploader = FakePadUploader()
        val pingPayloads = mutableListOf<EmailWakePingPayload>()
        val controller = createController(
            dispatcher = dispatcher,
            recorder = recorder,
            uploader = uploader,
            wakePingSender = object : EmailWakePingSender {
                override suspend fun sendWakePing(payload: EmailWakePingPayload): WakePingOutcome {
                    pingPayloads += payload
                    return WakePingOutcome.Sent("m1", "mark88@muse.ai", 1)
                }
            }
        )
        controller.startTextInstruction("  Add a gritty bassline  ")
        runCurrent()
        assertEquals(1, uploader.textInstructionCalls)
        assertEquals("Add a gritty bassline", uploader.lastTextInstruction)
        assertEquals(0, recorder.startCount)
        assertTrue(controller.state.value is InstructionsPadState.Working)
        assertEquals("text", pingPayloads.single().instructionType)
        controller.destroy()
    }

    private class FakePadUploader(
        private val outcomes: ArrayDeque<InstructionsPadUploadOutcome> = ArrayDeque()
    ) : InstructionsPadAudioUploader {
        var uploadCalls = 0
        var layoutCleanupCalls = 0
        var textInstructionCalls = 0
        var lastTextInstruction: String? = null
        var lastInitialState: InstructionsPadUploadState? = null

        override suspend fun uploadLayoutCleanup(
            initialState: InstructionsPadUploadState,
            onPhase: (String) -> Unit
        ): LayoutCleanupUploadOutcome {
            layoutCleanupCalls++
            onPhase("Uploading Beat.koala…")
            return LayoutCleanupUploadOutcome.Success(
                LayoutCleanupUploadResult(
                    metadataFileName = "layout-cleanup-20261223-020000.json",
                    metadataFileId = "meta_1",
                    handoffSongName = "Beat.koala",
                    handoffSongFileName = "handoff-x-Beat.koala",
                    uploadedAtIso = "2026-12-23T02:00:00Z"
                )
            )
        }

        override suspend fun uploadTextInstruction(
            text: String,
            initialState: InstructionsPadUploadState,
            onPhase: (String) -> Unit
        ): LayoutCleanupUploadOutcome {
            textInstructionCalls++
            lastTextInstruction = text
            return LayoutCleanupUploadOutcome.Success(
                LayoutCleanupUploadResult(
                    metadataFileName = "text-instruction-20261223-020000.json",
                    metadataFileId = "meta_text_1",
                    handoffSongName = "Beat.koala",
                    handoffSongFileName = "handoff-x-Beat.koala",
                    uploadedAtIso = "2026-12-23T02:00:00Z"
                )
            )
        }

        override suspend fun upload(
            recording: VoiceAskRecording,
            bridgeFolderId: String?,
            initialState: InstructionsPadUploadState,
            onBeforeScreenshot: (suspend () -> Unit)?,
            onAfterScreenshot: (suspend () -> Unit)?,
            onPhase: (String) -> Unit
        ): InstructionsPadUploadOutcome {
            uploadCalls++
            lastInitialState = initialState
            return if (outcomes.isNotEmpty()) {
                outcomes.removeFirst()
            } else {
                InstructionsPadUploadOutcome.Success(
                    InstructionsPadUploadResult(
                        voiceAskResult = VoiceAskUploadResult(
                            sessionFolder = DriveFolder("sess_default", "2026-12-23-0200"),
                            screenshotUploaded = true,
                            screenWidth = 1080,
                            screenHeight = 2340,
                            audioFileId = "voice_audio_default"
                        ),
                        inboxAudioFileName = "instructions-pad-20261223-020000.m4a",
                        inboxAudioFileId = "inbox_audio_default",
                        uploadedAtIso = "2026-12-23T02:00:00Z"
                    )
                )
            }
        }
    }
}
