package com.tuancr.idotmatrix

import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.view.View
import kotlin.math.cos
import kotlin.math.min
import kotlin.math.sin

/**
 * Clean line icons drawn from simple 24x24 vector strokes (no assets, no
 * pixel art). Tint defaults to the blue accent so icons stay light and calm.
 */
object PixelIcons {

    fun draw(canvas: Canvas, icon: String, left: Float, top: Float, size: Float, color: Int) {
        if (size <= 0f) return
        canvas.save()
        canvas.translate(left, top)
        val scale = size / 24f
        canvas.scale(scale, scale)
        val stroke = Paint().apply {
            isAntiAlias = true
            style = Paint.Style.STROKE
            strokeCap = Paint.Cap.ROUND
            strokeJoin = Paint.Join.ROUND
            strokeWidth = 1.9f
            this.color = color
        }
        val fill = Paint().apply {
            isAntiAlias = true
            style = Paint.Style.FILL
            this.color = color
        }
        drawIcon(canvas, icon, stroke, fill)
        canvas.restore()
    }

    private fun drawIcon(c: Canvas, icon: String, s: Paint, f: Paint) {
        when (icon) {
            "home" -> {
                c.poly(s, 3f, 11f, 12f, 3f, 21f, 11f)
                c.poly(s, 5.5f, 9.5f, 5.5f, 20.5f, 18.5f, 20.5f, 18.5f, 9.5f)
                c.poly(s, 10f, 20.5f, 10f, 14f, 14f, 14f, 14f, 20.5f)
            }
            "chest", "box" -> {
                c.rrect(s, 3f, 6f, 21f, 20f, 3f)
                c.line(s, 3f, 11f, 21f, 11f)
                c.rrect(s, 10f, 11f, 14f, 14.5f, 1.2f)
            }
            "cloud" -> {
                val p = Path().apply {
                    moveTo(7f, 18f)
                    cubicTo(3.2f, 18f, 3f, 13.2f, 6.5f, 12.8f)
                    cubicTo(7f, 8.2f, 13.5f, 7.5f, 15.2f, 11.8f)
                    cubicTo(19.6f, 11.8f, 20f, 18f, 16.2f, 18f)
                    close()
                }
                c.drawPath(p, s)
            }
            "music", "note" -> {
                c.circ(s, 7f, 17f, 2.8f)
                c.circ(s, 17f, 15f, 2.8f)
                c.poly(s, 9.8f, 17f, 9.8f, 5f, 19.8f, 3f, 19.8f, 15f)
                c.line(s, 9.8f, 8f, 19.8f, 6f)
            }
            "gear" -> {
                c.circ(s, 12f, 12f, 3f)
                c.circ(s, 12f, 12f, 6.6f)
                for (i in 0 until 8) {
                    val a = Math.toRadians(i * 45.0)
                    val x1 = (12f + cos(a).toFloat() * 6.6f).toFloat()
                    val y1 = (12f + sin(a).toFloat() * 6.6f).toFloat()
                    val x2 = (12f + cos(a).toFloat() * 9.2f).toFloat()
                    val y2 = (12f + sin(a).toFloat() * 9.2f).toFloat()
                    c.line(s, x1, y1, x2, y2)
                }
            }
            "picture" -> {
                c.rrect(s, 3f, 4.5f, 21f, 19.5f, 2.5f)
                c.circ(s, 8.2f, 9.3f, 1.5f)
                c.poly(s, 3.5f, 18f, 9f, 12.2f, 13f, 16.2f, 16f, 13.2f, 20.5f, 18f)
            }
            "play" -> {
                val p = Path().apply { moveTo(8f, 5f); lineTo(19.5f, 12f); lineTo(8f, 19f); close() }
                c.drawPath(p, f)
            }
            "pause" -> {
                c.rrect(f, 7f, 5f, 10.2f, 19f, 1.4f)
                c.rrect(f, 13.8f, 5f, 17f, 19f, 1.4f)
            }
            "stop" -> c.rrect(f, 6f, 6f, 18f, 18f, 2.2f)
            "text" -> {
                c.line(s, 5f, 6f, 19f, 6f)
                c.line(s, 12f, 6f, 12f, 19f)
                c.line(s, 9f, 19f, 15f, 19f)
            }
            "pencil" -> {
                c.poly(s, 4f, 20f, 5f, 15.6f, 16.2f, 4.4f, 19.6f, 7.8f, 8.4f, 19f, 4f, 20f)
                c.line(s, 14.6f, 6f, 18f, 9.4f)
            }
            "clock" -> {
                c.circ(s, 12f, 12f, 8.5f)
                c.poly(s, 12f, 7.2f, 12f, 12f, 15.8f, 14.2f)
            }
            "hourglass" -> {
                c.line(s, 6.5f, 4f, 17.5f, 4f)
                c.line(s, 6.5f, 20f, 17.5f, 20f)
                val p = Path().apply {
                    moveTo(7.5f, 4f)
                    cubicTo(7.5f, 9.5f, 12f, 10f, 12f, 12f)
                    cubicTo(12f, 14f, 7.5f, 14.5f, 7.5f, 20f)
                    moveTo(16.5f, 4f)
                    cubicTo(16.5f, 9.5f, 12f, 10f, 12f, 12f)
                    cubicTo(12f, 14f, 16.5f, 14.5f, 16.5f, 20f)
                }
                c.drawPath(p, s)
            }
            "stopwatch" -> {
                c.circ(s, 12f, 13f, 7f)
                c.poly(s, 12f, 13f, 12f, 9f)
                c.line(s, 10f, 3f, 14f, 3f)
                c.line(s, 12f, 3f, 12f, 6f)
                c.line(s, 18.2f, 5f, 20f, 6.8f)
            }
            "scoreboard" -> {
                c.rrect(s, 4f, 4f, 20f, 20f, 2.5f)
                c.line(s, 8f, 9f, 16f, 9f)
                c.line(s, 8f, 12.8f, 16f, 12.8f)
                c.line(s, 8f, 16.2f, 13f, 16.2f)
            }
            "palette" -> {
                val p = Path().apply {
                    moveTo(12f, 3.5f)
                    cubicTo(6.5f, 3.5f, 3f, 7.5f, 3f, 12f)
                    cubicTo(3f, 17.5f, 7.5f, 21f, 12.5f, 21f)
                    cubicTo(15.5f, 21f, 16.5f, 18.8f, 15.4f, 17.2f)
                    cubicTo(14.4f, 15.6f, 15.5f, 14f, 17.5f, 14f)
                    cubicTo(20.5f, 14f, 21.5f, 12f, 21.2f, 10f)
                    cubicTo(20.5f, 6f, 16.8f, 3.5f, 12f, 3.5f)
                    close()
                }
                c.drawPath(p, s)
                c.circ(f, 8f, 9f, 1.2f)
                c.circ(f, 12f, 7f, 1.2f)
                c.circ(f, 16f, 9f, 1.2f)
                c.circ(f, 8f, 13.5f, 1.2f)
            }
            "bell" -> {
                val p = Path().apply {
                    moveTo(6f, 17f)
                    cubicTo(8f, 15f, 7f, 12f, 8f, 9f)
                    cubicTo(9f, 6f, 10.5f, 5f, 12f, 5f)
                    cubicTo(13.5f, 5f, 15f, 6f, 16f, 9f)
                    cubicTo(17f, 12f, 16f, 15f, 18f, 17f)
                    close()
                }
                c.drawPath(p, s)
                c.line(s, 6f, 17f, 18f, 17f)
                c.circ(f, 12f, 20f, 1.3f)
                c.line(s, 12f, 3f, 12f, 5f)
            }
            "snowflake" -> {
                for (i in 0 until 3) {
                    val a = Math.toRadians(i * 60.0)
                    val dx = cos(a).toFloat()
                    val dy = sin(a).toFloat()
                    c.line(s, 12f - dx * 8f, 12f - dy * 8f, 12f + dx * 8f, 12f + dy * 8f)
                    for (sign in listOf(-1f, 1f)) {
                        val ex = 12f + sign * dx * 8f
                        val ey = 12f + sign * dy * 8f
                        val bx = 12f + sign * dx * 5.4f
                        val by = 12f + sign * dy * 5.4f
                        c.line(s, ex, ey, bx + dy * 2.2f, by - dx * 2.2f)
                        c.line(s, ex, ey, bx - dy * 2.2f, by + dx * 2.2f)
                    }
                }
            }
            "power" -> {
                val p = Path().apply {
                    addArc(RectF(4.5f, 5f, 19.5f, 20f), -55f, 290f)
                }
                c.drawPath(p, s)
                c.line(s, 12f, 3f, 12f, 11.5f)
            }
            "scan" -> {
                c.poly(s, 4f, 9f, 4f, 4f, 9f, 4f)
                c.poly(s, 15f, 4f, 20f, 4f, 20f, 9f)
                c.poly(s, 20f, 15f, 20f, 20f, 15f, 20f)
                c.poly(s, 9f, 20f, 4f, 20f, 4f, 15f)
                c.circ(f, 12f, 12f, 2.2f)
            }
            "trash" -> {
                c.line(s, 4f, 6.8f, 20f, 6.8f)
                c.poly(s, 9f, 6.8f, 9f, 3.8f, 15f, 3.8f, 15f, 6.8f)
                c.poly(s, 6.2f, 6.8f, 7.2f, 20.2f, 16.8f, 20.2f, 17.8f, 6.8f)
                c.line(s, 10f, 10.5f, 10f, 16.5f)
                c.line(s, 14f, 10.5f, 14f, 16.5f)
            }
            "mic" -> {
                c.rrect(s, 9f, 2.5f, 15f, 12.5f, 3f)
                val p = Path().apply {
                    moveTo(5.5f, 11f)
                    cubicTo(5.5f, 17.5f, 8.5f, 19.5f, 12f, 19.5f)
                    cubicTo(15.5f, 19.5f, 18.5f, 17.5f, 18.5f, 11f)
                }
                c.drawPath(p, s)
                c.line(s, 12f, 19.5f, 12f, 22f)
                c.line(s, 8.5f, 22f, 15.5f, 22f)
            }
            "refresh" -> {
                val p = Path().apply { addArc(RectF(4.5f, 4.5f, 19.5f, 19.5f), -55f, 300f) }
                c.drawPath(p, s)
                c.poly(s, 15.2f, 3.6f, 19.8f, 8.2f, 14.2f, 9.2f)
            }
            "upload" -> {
                c.line(s, 12f, 16f, 12f, 4f)
                c.poly(s, 7.5f, 8.5f, 12f, 4f, 16.5f, 8.5f)
                c.poly(s, 4.5f, 15.5f, 4.5f, 20f, 19.5f, 20f, 19.5f, 15.5f)
            }
            "download" -> {
                c.line(s, 12f, 4f, 12f, 16f)
                c.poly(s, 7.5f, 11.5f, 12f, 16f, 16.5f, 11.5f)
                c.poly(s, 4.5f, 15.5f, 4.5f, 20f, 19.5f, 20f, 19.5f, 15.5f)
            }
            "back" -> c.poly(s, 15f, 4.5f, 7.5f, 12f, 15f, 19.5f)
            "plus" -> {
                c.line(s, 12f, 5f, 12f, 19f)
                c.line(s, 5f, 12f, 19f, 12f)
            }
            "check" -> c.poly(s, 4.5f, 12f, 9.5f, 17f, 19.5f, 6.5f)
            "x" -> {
                c.line(s, 6f, 6f, 18f, 18f)
                c.line(s, 18f, 6f, 6f, 18f)
            }
            "chevron_down" -> c.poly(s, 6f, 9f, 12f, 15f, 18f, 9f)
            "chevron_right" -> c.poly(s, 9f, 6f, 15f, 12f, 9f, 18f)
            "chevron_left" -> c.poly(s, 15f, 6f, 9f, 12f, 15f, 18f)
            "sun" -> {
                c.circ(s, 12f, 12f, 4f)
                for (i in 0 until 8) {
                    val a = Math.toRadians(i * 45.0)
                    val dx = cos(a).toFloat()
                    val dy = sin(a).toFloat()
                    c.line(s, 12f + dx * 6.3f, 12f + dy * 6.3f, 12f + dx * 8.6f, 12f + dy * 8.6f)
                }
            }
            "flame" -> {
                val p = Path().apply {
                    moveTo(12f, 3f)
                    cubicTo(15f, 7f, 18.5f, 9f, 18.5f, 14f)
                    cubicTo(18.5f, 18f, 15.5f, 21f, 12f, 21f)
                    cubicTo(8.5f, 21f, 5.5f, 18f, 5.5f, 14f)
                    cubicTo(5.5f, 11f, 7.5f, 9f, 8.8f, 7f)
                    cubicTo(9.4f, 8.6f, 10.6f, 9.2f, 11f, 8f)
                    cubicTo(11.4f, 6.2f, 11.6f, 4.6f, 12f, 3f)
                    close()
                }
                c.drawPath(p, s)
            }
            "sparkles" -> {
                sparkle(c, s, 12f, 7f, 3.8f)
                sparkle(c, s, 6.5f, 16f, 2.2f)
                sparkle(c, s, 17.5f, 16.5f, 2.4f)
            }
            "film" -> {
                c.rrect(s, 3.5f, 5f, 20.5f, 19f, 2.5f)
                c.line(s, 8f, 5f, 8f, 19f)
                c.line(s, 16f, 5f, 16f, 19f)
                c.line(s, 8f, 9.5f, 16f, 9.5f)
                c.line(s, 8f, 14.5f, 16f, 14.5f)
            }
            "shuffle" -> {
                c.line(s, 3.5f, 6.5f, 7f, 6.5f)
                c.line(s, 3.5f, 17.5f, 7f, 17.5f)
                c.poly(s, 16.5f, 4.5f, 20.5f, 6.5f, 16.5f, 8.5f)
                c.poly(s, 16.5f, 15.5f, 20.5f, 17.5f, 16.5f, 19.5f)
                c.line(s, 7f, 6.5f, 10f, 6.5f)
                c.line(s, 10f, 6.5f, 17.5f, 17.5f)
                c.line(s, 7f, 17.5f, 10f, 17.5f)
                c.line(s, 10f, 17.5f, 17.5f, 6.5f)
            }
            "repeat" -> {
                val p = Path().apply { addArc(RectF(4f, 5f, 19f, 17f), 180f, 270f) }
                c.drawPath(p, s)
                c.poly(s, 16.5f, 2.8f, 20f, 6.3f, 15.5f, 7.5f)
                val p2 = Path().apply { addArc(RectF(5f, 7f, 20f, 19f), 0f, 270f) }
                c.drawPath(p2, s)
                c.poly(s, 7.5f, 16.5f, 4f, 20f, 8.5f, 21f)
            }
            "list" -> {
                c.line(s, 8f, 6.5f, 20.5f, 6.5f)
                c.line(s, 8f, 12f, 20.5f, 12f)
                c.line(s, 8f, 17.5f, 20.5f, 17.5f)
                c.circ(f, 4.5f, 6.5f, 1.2f)
                c.circ(f, 4.5f, 12f, 1.2f)
                c.circ(f, 4.5f, 17.5f, 1.2f)
            }
            else -> {
                c.circ(s, 12f, 12f, 7.5f)
                c.circ(f, 12f, 12f, 1.5f)
            }
        }
    }

    private fun sparkle(c: Canvas, s: Paint, cx: Float, cy: Float, r: Float) {
        c.line(s, cx - r, cy, cx + r, cy)
        c.line(s, cx, cy - r, cx, cy + r)
        val d = r * 0.38f
        c.line(s, cx - d, cy - d, cx + d, cy + d)
        c.line(s, cx + d, cy - d, cx - d, cy + d)
    }

    private fun Canvas.line(s: Paint, x1: Float, y1: Float, x2: Float, y2: Float) {
        drawLine(x1, y1, x2, y2, s)
    }

    private fun Canvas.circ(p: Paint, cx: Float, cy: Float, r: Float) {
        drawCircle(cx, cy, r, p)
    }

    private fun Canvas.rrect(p: Paint, l: Float, t: Float, r: Float, b: Float, rad: Float) {
        drawRoundRect(RectF(l, t, r, b), rad, rad, p)
    }

    private fun Canvas.poly(p: Paint, vararg pts: Float) {
        val path = Path()
        path.moveTo(pts[0], pts[1])
        var i = 2
        while (i + 1 < pts.size) {
            path.lineTo(pts[i], pts[i + 1])
            i += 2
        }
        drawPath(path, p)
    }
}

class PixelIconView(ctx: Context) : View(ctx) {

    var icon: String = "note"
        set(value) {
            field = value
            invalidate()
        }

    var tint: Int = PixelTheme.ACCENT
        set(value) {
            field = value
            invalidate()
        }

    init {
        isFocusable = false
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val side = min(width, height).toFloat()
        if (side <= 0f) return
        val left = (width - side) / 2f
        val top = (height - side) / 2f
        PixelIcons.draw(canvas, icon, left, top, side, tint)
    }
}
