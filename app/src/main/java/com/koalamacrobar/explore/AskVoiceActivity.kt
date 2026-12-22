package com.koalamacrobar.explore

import android.Manifest
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.speech.RecognitionListener
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import android.view.WindowManager
import androidx.activity.OnBackPressedCallback
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import com.koalamacrobar.R

/**
 * Transparent trampoline Activity that handles runtime [Manifest.permission.RECORD_AUDIO]
 * permission requests and runs [SpeechRecognizer] while another app remains visible behind it.
 *
 * Finishes immediately once speech recognition completes, is cancelled, or errors, returning
 * focus to the previous app without pulling [com.koalamacrobar.MainActivity] into the foreground.
 */
class AskVoiceActivity : AppCompatActivity() {

    private val mainHandler = Handler(Looper.getMainLooper())

    private var speechRecognizer: SpeechRecognizer? = null
    private var overlayCard: AskVoiceOverlayController? = null

    private var latestPartialTranscript: String = ""
    private var userTappedDone: Boolean = false
    private var completed: Boolean = false

    private val abortHandler: () -> Unit = {
        finishWithoutStartingFallback()
    }

    private val noSpeechTimeoutRunnable = Runnable {
        if (completed) return@Runnable
        val partial = latestPartialTranscript.trim()
        if (partial.isNotEmpty()) {
            deliverAndFinish(AskVoiceOutcome.Transcript(partial))
        } else {
            deliverAndFinish(
                AskVoiceOutcome.Fallback("No speech detected — starting Explore without instruction")
            )
        }
    }

    private val silenceTimeoutRunnable = Runnable {
        if (completed) return@Runnable
        val partial = latestPartialTranscript.trim()
        if (partial.isNotEmpty()) {
            userTappedDone = true
            overlayCard?.setFinalizing()
            runCatching { speechRecognizer?.stopListening() }
            scheduleFinalizeTimeout()
        } else {
            deliverAndFinish(
                AskVoiceOutcome.Fallback("No speech detected — starting Explore without instruction")
            )
        }
    }

    private val finalizeTimeoutRunnable = Runnable {
        if (completed) return@Runnable
        val partial = latestPartialTranscript.trim()
        if (partial.isNotEmpty()) {
            deliverAndFinish(AskVoiceOutcome.Transcript(partial))
        } else {
            deliverAndFinish(
                AskVoiceOutcome.Fallback("No speech recognized — starting Explore without instruction")
            )
        }
    }

    private val requestAudioPermissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { granted ->
        if (completed || isFinishing || isDestroyed) return@registerForActivityResult
        if (granted) {
            startSpeechRecognition()
        } else {
            deliverAndFinish(
                AskVoiceOutcome.Fallback(
                    "Microphone permission denied — starting Explore without instruction"
                )
            )
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        overrideActivityTransition(OVERRIDE_TRANSITION_OPEN, 0, 0)

        window.addFlags(WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL)
        setFinishOnTouchOutside(false)

        AskVoiceCoordinator.registerAbortHandler(abortHandler)

        onBackPressedDispatcher.addCallback(
            this,
            object : OnBackPressedCallback(true) {
                override fun handleOnBackPressed() {
                    handleUserCancel()
                }
            }
        )

        if (!ExploreSessionManager.isRunning.value) {
            finishWithoutStartingFallback()
            return
        }

        val hasAudioPermission = ContextCompat.checkSelfPermission(
            this,
            Manifest.permission.RECORD_AUDIO
        ) == PackageManager.PERMISSION_GRANTED

        if (hasAudioPermission) {
            startSpeechRecognition()
        } else {
            requestAudioPermissionLauncher.launch(Manifest.permission.RECORD_AUDIO)
        }
    }

    override fun onDestroy() {
        cleanupResources()
        if (!completed) {
            completed = true
            AskVoiceCoordinator.completeCapture(
                AskVoiceOutcome.Cancelled("Explore started without instruction")
            )
        }
        super.onDestroy()
    }

    private fun startSpeechRecognition() {
        if (completed || isFinishing || isDestroyed) return

        if (!SpeechRecognizer.isRecognitionAvailable(this)) {
            deliverAndFinish(
                AskVoiceOutcome.Fallback(
                    "Speech recognition unavailable on this device — starting Explore without instruction"
                )
            )
            return
        }

        val windowManager = getSystemService(WINDOW_SERVICE) as WindowManager
        val card = AskVoiceOverlayController(
            context = this,
            windowManager = windowManager,
            onCancel = { handleUserCancel() },
            onDone = { handleUserDone() }
        )
        overlayCard = card
        card.show()

        val recognizer = try {
            SpeechRecognizer.createSpeechRecognizer(this)
        } catch (e: Exception) {
            deliverAndFinish(
                AskVoiceOutcome.Fallback(
                    "Speech recognizer failed to initialize — starting Explore without instruction"
                )
            )
            return
        }
        speechRecognizer = recognizer

        recognizer.setRecognitionListener(object : RecognitionListener {
            override fun onReadyForSpeech(params: Bundle?) {
                if (completed) return
                overlayCard?.updateStatus(getString(R.string.ask_voice_status_listening))
                scheduleNoSpeechTimeout()
            }

            override fun onBeginningOfSpeech() {
                if (completed) return
                mainHandler.removeCallbacks(noSpeechTimeoutRunnable)
                scheduleSilenceTimeout(MAX_SPEECH_FALLBACK_TIMEOUT_MS)
            }

            override fun onRmsChanged(rmsdB: Float) = Unit

            override fun onBufferReceived(buffer: ByteArray?) = Unit

            override fun onEndOfSpeech() {
                if (completed) return
                mainHandler.removeCallbacks(noSpeechTimeoutRunnable)
                mainHandler.removeCallbacks(silenceTimeoutRunnable)
                overlayCard?.updateStatus(getString(R.string.ask_voice_status_finalizing))
                scheduleFinalizeTimeout(END_OF_SPEECH_FINALIZE_TIMEOUT_MS)
            }

            override fun onError(error: Int) {
                if (completed) return
                val partial = latestPartialTranscript.trim()
                if (partial.isNotEmpty() &&
                    (userTappedDone ||
                        error == SpeechRecognizer.ERROR_NO_MATCH ||
                        error == SpeechRecognizer.ERROR_SPEECH_TIMEOUT)
                ) {
                    deliverAndFinish(AskVoiceOutcome.Transcript(partial))
                    return
                }
                deliverAndFinish(AskVoiceOutcome.Fallback(formatRecognitionError(error)))
            }

            override fun onResults(results: Bundle?) {
                if (completed) return
                val recognized = results
                    ?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)
                    ?.firstOrNull()
                    ?.trim()
                    .orEmpty()
                val finalTranscript = recognized.ifBlank { latestPartialTranscript.trim() }
                if (finalTranscript.isNotEmpty()) {
                    deliverAndFinish(AskVoiceOutcome.Transcript(finalTranscript))
                } else {
                    deliverAndFinish(
                        AskVoiceOutcome.Fallback(
                            "No speech recognized — starting Explore without instruction"
                        )
                    )
                }
            }

            override fun onPartialResults(partialResults: Bundle?) {
                if (completed) return
                val partial = partialResults
                    ?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)
                    ?.firstOrNull()
                    ?.trim()
                    .orEmpty()
                if (partial.isNotEmpty()) {
                    latestPartialTranscript = partial
                    overlayCard?.updateTranscript(partial)
                    mainHandler.removeCallbacks(noSpeechTimeoutRunnable)
                    scheduleSilenceTimeout(POST_PARTIAL_SILENCE_TIMEOUT_MS)
                }
            }

            override fun onEvent(eventType: Int, params: Bundle?) = Unit
        })

        val recognizerIntent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
            putExtra(
                RecognizerIntent.EXTRA_LANGUAGE_MODEL,
                RecognizerIntent.LANGUAGE_MODEL_FREE_FORM
            )
            putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, true)
            putExtra(RecognizerIntent.EXTRA_MAX_RESULTS, 1)
            putExtra(RecognizerIntent.EXTRA_CALLING_PACKAGE, packageName)
            putExtra(
                RecognizerIntent.EXTRA_SPEECH_INPUT_COMPLETE_SILENCE_LENGTH_MILLIS,
                COMPLETE_SILENCE_MS
            )
            putExtra(
                RecognizerIntent.EXTRA_SPEECH_INPUT_POSSIBLY_COMPLETE_SILENCE_LENGTH_MILLIS,
                POSSIBLY_COMPLETE_SILENCE_MS
            )
            putExtra(
                RecognizerIntent.EXTRA_SPEECH_INPUT_MINIMUM_LENGTH_MILLIS,
                MIN_SPEECH_LENGTH_MS
            )
        }

        try {
            recognizer.startListening(recognizerIntent)
            scheduleNoSpeechTimeout()
        } catch (e: Exception) {
            deliverAndFinish(
                AskVoiceOutcome.Fallback(
                    "Unable to start speech recognition — starting Explore without instruction"
                )
            )
        }
    }

    private fun handleUserDone() {
        if (completed) return
        userTappedDone = true
        mainHandler.removeCallbacks(noSpeechTimeoutRunnable)
        mainHandler.removeCallbacks(silenceTimeoutRunnable)
        overlayCard?.setFinalizing()
        runCatching { speechRecognizer?.stopListening() }
        scheduleFinalizeTimeout(DONE_FINALIZE_TIMEOUT_MS)
    }

    private fun handleUserCancel() {
        if (completed) return
        runCatching { speechRecognizer?.cancel() }
        deliverAndFinish(AskVoiceOutcome.Cancelled("Explore started without instruction"))
    }

    private fun deliverAndFinish(outcome: AskVoiceOutcome) {
        if (completed) return
        completed = true
        cleanupResources()
        AskVoiceCoordinator.completeCapture(outcome)
        finishQuietly()
    }

    private fun finishWithoutStartingFallback() {
        if (completed) return
        completed = true
        cleanupResources()
        finishQuietly()
    }

    private fun cleanupResources() {
        mainHandler.removeCallbacks(noSpeechTimeoutRunnable)
        mainHandler.removeCallbacks(silenceTimeoutRunnable)
        mainHandler.removeCallbacks(finalizeTimeoutRunnable)
        AskVoiceCoordinator.unregisterAbortHandler(abortHandler)
        overlayCard?.dismiss()
        overlayCard = null
        speechRecognizer?.let { recognizer ->
            runCatching { recognizer.cancel() }
            runCatching { recognizer.destroy() }
        }
        speechRecognizer = null
    }

    private fun finishQuietly() {
        if (!isFinishing && !isDestroyed) {
            finish()
            overrideActivityTransition(OVERRIDE_TRANSITION_CLOSE, 0, 0)
        }
    }

    private fun scheduleNoSpeechTimeout() {
        mainHandler.removeCallbacks(noSpeechTimeoutRunnable)
        mainHandler.postDelayed(noSpeechTimeoutRunnable, INITIAL_NO_SPEECH_TIMEOUT_MS)
    }

    private fun scheduleSilenceTimeout(delayMs: Long) {
        mainHandler.removeCallbacks(silenceTimeoutRunnable)
        mainHandler.postDelayed(silenceTimeoutRunnable, delayMs)
    }

    private fun scheduleFinalizeTimeout(delayMs: Long = DONE_FINALIZE_TIMEOUT_MS) {
        mainHandler.removeCallbacks(finalizeTimeoutRunnable)
        mainHandler.postDelayed(finalizeTimeoutRunnable, delayMs)
    }

    private fun formatRecognitionError(error: Int): String = when (error) {
        SpeechRecognizer.ERROR_NO_MATCH ->
            "Didn't catch that — starting Explore without instruction"
        SpeechRecognizer.ERROR_SPEECH_TIMEOUT ->
            "No speech detected — starting Explore without instruction"
        SpeechRecognizer.ERROR_NETWORK,
        SpeechRecognizer.ERROR_NETWORK_TIMEOUT ->
            "Speech recognition network error — starting Explore without instruction"
        SpeechRecognizer.ERROR_RECOGNIZER_BUSY ->
            "Speech recognizer busy — starting Explore without instruction"
        SpeechRecognizer.ERROR_INSUFFICIENT_PERMISSIONS ->
            "Microphone permission unavailable — starting Explore without instruction"
        SpeechRecognizer.ERROR_AUDIO ->
            "Microphone audio error — starting Explore without instruction"
        SpeechRecognizer.ERROR_SERVER,
        SpeechRecognizer.ERROR_SERVER_DISCONNECTED ->
            "Speech recognition service error — starting Explore without instruction"
        SpeechRecognizer.ERROR_CLIENT ->
            "Speech recognition unavailable — starting Explore without instruction"
        else ->
            "Speech recognition failed (code $error) — starting Explore without instruction"
    }

    companion object {
        private const val COMPLETE_SILENCE_MS = 2_500L
        private const val POSSIBLY_COMPLETE_SILENCE_MS = 2_000L
        private const val MIN_SPEECH_LENGTH_MS = 1_000L

        private const val INITIAL_NO_SPEECH_TIMEOUT_MS = 12_000L
        private const val POST_PARTIAL_SILENCE_TIMEOUT_MS = 4_000L
        private const val MAX_SPEECH_FALLBACK_TIMEOUT_MS = 20_000L
        private const val DONE_FINALIZE_TIMEOUT_MS = 1_500L
        private const val END_OF_SPEECH_FINALIZE_TIMEOUT_MS = 3_000L

        fun launch(context: Context) {
            val intent = Intent(context, AskVoiceActivity::class.java).apply {
                addFlags(
                    Intent.FLAG_ACTIVITY_NEW_TASK or
                        Intent.FLAG_ACTIVITY_NO_ANIMATION or
                        Intent.FLAG_ACTIVITY_EXCLUDE_FROM_RECENTS
                )
            }
            context.startActivity(intent)
        }
    }
}
