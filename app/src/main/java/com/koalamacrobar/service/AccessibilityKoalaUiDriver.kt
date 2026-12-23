package com.koalamacrobar.service

import android.view.WindowManager
import com.koalamacrobar.explore.ExploreConstants
import com.koalamacrobar.sync.KoalaUiDriver
import com.koalamacrobar.sync.UiNodeSnapshot
import com.koalamacrobar.sync.UiTreeSnapshot

/**
 * Android runtime implementation of [KoalaUiDriver] backed by [MacroExecutionBridge] and
 * [MacroAccessibilityService].
 */
class AccessibilityKoalaUiDriver(
    private val windowManager: WindowManager
) : KoalaUiDriver {

    override fun isConnected(): Boolean = MacroExecutionBridge.isConnected()

    override fun isKoalaForeground(): Boolean = MacroExecutionBridge.isKoalaForeground()

    override suspend fun captureUiSnapshot(): UiTreeSnapshot? {
        val (width, height) = screenBounds()
        return MacroExecutionBridge.captureKoalaUiSnapshot(width, height)
    }

    override suspend fun tap(x: Float, y: Float): Boolean =
        MacroExecutionBridge.dispatchTap(x, y, ExploreConstants.TAP_DURATION_MS).isSuccess

    override suspend fun scrollForward(node: UiNodeSnapshot?): Boolean =
        MacroExecutionBridge.scrollKoalaForward(node?.bounds)

    override suspend fun swipeUpInList(screenWidth: Int, screenHeight: Int): Boolean {
        if (screenWidth <= 0 || screenHeight <= 0) return false
        val x = screenWidth * 0.42f
        val yStart = screenHeight * 0.72f
        val yEnd = screenHeight * 0.34f
        return MacroExecutionBridge.dispatchSwipe(
            x1 = x,
            y1 = yStart,
            x2 = x,
            y2 = yEnd,
            durationMs = 350L
        ).isSuccess
    }

    override suspend fun performBack(): Boolean =
        MacroExecutionBridge.performBack().isSuccess

    private fun screenBounds(): Pair<Int, Int> {
        val maxBounds = windowManager.maximumWindowMetrics.bounds
        if (maxBounds.width() > 0 && maxBounds.height() > 0) {
            return maxBounds.width() to maxBounds.height()
        }
        val currentBounds = windowManager.currentWindowMetrics.bounds
        return currentBounds.width() to currentBounds.height()
    }
}
