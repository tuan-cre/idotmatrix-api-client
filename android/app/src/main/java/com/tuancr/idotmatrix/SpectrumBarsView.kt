package com.tuancr.idotmatrix

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import android.view.View

/**
 * Live 16-band spectrum preview for the Rhythm tab: rounded recessed frame
 * with rainbow bars rising from the bottom, mirroring what is sent to the panel.
 */
class SpectrumBarsView(context: Context) : View(context) {

    private val framePaint = Paint().apply { isAntiAlias = true }
    private val screenPaint = Paint().apply { isAntiAlias = true; color = Color.rgb(8, 14, 26) }
    private val barPaint = Paint().apply { isAntiAlias = true }
    private val levels = IntArray(16)

    fun update(newLevels: IntArray) {
        if (newLevels.size == 16) {
            for (i in 0 until 16) levels[i] = newLevels[i].coerceIn(0, 12)
        }
        invalidate()
    }

    fun clear() {
        java.util.Arrays.fill(levels, 0)
        invalidate()
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val w = width
        val h = height
        if (w <= 0 || h <= 0) return
        val d = resources.displayMetrics.density
        val r = 10f * d
        framePaint.color = Color.rgb(22, 37, 62)
        canvas.drawRoundRect(RectF(0f, 0f, w.toFloat(), h.toFloat()), r, r, framePaint)
        val pad = 4f * d
        val inner = RectF(pad, pad, w - pad, h - pad)
        canvas.drawRoundRect(inner, r * 0.7f, r * 0.7f, screenPaint)

        val cols = 16
        val rows = 12
        val cellW = inner.width() / cols
        val cellH = inner.height() / rows
        val dotW = cellW * 0.62f
        val dotH = cellH * 0.62f
        for (x in 0 until cols) {
            val lit = levels[x]
            for (y in 0 until lit) {
                val hue = (x * 22 + y * 6) % 360
                barPaint.color = Color.HSVToColor(floatArrayOf(hue.toFloat(), 0.9f, 1f))
                val left = inner.left + x * cellW + (cellW - dotW) / 2f
                val bottom = inner.bottom - y * cellH - (cellH - dotH) / 2f
                canvas.drawRoundRect(RectF(left, bottom - dotH, left + dotW, bottom), 2f * d, 2f * d, barPaint)
            }
        }
    }
}
