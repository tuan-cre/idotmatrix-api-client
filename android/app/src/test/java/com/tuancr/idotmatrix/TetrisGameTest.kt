package com.tuancr.idotmatrix

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.random.Random

class TetrisGameTest {

    private fun game(
        width: Int = 32,
        height: Int = 32,
        seed: Int = 1,
        pieces: List<Int>? = null,
    ) = TetrisGame(width, height, Random(seed), pieces)

    @Test
    fun initialState() {
        val g = game(pieces = listOf(2, 1, 3))
        assertEquals(10, g.cols)
        assertEquals(20, g.rows)
        assertEquals(2, g.cellW)
        assertEquals(1, g.cellH)
        assertEquals(4, g.boardX)
        assertEquals(2, g.activePiece)
        assertEquals(1, g.nextPiece)
        assertEquals(4, g.pieceX)
        assertEquals(0, g.pieceY)
        assertEquals(0, g.rotation)
        assertEquals(0, g.score)
        assertFalse(g.gameOver)
    }

    @Test
    fun gravityFallsEverySixTicksAtLevelOne() {
        val g = game(pieces = listOf(2, 2, 2))
        assertEquals(6, g.gravityEveryTicks())
        repeat(5) { g.step() }
        assertEquals(0, g.pieceY)
        g.step()
        assertEquals(1, g.pieceY)
    }

    @Test
    fun moveIsBlockedByTheWalls() {
        val g = game(pieces = listOf(2, 2, 2))
        assertEquals(4, g.pieceX)
        repeat(4) { assertTrue(g.move(-1)) }
        assertEquals(0, g.pieceX)
        assertFalse(g.move(-1))
        assertEquals(0, g.pieceX)
        assertTrue(g.move(1))
        assertEquals(1, g.pieceX)
    }

    @Test
    fun fourRotationsReturnToTheStart() {
        val g = game(pieces = listOf(3, 3, 3))
        repeat(4) { assertTrue(g.rotate()) }
        assertEquals(0, g.rotation)
        assertEquals(3, g.pieceX)
    }

    @Test
    fun rotationNearWallKicksSideways() {
        val g = game(pieces = listOf(1, 1, 1))
        assertTrue(g.rotate()) // I is vertical now, occupying column pieceX + 2
        repeat(10) { g.move(1) }
        assertEquals(7, g.pieceX)
        assertTrue(g.rotate()) // horizontal again: only fits after a -1 kick
        assertEquals(2, g.rotation)
        assertEquals(6, g.pieceX)
    }

    @Test
    fun softDropMovesDownAndScoresPerCell() {
        val g = game(pieces = listOf(2, 2, 2))
        g.softDrop()
        assertEquals(1, g.pieceY)
        assertEquals(1, g.score)
        g.softDrop()
        assertEquals(2, g.pieceY)
        assertEquals(2, g.score)
    }

    @Test
    fun hardDropLocksPieceAndSpawnsNext() {
        val g = game(pieces = listOf(2, 2, 2))
        g.hardDrop()
        assertEquals(36, g.score) // 18 cells fallen x 2 points
        assertEquals(2, g.board[18][4])
        assertEquals(2, g.board[19][5])
        assertEquals(2, g.activePiece)
        assertEquals(0, g.pieceY)
    }

    @Test
    fun ghostYIsTheLandingRow() {
        val g = game(pieces = listOf(2, 2, 2))
        assertEquals(18, g.ghostY())
        g.move(1)
        assertEquals(18, g.ghostY())
    }

    @Test
    fun clearingOneLineScoresAndShiftsRowsDown() {
        val g = game(pieces = listOf(1, 2, 2, 2))
        for (col in 1 until 10) g.board[19][col] = 5
        assertTrue(g.rotate()) // I vertical, occupies column pieceX + 2
        while (g.move(-1)) {
            // slide to the left wall: pieceX stops at -2, cells in column 0
        }
        assertEquals(-2, g.pieceX)
        g.hardDrop()
        assertEquals(1, g.lines)
        assertEquals(132, g.score) // 16 cells x 2 for the drop + 100 for the line
        assertEquals(1, g.level)
        assertEquals(0, g.board[19][1]) // the completed row is gone
        assertEquals(1, g.board[19][0]) // the I cells above it shifted down
        assertEquals(2, g.activePiece)
    }

    @Test
    fun gameOverWhenTheSpawnAreaIsBlocked() {
        val g = game(pieces = listOf(2, 2, 2))
        for (row in 0..2) {
            g.board[row][4] = 3
            g.board[row][5] = 3
        }
        g.hardDrop() // locks in place, then the next O cannot spawn
        assertTrue(g.gameOver)
        val pieceY = g.pieceY
        g.step()
        assertEquals(pieceY, g.pieceY)
    }

    @Test
    fun frameHasBorderGhostActivePieceAndNextPreview() {
        val g = game(pieces = listOf(1, 2))
        val frame = g.frame()
        assertEquals(32 * 32, frame.size)
        // Grey border around the board.
        assertEquals(TetrisGame.BORDER, frame[(g.boardY - 1) * 32 + (g.boardX - 1)])
        // Active I piece (cyan), first cell at board col 3, row 1.
        assertEquals(TetrisGame.COLOURS[1], frame[(g.boardY + 1) * 32 + (g.boardX + 3 * g.cellW)])
        // Ghost I piece (grey) on the landing row.
        assertEquals(TetrisGame.BORDER, frame[(g.boardY + 19) * 32 + (g.boardX + 3 * g.cellW)])
        // Next piece (O, yellow) previewed top-right at 1 px per cell.
        val previewX = g.boardX + g.boardW + 2
        assertEquals(TetrisGame.COLOURS[2], frame[g.boardY * 32 + previewX])
    }

    @Test
    fun smallPanelShrinksTheBoardInsteadOfOverflowing() {
        val g = game(width = 16, height = 16, pieces = listOf(2, 2))
        assertEquals(1, g.cellW)
        assertEquals(12, g.rows)
        assertEquals(16 * 16, g.frame().size)
    }
}
