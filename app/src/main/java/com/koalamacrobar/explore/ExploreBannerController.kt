package com.koalamacrobar.explore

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
 * Displays the persistent Explore Mode status banner at the top of the screen:
 * "Exploring - step N - tap STOP to end", with an instant STOP button and
 * FLAG_KEEP_SCREEN_ON so the display remains awake during overnight sessions.
 */
class ExploreBannerController(
    private val context: Context,
    private val windowManager: WindowManager,
    private val onStopRequested: () -> Unit
) {

    private var bannerView: View? = null
    private var layoutParams: WindowManager.LayoutParams? = null
    private var titleView: TextView? = null
    private var subtitleView: TextView? = null

    val isShowing: Boolean
        get() = bannerView != null

    @SuppressLint("InflateParams", "ClickableViewAccessibility")
    fun show(step: Int = 0, subtitle: String = "Starting Explore session...") {
        if (bannerView != null) {
            update(step, subtitle)
            return
        }

        val view = LayoutInflater.from(context).inflate(R.layout.overlay_explore_banner, null)
        titleView = view.findViewById(R.id.tvExploreBannerTitle)
        subtitleView = view.findViewById(R.id.tvExploreBannerSubtitle)

        view.findViewById<Button>(R.id.btnExploreBannerStop).setOnClickListener {
            onStopRequested()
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
            y = (36f * density).roundToInt()
        }

        val dragArea = view.findViewById<View>(R.id.exploreBannerDragArea)
        attachDragListener(dragArea, view, params)

        runCatching {
            windowManager.addView(view, params)
            bannerView = view
            layoutParams = params
            update(step, subtitle)
        }
    }

    fun update(step: Int, subtitle: String?) {
        titleView?.text = context.getString(R.string.explore_banner_format, step)
        val cleanSubtitle = subtitle?.takeIf { it.isNotBlank() }
        if (cleanSubtitle != null) {
            subtitleView?.visibility = View.VISIBLE
            subtitleView?.text = cleanSubtitle
        } else {
            subtitleView?.visibility = View.GONE
        }
    }

    fun dismiss() {
        bannerView?.let { view ->
            runCatching { windowManager.removeView(view) }
        }
        bannerView = null
        layoutParams = null
        titleView = null
        subtitleView = null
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
