package com.tuancr.idotmatrix

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class GameDiffTest {

    private val red = 0xFFFF0000.toInt()
    private val green = 0xFF00FF00.toInt()
    private val blue = 0xFF0000FF.toInt()
    private val black = 0xFF000000.toInt()

    @Test
    fun nullBaselineDiffsTheWholeFrame() {
        val frame = intArrayOf(
            black, red, red,
            green, black, blue,
        )
        val diff = GameDiff.diff(null, frame, 3, 2)
        // Row-major grouping by colour; coordinates are (x, y).
        assertEquals(listOf(black, red, green, blue), diff.keys.toList())
        assertEquals(listOf(0 to 0, 1 to 1), diff.getValue(black))
        assertEquals(listOf(1 to 0, 2 to 0), diff.getValue(red))
        assertEquals(listOf(0 to 1), diff.getValue(green))
        assertEquals(listOf(2 to 1), diff.getValue(blue))
    }

    @Test
    fun onlyChangedPixelsAreSentAndEraseBecomesBlack() {
        val previous = intArrayOf(
            red, green, blue,
            black, red, green,
        )
        val next = intArrayOf(
            red, black, blue, // green erased -> black
            black, red, red, // green -> red
        )
        val diff = GameDiff.diff(previous, next, 3, 2)
        assertEquals(setOf(black, red), diff.keys)
        assertEquals(listOf(1 to 0), diff.getValue(black))
        assertEquals(listOf(2 to 1), diff.getValue(red))
    }

    @Test
    fun identicalFramesProduceNoCommands() {
        val frame = intArrayOf(red, green, blue, black)
        assertTrue(GameDiff.diff(frame.copyOf(), frame, 2, 2).isEmpty())
    }

    @Test(expected = IllegalArgumentException::class)
    fun rejectsFrameOfWrongSize() {
        GameDiff.diff(null, IntArray(5), 3, 2)
    }

    @Test(expected = IllegalArgumentException::class)
    fun rejectsPreviousFrameOfWrongSize() {
        GameDiff.diff(IntArray(5), IntArray(6), 3, 2)
    }

    @Test
    fun liveFrameStateClearsOnStartThenDiffsAndResyncsAfterFailure() {
        val state = LiveFrameState()
        assertFalse(state.everSent)

        // Fresh game: ask for a fullscreen clear and diff against black.
        val first = state.begin(4, black)
        assertTrue(first.clear)
        assertArrayEquals(IntArray(4) { black }, first.baseline)

        // A failed first frame drops the baseline but does not keep asking for a clear:
        // the next frame is a full-frame resync (null baseline, no clear command).
        state.onFailed()
        val retry = state.begin(4, black)
        assertFalse(retry.clear)
        assertNull(retry.baseline)

        // The retry is acknowledged: next frame diffs against it, no clear.
        val sent = intArrayOf(red, black, black, green)
        state.onSent(sent)
        assertTrue(state.everSent)
        val second = state.begin(4, black)
        assertFalse(second.clear)
        assertArrayEquals(sent, second.baseline)

        // A later failure discards the baseline but does not clear the screen.
        state.onFailed()
        val resync = state.begin(4, black)
        assertFalse(resync.clear)
        assertNull(resync.baseline)

        // New game resets everything.
        state.reset()
        assertFalse(state.everSent)
        val fresh = state.begin(4, black)
        assertTrue(fresh.clear)
        assertArrayEquals(IntArray(4) { black }, fresh.baseline)
    }
}
