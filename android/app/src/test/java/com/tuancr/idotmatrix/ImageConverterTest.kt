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

    @Test
    fun cropRectMapsFractionsToSourcePixels() {
        val crop = ImageConverter.CropRect(0.25f, 0.5f, 0.75f, 1f)
        assertEquals(ImageConverter.PixelRect(25, 40, 75, 80), crop.pixelRect(100, 80))
        val full = ImageConverter.CropRect.FULL.pixelRect(640, 480)
        assertEquals(ImageConverter.PixelRect(0, 0, 640, 480), full)
        assertEquals(640, full.width)
        assertEquals(480, full.height)
    }

    @Test
    fun cropRectClampsAndAlwaysKeepsAtLeastOnePixel() {
        val clamped = ImageConverter.CropRect(-0.2f, 0.8f, 1.4f, 0.1f).normalized()
        assertEquals(ImageConverter.CropRect(0f, 0.1f, 1f, 0.8f), clamped)
        val tiny = ImageConverter.CropRect(0.5f, 0.5f, 0.5f, 0.5f).pixelRect(32, 16)
        assertEquals(ImageConverter.PixelRect(16, 8, 17, 9), tiny)
        val almostFull = ImageConverter.CropRect(0.99f, 0.99f, 1f, 1f).pixelRect(32, 32)
        assertEquals(ImageConverter.PixelRect(31, 31, 32, 32), almostFull)
    }

    @Test
    fun cropAspectPresetsIncludeSquareAndCommonRatios() {
        assertEquals(
            listOf("Free", "1:1", "4:3", "3:4", "16:9", "9:16"),
            ImageConverter.CropAspect.values().map { it.label },
        )
        assertEquals(1f, ImageConverter.CropAspect.SQUARE.ratio)
        assertEquals(null, ImageConverter.CropAspect.FREE.ratio)
        assertEquals(4f / 3f, ImageConverter.CropAspect.FOUR_THREE.ratio)
        assertEquals(9f / 16f, ImageConverter.CropAspect.NINE_SIXTEEN.ratio)
    }

    @Test
    fun fittedToAspectCentersTheLargestRectangle() {
        val wideSquare = ImageConverter.CropRect.FULL.fittedToAspect(
            ImageConverter.CropAspect.SQUARE, 100, 50,
        )
        assertEquals(ImageConverter.CropRect(0.25f, 0f, 0.75f, 1f), wideSquare)
        assertEquals(ImageConverter.PixelRect(25, 0, 75, 50), wideSquare.pixelRect(100, 50))

        val tallSquare = ImageConverter.CropRect.FULL.fittedToAspect(
            ImageConverter.CropAspect.SQUARE, 50, 100,
        )
        assertEquals(ImageConverter.PixelRect(0, 25, 50, 75), tallSquare.pixelRect(50, 100))

        val wide169 = ImageConverter.CropRect.FULL.fittedToAspect(
            ImageConverter.CropAspect.SIXTEEN_NINE, 100, 100,
        )
        assertEquals(0f, wide169.left, 1e-4f)
        assertEquals(1f, wide169.right, 1e-4f)
        assertEquals(0.21875f, wide169.top, 1e-4f)
        assertEquals(0.78125f, wide169.bottom, 1e-4f)

        val wide43 = ImageConverter.CropRect.FULL.fittedToAspect(
            ImageConverter.CropAspect.FOUR_THREE, 200, 100,
        )
        assertEquals(0.1666667f, wide43.left, 1e-4f)
        assertEquals(0.8333333f, wide43.right, 1e-4f)
        assertEquals(0f, wide43.top, 1e-4f)
        assertEquals(1f, wide43.bottom, 1e-4f)
    }

    @Test
    fun fittedToAspectPreservesCropCenterWhenItFits() {
        val offCenter = ImageConverter.CropRect(0.5f, 0.2f, 0.7f, 0.4f)
        val fitted = offCenter.fittedToAspect(ImageConverter.CropAspect.SQUARE, 200, 100)
        // 100px tall square is 0.5 wide: centered on x=0.6 -> 0.35..0.85, full height.
        assertEquals(0.35f, fitted.left, 1e-4f)
        assertEquals(0.85f, fitted.right, 1e-4f)
        assertEquals(0f, fitted.top, 1e-4f)
        assertEquals(1f, fitted.bottom, 1e-4f)
    }

    @Test
    fun aspectMatchDetectsPresetsAndFallsBackToFree() {
        for (aspect in listOf(
            ImageConverter.CropAspect.SQUARE,
            ImageConverter.CropAspect.FOUR_THREE,
            ImageConverter.CropAspect.THREE_FOUR,
            ImageConverter.CropAspect.SIXTEEN_NINE,
            ImageConverter.CropAspect.NINE_SIXTEEN,
        )) {
            val crop = ImageConverter.CropRect.FULL.fittedToAspect(aspect, 640, 480)
            assertEquals(aspect, ImageConverter.CropAspect.match(crop, 640, 480))
        }
        assertEquals(
            ImageConverter.CropAspect.FREE,
            ImageConverter.CropAspect.match(ImageConverter.CropRect(0.1f, 0.1f, 0.5f, 0.5f), 200, 100),
        )
    }

    @Test
    fun resizingWithAspectKeepsRatioAnchoredAtOppositeCorner() {
        val aspect = ImageConverter.CropAspect.SQUARE
        val start = ImageConverter.CropRect.FULL.fittedToAspect(aspect, 200, 100) // 100x100 at x 50..150
        val shrunk = start.resizedWithAspect(
            ImageConverter.CropCorner.BOTTOM_RIGHT, -20f, 0f, 200, 100, aspect,
        )
        assertEquals(50f, shrunk.left * 200f, 1e-3f)
        assertEquals(0f, shrunk.top * 100f, 1e-3f)
        assertEquals(130f, shrunk.right * 200f, 1e-3f)
        assertEquals(80f, shrunk.bottom * 100f, 1e-3f)
        assertEquals(80, shrunk.pixelRect(200, 100).width)
        assertEquals(80, shrunk.pixelRect(200, 100).height)

        // Vertical-only drag follows the vertical axis and derives width from the ratio.
        val vertical = start.resizedWithAspect(
            ImageConverter.CropCorner.BOTTOM_RIGHT, 0f, -10f, 200, 100, aspect,
        )
        assertEquals(50f, vertical.left * 200f, 1e-3f)
        assertEquals(140f, vertical.right * 200f, 1e-3f)
        assertEquals(0f, vertical.top * 100f, 1e-3f)
        assertEquals(90f, vertical.bottom * 100f, 1e-3f)

        // Trying to drag past the image edge clamps to the largest possible square.
        val clamped = start.resizedWithAspect(
            ImageConverter.CropCorner.BOTTOM_RIGHT, 500f, 500f, 200, 100, aspect,
        )
        assertEquals(start, clamped)

        // Dragging top-left anchors the bottom-right and keeps 4:3.
        val fourThree = ImageConverter.CropAspect.FOUR_THREE
        val hd = ImageConverter.CropRect.FULL.fittedToAspect(fourThree, 100, 100) // 100x75 at y 12.5..87.5
        val resized = hd.resizedWithAspect(
            ImageConverter.CropCorner.TOP_LEFT, 20f, 0f, 100, 100, fourThree,
        )
        assertEquals(20f, resized.left * 100f, 1e-3f)
        assertEquals(27.5f, resized.top * 100f, 1e-3f)
        assertEquals(100f, resized.right * 100f, 1e-3f)
        assertEquals(87.5f, resized.bottom * 100f, 1e-3f)

        // Minimum size is enforced without breaking the ratio.
        val tiny = start.resizedWithAspect(
            ImageConverter.CropCorner.BOTTOM_RIGHT, -10000f, -10000f, 200, 100, aspect,
        )
        val tinyPx = tiny.pixelRect(200, 100)
        assertEquals(10, tinyPx.width)
        assertEquals(10, tinyPx.height)
    }

    @Test
    fun resizingWithFreeAspectLeavesTheCropUnchanged() {
        val start = ImageConverter.CropRect(0.1f, 0.2f, 0.7f, 0.8f)
        assertEquals(
            start,
            start.resizedWithAspect(
                ImageConverter.CropCorner.BOTTOM_RIGHT, 40f, -30f, 100, 100,
                ImageConverter.CropAspect.FREE,
            ),
        )
    }
}
