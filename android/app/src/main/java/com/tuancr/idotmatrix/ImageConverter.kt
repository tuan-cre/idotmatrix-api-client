package com.tuancr.idotmatrix

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Rect
import java.io.ByteArrayOutputStream
import kotlin.math.roundToInt

/**
 * Turns a picked picture into exactly the bytes the panel needs, mirroring
 * `ImageModule._load_image_and_adapt_to_canvas` in the Python library:
 *
 * 1. scale to the screen size (fit / fill+crop / stretch; nearest-neighbour for pixel art,
 *    bilinear for photos) — the device itself does not resize, it crops to the top-left;
 * 2. flatten transparency onto the background color (black by default);
 * 3. apply the [ColorCorrection] (the color balancing);
 * 4. encode as a PNG of the screen size, or as raw RGB rows.
 *
 * The data is then wrapped into upload packets by [Protocol.createStaticImagePackets].
 */
object ImageConverter {

    enum class ResizeMode { FIT, FILL, STRETCH }

    /** Crop area in source-image fractions (0..1), applied before scaling, balance and encoding. */
    data class CropRect(val left: Float, val top: Float, val right: Float, val bottom: Float) {
        val isFull: Boolean get() = left <= 0f && top <= 0f && right >= 1f && bottom >= 1f

        fun normalized(): CropRect {
            val l = left.coerceIn(0f, 1f)
            val t = top.coerceIn(0f, 1f)
            val r = right.coerceIn(0f, 1f)
            val b = bottom.coerceIn(0f, 1f)
            return CropRect(minOf(l, r), minOf(t, b), maxOf(l, r), maxOf(t, b))
        }

        /** The source pixels selected by this crop; always at least 1x1 inside the source. */
        fun pixelRect(sourceWidth: Int, sourceHeight: Int): PixelRect {
            require(sourceWidth > 0 && sourceHeight > 0) { "sizes must be positive" }
            val c = normalized()
            val l = (c.left * sourceWidth).roundToInt().coerceIn(0, sourceWidth - 1)
            val t = (c.top * sourceHeight).roundToInt().coerceIn(0, sourceHeight - 1)
            val r = (c.right * sourceWidth).roundToInt().coerceIn(l + 1, sourceWidth)
            val b = (c.bottom * sourceHeight).roundToInt().coerceIn(t + 1, sourceHeight)
            return PixelRect(l, t, r, b)
        }

        companion object {
            val FULL = CropRect(0f, 0f, 1f, 1f)
        }
    }

    data class PixelRect(val left: Int, val top: Int, val right: Int, val bottom: Int) {
        val width: Int get() = right - left
        val height: Int get() = bottom - top
    }

    /** Where the scaled source is drawn on the screen-size canvas; offsets can be negative (FILL crops). */
    data class Placement(val x: Int, val y: Int, val width: Int, val height: Int)

    /** Pure geometry of FIT / FILL / STRETCH, shared by the canvas code and unit tests. */
    fun placement(sourceWidth: Int, sourceHeight: Int, width: Int, height: Int, mode: ResizeMode): Placement {
        require(sourceWidth > 0 && sourceHeight > 0 && width > 0 && height > 0) { "sizes must be positive" }
        return when (mode) {
            ResizeMode.STRETCH -> Placement(0, 0, width, height)
            ResizeMode.FIT -> {
                val factor = minOf(width.toDouble() / sourceWidth, height.toDouble() / sourceHeight)
                val newW = (sourceWidth * factor).toInt().coerceIn(1, width)
                val newH = (sourceHeight * factor).toInt().coerceIn(1, height)
                Placement((width - newW) / 2, (height - newH) / 2, newW, newH)
            }
            ResizeMode.FILL -> {
                val factor = maxOf(width.toDouble() / sourceWidth, height.toDouble() / sourceHeight)
                val newW = kotlin.math.ceil(sourceWidth * factor).toInt().coerceAtLeast(width)
                val newH = kotlin.math.ceil(sourceHeight * factor).toInt().coerceAtLeast(height)
                Placement((width - newW) / 2, (height - newH) / 2, newW, newH)
            }
        }
    }

    fun scaleAndFlatten(
        source: Bitmap,
        width: Int,
        height: Int,
        mode: ResizeMode = ResizeMode.FIT,
        nearest: Boolean = false,
        backgroundColor: Int = Color.BLACK,
        crop: CropRect = CropRect.FULL,
    ): Bitmap {
        val out = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(out)
        canvas.drawColor(backgroundColor)
        val src = crop.pixelRect(source.width, source.height)
        val place = placement(src.width, src.height, width, height, mode)
        val paint = Paint().apply {
            isFilterBitmap = !nearest
            isAntiAlias = false
        }
        // Crop happens here, before scaling, color balance and encoding.
        canvas.drawBitmap(
            source,
            Rect(src.left, src.top, src.right, src.bottom),
            Rect(place.x, place.y, place.x + place.width, place.y + place.height),
            paint,
        )
        return out
    }

    /** The corrected screen-size bitmap: crop, scale, flatten, then color-balance. */
    fun correctedBitmap(
        source: Bitmap,
        width: Int,
        height: Int,
        mode: ResizeMode,
        nearest: Boolean,
        correction: ColorCorrection,
        backgroundColor: Int = Color.BLACK,
        crop: CropRect = CropRect.FULL,
    ): Bitmap {
        val scaled = scaleAndFlatten(source, width, height, mode, nearest, backgroundColor, crop)
        val corrected = correction.apply(scaled)
        if (corrected !== scaled) scaled.recycle()
        return corrected
    }

    fun encodePng(bitmap: Bitmap): ByteArray {
        val out = ByteArrayOutputStream()
        bitmap.compress(Bitmap.CompressFormat.PNG, 100, out)
        return out.toByteArray()
    }

    /** ARGB pixels to raw RGB triples, row by row; ignores alpha. Pure Kotlin, unit-testable. */
    fun rgbBytes(pixels: IntArray): ByteArray {
        val bytes = ByteArray(pixels.size * 3)
        for (i in pixels.indices) {
            val p = pixels[i]
            bytes[i * 3] = ((p shr 16) and 0xFF).toByte()
            bytes[i * 3 + 1] = ((p shr 8) and 0xFF).toByte()
            bytes[i * 3 + 2] = (p and 0xFF).toByte()
        }
        return bytes
    }

    /** Raw RGB bytes, row by row — what the official app sends for photos. */
    fun bitmapToRgbBytes(bitmap: Bitmap): ByteArray {
        val width = bitmap.width
        val height = bitmap.height
        val pixels = IntArray(width * height)
        bitmap.getPixels(pixels, 0, width, 0, 0, width, height)
        return rgbBytes(pixels)
    }

    /** Full conversion used both for the preview (as a bitmap) and for the upload (as bytes). */
    fun convert(
        source: Bitmap,
        width: Int,
        height: Int,
        mode: ResizeMode,
        nearest: Boolean,
        correction: ColorCorrection,
        asPng: Boolean,
        crop: CropRect = CropRect.FULL,
    ): ByteArray {
        val corrected = correctedBitmap(source, width, height, mode, nearest, correction, crop = crop)
        try {
            return if (asPng) encodePng(corrected) else bitmapToRgbBytes(corrected)
        } finally {
            corrected.recycle()
        }
    }
}
