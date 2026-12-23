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
import kotlin.math.roundToInt

/**
 * Compact non-focusable error detail & retry sheet displayed when tapping the floating pad
 * in [InstructionsPadState.Error].
 */
class InstructionsPadErrorController(
    private val context: Context,
    private val windowManager: WindowManager,
    private val onRetry: () -> Unit,
    private val onRecordAnyway: () -> Unit,
    private val onDismissError: () -> Unit
) {
    private var errorView: View? = null

    val isShowing: Boolean
        get() = errorView != null

    @SuppressLint("InflateParams", "ClickableViewAccessibility")
    fun show(error: InstructionsPadState.Error) {
        dismissPopup()

        val view = LayoutInflater.from(context).inflate(R.layout.overlay_pad_error, null)
        view.findViewById<TextView>(R.id.tvPadErrorTitle).text = titleFor(error.kind)
        view.findViewById<TextView>(R.id.tvPadErrorMessage).text = error.message

        view.findViewById<Button>(R.id.btnPadErrorClose).setOnClickListener {
            dismissPopup()
        }

        val primaryBtn = view.findViewById<Button>(R.id.btnPadErrorPrimary)
        primaryBtn.text = primaryButtonTextFor(error.retryAction)
        primaryBtn.setOnClickListener {
            dismissPopup()
            onRetry()
        }

        val dismissBtn = view.findViewById<Button>(R.id.btnPadErrorDismiss)
        dismissBtn.text = context.getString(
            if (error.uploadStillCounts) R.string.pad_error_continue_waiting else R.string.pad_error_dismiss
        )
        dismissBtn.setOnClickListener {
            dismissPopup()
            onDismissError()
        }

        val recordAnywayBtn = view.findViewById<Button>(R.id.btnPadErrorRecordAnyway)
        val allowRecordAnyway = error.kind == PadErrorKind.SYNC_BLOCKED ||
            error.kind == PadErrorKind.SYNC_FAILED
        recordAnywayBtn.visibility = if (allowRecordAnyway) View.VISIBLE else View.GONE
        recordAnywayBtn.setOnClickListener {
            dismissPopup()
            onRecordAnyway()
        }

        view.setOnTouchListener { _, event ->
            if (event.actionMasked == MotionEvent.ACTION_OUTSIDE) {
                dismissPopup()
                true
            } else {
                false
            }
        }

        val density = context.resources.displayMetrics.density
        val bounds = windowManager.currentWindowMetrics.bounds
        val desiredWidth = (288f * density).roundToInt()
        val maxAllowedWidth = (bounds.width() - (28f * density).roundToInt()).coerceAtLeast(210)
        val params = WindowManager.LayoutParams(
            desiredWidth.coerceAtMost(maxAllowedWidth),
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_WATCH_OUTSIDE_TOUCH or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.CENTER
            x = 0
            y = 0
        }

        runCatching {
            windowManager.addView(view, params)
            errorView = view
        }
    }

    fun dismissPopup() {
        errorView?.let { view ->
            runCatching { windowManager.removeView(view) }
        }
        errorView = null
    }

    private fun titleFor(kind: PadErrorKind): String = when (kind) {
        PadErrorKind.MIC_PERMISSION -> context.getString(R.string.voice_ask_title_mic_needed)
        PadErrorKind.DRIVE_SETUP -> context.getString(R.string.voice_ask_title_setup_needed)
        PadErrorKind.SYNC_BLOCKED -> context.getString(R.string.pad_error_title_sync_blocked)
        PadErrorKind.SYNC_FAILED -> context.getString(R.string.sync_overlay_title_failed)
        PadErrorKind.RECORDING_FAILED -> context.getString(R.string.voice_ask_title_rec_error)
        PadErrorKind.UPLOAD_FAILED -> context.getString(R.string.voice_ask_title_upload_error)
        PadErrorKind.RELOAD_FAILED -> context.getString(R.string.sync_overlay_title_reload_failed)
        PadErrorKind.WAKE_PING_FAILED -> context.getString(R.string.pad_error_title_wake_ping_failed)
    }

    private fun primaryButtonTextFor(action: PadRetryAction): String = when (action) {
        PadRetryAction.OPEN_MIC_PERMISSION -> context.getString(R.string.voice_ask_btn_grant_mic)
        PadRetryAction.OPEN_DRIVE_SETUP -> context.getString(R.string.voice_ask_btn_open_setup)
        PadRetryAction.OPEN_SYNC_SETUP -> context.getString(R.string.pad_error_btn_open_sync_setup)
        PadRetryAction.RETRY_WAKE_PING -> context.getString(R.string.pad_error_btn_retry_ping)
        else -> context.getString(R.string.voice_ask_btn_retry)
    }
}
