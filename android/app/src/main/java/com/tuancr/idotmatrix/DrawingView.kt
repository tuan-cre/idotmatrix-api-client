package com.tuancr.idotmatrix

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.view.MotionEvent
import android.view.View

/**
 * The graffiti/drawing canvas: a tappable pixel grid (the panel size, 32x32 for the first
 * target device). Drawing with the eraser off records the current color; with it on, cells
 * that held a color are remembered in [erasedCells] so they can be sent to the panel as
 * black pixels — the device drawing mode only ever *adds* the pixels you send it.
 *
 * Cells store RAW (unbalanced) colors in [rawCells]; what you see in [cells] — and what
 * gets sent — is the raw color passed through [balanceFn], so changing the color
 * balancing re-tints the whole canvas live.
 *
 * Sending is done by the activity via [Protocol.graffitiCommands], grouped by color
 * (one graffiti command carries a single color, at most 255 pixels). When [onStrokeEnd]
 * is set it fires after each finished stroke, which the activity uses to send the
 * drawing to the panel in real time.
 */
class DrawingView(context: Context, val gridWidth: Int = 32, val gridHeight: Int = 32) : View(context) {

    /** Cell colors after balancing, indexed [x][y]. */
    val cells: Array<IntArray> = Array(gridWidth) { IntArray(gridHeight) { Color.BLACK } }

    /** Raw (unbalanced) colors, indexed [x][y]. */
    val rawCells: Array<IntArray> = Array(gridWidth) { IntArray(gridHeight) { Color.BLACK } }

    /** Cells erased since the last send (previously non-black, now black). */
    val erasedCells = mutableSetOf<Pair<Int, Int>>()

    /** The RAW picked color; it is balanced through [balanceFn] when used. */
    var paintColor: Int = Color.WHITE
    var erasing: Boolean = false

    /** Applied to every stored raw color; replace to re-tint the canvas. */
    var balanceFn: (Int) -> Int = { it }
        private set

    /** Fires once when the finger lifts after drawing/erasing. */
    var onStrokeEnd: (() -> Unit)? = null

    private val fillPaint = Paint().apply { style = Paint.Style.FILL }
    private val gridPaint = Paint().apply {
        style = Paint.Style.STROKE
        color = Color.rgb(40, 40, 40)
        strokeWidth = 1f
    }

    /** Re-balance every cell from its raw color (color balancing changed). */
    fun setBalance(fn: (Int) -> Int) {
        balanceFn = fn
        for (x in 0 until gridWidth) {
            for (y in 0 until gridHeight) {
                val raw = rawCells[x][y]
                cells[x][y] = if (raw == Color.BLACK) Color.BLACK else fn(raw)
            }
        }
        invalidate()
    }

    fun clearAll() {
        for (x in 0 until gridWidth) {
            for (y in 0 until gridHeight) {
                if (rawCells[x][y] != Color.BLACK) erasedCells.add(x to y)
                rawCells[x][y] = Color.BLACK
                cells[x][y] = Color.BLACK
            }
        }
        invalidate()
    }

    private fun cellSize(): Float = minOf(width.toFloat() / gridWidth, height.toFloat() / gridHeight)
    private fun offsetX(cell: Float): Float = (width - cell * gridWidth) / 2f
    private fun offsetY(cell: Float): Float = (height - cell * gridHeight) / 2f

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val cell = cellSize()
        if (cell <= 0f) return
        val ox = offsetX(cell)
        val oy = offsetY(cell)
        canvas.drawColor(Color.rgb(10, 10, 14))
        val gap = (cell * 0.08f).coerceAtLeast(0.6f)
        for (x in 0 until gridWidth) {
            for (y in 0 until gridHeight) {
                val color = cells[x][y]
                if (color != Color.BLACK) {
                    fillPaint.color = color
                    canvas.drawRect(
                        ox + x * cell + gap, oy + y * cell + gap,
                        ox + (x + 1) * cell - gap, oy + (y + 1) * cell - gap,
                        fillPaint,
                    )
                }
            }
        }
        for (x in 0..gridWidth) {
            val px = ox + x * cell
            canvas.drawLine(px, oy, px, oy + gridHeight * cell, gridPaint)
        }
        for (y in 0..gridHeight) {
            val py = oy + y * cell
            canvas.drawLine(ox, py, ox + gridWidth * cell, py, gridPaint)
        }
    }

    override fun onTouchEvent(event: MotionEvent): Boolean {
        when (event.action) {
            MotionEvent.ACTION_DOWN, MotionEvent.ACTION_MOVE -> {
                val cell = cellSize()
                if (cell <= 0f) return true
                val gx = ((event.x - offsetX(cell)) / cell).toInt()
                val gy = ((event.y - offsetY(cell)) / cell).toInt()
                if (gx in 0 until gridWidth && gy in 0 until gridHeight) {
                    setCell(gx, gy)
                }
                return true
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                onStrokeEnd?.invoke()
                return true
            }
            else -> return super.onTouchEvent(event)
        }
    }

    private fun setCell(x: Int, y: Int) {
        val newRaw = if (erasing) Color.BLACK else paintColor
        val oldRaw = rawCells[x][y]
        if (oldRaw == newRaw) return
        val oldColor = cells[x][y]
        rawCells[x][y] = newRaw
        val newColor = if (newRaw == Color.BLACK) Color.BLACK else balanceFn(newRaw)
        cells[x][y] = newColor
        if (newColor == Color.BLACK && oldColor != Color.BLACK) {
            erasedCells.add(x to y)
        } else if (newColor != Color.BLACK) {
            erasedCells.remove(x to y)
        }
        invalidate()
    }
}
