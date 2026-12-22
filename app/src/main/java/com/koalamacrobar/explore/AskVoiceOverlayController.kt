package com.koalamacrobar.explore

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.PixelFormat
import android.view.Gravity
import android.view.LayoutInflater
import android.view.View
import android.view.WindowManager
import android.widget.Button
import android.widget.TextView
import com.koalamacrobar.R
import kotlin.math.roundToInt

/**
 * Displays a compact overlay card while ASK speech recognition is active,
 * showing live partial transcripts plus Cancel and Done buttons while keeping
 * the Explore banner and floating macro bar visible.
 */
class AskVoiceOverlayController(
    private val context: Context,
    private val windowManager: WindowManager,
    private val onCancel: () -> Unit,
    private val onDone: () -> Unit
) {

    private var cardView: View? = null
    private var statusView: TextView? = null
    private var transcriptView: TextView? = null
    private var doneButton: Button? = null

    val isShowing: Boolean
        get() = cardView != null

    @SuppressLint("InflateParams")
    fun show() {
        if (cardView != null) return

        val view = LayoutInflater.from(context).inflate(R.layout.overlay_ask_voice_card, null)
        statusView = view.findViewById(R.id.tvAskVoiceStatus)
        transcriptView = view.findViewById(R.id.tvAskVoiceTranscript)
        doneButton = view.findViewById(R.id.btnAskVoiceDone)

        view.findViewById<Button>(R.id.btnAskVoiceCancel).setOnClickListener {
            onCancel()
        }
        doneButton?.setOnClickListener {
            onDone()
        }

        val density = context.resources.displayMetrics.density
        val params = WindowManager.LayoutParams(
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
                WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.CENTER_HORIZONTAL
            x = 0
            // Position cleanly beneath the Explore status banner (y=36dp) so STOP remains accessible.
            y = (104f * density).roundToInt()
        }

        runCatching {
            windowManager.addView(view, params)
            cardView = view
        }
    }

    fun updateStatus(status: String) {
        statusView?.text = status
    }

    fun updateTranscript(transcript: String) {
        val clean = transcript.trim()
        val tv = transcriptView ?: return
        if (clean.isNotEmpty()) {
            tv.text = clean
            tv.setTextColor(0xFFF8FAFC.toInt())
        } else {
            tv.text = context.getString(R.string.ask_voice_placeholder)
            tv.setTextColor(0xFF94A3B8.toInt())
        }
    }

    fun setFinalizing() {
        statusView?.text = context.getString(R.string.ask_voice_status_finalizing)
        doneButton?.isEnabled = false
        doneButton?.alpha = 0.6f
    }

    fun dismiss() {
        cardView?.let { view ->
            runCatching { windowManager.removeView(view) }
        }
        cardView = null
        statusView = null
        transcriptView = null
        doneButton = null
    }
}
