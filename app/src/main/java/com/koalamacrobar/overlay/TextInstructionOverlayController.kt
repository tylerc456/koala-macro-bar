package com.koalamacrobar.overlay

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.PixelFormat
import android.view.Gravity
import android.view.LayoutInflater
import android.view.View
import android.view.WindowManager
import android.view.inputmethod.InputMethodManager
import android.widget.Button
import android.widget.EditText
import com.koalamacrobar.R
import kotlin.math.roundToInt

/**
 * Focusable overlay dialog for typing a text instruction to Mark.
 * Same handoff as the voice pad, no microphone. Also lets Explore-mode
 * UI tests drive the full pad loop by typing instead of speaking.
 */
class TextInstructionOverlayController(
    private val context: Context,
    private val windowManager: WindowManager,
    private val onSubmit: (String) -> Unit
) {
    private var dialogView: View? = null

    val isShowing: Boolean
        get() = dialogView != null

    @SuppressLint("InflateParams")
    fun show() {
        dismiss()
        val view = LayoutInflater.from(context).inflate(R.layout.overlay_text_instruction, null)
        val input = view.findViewById<EditText>(R.id.etTextInstruction)
        view.findViewById<Button>(R.id.btnTextInstructionCancel).setOnClickListener { dismiss() }
        view.findViewById<Button>(R.id.btnTextInstructionSubmit).setOnClickListener {
            val text = input.text?.toString()?.trim().orEmpty()
            if (text.isEmpty()) {
                input.error = "Type an instruction first"
                return@setOnClickListener
            }
            dismiss()
            onSubmit(text)
        }

        val density = context.resources.displayMetrics.density
        val bounds = windowManager.currentWindowMetrics.bounds
        val desiredWidth = (320f * density).roundToInt()
        val maxAllowedWidth = (bounds.width() - (28f * density).roundToInt()).coerceAtLeast(220)
        val params = WindowManager.LayoutParams(
            desiredWidth.coerceAtMost(maxAllowedWidth),
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.CENTER
            softInputMode = WindowManager.LayoutParams.SOFT_INPUT_STATE_VISIBLE or
                WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE
        }
        runCatching {
            windowManager.addView(view, params)
            dialogView = view
            input.requestFocus()
            val imm = context.getSystemService(Context.INPUT_METHOD_SERVICE) as? InputMethodManager
            imm?.showSoftInput(input, InputMethodManager.SHOW_IMPLICIT)
        }
    }

    fun dismiss() {
        dialogView?.let { view ->
            val imm = context.getSystemService(Context.INPUT_METHOD_SERVICE) as? InputMethodManager
            imm?.hideSoftInputFromWindow(view.windowToken, 0)
            runCatching { windowManager.removeView(view) }
        }
        dialogView = null
    }
}
