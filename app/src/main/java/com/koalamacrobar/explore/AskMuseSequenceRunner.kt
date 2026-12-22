package com.koalamacrobar.explore

import com.koalamacrobar.data.AskMuseConfig
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive

data class LauncherAppCandidate(
    val packageName: String,
    val activityLabel: String?,
    val applicationLabel: String? = null,
    val activityName: String? = null
)

/**
 * Pure launcher-intent matching logic for locating the Muse app by its user-visible label
 * while avoiding false-positive matches such as "Music" or "Museum".
 */
object MuseAppMatcher {

    private val NON_ALNUM_REGEX = Regex("[^a-z0-9]+")

    fun findBestPackage(
        candidates: List<LauncherAppCandidate>,
        targetLabel: String = AskMuseConfig.DEFAULT_APP_LABEL,
        selfPackageName: String? = null
    ): String? = findBestCandidate(candidates, targetLabel, selfPackageName)?.packageName

    fun findBestCandidate(
        candidates: List<LauncherAppCandidate>,
        targetLabel: String = AskMuseConfig.DEFAULT_APP_LABEL,
        selfPackageName: String? = null
    ): LauncherAppCandidate? {
        val normalizedTarget = targetLabel.trim().lowercase()
        if (normalizedTarget.isEmpty()) return null
        val targetTokens = tokenize(normalizedTarget)
        if (targetTokens.isEmpty()) return null

        var bestCandidate: LauncherAppCandidate? = null
        var bestTier = Int.MAX_VALUE
        var bestLabelLen = Int.MAX_VALUE

        for (candidate in candidates) {
            val pkg = candidate.packageName.trim()
            if (pkg.isEmpty() || (selfPackageName != null && pkg == selfPackageName)) {
                continue
            }
            val labels = listOfNotNull(
                candidate.activityLabel?.trim()?.takeIf { it.isNotEmpty() },
                candidate.applicationLabel?.trim()?.takeIf { it.isNotEmpty() }
            )
            if (labels.isEmpty()) continue

            var candidateTier = Int.MAX_VALUE
            var candidateLabelLen = Int.MAX_VALUE

            for (label in labels) {
                val tier = scoreLabel(label, normalizedTarget, targetTokens)
                if (tier != null && (tier < candidateTier || (tier == candidateTier && label.length < candidateLabelLen))) {
                    candidateTier = tier
                    candidateLabelLen = label.length
                }
            }

            if (candidateTier == Int.MAX_VALUE) continue

            val isBetter = when {
                bestCandidate == null -> true
                candidateTier != bestTier -> candidateTier < bestTier
                candidateLabelLen != bestLabelLen -> candidateLabelLen < bestLabelLen
                pkg != bestCandidate.packageName -> pkg < bestCandidate.packageName
                else -> candidate.activityName.orEmpty() < bestCandidate.activityName.orEmpty()
            }
            if (isBetter) {
                bestCandidate = candidate
                bestTier = candidateTier
                bestLabelLen = candidateLabelLen
            }
        }

        return bestCandidate
    }

    private fun scoreLabel(
        rawLabel: String,
        normalizedTarget: String,
        targetTokens: List<String>
    ): Int? {
        val lower = rawLabel.trim().lowercase()
        if (lower == normalizedTarget) return 1

        val tokens = tokenize(lower)
        if (tokens.size < targetTokens.size) return null

        if (tokens.subList(0, targetTokens.size) == targetTokens) return 2

        for (start in 1..(tokens.size - targetTokens.size)) {
            if (tokens.subList(start, start + targetTokens.size) == targetTokens) {
                return 3
            }
        }
        return null
    }

    private fun tokenize(value: String): List<String> =
        value.split(NON_ALNUM_REGEX).filter { it.isNotEmpty() }
}

sealed interface MuseLaunchAttempt {
    data class LaunchedByPackage(val packageName: String) : MuseLaunchAttempt
    data object NotFound : MuseLaunchAttempt
    data class Failed(val reason: String) : MuseLaunchAttempt
}

sealed interface AskMuseOutcome {
    data class Success(
        val launchMethod: LaunchMethod,
        val dismissedKeyboard: Boolean
    ) : AskMuseOutcome

    data class Failure(
        val stage: String,
        val message: String
    ) : AskMuseOutcome

    enum class LaunchMethod {
        PACKAGE_INTENT,
        HOME_SCREEN_FALLBACK
    }
}

interface AskMuseGateway {
    suspend fun launchMuseByPackage(config: AskMuseConfig): MuseLaunchAttempt
    fun getScreenBounds(): Pair<Int, Int>
    suspend fun performHome(): Result<Unit>
    suspend fun performBack(): Result<Unit>
    suspend fun performTap(xPx: Float, yPx: Float): Result<Unit>
    suspend fun isKeyboardVisible(): Boolean = false
}

/**
 * Executes the fixed internal ASK sequence to open Muse and tap its composer microphone button.
 *
 * This sequence runs outside the Explore step loop so it never consumes Explore steps, never
 * waits for Drive action files, and never aborts the Explore session if Muse fails to open.
 */
class AskMuseSequenceRunner(
    private val gateway: AskMuseGateway,
    private val sleepFn: suspend (Long) -> Unit = { ms -> delay(ms) }
) {

    suspend fun run(
        config: AskMuseConfig = AskMuseConfig(),
        onPhase: (String) -> Unit = {}
    ): AskMuseOutcome {
        currentCoroutineContext().ensureActive()
        val label = config.appLabel.ifBlank { AskMuseConfig.DEFAULT_APP_LABEL }

        onPhase("Opening $label...")
        val launchAttempt = gateway.launchMuseByPackage(config)
        currentCoroutineContext().ensureActive()

        val launchMethod = when (launchAttempt) {
            is MuseLaunchAttempt.LaunchedByPackage -> AskMuseOutcome.LaunchMethod.PACKAGE_INTENT
            is MuseLaunchAttempt.NotFound,
            is MuseLaunchAttempt.Failed -> {
                val launchNote = (launchAttempt as? MuseLaunchAttempt.Failed)?.reason
                onPhase("Going Home to open $label...")
                val homeResult = gateway.performHome()
                if (homeResult.isFailure) {
                    val reason = homeResult.exceptionOrNull()?.message ?: "Global Home action failed"
                    val detail = if (launchNote != null) "$launchNote; fallback failed: $reason" else reason
                    return AskMuseOutcome.Failure(stage = "home", message = detail)
                }

                if (config.homeSettleDelayMs > 0L) {
                    sleepFn(config.homeSettleDelayMs)
                }
                currentCoroutineContext().ensureActive()

                val (screenW, screenH) = gateway.getScreenBounds()
                if (screenW <= 0 || screenH <= 0) {
                    return AskMuseOutcome.Failure(
                        stage = "screen_bounds",
                        message = "Invalid screen dimensions (${screenW}x${screenH}) for home icon tap"
                    )
                }

                val iconX = ExploreJsonCodec.normalizedToPixel(config.homeIcon.x, screenW)
                val iconY = ExploreJsonCodec.normalizedToPixel(config.homeIcon.y, screenH)
                onPhase("Tapping $label icon...")
                val iconTapResult = gateway.performTap(iconX, iconY)
                if (iconTapResult.isFailure) {
                    val reason = iconTapResult.exceptionOrNull()?.message ?: "Home icon tap failed"
                    return AskMuseOutcome.Failure(stage = "home_icon_tap", message = reason)
                }

                AskMuseOutcome.LaunchMethod.HOME_SCREEN_FALLBACK
            }
        }

        onPhase("Waiting for $label to settle...")
        if (config.appSettleDelayMs > 0L) {
            sleepFn(config.appSettleDelayMs)
        }
        currentCoroutineContext().ensureActive()

        var dismissedKeyboard = false
        if (gateway.isKeyboardVisible()) {
            onPhase("Dismissing keyboard...")
            val backResult = gateway.performBack()
            if (backResult.isFailure) {
                val reason = backResult.exceptionOrNull()?.message ?: "Global Back action failed"
                return AskMuseOutcome.Failure(stage = "dismiss_keyboard", message = reason)
            }
            dismissedKeyboard = true
            if (config.keyboardDismissDelayMs > 0L) {
                sleepFn(config.keyboardDismissDelayMs)
            }
            currentCoroutineContext().ensureActive()
        }

        val (screenW, screenH) = gateway.getScreenBounds()
        if (screenW <= 0 || screenH <= 0) {
            return AskMuseOutcome.Failure(
                stage = "screen_bounds",
                message = "Invalid screen dimensions (${screenW}x${screenH}) for mic tap"
            )
        }

        val micX = ExploreJsonCodec.normalizedToPixel(config.micButton.x, screenW)
        val micY = ExploreJsonCodec.normalizedToPixel(config.micButton.y, screenH)
        onPhase("Opening $label microphone...")
        val micTapResult = gateway.performTap(micX, micY)
        if (micTapResult.isFailure) {
            val reason = micTapResult.exceptionOrNull()?.message ?: "Microphone tap failed"
            return AskMuseOutcome.Failure(stage = "mic_tap", message = reason)
        }

        return AskMuseOutcome.Success(
            launchMethod = launchMethod,
            dismissedKeyboard = dismissedKeyboard
        )
    }
}
