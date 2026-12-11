package dev.veradesk.host

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.RectF
import android.util.AttributeSet
import android.view.MotionEvent
import android.view.View
import kotlin.math.abs
import kotlin.math.hypot

/**
 * Draws the remote screen letter-boxed and maps gestures back to the remote
 * device's native pixel coordinate space.
 */
class RemoteScreenView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null
) : View(context, attrs) {

    interface Listener {
        fun onTap(x: Int, y: Int)
        fun onSwipe(x1: Int, y1: Int, x2: Int, y2: Int, durationMs: Int)
    }

    var listener: Listener? = null

    private val paint = Paint(Paint.FILTER_BITMAP_FLAG or Paint.ANTI_ALIAS_FLAG)
    private val destination = RectF()
    private var bitmap: Bitmap? = null
    private var deviceWidth = 0
    private var deviceHeight = 0
    private var downX = 0f
    private var downY = 0f
    private var downTime = 0L

    fun setFrame(image: Bitmap, width: Int, height: Int) {
        bitmap = image
        deviceWidth = width
        deviceHeight = height
        invalidate()
    }

    fun clear() {
        bitmap = null
        invalidate()
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        canvas.drawColor(0xFF000000.toInt())
        val image = bitmap ?: return
        val scale = minOf(width.toFloat() / image.width, height.toFloat() / image.height)
        val drawWidth = image.width * scale
        val drawHeight = image.height * scale
        val left = (width - drawWidth) / 2f
        val top = (height - drawHeight) / 2f
        destination.set(left, top, left + drawWidth, top + drawHeight)
        canvas.drawBitmap(image, null, destination, paint)
    }

    @SuppressLint("ClickableViewAccessibility")
    override fun onTouchEvent(event: MotionEvent): Boolean {
        if (bitmap == null || deviceWidth <= 0 || deviceHeight <= 0) return false
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                downX = event.x
                downY = event.y
                downTime = event.eventTime
                return true
            }
            MotionEvent.ACTION_UP -> {
                val start = toDevice(downX, downY) ?: return true
                val end = toDevice(event.x, event.y) ?: return true
                val distance = hypot(event.x - downX, event.y - downY)
                val duration = (event.eventTime - downTime).toInt().coerceIn(0, 3000)
                if (distance < dp(14f)) {
                    listener?.onTap(start.first, start.second)
                } else {
                    listener?.onSwipe(start.first, start.second, end.first, end.second, duration)
                }
                return true
            }
        }
        return true
    }

    private fun toDevice(x: Float, y: Float): Pair<Int, Int>? {
        if (destination.width() <= 0f || destination.height() <= 0f) return null
        if (x < destination.left || x > destination.right || y < destination.top || y > destination.bottom) {
            return null
        }
        val nx = (x - destination.left) / destination.width()
        val ny = (y - destination.top) / destination.height()
        return Pair(
            (nx * deviceWidth).toInt().coerceIn(0, deviceWidth - 1),
            (ny * deviceHeight).toInt().coerceIn(0, deviceHeight - 1)
        )
    }

    private fun dp(value: Float): Float = value * resources.displayMetrics.density

    @Suppress("unused")
    private fun distance(a: Float, b: Float): Float = abs(a - b)
}
