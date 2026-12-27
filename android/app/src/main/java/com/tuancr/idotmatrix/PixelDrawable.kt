package com.tuancr.idotmatrix

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.ColorFilter
import android.graphics.LinearGradient
import android.graphics.Outline
import android.graphics.Paint
import android.graphics.PixelFormat
import android.graphics.Rect
import android.graphics.RectF
import android.graphics.Shader
import android.graphics.drawable.ColorDrawable
import android.graphics.drawable.Drawable
import android.graphics.drawable.StateListDrawable
import android.content.res.Resources
import kotlin.math.min

/**
 * Rounded translucent glass chip/card/button drawable. The legacy parameters
 * (snow, snowSeed, recessed...) are kept for call-site compatibility but snow
 * and bevels are gone: everything is a clean rounded surface with a soft edge.
 */
class PixelBevelDrawable(
    private val fill: Int,
    @Suppress("UNUSED_PARAMETER") private val snow: Boolean = false,
    @Suppress("UNUSED_PARAMETER") private val snowSeed: Int = 1,
    private val recessed: Boolean = false,
    private val pressed: Boolean = false,
    private val selected: Boolean = false,
    private val disabled: Boolean = false,
    private val tooltip: Boolean = false,
    /** Buttons draw a light-blue hairline so they stand off the glass cards. */
    private val button: Boolean = false,
) : Drawable() {

    private val paint = Paint().apply { isAntiAlias = true }

    private fun radiusFor(b: Rect): Float {
        val d = Resources.getSystem().displayMetrics.density
        return min(22f * d, min(b.width(), b.height()) * 0.38f)
    }

    override fun draw(canvas: Canvas) {
        val b = bounds
        if (b.width() <= 0 || b.height() <= 0) return
        val r = radiusFor(b)
        val rect = RectF(b)

        if (tooltip) {
            paint.color = PixelTheme.TOOLTIP_FILL
            canvas.drawRoundRect(rect, r, r, paint)
            paint.style = Paint.Style.STROKE
            paint.strokeWidth = Resources.getSystem().displayMetrics.density
            paint.color = PixelTheme.TOOLTIP_BORDER
            canvas.drawRoundRect(rect, r, r, paint)
            paint.style = Paint.Style.FILL
            return
        }

        val light = PixelTheme.isLightFill(fill)
        var face = fill
        if (pressed) face = scaleRgb(fill, if (light) 0.90f else 0.84f)
        if (selected && light) face = PixelTheme.ACCENT_SOFT
        if (disabled) face = scaleRgb(fill, 0.70f).let { Color.argb(120, Color.red(it), Color.green(it), Color.blue(it)) }

        // soft white glass base
        paint.style = Paint.Style.FILL
        paint.color = face
        canvas.drawRoundRect(rect, r, r, paint)

        // hairline border / selection ring
        paint.style = Paint.Style.STROKE
        paint.strokeWidth = if (selected && !light) 1.8f * Resources.getSystem().displayMetrics.density else 1f * Resources.getSystem().displayMetrics.density
        val d = Resources.getSystem().displayMetrics.density
        paint.color = when {
            disabled -> Color.argb(45, 100, 135, 190)
            selected && light -> Color.argb(55, 45, 109, 211)
            selected -> Color.argb(200, 255, 255, 255)
            recessed -> Color.argb(48, 85, 125, 185)
            button && light -> Color.argb(125, 96, 140, 208)
            button -> Color.argb(90, 255, 255, 255)
            light -> Color.argb(130, 255, 255, 255)
            else -> Color.argb(70, 255, 255, 255)
        }
        val inset = paint.strokeWidth / 2f
        canvas.drawRoundRect(RectF(b.left + inset, b.top + inset, b.right - inset, b.bottom - inset), r, r, paint)
        paint.style = Paint.Style.FILL
        paint.strokeWidth = d
    }

    private fun scaleRgb(color: Int, factor: Float): Int = Color.argb(
        Color.alpha(color),
        (Color.red(color) * factor).toInt().coerceIn(0, 255),
        (Color.green(color) * factor).toInt().coerceIn(0, 255),
        (Color.blue(color) * factor).toInt().coerceIn(0, 255),
    )

    override fun getOutline(outline: Outline) {
        val b = bounds
        if (b.width() <= 0 || b.height() <= 0) {
            outline.setEmpty()
            return
        }
        outline.setRoundRect(b, radiusFor(b))
    }

    override fun setAlpha(alpha: Int) {
        paint.alpha = alpha
    }

    override fun setColorFilter(colorFilter: ColorFilter?) {
        paint.colorFilter = colorFilter
    }

    @Deprecated("Deprecated in API level 21")
    override fun getOpacity(): Int = PixelFormat.TRANSLUCENT
}

/** State-list surface: pressed darkens, selected highlights, disabled fades. */
fun pixelBevelStateList(
    fill: Int,
    snow: Boolean = false,
    snowSeed: Int = 1,
    recessed: Boolean = false,
    button: Boolean = false,
): StateListDrawable {
    val list = StateListDrawable()
    list.addState(intArrayOf(android.R.attr.state_pressed), PixelBevelDrawable(fill, snow, snowSeed, recessed, pressed = true, button = button))
    list.addState(intArrayOf(android.R.attr.state_selected), PixelBevelDrawable(fill, snow, snowSeed, recessed, selected = true, button = button))
    list.addState(intArrayOf(-android.R.attr.state_enabled), PixelBevelDrawable(fill, snow, snowSeed, recessed, disabled = true, button = button))
    list.addState(intArrayOf(android.R.attr.state_focused), PixelBevelDrawable(fill, snow, snowSeed, recessed, selected = true, button = button))
    list.addState(intArrayOf(), PixelBevelDrawable(fill, snow, snowSeed, recessed, button = button))
    return list
}

/** Bottom-navigation slot: transparent idle, soft blue when selected, tinted when pressed. */
fun hotbarSlotStateList(): StateListDrawable {
    val list = StateListDrawable()
    list.addState(intArrayOf(android.R.attr.state_pressed), PixelBevelDrawable(PixelTheme.PANEL_DARK, pressed = true))
    list.addState(intArrayOf(android.R.attr.state_selected), PixelBevelDrawable(PixelTheme.PANEL, selected = true))
    list.addState(intArrayOf(), ColorDrawable(Color.TRANSPARENT))
    return list
}

/** Soft light-blue sky gradient with a few translucent cloud shapes. */
class StoneBackgroundDrawable(@Suppress("UNUSED_PARAMETER") radiusPx: Float) : Drawable() {

    private val paint = Paint().apply { isAntiAlias = true }
    private val cloud = Paint().apply { isAntiAlias = true; color = Color.argb(105, 255, 255, 255) }

    override fun draw(canvas: Canvas) {
        val b = bounds
        if (b.width() <= 0 || b.height() <= 0) return
        if (PixelTheme.isDark) {
            paint.shader = LinearGradient(
                0f, b.top.toFloat(), 0f, b.bottom.toFloat(),
                intArrayOf(Color.rgb(14, 11, 30), Color.rgb(24, 19, 48), Color.rgb(14, 12, 32)),
                floatArrayOf(0f, 0.55f, 1f), Shader.TileMode.CLAMP,
            )
            paint.alpha = 255
            canvas.drawRect(b, paint)
            val d = Resources.getSystem().displayMetrics.density
            val w = b.width().toFloat()
            val h = b.height().toFloat()
            val glow = Paint().apply { isAntiAlias = true; color = Color.argb(46, 126, 86, 220) }
            canvas.drawOval(RectF(-w * 0.3f, -h * 0.12f, w * 0.9f, h * 0.4f), glow)
            glow.color = Color.argb(32, 76, 120, 230)
            canvas.drawOval(RectF(w * 0.35f, h * 0.6f, w * 1.3f, h * 1.05f), glow)
            return
        }
        paint.shader = LinearGradient(
            0f, b.top.toFloat(), 0f, b.bottom.toFloat(),
            intArrayOf(Color.rgb(190, 220, 252), Color.rgb(216, 236, 255), Color.rgb(240, 248, 255)),
            floatArrayOf(0f, 0.55f, 1f), Shader.TileMode.CLAMP,
        )
        paint.alpha = 255
        canvas.drawRect(b, paint)
        val d = Resources.getSystem().displayMetrics.density
        val w = b.width().toFloat()
        val h = b.height().toFloat()
        // a handful of calm cloud blobs behind the glass cards
        drawCloud(canvas, w * 0.78f, h * 0.12f, 30f * d, 0.9f)
        drawCloud(canvas, w * 0.18f, h * 0.30f, 22f * d, 0.65f)
        drawCloud(canvas, w * 0.88f, h * 0.55f, 26f * d, 0.55f)
        drawCloud(canvas, w * 0.30f, h * 0.82f, 24f * d, 0.5f)
        // snowy ground band at the very bottom
        val ground = Paint().apply { isAntiAlias = true; color = Color.argb(120, 255, 255, 255) }
        canvas.drawOval(RectF(-w * 0.2f, h - 120f * d, w * 1.25f, h + 100f * d), ground)
    }

    private fun drawCloud(canvas: Canvas, cx: Float, cy: Float, s: Float, alphaScale: Float) {
        val a = (Color.alpha(cloud.color) * alphaScale).toInt().coerceIn(0, 255)
        cloud.color = Color.argb(a, 255, 255, 255)
        canvas.drawOval(RectF(cx - s * 1.5f, cy - s * 0.35f, cx + s * 1.5f, cy + s * 0.55f), cloud)
        canvas.drawCircle(cx - s * 0.55f, cy - s * 0.15f, s * 0.55f, cloud)
        canvas.drawCircle(cx + s * 0.15f, cy - s * 0.45f, s * 0.75f, cloud)
        canvas.drawCircle(cx + s * 0.8f, cy - s * 0.05f, s * 0.5f, cloud)
    }

    override fun setAlpha(alpha: Int) {
        paint.alpha = alpha
        cloud.alpha = alpha
    }

    override fun setColorFilter(colorFilter: ColorFilter?) {
        paint.colorFilter = colorFilter
    }

    @Deprecated("Deprecated in API level 21")
    override fun getOpacity(): Int = PixelFormat.OPAQUE
}
