package com.koalamacrobar.explore

object ExploreConstants {
    const val MAX_STEPS = 200
    const val MAX_BATCH_STEPS = 50
    const val MAX_TOTAL_ACTIONS = 1000
    const val MAX_DURATION_MS = 4L * 60L * 60L * 1000L // 4 hours
    const val POLL_INTERVAL_MS = 2_000L // 2 seconds
    const val POLL_TIMEOUT_MS = 30L * 60L * 1000L // 30 minutes
    const val DEFAULT_DELAY_AFTER_MS = 800L
    const val MAX_DELAY_AFTER_MS = 30_000L
    const val TAP_DURATION_MS = 50L
    const val LONG_PRESS_DURATION_MS = 700L
    const val DEFAULT_SWIPE_DURATION_MS = 300L
    const val MIN_SWIPE_DURATION_MS = 50L
    const val MAX_SWIPE_DURATION_MS = 2_000L

    const val DEFAULT_BRIDGE_FOLDER_NAME = "Agent Bridge"
    const val EXPLORE_SUBFOLDER_NAME = "explore"
    const val EXPLORE_LOG_FILE_NAME = "explore-log.json"

    // Scoped as narrowly as possible: drive.file for creating/uploading files,
    // plus optional drive.readonly for listing existing folders and reading
    // external agent action files (never full drive write/delete access).
    const val DRIVE_FILE_SCOPE = "https://www.googleapis.com/auth/drive.file"
    const val DRIVE_READONLY_SCOPE = "https://www.googleapis.com/auth/drive.readonly"

    // Narrow Gmail scope for sending wake-ping emails after INSTRUCTIONS pad uploads.
    const val GMAIL_SEND_SCOPE = "https://www.googleapis.com/auth/gmail.send"
}

/** Identifies how an ExploreForegroundService session was initiated. */
enum class ExploreSessionOrigin(val wireValue: String) {
    /** User explicitly started Explore Mode from dashboard or pad long-press menu. */
    EXPLICIT_EXPLORE("explicit_explore"),

    /** User explicitly started Voice ASK from the menu / overlay. */
    VOICE_ASK("voice_ask"),

    /** User started legacy ASK (which foregrounds Muse). */
    LEGACY_ASK("legacy_ask"),

    /** Background polling session originated from the floating INSTRUCTIONS pad recording loop. */
    INSTRUCTIONS_PAD("instructions_pad");

    companion object {
        fun fromWireValue(value: String?): ExploreSessionOrigin {
            val normalized = value?.trim()?.lowercase()
            return entries.firstOrNull { it.wireValue == normalized } ?: EXPLICIT_EXPLORE
        }
    }
}

/**
 * Pure JVM policy deciding whether the persistent top Explore status banner
 * ("Exploring - step N - tap STOP to end") should be displayed for a session.
 *
 * Sessions originated from the floating INSTRUCTIONS pad suppress the Explore banner by
 * default because the pad itself already communicates working/ready state and keeps STOP /
 * STOP EXPLORE accessible in its long-press menu. Explicit Explore and ASK sessions always
 * show the banner, and users can opt back in via [showBannerForPadSessions].
 */
object ExploreBannerPolicy {
    const val DEFAULT_SHOW_BANNER_FOR_PAD_SESSIONS = false

    fun shouldShowBanner(
        origin: ExploreSessionOrigin,
        showBannerForPadSessions: Boolean = DEFAULT_SHOW_BANNER_FOR_PAD_SESSIONS
    ): Boolean = when (origin) {
        ExploreSessionOrigin.INSTRUCTIONS_PAD -> showBannerForPadSessions
        ExploreSessionOrigin.EXPLICIT_EXPLORE,
        ExploreSessionOrigin.VOICE_ASK,
        ExploreSessionOrigin.LEGACY_ASK -> true
    }

    /**
     * Suppresses noisy "Explore ended / Stopping Explore" toasts when the Explore banner is
     * suppressed for a pad-originated session so only the pad itself is visible during the loop.
     */
    fun shouldShowLifecycleToasts(
        origin: ExploreSessionOrigin,
        showBannerForPadSessions: Boolean = DEFAULT_SHOW_BANNER_FOR_PAD_SESSIONS
    ): Boolean = shouldShowBanner(origin, showBannerForPadSessions)
}

enum class ExploreActionType(val wireValue: String) {
    TAP("tap"),
    LONG_PRESS("long_press"),
    SWIPE("swipe"),
    BACK("back"),
    GLOBAL("global"),
    BATCH("batch"),
    DONE("done"),
    STOP("stop");

    companion object {
        fun fromWireValue(value: String): ExploreActionType {
            val normalized = value.trim().lowercase()
            return entries.firstOrNull { it.wireValue == normalized }
                ?: throw IllegalArgumentException("Unsupported explore action: '$value'")
        }
    }
}

enum class ExploreGlobalAction(val wireValue: String) {
    HOME("home"),
    RECENTS("recents"),
    NOTIFICATIONS("notifications"),
    QUICK_SETTINGS("quick_settings");

    companion object {
        fun fromWireValue(value: String): ExploreGlobalAction {
            val normalized = value.trim().lowercase()
            return entries.firstOrNull { it.wireValue == normalized }
                ?: throw IllegalArgumentException("Unsupported global action: '$value'")
        }
    }
}

data class ExploreStepMetadata(
    val step: Int,
    val screenW: Int,
    val screenH: Int,
    val lastAction: String,
    val timestamp: String
)

data class ExploreAction(
    val action: ExploreActionType,
    val x: Double? = null,
    val y: Double? = null,
    val x1: Double? = null,
    val y1: Double? = null,
    val x2: Double? = null,
    val y2: Double? = null,
    val durationMs: Long? = null,
    val globalAction: ExploreGlobalAction? = null,
    val steps: List<ExploreAction> = emptyList(),
    val element: String? = null,
    val reason: String? = null,
    val delayAfterMs: Long = ExploreConstants.DEFAULT_DELAY_AFTER_MS
) {
    fun formatLastAction(): String {
        val cleanElement = element?.trim().orEmpty()
        return when (action) {
            ExploreActionType.TAP ->
                if (cleanElement.isNotEmpty()) "tap $cleanElement" else "tap"
            ExploreActionType.LONG_PRESS ->
                if (cleanElement.isNotEmpty()) "long_press $cleanElement" else "long_press"
            ExploreActionType.SWIPE ->
                if (cleanElement.isNotEmpty()) "swipe $cleanElement" else "swipe"
            ExploreActionType.BACK -> "back"
            ExploreActionType.GLOBAL -> {
                val target = globalAction?.wireValue.orEmpty()
                if (target.isNotEmpty()) "global $target" else "global"
            }
            ExploreActionType.BATCH ->
                if (cleanElement.isNotEmpty()) "batch $cleanElement" else "batch"
            ExploreActionType.DONE -> "done"
            ExploreActionType.STOP -> "stop"
        }
    }
}

data class ExploreBatchSubActionLog(
    val index: Int,
    val action: String,
    val element: String? = null,
    val reason: String? = null,
    val x: Double? = null,
    val y: Double? = null,
    val x1: Double? = null,
    val y1: Double? = null,
    val x2: Double? = null,
    val y2: Double? = null,
    val durationMs: Long? = null,
    val globalAction: String? = null,
    val delayAfterMs: Long? = null,
    val timestamp: String,
    val status: String = "ok"
)

data class ExploreLogEntry(
    val step: Int,
    val action: String,
    val element: String? = null,
    val reason: String? = null,
    val x: Double? = null,
    val y: Double? = null,
    val x1: Double? = null,
    val y1: Double? = null,
    val x2: Double? = null,
    val y2: Double? = null,
    val durationMs: Long? = null,
    val globalAction: String? = null,
    val subActions: List<ExploreBatchSubActionLog>? = null,
    val interrupted: Boolean? = null,
    val interruptedAtIndex: Int? = null,
    val screenW: Int? = null,
    val screenH: Int? = null,
    val timestamp: String,
    val status: String = "ok"
)

data class ExploreSessionLog(
    val sessionId: String,
    val startedAt: String,
    val endedAt: String? = null,
    val endReason: String? = null,
    val steps: List<ExploreLogEntry> = emptyList()
)

data class DriveFolder(
    val id: String,
    val name: String
)

data class DriveFileRef(
    val id: String,
    val name: String
)

sealed interface ExploreState {
    data object Idle : ExploreState

    data class Running(
        val sessionId: String,
        val step: Int,
        val phase: String,
        val lastAction: String = "start",
        val detail: String? = null
    ) : ExploreState

    data class Ended(
        val sessionId: String?,
        val totalSteps: Int,
        val reason: String,
        val isError: Boolean = false
    ) : ExploreState
}
