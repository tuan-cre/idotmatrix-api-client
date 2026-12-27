package com.tuancr.idotmatrix

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import android.view.View
import kotlin.math.sin

/**
 * Stock-style LED spectrum panel: rounded purple bezel, black screen and
 * crisp rainbow pixel columns driven by a loudness level and a ticking phase.
 */
class RhythmSpectrumView(context: Context) : View(context) {

    private val bezelPaint = Paint().apply { isAntiAlias = true; style = Paint.Style.FILL }
    private val borderPaint = Paint().apply {
        isAntiAlias = true; style = Paint.Style.STROKE
        color = Color.rgb(116, 74, 210)
    }
    private val screenPaint = Paint().apply { isAntiAlias = true; color = Color.BLACK }
    private val ledPaint = Paint().apply { isAntiAlias = false }

    private var level = 3
    private var phase = 0f
    private var variant = 0

    fun update(level: Int, phase: Float, variant: Int = 0) {
        this.level = level
        this.phase = phase
        this.variant = variant
        invalidate()
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val w = width
        val h = height
        if (w <= 0 || h <= 0) return
        val d = resources.displayMetrics.density
        val r = 12f * d
        bezelPaint.color = Color.rgb(22, 16, 46)
        canvas.drawRoundRect(RectF(0f, 0f, w.toFloat(), h.toFloat()), r, r, bezelPaint)
        borderPaint.strokeWidth = 3f * d
        canvas.drawRoundRect(
            RectF(1.5f * d, 1.5f * d, w - 1.5f * d, h - 1.5f * d), r, r, borderPaint,
        )
        val pad = 10f * d
        val left = pad
        val top = pad
        val right = w - pad
        val bottom = h - pad
        if (right <= left || bottom <= top) return
        canvas.drawRect(left, top, right, bottom, screenPaint)

        val cols = 16
        val rows = 24
        val cellW = (right - left) / cols
        val cellH = (bottom - top) / rows
        val dot = minOf(cellW, cellH) * 0.78f
        for (x in 0 until cols) {
            // symmetric arch, like the stock spectrum
            val arch = 1f - kotlin.math.abs(x - (cols - 1) / 2f) / ((cols - 1) / 2f)
            val wave = (sin(phase + x * 0.55f + variant * 1.7f) * 0.22f + 0.78f)
            val bar = (3 + (level * 2.4f + 3f) * arch * wave).toInt().coerceIn(1, rows)
            for (y in 0 until bar) {
                val rowFromBottom = bar - 1 - y
                val hue = (x * 22 + rowFromBottom * 10 + variant * 60) % 360
                ledPaint.color = Color.HSVToColor(floatArrayOf(hue.toFloat(), 0.95f, 1f))
                val cx = left + x * cellW + (cellW - dot) / 2f
                val cy = bottom - (rowFromBottom + 1) * cellH + (cellH - dot) / 2f
                canvas.drawRect(cx, cy, cx + dot, cy + dot, ledPaint)
            }
        }
    }
}
