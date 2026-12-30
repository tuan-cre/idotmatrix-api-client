package com.tuancr.idotmatrix

import kotlin.math.max
import kotlin.math.min
import kotlin.random.Random

/**
 * Tetris logic and frame production for live rendering on the panel (see
 * `android/GAME-RENDERING.md`). Pure Kotlin — no Android types — so the unit
 * tests cover it without a device, like [SnakeGame] and [PongGame].
 *
 * Layout proven on a real 32x32 panel: the 10x20 board at 2x1 pixels per
 * cell with a grey border, a grey ghost piece showing the landing spot, and
 * the next piece previewed at 1 pixel per cell top-right. Settled rows and
 * the border are static scenery (one diff), so a normal gravity tick costs
 * only the active piece's colour group plus erase; line clears are the
 * occasional spike.
 *
 * Timing is tick-based like the other games: the caller steps the game
 * every [tickMs] and [step] advances gravity only (800 ms per row at
 * level 1, tightening to 120 ms). Input methods ([move], [rotate],
 * [softDrop], [hardDrop]) apply immediately and never advance gravity, so
 * the UI can re-render between gravity ticks without speeding the fall.
 */
class TetrisGame(
    val width: Int,
    val height: Int,
    private val random: Random = Random.Default,
    initialPieces: List<Int>? = null,
) {
    data class Cell(val x: Int, val y: Int)

    /** Logical board dimensions in cells. Rows shrink on short panels. */
    val cols: Int = COLS

    /** Pixels per logical cell. On 32x32 this is the proven 2x1. */
    val cellW: Int = max(1, width / 16)
    val cellH: Int = max(1, cellW / 2)

    val rows: Int = min(MAX_ROWS, max(MIN_ROWS, (height - 4) / cellH))

    val boardW: Int = cols * cellW
    val boardH: Int = rows * cellH

    /** Pixel origin of the board (inside its grey border). */
    val boardX: Int = layoutBoardX()
    val boardY: Int = max(1, (height - boardH) / 2)

    /** Settled cells, row-major [rows][cols]; 0 = empty, otherwise a piece id 1..7. */
    val board: Array<IntArray> = Array(rows) { IntArray(cols) }

    var activePiece: Int = 0
        private set

    var nextPiece: Int = 0
        private set

    var pieceX: Int = 0
        private set

    var pieceY: Int = 0
        private set

    var rotation: Int = 0
        private set

    var score: Int = 0
        private set

    var lines: Int = 0
        private set

    var level: Int = 1
        private set

    var gameOver: Boolean = false
        private set

    private var gravityCounter: Int = 0
    private val queue: ArrayDeque<Int> = ArrayDeque(initialPieces ?: emptyList())

    init {
        require(width >= 12 && height >= 12) { "Tetris needs at least a 12x12 panel, got ${width}x$height" }
        require(initialPieces == null || initialPieces.all { it in 1..7 }) {
            "initial pieces must be ids 1..7, got $initialPieces"
        }
        activePiece = pull()
        nextPiece = pull()
        placeActive()
    }

    /** Kept 2 px left of centre when the next-piece preview fits beside the board (32x32: x=4). */
    private fun layoutBoardX(): Int {
        val centred = (width - boardW) / 2
        val shifted = centred - 2
        return if (shifted >= 1 && shifted + boardW + 2 + 4 <= width) shifted else max(1, centred)
    }

    /** Caller tick interval; gravity falls are counted inside [step] at this rate. */
    fun tickMs(): Long = TICK_MS

    /** Gravity ticks per row: 800 ms at level 1 down to the 120 ms floor. */
    fun gravityEveryTicks(): Int {
        val intervalMs = max(TICK_MS, GRAVITY_START_MS - (level - 1) * GRAVITY_STEP_MS)
        return max(1, (intervalMs / TICK_MS).toInt())
    }

    /** One 120 ms tick: gravity only. Locks the piece when it can fall no further. */
    fun step() {
        if (gameOver) return
        gravityCounter++
        if (gravityCounter >= gravityEveryTicks()) {
            gravityCounter = 0
            if (!tryMoveDown()) lockPiece()
        }
    }

    fun move(dx: Int): Boolean {
        if (gameOver || collides(activePiece, rotation, pieceX + dx, pieceY)) return false
        pieceX += dx
        return true
    }

    /** Rotate clockwise, trying small horizontal kicks when the wall is in the way. */
    fun rotate(): Boolean {
        if (gameOver) return false
        val next = (rotation + 1) % 4
        for (kick in intArrayOf(0, -1, 1, -2, 2)) {
            if (!collides(activePiece, next, pieceX + kick, pieceY)) {
                rotation = next
                pieceX += kick
                return true
            }
        }
        return false
    }

    /** One cell down now (1 point), without disturbing the gravity counter. */
    fun softDrop() {
        if (!gameOver && tryMoveDown()) score++
    }

    /** Fall to the ghost row and lock (2 points per cell fallen). */
    fun hardDrop() {
        if (gameOver) return
        var distance = 0
        while (!collides(activePiece, rotation, pieceX, pieceY + 1)) {
            pieceY++
            distance++
        }
        score += 2 * distance
        lockPiece()
    }

    /** The row the active piece would lock on if dropped straight down. */
    fun ghostY(): Int {
        var y = pieceY
        while (!collides(activePiece, rotation, pieceX, y + 1)) y++
        return y
    }

    private fun tryMoveDown(): Boolean {
        if (collides(activePiece, rotation, pieceX, pieceY + 1)) return false
        pieceY++
        return true
    }

    private fun pull(): Int =
        if (queue.isNotEmpty()) queue.removeFirst() else random.nextInt(7) + 1

    private fun placeActive() {
        rotation = 0
        pieceX = (cols - SIZES[activePiece]) / 2
        pieceY = 0
        gravityCounter = 0
        if (collides(activePiece, rotation, pieceX, pieceY)) gameOver = true
    }

    private fun lockPiece() {
        var lockedOut = false
        for (cell in cells(activePiece, rotation)) {
            val by = pieceY + cell.y
            if (by < 0) {
                lockedOut = true
            } else {
                board[by][pieceX + cell.x] = activePiece
            }
        }
        if (lockedOut) {
            gameOver = true
            return
        }
        val cleared = clearLines()
        if (cleared > 0) {
            score += LINE_POINTS[cleared] * level
            lines += cleared
            level = lines / 10 + 1
        }
        activePiece = nextPiece
        nextPiece = pull()
        placeActive()
    }

    private fun clearLines(): Int {
        var cleared = 0
        var row = rows - 1
        while (row >= 0) {
            if (board[row].all { it != 0 }) {
                cleared++
                for (r in row downTo 1) board[r] = board[r - 1]
                board[0] = IntArray(cols)
            } else {
                row--
            }
        }
        return cleared
    }

    private fun collides(piece: Int, rot: Int, px: Int, py: Int): Boolean =
        cells(piece, rot).any { cell ->
            val bx = px + cell.x
            val by = py + cell.y
            bx < 0 || bx >= cols || by >= rows || (by >= 0 && board[by][bx] != 0)
        }

    /** Cells of [piece] at [rot] quarter-turns clockwise, inside its bounding box. */
    private fun cells(piece: Int, rot: Int): List<Cell> {
        val size = SIZES[piece]
        var result = SHAPES[piece]
        repeat(((rot % 4) + 4) % 4) {
            result = result.map { Cell(size - 1 - it.y, it.x) }
        }
        return result
    }

    /** Row-major ARGB frame: black field, grey border/ghost, coloured cells, next preview. */
    fun frame(): IntArray {
        val px = IntArray(width * height) { BLACK }
        val x0 = boardX - 1
        val x1 = boardX + boardW
        val y0 = boardY - 1
        val y1 = boardY + boardH
        for (x in x0..x1) {
            put(px, x, y0, BORDER)
            put(px, x, y1, BORDER)
        }
        for (y in y0..y1) {
            put(px, x0, y, BORDER)
            put(px, x1, y, BORDER)
        }
        for (row in 0 until rows) {
            for (col in 0 until cols) {
                val id = board[row][col]
                if (id != 0) fillCell(px, col, row, COLOURS[id])
            }
        }
        if (!gameOver) {
            val gy = ghostY()
            if (gy != pieceY) {
                for (cell in cells(activePiece, rotation)) fillCell(px, pieceX + cell.x, gy + cell.y, BORDER)
            }
        }
        val activeColour = if (gameOver) DEAD else COLOURS[activePiece]
        for (cell in cells(activePiece, rotation)) {
            fillCell(px, pieceX + cell.x, pieceY + cell.y, activeColour)
        }
        // Next piece at 1 px per cell, top-right of the board, when it fits.
        val previewX = boardX + boardW + 2
        if (previewX + SIZES[nextPiece] <= width) {
            for (cell in cells(nextPiece, 0)) {
                put(px, previewX + cell.x, boardY + cell.y, COLOURS[nextPiece])
            }
        }
        return px
    }

    private fun fillCell(px: IntArray, col: Int, row: Int, colour: Int) {
        for (dy in 0 until cellH) {
            for (dx in 0 until cellW) {
                put(px, boardX + col * cellW + dx, boardY + row * cellH + dy, colour)
            }
        }
    }

    private fun put(px: IntArray, x: Int, y: Int, colour: Int) {
        if (x in 0 until width && y in 0 until height) px[y * width + x] = colour
    }

    companion object {
        const val COLS: Int = 10
        const val MAX_ROWS: Int = 20
        const val MIN_ROWS: Int = 8
        const val TICK_MS: Long = 120L
        const val GRAVITY_START_MS: Long = 800L
        const val GRAVITY_STEP_MS: Long = 75L

        /** Points for clearing 1-4 rows at once, before the level multiplier. */
        val LINE_POINTS: IntArray = intArrayOf(0, 100, 300, 500, 800)

        // Piece ids: 1=I, 2=O, 3=T, 4=S, 5=Z, 6=J, 7=L.
        private val SIZES: IntArray = intArrayOf(0, 4, 2, 3, 3, 3, 3, 3)
        private val SHAPES: List<List<Cell>> = listOf(
            emptyList(),
            listOf(Cell(0, 1), Cell(1, 1), Cell(2, 1), Cell(3, 1)), // I
            listOf(Cell(0, 0), Cell(1, 0), Cell(0, 1), Cell(1, 1)), // O
            listOf(Cell(0, 0), Cell(1, 0), Cell(2, 0), Cell(1, 1)), // T
            listOf(Cell(1, 0), Cell(2, 0), Cell(0, 1), Cell(1, 1)), // S
            listOf(Cell(0, 0), Cell(1, 0), Cell(1, 1), Cell(2, 1)), // Z
            listOf(Cell(0, 0), Cell(0, 1), Cell(1, 1), Cell(2, 1)), // J
            listOf(Cell(2, 0), Cell(0, 1), Cell(1, 1), Cell(2, 1)), // L
        )

        val BLACK: Int = 0xFF000000.toInt()
        val BORDER: Int = 0xFF8A8A8A.toInt()
        val DEAD: Int = 0xFFB71C1C.toInt()

        /** Colour per piece id (index 0 unused). */
        val COLOURS: IntArray = intArrayOf(
            BLACK,
            0xFF00E5FF.toInt(), // I cyan
            0xFFFFFF00.toInt(), // O yellow
            0xFFD500F9.toInt(), // T magenta
            0xFF00E676.toInt(), // S green
            0xFFFF1744.toInt(), // Z red
            0xFF2979FF.toInt(), // J blue
            0xFFFF9100.toInt(), // L orange
        )
    }
}
