package com.tuancr.idotmatrix

import java.io.File
import java.util.concurrent.Callable
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicInteger
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class AppLogicTest {

    @get:Rule
    val folder = TemporaryFolder()

    @Test
    fun versionsCompareByNumber() {
        assertTrue(AppUpdate.versionGreater("0.10.0", "0.9.9"))
        assertTrue(AppUpdate.versionGreater("0.8.0", "0.7.18"))
        assertTrue(AppUpdate.versionGreater("1.0", "0.9.9"))
        assertFalse(AppUpdate.versionGreater("0.8.0", "0.8.0"))
        assertFalse(AppUpdate.versionGreater("0.8", "0.8.0"))
        assertFalse(AppUpdate.versionGreater("0.7.5b", "0.7.5"))
    }

    @Test
    fun neutralCorrectionKeepsColors() {
        assertArrayEquals(intArrayOf(12, 200, 255), ColorCorrection().applyToRgb(12, 200, 255))
        assertEquals(128, ColorCorrection(blue = 0.5).applyToRgb(255, 255, 255)[2])
    }

    @Test
    fun aStrokeHasNoGaps() {
        val line = DrawingView.line(0, 0, 9, 4)
        assertEquals(0 to 0, line.first())
        assertEquals(9 to 4, line.last())
        line.zipWithNext { a, b ->
            assertTrue(kotlin.math.abs(a.first - b.first) <= 1 && kotlin.math.abs(a.second - b.second) <= 1)
        }
        assertEquals(listOf(3 to 3), DrawingView.line(3, 3, 3, 3))
    }

    @Test
    fun textIsSplitIntoWholeCharacters() {
        assertEquals(listOf("H", "i", " ", "\uD83D\uDE00"), TextRenderer.glyphs("Hi\n\uD83D\uDE00\uFE0F"))
    }

    @Test
    fun cacheConvertsOnceForSeveralWaiters() {
        val cache = MediaCache(folder.newFolder(), 1000)
        val runs = AtomicInteger()
        val pool = Executors.newFixedThreadPool(4)
        val results = pool.invokeAll(List(4) {
            Callable {
                cache.getOrPut("key") {
                    runs.incrementAndGet()
                    Thread.sleep(50)
                    byteArrayOf(1, 2)
                }
            }
        }).map { it.get() }
        pool.shutdown()
        assertEquals(1, runs.get())
        results.forEach { assertArrayEquals(byteArrayOf(1, 2), it) }
    }

    @Test
    fun aFailedConversionDoesNotBlockTheNext() {
        val cache = MediaCache(folder.newFolder(), 1000)
        assertThrows(IllegalStateException::class.java) { cache.getOrPut("key") { error("broken") } }
        assertArrayEquals(byteArrayOf(3), cache.getOrPut("key") { byteArrayOf(3) })
    }

    @Test
    fun cacheDropsTheOldestFiles() {
        val dir = folder.newFolder()
        for (i in 1..5) File(dir, "f$i").apply { writeBytes(ByteArray(100)) }.setLastModified(i * 10_000L)
        MediaCache.trim(dir, 250)
        assertEquals(setOf("f4", "f5"), dir.list()!!.toSet())
    }

    @Test
    fun cacheKeysDependOnSettingsAndContent() {
        val key = MediaCache.keyOf("gif", 32, content = byteArrayOf(1))
        assertEquals(key, MediaCache.keyOf("gif", 32, content = byteArrayOf(1)))
        assertNotEquals(key, MediaCache.keyOf("gif", 64, content = byteArrayOf(1)))
        assertNotEquals(key, MediaCache.keyOf("gif", 32, content = byteArrayOf(2)))
    }
}
