package com.koalamacrobar.data

data class TargetPoint(
    val x: Int,
    val y: Int
)

data class NormalizedPoint(
    val x: Double,
    val y: Double
)

/**
 * Editable configuration for the ASK button's Muse launch and microphone-tap sequence.
 * Coordinates are normalized [0.0, 1.0] fractions of the full display (e.g. 1080x2340).
 */
data class AskMuseConfig(
    val appLabel: String = DEFAULT_APP_LABEL,
    val packageName: String? = null,
    val homeIcon: NormalizedPoint = NormalizedPoint(DEFAULT_HOME_ICON_X, DEFAULT_HOME_ICON_Y),
    val micButton: NormalizedPoint = NormalizedPoint(DEFAULT_MIC_BUTTON_X, DEFAULT_MIC_BUTTON_Y),
    val homeSettleDelayMs: Long = DEFAULT_HOME_SETTLE_DELAY_MS,
    val appSettleDelayMs: Long = DEFAULT_APP_SETTLE_DELAY_MS,
    val keyboardDismissDelayMs: Long = DEFAULT_KEYBOARD_DISMISS_DELAY_MS
) {
    companion object {
        const val DEFAULT_APP_LABEL = "Muse"
        const val DEFAULT_HOME_ICON_X = 0.314
        const val DEFAULT_HOME_ICON_Y = 0.72
        const val DEFAULT_MIC_BUTTON_X = 0.895
        const val DEFAULT_MIC_BUTTON_Y = 0.878
        const val DEFAULT_HOME_SETTLE_DELAY_MS = 1_200L
        const val DEFAULT_APP_SETTLE_DELAY_MS = 1_500L
        const val DEFAULT_KEYBOARD_DISMISS_DELAY_MS = 600L
        const val MAX_DELAY_MS = 30_000L
    }
}

data class MacroStep(
    val target: String,
    val delayMs: Long = DEFAULT_DELAY_MS,
    val tapDurationMs: Long = DEFAULT_TAP_DURATION_MS,
    val x: Int? = null,
    val y: Int? = null
) {
    companion object {
        const val DEFAULT_DELAY_MS = 250L
        const val DEFAULT_TAP_DURATION_MS = 50L
    }
}

data class MacroDefinition(
    val id: String,
    val name: String,
    val shortLabel: String,
    val steps: List<MacroStep>
)

data class ResolvedStep(
    val targetName: String,
    val x: Int,
    val y: Int,
    val delayMs: Long,
    val tapDurationMs: Long
)

data class MacroConfig(
    val targets: Map<String, TargetPoint>,
    val macros: List<MacroDefinition>,
    val askMuse: AskMuseConfig = AskMuseConfig()
) {
    fun resolveSteps(macro: MacroDefinition): Result<List<ResolvedStep>> {
        val missingTargets = mutableListOf<String>()
        val resolved = ArrayList<ResolvedStep>(macro.steps.size)

        for (step in macro.steps) {
            val inlineX = step.x
            val inlineY = step.y
            val point = if (inlineX != null && inlineY != null) {
                TargetPoint(inlineX, inlineY)
            } else {
                targets[step.target]
            }

            if (point == null) {
                if (step.target !in missingTargets) {
                    missingTargets.add(step.target)
                }
            } else {
                resolved.add(
                    ResolvedStep(
                        targetName = step.target,
                        x = point.x,
                        y = point.y,
                        delayMs = step.delayMs.coerceAtLeast(0L),
                        tapDurationMs = step.tapDurationMs.coerceIn(10L, 2000L)
                    )
                )
            }
        }

        return if (missingTargets.isNotEmpty()) {
            Result.failure(
                IllegalStateException(
                    "Missing target coordinates: ${missingTargets.joinToString(", ")}"
                )
            )
        } else {
            Result.success(resolved)
        }
    }

    fun withUpdatedTarget(name: String, point: TargetPoint): MacroConfig {
        val updated = LinkedHashMap(targets)
        updated[name] = point
        return copy(targets = updated)
    }
}
