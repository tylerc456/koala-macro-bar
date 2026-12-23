package com.koalamacrobar.overlay

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.PixelFormat
import android.view.Gravity
import android.view.LayoutInflater
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import android.widget.Button
import android.widget.TextView
import com.koalamacrobar.R
import com.koalamacrobar.explore.VoiceAskJsonCodec
import com.koalamacrobar.explore.VoiceAskPanelState
import kotlin.math.roundToInt

/**
 * Compact, draggable always-on-top recording panel for Voice ASK.
 * Stays non-focusable (`FLAG_NOT_FOCUSABLE`) so the underlying app (Koala Sampler)
 * remains visible and foregrounded the entire time.
 */
class VoiceAskOverlayController(
    private val context: Context,
    private val windowManager: WindowManager,
    private val onStopAndSend: () -> Unit,
    private val onRetry: () -> Unit,
    private val onRequestMicPermission: () -> Unit,
    private val onOpenSetup: () -> Unit,
    private val onCancel: () -> Unit
) {

    private var panelView: View? = null
    private var layoutParams: WindowManager.LayoutParams? = null
    private var statusDot: View? = null
    private var titleView: TextView? = null
    private var timerView: TextView? = null
    private var detailView: TextView? = null
    private var actionsRow: View? = null
    private var primaryButton: Button? = null
    private var cancelButton: Button? = null

    private var currentState: VoiceAskPanelState = VoiceAskPanelState.Hidden
    private var pulsePhase: Boolean = false

    val isShowing: Boolean
        get() = panelView != null

    fun render(state: VoiceAskPanelState) {
        currentState = state
        if (state is VoiceAskPanelState.Hidden) {
            dismiss()
            return
        }

        ensureAttached()
        val dot = statusDot ?: return
        val title = titleView ?: return
        val timer = timerView ?: return
        val detail = detailView ?: return
        val actions = actionsRow ?: return
        val primary = primaryButton ?: return
        val cancel = cancelButton ?: return

        when (state) {
            is VoiceAskPanelState.Hidden -> Unit

            is VoiceAskPanelState.NeedsMicPermission -> {
                dot.setBackgroundResource(R.drawable.bg_status_dot_warn)
                dot.alpha = 1f
                title.text = context.getString(R.string.voice_ask_title_mic_needed)
                timer.visibility = View.GONE
                detail.visibility = View.VISIBLE
                detail.text = state.message
                detail.setTextColor(0xFFFDE68A.toInt())
                actions.visibility = View.VISIBLE
                primary.text = context.getString(R.string.voice_ask_btn_grant_mic)
                primary.setBackgroundResource(R.drawable.bg_ask_btn)
                primary.setTextColor(0xFFEEF2FF.toInt())
                primary.isEnabled = true
                primary.alpha = 1f
                cancel.isEnabled = true
            }

            is VoiceAskPanelState.NeedsDriveSetup -> {
                dot.setBackgroundResource(R.drawable.bg_status_dot_warn)
                dot.alpha = 1f
                title.text = context.getString(R.string.voice_ask_title_setup_needed)
                timer.visibility = View.GONE
                detail.visibility = View.VISIBLE
                detail.text = state.message
                detail.setTextColor(0xFFFDE68A.toInt())
                actions.visibility = View.VISIBLE
                primary.text = context.getString(R.string.voice_ask_btn_open_setup)
                primary.setBackgroundResource(R.drawable.bg_ask_btn)
                primary.setTextColor(0xFFEEF2FF.toInt())
                primary.isEnabled = true
                primary.alpha = 1f
                cancel.isEnabled = true
            }

            is VoiceAskPanelState.Recording -> {
                dot.setBackgroundResource(R.drawable.bg_rec_dot)
                pulsePhase = !pulsePhase
                dot.alpha = if (pulsePhase) 1f else 0.4f
                title.text = context.getString(R.string.voice_ask_title_recording)
                timer.visibility = View.VISIBLE
                timer.text = VoiceAskJsonCodec.formatElapsedWithCap(
                    elapsedMs = state.elapsedMs,
                    maxDurationMs = state.maxDurationMs
                )
                detail.visibility = View.VISIBLE
                detail.text = context.getString(R.string.voice_ask_hint_recording)
                detail.setTextColor(0xFF94A3B8.toInt())
                actions.visibility = View.VISIBLE
                primary.text = context.getString(R.string.voice_ask_btn_stop_send)
                primary.setBackgroundResource(R.drawable.bg_explore_btn)
                primary.setTextColor(0xFFECFDF5.toInt())
                primary.isEnabled = true
                primary.alpha = 1f
                cancel.isEnabled = true
            }

            is VoiceAskPanelState.Recorded -> {
                dot.setBackgroundResource(R.drawable.bg_status_dot_warn)
                dot.alpha = 1f
                title.text = context.getString(R.string.voice_ask_title_ready)
                timer.visibility = View.VISIBLE
                timer.text = VoiceAskJsonCodec.formatDuration(state.recording.durationMs)
                detail.visibility = View.VISIBLE
                detail.text = state.statusMessage
                detail.setTextColor(0xFFFDE68A.toInt())
                actions.visibility = View.VISIBLE
                primary.text = context.getString(R.string.voice_ask_btn_send)
                primary.setBackgroundResource(R.drawable.bg_explore_btn)
                primary.setTextColor(0xFFECFDF5.toInt())
                primary.isEnabled = true
                primary.alpha = 1f
                cancel.isEnabled = true
            }

            is VoiceAskPanelState.RecordingError -> {
                dot.setBackgroundResource(R.drawable.bg_status_dot_warn)
                dot.alpha = 1f
                title.text = context.getString(R.string.voice_ask_title_rec_error)
                timer.visibility = View.GONE
                detail.visibility = View.VISIBLE
                detail.text = state.message
                detail.setTextColor(0xFFFCA5A5.toInt())
                actions.visibility = View.VISIBLE
                primary.text = context.getString(R.string.voice_ask_btn_retry)
                primary.setBackgroundResource(R.drawable.bg_ask_btn)
                primary.setTextColor(0xFFEEF2FF.toInt())
                primary.isEnabled = true
                primary.alpha = 1f
                cancel.isEnabled = true
            }

            is VoiceAskPanelState.Uploading -> {
                dot.setBackgroundResource(R.drawable.bg_status_dot_busy)
                dot.alpha = 1f
                title.text = context.getString(R.string.voice_ask_title_sending)
                timer.visibility = View.VISIBLE
                timer.text = VoiceAskJsonCodec.formatDuration(state.durationMs)
                detail.visibility = View.VISIBLE
                detail.text = state.phase
                detail.setTextColor(0xFFCBD5E1.toInt())
                actions.visibility = View.VISIBLE
                primary.text = context.getString(R.string.voice_ask_btn_sending)
                primary.setBackgroundResource(R.drawable.bg_ask_btn)
                primary.setTextColor(0xFFEEF2FF.toInt())
                primary.isEnabled = false
                primary.alpha = 0.55f
                cancel.isEnabled = true
            }

            is VoiceAskPanelState.UploadError -> {
                dot.setBackgroundResource(R.drawable.bg_status_dot_warn)
                dot.alpha = 1f
                title.text = context.getString(R.string.voice_ask_title_upload_error)
                timer.visibility = View.VISIBLE
                timer.text = VoiceAskJsonCodec.formatDuration(state.recording.durationMs)
                detail.visibility = View.VISIBLE
                detail.text = "${state.message} (Audio saved locally)"
                detail.setTextColor(0xFFFCA5A5.toInt())
                actions.visibility = View.VISIBLE
                primary.text = context.getString(R.string.voice_ask_btn_retry)
                primary.setBackgroundResource(R.drawable.bg_ask_btn)
                primary.setTextColor(0xFFEEF2FF.toInt())
                primary.isEnabled = true
                primary.alpha = 1f
                cancel.isEnabled = true
            }

            is VoiceAskPanelState.Sent -> {
                dot.setBackgroundResource(R.drawable.bg_status_dot_ok)
                dot.alpha = 1f
                title.text = state.statusText
                timer.visibility = View.GONE
                detail.visibility = View.VISIBLE
                detail.text = "Session ${state.sessionId}"
                detail.setTextColor(0xFF34D399.toInt())
                actions.visibility = View.GONE
            }
        }
    }

    /**
     * Briefly hides the overlay panel during screenshot capture so `step-001.jpg`
     * shows the underlying Koala Sampler UI cleanly unobstructed.
     */
    fun setTemporarilyHidden(hidden: Boolean) {
        panelView?.visibility = if (hidden) View.INVISIBLE else View.VISIBLE
    }

    fun dismiss() {
        panelView?.let { view ->
            runCatching { windowManager.removeView(view) }
        }
        panelView = null
        layoutParams = null
        statusDot = null
        titleView = null
        timerView = null
        detailView = null
        actionsRow = null
        primaryButton = null
        cancelButton = null
    }

    @SuppressLint("InflateParams", "ClickableViewAccessibility")
    private fun ensureAttached() {
        if (panelView != null) return

        val view = LayoutInflater.from(context).inflate(R.layout.overlay_voice_ask_panel, null)
        statusDot = view.findViewById(R.id.viewVoiceAskDot)
        titleView = view.findViewById(R.id.tvVoiceAskTitle)
        timerView = view.findViewById(R.id.tvVoiceAskTimer)
        detailView = view.findViewById(R.id.tvVoiceAskDetail)
        actionsRow = view.findViewById(R.id.voiceAskActionsRow)
        primaryButton = view.findViewById(R.id.btnVoiceAskPrimary)
        cancelButton = view.findViewById(R.id.btnVoiceAskCancel)

        primaryButton?.setOnClickListener {
            when (currentState) {
                is VoiceAskPanelState.Recording,
                is VoiceAskPanelState.Recorded -> onStopAndSend()
                is VoiceAskPanelState.RecordingError,
                is VoiceAskPanelState.UploadError -> onRetry()
                is VoiceAskPanelState.NeedsMicPermission -> onRequestMicPermission()
                is VoiceAskPanelState.NeedsDriveSetup -> onOpenSetup()
                else -> Unit
            }
        }

        cancelButton?.setOnClickListener {
            onCancel()
        }

        val density = context.resources.displayMetrics.density
        val screenWidth = windowManager.currentWindowMetrics.bounds.width()
        val desiredWidth = (264f * density).roundToInt()
        val maxAllowedWidth = (screenWidth - (24f * density).roundToInt()).coerceAtLeast(180)
        val params = WindowManager.LayoutParams(
            desiredWidth.coerceAtMost(maxAllowedWidth),
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
                WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.CENTER_HORIZONTAL
            x = 0
            y = (84f * density).roundToInt()
        }

        val dragHeader = view.findViewById<View>(R.id.voiceAskDragHeader)
        attachDragListener(dragHeader, view, params)

        runCatching {
            windowManager.addView(view, params)
            panelView = view
            layoutParams = params
        }
    }

    @SuppressLint("ClickableViewAccessibility")
    private fun attachDragListener(
        handle: View,
        root: View,
        params: WindowManager.LayoutParams
    ) {
        var initialX = 0
        var initialY = 0
        var downRawX = 0f
        var downRawY = 0f

        handle.setOnTouchListener { _, event ->
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    initialX = params.x
                    initialY = params.y
                    downRawX = event.rawX
                    downRawY = event.rawY
                    true
                }
                MotionEvent.ACTION_MOVE -> {
                    val bounds = windowManager.currentWindowMetrics.bounds
                    val dx = (event.rawX - downRawX).roundToInt()
                    val dy = (event.rawY - downRawY).roundToInt()
                    val maxX = (bounds.width() / 2).coerceAtLeast(100)
                    params.x = (initialX + dx).coerceIn(-maxX, maxX)
                    params.y = (initialY + dy).coerceIn(
                        0,
                        (bounds.height() - root.height).coerceAtLeast(0)
                    )
                    runCatching { windowManager.updateViewLayout(root, params) }
                    true
                }
                else -> false
            }
        }
    }
}
