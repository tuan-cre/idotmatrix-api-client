package com.tuancr.idotmatrix

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.random.Random

class SnakeGameTest {

    private fun game(seed: Int = 1, food: SnakeGame.Point? = null) =
        SnakeGame(16, 16, Random(seed), food)

    @Test
    fun initialState() {
        val g = game()
        assertEquals(4, g.body.size)
        assertEquals(SnakeGame.Direction.RIGHT, g.direction)
        assertTrue(g.alive)
        assertEquals(0, g.score)
        assertTrue(g.food.x in 1 until g.width - 1)
        assertTrue(g.food.y in 1 until g.height - 1)
        assertFalse(g.food in g.body)
    }

    @Test
    fun stepMovesHeadAndDropsTail() {
        val g = game()
        val tail = g.body.last()
        val neck = g.body[1]
        g.step()
        assertEquals(4, g.body.size)
        assertEquals(neck.x + 2, g.body.first().x) // two cells ahead of the old neck
        assertFalse(tail in g.body)
    }

    @Test
    fun reversingIsIgnored() {
        val g = game()
        g.queueDirection(SnakeGame.Direction.LEFT) // opposite of travel
        g.step()
        assertEquals(SnakeGame.Direction.RIGHT, g.direction)
    }

    @Test
    fun queuedTurnsApplyOnePerTick() {
        val g = game()
        g.queueDirection(SnakeGame.Direction.UP)
        g.queueDirection(SnakeGame.Direction.LEFT)
        g.step()
        assertEquals(SnakeGame.Direction.UP, g.direction)
        assertTrue(g.alive)
        g.step()
        assertEquals(SnakeGame.Direction.LEFT, g.direction)
        assertTrue(g.alive)
    }

    @Test
    fun eatingGrowsAndScores() {
        val head = SnakeGame.Point(8, 8)
        val g = game(food = SnakeGame.Point(head.x + 1, head.y))
        g.step()
        assertEquals(1, g.score)
        assertEquals(5, g.body.size)
        assertEquals(SnakeGame.Point(9, 8), g.body.first())
        assertFalse(g.food in g.body)
        assertEquals(146L, g.tickMs())
    }

    @Test
    fun borderIsLethal() {
        val g = game(food = SnakeGame.Point(1, 1))
        // Head starts at x=8 moving right; x=14 is the last playable column.
        repeat(6) { g.step() }
        assertTrue(g.alive)
        assertEquals(14, g.body.first().x)
        g.step()
        assertFalse(g.alive)
    }

    @Test
    fun frameHasBorderFoodAndHead() {
        val g = game(food = SnakeGame.Point(3, 3))
        val frame = g.frame()
        assertEquals(16 * 16, frame.size)
        assertEquals(SnakeGame.BORDER, frame[0]) // top-left corner
        assertEquals(SnakeGame.FOOD, frame[3 * 16 + 3])
        assertEquals(SnakeGame.HEAD, frame[8 * 16 + 8])
        assertEquals(SnakeGame.BODY, frame[8 * 16 + 7])
        assertEquals(SnakeGame.BLACK, frame[5 * 16 + 5])
    }

    @Test
    fun diffGroupsChangedPixelsByColour() {
        val w = 4
        val h = 4
        val red = 0xFFFF0000.toInt()
        val green = 0xFF00FF00.toInt()
        val black = 0xFF000000.toInt()
        val prev = IntArray(w * h) { black }
        val next = prev.copyOf()
        next[1 * w + 1] = red
        next[1 * w + 2] = red
        next[2 * w + 1] = green

        val diff = GameDiff.diff(prev, next, w, h)
        assertEquals(2, diff.size)
        assertEquals(listOf(1 to 1, 2 to 1), diff[red])
        assertEquals(listOf(1 to 2), diff[green])

        // Erasing is just a change to black.
        val erased = GameDiff.diff(next, prev, w, h)
        assertEquals(listOf(1 to 1, 2 to 1, 1 to 2), erased[black])

        assertTrue(GameDiff.diff(next, next.copyOf(), w, h).isEmpty())
        assertEquals(w * h, GameDiff.diff(null, next, w, h).values.sumOf { it.size })
    }
}
