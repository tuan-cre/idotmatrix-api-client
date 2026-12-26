package com.tuancr.idotmatrix

import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.provider.Settings
import android.view.View
import kotlin.random.Random

/**
 * Lightweight drifting pixel snow overlay (non-interactive). A fixed small
 * set of flakes is redrawn on a timer; nothing runs when snow is disabled or
 * when the system animator scale is off (reduced motion).
 */
class SnowOverlayView(ctx: Context) : View(ctx) {

    var snowEnabled: Boolean = false
        set(value) {
            field = value
            visibility = if (value && reducedMotionOff()) VISIBLE else GONE
            if (field && isAttachedToWindow && windowVisibility == VISIBLE) startFalling() else stopFalling()
        }

    private val paint = Paint().apply {
        isAntiAlias = false
        color = PixelTheme.SNOW
        alpha = 150
    }

    private data class Flake(var x: Float, var y: Float, val size: Float, val speed: Float, val drift: Float)

    private val flakes: List<Flake> = List(18) { i ->
        val r = Random(4000 + i * 37)
        Flake(
            x = r.nextFloat(),
            y = r.nextFloat(),
            size = 2f + r.nextInt(3),
            speed = 0.00035f + r.nextFloat() * 0.0007f,
            drift = (r.nextFloat() - 0.5f) * 0.00018f,
        )
    }

    private var lastFrameMs = 0L

    private val ticker = object : Runnable {
        override fun run() {
            if (!snowEnabled || !isAttachedToWindow || windowVisibility != VISIBLE) return
            val now = System.currentTimeMillis()
            val dt = (now - lastFrameMs).coerceIn(0, 100).toFloat()
            lastFrameMs = now
            for (flake in flakes) {
                flake.y += flake.speed * dt * (height.coerceAtLeast(1))
                flake.x += flake.drift * dt * (width.coerceAtLeast(1))
                if (flake.y > 1.02f) {
                    flake.y = -0.02f
                    flake.x = Math.random().toFloat()
                }
                if (flake.x < -0.02f) flake.x = 1.02f
                if (flake.x > 1.02f) flake.x = -0.02f
            }
            invalidate()
            postDelayed(this, 120)
        }
    }

    init {
        isClickable = false
        isFocusable = false
        visibility = GONE
    }

    private fun reducedMotionOff(): Boolean {
        return try {
            Settings.Global.getFloat(context.contentResolver, Settings.Global.ANIMATOR_DURATION_SCALE, 1f) > 0f
        } catch (_: Exception) {
            true
        }
    }

    private fun startFalling() {
        lastFrameMs = System.currentTimeMillis()
        removeCallbacks(ticker)
        post(ticker)
    }

    private fun stopFalling() {
        removeCallbacks(ticker)
    }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        if (snowEnabled && windowVisibility == VISIBLE) startFalling()
    }

    override fun onDetachedFromWindow() {
        stopFalling()
        super.onDetachedFromWindow()
    }

    override fun onWindowVisibilityChanged(visibility: Int) {
        super.onWindowVisibilityChanged(visibility)
        if (visibility == VISIBLE && snowEnabled && reducedMotionOff()) startFalling() else stopFalling()
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        if (!snowEnabled || width <= 0 || height <= 0) return
        val density = resources.displayMetrics.density
        for (flake in flakes) {
            val px = flake.x * width
            val py = flake.y * height
            val sz = flake.size * density
            // square pixel flake, a few with an icy pixel below
            canvas.drawRect(px, py, px + sz, py + sz, paint)
            if (flake.size > 3f) {
                canvas.drawRect(px + sz / 2f, py + sz, px + sz / 2f + sz / 2f, py + sz * 1.6f, paint)
            }
        }
    }
}
