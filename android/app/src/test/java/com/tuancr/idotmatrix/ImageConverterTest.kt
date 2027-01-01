package com.tuancr.idotmatrix

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Test

class ImageConverterTest {

    @Test
    fun fitCentersAndLetterboxes() {
        // 32x16 source into 32x32: full width, half height, centered vertically.
        assertEquals(
            ImageConverter.Placement(0, 8, 32, 16),
            ImageConverter.placement(32, 16, 32, 32, ImageConverter.ResizeMode.FIT),
        )
        // Tall source into a wide screen gets pillarboxed.
        assertEquals(
            ImageConverter.Placement(8, 0, 16, 32),
            ImageConverter.placement(16, 32, 32, 32, ImageConverter.ResizeMode.FIT),
        )
        // Exact size stays put.
        assertEquals(
            ImageConverter.Placement(0, 0, 64, 64),
            ImageConverter.placement(64, 64, 64, 64, ImageConverter.ResizeMode.FIT),
        )
    }

    @Test
    fun fillCropsSymmetrically() {
        // 64x32 -> 32x32: height already fits, so no scaling; 16 px cropped on each side.
        assertEquals(
            ImageConverter.Placement(-16, 0, 64, 32),
            ImageConverter.placement(64, 32, 32, 32, ImageConverter.ResizeMode.FILL),
        )
        // Exact size needs no crop.
        assertEquals(
            ImageConverter.Placement(0, 0, 32, 32),
            ImageConverter.placement(32, 32, 32, 32, ImageConverter.ResizeMode.FILL),
        )
        // 32x16 -> 32x32: scale to 64x32, crop 16 px on each side.
        assertEquals(
            ImageConverter.Placement(-16, 0, 64, 32),
            ImageConverter.placement(32, 16, 32, 32, ImageConverter.ResizeMode.FILL),
        )
        // 16x32 -> 32x32: scale to 32x64, crop 16 px top and bottom.
        assertEquals(
            ImageConverter.Placement(0, -16, 32, 64),
            ImageConverter.placement(16, 32, 32, 32, ImageConverter.ResizeMode.FILL),
        )
    }

    @Test
    fun stretchUsesTheWholeScreen() {
        assertEquals(
            ImageConverter.Placement(0, 0, 32, 32),
            ImageConverter.placement(128, 8, 32, 32, ImageConverter.ResizeMode.STRETCH),
        )
    }

    @Test(expected = IllegalArgumentException::class)
    fun rejectsEmptyDimensions() {
        ImageConverter.placement(0, 10, 32, 32, ImageConverter.ResizeMode.FIT)
    }

    @Test
    fun rgbBytesDropsAlphaAndKeepsOrder() {
        val pixels = intArrayOf(
            0xFFFF0000.toInt(), // red
            0x8000FF80.toInt(), // translucent green/blue mix: alpha ignored
            0xFF0000FF.toInt(), // blue
        )
        assertArrayEquals(
            byteArrayOf(
                0xFF.toByte(), 0x00, 0x00,
                0x00, 0xFF.toByte(), 0x80.toByte(),
                0x00, 0x00, 0xFF.toByte(),
            ),
            ImageConverter.rgbBytes(pixels),
        )
    }

    @Test
    fun rgbBytesOfEmptyPixelsIsEmpty() {
        assertArrayEquals(ByteArray(0), ImageConverter.rgbBytes(IntArray(0)))
    }
}
