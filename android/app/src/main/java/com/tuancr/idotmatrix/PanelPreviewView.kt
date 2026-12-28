package com.tuancr.idotmatrix

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Rect
import android.graphics.RectF
import android.view.View
import kotlin.math.min

/**
 * Clean device preview: a rounded navy screen with a crisp nearest-neighbour
 * LED matrix inside. Shows the last corrected bitmap when there is one,
 * otherwise a soft blue test pattern. Progress and connection status are drawn
 * as a rounded bar and a small LED dot.
 */
class PanelPreviewView(context: Context) : View(context) {

    private var bitmap: Bitmap? = null
    private var pattern: Bitmap? = null
    private var progress: Float = -1f
    private var connected: Boolean = false

    private val paint = Paint().apply { isFilterBitmap = false; isAntiAlias = false }
    private val smooth = Paint().apply { isAntiAlias = true }
    private val framePaint = Paint().apply { isAntiAlias = true; style = Paint.Style.FILL }
    private val strokePaint = Paint().apply { isAntiAlias = true; style = Paint.Style.STROKE }

    private var frames: List<Pair<Bitmap, Int>> = emptyList()
    private var frameIndex = 0
    private var playing = false

    private val nextFrame = object : Runnable {
        override fun run() {
            if (!playing || frames.size < 2) return
            frameIndex = (frameIndex + 1) % frames.size
            bitmap = frames[frameIndex].first
            invalidate()
            postDelayed(this, frames[frameIndex].second.coerceIn(20, 10000).toLong())
        }
    }

    fun setBitmap(newBitmap: Bitmap?) = setFrames(listOfNotNull(newBitmap?.let { it to 0 }))

    /** Shows a picture (one frame) or plays an animation (bitmap and delay in ms for each frame). */
    fun setFrames(newFrames: List<Pair<Bitmap, Int>>) {
        frames = newFrames
        frameIndex = 0
        bitmap = newFrames.firstOrNull()?.first
        invalidate()
        restart()
    }

    /** Only animates while it can be seen: hidden screens stay in memory. */
    override fun onVisibilityAggregated(isVisible: Boolean) {
        super.onVisibilityAggregated(isVisible)
        playing = isVisible
        restart()
    }

    private fun restart() {
        removeCallbacks(nextFrame)
        if (playing && frames.size > 1) postDelayed(nextFrame, frames[frameIndex].second.coerceIn(20, 10000).toLong())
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
        val d = resources.displayMetrics.density

        val side = min(w, h).toFloat()
        val frameLeft = (w - side) / 2f
        val frameTop = (h - side) / 2f
        val frame = RectF(frameLeft, frameTop, frameLeft + side, frameTop + side)
        val radius = 20f * d

        // device bezel
        framePaint.color = Color.rgb(22, 37, 62)
        canvas.drawRoundRect(frame, radius, radius, framePaint)
        strokePaint.strokeWidth = 1.5f * d
        strokePaint.color = Color.argb(80, 255, 255, 255)
        val inset = strokePaint.strokeWidth / 2f
        canvas.drawRoundRect(
            RectF(frame.left + inset, frame.top + inset, frame.right - inset, frame.bottom - inset),
            radius, radius, strokePaint,
        )

        val pad = 14f * d
        val inner = RectF(frame.left + pad, frame.top + pad, frame.right - pad, frame.bottom - pad)
        val innerRadius = 12f * d
        framePaint.color = Color.rgb(8, 14, 26)
        canvas.drawRoundRect(inner, innerRadius, innerRadius, framePaint)
        val innerRect = Rect(inner.left.toInt(), inner.top.toInt(), inner.right.toInt(), inner.bottom.toInt())
        if (innerRect.width() <= 0 || innerRect.height() <= 0) return

        val source = bitmap ?: patternBitmap()
        val dst = if (bitmap == null) {
            Rect(innerRect)
        } else {
            val scale = min(innerRect.width().toFloat() / source.width, innerRect.height().toFloat() / source.height)
            val dw = (source.width * scale).toInt().coerceAtLeast(1)
            val dh = (source.height * scale).toInt().coerceAtLeast(1)
            val left = innerRect.left + (innerRect.width() - dw) / 2
            val top = innerRect.top + (innerRect.height() - dh) / 2
            Rect(left, top, left + dw, top + dh)
        }
        if (bitmap == null) paint.alpha = 200 else paint.alpha = 255
        canvas.drawBitmap(source, null, dst, paint)
        paint.alpha = 255

        // upload progress bar along the bottom of the screen
        if (progress >= 0f) {
            val barH = 8f * d
            val padSide = 18f * d
            val barTop = inner.bottom - barH - 12f * d
            val barLeft = inner.left + padSide
            val barRight = inner.right - padSide
            smooth.color = Color.argb(120, 255, 255, 255)
            canvas.drawRoundRect(barLeft, barTop, barRight, barTop + barH, barH / 2f, barH / 2f, smooth)
            val fillW = (barRight - barLeft) * progress.coerceIn(0f, 1f)
            if (fillW > 0f) {
                smooth.color = PixelTheme.GREEN_XP
                canvas.drawRoundRect(barLeft, barTop, barLeft + fillW, barTop + barH, barH / 2f, barH / 2f, smooth)
            }
        }

        // connection LED in the top-right corner of the screen
        val ledR = 4f * d
        val ledX = inner.right - ledR - 12f * d
        val ledY = inner.top + ledR + 12f * d
        smooth.color = if (connected) PixelTheme.ACCENT else Color.argb(90, 140, 165, 200)
        canvas.drawCircle(ledX, ledY, ledR, smooth)
        if (connected) {
            canvas.drawCircle(ledX - ledR * 0.3f, ledY - ledR * 0.3f, ledR * 0.32f, Paint().apply {
                isAntiAlias = true
                color = Color.argb(190, 255, 255, 255)
            })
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
                val glow = (kotlin.math.sin(u * 5.2f + v * 3.1f) * 0.18f + 0.5f).coerceIn(0f, 1f)
                val r = (32 + 70 * glow).toInt()
                val g = (92 + 110 * glow).toInt()
                val b = (168 + 70 * glow).toInt()
                val edge = if (x == 0 || y == 0 || x == cells - 1 || y == cells - 1) 0.55f else 1f
                bmp.setPixel(x, y, Color.rgb((r * edge).toInt(), (g * edge).toInt(), (b * edge).toInt()))
            }
        }
        pattern = bmp
        return bmp
    }
}
