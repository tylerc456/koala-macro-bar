package com.koalamacrobar.explore

object ExploreConstants {
    const val MAX_STEPS = 200
    const val MAX_DURATION_MS = 4L * 60L * 60L * 1000L // 4 hours
    const val POLL_INTERVAL_MS = 10_000L // 10 seconds
    const val POLL_TIMEOUT_MS = 30L * 60L * 1000L // 30 minutes
    const val DEFAULT_DELAY_AFTER_MS = 800L
    const val MAX_DELAY_AFTER_MS = 30_000L
    const val TAP_DURATION_MS = 50L
    const val LONG_PRESS_DURATION_MS = 700L

    const val DEFAULT_BRIDGE_FOLDER_NAME = "Agent Bridge"
    const val EXPLORE_SUBFOLDER_NAME = "explore"
    const val EXPLORE_LOG_FILE_NAME = "explore-log.json"

    // Scoped as narrowly as possible: drive.file for creating/uploading files,
    // plus optional drive.readonly for listing existing folders and reading
    // external agent action files (never full drive write/delete access).
    const val DRIVE_FILE_SCOPE = "https://www.googleapis.com/auth/drive.file"
    const val DRIVE_READONLY_SCOPE = "https://www.googleapis.com/auth/drive.readonly"
}

enum class ExploreActionType(val wireValue: String) {
    TAP("tap"),
    LONG_PRESS("long_press"),
    BACK("back"),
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
            ExploreActionType.BACK -> "back"
            ExploreActionType.DONE -> "done"
            ExploreActionType.STOP -> "stop"
        }
    }
}

data class ExploreLogEntry(
    val step: Int,
    val action: String,
    val element: String? = null,
    val reason: String? = null,
    val x: Double? = null,
    val y: Double? = null,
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
