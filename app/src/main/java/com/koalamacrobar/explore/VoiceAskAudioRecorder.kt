package com.koalamacrobar.explore

import android.content.Context
import android.media.MediaRecorder
import android.os.SystemClock
import java.io.File

/**
 * Abstraction over microphone recording so Voice ASK overlay logic can be unit-tested
 * without Android hardware audio APIs.
 */
interface VoiceRecorder {
    val isRecording: Boolean

    fun start(
        outputFile: File,
        maxDurationMs: Long = VoiceAskConstants.MAX_RECORDING_DURATION_MS,
        onAutoStop: () -> Unit = {},
        onError: (String) -> Unit = {}
    ): Result<Unit>

    /** Stops an active recording and returns the recorded duration in milliseconds. */
    fun stop(): Result<Long>

    /** Stops and releases the recorder, deleting any partial output file. */
    fun cancel()

    fun release()

    /**
     * Returns the latest raw microphone amplitude (`0..32767`) while recording, or `0` when idle.
     * Used by the floating INSTRUCTIONS pad to animate a Koala-like live recording waveform.
     */
    fun maxAmplitude(): Int = 0
}

/**
 * Records mono AAC audio into an `.m4a` container (`MPEG_4` + `AAC`, 44.1 kHz, 64 kbps)
 * using Android's `MediaRecorder(context)` API (minSdk 34).
 */
class AndroidVoiceRecorder(
    private val context: Context
) : VoiceRecorder {

    private var recorder: MediaRecorder? = null
    private var currentFile: File? = null
    private var startedElapsedRealtimeMs: Long = 0L

    @Volatile
    private var active: Boolean = false

    @Volatile
    private var reachedMaxDuration: Boolean = false

    override val isRecording: Boolean
        get() = active

    override fun start(
        outputFile: File,
        maxDurationMs: Long,
        onAutoStop: () -> Unit,
        onError: (String) -> Unit
    ): Result<Unit> {
        release()
        reachedMaxDuration = false

        return try {
            outputFile.parentFile?.mkdirs()
            if (outputFile.exists()) {
                outputFile.delete()
            }

            val mr = MediaRecorder(context).apply {
                setAudioSource(MediaRecorder.AudioSource.MIC)
                setOutputFormat(MediaRecorder.OutputFormat.MPEG_4)
                setAudioEncoder(MediaRecorder.AudioEncoder.AAC)
                setAudioChannels(VoiceAskConstants.AUDIO_CHANNELS)
                setAudioSamplingRate(VoiceAskConstants.AUDIO_SAMPLE_RATE_HZ)
                setAudioEncodingBitRate(VoiceAskConstants.AUDIO_BIT_RATE_BPS)
                setMaxDuration(maxDurationMs.coerceAtMost(Int.MAX_VALUE.toLong()).toInt())
                setOutputFile(outputFile.absolutePath)
                setOnInfoListener { _, what, _ ->
                    if (what == MediaRecorder.MEDIA_RECORDER_INFO_MAX_DURATION_REACHED) {
                        reachedMaxDuration = true
                        onAutoStop()
                    }
                }
                setOnErrorListener { _, what, extra ->
                    active = false
                    releaseInternal()
                    onError("Microphone recorder error ($what/$extra).")
                }
                prepare()
                start()
            }

            recorder = mr
            currentFile = outputFile
            startedElapsedRealtimeMs = SystemClock.elapsedRealtime()
            active = true
            Result.success(Unit)
        } catch (e: SecurityException) {
            releaseInternal()
            runCatching { outputFile.delete() }
            Result.failure(
                SecurityException(
                    "Microphone access blocked by Android (${e.message ?: "permission or background mic restriction"}).",
                    e
                )
            )
        } catch (e: Exception) {
            releaseInternal()
            runCatching { outputFile.delete() }
            Result.failure(
                IllegalStateException(
                    "Could not start microphone recording: ${e.message ?: e.javaClass.simpleName}",
                    e
                )
            )
        }
    }

    override fun stop(): Result<Long> {
        val mr = recorder
        val file = currentFile
        if (!active || mr == null || file == null) {
            releaseInternal()
            return Result.failure(IllegalStateException("Not currently recording."))
        }

        val durationMs = (SystemClock.elapsedRealtime() - startedElapsedRealtimeMs).coerceAtLeast(0L)
        val wasAutoStopped = reachedMaxDuration
        active = false

        return try {
            mr.stop()
            releaseInternal()
            if (!file.exists() || file.length() <= 0L) {
                runCatching { file.delete() }
                Result.failure(
                    IllegalStateException("Recording produced an empty audio file. Try again.")
                )
            } else {
                Result.success(durationMs)
            }
        } catch (e: RuntimeException) {
            // When MEDIA_RECORDER_INFO_MAX_DURATION_REACHED fires, Android may already have
            // stopped and finalized the file internally, causing mr.stop() to throw
            // IllegalStateException. Preserve the finalized file instead of deleting it.
            releaseInternal()
            if (wasAutoStopped && file.exists() && file.length() > 0L) {
                Result.success(durationMs)
            } else {
                runCatching { file.delete() }
                val detail = if (durationMs < VoiceAskConstants.MIN_VALID_RECORDING_DURATION_MS) {
                    "Recording was too short — speak for a moment before tapping Send."
                } else {
                    "Failed to finalize audio recording: ${e.message ?: e.javaClass.simpleName}"
                }
                Result.failure(IllegalStateException(detail, e))
            }
        }
    }

    override fun cancel() {
        val mr = recorder
        val file = currentFile
        active = false
        reachedMaxDuration = false
        if (mr != null) {
            runCatching { mr.stop() }
        }
        releaseInternal()
        if (file != null) {
            runCatching { file.delete() }
        }
    }

    override fun release() {
        active = false
        reachedMaxDuration = false
        releaseInternal()
    }

    override fun maxAmplitude(): Int {
        val mr = recorder ?: return 0
        if (!active) return 0
        return runCatching { mr.maxAmplitude.coerceAtLeast(0) }.getOrDefault(0)
    }

    private fun releaseInternal() {
        val mr = recorder
        recorder = null
        currentFile = null
        reachedMaxDuration = false
        if (mr != null) {
            runCatching { mr.setOnInfoListener(null) }
            runCatching { mr.setOnErrorListener(null) }
            runCatching { mr.reset() }
            runCatching { mr.release() }
        }
    }
}
