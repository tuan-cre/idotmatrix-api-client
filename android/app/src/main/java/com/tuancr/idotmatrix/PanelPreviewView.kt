package com.tuancr.idotmatrix

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Rect
import android.view.View
import kotlin.math.min

/**
 * The framed LED preview ("item frame"): a snow-topped stone frame around a
 * crisp nearest-neighbour matrix. Shows the last corrected bitmap when there
 * is one, otherwise a dim rainbow test pattern. An XP-style progress strip
 * can be drawn across the bottom while an upload runs.
 */
class PanelPreviewView(context: Context) : View(context) {

    private var bitmap: Bitmap? = null
    private var pattern: Bitmap? = null
    private var progress: Float = -1f
    private var connected: Boolean = false

    private val paint = Paint().apply { isFilterBitmap = false; isAntiAlias = false }
    private val fillPaint = Paint().apply { isAntiAlias = false }
    private val frameDrawable = PixelBevelDrawable(PixelTheme.PANEL_DARK, snow = true, snowSeed = 77)

    fun setBitmap(newBitmap: Bitmap?) {
        bitmap = newBitmap
        invalidate()
    }

    /** 0..1 while uploading, -1 to hide. */
    fun setProgress(fraction: Float) {
        progress = fraction
        invalidate()
    }

    fun setConnected(value: Boolean) {
        connected = value
        invalidate()
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val w = width
        val h = height
        if (w <= 0 || h <= 0) return

        // Always draw the panel as a centered square (the displays have square pixel
        // matrices; 24x48 is the only exception and still fits inside this frame).
        val side = min(w, h)
        val frameLeft = (w - side) / 2
        val frameTop = (h - side) / 2
        frameDrawable.bounds = Rect(frameLeft, frameTop, frameLeft + side, frameTop + side)
        frameDrawable.draw(canvas)

        val unit = PixelTheme.dp(context, 2).coerceAtLeast(2)
        val inset = unit * 3
        val inner = Rect(
            frameLeft + inset, frameTop + inset,
            frameLeft + side - inset, frameTop + side - inset,
        )
        if (inner.width() <= 0 || inner.height() <= 0) return

        // black matrix well
        fillPaint.color = Color.BLACK
        canvas.drawRect(inner, fillPaint)

        val source = bitmap ?: patternBitmap()
        // Real bitmaps keep their aspect (fit); the decorative test pattern fills the well.
        val dst = if (bitmap == null) {
            Rect(inner)
        } else {
            val scale = min(inner.width().toFloat() / source.width, inner.height().toFloat() / source.height)
            val dw = (source.width * scale).toInt().coerceAtLeast(1)
            val dh = (source.height * scale).toInt().coerceAtLeast(1)
            val left = inner.left + (inner.width() - dw) / 2
            val top = inner.top + (inner.height() - dh) / 2
            Rect(left, top, left + dw, top + dh)
        }
        if (bitmap == null) paint.alpha = 210 else paint.alpha = 255
        canvas.drawBitmap(source, null, dst, paint)
        paint.alpha = 255

        // upload progress strip across the bottom of the frame
        if (progress >= 0f) {
            val barH = (unit * 2).coerceAtLeast(4)
            val barTop = frameTop + side - inset - barH
            fillPaint.color = PixelTheme.OUTLINE
            canvas.drawRect(
                inner.left.toFloat(), barTop.toFloat(),
                inner.right.toFloat(), (barTop + barH).toFloat(), fillPaint,
            )
            fillPaint.color = PixelTheme.GREEN_XP
            val fillW = (inner.width() * progress.coerceIn(0f, 1f)).toInt()
            if (fillW > 0) {
                canvas.drawRect(
                    inner.left.toFloat(), barTop.toFloat(),
                    (inner.left + fillW).toFloat(), (barTop + barH).toFloat(), fillPaint,
                )
            }
        }

        // connection LED in the top-right corner of the frame
        val ledSize = unit * 2
        val ledX = inner.right - ledSize - unit
        val ledY = inner.top + unit
        fillPaint.color = if (connected) PixelTheme.GREEN_XP else PixelTheme.SLOT
        canvas.drawRect(ledX.toFloat(), ledY.toFloat(), (ledX + ledSize).toFloat(), (ledY + ledSize).toFloat(), fillPaint)
        if (connected) {
            fillPaint.color = PixelTheme.lighten(PixelTheme.GREEN_XP, 1.15f)
            canvas.drawRect(ledX.toFloat(), ledY.toFloat(), (ledX + ledSize).toFloat(), (ledY + (ledSize / 2)).toFloat(), fillPaint)
        }
    }

    private fun patternBitmap(): Bitmap {
        pattern?.let { return it }
        val cells = 32
        val bmp = Bitmap.createBitmap(cells, cells, Bitmap.Config.ARGB_8888)
        for (y in 0 until cells) {
            for (x in 0 until cells) {
                val u = x / (cells - 1f)
                val v = y / (cells - 1f)
                val wave = kotlin.math.sin(u * 3.14159f * 2f + v * 4f) * 0.5f + 0.5f
                bmp.setPixel(
                    x, y,
                    Color.HSVToColor(floatArrayOf((u * 300f + v * 60f) % 360f, 0.85f, 0.22f + wave * 0.62f)),
                )
            }
        }
        pattern = bmp
        return bmp
    }
}
