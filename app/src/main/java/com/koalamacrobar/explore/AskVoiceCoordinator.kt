package com.koalamacrobar.explore

import android.os.Handler
import android.os.Looper
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

sealed interface AskVoiceOutcome {
    data class Transcript(val text: String) : AskVoiceOutcome
    data class Cancelled(val toastMessage: String = "Explore started without instruction") : AskVoiceOutcome
    data class Fallback(val toastMessage: String) : AskVoiceOutcome
    data object SessionStopped : AskVoiceOutcome
}

/**
 * Coordinates a single active ASK voice capture between [ExploreForegroundService]
 * and the transparent [AskVoiceActivity] trampoline.
 */
object AskVoiceCoordinator {

    private val lock = Any()
    private val mainHandler = Handler(Looper.getMainLooper())

    private var pendingDeferred: CompletableDeferred<AskVoiceOutcome>? = null
    private var abortHandler: (() -> Unit)? = null

    private val _isListening = MutableStateFlow(false)
    val isListening: StateFlow<Boolean> = _isListening.asStateFlow()

    fun beginCapture(): CompletableDeferred<AskVoiceOutcome> = synchronized(lock) {
        pendingDeferred?.complete(AskVoiceOutcome.SessionStopped)
        val deferred = CompletableDeferred<AskVoiceOutcome>()
        pendingDeferred = deferred
        _isListening.value = true
        deferred
    }

    fun registerAbortHandler(handler: () -> Unit) = synchronized(lock) {
        abortHandler = handler
    }

    fun unregisterAbortHandler(handler: () -> Unit) = synchronized(lock) {
        if (abortHandler === handler) {
            abortHandler = null
        }
    }

    fun completeCapture(outcome: AskVoiceOutcome) {
        val deferred = synchronized(lock) {
            _isListening.value = false
            val current = pendingDeferred
            pendingDeferred = null
            current
        }
        deferred?.complete(outcome)
    }

    fun abortCapture() {
        val (deferred, handler) = synchronized(lock) {
            _isListening.value = false
            val currentDeferred = pendingDeferred
            pendingDeferred = null
            val currentHandler = abortHandler
            abortHandler = null
            currentDeferred to currentHandler
        }
        deferred?.complete(AskVoiceOutcome.SessionStopped)
        if (handler != null) {
            if (Looper.myLooper() == Looper.getMainLooper()) {
                handler.invoke()
            } else {
                mainHandler.post { handler.invoke() }
            }
        }
    }
}
