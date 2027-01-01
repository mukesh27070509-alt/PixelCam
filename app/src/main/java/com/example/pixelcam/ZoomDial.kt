package com.example.pixelcam

import android.content.Context
import android.graphics.*
import android.view.MotionEvent
import android.view.View
import kotlin.math.*

/** Transparent half-circle zoom wheel: drag along the arc to zoom. */
class ZoomDial(context: Context) : View(context) {
    var onZoom: (Float) -> Unit = {}
    private var ratio = 1f
    private var min = 1f
    private var max = 2f
    private var lastAngle = 0f
    private val dp = resources.displayMetrics.density
    private val spread = 1.6f // radians per natural-log unit of zoom
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        textAlign = Paint.Align.CENTER
        setShadowLayer(3 * dp, 0f, 0f, Color.BLACK) // stays readable on bright scenes
    }

    private val cx get() = width / 2f
    private val cy get() = height.toFloat()
    private val radius get() = min(width / 2f, height.toFloat()) - 8 * dp

    fun update(r: Float, lo: Float, hi: Float) { ratio = r; min = lo; max = hi; invalidate() }

    override fun onDraw(c: Canvas) {
        val r = radius
        paint.style = Paint.Style.STROKE
        paint.color = Color.argb(110, 255, 255, 255); paint.strokeWidth = dp
        c.drawArc(cx - r, cy - r, cx + r, cy + r, 180f, 180f, false, paint)
        var v = min
        while (v <= max + 0.001f) {
            val a = (-PI / 2).toFloat() + (ln(v) - ln(ratio)) * spread
            if (a >= -PI && a <= 0) {
                paint.color = Color.WHITE; paint.strokeWidth = 1.5f * dp
                c.drawLine(cx + cos(a) * r, cy + sin(a) * r,
                    cx + cos(a) * (r - 12 * dp), cy + sin(a) * (r - 12 * dp), paint)
            }
            v *= 1.06f
        }
        paint.color = Color.rgb(168, 199, 250); paint.strokeWidth = 3 * dp
        c.drawLine(cx, cy - r - 6 * dp, cx, cy - r + 20 * dp, paint)
        paint.style = Paint.Style.FILL; paint.textSize = 18 * dp
        c.drawText("%.1f×".format(ratio), cx, cy - r + 42 * dp, paint)
    }

    override fun onTouchEvent(e: MotionEvent): Boolean {
        val angle = atan2(e.y - cy, e.x - cx)
        if (e.actionMasked == MotionEvent.ACTION_DOWN) {
            // Only the arc takes touches, so tap-to-focus still works elsewhere
            if (hypot(e.x - cx, e.y - cy) !in (radius - 60 * dp)..(radius + 12 * dp)) return false
        } else if (e.actionMasked == MotionEvent.ACTION_MOVE) {
            ratio = exp(ln(ratio) - (angle - lastAngle) / spread).coerceIn(min, maxOf(min, max))
            onZoom(ratio)
            invalidate()
        }
        lastAngle = angle
        return true
    }
}
