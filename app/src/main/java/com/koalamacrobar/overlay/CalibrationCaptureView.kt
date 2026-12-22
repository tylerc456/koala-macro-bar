package com.koalamacrobar.overlay

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.DashPathEffect
import android.graphics.Paint
import android.view.MotionEvent
import android.view.View
import com.koalamacrobar.data.TargetPoint
import kotlin.math.roundToInt

/**
 * Fullscreen translucent overlay used in Calibration Mode to capture raw screen
 * pixel coordinates (matching AccessibilityService.dispatchGesture) and visualize
 * existing target markers + the latest tap crosshair.
 */
class CalibrationCaptureView(
    context: Context,
    private val onPointCaptured: (x: Int, y: Int) -> Unit
) : View(context) {

    private var savedTargets: Map<String, TargetPoint> = emptyMap()
    private var activeTargetName: String = ""
    private var lastCapturedPoint: TargetPoint? = null
    private var armed: Boolean = true

    private val screenLoc = IntArray(2)

    private val scrimPaint = Paint().apply {
        color = Color.argb(68, 10, 14, 24)
        style = Paint.Style.FILL
    }

    private val gridPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.argb(55, 255, 255, 255)
        strokeWidth = dp(1f)
        pathEffect = DashPathEffect(floatArrayOf(dp(6f), dp(6f)), 0f)
    }

    private val markerFillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.argb(180, 56, 189, 248)
        style = Paint.Style.FILL
    }

    private val activeMarkerStrokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.rgb(34, 211, 238)
        style = Paint.Style.STROKE
        strokeWidth = dp(2.5f)
    }

    private val inactiveMarkerStrokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.argb(190, 226, 232, 240)
        style = Paint.Style.STROKE
        strokeWidth = dp(1.5f)
    }

    private val crosshairPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.rgb(52, 211, 153)
        style = Paint.Style.STROKE
        strokeWidth = dp(2f)
    }

    private val labelBgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.argb(205, 15, 23, 42)
        style = Paint.Style.FILL
    }

    private val labelTextPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.WHITE
        textSize = dp(11f)
        isFakeBoldText = true
    }

    fun updateState(
        targets: Map<String, TargetPoint>,
        activeTarget: String,
        isArmed: Boolean,
        lastCaptured: TargetPoint? = lastCapturedPoint
    ) {
        savedTargets = targets
        activeTargetName = activeTarget
        armed = isArmed
        lastCapturedPoint = lastCaptured
        invalidate()
    }

    @SuppressLint("ClickableViewAccessibility")
    override fun onTouchEvent(event: MotionEvent): Boolean {
        if (!armed) return false
        return when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> true
            MotionEvent.ACTION_UP -> {
                val rawX = event.rawX.roundToInt()
                val rawY = event.rawY.roundToInt()
                lastCapturedPoint = TargetPoint(rawX, rawY)
                invalidate()
                onPointCaptured(rawX, rawY)
                true
            }
            else -> true
        }
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        getLocationOnScreen(screenLoc)
        val offsetX = screenLoc[0].toFloat()
        val offsetY = screenLoc[1].toFloat()

        if (armed) {
            canvas.drawRect(0f, 0f, width.toFloat(), height.toFloat(), scrimPaint)
        }

        // Draw saved target markers so the user can see existing coordinates on screen.
        val markerRadius = dp(9f)
        val padH = dp(6f)
        val padV = dp(3f)

        for ((name, point) in savedTargets) {
            val cx = point.x - offsetX
            val cy = point.y - offsetY
            val isSelected = name == activeTargetName

            if (isSelected) {
                canvas.drawLine(0f, cy, width.toFloat(), cy, gridPaint)
                canvas.drawLine(cx, 0f, cx, height.toFloat(), gridPaint)
                canvas.drawCircle(cx, cy, markerRadius * 1.4f, activeMarkerStrokePaint)
            } else {
                canvas.drawCircle(cx, cy, markerRadius, inactiveMarkerStrokePaint)
            }

            canvas.drawCircle(cx, cy, dp(3.5f), markerFillPaint)

            val text = "$name (${point.x},${point.y})"
            val textWidth = labelTextPaint.measureText(text)
            val fm = labelTextPaint.fontMetrics
            val textHeight = fm.descent - fm.ascent

            val boxLeft = (cx + dp(12f)).coerceAtMost(width - textWidth - padH * 2 - dp(8f))
                .coerceAtLeast(dp(8f))
            val boxTop = (cy - textHeight / 2f - padV).coerceAtLeast(dp(8f))
            val boxRight = boxLeft + textWidth + padH * 2
            val boxBottom = boxTop + textHeight + padV * 2

            canvas.drawRoundRect(
                boxLeft,
                boxTop,
                boxRight,
                boxBottom,
                dp(6f),
                dp(6f),
                labelBgPaint
            )
            canvas.drawText(text, boxLeft + padH, boxBottom - padV - fm.descent, labelTextPaint)
        }

        // Highlight the most recently captured tap.
        lastCapturedPoint?.let { pt ->
            val cx = pt.x - offsetX
            val cy = pt.y - offsetY
            val arm = dp(18f)
            canvas.drawLine(cx - arm, cy, cx + arm, cy, crosshairPaint)
            canvas.drawLine(cx, cy - arm, cx, cy + arm, crosshairPaint)
            canvas.drawCircle(cx, cy, dp(12f), crosshairPaint)
        }
    }

    private fun dp(value: Float): Float = value * resources.displayMetrics.density
}
