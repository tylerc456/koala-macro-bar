package com.koalamacrobar.service

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.content.Intent
import android.graphics.Path
import android.view.accessibility.AccessibilityEvent
import com.koalamacrobar.data.ResolvedStep
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.coroutines.resume

class MacroAccessibilityService : AccessibilityService() {

    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var activeJob: Job? = null
    private var activeMacroName: String? = null
    private val stopRequested = AtomicBoolean(false)

    override fun onServiceConnected() {
        super.onServiceConnected()
        MacroExecutionBridge.attach(this)
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        // Gesture-only service; no screen content scraping required.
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

    private suspend fun dispatchTap(x: Float, y: Float, durationMs: Long): Boolean =
        suspendCancellableCoroutine { cont ->
            val path = Path().apply {
                moveTo(x, y)
            }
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
}
