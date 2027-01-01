package com.example.pixelcam

import android.content.Context
import android.graphics.*
import android.view.MotionEvent
import android.view.View
import kotlin.math.abs

/** Focus ring with a brightness slider beside it. */
class FocusRing(context: Context) : View(context) {
    var onExposure: (Float) -> Unit = {}
    private var px = 0f
    private var py = 0f
    private var level = 0.5f
    private var locked = false
    private var lastY = 0f
    private val dp = resources.displayMetrics.density
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        textAlign = Paint.Align.CENTER; textSize = 12 * dp; color = Color.rgb(255, 214, 10)
        strokeWidth = 2 * dp; setShadowLayer(3 * dp, 0f, 0f, Color.BLACK)
    }
    private val hide = Runnable { if (!locked) visibility = GONE }
    private val sliderX get() = if (px > width - 90 * dp) px - 58 * dp else px + 58 * dp

    fun show(x: Float, y: Float, lock: Boolean, exposure: Float) {
        px = x; py = y; locked = lock; level = exposure; visibility = VISIBLE
        removeCallbacks(hide); postDelayed(hide, 3500); invalidate()
    }

    override fun onDraw(c: Canvas) {
        paint.style = Paint.Style.STROKE
        c.drawCircle(px, py, 34 * dp, paint)
        c.drawLine(sliderX, py - 60 * dp, sliderX, py + 60 * dp, paint)
        paint.style = Paint.Style.FILL
        c.drawCircle(sliderX, py + 60 * dp - level * 120 * dp, 8 * dp, paint)
        if (locked) c.drawText("AE/AF LOCK", px, py - 46 * dp, paint)
    }

    override fun onTouchEvent(e: MotionEvent): Boolean {
        if (e.actionMasked == MotionEvent.ACTION_DOWN &&
            (abs(e.x - sliderX) > 28 * dp || abs(e.y - py) > 80 * dp)) return false
        if (e.actionMasked == MotionEvent.ACTION_MOVE) {
            level = (level + (lastY - e.y) / (120 * dp)).coerceIn(0f, 1f)
            onExposure(level); invalidate()
        }
        lastY = e.y
        removeCallbacks(hide); postDelayed(hide, 3500)
        return true
    }
}
