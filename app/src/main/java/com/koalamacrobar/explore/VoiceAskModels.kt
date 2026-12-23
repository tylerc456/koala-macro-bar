package com.koalamacrobar.explore

import org.json.JSONObject
import java.io.File
import java.util.Locale

object VoiceAskConstants {
    const val PROMPT_AUDIO_FILE_NAME = "prompt.m4a"
    const val PROMPT_AUDIO_MIME_TYPE = "audio/mp4"
    const val ASK_METADATA_FILE_NAME = "ask.json"
    const val ASK_TYPE_VOICE = "voice-ask"

    const val MAX_RECORDING_DURATION_MS = 2L * 60L * 1000L // 2 minutes
    const val MIN_VALID_RECORDING_DURATION_MS = 250L
    const val TIMER_TICK_INTERVAL_MS = 200L
    const val SENT_AUTO_DISMISS_DELAY_MS = 1_800L

    /** Fallback Drive `explore` folder ID if `bridgeFolderId` was not yet picked in prefs. */
    const val DEFAULT_EXPLORE_FOLDER_ID = "1c_E59A59a8JwWzelZwjt0OIuWqFnKPbF"

    const val AUDIO_CHANNELS = 1
    const val AUDIO_SAMPLE_RATE_HZ = 44_100
    const val AUDIO_BIT_RATE_BPS = 64_000
}

data class VoiceAskMetadata(
    val type: String = VoiceAskConstants.ASK_TYPE_VOICE,
    val createdAt: String,
    val durationMs: Long,
    val appVersion: String
)

data class VoiceAskRecording(
    val audioFile: File,
    val durationMs: Long,
    val createdAtIso: String
)

data class VoiceAskCapturedScreen(
    val file: File,
    val width: Int,
    val height: Int
)

/**
 * Tracks partial progress across upload retries so a transient failure mid-upload never
 * duplicates already-uploaded files or leaks empty Drive session folders on Retry.
 */
data class VoiceAskUploadState(
    val sessionFolder: DriveFolder? = null,
    val audioUploaded: Boolean = false,
    val audioFileId: String? = null,
    val askJsonUploaded: Boolean = false,
    val capturedScreen: VoiceAskCapturedScreen? = null,
    val screenshotAttempted: Boolean = false,
    val screenshotUploaded: Boolean = false,
    val stepMetaUploaded: Boolean = false
)

data class VoiceAskUploadResult(
    val sessionFolder: DriveFolder,
    val screenshotUploaded: Boolean,
    val screenWidth: Int?,
    val screenHeight: Int?,
    val audioFileId: String? = null
)

sealed interface VoiceAskUploadOutcome {
    data class Success(val result: VoiceAskUploadResult) : VoiceAskUploadOutcome

    data class Failure(
        val message: String,
        val retryState: VoiceAskUploadState,
        val isAuthError: Boolean = false
    ) : VoiceAskUploadOutcome
}

sealed interface VoiceAskPanelState {
    data object Hidden : VoiceAskPanelState

    data class NeedsMicPermission(
        val message: String
    ) : VoiceAskPanelState

    data class NeedsDriveSetup(
        val message: String
    ) : VoiceAskPanelState

    data class Recording(
        val elapsedMs: Long,
        val maxDurationMs: Long = VoiceAskConstants.MAX_RECORDING_DURATION_MS
    ) : VoiceAskPanelState

    data class Recorded(
        val recording: VoiceAskRecording,
        val statusMessage: String
    ) : VoiceAskPanelState

    data class RecordingError(
        val message: String
    ) : VoiceAskPanelState

    data class Uploading(
        val phase: String,
        val durationMs: Long
    ) : VoiceAskPanelState

    data class UploadError(
        val recording: VoiceAskRecording,
        val message: String,
        val retryState: VoiceAskUploadState
    ) : VoiceAskPanelState

    data class Sent(
        val sessionId: String,
        val statusText: String = "Sent, Mark is on it"
    ) : VoiceAskPanelState
}

object VoiceAskJsonCodec {

    fun serializeAskMetadata(metadata: VoiceAskMetadata): String {
        val obj = JSONObject()
        obj.put("type", metadata.type)
        obj.put("created_at", metadata.createdAt)
        obj.put("duration_ms", metadata.durationMs.coerceAtLeast(0L))
        obj.put("app_version", metadata.appVersion)
        return obj.toString(2) + "\n"
    }

    fun formatDuration(ms: Long): String {
        val totalSeconds = (ms.coerceAtLeast(0L) / 1_000L).toInt()
        val minutes = totalSeconds / 60
        val seconds = totalSeconds % 60
        return String.format(Locale.US, "%d:%02d", minutes, seconds)
    }

    fun formatElapsedWithCap(
        elapsedMs: Long,
        maxDurationMs: Long = VoiceAskConstants.MAX_RECORDING_DURATION_MS
    ): String {
        val clamped = elapsedMs.coerceIn(0L, maxDurationMs)
        return "${formatDuration(clamped)} / ${formatDuration(maxDurationMs)}"
    }
}
