package com.koalamacrobar.overlay

import com.koalamacrobar.explore.EmailWakePingPayload
import com.koalamacrobar.explore.EmailWakePingSender
import com.koalamacrobar.explore.VoiceAskConstants
import com.koalamacrobar.explore.VoiceAskJsonCodec
import com.koalamacrobar.explore.VoiceAskRecording
import com.koalamacrobar.explore.VoiceAskUploadResult
import com.koalamacrobar.explore.VoiceRecorder
import com.koalamacrobar.explore.WakePingOutcome
import com.koalamacrobar.sync.DriveSongFile
import com.koalamacrobar.sync.SyncedSongRecord
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.time.Instant
import kotlin.math.sqrt

/**
 * Pure Kotlin/Coroutines state machine for the floating Koala INSTRUCTIONS pad:
 *
 * 1. [InstructionsPadState.Idle] (yellow, `INSTRUCTIONS`):
 *    Tap -> prerequisite check -> [InstructionsPadState.SyncingBeforeRecord] (download latest song
 *    + upload any pending instructions) -> [InstructionsPadState.Recording].
 * 2. [InstructionsPadState.Recording] (red, elapsed time + live waveform):
 *    Tap (or 2m max duration) -> stop recording -> [InstructionsPadState.Uploading] -> uploads
 *    `prompt.m4a`/`ask.json`/`step-001` + `instructions-inbox` copy -> snapshots Drive baseline ->
 *    optionally starts Explore polling -> [InstructionsPadState.Working].
 * 3. [InstructionsPadState.Working] (`MARK WORKING`):
 *    Polls Drive song metadata every 30–60s (default 45s) ONLY while in WORKING state, checks on
 *    Koala foregrounding (debounced), and checks immediately on tap. When a new or modified
 *    `.koala` file appears in Agent Bridge root -> [InstructionsPadState.Ready].
 * 4. [InstructionsPadState.Ready] (glowing border/pulse, `READY - TAP TO SYNC`):
 *    Tap does NOT record -> stops Explore polling -> [InstructionsPadState.SyncingAndReloading]
 *    (sync download + auto-reload song in Koala) -> returns to [InstructionsPadState.Idle].
 * 5. [InstructionsPadState.Error] (distinct error color):
 *    Tap invokes [onShowErrorDetail]; [retryFromError] retries the failed operation preserving any
 *    recorded local audio; [dismissError] returns cleanly to [InstructionsPadState.Idle].
 */
class InstructionsPadController(
    private val scope: CoroutineScope,
    private val recorder: VoiceRecorder,
    private val uploader: InstructionsPadAudioUploader,
    private val storageDir: File,
    private val hasMicPermission: () -> Boolean,
    private val isDriveConfigured: () -> Boolean,
    private val getBridgeFolderId: () -> String?,
    private val runPreRecordSync: suspend (onPhase: (String) -> Unit) -> PadSyncOutcome,
    private val runReadySyncAndReload: suspend (onPhase: (String, Boolean) -> Unit) -> PadReadySyncOutcome,
    private val listDriveSongs: suspend () -> Result<List<DriveSongFile>>,
    private val getSyncedRecords: () -> List<SyncedSongRecord>,
    private val onAcquireMicForeground: () -> Result<Unit>,
    private val onReleaseMicForeground: () -> Unit,
    private val onBeforeScreenshot: (suspend () -> Unit)? = null,
    private val onAfterScreenshot: (suspend () -> Unit)? = null,
    private val onStartExplorePolling: (VoiceAskUploadResult) -> Unit = {},
    private val onStopExplorePolling: () -> Unit = {},
    private val onShowErrorDetail: (InstructionsPadState.Error) -> Unit = {},
    private val onRequestMicPermission: () -> Unit = {},
    private val onOpenDriveSetup: () -> Unit = {},
    private val onOpenSyncSetup: () -> Unit = {},
    private val onStillWorkingFeedback: () -> Unit = {},
    private val onStatusLog: (String) -> Unit = {},
    private val wakePingSender: EmailWakePingSender? = null,
    /** Relay result poll: true when Mark POSTed a result for this bundle id. */
    private val relayResultChecker: (suspend (String) -> Boolean)? = null,
    private val getActiveSongName: () -> String? = { null },
    private val onWakePingLog: (String) -> Unit = {},
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
    private val nowMs: () -> Long = System::currentTimeMillis,
    private val nowIso: () -> String = { Instant.ofEpochMilli(nowMs()).toString() },
    private val sleepFn: suspend (Long) -> Unit = { ms -> delay(ms) },
    private val pollIntervalMs: Long = InstructionsPadConstants.READY_POLL_INTERVAL_MS,
    private val foregroundCheckMinIntervalMs: Long = InstructionsPadConstants.FOREGROUND_CHECK_MIN_INTERVAL_MS,
    private val maxRecordingDurationMs: Long = InstructionsPadConstants.MAX_RECORDING_DURATION_MS,
    private val recordingTickMs: Long = InstructionsPadConstants.RECORDING_TICK_INTERVAL_MS
) {

    private val _state = MutableStateFlow<InstructionsPadState>(InstructionsPadState.Idle)
    val state: StateFlow<InstructionsPadState> = _state.asStateFlow()

    private var activeJob: Job? = null
    private var recordingTimerJob: Job? = null
    private var workingPollJob: Job? = null
    private var onDemandCheckJob: Job? = null
    private var wakePingJob: Job? = null
    private var isCheckingReadyNow: Boolean = false
    private var recordingStartMs: Long = 0L
    private var lastReadyCheckMs: Long = 0L
    private var workingBaseline: Map<String, DriveSongFingerprint>? = null
    private var workingSessionId: String? = null
    private var workingRelayBundleId: String? = null
    private var resumeRecordingAfterMicPermission: Boolean = false

    fun pendingAudioFile(): File = File(storageDir, VoiceAskConstants.PROMPT_AUDIO_FILE_NAME)

    /** Primary tap handler on the floating Koala pad. */
    fun onPadTapped() {
        when (val current = _state.value) {
            is InstructionsPadState.Idle -> startIdleTapFlow()
            is InstructionsPadState.SyncingBeforeRecord -> Unit // single-flight
            is InstructionsPadState.Recording -> stopRecordingAndUpload()
            is InstructionsPadState.Uploading -> Unit // single-flight
            is InstructionsPadState.Working -> checkDriveReadyNow(fromUserTap = true)
            is InstructionsPadState.Ready -> startReadySyncAndReloadFlow()
            is InstructionsPadState.SyncingAndReloading -> Unit // single-flight
            is InstructionsPadState.Error -> onShowErrorDetail(current)
        }
    }

    /**
     * Called when Koala Sampler comes to the foreground.
     * Battery-sane: ONLY triggers a Drive metadata check while in [InstructionsPadState.Working],
     * respecting [foregroundCheckMinIntervalMs] so rapid window events never burst Drive.
     */
    fun onKoalaForegrounded() {
        if (!isWaitingForMark()) return
        val elapsed = nowMs() - lastReadyCheckMs
        if (lastReadyCheckMs > 0L && elapsed < foregroundCheckMinIntervalMs) return
        checkDriveReadyNow(fromUserTap = false)
    }

    /** Retries the failed step represented by the current [InstructionsPadState.Error]. */
    fun retryFromError() {
        val current = _state.value as? InstructionsPadState.Error ?: return
        when (current.retryAction) {
            PadRetryAction.PRE_RECORD_SYNC -> startIdleTapFlow()
            PadRetryAction.START_RECORDING -> beginRecording()
            PadRetryAction.UPLOAD_RECORDING -> {
                val rec = current.savedRecording
                if (rec != null && rec.audioFile.exists() && rec.audioFile.length() > 0L) {
                    startUpload(rec, current.savedUploadState ?: InstructionsPadUploadState())
                } else {
                    beginRecording()
                }
            }
            PadRetryAction.READY_SYNC -> startReadySyncAndReloadFlow()
            PadRetryAction.LAYOUT_CLEANUP -> startLayoutCleanup(current.savedUploadState ?: InstructionsPadUploadState())
            PadRetryAction.TEXT_INSTRUCTION -> current.savedTextInstruction?.let {
                startTextInstruction(it, current.savedUploadState ?: InstructionsPadUploadState())
            }
            PadRetryAction.RETRY_WAKE_PING -> {
                val payload = current.savedWakePing
                _state.value = InstructionsPadState.Working(
                    sessionId = workingSessionId,
                    checkingNow = isCheckingReadyNow,
                    lastCheckAtMs = lastReadyCheckMs.takeIf { it > 0L }
                )
                if (workingPollJob?.isActive != true) {
                    startWorkingPollLoop()
                }
                if (payload != null) {
                    launchWakePingFireAndForget(payload)
                }
            }
            PadRetryAction.OPEN_MIC_PERMISSION -> {
                resumeRecordingAfterMicPermission = true
                onRequestMicPermission()
            }
            PadRetryAction.OPEN_DRIVE_SETUP -> onOpenDriveSetup()
            PadRetryAction.OPEN_SYNC_SETUP -> onOpenSyncSetup()
        }
    }

    /**
     * Escape hatch when pre-record sync is blocked/failing (e.g. SAF not granted yet) but the user
     * still wants to record voice instructions for Mark right now.
     */
    fun recordAnywayFromError() {
        val current = _state.value as? InstructionsPadState.Error ?: return
        if (current.kind != PadErrorKind.SYNC_BLOCKED && current.kind != PadErrorKind.SYNC_FAILED) return
        if (!checkDriveAndMicPrerequisites()) return
        beginRecording()
    }

    /**
     * Dismisses an error.
     * For [PadErrorKind.WAKE_PING_FAILED] where [InstructionsPadState.Error.uploadStillCounts] is
     * true, returns to [InstructionsPadState.Working] so Drive polling continues uninterrupted;
     * for all other errors returns cleanly to [InstructionsPadState.Idle].
     */
    fun dismissError() {
        val current = _state.value as? InstructionsPadState.Error ?: return
        if (current.uploadStillCounts && current.kind == PadErrorKind.WAKE_PING_FAILED) {
            _state.value = InstructionsPadState.Working(
                sessionId = workingSessionId,
                checkingNow = isCheckingReadyNow,
                lastCheckAtMs = lastReadyCheckMs.takeIf { it > 0L }
            )
            if (workingPollJob?.isActive != true) {
                startWorkingPollLoop()
            }
            return
        }
        if (current.savedRecording != null) {
            runCatching { current.savedRecording.audioFile.delete() }
        }
        current.savedUploadState?.voiceAskRetryState?.capturedScreen?.file?.let {
            runCatching { it.delete() }
        }
        resumeRecordingAfterMicPermission = false
        _state.value = InstructionsPadState.Idle
    }

    /** Called after Android grants microphone permission initiated from the pad. */
    fun onMicPermissionGranted() {
        val shouldResume = resumeRecordingAfterMicPermission
        resumeRecordingAfterMicPermission = false
        if (shouldResume && (_state.value is InstructionsPadState.Error || _state.value is InstructionsPadState.Idle)) {
            startIdleTapFlow()
        }
    }

    /** Called if Android denies microphone permission initiated from the pad. */
    fun onMicPermissionDenied(permanentlyDenied: Boolean) {
        resumeRecordingAfterMicPermission = false
        val msg = if (permanentlyDenied) {
            "Microphone permission denied. Open App Settings to enable Microphone for Koala Macro Bar."
        } else {
            "Microphone permission is required to record instructions on the floating pad."
        }
        _state.value = InstructionsPadState.Error(
            message = msg,
            kind = PadErrorKind.MIC_PERMISSION,
            retryAction = PadRetryAction.OPEN_MIC_PERMISSION
        )
    }

    /** Stops any active sync, recording, upload, working poll, or Explore session and resets to IDLE. */
    fun stopAll() {
        cancelAllJobs()
        if (recorder.isRecording) {
            recorder.cancel()
        }
        onReleaseMicForeground()
        onStopExplorePolling()
        workingBaseline = null
        workingSessionId = null
        workingRelayBundleId = null
        lastReadyCheckMs = 0L
        resumeRecordingAfterMicPermission = false
        runCatching { pendingAudioFile().delete() }
        _state.value = InstructionsPadState.Idle
    }

    /** Tears down all coroutines and releases recorder resources when the service is destroyed. */
    fun destroy() {
        cancelAllJobs()
        if (recorder.isRecording) {
            recorder.cancel()
        } else {
            recorder.release()
        }
        onReleaseMicForeground()
        workingBaseline = null
        workingSessionId = null
        workingRelayBundleId = null
        _state.value = InstructionsPadState.Idle
    }

    // ---- Internal transitions ----------------------------------------------------------

    private fun startIdleTapFlow() {
        if (!checkDriveAndMicPrerequisites()) return

        cancelAllJobs()
        _state.value = InstructionsPadState.SyncingBeforeRecord("Syncing latest song…")

        activeJob = scope.launch {
            val outcome = try {
                runPreRecordSync { phase ->
                    if (_state.value is InstructionsPadState.SyncingBeforeRecord) {
                        _state.value = InstructionsPadState.SyncingBeforeRecord(phase)
                    }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (t: Throwable) {
                PadSyncOutcome.Failed(t.message ?: t.javaClass.simpleName)
            }

            if (_state.value !is InstructionsPadState.SyncingBeforeRecord) return@launch

            when (outcome) {
                is PadSyncOutcome.Succeeded -> {
                    beginRecording()
                }
                is PadSyncOutcome.Blocked -> {
                    onStatusLog("Pad pre-record sync blocked: ${outcome.message}")
                    _state.value = InstructionsPadState.Error(
                        message = "${outcome.title}: ${outcome.message}",
                        kind = if (outcome.focusDriveAuth) PadErrorKind.DRIVE_SETUP else PadErrorKind.SYNC_BLOCKED,
                        retryAction = if (outcome.focusDriveAuth) {
                            PadRetryAction.OPEN_DRIVE_SETUP
                        } else {
                            PadRetryAction.OPEN_SYNC_SETUP
                        }
                    )
                }
                is PadSyncOutcome.Failed -> {
                    onStatusLog("Pad pre-record sync failed: ${outcome.message}")
                    _state.value = InstructionsPadState.Error(
                        message = "Sync before recording failed: ${outcome.message}",
                        kind = PadErrorKind.SYNC_FAILED,
                        retryAction = PadRetryAction.PRE_RECORD_SYNC
                    )
                }
            }
        }
    }

    private fun checkDriveAndMicPrerequisites(): Boolean {
        if (!isDriveConfigured()) {
            _state.value = InstructionsPadState.Error(
                message = "Sign in to Google Drive in Koala Macro Bar setup first.",
                kind = PadErrorKind.DRIVE_SETUP,
                retryAction = PadRetryAction.OPEN_DRIVE_SETUP
            )
            return false
        }
        if (!hasMicPermission()) {
            _state.value = InstructionsPadState.Error(
                message = "Allow Microphone access once to record instructions for Mark.",
                kind = PadErrorKind.MIC_PERMISSION,
                retryAction = PadRetryAction.OPEN_MIC_PERMISSION
            )
            return false
        }
        return true
    }

    private fun beginRecording() {
        val fgResult = onAcquireMicForeground()
        if (fgResult.isFailure) {
            onReleaseMicForeground()
            val errMsg = fgResult.exceptionOrNull()?.message
                ?: "Android blocked microphone foreground service."
            onStatusLog("Pad mic foreground error: $errMsg")
            _state.value = InstructionsPadState.Error(
                message = errMsg,
                kind = PadErrorKind.RECORDING_FAILED,
                retryAction = PadRetryAction.START_RECORDING
            )
            return
        }

        storageDir.mkdirs()
        val outputFile = pendingAudioFile()
        val startResult = recorder.start(
            outputFile = outputFile,
            maxDurationMs = maxRecordingDurationMs,
            onAutoStop = {
                scope.launch { stopRecordingAndUpload() }
            },
            onError = { message ->
                scope.launch { handleRecorderAsyncError(message) }
            }
        )

        if (startResult.isFailure) {
            onReleaseMicForeground()
            val errMsg = startResult.exceptionOrNull()?.message
                ?: "Could not start microphone recording."
            onStatusLog("Pad recorder start error: $errMsg")
            _state.value = InstructionsPadState.Error(
                message = errMsg,
                kind = PadErrorKind.RECORDING_FAILED,
                retryAction = PadRetryAction.START_RECORDING
            )
            return
        }

        recordingStartMs = nowMs()
        _state.value = InstructionsPadState.Recording(
            elapsedMs = 0L,
            maxDurationMs = maxRecordingDurationMs,
            amplitude = 0f
        )

        recordingTimerJob?.cancel()
        recordingTimerJob = scope.launch {
            while (_state.value is InstructionsPadState.Recording) {
                sleepFn(recordingTickMs)
                if (_state.value !is InstructionsPadState.Recording) break
                val elapsed = (nowMs() - recordingStartMs).coerceAtLeast(0L)
                if (elapsed >= maxRecordingDurationMs) {
                    stopRecordingAndUpload()
                    break
                }
                val normAmp = normalizeAmplitude(recorder.maxAmplitude())
                _state.value = InstructionsPadState.Recording(
                    elapsedMs = elapsed,
                    maxDurationMs = maxRecordingDurationMs,
                    amplitude = normAmp
                )
            }
        }
    }

    private fun stopRecordingAndUpload() {
        if (_state.value !is InstructionsPadState.Recording) return
        recordingTimerJob?.cancel()
        recordingTimerJob = null

        val stopResult = recorder.stop()
        onReleaseMicForeground()

        val durationMs = stopResult.getOrElse { err ->
            val msg = err.message ?: "Failed to save microphone recording."
            onStatusLog("Pad recording stop error: $msg")
            _state.value = InstructionsPadState.Error(
                message = msg,
                kind = PadErrorKind.RECORDING_FAILED,
                retryAction = PadRetryAction.START_RECORDING
            )
            return
        }

        val recording = VoiceAskRecording(
            audioFile = pendingAudioFile(),
            durationMs = durationMs.coerceIn(1L, maxRecordingDurationMs),
            createdAtIso = nowIso()
        )
        startUpload(recording, InstructionsPadUploadState())
    }

    private fun handleRecorderAsyncError(message: String) {
        if (_state.value !is InstructionsPadState.Recording) return
        recordingTimerJob?.cancel()
        recordingTimerJob = null
        recorder.cancel()
        onReleaseMicForeground()
        onStatusLog("Pad recording failed: $message")
        _state.value = InstructionsPadState.Error(
            message = message,
            kind = PadErrorKind.RECORDING_FAILED,
            retryAction = PadRetryAction.START_RECORDING
        )
    }

    /**
     * Long-press "Clean up layout": metadata-only handoff of the current song.
     * No recording/mic. Upload -> baseline -> WORKING -> READY merge/reload on tap.
     */
    fun startLayoutCleanup(
        retryState: InstructionsPadUploadState = InstructionsPadUploadState()
    ) = startMetadataInstruction(
        instructionType = InstructionsPadUploader.INSTRUCTION_TYPE_LAYOUT_CLEANUP,
        instructionText = null,
        preparingPhase = "Preparing layout cleanup…",
        retryAction = PadRetryAction.LAYOUT_CLEANUP,
        retryState = retryState
    )

    /** Long-press "Text instruction": typed instruction, same handoff as voice. */
    fun startTextInstruction(
        text: String,
        retryState: InstructionsPadUploadState = InstructionsPadUploadState()
    ) {
        val trimmed = text.trim()
        if (trimmed.isEmpty()) return
        startMetadataInstruction(
            instructionType = InstructionsPadUploader.INSTRUCTION_TYPE_TEXT,
            instructionText = trimmed,
            preparingPhase = "Preparing text instruction…",
            retryAction = PadRetryAction.TEXT_INSTRUCTION,
            retryState = retryState
        )
    }

    private fun startMetadataInstruction(
        instructionType: String,
        instructionText: String?,
        preparingPhase: String,
        retryAction: PadRetryAction,
        retryState: InstructionsPadUploadState
    ) {
        val current = _state.value
        if (current !is InstructionsPadState.Idle && current !is InstructionsPadState.Error) return
        if (!isDriveConfigured()) {
            _state.value = InstructionsPadState.Error(
                message = "Sign in to Google Drive in Koala Macro Bar setup first.",
                kind = PadErrorKind.DRIVE_SETUP,
                retryAction = PadRetryAction.OPEN_DRIVE_SETUP
            )
            return
        }
        cancelAllJobs()
        _state.value = InstructionsPadState.Uploading(phase = preparingPhase, durationMs = 0L)
        activeJob = scope.launch {
            try {
                val baselineFiles = withContext(ioDispatcher) {
                    runCatching { listDriveSongs() }.getOrNull()?.getOrNull()
                }
                workingBaseline = baselineFiles?.let { DriveReadyDetector.snapshot(it) }
                val outcome = withContext(ioDispatcher) {
                    val onPhase: (String) -> Unit = { phase ->
                        scope.launch {
                            if (_state.value is InstructionsPadState.Uploading) {
                                _state.value = InstructionsPadState.Uploading(phase, 0L)
                            }
                        }
                    }
                    if (instructionText != null) {
                        uploader.uploadTextInstruction(instructionText, retryState, onPhase)
                    } else {
                        uploader.uploadLayoutCleanup(retryState, onPhase)
                    }
                }
                if (_state.value !is InstructionsPadState.Uploading) return@launch
                when (outcome) {
                    is LayoutCleanupUploadOutcome.Success -> {
                        val result = outcome.result
                        onStatusLog(
                            "Pad $instructionType sent for ${result.handoffSongName} -> inbox/${result.metadataFileName}"
                        )
                        workingSessionId = null
                        workingRelayBundleId = result.relayBundleId
                        lastReadyCheckMs = nowMs()
                        enterWorkingState(null)
                        if (wakePingSender != null && result.relayBundleId == null) {
                            launchWakePingFireAndForget(
                                EmailWakePingPayload(
                                    driveFileId = result.metadataFileId,
                                    driveFileName = result.metadataFileName,
                                    timestampIso = result.uploadedAtIso,
                                    songName = result.handoffSongName.ifBlank { "unknown" },
                                    instructionType = instructionType
                                )
                            )
                        }
                    }
                    is LayoutCleanupUploadOutcome.Failure -> {
                        onStatusLog("Pad $instructionType upload failed: ${outcome.message}")
                        _state.value = InstructionsPadState.Error(
                            message = outcome.message,
                            kind = if (outcome.isAuthError) PadErrorKind.DRIVE_SETUP else PadErrorKind.UPLOAD_FAILED,
                            retryAction = retryAction,
                            savedUploadState = outcome.retryState,
                            savedTextInstruction = instructionText
                        )
                    }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (t: Throwable) {
                val msg = "$instructionType failed at upload: ${t.message ?: t.javaClass.simpleName}"
                onStatusLog(msg)
                _state.value = InstructionsPadState.Error(
                    message = msg,
                    kind = PadErrorKind.UPLOAD_FAILED,
                    retryAction = retryAction,
                    savedUploadState = retryState,
                    savedTextInstruction = instructionText
                )
            }
        }
    }

    private fun startUpload(
        recording: VoiceAskRecording,
        retryState: InstructionsPadUploadState
    ) {
        activeJob?.cancel()
        _state.value = InstructionsPadState.Uploading(
            phase = "Uploading instructions…",
            durationMs = recording.durationMs
        )

        activeJob = scope.launch {
            try {
                val outcome = withContext(ioDispatcher) {
                    uploader.upload(
                        recording = recording,
                        bridgeFolderId = getBridgeFolderId(),
                        initialState = retryState,
                        onBeforeScreenshot = onBeforeScreenshot,
                        onAfterScreenshot = onAfterScreenshot,
                        onPhase = { phase ->
                            scope.launch {
                                if (_state.value is InstructionsPadState.Uploading) {
                                    _state.value = InstructionsPadState.Uploading(
                                        phase = phase,
                                        durationMs = recording.durationMs
                                    )
                                }
                            }
                        }
                    )
                }

                if (_state.value !is InstructionsPadState.Uploading) return@launch

                when (outcome) {
                    is InstructionsPadUploadOutcome.Success -> {
                        val result = outcome.result
                        val sessionId = result.voiceAskResult.sessionFolder.name
                        val durationText = VoiceAskJsonCodec.formatDuration(recording.durationMs)
                        val inboxNote = result.inboxAudioFileName?.let { " + inbox/$it" }.orEmpty()
                        onStatusLog("Pad sent instructions ($durationText) -> explore/$sessionId$inboxNote")

                        // Capture current Drive song baseline before transitioning to WORKING
                        // so READY triggers only on Mark's new or modified output.
                        val baselineFiles = withContext(ioDispatcher) {
                            runCatching { listDriveSongs() }.getOrNull()?.getOrNull()
                        }
                        workingBaseline = baselineFiles?.let { DriveReadyDetector.snapshot(it) }
                        workingSessionId = sessionId
                        workingRelayBundleId = result.relayBundleId
                        lastReadyCheckMs = nowMs()

                        if (result.relayBundleId == null) {
                            onStartExplorePolling(result.voiceAskResult)
                        }
                        enterWorkingState(sessionId)

                        // Fire-and-forget email wake ping so Mark wakes immediately instead of
                        // waiting for 1-minute Drive polling. Failure surfaces in pad error state
                        // while the upload and Working polling still count.
                        if (wakePingSender != null && result.relayBundleId == null) {
                            val pingPayload = EmailWakePingPayload(
                                driveFileId = result.inboxAudioFileId
                                    ?: result.voiceAskResult.audioFileId
                                    ?: result.voiceAskResult.sessionFolder.id,
                                driveFileName = result.inboxAudioFileName
                                    ?: VoiceAskConstants.PROMPT_AUDIO_FILE_NAME,
                                timestampIso = result.uploadedAtIso ?: recording.createdAtIso,
                                songName = getActiveSongName()?.trim()?.takeIf { it.isNotEmpty() }
                                    ?: "unknown",
                                exploreSessionId = sessionId,
                                durationMs = recording.durationMs
                            )
                            launchWakePingFireAndForget(pingPayload)
                        }
                    }
                    is InstructionsPadUploadOutcome.Failure -> {
                        onStatusLog("Pad upload failed: ${outcome.message}")
                        _state.value = InstructionsPadState.Error(
                            message = outcome.message,
                            kind = if (outcome.isAuthError) PadErrorKind.DRIVE_SETUP else PadErrorKind.UPLOAD_FAILED,
                            retryAction = PadRetryAction.UPLOAD_RECORDING,
                            savedRecording = recording,
                            savedUploadState = outcome.retryState
                        )
                    }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (t: Throwable) {
                val msg = t.message ?: "Unexpected upload error (${t.javaClass.simpleName}). Audio kept locally."
                onStatusLog("Pad upload exception: $msg")
                _state.value = InstructionsPadState.Error(
                    message = msg,
                    kind = PadErrorKind.UPLOAD_FAILED,
                    retryAction = PadRetryAction.UPLOAD_RECORDING,
                    savedRecording = recording,
                    savedUploadState = retryState
                )
            }
        }
    }

    private fun enterWorkingState(sessionId: String?) {
        workingPollJob?.cancel()
        onDemandCheckJob?.cancel()
        isCheckingReadyNow = false
        _state.value = InstructionsPadState.Working(
            sessionId = sessionId,
            checkingNow = false,
            lastCheckAtMs = lastReadyCheckMs.takeIf { it > 0L }
        )
        startWorkingPollLoop()
    }

    private fun startWorkingPollLoop() {
        workingPollJob?.cancel()
        workingPollJob = scope.launch {
            while (isWaitingForMark()) {
                sleepFn(
                    if (workingRelayBundleId != null && relayResultChecker != null) {
                        InstructionsPadConstants.RELAY_POLL_INTERVAL_MS
                    } else {
                        pollIntervalMs
                    }
                )
                if (!isWaitingForMark()) break
                performReadyCheckOnce(fromUserTap = false)
            }
        }
    }

    private fun isWaitingForMark(): Boolean {
        val current = _state.value
        return current is InstructionsPadState.Working ||
            (current is InstructionsPadState.Error &&
                current.kind == PadErrorKind.WAKE_PING_FAILED &&
                current.uploadStillCounts)
    }

    private fun launchWakePingFireAndForget(payload: EmailWakePingPayload) {
        val sender = wakePingSender ?: return
        wakePingJob?.cancel()
        wakePingJob = scope.launch {
            val outcome = try {
                withContext(ioDispatcher) { sender.sendWakePing(payload) }
            } catch (e: CancellationException) {
                throw e
            } catch (t: Throwable) {
                WakePingOutcome.Failed(
                    message = t.message ?: t.javaClass.simpleName,
                    isAuthError = false
                )
            }

            when (outcome) {
                is WakePingOutcome.Sent -> {
                    val msgIdNote = outcome.messageId?.let { " (msg $it)" }.orEmpty()
                    val summary = "Email wake ping sent to ${outcome.recipient}$msgIdNote"
                    onWakePingLog(summary)
                    onStatusLog(summary)
                }
                is WakePingOutcome.Skipped -> {
                    val summary = "Email wake ping skipped: ${outcome.reason}"
                    onWakePingLog(summary)
                }
                is WakePingOutcome.Failed -> {
                    val summary = "Email wake ping failed (upload still counts): ${outcome.message}"
                    onWakePingLog(summary)
                    onStatusLog(summary)
                    // Surface wake-ping failure in pad error state without stopping Working
                    // polling or cancelling the upload/Explore session.
                    if (_state.value is InstructionsPadState.Working) {
                        _state.value = InstructionsPadState.Error(
                            message = "Upload succeeded (${payload.driveFileName}), but email wake ping failed: " +
                                "${outcome.message}\n\nYour upload still counts — Mark will pick it up via Drive polling.",
                            kind = PadErrorKind.WAKE_PING_FAILED,
                            retryAction = if (outcome.isAuthError) {
                                PadRetryAction.OPEN_DRIVE_SETUP
                            } else {
                                PadRetryAction.RETRY_WAKE_PING
                            },
                            savedWakePing = payload,
                            uploadStillCounts = true
                        )
                    }
                }
            }
        }
    }

    private fun checkDriveReadyNow(fromUserTap: Boolean) {
        if (!isWaitingForMark()) return
        if (isCheckingReadyNow || onDemandCheckJob?.isActive == true) return
        onDemandCheckJob = scope.launch {
            performReadyCheckOnce(fromUserTap = fromUserTap)
        }
    }

    private suspend fun performReadyCheckOnce(fromUserTap: Boolean) {
        if (!isWaitingForMark() || isCheckingReadyNow) return

        isCheckingReadyNow = true
        val initialWorking = _state.value as? InstructionsPadState.Working
        if (initialWorking != null) {
            _state.value = initialWorking.copy(checkingNow = true)
        }

        // Relay bundles poll the Worker result route (404 = still working).
        // READY tap then reuses the existing Drive sync + three-way merge + reload,
        // which Mark's listener publishes alongside the relay result.
        val relayBundleId = workingRelayBundleId
        if (relayBundleId != null && relayResultChecker != null && !fromUserTap) {
            val relayReady = try {
                withContext(ioDispatcher) { relayResultChecker.invoke(relayBundleId) }
            } catch (e: CancellationException) {
                isCheckingReadyNow = false
                throw e
            } catch (t: Throwable) {
                onStatusLog("Pad relay ready-poll skipped (${t.message ?: t.javaClass.simpleName})")
                false
            }
            isCheckingReadyNow = false
            lastReadyCheckMs = nowMs()
            if (!isWaitingForMark()) return
            if (relayReady) {
                workingPollJob?.cancel()
                workingPollJob = null
                onStatusLog("Pad READY: relay result posted for bundle $relayBundleId")
                _state.value = InstructionsPadState.Ready(changedSongNames = emptyList())
            } else {
                (_state.value as? InstructionsPadState.Working)?.let { working ->
                    _state.value = working.copy(checkingNow = false, lastCheckAtMs = lastReadyCheckMs)
                }
            }
            return
        }

        val result = try {
            withContext(ioDispatcher) { listDriveSongs() }
        } catch (e: CancellationException) {
            isCheckingReadyNow = false
            throw e
        } catch (t: Throwable) {
            Result.failure(t)
        }

        isCheckingReadyNow = false
        val now = nowMs()
        lastReadyCheckMs = now

        if (!isWaitingForMark()) return
        val latestWorking = _state.value as? InstructionsPadState.Working
        val driveFiles = result.getOrElse { err ->
            onStatusLog("Pad ready-poll skipped (${err.message ?: err.javaClass.simpleName})")
            if (latestWorking != null) {
                _state.value = latestWorking.copy(checkingNow = false, lastCheckAtMs = now)
            }
            if (fromUserTap) onStillWorkingFeedback()
            return
        }

        val detection = DriveReadyDetector.detect(
            driveFiles = driveFiles,
            syncedRecords = getSyncedRecords(),
            baselineSnapshot = workingBaseline
        )

        if (detection.isReady) {
            workingPollJob?.cancel()
            workingPollJob = null
            wakePingJob?.cancel()
            wakePingJob = null
            onStatusLog("Pad READY: detected updated Drive song(s): ${detection.changedSongs.joinToString()}")
            _state.value = InstructionsPadState.Ready(changedSongNames = detection.changedSongs)
        } else {
            if (latestWorking != null) {
                _state.value = latestWorking.copy(checkingNow = false, lastCheckAtMs = now)
            }
            if (fromUserTap) {
                onStillWorkingFeedback()
            }
        }
    }

    private fun startReadySyncAndReloadFlow() {
        cancelAllJobs()
        // Stop Explore polling if it was running while Mark worked so auto-reload has clear control.
        onStopExplorePolling()
        _state.value = InstructionsPadState.SyncingAndReloading(
            detail = "Syncing Mark's song…",
            isReloading = false
        )

        activeJob = scope.launch {
            val outcome = try {
                runReadySyncAndReload { phase, isReloading ->
                    if (_state.value is InstructionsPadState.SyncingAndReloading) {
                        _state.value = InstructionsPadState.SyncingAndReloading(
                            detail = phase,
                            isReloading = isReloading
                        )
                    }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (t: Throwable) {
                PadReadySyncOutcome.Failed(t.message ?: t.javaClass.simpleName)
            }

            if (_state.value !is InstructionsPadState.SyncingAndReloading) return@launch

            when (outcome) {
                is PadReadySyncOutcome.Succeeded -> {
                    workingBaseline = null
                    workingSessionId = null
                    workingRelayBundleId = null
                    onStatusLog("Pad ready sync+reload complete: ${outcome.summary}")
                    _state.value = InstructionsPadState.Idle
                }
                is PadReadySyncOutcome.NeedsUserConfirmation -> {
                    workingBaseline = null
                    workingSessionId = null
                    workingRelayBundleId = null
                    onStatusLog("Pad reload awaiting user confirmation: ${outcome.detail}")
                    _state.value = InstructionsPadState.Idle
                }
                is PadReadySyncOutcome.Blocked -> {
                    onStatusLog("Pad ready sync blocked: ${outcome.message}")
                    _state.value = InstructionsPadState.Error(
                        message = "${outcome.title}: ${outcome.message}",
                        kind = if (outcome.focusDriveAuth) PadErrorKind.DRIVE_SETUP else PadErrorKind.SYNC_BLOCKED,
                        retryAction = if (outcome.focusDriveAuth) {
                            PadRetryAction.OPEN_DRIVE_SETUP
                        } else {
                            PadRetryAction.OPEN_SYNC_SETUP
                        }
                    )
                }
                is PadReadySyncOutcome.Failed -> {
                    onStatusLog("Pad ready sync/reload failed: ${outcome.message}")
                    _state.value = InstructionsPadState.Error(
                        message = outcome.message,
                        kind = if (outcome.isReloadOnlyFailure) PadErrorKind.RELOAD_FAILED else PadErrorKind.SYNC_FAILED,
                        retryAction = PadRetryAction.READY_SYNC
                    )
                }
            }
        }
    }

    private fun cancelAllJobs() {
        activeJob?.cancel()
        activeJob = null
        recordingTimerJob?.cancel()
        recordingTimerJob = null
        workingPollJob?.cancel()
        workingPollJob = null
        onDemandCheckJob?.cancel()
        onDemandCheckJob = null
        wakePingJob?.cancel()
        wakePingJob = null
        isCheckingReadyNow = false
    }

    companion object {
        /** Maps raw MediaRecorder amplitude (`0..32767`) onto a perceptually responsive `0f..1f` curve. */
        fun normalizeAmplitude(rawAmplitude: Int): Float {
            if (rawAmplitude <= 0) return 0f
            val linear = (rawAmplitude.toFloat() / 24_000f).coerceIn(0f, 1f)
            return sqrt(linear).coerceIn(0f, 1f)
        }
    }
}
