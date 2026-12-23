package com.koalamacrobar.overlay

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
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlin.math.roundToInt

/**
 * Lightweight, non-focusable overlay status panel for one-tap floating Koala Sync.
 *
 * Uses [WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE] so the foreground app (e.g., Koala Sampler)
 * never loses focus or leaves the screen while sync runs or shows its brief result toast/panel.
 */
class SyncStatusOverlayController(
    private val context: Context,
    private val windowManager: WindowManager,
    private val scope: CoroutineScope,
    private val isExploreBannerShowing: () -> Boolean = { false }
) {

    private var rootView: View? = null
    private var statusDot: View? = null
    private var textArea: View? = null
    private var titleView: TextView? = null
    private var messageView: TextView? = null
    private var hintView: TextView? = null
    private var actionButton: Button? = null
    private var dismissButton: Button? = null
    private var layoutParams: WindowManager.LayoutParams? = null
    private var dismissJob: Job? = null

    val isShowing: Boolean
        get() = rootView != null

    fun setTemporarilyHidden(hidden: Boolean) {
        rootView?.visibility = if (hidden) View.GONE else View.VISIBLE
    }

    fun showSyncing(detail: String) {
        cancelAutoDismiss()
        ensureAttached()
        rootView?.visibility = View.VISIBLE
        rootView?.setBackgroundResource(R.drawable.bg_sync_banner)
        statusDot?.setBackgroundResource(R.drawable.bg_status_dot_sync)
        titleView?.text = context.getString(R.string.sync_overlay_title_syncing)
        messageView?.text = detail
        hintView?.visibility = View.GONE
        actionButton?.visibility = View.GONE
        dismissButton?.visibility = View.GONE
        textArea?.setOnClickListener(null)
        textArea?.isClickable = false
    }

    fun showResult(
        summary: String,
        hasItemFailures: Boolean,
        onTapOpenLog: () -> Unit,
        brief: Boolean = false
    ) {
        cancelAutoDismiss()
        ensureAttached()
        rootView?.visibility = View.VISIBLE
        rootView?.setBackgroundResource(
            if (hasItemFailures) R.drawable.bg_sync_banner_warn else R.drawable.bg_sync_banner_ok
        )
        statusDot?.setBackgroundResource(
            if (hasItemFailures) R.drawable.bg_status_dot_off else R.drawable.bg_status_dot_ok
        )
        titleView?.text = context.getString(
            if (hasItemFailures) R.string.sync_overlay_title_partial else R.string.sync_overlay_title_done
        )
        messageView?.text = if (brief && !hasItemFailures) {
            summary.lineSequence().firstOrNull()?.takeIf { it.isNotBlank() } ?: summary
        } else {
            summary
        }
        hintView?.visibility = if (brief && !hasItemFailures) View.GONE else View.VISIBLE
        dismissButton?.visibility = View.VISIBLE
        textArea?.isClickable = true
        textArea?.setOnClickListener {
            dismiss()
            onTapOpenLog()
        }

        if (hasItemFailures) {
            actionButton?.visibility = View.VISIBLE
            actionButton?.text = context.getString(R.string.sync_overlay_open_macro_bar)
            actionButton?.setOnClickListener {
                dismiss()
                onTapOpenLog()
            }
        } else {
            actionButton?.visibility = View.GONE
        }

        val dismissDelayMs = when {
            hasItemFailures -> ERROR_DISMISS_MS
            brief -> BRIEF_SUCCESS_DISMISS_MS
            summary.contains('\n') -> DETAILED_SUCCESS_DISMISS_MS
            else -> SUCCESS_DISMISS_MS
        }
        scheduleAutoDismiss(dismissDelayMs)
    }

    fun showBlocked(
        title: String,
        message: String,
        onOpenMacroBar: () -> Unit
    ) {
        showActionableWarning(
            title = title,
            message = message,
            onOpenMacroBar = onOpenMacroBar
        )
    }

    fun showError(
        message: String,
        onOpenMacroBar: () -> Unit
    ) {
        showActionableWarning(
            title = context.getString(R.string.sync_overlay_title_failed),
            message = message,
            onOpenMacroBar = onOpenMacroBar
        )
    }

    fun showReloadFailed(
        message: String,
        onTapOpenLog: () -> Unit
    ) {
        showActionableWarning(
            title = context.getString(R.string.sync_overlay_title_reload_failed),
            message = message,
            onOpenMacroBar = onTapOpenLog,
            dismissMs = ERROR_DISMISS_MS
        )
    }

    fun showReloadConfirmation(
        message: String,
        onTapOpenLog: () -> Unit
    ) {
        cancelAutoDismiss()
        ensureAttached()
        rootView?.visibility = View.VISIBLE
        rootView?.setBackgroundResource(R.drawable.bg_sync_banner_warn)
        statusDot?.setBackgroundResource(R.drawable.bg_status_dot_warn)
        titleView?.text = context.getString(R.string.sync_overlay_title_reload_confirm)
        messageView?.text = message
        hintView?.visibility = View.VISIBLE
        dismissButton?.visibility = View.VISIBLE
        actionButton?.visibility = View.GONE
        textArea?.isClickable = true
        textArea?.setOnClickListener {
            dismiss()
            onTapOpenLog()
        }
        scheduleAutoDismiss(CONFIRM_DISMISS_MS)
    }

    fun dismiss() {
        cancelAutoDismiss()
        rootView?.let { view ->
            runCatching { windowManager.removeView(view) }
        }
        rootView = null
        statusDot = null
        textArea = null
        titleView = null
        messageView = null
        hintView = null
        actionButton = null
        dismissButton = null
        layoutParams = null
    }

    private fun showActionableWarning(
        title: String,
        message: String,
        onOpenMacroBar: () -> Unit,
        dismissMs: Long = ERROR_DISMISS_MS
    ) {
        cancelAutoDismiss()
        ensureAttached()
        rootView?.visibility = View.VISIBLE
        rootView?.setBackgroundResource(R.drawable.bg_sync_banner_warn)
        statusDot?.setBackgroundResource(R.drawable.bg_status_dot_off)
        titleView?.text = title
        messageView?.text = message
        hintView?.visibility = View.GONE
        dismissButton?.visibility = View.VISIBLE
        textArea?.isClickable = true
        textArea?.setOnClickListener {
            dismiss()
            onOpenMacroBar()
        }
        actionButton?.visibility = View.VISIBLE
        actionButton?.text = context.getString(R.string.sync_overlay_open_macro_bar)
        actionButton?.setOnClickListener {
            dismiss()
            onOpenMacroBar()
        }
        scheduleAutoDismiss(dismissMs)
    }

    @SuppressLint("InflateParams")
    private fun ensureAttached() {
        val density = context.resources.displayMetrics.density
        val targetY = ((if (isExploreBannerShowing()) 98f else 36f) * density).roundToInt()

        val existingView = rootView
        val existingParams = layoutParams
        if (existingView != null && existingParams != null) {
            if (existingParams.y != targetY) {
                existingParams.y = targetY
                runCatching { windowManager.updateViewLayout(existingView, existingParams) }
            }
            return
        }

        val view = LayoutInflater.from(context).inflate(R.layout.overlay_sync_status, null)
        val screenWidth = windowManager.currentWindowMetrics.bounds.width()
        val horizontalMargin = (24f * density).roundToInt()
        val maxWidth = (340f * density).roundToInt()
        val minWidth = (220f * density).roundToInt()
        val panelWidth = (screenWidth - horizontalMargin).coerceIn(minWidth, maxWidth)

        val params = WindowManager.LayoutParams(
            panelWidth,
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.CENTER_HORIZONTAL
            x = 0
            y = targetY
        }

        runCatching {
            windowManager.addView(view, params)
            rootView = view
            layoutParams = params
            statusDot = view.findViewById(R.id.viewSyncStatusDot)
            textArea = view.findViewById(R.id.syncStatusTextArea)
            titleView = view.findViewById(R.id.tvSyncOverlayTitle)
            messageView = view.findViewById(R.id.tvSyncOverlayMessage)
            hintView = view.findViewById(R.id.tvSyncOverlayHint)
            actionButton = view.findViewById(R.id.btnSyncOverlayAction)
            dismissButton = view.findViewById(R.id.btnSyncOverlayDismiss)
            dismissButton?.setOnClickListener { dismiss() }
        }
    }

    private fun scheduleAutoDismiss(delayMs: Long) {
        cancelAutoDismiss()
        dismissJob = scope.launch {
            delay(delayMs)
            dismiss()
        }
    }

    private fun cancelAutoDismiss() {
        dismissJob?.cancel()
        dismissJob = null
    }

    companion object {
        const val BRIEF_SUCCESS_DISMISS_MS = 2_500L
        const val SUCCESS_DISMISS_MS = 5_000L
        const val DETAILED_SUCCESS_DISMISS_MS = 8_000L
        const val ERROR_DISMISS_MS = 8_000L
        const val CONFIRM_DISMISS_MS = 15_000L
    }
}
