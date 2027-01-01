package com.tuancr.idotmatrix

import kotlin.random.Random
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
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
    fun inputGifsUpToFourMegapixelsAreSupported() {
        assertTrue(GifDecoder.isSupportedSize(1024, 1024))
        assertTrue(GifDecoder.isSupportedSize(1280, 720))
        assertTrue(GifDecoder.isSupportedSize(1920, 1080))
        assertTrue(GifDecoder.isSupportedSize(2048, 2048))
        assertFalse(GifDecoder.isSupportedSize(3840, 2160))
        assertFalse(GifDecoder.isSupportedSize(65535, 65535))
    }

    @Test
    fun framesWithoutADelayPlayAtTheUsualSpeed() {
        assertEquals(100, GifEncoder.normalizeDelayMs(0))
        assertEquals(100, GifEncoder.normalizeDelayMs(10))
        assertEquals(20, GifEncoder.normalizeDelayMs(15))
        assertEquals(70, GifEncoder.normalizeDelayMs(70))
    }

    @Test
    fun deltaFramesDecodeToTheSamePixels() {
        // Frame 1: red top-left quadrant, frame 2: adds green bottom-right, frame 3: removes red
        val width = 32
        val height = 32
        val red = 0x00FF0000
        val green = 0x0000FF00
        val black = 0x00000000
        fun frame(blocks: List<Pair<Int, Int>>): IntArray {
            val px = IntArray(width * height) { black }
            for ((x, y) in blocks) px[y * width + x] = red
            return px
        }
        val f1 = frame(listOf(0 to 0, 1 to 0, 0 to 1, 1 to 1))
        val f2 = IntArray(width * height) { black }
        for (y in 16 until 32) for (x in 16 until 32) f2[y * width + x] = green
        val f3 = IntArray(width * height) { black } // all gone

        val data = GifEncoder.encodePixels(listOf(f1, f2, f3), width, height, listOf(50, 100, 200))
        val decoded = decode(data)

        assertEquals(3, decoded.frames.size)
        assertArrayEquals(f1, decoded.frames[0])
        assertArrayEquals(f2, decoded.frames[1])
        assertArrayEquals(f3, decoded.frames[2])
        assertEquals(listOf(50, 100, 200), decoded.delays)
    }

    @Test
    fun preserveDelaysKeepsOriginalDelayValues() {
        // GIF delays are 10 ms steps; use multiples of 10 so preservation is exact.
        val frame = IntArray(32 * 32) { 0x00FF0000 }
        val prepared = GifEncoder.prepare(listOf(frame, frame), 32, 32)

        // normal mode normalizes (<=10 ms -> 100 ms)
        val normal = prepared.assemble(listOf(0, 1), listOf(0, 30))
        val normalDecoded = decode(normal)
        assertEquals(listOf(100, 30), normalDecoded.delays)

        // preserve mode keeps as-is (in centiseconds)
        val preserved = prepared.assemble(listOf(0, 1), listOf(0, 30), preserveDelays = true)
        val preservedDecoded = decode(preserved)
        assertEquals(listOf(0, 30), preservedDecoded.delays)
    }

    @Test
    fun unchangedFrameStillConsumesItsDelay() {
        // Frame 1 draws red, frame 2 is identical: decode should show red for both frame durations.
        val frame = IntArray(32 * 32) { 0x00FF0000 }
        val data = GifEncoder.encodePixels(listOf(frame, frame), 32, 32, listOf(100, 200))
        val decoded = decode(data)
        assertEquals(2, decoded.frames.size)
        assertArrayEquals(frame, decoded.frames[0])
        assertArrayEquals(frame, decoded.frames[1])
        assertEquals(listOf(100, 200), decoded.delays)
    }

    @Test
    fun prepareAndAssembleReassemblesSubsets() {
        val width = 32
        val height = 32
        val black = IntArray(width * height) { 0 }
        val redPixel = IntArray(width * height) { 0 }.also { it[5 * width + 5] = 0x00FF0000 }
        val greenPixel = IntArray(width * height) { 0 }.also { it[10 * width + 10] = 0x0000FF00 }

        val frames = listOf(black, redPixel, greenPixel)
        val durations = listOf(50, 100, 150)

        val prepared = GifEncoder.prepare(frames, width, height)

        // Keep frames 0 and 2, dropping frame 1 and summing its delay into frame 2.
        val data = prepared.assemble(listOf(0, 2), listOf(50, 250))
        val decoded = decode(data)

        assertEquals(2, decoded.frames.size)
        assertArrayEquals(black, decoded.frames[0])
        assertArrayEquals(greenPixel, decoded.frames[1])
    }

}
