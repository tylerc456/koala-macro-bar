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
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import com.koalamacrobar.R
import com.koalamacrobar.data.MacroRepository
import com.koalamacrobar.data.TargetPoint
import kotlin.math.roundToInt

/**
 * Manages the Calibration Mode overlays:
 * 1. A fullscreen touch-capture layer (toggled between Armed and Passthrough so the user
 *    can navigate nested Koala Sampler menus between captures).
 * 2. A draggable floating HUD card for selecting/adding named targets and saving coordinates
 *    immediately to macros.json.
 */
class CalibrationOverlayController(
    private val context: Context,
    private val windowManager: WindowManager,
    private val repository: MacroRepository,
    private val onClosed: () -> Unit
) {

    var isShowing: Boolean = false
        private set

    private var captureView: CalibrationCaptureView? = null
    private var captureParams: WindowManager.LayoutParams? = null

    private var hudView: View? = null
    private var hudParams: WindowManager.LayoutParams? = null

    private var targetNames: MutableList<String> = mutableListOf()
    private var selectedIndex: Int = 0
    private var isArmed: Boolean = true
    private var lastStatusMessage: String = ""

    private lateinit var targetNameText: TextView
    private lateinit var targetCoordsText: TextView
    private lateinit var statusText: TextView
    private lateinit var armToggleButton: Button
    private lateinit var addTargetRow: LinearLayout
    private lateinit var addTargetInput: EditText

    @SuppressLint("InflateParams", "ClickableViewAccessibility")
    fun show() {
        if (isShowing) return
        isShowing = true
        isArmed = true

        refreshTargetList()
        selectedIndex = 0
        lastStatusMessage = "Tap anywhere on screen to capture the selected target."

        val capture = CalibrationCaptureView(context) { x, y ->
            handleCapturedPoint(x, y)
        }
        val cParams = WindowManager.LayoutParams(
            WindowManager.LayoutParams.MATCH_PARENT,
            WindowManager.LayoutParams.MATCH_PARENT,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
                WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            layoutInDisplayCutoutMode =
                WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS
            fitInsetsTypes = 0
        }
        windowManager.addView(capture, cParams)
        captureView = capture
        captureParams = cParams

        val inflater = LayoutInflater.from(context)
        val hud = inflater.inflate(R.layout.overlay_calibration_hud, null)

        targetNameText = hud.findViewById(R.id.tvCalTargetName)
        targetCoordsText = hud.findViewById(R.id.tvCalTargetCoords)
        statusText = hud.findViewById(R.id.tvCalStatus)
        armToggleButton = hud.findViewById(R.id.btnCalArmToggle)
        addTargetRow = hud.findViewById(R.id.rowAddTarget)
        addTargetInput = hud.findViewById(R.id.etNewTargetName)

        hud.findViewById<View>(R.id.btnCalPrev).setOnClickListener {
            if (targetNames.isNotEmpty()) {
                selectedIndex = (selectedIndex - 1 + targetNames.size) % targetNames.size
                lastStatusMessage = "Selected '${currentTargetName()}'"
                updateUi()
            }
        }

        hud.findViewById<View>(R.id.btnCalNext).setOnClickListener {
            if (targetNames.isNotEmpty()) {
                selectedIndex = (selectedIndex + 1) % targetNames.size
                lastStatusMessage = "Selected '${currentTargetName()}'"
                updateUi()
            }
        }

        armToggleButton.setOnClickListener {
            setArmed(!isArmed)
        }

        hud.findViewById<View>(R.id.btnCalAddToggle).setOnClickListener {
            val showingInput = addTargetRow.visibility == View.VISIBLE
            setAddTargetInputVisible(!showingInput)
        }

        hud.findViewById<View>(R.id.btnCalAddConfirm).setOnClickListener {
            val rawName = addTargetInput.text.toString().trim()
            if (rawName.isEmpty()) {
                Toast.makeText(context, "Enter a target name", Toast.LENGTH_SHORT).show()
                return@setOnClickListener
            }
            val cleanName = rawName.replace(Regex("\\s+"), "_")
            if (cleanName !in targetNames) {
                targetNames.add(cleanName)
            }
            selectedIndex = targetNames.indexOf(cleanName)
            addTargetInput.setText("")
            setAddTargetInputVisible(false)
            lastStatusMessage = "Ready to capture '$cleanName'"
            setArmed(true)
            updateUi()
        }

        hud.findViewById<View>(R.id.btnCalDone).setOnClickListener {
            dismiss()
        }

        val hParams = WindowManager.LayoutParams(
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.CENTER_HORIZONTAL
            x = 0
            y = (context.resources.displayMetrics.density * 48f).roundToInt()
        }

        val dragHeader = hud.findViewById<View>(R.id.calDragHeader)
        attachHudDragListener(dragHeader, hud, hParams)

        windowManager.addView(hud, hParams)
        hudView = hud
        hudParams = hParams

        updateUi()
    }

    fun dismiss() {
        if (!isShowing) return
        isShowing = false

        hudView?.let { view ->
            runCatching { windowManager.removeView(view) }
        }
        captureView?.let { view ->
            runCatching { windowManager.removeView(view) }
        }
        hudView = null
        hudParams = null
        captureView = null
        captureParams = null

        onClosed()
    }

    private fun handleCapturedPoint(x: Int, y: Int) {
        val name = currentTargetName() ?: return
        val point = TargetPoint(x, y)
        repository.updateTarget(name, point)
        refreshTargetList()

        val savedIdx = targetNames.indexOf(name).coerceAtLeast(0)
        val hasNext = savedIdx < targetNames.lastIndex
        selectedIndex = if (hasNext) savedIdx + 1 else savedIdx

        lastStatusMessage = if (hasNext) {
            "Saved $name ($x, $y) -> next: ${currentTargetName()}"
        } else {
            "Saved $name ($x, $y) to macros.json"
        }

        captureView?.updateState(
            targets = repository.currentConfig.targets,
            activeTarget = currentTargetName().orEmpty(),
            isArmed = isArmed,
            lastCaptured = point
        )
        updateUi()
    }

    private fun setArmed(armed: Boolean) {
        isArmed = armed
        val capture = captureView ?: return
        val params = captureParams ?: return

        if (armed) {
            params.flags = WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
                WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS
            lastStatusMessage = "ARMED: tap '${currentTargetName()}' on screen"
        } else {
            params.flags = WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
                WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS
            lastStatusMessage = "Passthrough: navigate app, then tap ARM CAPTURE"
        }
        runCatching { windowManager.updateViewLayout(capture, params) }
        updateUi()
    }

    private fun setAddTargetInputVisible(visible: Boolean) {
        addTargetRow.visibility = if (visible) View.VISIBLE else View.GONE
        val hud = hudView ?: return
        val params = hudParams ?: return

        params.flags = if (visible) {
            WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN
        } else {
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN
        }
        runCatching { windowManager.updateViewLayout(hud, params) }
        if (visible) {
            addTargetInput.requestFocus()
        }
    }

    private fun refreshTargetList() {
        val config = repository.currentConfig
        val ordered = LinkedHashSet<String>()
        ordered.addAll(config.targets.keys)
        for (macro in config.macros) {
            for (step in macro.steps) {
                if (step.x == null || step.y == null) {
                    ordered.add(step.target)
                }
            }
        }
        for (existing in targetNames) {
            ordered.add(existing)
        }
        if (ordered.isEmpty()) {
            ordered.add("target_1")
        }
        targetNames = ordered.toMutableList()
        if (selectedIndex >= targetNames.size) {
            selectedIndex = 0
        }
    }

    private fun currentTargetName(): String? = targetNames.getOrNull(selectedIndex)

    private fun updateUi() {
        val name = currentTargetName().orEmpty()
        val config = repository.currentConfig
        val existingPoint = config.targets[name]

        targetNameText.text = "$name (${selectedIndex + 1}/${targetNames.size})"
        targetCoordsText.text = if (existingPoint != null) {
            "Saved: (${existingPoint.x}, ${existingPoint.y})"
        } else {
            "Saved: unset"
        }
        statusText.text = lastStatusMessage

        if (isArmed) {
            armToggleButton.text = context.getString(R.string.cal_btn_passthrough)
            armToggleButton.setBackgroundResource(R.drawable.bg_cal_armed)
        } else {
            armToggleButton.text = context.getString(R.string.cal_btn_arm)
            armToggleButton.setBackgroundResource(R.drawable.bg_cal_passthrough)
        }

        captureView?.updateState(
            targets = config.targets,
            activeTarget = name,
            isArmed = isArmed
        )
    }

    @SuppressLint("ClickableViewAccessibility")
    private fun attachHudDragListener(
        handle: View,
        hud: View,
        params: WindowManager.LayoutParams
    ) {
        var initialX = 0
        var initialY = 0
        var touchX = 0f
        var touchY = 0f

        handle.setOnTouchListener { _, event ->
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    initialX = params.x
                    initialY = params.y
                    touchX = event.rawX
                    touchY = event.rawY
                    true
                }
                MotionEvent.ACTION_MOVE -> {
                    val bounds = windowManager.currentWindowMetrics.bounds
                    val dx = (event.rawX - touchX).roundToInt()
                    val dy = (event.rawY - touchY).roundToInt()
                    val maxX = (bounds.width() / 2).coerceAtLeast(100)
                    params.x = (initialX + dx).coerceIn(-maxX, maxX)
                    params.y = (initialY + dy).coerceIn(0, (bounds.height() - hud.height).coerceAtLeast(0))
                    runCatching { windowManager.updateViewLayout(hud, params) }
                    true
                }
                else -> false
            }
        }
    }
}
