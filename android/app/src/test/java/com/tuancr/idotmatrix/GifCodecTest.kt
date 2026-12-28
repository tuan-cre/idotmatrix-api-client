package com.tuancr.idotmatrix

import kotlin.random.Random
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class GifCodecTest {

    private class Decoded(val frames: List<IntArray>, val delays: List<Int>, val width: Int, val height: Int)

    private fun decode(data: ByteArray): Decoded {
        val frames = mutableListOf<IntArray>()
        val delays = mutableListOf<Int>()
        var size = 0 to 0
        GifDecoder.decodePixels(data) { pixels, width, height, delayMs ->
            frames.add(IntArray(pixels.size) { pixels[it] and 0xFFFFFF })
            delays.add(delayMs)
            size = width to height
            true
        }
        return Decoded(frames, delays, size.first, size.second)
    }

    /** Frames with few colors survive the palette unchanged. */
    private fun frames(count: Int, width: Int = 32, height: Int = 32): List<IntArray> {
        val random = Random(1)
        val colors = IntArray(200) { random.nextInt(0x1000000) }
        return List(count) { IntArray(width * height) { colors[random.nextInt(colors.size)] } }
    }

    @Test
    fun encodedFramesDecodeToTheSamePixels() {
        val frames = frames(3)
        val decoded = decode(GifEncoder.encodePixels(frames, 32, 32, listOf(50, 100, 250)))
        assertEquals(32 to 32, decoded.width to decoded.height)
        assertEquals(listOf(50, 100, 250), decoded.delays)
        assertEquals(frames.size, decoded.frames.size)
        frames.forEachIndexed { i, frame -> assertArrayEquals(frame, decoded.frames[i]) }
    }

    @Test
    fun largeFramesFillTheCodeTable() { // 4096 codes, then the table starts over
        val frame = frames(1, 200, 150)
        assertArrayEquals(frame[0], decode(GifEncoder.encodePixels(frame, 200, 150, listOf(100))).frames[0])
    }

    @Test
    fun readsGifsOfOtherPrograms() {
        val decoded = decode(javaClass.getResource("/pillow.gif")!!.readBytes())
        assertEquals(8, decoded.frames.size)
        assertEquals(32 to 32, decoded.width to decoded.height)
        assertTrue(decoded.delays.all { it == 100 })
    }

    @Test
    fun aGifCutOffAfterItsFirstFrameStillPlays() {
        val data = GifEncoder.encodePixels(frames(3), 32, 32, listOf(100, 100, 100))
        val decoded = decode(data.copyOf(data.size * 2 / 3))
        assertTrue(decoded.frames.size in 1..2)
    }

    @Test
    fun damagedFilesAreRefusedWithoutCrashing() {
        val data = GifEncoder.encodePixels(frames(2), 32, 32, listOf(100, 100))
        assertThrows(IllegalArgumentException::class.java) { decode("not a gif at all".toByteArray()) }
        // 65535 x 65535 does not fit an Int
        val huge = data.copyOf().also { for (i in 6..9) it[i] = -1 }
        assertThrows(IllegalArgumentException::class.java) { decode(huge) }
        val random = Random(2)
        repeat(3000) {
            val broken = data.copyOf().also { bytes ->
                repeat(1 + random.nextInt(4)) { bytes[random.nextInt(bytes.size)] = random.nextInt(256).toByte() }
            }
            try {
                decode(broken)
            } catch (_: IllegalArgumentException) {
                // the only way it may fail
            }
        }
    }

    @Test
    fun thumbnailsSkipEmptyFrames() {
        val empty = IntArray(1024) { 0xFFFFFF }
        val content = frames(1)[0]
        val gif = GifEncoder.encodePixels(listOf(empty, content, empty), 32, 32, listOf(100, 100, 100))
        assertArrayEquals(content, GifDecoder.posterPixels(gif).first.map { it and 0xFFFFFF }.toIntArray())
        // nothing better in it: the empty frame it is
        assertEquals(1024, GifDecoder.posterPixels(GifEncoder.encodePixels(listOf(empty), 32, 32, listOf(100))).first.size)
    }

    @Test
    fun framesWithoutADelayPlayAtTheUsualSpeed() {
        assertEquals(100, GifEncoder.normalizeDelayMs(0))
        assertEquals(100, GifEncoder.normalizeDelayMs(10))
        assertEquals(20, GifEncoder.normalizeDelayMs(15))
        assertEquals(70, GifEncoder.normalizeDelayMs(70))
    }
}
