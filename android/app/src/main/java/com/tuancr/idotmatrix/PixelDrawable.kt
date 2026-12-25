package com.tuancr.idotmatrix

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.ColorFilter
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.PixelFormat
import android.graphics.Rect
import android.graphics.Shader
import android.graphics.drawable.Drawable
import android.graphics.drawable.StateListDrawable
import kotlin.math.min
import kotlin.random.Random

/**
 * Procedural bevelled "stone" frame: black outline, light top/left edges,
 * dark bottom/right edges, flat fill — the Minecraft button/panel look without
 * any image assets. [snow] draws the irregular snow cap along the top edge
 * (white band with an icy underside, as on winter menu buttons).
 *
 * All drawing uses non-anti-aliased rects on integer-ish coordinates so edges
 * stay crisp and cheap.
 */
class PixelBevelDrawable(
    private val fill: Int,
    private val snow: Boolean = false,
    private val snowSeed: Int = 1,
    private val recessed: Boolean = false,
    private val pressed: Boolean = false,
    private val selected: Boolean = false,
    private val disabled: Boolean = false,
    private val tooltip: Boolean = false,
) : Drawable() {

    private val paint = Paint().apply { isAntiAlias = false }

    override fun draw(canvas: Canvas) {
        val b = bounds
        if (b.width() <= 0 || b.height() <= 0) return
        val s = unit(b)

        if (tooltip) {
            drawTooltip(canvas, b, s)
            return
        }

        // outer black outline
        paint.color = PixelTheme.OUTLINE
        canvas.drawRect(b, paint)

        val inner = Rect(b.left + s, b.top + s, b.right - s, b.bottom - s)
        if (inner.width() <= 0 || inner.height() <= 0) return

        var face = fill
        if (disabled) face = PixelTheme.darken(fill, 0.55f)
        if (pressed) face = PixelTheme.darken(face, 0.78f)

        // face
        paint.color = face
        canvas.drawRect(inner, paint)

        // bevel edges (inset by s from the outline)
        val hi = if (disabled) PixelTheme.darken(PixelTheme.EDGE_HI, 0.7f) else PixelTheme.EDGE_HI
        val lo = if (disabled) PixelTheme.darken(PixelTheme.EDGE_LO, 0.8f) else PixelTheme.EDGE_LO
        val topColor = if (recessed) lo else hi
        val leftColor = if (recessed) lo else hi
        val bottomColor = if (recessed) hi else lo
        val rightColor = if (recessed) PixelTheme.EDGE_MID else PixelTheme.EDGE_MID

        paint.color = topColor
        canvas.drawRect(inner.left.toFloat(), inner.top.toFloat(), inner.right.toFloat(), (inner.top + s).toFloat(), paint)
        paint.color = leftColor
        canvas.drawRect(inner.left.toFloat(), inner.top.toFloat(), (inner.left + s).toFloat(), inner.bottom.toFloat(), paint)
        paint.color = bottomColor
        canvas.drawRect(inner.left.toFloat(), (inner.bottom - s).toFloat(), inner.right.toFloat(), inner.bottom.toFloat(), paint)
        paint.color = rightColor
        canvas.drawRect((inner.right - s).toFloat(), inner.top.toFloat(), inner.right.toFloat(), inner.bottom.toFloat(), paint)

        if (selected) {
            paint.style = Paint.Style.STROKE
            paint.strokeWidth = s.toFloat()
            paint.color = Color.WHITE
            val sel = Rect(inner.left + s, inner.top + s, inner.right - s, inner.bottom - s)
            canvas.drawRect(sel, paint)
            paint.style = Paint.Style.FILL
        }

        if (snow && !disabled) drawSnow(canvas, inner, s)
    }

    private fun drawTooltip(canvas: Canvas, b: Rect, s: Int) {
        // Minecraft tooltip: near-black purple panel, blue/purple border.
        paint.color = PixelTheme.TOOLTIP_BORDER
        canvas.drawRect(b, paint)
        val inner = Rect(b.left + s, b.top + s, b.right - s, b.bottom - s)
        paint.color = PixelTheme.TOOLTIP_FILL
        canvas.drawRect(inner, paint)
        // lighter top/left, teal-ish bottom/right hints
        paint.color = Color.rgb(90, 60, 255)
        canvas.drawRect(inner.left.toFloat(), inner.top.toFloat(), inner.right.toFloat(), (inner.top + s).toFloat(), paint)
        canvas.drawRect(inner.left.toFloat(), inner.top.toFloat(), (inner.left + s).toFloat(), inner.bottom.toFloat(), paint)
        paint.color = Color.rgb(0, 140, 160)
        canvas.drawRect(inner.left.toFloat(), (inner.bottom - s).toFloat(), inner.right.toFloat(), inner.bottom.toFloat(), paint)
        canvas.drawRect((inner.right - s).toFloat(), inner.top.toFloat(), inner.right.toFloat(), inner.bottom.toFloat(), paint)
    }

    private fun drawSnow(canvas: Canvas, inner: Rect, s: Int) {
        val random = Random(snowSeed * 7919 + inner.width())
        val bandH = (s * 3).toFloat()
        val segW = maxOf((s * 4).toFloat(), 6f)
        var x = inner.left.toFloat()
        var i = 0
        while (x < inner.right) {
            val segRight = minOf(x + segW, inner.right.toFloat())
            val depth = bandH + random.nextInt(-s, s + 1).toFloat()
            paint.color = PixelTheme.SNOW
            canvas.drawRect(x, inner.top.toFloat(), segRight, inner.top + depth, paint)
            // icy underside strip
            paint.color = PixelTheme.ICE
            canvas.drawRect(x, inner.top + depth - s, segRight, inner.top + depth, paint)
            // occasional hanging drip pixel column
            if (random.nextInt(4) == 0) {
                paint.color = PixelTheme.SNOW
                canvas.drawRect(x, inner.top + depth, x + s, inner.top + depth + s * 1.5f, paint)
            }
            x = segRight
            i++
        }
        // a few sparkles on the snow
        paint.color = Color.WHITE
        val sparkles = 2 + (inner.width() / 90)
        repeat(sparkles) {
            val sx = inner.left + random.nextInt(1, maxOf(2, inner.width() - 1))
            canvas.drawRect(sx.toFloat(), inner.top.toFloat(), sx + s.toFloat(), inner.top + s.toFloat(), paint)
        }
        i.hashCode() // (keeps i referenced; snow pattern is per-instance)
    }

    private fun unit(b: Rect): Int =
        min(b.width(), b.height()).let { minOf(maxOf(it / 14, 2), 6) }

    override fun setAlpha(alpha: Int) {
        paint.alpha = alpha
    }

    override fun setColorFilter(colorFilter: ColorFilter?) {
        paint.colorFilter = colorFilter
    }

    @Deprecated("Deprecated in API level 21")
    override fun getOpacity(): Int = PixelFormat.OPAQUE
}

/** State-list bevel: pressed sinks darker, selected gets a white frame, disabled greys out. */
fun pixelBevelStateList(
    fill: Int,
    snow: Boolean = false,
    snowSeed: Int = 1,
    recessed: Boolean = false,
): StateListDrawable {
    val list = StateListDrawable()
    list.addState(intArrayOf(android.R.attr.state_pressed), PixelBevelDrawable(fill, snow, snowSeed, recessed, pressed = true))
    list.addState(intArrayOf(android.R.attr.state_selected), PixelBevelDrawable(fill, snow, snowSeed, recessed, selected = true))
    list.addState(intArrayOf(-android.R.attr.state_enabled), PixelBevelDrawable(fill, snow, snowSeed, recessed, disabled = true))
    list.addState(intArrayOf(android.R.attr.state_focused), PixelBevelDrawable(fill, snow, snowSeed, recessed, selected = true))
    list.addState(intArrayOf(), PixelBevelDrawable(fill, snow, snowSeed, recessed))
    return list
}

/** Tiled dark-stone background (procedural bitmap shader, cached tile). */
class StoneBackgroundDrawable(tilePx: Float) : Drawable() {

    private val shader: BitmapShaderHolder

    init {
        val tile = stoneTileBitmap()
        val paint = Paint().apply { isAntiAlias = false }
        val shader = android.graphics.BitmapShader(tile, Shader.TileMode.REPEAT, Shader.TileMode.REPEAT)
        val matrix = Matrix()
        val scale = tilePx / tile.width.toFloat()
        matrix.setScale(scale, scale)
        shader.setLocalMatrix(matrix)
        paint.shader = shader
        this.shader = BitmapShaderHolder(paint)
    }

    private class BitmapShaderHolder(val paint: Paint)

    override fun draw(canvas: Canvas) {
        canvas.drawRect(bounds, shader.paint)
    }

    override fun setAlpha(alpha: Int) {
        shader.paint.alpha = alpha
    }

    override fun setColorFilter(colorFilter: ColorFilter?) {
        shader.paint.colorFilter = colorFilter
    }

    @Deprecated("Deprecated in API level 21")
    override fun getOpacity(): Int = PixelFormat.OPAQUE

    companion object {
        @Volatile
        private var cachedTile: Bitmap? = null

        private fun stoneTileBitmap(): Bitmap {
            cachedTile?.let { return it }
            val size = 32
            val bmp = Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888)
            val random = Random(1234)
            val base = PixelTheme.BG
            for (y in 0 until size) {
                for (x in 0 until size) {
                    val roll = random.nextInt(100)
                    val c = when {
                        roll < 6 -> PixelTheme.darken(base, 0.72f)
                        roll < 12 -> PixelTheme.lighten(base, 1.22f)
                        roll < 14 -> Color.rgb(30, 38, 50)
                        else -> base
                    }
                    bmp.setPixel(x, y, c)
                }
            }
            cachedTile = bmp
            return bmp
        }
    }
}
