package com.koalamacrobar.overlay

import com.koalamacrobar.explore.EmailWakePingPayload
import com.koalamacrobar.explore.VoiceAskConstants
import com.koalamacrobar.explore.VoiceAskRecording
import com.koalamacrobar.explore.VoiceAskUploadResult
import com.koalamacrobar.explore.VoiceAskUploadState
import com.koalamacrobar.sync.DriveSongFile
import com.koalamacrobar.sync.KoalaSyncPlanner
import com.koalamacrobar.sync.SyncedSongRecord
import java.util.Locale
import kotlin.math.roundToInt

object InstructionsPadConstants {
    /** Periodic Drive metadata poll interval while in [InstructionsPadState.Working] (30–60s range). */
    const val READY_POLL_INTERVAL_MS = 45_000L

    /** Relay result poll interval while WORKING on a relay bundle (cheap 404 check). */
    const val RELAY_POLL_INTERVAL_MS = 5_000L

    /** Minimum gap between Koala-foreground triggered Drive checks while in WORKING state. */
    const val FOREGROUND_CHECK_MIN_INTERVAL_MS = 5_000L

    /** Timer/waveform sample tick interval while recording on the floating pad. */
    const val RECORDING_TICK_INTERVAL_MS = 150L

    /** Maximum pad recording duration (matches Voice ASK cap). */
    const val MAX_RECORDING_DURATION_MS = VoiceAskConstants.MAX_RECORDING_DURATION_MS

    /** File name prefix for the copy uploaded to `Agent Bridge/instructions-inbox/`. */
    const val PAD_INBOX_FILE_PREFIX = "instructions-pad-"

    /** Idle alpha when semi-transparent mode is enabled in the long-press menu. */
    const val SEMI_TRANSPARENT_IDLE_ALPHA = 0.52f

    // Default Bank A top-left (pad 0) geometry fractions calibrated on 1080x2340 S23 + VM Koala.
    const val DEFAULT_X_FRACTION = 0.0296f
    const val DEFAULT_Y_FRACTION = 0.517f
    const val DEFAULT_WIDTH_FRACTION = 0.215f
    const val DEFAULT_HEIGHT_FRACTION = 0.0945f

    const val MIN_PAD_WIDTH_DP = 72f
    const val MAX_PAD_WIDTH_DP = 112f
    const val MIN_PAD_HEIGHT_DP = 68f
    const val MAX_PAD_HEIGHT_DP = 108f
}

/** Screen placement and size of the floating INSTRUCTIONS pad in pixels. */
data class PadRectPx(
    val x: Int,
    val y: Int,
    val width: Int,
    val height: Int
)

/**
 * Pure JVM placement math for defaulting the floating pad over Koala Bank A top-left (pad 0)
 * and clamping dragged/restored coordinates safely within screen bounds.
 */
object PadGeometry {

    fun defaultRect(
        screenWidth: Int,
        screenHeight: Int,
        density: Float
    ): PadRectPx {
        val safeW = screenWidth.coerceAtLeast(1)
        val safeH = screenHeight.coerceAtLeast(1)
        val safeDensity = density.coerceAtLeast(1f)

        val minW = (InstructionsPadConstants.MIN_PAD_WIDTH_DP * safeDensity).roundToInt()
        val maxW = (InstructionsPadConstants.MAX_PAD_WIDTH_DP * safeDensity).roundToInt()
        val minH = (InstructionsPadConstants.MIN_PAD_HEIGHT_DP * safeDensity).roundToInt()
        val maxH = (InstructionsPadConstants.MAX_PAD_HEIGHT_DP * safeDensity).roundToInt()

        val padW = (safeW * InstructionsPadConstants.DEFAULT_WIDTH_FRACTION)
            .roundToInt()
            .coerceIn(minW, maxW)
            .coerceAtMost(safeW)
        val padH = (safeH * InstructionsPadConstants.DEFAULT_HEIGHT_FRACTION)
            .roundToInt()
            .coerceIn(minH, maxH)
            .coerceAtMost(safeH)

        val rawX = (safeW * InstructionsPadConstants.DEFAULT_X_FRACTION).roundToInt()
        val rawY = (safeH * InstructionsPadConstants.DEFAULT_Y_FRACTION).roundToInt()

        val (clampedX, clampedY) = clampPosition(
            x = rawX,
            y = rawY,
            padWidth = padW,
            padHeight = padH,
            screenWidth = safeW,
            screenHeight = safeH
        )
        return PadRectPx(x = clampedX, y = clampedY, width = padW, height = padH)
    }

    fun clampPosition(
        x: Int,
        y: Int,
        padWidth: Int,
        padHeight: Int,
        screenWidth: Int,
        screenHeight: Int
    ): Pair<Int, Int> {
        val maxX = (screenWidth - padWidth).coerceAtLeast(0)
        val maxY = (screenHeight - padHeight).coerceAtLeast(0)
        return x.coerceIn(0, maxX) to y.coerceIn(0, maxY)
    }
}

enum class PadErrorKind {
    MIC_PERMISSION,
    DRIVE_SETUP,
    SYNC_BLOCKED,
    SYNC_FAILED,
    RECORDING_FAILED,
    UPLOAD_FAILED,
    RELOAD_FAILED,
    WAKE_PING_FAILED
}

enum class PadRetryAction {
    PRE_RECORD_SYNC,
    START_RECORDING,
    UPLOAD_RECORDING,
    LAYOUT_CLEANUP,
    TEXT_INSTRUCTION,
    READY_SYNC,
    RETRY_WAKE_PING,
    OPEN_MIC_PERMISSION,
    OPEN_DRIVE_SETUP,
    OPEN_SYNC_SETUP
}

/**
 * Partial upload state preserved across retries so a transient failure never duplicates
 * Explore session folders or already-uploaded files in `instructions-inbox`.
 */
data class InstructionsPadUploadState(
    val voiceAskRetryState: VoiceAskUploadState = VoiceAskUploadState(),
    val voiceAskResult: VoiceAskUploadResult? = null,
    val inboxFolderId: String? = null,
    val inboxBaseName: String? = null,
    val inboxAudioFileName: String? = null,
    val inboxAudioFileId: String? = null,
    val inboxAudioUploaded: Boolean = false,
    val inboxMetadataUploaded: Boolean = false,
    val handoffSongName: String? = null,
    val handoffSongFileName: String? = null,
    val handoffSongUploaded: Boolean = false,
    val relayBundleId: String? = null
)

data class LayoutCleanupUploadResult(
    val metadataFileName: String,
    val metadataFileId: String,
    val handoffSongName: String,
    val handoffSongFileName: String,
    val uploadedAtIso: String,
    /** Non-null when the bundle went through the Cloudflare relay instead of Drive. */
    val relayBundleId: String? = null
)

sealed interface LayoutCleanupUploadOutcome {
    data class Success(val result: LayoutCleanupUploadResult) : LayoutCleanupUploadOutcome
    data class Failure(
        val message: String,
        val retryState: InstructionsPadUploadState,
        val isAuthError: Boolean = false
    ) : LayoutCleanupUploadOutcome
}

data class InstructionsPadUploadResult(
    val voiceAskResult: VoiceAskUploadResult,
    val inboxAudioFileName: String?,
    val inboxAudioFileId: String? = null,
    val uploadedAtIso: String? = null,
    /** Non-null when the bundle went through the Cloudflare relay instead of Drive. */
    val relayBundleId: String? = null
)

sealed interface InstructionsPadUploadOutcome {
    data class Success(val result: InstructionsPadUploadResult) : InstructionsPadUploadOutcome
    data class Failure(
        val message: String,
        val retryState: InstructionsPadUploadState,
        val isAuthError: Boolean = false
    ) : InstructionsPadUploadOutcome
}

/** Outcome of the pre-record sync step (`IDLE` tap -> sync -> record). */
sealed interface PadSyncOutcome {
    data object Succeeded : PadSyncOutcome
    data class Blocked(
        val title: String,
        val message: String,
        val focusDriveAuth: Boolean
    ) : PadSyncOutcome

    data class Failed(val message: String) : PadSyncOutcome
}

/** Outcome of the `READY` tap sync + auto-reload step. */
sealed interface PadReadySyncOutcome {
    data class Succeeded(val summary: String) : PadReadySyncOutcome
    data class NeedsUserConfirmation(val detail: String) : PadReadySyncOutcome
    data class Blocked(
        val title: String,
        val message: String,
        val focusDriveAuth: Boolean
    ) : PadReadySyncOutcome

    data class Failed(
        val message: String,
        val isReloadOnlyFailure: Boolean = false
    ) : PadReadySyncOutcome
}

/**
 * Complete state machine for the single floating Koala INSTRUCTIONS pad.
 */
sealed interface InstructionsPadState {
    /** Yellow Koala sample pad, label `INSTRUCTIONS`, subtle pulse. */
    data object Idle : InstructionsPadState

    /** Pre-record sync running (download latest song + upload any pending instructions). */
    data class SyncingBeforeRecord(
        val detail: String = "Syncing…"
    ) : InstructionsPadState

    /** Red Koala recording pad, elapsed time + live waveform; tap stops and uploads. */
    data class Recording(
        val elapsedMs: Long,
        val maxDurationMs: Long = InstructionsPadConstants.MAX_RECORDING_DURATION_MS,
        val amplitude: Float = 0f
    ) : InstructionsPadState

    /** Uploading recorded instructions audio to Drive (Explore session + instructions-inbox). */
    data class Uploading(
        val phase: String,
        val durationMs: Long
    ) : InstructionsPadState

    /** Animated pad (`MARK WORKING`); polls Drive periodically, on Koala foreground, or on tap. */
    data class Working(
        val sessionId: String? = null,
        val checkingNow: Boolean = false,
        val lastCheckAtMs: Long? = null
    ) : InstructionsPadState

    /** Bright glowing pad (`READY - TAP TO SYNC`); tap syncs + auto-reloads in Koala (no record). */
    data class Ready(
        val changedSongNames: List<String> = emptyList()
    ) : InstructionsPadState

    /** Running sync download + auto-reload after tapping the glowing READY pad. */
    data class SyncingAndReloading(
        val detail: String = "Syncing…",
        val isReloading: Boolean = false
    ) : InstructionsPadState

    /** Distinct error state; tap shows error detail & retry; long-press menu always available. */
    data class Error(
        val message: String,
        val kind: PadErrorKind,
        val retryAction: PadRetryAction,
        val savedRecording: VoiceAskRecording? = null,
        val savedUploadState: InstructionsPadUploadState? = null,
        val savedWakePing: EmailWakePingPayload? = null,
        val savedTextInstruction: String? = null,
        val uploadStillCounts: Boolean = false
    ) : InstructionsPadState
}

/** Lightweight fingerprint of one Drive `.koala` song used to detect new or updated outputs from Mark. */
data class DriveSongFingerprint(
    val id: String,
    val name: String,
    val size: Long?,
    val md5Checksum: String?,
    val modifiedTime: String?
) {
    fun matches(other: DriveSongFingerprint): Boolean {
        if (size != other.size) return false
        if (!md5Checksum.isNullOrBlank() && !other.md5Checksum.isNullOrBlank()) {
            return md5Checksum.equals(other.md5Checksum, ignoreCase = true)
        }
        return id == other.id && modifiedTime == other.modifiedTime
    }

    companion object {
        fun from(file: DriveSongFile): DriveSongFingerprint = DriveSongFingerprint(
            id = file.id,
            name = file.name,
            size = file.size,
            md5Checksum = file.md5Checksum,
            modifiedTime = file.modifiedTime
        )
    }
}

data class ReadyDetectionResult(
    val isReady: Boolean,
    val changedSongs: List<String>
)

/**
 * Pure JVM detector determining whether Mark published a new or modified `.koala` song in
 * Agent Bridge root compared against last synced records and the baseline taken when entering
 * [InstructionsPadState.Working].
 */
object DriveReadyDetector {

    fun snapshot(driveFiles: List<DriveSongFile>): Map<String, DriveSongFingerprint> {
        return newestValidSongsByName(driveFiles).mapValues { (_, file) ->
            DriveSongFingerprint.from(file)
        }
    }

    fun detect(
        driveFiles: List<DriveSongFile>,
        syncedRecords: List<SyncedSongRecord>,
        baselineSnapshot: Map<String, DriveSongFingerprint>? = null
    ): ReadyDetectionResult {
        val newestByName = newestValidSongsByName(driveFiles)
        if (newestByName.isEmpty()) {
            return ReadyDetectionResult(isReady = false, changedSongs = emptyList())
        }

        val recordsByName = syncedRecords.associateBy { it.localName.lowercase(Locale.US) }
        val changed = mutableListOf<String>()

        for ((lowerName, driveFile) in newestByName) {
            val currentFp = DriveSongFingerprint.from(driveFile)
            val syncedRec = recordsByName[lowerName]
            val matchesSynced = syncedRec != null && KoalaSyncPlanner.sameContent(driveFile, syncedRec)
            if (matchesSynced) {
                continue
            }

            if (baselineSnapshot != null) {
                val baselineFp = baselineSnapshot[lowerName]
                if (baselineFp != null && currentFp.matches(baselineFp)) {
                    // Present and unchanged since before Mark started working (e.g. a skipped song).
                    continue
                }
            }

            changed += driveFile.name
        }

        return ReadyDetectionResult(
            isReady = changed.isNotEmpty(),
            changedSongs = changed.sortedBy { it.lowercase(Locale.US) }
        )
    }

    private fun newestValidSongsByName(driveFiles: List<DriveSongFile>): Map<String, DriveSongFile> {
        return driveFiles
            .filter { KoalaSyncPlanner.validateName(it.name) == null && it.size != null }
            .groupBy { it.name.lowercase(Locale.US) }
            .mapValues { (_, group) ->
                KoalaSyncPlanner.sortDriveDuplicatesNewestFirst(group).first()
            }
    }
}
