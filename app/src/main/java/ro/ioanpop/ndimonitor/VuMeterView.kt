package ro.ioanpop.ndimonitor

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.util.AttributeSet
import android.view.View
import kotlin.math.log10
import kotlin.math.max

/** Two horizontal peak meters (L/R), -60..0 dBFS, with decay. */
class VuMeterView @JvmOverloads constructor(ctx: Context, attrs: AttributeSet? = null) : View(ctx, attrs) {
    private var l = 0f
    private var r = 0f
    private val bg = Paint().apply { color = Color.argb(90, 255, 255, 255) }
    private val green = Paint().apply { color = Color.rgb(46, 204, 113) }
    private val yellow = Paint().apply { color = Color.rgb(241, 196, 15) }
    private val red = Paint().apply { color = Color.rgb(231, 76, 60) }

    private fun toNorm(peak: Float): Float {
        if (peak <= 0.000001f) return 0f
        val db = 20f * log10(peak)
        return ((db + 60f) / 60f).coerceIn(0f, 1f)
    }

    fun setLevels(peakL: Float, peakR: Float) {
        l = max(toNorm(peakL), l * 0.85f)
        r = max(toNorm(peakR), r * 0.85f)
        invalidate()
    }

    override fun onDraw(canvas: Canvas) {
        val gap = height * 0.2f
        val bh = (height - gap) / 2f
        drawBar(canvas, 0f, bh, l)
        drawBar(canvas, bh + gap, bh, r)
    }

    private fun drawBar(c: Canvas, top: Float, h: Float, v: Float) {
        val w = width.toFloat()
        c.drawRect(0f, top, w, top + h, bg)
        val x = w * v
        val g = w * (42f / 60f)   // -18 dBFS
        val y = w * (54f / 60f)   // -6 dBFS
        c.drawRect(0f, top, minOf(x, g), top + h, green)
        if (x > g) c.drawRect(g, top, minOf(x, y), top + h, yellow)
        if (x > y) c.drawRect(y, top, x, top + h, red)
    }
}
