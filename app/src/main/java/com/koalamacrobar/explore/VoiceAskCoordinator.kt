package com.koalamacrobar.explore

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

/**
 * State machine coordinating the overlay Voice ASK flow:
 * permission/setup checks -> microphone recording (2 min auto-stop) -> Drive upload ->
 * Explore handoff -> "Sent, Mark is on it" confirmation -> auto-dismiss.
 *
 * Audio files are stored in [storageDir] and NEVER deleted until upload confirms or the
 * user explicitly taps Cancel.
 */
class VoiceAskCoordinator(
    private val scope: CoroutineScope,
    private val recorder: VoiceRecorder,
    private val uploader: VoiceAskUploader,
    private val storageDir: File,
    private val hasMicPermission: () -> Boolean,
    private val isDriveConfigured: () -> Boolean,
    private val getBridgeFolderId: () -> String?,
    private val onAcquireMicForeground: () -> Result<Unit>,
    private val onReleaseMicForeground: () -> Unit,
    private val onBeforeScreenshot: (suspend () -> Unit)? = null,
    private val onAfterScreenshot: (suspend () -> Unit)? = null,
    private val onUploadConfirmed: (VoiceAskUploadResult) -> Unit,
    private val onStatusLog: (String) -> Unit = {},
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
    private val nowMs: () -> Long = { System.currentTimeMillis() },
    private val nowIso: () -> String = { Instant.ofEpochMilli(nowMs()).toString() },
    private val sleepFn: suspend (Long) -> Unit = { ms -> delay(ms) },
    private val maxRecordingDurationMs: Long = VoiceAskConstants.MAX_RECORDING_DURATION_MS,
    private val timerTickMs: Long = VoiceAskConstants.TIMER_TICK_INTERVAL_MS,
    private val sentDismissDelayMs: Long = VoiceAskConstants.SENT_AUTO_DISMISS_DELAY_MS
) {

    private val _state = MutableStateFlow<VoiceAskPanelState>(VoiceAskPanelState.Hidden)
    val state: StateFlow<VoiceAskPanelState> = _state.asStateFlow()

    val isActive: Boolean
        get() = _state.value !is VoiceAskPanelState.Hidden

    private var timerJob: Job? = null
    private var uploadJob: Job? = null
    private var dismissJob: Job? = null
    private var recordingStartMs: Long = 0L

    fun pendingAudioFile(): File = File(storageDir, VoiceAskConstants.PROMPT_AUDIO_FILE_NAME)

    fun openAndStartRecording() {
        when (_state.value) {
            is VoiceAskPanelState.Recording,
            is VoiceAskPanelState.Uploading,
            is VoiceAskPanelState.Recorded,
            is VoiceAskPanelState.UploadError -> {
                // Keep active panel / unsent recording visible so nothing is silently dropped.
                return
            }
            else -> Unit
        }

        dismissJob?.cancel()
        dismissJob = null

        if (!isDriveConfigured()) {
            _state.value = VoiceAskPanelState.NeedsDriveSetup(
                "Sign in to Google Drive in Koala Macro Bar setup first."
            )
            return
        }

        if (!hasMicPermission()) {
            _state.value = VoiceAskPanelState.NeedsMicPermission(
                "Allow Microphone access once to record voice prompts for Mark without leaving Koala."
            )
            return
        }

        startRecordingInternal()
    }

    fun stopAndSend() {
        when (val current = _state.value) {
            is VoiceAskPanelState.Recording -> {
                stopTimer()
                val stopResult = recorder.stop()
                onReleaseMicForeground()

                val durationMs = stopResult.getOrElse { err ->
                    _state.value = VoiceAskPanelState.RecordingError(
                        err.message ?: "Failed to save microphone recording."
                    )
                    return
                }

                val recording = VoiceAskRecording(
                    audioFile = pendingAudioFile(),
                    durationMs = durationMs.coerceAtLeast(1L),
                    createdAtIso = nowIso()
                )
                startUpload(recording, VoiceAskUploadState())
            }
            is VoiceAskPanelState.Recorded -> {
                startUpload(current.recording, VoiceAskUploadState())
            }
            is VoiceAskPanelState.UploadError -> {
                startUpload(current.recording, current.retryState)
            }
            else -> Unit
        }
    }

    fun retry() {
        when (val current = _state.value) {
            is VoiceAskPanelState.RecordingError -> openAndStartRecording()
            is VoiceAskPanelState.UploadError -> startUpload(current.recording, current.retryState)
            is VoiceAskPanelState.Recorded -> startUpload(current.recording, VoiceAskUploadState())
            is VoiceAskPanelState.NeedsMicPermission -> openAndStartRecording()
            is VoiceAskPanelState.NeedsDriveSetup -> openAndStartRecording()
            else -> Unit
        }
    }

    fun cancel() {
        stopTimer()
        uploadJob?.cancel()
        uploadJob = null
        dismissJob?.cancel()
        dismissJob = null

        val previous = _state.value
        if (recorder.isRecording) {
            recorder.cancel()
        }
        onReleaseMicForeground()

        // Explicit user cancel: remove unsent local audio & temporary screenshot.
        runCatching { pendingAudioFile().delete() }
        if (previous is VoiceAskPanelState.UploadError) {
            previous.retryState.capturedScreen?.file?.let { runCatching { it.delete() } }
        }

        _state.value = VoiceAskPanelState.Hidden
    }

    fun notifyMicPermissionDenied(permanentlyDenied: Boolean) {
        val message = if (permanentlyDenied) {
            "Microphone permission denied. Open App Settings to enable Microphone for Koala Macro Bar."
        } else {
            "Microphone permission is required to record voice prompts without leaving Koala."
        }
        _state.value = VoiceAskPanelState.NeedsMicPermission(message)
    }

    fun destroy() {
        stopTimer()
        uploadJob?.cancel()
        uploadJob = null
        dismissJob?.cancel()
        dismissJob = null
        if (recorder.isRecording) {
            recorder.cancel()
        } else {
            recorder.release()
        }
        onReleaseMicForeground()
        _state.value = VoiceAskPanelState.Hidden
    }

    private fun startRecordingInternal() {
        val fgResult = onAcquireMicForeground()
        if (fgResult.isFailure) {
            onReleaseMicForeground()
            val errMsg = fgResult.exceptionOrNull()?.message
                ?: "Android blocked microphone foreground service."
            _state.value = VoiceAskPanelState.RecordingError(errMsg)
            onStatusLog("Voice ASK mic service error: $errMsg")
            return
        }

        storageDir.mkdirs()
        val outputFile = pendingAudioFile()
        val startResult = recorder.start(
            outputFile = outputFile,
            maxDurationMs = maxRecordingDurationMs,
            onAutoStop = {
                scope.launch { handleAutoStop() }
            },
            onError = { message ->
                scope.launch { handleRecorderAsyncError(message) }
            }
        )

        if (startResult.isFailure) {
            onReleaseMicForeground()
            val errMsg = startResult.exceptionOrNull()?.message
                ?: "Could not start microphone recording."
            _state.value = VoiceAskPanelState.RecordingError(errMsg)
            onStatusLog("Voice ASK recorder error: $errMsg")
            return
        }

        recordingStartMs = nowMs()
        _state.value = VoiceAskPanelState.Recording(
            elapsedMs = 0L,
            maxDurationMs = maxRecordingDurationMs
        )

        stopTimer()
        timerJob = scope.launch {
            while (_state.value is VoiceAskPanelState.Recording) {
                sleepFn(timerTickMs)
                if (_state.value !is VoiceAskPanelState.Recording) break
                val elapsed = (nowMs() - recordingStartMs).coerceAtLeast(0L)
                if (elapsed >= maxRecordingDurationMs) {
                    handleAutoStop()
                    break
                }
                _state.value = VoiceAskPanelState.Recording(
                    elapsedMs = elapsed,
                    maxDurationMs = maxRecordingDurationMs
                )
            }
        }
    }

    private fun handleAutoStop() {
        if (_state.value !is VoiceAskPanelState.Recording) return
        stopTimer()

        val stopResult = recorder.stop()
        onReleaseMicForeground()

        val durationMs = stopResult.getOrElse { err ->
            _state.value = VoiceAskPanelState.RecordingError(
                err.message ?: "Recording stopped at limit, but failed to save audio."
            )
            return
        }

        val recording = VoiceAskRecording(
            audioFile = pendingAudioFile(),
            durationMs = durationMs.coerceIn(1L, maxRecordingDurationMs),
            createdAtIso = nowIso()
        )
        _state.value = VoiceAskPanelState.Recorded(
            recording = recording,
            statusMessage = "Max ${VoiceAskJsonCodec.formatDuration(maxRecordingDurationMs)} reached — tap Send or Cancel."
        )
    }

    private fun handleRecorderAsyncError(message: String) {
        if (_state.value !is VoiceAskPanelState.Recording) return
        stopTimer()
        recorder.cancel()
        onReleaseMicForeground()
        _state.value = VoiceAskPanelState.RecordingError(message)
        onStatusLog("Voice ASK recording failed: $message")
    }

    private fun startUpload(
        recording: VoiceAskRecording,
        retryState: VoiceAskUploadState
    ) {
        uploadJob?.cancel()
        dismissJob?.cancel()
        dismissJob = null

        _state.value = VoiceAskPanelState.Uploading(
            phase = "Preparing upload...",
            durationMs = recording.durationMs
        )

        uploadJob = scope.launch {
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
                                if (_state.value is VoiceAskPanelState.Uploading) {
                                    _state.value = VoiceAskPanelState.Uploading(
                                        phase = phase,
                                        durationMs = recording.durationMs
                                    )
                                }
                            }
                        }
                    )
                }

                when (outcome) {
                    is VoiceAskUploadOutcome.Success -> {
                        val result = outcome.result
                        onStatusLog(
                            "Sent voice ASK (${VoiceAskJsonCodec.formatDuration(recording.durationMs)}) -> ${result.sessionFolder.name}"
                        )
                        onUploadConfirmed(result)
                        _state.value = VoiceAskPanelState.Sent(
                            sessionId = result.sessionFolder.name,
                            statusText = "Sent, Mark is on it"
                        )
                        dismissJob = scope.launch {
                            sleepFn(sentDismissDelayMs)
                            if (_state.value is VoiceAskPanelState.Sent) {
                                _state.value = VoiceAskPanelState.Hidden
                            }
                        }
                    }
                    is VoiceAskUploadOutcome.Failure -> {
                        onStatusLog("Voice ASK upload failed: ${outcome.message}")
                        _state.value = VoiceAskPanelState.UploadError(
                            recording = recording,
                            message = outcome.message,
                            retryState = outcome.retryState
                        )
                    }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                val msg = e.message ?: "Unexpected upload error (${e.javaClass.simpleName}). Audio kept locally."
                onStatusLog("Voice ASK upload error: $msg")
                _state.value = VoiceAskPanelState.UploadError(
                    recording = recording,
                    message = msg,
                    retryState = retryState
                )
            }
        }
    }

    private fun stopTimer() {
        timerJob?.cancel()
        timerJob = null
    }
}
