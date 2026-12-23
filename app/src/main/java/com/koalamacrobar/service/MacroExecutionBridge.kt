package com.koalamacrobar.service

import com.koalamacrobar.data.MacroConfig
import com.koalamacrobar.data.MacroDefinition
import com.koalamacrobar.explore.ExploreConstants
import com.koalamacrobar.explore.ExploreGlobalAction
import com.koalamacrobar.sync.UiBounds
import com.koalamacrobar.sync.UiTreeSnapshot
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import java.io.File
import java.lang.ref.WeakReference

sealed interface MacroRunState {
    data object Idle : MacroRunState

    data class Running(
        val macroId: String,
        val macroName: String,
        val currentStep: Int,
        val totalSteps: Int,
        val currentTarget: String
    ) : MacroRunState

    data class Completed(val macroName: String) : MacroRunState
    data class Stopped(val macroName: String) : MacroRunState
    data class Error(val message: String) : MacroRunState
}

object MacroExecutionBridge {

    @Volatile
    private var serviceRef: WeakReference<MacroAccessibilityService>? = null

    private val _serviceConnected = MutableStateFlow(false)
    val serviceConnected: StateFlow<Boolean> = _serviceConnected.asStateFlow()

    private val _runState = MutableStateFlow<MacroRunState>(MacroRunState.Idle)
    val runState: StateFlow<MacroRunState> = _runState.asStateFlow()

    private val _koalaForegroundEvents = MutableSharedFlow<Long>(extraBufferCapacity = 8)
    val koalaForegroundEvents: SharedFlow<Long> = _koalaForegroundEvents.asSharedFlow()

    internal fun attach(service: MacroAccessibilityService) {
        serviceRef = WeakReference(service)
        _serviceConnected.value = true
    }

    internal fun detach(service: MacroAccessibilityService) {
        if (serviceRef?.get() === service) {
            serviceRef = null
            _serviceConnected.value = false
            _runState.value = MacroRunState.Idle
            _foregroundPackage.value = null
        }
    }

    internal fun updateState(state: MacroRunState) {
        _runState.value = state
    }

    private val _foregroundPackage = MutableStateFlow<String?>(null)
    val foregroundPackage: StateFlow<String?> = _foregroundPackage.asStateFlow()

    internal fun notifyForegroundPackage(pkg: String?) {
        _foregroundPackage.value = pkg
    }

    internal fun notifyKoalaForegrounded(timestampMs: Long = System.currentTimeMillis()) {
        _koalaForegroundEvents.tryEmit(timestampMs)
    }

    fun isConnected(): Boolean = serviceRef?.get() != null

    fun isKoalaForeground(): Boolean = serviceRef?.get()?.isKoalaForeground() == true

    suspend fun captureKoalaUiSnapshot(screenWidth: Int, screenHeight: Int): UiTreeSnapshot? {
        val service = serviceRef?.get() ?: return null
        return service.captureKoalaUiSnapshot(screenWidth, screenHeight)
    }

    suspend fun scrollKoalaForward(targetBounds: UiBounds?): Boolean {
        val service = serviceRef?.get() ?: return false
        return service.scrollKoalaForward(targetBounds)
    }

    fun runMacro(macro: MacroDefinition, config: MacroConfig): Result<Unit> {
        val service = serviceRef?.get()
            ?: return Result.failure(
                IllegalStateException("Enable Koala Macro Bar in Accessibility Settings first.")
            )

        val stepsResult = config.resolveSteps(macro)
        val resolvedSteps = stepsResult.getOrElse { error ->
            _runState.value = MacroRunState.Error(error.message ?: "Invalid macro steps")
            return Result.failure(error)
        }

        if (resolvedSteps.isEmpty()) {
            val error = IllegalStateException("Macro '${macro.name}' has no steps.")
            _runState.value = MacroRunState.Error(error.message ?: "Macro has no steps")
            return Result.failure(error)
        }

        service.executeMacro(macro.id, macro.name, resolvedSteps)
        return Result.success(Unit)
    }

    fun stopMacro() {
        serviceRef?.get()?.stopCurrentMacro()
            ?: run { _runState.value = MacroRunState.Idle }
    }

    suspend fun captureScreenshot(outputFile: File): Result<CapturedScreenshot> {
        val service = serviceRef?.get()
            ?: return Result.failure(
                IllegalStateException("Enable Koala Macro Bar in Accessibility Settings first.")
            )
        return service.captureScreenshot(outputFile)
    }

    suspend fun dispatchTap(x: Float, y: Float, durationMs: Long = 50L): Result<Unit> {
        val service = serviceRef?.get()
            ?: return Result.failure(
                IllegalStateException("Accessibility service is not connected.")
            )
        return if (service.dispatchSingleTap(x, y, durationMs)) {
            Result.success(Unit)
        } else {
            Result.failure(IllegalStateException("Tap gesture at ($x, $y) was cancelled."))
        }
    }

    suspend fun dispatchLongPress(x: Float, y: Float, durationMs: Long = 700L): Result<Unit> {
        val service = serviceRef?.get()
            ?: return Result.failure(
                IllegalStateException("Accessibility service is not connected.")
            )
        return if (service.dispatchLongPress(x, y, durationMs)) {
            Result.success(Unit)
        } else {
            Result.failure(IllegalStateException("Long press gesture at ($x, $y) was cancelled."))
        }
    }

    suspend fun dispatchSwipe(
        x1: Float,
        y1: Float,
        x2: Float,
        y2: Float,
        durationMs: Long = ExploreConstants.DEFAULT_SWIPE_DURATION_MS
    ): Result<Unit> {
        val service = serviceRef?.get()
            ?: return Result.failure(
                IllegalStateException("Accessibility service is not connected.")
            )
        return if (service.dispatchSwipe(x1, y1, x2, y2, durationMs)) {
            Result.success(Unit)
        } else {
            Result.failure(
                IllegalStateException("Swipe gesture from ($x1, $y1) to ($x2, $y2) was cancelled.")
            )
        }
    }

    suspend fun performBack(): Result<Unit> {
        val service = serviceRef?.get()
            ?: return Result.failure(
                IllegalStateException("Accessibility service is not connected.")
            )
        return if (service.performBackAction()) {
            Result.success(Unit)
        } else {
            Result.failure(IllegalStateException("Global back action failed."))
        }
    }

    suspend fun performGlobalAction(action: ExploreGlobalAction): Result<Unit> {
        val service = serviceRef?.get()
            ?: return Result.failure(
                IllegalStateException("Accessibility service is not connected.")
            )
        return if (service.performExploreGlobalAction(action)) {
            Result.success(Unit)
        } else {
            Result.failure(
                IllegalStateException("Global action '${action.wireValue}' failed.")
            )
        }
    }
}
