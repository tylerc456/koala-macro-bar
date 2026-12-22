package com.koalamacrobar.data

data class TargetPoint(
    val x: Int,
    val y: Int
)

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
    val macros: List<MacroDefinition>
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
