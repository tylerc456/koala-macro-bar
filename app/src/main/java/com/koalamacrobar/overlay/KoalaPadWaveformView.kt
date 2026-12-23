package com.koalamacrobar.overlay

import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.RectF
import android.util.AttributeSet
import android.view.View
import kotlin.math.PI
import kotlin.math.sin

/**
 * Compact waveform view inside the floating Koala INSTRUCTIONS pad.
 * Mimics Koala Sampler's sample-pad waveform area in idle, live recording, working, ready,
 * and error states while keeping CPU/battery usage minimal when idle or detached.
 */
class KoalaPadWaveformView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0
) : View(context, attrs, defStyleAttr) {

    enum class Mode {
        IDLE,
        SYNCING,
        RECORDING,
        WORKING,
        READY,
        ERROR
    }

    private val barPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
    }
    private val centerLinePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 1.5f
    }
    private val barRect = RectF()

    private var mode: Mode = Mode.IDLE
    private var animPhase: Float = 0f
    private var animScheduled: Boolean = false

    // Ring-like scrolling amplitude buffer for live recording mode.
    private val liveBars = FloatArray(BAR_COUNT) { 0.14f }

    private val animTick = object : Runnable {
        override fun run() {
            animScheduled = false
            if (!isAttachedToWindow || visibility != VISIBLE || !needsContinuousAnimation()) return
            animPhase = (animPhase + phaseStepForMode()) % (2f * PI.toFloat())
            invalidate()
            scheduleNextTick()
        }
    }

    fun setMode(newMode: Mode) {
        if (mode == newMode) return
        mode = newMode
        if (newMode == Mode.RECORDING) {
            liveBars.fill(0.14f)
        }
        invalidate()
        updateAnimationLoop()
    }

    /** Pushes a normalized microphone amplitude (`0f..1f`) into the scrolling recording waveform. */
    fun pushAmplitude(amplitude: Float) {
        val clamped = amplitude.coerceIn(0f, 1f)
        for (i in 0 until liveBars.size - 1) {
            liveBars[i] = liveBars[i + 1]
        }
        liveBars[liveBars.lastIndex] = (0.14f + clamped * 0.86f).coerceIn(0.14f, 1f)
        if (mode == Mode.RECORDING) {
            invalidate()
        }
    }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        updateAnimationLoop()
    }

    override fun onDetachedFromWindow() {
        stopAnimationLoop()
        super.onDetachedFromWindow()
    }

    override fun onVisibilityChanged(changedView: View, visibility: Int) {
        super.onVisibilityChanged(changedView, visibility)
        if (visibility == VISIBLE) {
            updateAnimationLoop()
        } else {
            stopAnimationLoop()
        }
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val w = width.toFloat()
        val h = height.toFloat()
        if (w <= 0f || h <= 0f) return

        val padX = w * 0.06f
        val usableW = (w - 2f * padX).coerceAtLeast(1f)
        val centerY = h * 0.5f
        val maxHalfH = (h * 0.44f).coerceAtLeast(2f)
        val slotW = usableW / BAR_COUNT
        val barW = (slotW * 0.58f).coerceAtLeast(2f)
        val corner = barW * 0.5f

        configureColors()

        // Subtle Koala-like center baseline
        canvas.drawLine(padX, centerY, w - padX, centerY, centerLinePaint)

        for (i in 0 until BAR_COUNT) {
            val frac = barFraction(i)
            val halfH = (maxHalfH * frac).coerceAtLeast(2f)
            val left = padX + i * slotW + (slotW - barW) * 0.5f
            barRect.set(left, centerY - halfH, left + barW, centerY + halfH)
            canvas.drawRoundRect(barRect, corner, corner, barPaint)
        }
    }

    private fun configureColors() {
        when (mode) {
            Mode.IDLE -> {
                barPaint.color = 0xAA3B2300.toInt()
                centerLinePaint.color = 0x443B2300.toInt()
            }
            Mode.SYNCING -> {
                barPaint.color = 0xFF7DD3FC.toInt()
                centerLinePaint.color = 0x4438BDF8.toInt()
            }
            Mode.RECORDING -> {
                barPaint.color = 0xFFFEE2E2.toInt()
                centerLinePaint.color = 0x66FCA5A5.toInt()
            }
            Mode.WORKING -> {
                barPaint.color = 0xFFC4B5FD.toInt()
                centerLinePaint.color = 0x44A78BFA.toInt()
            }
            Mode.READY -> {
                barPaint.color = 0xFFECFDF5.toInt()
                centerLinePaint.color = 0x66A7F3D0.toInt()
            }
            Mode.ERROR -> {
                barPaint.color = 0xFFFDBA74.toInt()
                centerLinePaint.color = 0x55FB923C.toInt()
            }
        }
    }

    private fun barFraction(index: Int): Float {
        return when (mode) {
            Mode.IDLE -> {
                val base = IDLE_WAVEFORM[index % IDLE_WAVEFORM.size]
                val breath = 0.92f + 0.08f * sin(animPhase + index * 0.35f)
                (base * breath).coerceIn(0.12f, 0.95f)
            }
            Mode.SYNCING -> {
                val wave = 0.5f + 0.5f * sin(animPhase * 1.6f - index * 0.55f)
                (0.20f + 0.72f * wave).coerceIn(0.16f, 0.95f)
            }
            Mode.RECORDING -> {
                liveBars[index]
            }
            Mode.WORKING -> {
                val wave1 = 0.5f + 0.5f * sin(animPhase - index * 0.45f)
                val wave2 = 0.5f + 0.5f * sin(animPhase * 0.6f + index * 0.8f)
                (0.18f + 0.52f * wave1 + 0.25f * wave2).coerceIn(0.15f, 0.95f)
            }
            Mode.READY -> {
                val base = READY_WAVEFORM[index % READY_WAVEFORM.size]
                val pulse = 0.82f + 0.18f * sin(animPhase * 1.4f + index * 0.3f)
                (base * pulse).coerceIn(0.22f, 1.0f)
            }
            Mode.ERROR -> {
                ERROR_WAVEFORM[index % ERROR_WAVEFORM.size]
            }
        }
    }

    private fun needsContinuousAnimation(): Boolean = when (mode) {
        Mode.IDLE, Mode.SYNCING, Mode.WORKING, Mode.READY -> true
        Mode.RECORDING, Mode.ERROR -> false
    }

    private fun phaseStepForMode(): Float = when (mode) {
        Mode.IDLE -> 0.14f
        Mode.SYNCING -> 0.34f
        Mode.WORKING -> 0.28f
        Mode.READY -> 0.30f
        else -> 0.2f
    }

    private fun tickIntervalMs(): Long = when (mode) {
        Mode.IDLE -> 140L // Very gentle, battery-sane subtle breathing pulse when idle
        Mode.SYNCING, Mode.WORKING, Mode.READY -> 65L
        else -> 120L
    }

    private fun updateAnimationLoop() {
        if (isAttachedToWindow && visibility == VISIBLE && needsContinuousAnimation()) {
            if (!animScheduled) {
                scheduleNextTick()
            }
        } else {
            stopAnimationLoop()
        }
    }

    private fun scheduleNextTick() {
        animScheduled = true
        postDelayed(animTick, tickIntervalMs())
    }

    private fun stopAnimationLoop() {
        removeCallbacks(animTick)
        animScheduled = false
    }

    companion object {
        private const val BAR_COUNT = 14

        // Koala-style sample waveform envelope for the idle INSTRUCTIONS pad.
        private val IDLE_WAVEFORM = floatArrayOf(
            0.22f, 0.45f, 0.72f, 0.54f, 0.86f, 0.64f, 0.40f,
            0.78f, 0.92f, 0.58f, 0.68f, 0.44f, 0.32f, 0.20f
        )

        private val READY_WAVEFORM = floatArrayOf(
            0.35f, 0.62f, 0.85f, 0.70f, 0.96f, 0.80f, 0.64f,
            0.90f, 1.00f, 0.76f, 0.84f, 0.60f, 0.46f, 0.32f
        )

        private val ERROR_WAVEFORM = floatArrayOf(
            0.20f, 0.20f, 0.55f, 0.20f, 0.20f, 0.85f, 0.85f,
            0.85f, 0.20f, 0.20f, 0.55f, 0.20f, 0.20f, 0.20f
        )
    }
}
