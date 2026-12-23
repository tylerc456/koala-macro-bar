package com.koalamacrobar.overlay

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.PixelFormat
import android.util.TypedValue
import android.view.Gravity
import android.view.LayoutInflater
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import android.widget.Button
import android.widget.LinearLayout
import android.widget.TextView
import com.koalamacrobar.R
import com.koalamacrobar.data.MacroDefinition
import kotlin.math.roundToInt

/**
 * Non-focusable overlay menu opened by long-pressing the floating INSTRUCTIONS pad.
 * Keeps every command previously on the floating pill (plus pad settings) one long-press away
 * without ever leaving Koala Sampler.
 */
class InstructionsPadMenuController(
    private val context: Context,
    private val windowManager: WindowManager,
    private val onSyncNow: () -> Unit,
    private val onAskVoice: () -> Unit,
    private val onExplore: () -> Unit,
    private val onLayoutCleanup: () -> Unit = {},
    private val onTextInstruction: () -> Unit = {},
    private val onStop: () -> Unit,
    private val onToggleAutoReload: () -> Unit,
    private val onToggleTransparency: () -> Unit,
    private val onResetPosition: () -> Unit,
    private val onCalibrate: () -> Unit,
    private val onRunMacro: (MacroDefinition) -> Unit,
    private val onOpenApp: () -> Unit,
    private val onCloseOverlay: () -> Unit
) {
    private var menuView: View? = null

    val isShowing: Boolean
        get() = menuView != null

    @SuppressLint("InflateParams", "ClickableViewAccessibility")
    fun show(
        stateSummary: String,
        isExploreRunning: Boolean,
        autoReloadEnabled: Boolean,
        semiTransparentIdle: Boolean,
        visibleMacros: List<MacroDefinition>
    ) {
        dismiss()

        val view = LayoutInflater.from(context).inflate(R.layout.overlay_pad_menu, null)
        view.findViewById<TextView>(R.id.tvPadMenuSubtitle).text = stateSummary
        view.findViewById<Button>(R.id.btnPadMenuClose).setOnClickListener { dismiss() }

        view.findViewById<Button>(R.id.btnPadMenuSyncNow).setOnClickListener {
            dismiss()
            onSyncNow()
        }
        view.findViewById<Button>(R.id.btnPadMenuAskVoice).setOnClickListener {
            dismiss()
            onAskVoice()
        }

        val exploreBtn = view.findViewById<Button>(R.id.btnPadMenuExplore)
        exploreBtn.text = context.getString(
            if (isExploreRunning) R.string.pad_menu_stop_explore else R.string.pad_menu_explore
        )
        exploreBtn.setBackgroundResource(
            if (isExploreRunning) R.drawable.bg_explore_btn_running else R.drawable.bg_explore_btn
        )
        exploreBtn.setOnClickListener {
            dismiss()
            onExplore()
        }

        view.findViewById<Button>(R.id.btnPadMenuTextInstruction).setOnClickListener {
            dismiss()
            onTextInstruction()
        }

        val cleanupBtn = view.findViewById<Button>(R.id.btnPadMenuLayoutCleanup)
        var cleanupArmed = false
        cleanupBtn.setOnClickListener {
            if (!cleanupArmed) {
                cleanupArmed = true
                cleanupBtn.text = context.getString(R.string.pad_menu_layout_cleanup_confirm)
                view.findViewById<TextView>(R.id.tvPadMenuSubtitle).text =
                    context.getString(R.string.pad_menu_layout_cleanup_detail)
            } else {
                dismiss()
                onLayoutCleanup()
            }
        }

        view.findViewById<Button>(R.id.btnPadMenuStop).setOnClickListener {
            dismiss()
            onStop()
        }

        val autoReloadBtn = view.findViewById<Button>(R.id.btnPadMenuToggleAutoReload)
        autoReloadBtn.text = context.getString(
            if (autoReloadEnabled) R.string.pad_menu_auto_reload_on else R.string.pad_menu_auto_reload_off
        )
        autoReloadBtn.setOnClickListener {
            dismiss()
            onToggleAutoReload()
        }

        val transparencyBtn = view.findViewById<Button>(R.id.btnPadMenuToggleTransparency)
        transparencyBtn.text = context.getString(
            if (semiTransparentIdle) R.string.pad_menu_transparency_on else R.string.pad_menu_transparency_off
        )
        transparencyBtn.setOnClickListener {
            dismiss()
            onToggleTransparency()
        }

        view.findViewById<Button>(R.id.btnPadMenuResetPosition).setOnClickListener {
            dismiss()
            onResetPosition()
        }

        view.findViewById<Button>(R.id.btnPadMenuCalibrate).setOnClickListener {
            dismiss()
            onCalibrate()
        }

        view.findViewById<Button>(R.id.btnPadMenuOpenApp).setOnClickListener {
            dismiss()
            onOpenApp()
        }

        view.findViewById<Button>(R.id.btnPadMenuCloseOverlay).setOnClickListener {
            dismiss()
            onCloseOverlay()
        }

        val macrosContainer = view.findViewById<LinearLayout>(R.id.padMenuMacrosContainer)
        if (visibleMacros.isNotEmpty()) {
            macrosContainer.visibility = View.VISIBLE
            val density = context.resources.displayMetrics.density
            for (macro in visibleMacros) {
                val btn = Button(context).apply {
                    text = "Macro: ${macro.name}"
                    isAllCaps = false
                    setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f)
                    setTextColor(0xFFF8FAFC.toInt())
                    gravity = Gravity.CENTER_VERTICAL or Gravity.START
                    minHeight = 0
                    minimumHeight = 0
                    setPadding((10 * density).roundToInt(), 0, (10 * density).roundToInt(), 0)
                    setBackgroundResource(R.drawable.bg_tool_btn)
                    setOnClickListener {
                        dismiss()
                        onRunMacro(macro)
                    }
                }
                val lp = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    (34 * density).roundToInt()
                ).apply {
                    topMargin = (4 * density).roundToInt()
                }
                macrosContainer.addView(btn, lp)
            }
        }

        // Dismiss cleanly when the user taps outside the menu card.
        view.setOnTouchListener { _, event ->
            if (event.actionMasked == MotionEvent.ACTION_OUTSIDE) {
                dismiss()
                true
            } else {
                false
            }
        }

        val density = context.resources.displayMetrics.density
        val bounds = windowManager.currentWindowMetrics.bounds
        val desiredWidth = (268f * density).roundToInt()
        val maxAllowedWidth = (bounds.width() - (28f * density).roundToInt()).coerceAtLeast(200)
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
            menuView = view
        }
    }

    fun dismiss() {
        menuView?.let { view ->
            runCatching { windowManager.removeView(view) }
        }
        menuView = null
    }
}
