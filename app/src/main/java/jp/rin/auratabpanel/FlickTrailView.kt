package jp.rin.auratabpanel

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.os.SystemClock
import android.view.View

// Faint blue trail that follows a flick gesture and fades away.
// Drawing only: it never takes touches.
class FlickTrailView(context: Context) : View(context) {
    private class Point(val x: Float, val y: Float, val time: Long)

    private val points = ArrayList<Point>()
    private var shown = false
    private val origin = IntArray(2)
    private val density = resources.displayMetrics.density
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.rgb(100, 181, 246)
        strokeCap = Paint.Cap.BUTT
    }

    fun start(x: Float, y: Float, time: Long) {
        clear()
        points.add(Point(x, y, time))
    }

    // Window coordinates. Points are kept even before the trail is shown, so it
    // starts from where the movement began.
    fun add(x: Float, y: Float, time: Long, gesture: Boolean) {
        points.removeAll { time - it.time > FADE_MS }
        points.add(Point(x, y, time))
        if (gesture) shown = true
        if (shown) invalidate()
    }

    fun clear() {
        points.clear()
        shown = false
        invalidate()
    }

    override fun onDraw(canvas: Canvas) {
        if (!shown) return
        val now = SystemClock.uptimeMillis()
        points.removeAll { now - it.time > FADE_MS }
        getLocationInWindow(origin)
        for (i in 1 until points.size) {
            val a = points[i - 1]
            val b = points[i]
            // Older parts are thinner and more transparent.
            val life = (1f - (now - b.time) / FADE_MS.toFloat()).coerceIn(0f, 1f)
            paint.alpha = (MAX_ALPHA * life).toInt()
            paint.strokeWidth = (2 + 5 * life) * density
            canvas.drawLine(
                a.x - origin[0], a.y - origin[1], b.x - origin[0], b.y - origin[1], paint
            )
        }
        if (points.size > 1) postInvalidateOnAnimation()
    }

    companion object {
        private const val FADE_MS = 300L
        private const val MAX_ALPHA = 120
    }
}
