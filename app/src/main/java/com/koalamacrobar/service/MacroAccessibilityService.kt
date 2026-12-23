package com.koalamacrobar.service

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Path
import android.graphics.Rect
import android.view.Display
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import android.view.accessibility.AccessibilityWindowInfo
import com.koalamacrobar.data.ResolvedStep
import com.koalamacrobar.explore.ExploreConstants
import com.koalamacrobar.explore.ExploreGlobalAction
import com.koalamacrobar.sync.KoalaReloadConstants
import com.koalamacrobar.sync.UiBounds
import com.koalamacrobar.sync.UiNodeSnapshot
import com.koalamacrobar.sync.UiTreeSnapshot
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.asExecutor
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import java.io.File
import java.io.FileOutputStream
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.coroutines.resume

data class CapturedScreenshot(
    val file: File,
    val width: Int,
    val height: Int
)

class MacroAccessibilityService : AccessibilityService() {

    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var activeJob: Job? = null
    private var activeMacroName: String? = null
    private val stopRequested = AtomicBoolean(false)

    @Volatile
    private var lastForegroundAppPackage: String? = null

    override fun onServiceConnected() {
        super.onServiceConnected()
        MacroExecutionBridge.attach(this)
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        if (event?.eventType != AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED) return
        val pkg = event.packageName?.toString()?.takeIf { it.isNotBlank() } ?: return
        if (pkg == "com.android.systemui") return
        // Ignore our own non-focusable overlay views so showing the sync banner doesn't
        // overwrite the foreground app (e.g. Koala) tracked underneath.
        if (pkg == packageName) {
            val cls = event.className?.toString().orEmpty()
            if (!cls.contains("Activity", ignoreCase = true)) return
        }
        lastForegroundAppPackage = pkg
        MacroExecutionBridge.notifyForegroundPackage(pkg)
        if (KoalaReloadConstants.isKoalaPackage(pkg)) {
            MacroExecutionBridge.notifyKoalaForegrounded()
        }
    }

    override fun onInterrupt() {
        stopCurrentMacro()
    }

    override fun onUnbind(intent: Intent?): Boolean {
        stopCurrentMacro()
        MacroExecutionBridge.detach(this)
        return super.onUnbind(intent)
    }

    override fun onDestroy() {
        stopCurrentMacro()
        MacroExecutionBridge.detach(this)
        serviceScope.cancel()
        super.onDestroy()
    }

    fun executeMacro(macroId: String, macroName: String, steps: List<ResolvedStep>) {
        // Cancel any currently running sequence before starting a new one.
        stopRequested.set(true)
        activeJob?.cancel()

        stopRequested.set(false)
        activeMacroName = macroName

        activeJob = serviceScope.launch {
            try {
                for ((index, step) in steps.withIndex()) {
                    ensureActive()
                    if (stopRequested.get()) {
                        MacroExecutionBridge.updateState(MacroRunState.Stopped(macroName))
                        return@launch
                    }

                    MacroExecutionBridge.updateState(
                        MacroRunState.Running(
                            macroId = macroId,
                            macroName = macroName,
                            currentStep = index + 1,
                            totalSteps = steps.size,
                            currentTarget = step.targetName
                        )
                    )

                    val completed = dispatchTap(
                        x = step.x.toFloat(),
                        y = step.y.toFloat(),
                        durationMs = step.tapDurationMs
                    )

                    if (stopRequested.get()) {
                        MacroExecutionBridge.updateState(MacroRunState.Stopped(macroName))
                        return@launch
                    }

                    if (!completed) {
                        MacroExecutionBridge.updateState(
                            MacroRunState.Error(
                                "Gesture cancelled at step ${index + 1} (${step.targetName})"
                            )
                        )
                        return@launch
                    }

                    if (step.delayMs > 0L) {
                        delay(step.delayMs)
                    }
                }

                MacroExecutionBridge.updateState(MacroRunState.Completed(macroName))
                delay(1200L)
                if (!stopRequested.get()) {
                    MacroExecutionBridge.updateState(MacroRunState.Idle)
                }
            } catch (_: CancellationException) {
                MacroExecutionBridge.updateState(MacroRunState.Stopped(macroName))
            } catch (e: Exception) {
                MacroExecutionBridge.updateState(
                    MacroRunState.Error(e.message ?: "Macro execution failed")
                )
            } finally {
                if (activeMacroName == macroName) {
                    activeMacroName = null
                }
            }
        }
    }

    fun stopCurrentMacro() {
        stopRequested.set(true)
        val runningName = activeMacroName
        val hadActiveJob = activeJob?.isActive == true
        activeJob?.cancel()
        activeJob = null
        activeMacroName = null

        if (hadActiveJob && runningName != null) {
            MacroExecutionBridge.updateState(MacroRunState.Stopped(runningName))
        } else {
            MacroExecutionBridge.updateState(MacroRunState.Idle)
        }
    }

    /**
     * Captures the default display at native resolution via AccessibilityService.takeScreenshot()
     * (Android 11+, no MediaProjection) and downscales it to half resolution and writes it as a JPEG to [outputFile].
     */
    suspend fun captureScreenshot(outputFile: File): Result<CapturedScreenshot> {
        var lastError: Throwable? = null
        for (attempt in 1..SCREENSHOT_MAX_ATTEMPTS) {
            val attemptResult = captureScreenshotOnce(outputFile)
            when (attemptResult) {
                is ScreenshotAttempt.Success -> return Result.success(attemptResult.captured)
                is ScreenshotAttempt.RateLimited -> {
                    lastError = IllegalStateException(
                        "takeScreenshot rate-limited (interval too short, attempt $attempt)"
                    )
                    if (attempt < SCREENSHOT_MAX_ATTEMPTS) {
                        delay(SCREENSHOT_RETRY_DELAY_MS)
                    }
                }
                is ScreenshotAttempt.Failure -> return Result.failure(attemptResult.error)
            }
        }
        return Result.failure(lastError ?: IllegalStateException("Screenshot capture failed"))
    }

    suspend fun dispatchSingleTap(x: Float, y: Float, durationMs: Long = 50L): Boolean =
        withContext(Dispatchers.Main.immediate) {
            dispatchTap(x = x, y = y, durationMs = durationMs.coerceIn(10L, 500L))
        }

    suspend fun dispatchLongPress(x: Float, y: Float, durationMs: Long = 700L): Boolean =
        withContext(Dispatchers.Main.immediate) {
            dispatchTap(x = x, y = y, durationMs = durationMs.coerceIn(500L, 3000L))
        }

    suspend fun dispatchSwipe(
        x1: Float,
        y1: Float,
        x2: Float,
        y2: Float,
        durationMs: Long = ExploreConstants.DEFAULT_SWIPE_DURATION_MS
    ): Boolean = withContext(Dispatchers.Main.immediate) {
        val clampedDuration = durationMs.coerceIn(
            ExploreConstants.MIN_SWIPE_DURATION_MS,
            ExploreConstants.MAX_SWIPE_DURATION_MS
        )
        val path = Path().apply {
            moveTo(x1, y1)
            lineTo(x2, y2)
        }
        dispatchPathGesture(path = path, durationMs = clampedDuration)
    }

    suspend fun performBackAction(): Boolean =
        withContext(Dispatchers.Main.immediate) {
            performGlobalAction(GLOBAL_ACTION_BACK)
        }

    suspend fun performExploreGlobalAction(action: ExploreGlobalAction): Boolean =
        withContext(Dispatchers.Main.immediate) {
            val systemAction = when (action) {
                ExploreGlobalAction.HOME -> GLOBAL_ACTION_HOME
                ExploreGlobalAction.RECENTS -> GLOBAL_ACTION_RECENTS
                ExploreGlobalAction.NOTIFICATIONS -> GLOBAL_ACTION_NOTIFICATIONS
                ExploreGlobalAction.QUICK_SETTINGS -> GLOBAL_ACTION_QUICK_SETTINGS
            }
            performGlobalAction(systemAction)
        }

    fun isKoalaForeground(): Boolean {
        val appWindows = runCatching { windows.orEmpty() }
            .getOrDefault(emptyList())
            .filter { it.type == AccessibilityWindowInfo.TYPE_APPLICATION }
            .mapNotNull { window ->
                val pkg = runCatching { window.root?.packageName?.toString() }.getOrNull()
                    ?.takeIf { it.isNotBlank() }
                    ?: return@mapNotNull null
                Triple(window, pkg, window.layer)
            }

        if (appWindows.isNotEmpty()) {
            val focusedOrActive = appWindows.filter { (w, _, _) -> w.isFocused || w.isActive }
            val candidates = focusedOrActive.ifEmpty { appWindows }
            val topPkg = candidates.maxByOrNull { (_, _, layer) -> layer }?.second
            if (topPkg != null) {
                return KoalaReloadConstants.isKoalaPackage(topPkg)
            }
        }

        val activePkg = runCatching { rootInActiveWindow?.packageName?.toString() }.getOrNull()
            ?.takeIf { it.isNotBlank() && it != "com.android.systemui" }
        if (activePkg != null) {
            return KoalaReloadConstants.isKoalaPackage(activePkg)
        }

        return KoalaReloadConstants.isKoalaPackage(lastForegroundAppPackage)
    }

    suspend fun captureKoalaUiSnapshot(screenWidth: Int, screenHeight: Int): UiTreeSnapshot? =
        withContext(Dispatchers.Main.immediate) {
            if (!isKoalaForeground()) return@withContext null

            val koalaRoots = findKoalaRoots()
            if (koalaRoots.isEmpty()) {
                return@withContext UiTreeSnapshot(
                    packageName = KoalaReloadConstants.KOALA_PACKAGE_NAME,
                    nodes = emptyList(),
                    screenWidth = screenWidth,
                    screenHeight = screenHeight
                )
            }

            val nodes = ArrayList<UiNodeSnapshot>(64)
            var visited = 0
            val rect = Rect()

            fun visit(node: AccessibilityNodeInfo, depth: Int) {
                if (visited >= MAX_UI_TREE_NODES || depth > MAX_UI_TREE_DEPTH) return
                visited++

                if (node.isVisibleToUser) {
                    val text = node.text?.toString()?.takeIf { it.isNotBlank() }
                    val desc = node.contentDescription?.toString()?.takeIf { it.isNotBlank() }
                    val scrollable = node.isScrollable
                    if (text != null || desc != null || scrollable) {
                        node.getBoundsInScreen(rect)
                        nodes += UiNodeSnapshot(
                            text = text,
                            contentDescription = desc,
                            className = node.className?.toString(),
                            viewIdResourceName = node.viewIdResourceName,
                            bounds = UiBounds(rect.left, rect.top, rect.right, rect.bottom),
                            isClickable = node.isClickable,
                            isScrollable = scrollable
                        )
                    }
                }

                val childCount = node.childCount
                for (i in 0 until childCount) {
                    if (visited >= MAX_UI_TREE_NODES) break
                    val child = runCatching { node.getChild(i) }.getOrNull() ?: continue
                    visit(child, depth + 1)
                }
            }

            var pkgName = KoalaReloadConstants.KOALA_PACKAGE_NAME
            for (root in koalaRoots) {
                root.packageName?.toString()?.takeIf { it.isNotBlank() }?.let { pkgName = it }
                visit(root, 0)
            }

            UiTreeSnapshot(
                packageName = pkgName,
                nodes = nodes,
                screenWidth = screenWidth,
                screenHeight = screenHeight
            )
        }

    suspend fun scrollKoalaForward(targetBounds: UiBounds?): Boolean =
        withContext(Dispatchers.Main.immediate) {
            if (!isKoalaForeground()) return@withContext false
            val roots = findKoalaRoots()
            if (roots.isEmpty()) return@withContext false

            val rect = Rect()
            var exactMatch: AccessibilityNodeInfo? = null
            var largestScrollable: AccessibilityNodeInfo? = null
            var largestArea = -1L
            var visited = 0

            fun search(node: AccessibilityNodeInfo, depth: Int) {
                if (visited >= MAX_UI_TREE_NODES || depth > MAX_UI_TREE_DEPTH) return
                visited++
                if (node.isVisibleToUser && node.isScrollable) {
                    node.getBoundsInScreen(rect)
                    if (targetBounds != null &&
                        rect.left == targetBounds.left &&
                        rect.top == targetBounds.top &&
                        rect.right == targetBounds.right &&
                        rect.bottom == targetBounds.bottom
                    ) {
                        exactMatch = node
                    }
                    val area = rect.width().toLong().coerceAtLeast(0L) *
                        rect.height().toLong().coerceAtLeast(0L)
                    if (area > largestArea) {
                        largestArea = area
                        largestScrollable = node
                    }
                }
                for (i in 0 until node.childCount) {
                    if (exactMatch != null || visited >= MAX_UI_TREE_NODES) break
                    val child = runCatching { node.getChild(i) }.getOrNull() ?: continue
                    search(child, depth + 1)
                }
            }

            for (root in roots) {
                search(root, 0)
                if (exactMatch != null) break
            }

            val target = exactMatch ?: largestScrollable ?: return@withContext false
            runCatching { target.performAction(AccessibilityNodeInfo.ACTION_SCROLL_FORWARD) }
                .getOrDefault(false)
        }

    private fun findKoalaRoots(): List<AccessibilityNodeInfo> {
        val windowRoots = runCatching { windows.orEmpty() }
            .getOrDefault(emptyList())
            .filter { it.type == AccessibilityWindowInfo.TYPE_APPLICATION }
            .sortedByDescending { it.layer }
            .mapNotNull { window ->
                val root = runCatching { window.root }.getOrNull() ?: return@mapNotNull null
                val pkg = root.packageName?.toString()
                if (KoalaReloadConstants.isKoalaPackage(pkg)) root else null
            }

        if (windowRoots.isNotEmpty()) return windowRoots

        val activeRoot = runCatching { rootInActiveWindow }.getOrNull()
        if (activeRoot != null && KoalaReloadConstants.isKoalaPackage(activeRoot.packageName?.toString())) {
            return listOf(activeRoot)
        }
        return emptyList()
    }

    private sealed interface ScreenshotAttempt {
        data class Success(val captured: CapturedScreenshot) : ScreenshotAttempt
        data object RateLimited : ScreenshotAttempt
        data class Failure(val error: Throwable) : ScreenshotAttempt
    }

    private suspend fun captureScreenshotOnce(outputFile: File): ScreenshotAttempt =
        suspendCancellableCoroutine { cont ->
            val ioExecutor = Dispatchers.IO.asExecutor()
            takeScreenshot(
                Display.DEFAULT_DISPLAY,
                ioExecutor,
                object : TakeScreenshotCallback {
                    override fun onSuccess(screenshot: ScreenshotResult) {
                        val buffer = screenshot.hardwareBuffer
                        var hardwareBitmap: Bitmap? = null
                        var softwareBitmap: Bitmap? = null
                        try {
                            hardwareBitmap = Bitmap.wrapHardwareBuffer(buffer, screenshot.colorSpace)
                            if (hardwareBitmap == null) {
                                if (cont.isActive) {
                                    cont.resume(
                                        ScreenshotAttempt.Failure(
                                            IllegalStateException("Failed to wrap screenshot HardwareBuffer")
                                        )
                                    )
                                }
                                return
                            }

                            softwareBitmap = hardwareBitmap.copy(Bitmap.Config.ARGB_8888, false)
                            if (softwareBitmap == null) {
                                if (cont.isActive) {
                                    cont.resume(
                                        ScreenshotAttempt.Failure(
                                            IllegalStateException("Failed to copy screenshot bitmap")
                                        )
                                    )
                                }
                                return
                            }

                            val width = softwareBitmap.width
                            val height = softwareBitmap.height

                            outputFile.parentFile?.mkdirs()
                            val tempFile = File(outputFile.parentFile, "${outputFile.name}.tmp")
                            val scaledBitmap = Bitmap.createScaledBitmap(
                                softwareBitmap, width / 2, height / 2, true
                            )
                            val compressed = try {
                                FileOutputStream(tempFile).use { out ->
                                    scaledBitmap.compress(Bitmap.CompressFormat.JPEG, 80, out)
                                }
                            } finally {
                                scaledBitmap.recycle()
                            }
                            if (!compressed) {
                                tempFile.delete()
                                if (cont.isActive) {
                                    cont.resume(
                                        ScreenshotAttempt.Failure(
                                            IllegalStateException("JPEG compression failed")
                                        )
                                    )
                                }
                                return
                            }

                            if (!tempFile.renameTo(outputFile)) {
                                tempFile.copyTo(outputFile, overwrite = true)
                                tempFile.delete()
                            }

                            if (cont.isActive) {
                                cont.resume(
                                    ScreenshotAttempt.Success(
                                        CapturedScreenshot(
                                            file = outputFile,
                                            width = width,
                                            height = height
                                        )
                                    )
                                )
                            }
                        } catch (e: Throwable) {
                            if (cont.isActive) {
                                cont.resume(ScreenshotAttempt.Failure(e))
                            }
                        } finally {
                            softwareBitmap?.recycle()
                            hardwareBitmap?.recycle()
                            buffer.close()
                        }
                    }

                    override fun onFailure(errorCode: Int) {
                        if (!cont.isActive) return
                        if (errorCode == ERROR_TAKE_SCREENSHOT_INTERVAL_TIME_SHORT) {
                            cont.resume(ScreenshotAttempt.RateLimited)
                        } else {
                            cont.resume(
                                ScreenshotAttempt.Failure(
                                    IllegalStateException(screenshotErrorMessage(errorCode))
                                )
                            )
                        }
                    }
                }
            )
        }

    private fun screenshotErrorMessage(errorCode: Int): String = when (errorCode) {
        ERROR_TAKE_SCREENSHOT_INTERNAL_ERROR ->
            "takeScreenshot failed: internal system error ($errorCode)"
        ERROR_TAKE_SCREENSHOT_NO_ACCESSIBILITY_ACCESS ->
            "takeScreenshot failed: accessibility service lacks screenshot access ($errorCode). Re-enable Koala Macro Bar Runner in Accessibility Settings."
        ERROR_TAKE_SCREENSHOT_INTERVAL_TIME_SHORT ->
            "takeScreenshot failed: interval between screenshots too short ($errorCode)"
        ERROR_TAKE_SCREENSHOT_INVALID_DISPLAY ->
            "takeScreenshot failed: invalid display ($errorCode)"
        ERROR_TAKE_SCREENSHOT_INVALID_WINDOW ->
            "takeScreenshot failed: invalid window ($errorCode)"
        ERROR_TAKE_SCREENSHOT_SECURE_WINDOW ->
            "takeScreenshot failed: active window is marked secure ($errorCode)"
        else ->
            "takeScreenshot failed with error code $errorCode"
    }

    private suspend fun dispatchTap(x: Float, y: Float, durationMs: Long): Boolean {
        val path = Path().apply {
            moveTo(x, y)
        }
        return dispatchPathGesture(path = path, durationMs = durationMs)
    }

    private suspend fun dispatchPathGesture(path: Path, durationMs: Long): Boolean =
        suspendCancellableCoroutine { cont ->
            val stroke = GestureDescription.StrokeDescription(path, 0L, durationMs)
            val gesture = GestureDescription.Builder()
                .addStroke(stroke)
                .build()

            val dispatched = dispatchGesture(
                gesture,
                object : GestureResultCallback() {
                    override fun onCompleted(gestureDescription: GestureDescription?) {
                        if (cont.isActive) {
                            cont.resume(true)
                        }
                    }

                    override fun onCancelled(gestureDescription: GestureDescription?) {
                        if (cont.isActive) {
                            cont.resume(false)
                        }
                    }
                },
                null
            )

            if (!dispatched && cont.isActive) {
                cont.resume(false)
            }
        }

    companion object {
        private const val SCREENSHOT_MAX_ATTEMPTS = 3
        private const val SCREENSHOT_RETRY_DELAY_MS = 1100L
        private const val MAX_UI_TREE_NODES = 500
        private const val MAX_UI_TREE_DEPTH = 30
    }
}
