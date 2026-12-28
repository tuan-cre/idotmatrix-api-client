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
 * that held a color are sent to the panel as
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

    /**
     * Cells the panel does not know about yet: painted, erased or re-tinted since they were
     * last sent. The live drawing only sends these; take them with [takeUnsent].
     */
    private val unsent = LinkedHashSet<Pair<Int, Int>>()

    val hasUnsent: Boolean get() = unsent.isNotEmpty()

    private val undoStack = ArrayDeque<Array<IntArray>>()
    val canUndo: Boolean get() = undoStack.isNotEmpty()

    private var lastX = -1
    private var lastY = -1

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
            for (y in 0 until gridHeight) show(x, y)
        }
        invalidate()
    }

    fun clearAll() {
        rememberForUndo()
        for (x in 0 until gridWidth) {
            for (y in 0 until gridHeight) {
                rawCells[x][y] = Color.BLACK
                show(x, y)
            }
        }
        invalidate()
        onStrokeEnd?.invoke()
    }

    fun undo() {
        val previous = undoStack.removeLastOrNull() ?: return
        for (x in 0 until gridWidth) {
            for (y in 0 until gridHeight) {
                rawCells[x][y] = previous[x][y]
                show(x, y)
            }
        }
        invalidate()
        onStrokeEnd?.invoke()
    }

    private fun rememberForUndo() {
        undoStack.addLast(Array(gridWidth) { rawCells[it].copyOf() })
        if (undoStack.size > MAX_UNDO) undoStack.removeFirst()
    }

    /**
     * The pixels to send with their colors, and marks them as sent. [everything] adds all
     * painted cells, for a panel that shows something else. Give them back with
     * [markUnsent] when sending fails.
     */
    fun takeUnsent(everything: Boolean): Map<Int, List<Pair<Int, Int>>> {
        if (everything) {
            for (x in 0 until gridWidth) {
                for (y in 0 until gridHeight) if (cells[x][y] != Color.BLACK) unsent.add(x to y)
            }
        }
        val byColor = unsent.groupBy { (x, y) -> cells[x][y] }
        unsent.clear()
        return byColor
    }

    fun markUnsent(pixels: Collection<Pair<Int, Int>>) {
        unsent.addAll(pixels)
    }

    /** Updates the visible color of a cell from its raw one, and notes it if it changed. */
    private fun show(x: Int, y: Int) {
        val raw = rawCells[x][y]
        val color = if (raw == Color.BLACK) Color.BLACK else balanceFn(raw)
        if (cells[x][y] == color) return
        cells[x][y] = color
        unsent.add(x to y)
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
        val cell = cellSize()
        if (cell <= 0f) return super.onTouchEvent(event)
        fun column(px: Float) = kotlin.math.floor((px - offsetX(cell)) / cell).toInt()
        fun row(py: Float) = kotlin.math.floor((py - offsetY(cell)) / cell).toInt()
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                // the canvas sits in a scrolling page, which would take over vertical strokes
                parent?.requestDisallowInterceptTouchEvent(true)
                rememberForUndo()
                lastX = column(event.x)
                lastY = row(event.y)
                paintCell(lastX, lastY)
            }
            MotionEvent.ACTION_MOVE -> {
                // several positions arrive in one event, and a quick stroke skips cells
                for (i in 0 until event.historySize) {
                    strokeTo(column(event.getHistoricalX(i)), row(event.getHistoricalY(i)))
                }
                strokeTo(column(event.x), row(event.y))
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                if (undoStack.lastOrNull()?.contentDeepEquals(rawCells) == true) undoStack.removeLast()
                if (event.actionMasked == MotionEvent.ACTION_UP) performClick()
                onStrokeEnd?.invoke()
            }
        }
        invalidate()
        return true
    }

    override fun performClick(): Boolean {
        super.performClick()
        return true
    }

    private fun strokeTo(x: Int, y: Int) {
        for ((cx, cy) in line(lastX, lastY, x, y)) paintCell(cx, cy)
        lastX = x
        lastY = y
    }

    private fun paintCell(x: Int, y: Int) {
        if (x !in 0 until gridWidth || y !in 0 until gridHeight) return
        rawCells[x][y] = if (erasing) Color.BLACK else paintColor
        show(x, y)
    }

    companion object {
        private const val MAX_UNDO = 30

        /** All cells on the way from one cell to another (Bresenham), both included. */
        fun line(x0: Int, y0: Int, x1: Int, y1: Int): List<Pair<Int, Int>> {
            val points = mutableListOf<Pair<Int, Int>>()
            val dx = kotlin.math.abs(x1 - x0)
            val dy = -kotlin.math.abs(y1 - y0)
            val stepX = if (x0 < x1) 1 else -1
            val stepY = if (y0 < y1) 1 else -1
            var error = dx + dy
            var x = x0
            var y = y0
            while (true) {
                points.add(x to y)
                if (x == x1 && y == y1) return points
                val doubled = 2 * error
                if (doubled >= dy) {
                    error += dy
                    x += stepX
                }
                if (doubled <= dx) {
                    error += dx
                    y += stepY
                }
            }
        }
    }
}
