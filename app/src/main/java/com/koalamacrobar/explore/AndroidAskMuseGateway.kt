package com.koalamacrobar.explore

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.view.WindowManager
import com.koalamacrobar.data.AskMuseConfig
import com.koalamacrobar.service.MacroExecutionBridge
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * Android runtime implementation of [AskMuseGateway] that resolves Muse via launcher intents
 * (with package-name override support) and dispatches fallback/mic taps through the existing
 * [MacroExecutionBridge] accessibility service.
 */
class AndroidAskMuseGateway(
    private val context: Context,
    private val windowManager: WindowManager
) : AskMuseGateway {

    override suspend fun launchMuseByPackage(config: AskMuseConfig): MuseLaunchAttempt {
        val pm = context.packageManager
        val explicitPackage = config.packageName?.trim()?.takeIf { it.isNotEmpty() }

        val targetCandidate: LauncherAppCandidate? = if (explicitPackage != null) {
            LauncherAppCandidate(packageName = explicitPackage, activityLabel = config.appLabel)
        } else {
            resolveLauncherCandidate(pm, config.appLabel)
        }

        if (targetCandidate == null) {
            return MuseLaunchAttempt.NotFound
        }

        val launchIntent = buildLaunchIntent(pm, targetCandidate)
            ?: return MuseLaunchAttempt.Failed(
                "No launcher activity found for package '${targetCandidate.packageName}'"
            )

        return withContext(Dispatchers.Main.immediate) {
            runCatching {
                context.startActivity(launchIntent)
                MuseLaunchAttempt.LaunchedByPackage(targetCandidate.packageName)
            }.getOrElse { error ->
                MuseLaunchAttempt.Failed(
                    "Unable to launch '${targetCandidate.packageName}': ${error.message ?: error.javaClass.simpleName}"
                )
            }
        }
    }

    override fun getScreenBounds(): Pair<Int, Int> {
        val maxBounds = windowManager.maximumWindowMetrics.bounds
        if (maxBounds.width() > 0 && maxBounds.height() > 0) {
            return maxBounds.width() to maxBounds.height()
        }
        val currentBounds = windowManager.currentWindowMetrics.bounds
        return currentBounds.width() to currentBounds.height()
    }

    override suspend fun performHome(): Result<Unit> =
        MacroExecutionBridge.performGlobalAction(ExploreGlobalAction.HOME)

    override suspend fun performBack(): Result<Unit> =
        MacroExecutionBridge.performBack()

    override suspend fun performTap(xPx: Float, yPx: Float): Result<Unit> =
        MacroExecutionBridge.dispatchTap(xPx, yPx, ExploreConstants.TAP_DURATION_MS)

    /**
     * Soft keyboard visibility in another foreground app (Muse) cannot be reliably detected
     * without enabling `canRetrieveWindowContent="true"` + `flagRetrieveInteractiveWindows`
     * on [com.koalamacrobar.service.MacroAccessibilityService]:
     * - `TYPE_APPLICATION_OVERLAY` windows sit above `TYPE_INPUT_METHOD` and are non-focusable,
     *   so Android's `InsetsPolicy` strips `WindowInsets.Type.ime()` from them.
     * - `MacroAccessibilityService` intentionally keeps `canRetrieveWindowContent="false"`,
     *   so `AccessibilityService.getWindows()` returns an empty list.
     *
     * Returning `false` avoids dispatching a blind `GLOBAL_ACTION_BACK` that could navigate
     * away inside Muse when no keyboard is open.
     */
    override suspend fun isKeyboardVisible(): Boolean = false

    private fun resolveLauncherCandidate(
        pm: PackageManager,
        targetLabel: String
    ): LauncherAppCandidate? {
        val queryIntent = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
        val resolveInfos = runCatching {
            pm.queryIntentActivities(
                queryIntent,
                PackageManager.ResolveInfoFlags.of(0L)
            )
        }.getOrElse { emptyList() }

        val candidates = resolveInfos.mapNotNull { info ->
            val activityInfo = info.activityInfo ?: return@mapNotNull null
            val pkg = activityInfo.packageName ?: return@mapNotNull null
            val activityLabel = runCatching { info.loadLabel(pm)?.toString() }.getOrNull()
            val appLabel = runCatching {
                pm.getApplicationLabel(activityInfo.applicationInfo)?.toString()
            }.getOrNull()
            LauncherAppCandidate(
                packageName = pkg,
                activityLabel = activityLabel,
                applicationLabel = appLabel,
                activityName = activityInfo.name
            )
        }

        return MuseAppMatcher.findBestCandidate(
            candidates = candidates,
            targetLabel = targetLabel,
            selfPackageName = context.packageName
        )
    }

    private fun buildLaunchIntent(
        pm: PackageManager,
        candidate: LauncherAppCandidate
    ): Intent? {
        val packageIntent = pm.getLaunchIntentForPackage(candidate.packageName)
        if (packageIntent != null) {
            packageIntent.addFlags(
                Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_RESET_TASK_IF_NEEDED
            )
            return packageIntent
        }

        val activityName = candidate.activityName?.takeIf { it.isNotBlank() } ?: return null
        return Intent(Intent.ACTION_MAIN)
            .addCategory(Intent.CATEGORY_LAUNCHER)
            .setComponent(ComponentName(candidate.packageName, activityName))
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_RESET_TASK_IF_NEEDED)
    }
}
