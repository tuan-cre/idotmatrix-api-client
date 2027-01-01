package com.tuancr.idotmatrix

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Test

class TextRendererTest {

    @Test
    fun separatorMatchesTheCellFormat() {
        assertArrayEquals(byteArrayOf(0x02, 0xFF.toByte(), 0xFF.toByte(), 0xFF.toByte()), TextRenderer.separator(false))
        assertArrayEquals(byteArrayOf(0x05, 0xFF.toByte(), 0xFF.toByte(), 0xFF.toByte()), TextRenderer.separator(true))
    }

    @Test
    fun smallCellIsSeparatorPlusSixteenRows() {
        val black = 0xFF000000.toInt()
        val packed = TextRenderer.packCell(IntArray(8 * 16) { black }, 8, 16, largeCells = false)
        assertEquals(4 + 16, packed.size)
        assertArrayEquals(TextRenderer.separator(false), packed.copyOfRange(0, 4))
        assertArrayEquals(ByteArray(16), packed.copyOfRange(4, 20))
    }

    @Test
    fun litPixelsUseRedChannelAndBitZeroIsLeftmost() {
        val lit = 0xFFFF0000.toInt()
        val dim = 0xFF7F0000.toInt() // red 127: not lit
        val pixels = IntArray(8 * 16) { dim }
        pixels[0] = lit // (0, 0) -> leftmost bit of the first byte
        pixels[8 * 3 + 7] = lit // (7, 3) -> rightmost bit of the fourth row
        val packed = TextRenderer.packCell(pixels, 8, 16, largeCells = false)
        assertEquals(20, packed.size)
        assertEquals(0x01, packed[4].toInt() and 0xFF) // row 0
        assertEquals(0x00, packed[4 + 1].toInt() and 0xFF)
        assertEquals(0x00, packed[4 + 2].toInt() and 0xFF)
        assertEquals(0x80, packed[4 + 3].toInt() and 0xFF) // row 3
        assertEquals(0x00, packed[4 + 4].toInt() and 0xFF)
    }

    @Test
    fun largeCellHasTwoBytesPerRow() {
        val green = 0xFF00FF00.toInt() // red = 0, so not lit
        val white = 0xFFFFFFFF.toInt()
        val pixels = IntArray(16 * 32)
        pixels[8] = white // (8, 0): first pixel of the second byte
        val packed = TextRenderer.packCell(pixels, 16, 32, largeCells = true)
        assertEquals(4 + 32 * 2, packed.size)
        assertArrayEquals(TextRenderer.separator(true), packed.copyOfRange(0, 4))
        assertEquals(0x00, packed[4].toInt() and 0xFF)
        assertEquals(0x01, packed[5].toInt() and 0xFF)
        // green-only pixel has red = 0, so it is not lit
        pixels[0] = green
        val onlyGreen = TextRenderer.packCell(pixels, 16, 32, largeCells = true)
        assertEquals(0x00, onlyGreen[4].toInt() and 0xFF)
    }

    @Test(expected = IllegalArgumentException::class)
    fun rejectsWrongCellWidth() {
        TextRenderer.packCell(IntArray(10 * 16), 10, 16, largeCells = false)
    }

    @Test(expected = IllegalArgumentException::class)
    fun rejectsWrongPixelCount() {
        TextRenderer.packCell(IntArray(8 * 15), 8, 16, largeCells = false)
    }
}
