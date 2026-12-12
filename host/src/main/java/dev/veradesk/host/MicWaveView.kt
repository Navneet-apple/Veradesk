package dev.veradesk.host

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import android.os.SystemClock
import android.util.AttributeSet
import android.view.View
import kotlin.math.min
import kotlin.math.sqrt

/**
 * Mirrored live waveform driven by 16-bit PCM microphone frames. Bars decay
 * smoothly when audio stops so the view never looks frozen.
 */
class MicWaveView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null
) : View(context, attrs) {

    private val levels = FloatArray(BAR_COUNT)
    private var writeIndex = 0
    private var lastPushAt = 0L

    private val barPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = context.getColor(R.color.vd_primary)
    }
    private val glowPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = context.getColor(R.color.vd_accent)
        style = Paint.Style.STROKE
        strokeWidth = 2f * resources.displayMetrics.density
    }
    private val backgroundPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#0B0F16")
    }
    private val bar = RectF()

    fun pushPcm(pcm: ByteArray) {
        if (pcm.size < 2) return
        var sum = 0.0
        var count = 0
        var index = 0
        while (index + 1 < pcm.size) {
            val sample = ((pcm[index + 1].toInt() shl 8) or (pcm[index].toInt() and 0xFF)).toShort().toInt()
            sum += sample.toDouble() * sample
            count++
            index += 2
        }
        if (count == 0) return
        val rms = sqrt(sum / count)
        val normalized = (rms / 32768.0).toFloat().coerceIn(0f, 1f)
        val shaped = sqrt(normalized).coerceIn(0f, 1f)
        synchronized(levels) {
            levels[writeIndex] = maxOf(levels[writeIndex], shaped)
            writeIndex = (writeIndex + 1) % levels.size
        }
        lastPushAt = SystemClock.elapsedRealtime()
        postInvalidateOnAnimation()
    }

    fun reset() {
        synchronized(levels) { levels.fill(0f) }
        invalidate()
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        canvas.drawRect(0f, 0f, width.toFloat(), height.toFloat(), backgroundPaint)

        val centerX = width / 2f
        val centerY = height / 2f
        val radius = min(width, height) * 0.34f
        for (ring in 1..3) {
            glowPaint.alpha = 40 / ring
            canvas.drawCircle(centerX, centerY, radius * ring / 3f, glowPaint)
        }

        val idle = SystemClock.elapsedRealtime() - lastPushAt > DECAY_DELAY_MS
        if (idle) {
            var maximum = 0f
            synchronized(levels) {
                for (i in levels.indices) {
                    levels[i] *= 0.90f
                    if (levels[i] > maximum) maximum = levels[i]
                }
            }
            if (maximum > 0.01f) postInvalidateDelayed(45)
        }

        val slot = width.toFloat() / levels.size
        val barWidth = slot * 0.56f
        val corner = barWidth / 2f
        for (i in 0 until levels.size) {
            val level = synchronized(levels) { levels[(writeIndex + i) % levels.size] }
            val heightFactor = level * (height * 0.42f)
            val visible = heightFactor.coerceAtLeast(if (level > 0.02f) 3f else 0f)
            if (visible <= 0f) continue
            val x = i * slot + (slot - barWidth) / 2f
            val alpha = (90 + (165 * (i + 1) / levels.size)).coerceAtMost(255)
            barPaint.color = ((alpha shl 24) or (context.getColor(R.color.vd_primary) and 0x00FFFFFF))
            bar.set(x, centerY - visible, x + barWidth, centerY + visible)
            canvas.drawRoundRect(bar, corner, corner, barPaint)
        }
    }

    companion object {
        private const val BAR_COUNT = 48
        private const val DECAY_DELAY_MS = 120L
    }
}
