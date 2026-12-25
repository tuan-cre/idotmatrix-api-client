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
 * Sending is done by the activity via [Protocol.graffitiCommands], grouped by color
 * (one graffiti command carries a single color, at most 255 pixels).
 */
class DrawingView(context: Context, val gridWidth: Int = 32, val gridHeight: Int = 32) : View(context) {

    /** Cell colors, indexed [x][y]. */
    val cells: Array<IntArray> = Array(gridWidth) { IntArray(gridHeight) { Color.BLACK } }

    /** Cells erased since the last send (previously non-black, now black). */
    val erasedCells = mutableSetOf<Pair<Int, Int>>()

    var paintColor: Int = Color.WHITE
    var erasing: Boolean = false

    private val fillPaint = Paint().apply { style = Paint.Style.FILL }
    private val gridPaint = Paint().apply {
        style = Paint.Style.STROKE
        color = Color.rgb(40, 40, 40)
        strokeWidth = 1f
    }

    fun clearAll() {
        for (x in 0 until gridWidth) {
            for (y in 0 until gridHeight) {
                if (cells[x][y] != Color.BLACK) erasedCells.add(x to y)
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
        if (event.action != MotionEvent.ACTION_DOWN && event.action != MotionEvent.ACTION_MOVE) {
            return super.onTouchEvent(event)
        }
        val cell = cellSize()
        if (cell <= 0f) return true
        val gx = ((event.x - offsetX(cell)) / cell).toInt()
        val gy = ((event.y - offsetY(cell)) / cell).toInt()
        if (gx in 0 until gridWidth && gy in 0 until gridHeight) {
            setCell(gx, gy)
        }
        return true
    }

    private fun setCell(x: Int, y: Int) {
        val newColor = if (erasing) Color.BLACK else paintColor
        val oldColor = cells[x][y]
        if (oldColor == newColor) return
        cells[x][y] = newColor
        if (newColor == Color.BLACK && oldColor != Color.BLACK) {
            erasedCells.add(x to y)
        } else if (newColor != Color.BLACK) {
            erasedCells.remove(x to y)
        }
        invalidate()
    }
}
