package com.tuancr.idotmatrix

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.Shader
import android.view.View

/**
 * The home-screen "display on the wall" card, like the stock app's room hero: a purple
 * ambient gradient with the panel centred in a glowing rounded frame. Shows the last
 * corrected picture preview when there is one, otherwise a rainbow dot-matrix pattern.
 */
class PanelPreviewView(context: Context) : View(context) {

    private var bitmap: Bitmap? = null
    private val fillPaint = Paint().apply { isAntiAlias = true }
    private val borderPaint = Paint().apply {
        isAntiAlias = true
        style = Paint.Style.STROKE
        color = Color.rgb(124, 92, 255)
        strokeWidth = 3 * resources.displayMetrics.density
    }
    private val bitmapPaint = Paint().apply { isFilterBitmap = false }

    fun setBitmap(newBitmap: Bitmap?) {
        bitmap = newBitmap
        invalidate()
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val w = width.toFloat()
        val h = height.toFloat()
        if (w <= 0f || h <= 0f) return

        fillPaint.shader = LinearGradient(
            0f, 0f, 0f, h,
            Color.rgb(64, 32, 120), Color.rgb(14, 14, 40),
            Shader.TileMode.CLAMP,
        )
        canvas.drawRect(0f, 0f, w, h, fillPaint)
        fillPaint.shader = null

        val side = minOf(w, h) * 0.86f
        val left = (w - side) / 2f
        val top = (h - side) / 2f
        val panel = RectF(left, top, left + side, top + side)
        val radius = 10 * resources.displayMetrics.density

        fillPaint.color = Color.rgb(5, 5, 12)
        canvas.drawRoundRect(panel, radius, radius, fillPaint)

        val inset = 5 * resources.displayMetrics.density
        val inner = RectF(panel.left + inset, panel.top + inset, panel.right - inset, panel.bottom - inset)
        val source = bitmap
        if (source != null) {
            canvas.drawBitmap(source, null, inner, bitmapPaint)
        } else {
            drawPattern(canvas, inner)
        }
        canvas.drawRoundRect(panel, radius, radius, borderPaint)
    }

    private fun drawPattern(canvas: Canvas, area: RectF) {
        val cells = 32
        val cellW = area.width() / cells
        val cellH = area.height() / cells
        val paint = Paint().apply { isAntiAlias = true }
        for (y in 0 until cells) {
            for (x in 0 until cells) {
                val u = x / (cells - 1f)
                val v = y / (cells - 1f)
                val wave = kotlin.math.sin(u * 3.14159f * 2f + v * 4f) * 0.5f + 0.5f
                paint.color = Color.HSVToColor(floatArrayOf((u * 300f + v * 60f) % 360f, 0.85f, 0.25f + wave * 0.7f))
                canvas.drawRect(
                    area.left + x * cellW + 0.5f, area.top + y * cellH + 0.5f,
                    area.left + (x + 1) * cellW - 0.5f, area.top + (y + 1) * cellH - 0.5f,
                    paint,
                )
            }
        }
    }
}
