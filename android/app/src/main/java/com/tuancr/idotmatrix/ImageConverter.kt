package com.tuancr.idotmatrix

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import java.io.ByteArrayOutputStream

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

    fun scaleAndFlatten(
        source: Bitmap,
        width: Int,
        height: Int,
        mode: ResizeMode = ResizeMode.FIT,
        nearest: Boolean = false,
        backgroundColor: Int = Color.BLACK,
    ): Bitmap {
        val out = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(out)
        canvas.drawColor(backgroundColor)
        val filter = !nearest

        fun scaled(w: Int, h: Int): Bitmap =
            if (source.width == w && source.height == h) source
            else Bitmap.createScaledBitmap(source, w.coerceAtLeast(1), h.coerceAtLeast(1), filter)

        when (mode) {
            ResizeMode.STRETCH -> {
                val s = scaled(width, height)
                canvas.drawBitmap(s, 0f, 0f, null)
                if (s !== source) s.recycle()
            }
            ResizeMode.FIT -> {
                val factor = minOf(width.toDouble() / source.width, height.toDouble() / source.height)
                val newW = (source.width * factor).toInt().coerceIn(1, width)
                val newH = (source.height * factor).toInt().coerceIn(1, height)
                val s = scaled(newW, newH)
                canvas.drawBitmap(s, ((width - newW) / 2).toFloat(), ((height - newH) / 2).toFloat(), null)
                if (s !== source) s.recycle()
            }
            ResizeMode.FILL -> {
                val factor = maxOf(width.toDouble() / source.width, height.toDouble() / source.height)
                val newW = kotlin.math.ceil(source.width * factor).toInt().coerceAtLeast(width)
                val newH = kotlin.math.ceil(source.height * factor).toInt().coerceAtLeast(height)
                val s = scaled(newW, newH)
                canvas.drawBitmap(s, ((width - newW) / 2).toFloat(), ((height - newH) / 2).toFloat(), null)
                if (s !== source) s.recycle()
            }
        }
        return out
    }

    /** The corrected screen-size bitmap: scale, flatten, then color-balance. */
    fun correctedBitmap(
        source: Bitmap,
        width: Int,
        height: Int,
        mode: ResizeMode,
        nearest: Boolean,
        correction: ColorCorrection,
        backgroundColor: Int = Color.BLACK,
    ): Bitmap {
        val scaled = scaleAndFlatten(source, width, height, mode, nearest, backgroundColor)
        val corrected = correction.apply(scaled)
        if (corrected !== scaled) scaled.recycle()
        return corrected
    }

    fun encodePng(bitmap: Bitmap): ByteArray {
        val out = ByteArrayOutputStream()
        bitmap.compress(Bitmap.CompressFormat.PNG, 100, out)
        return out.toByteArray()
    }

    /** Raw RGB bytes, row by row — what the official app sends for photos. */
    fun bitmapToRgbBytes(bitmap: Bitmap): ByteArray {
        val width = bitmap.width
        val height = bitmap.height
        val pixels = IntArray(width * height)
        bitmap.getPixels(pixels, 0, width, 0, 0, width, height)
        val bytes = ByteArray(width * height * 3)
        for (i in pixels.indices) {
            val p = pixels[i]
            bytes[i * 3] = Color.red(p).toByte()
            bytes[i * 3 + 1] = Color.green(p).toByte()
            bytes[i * 3 + 2] = Color.blue(p).toByte()
        }
        return bytes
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
    ): ByteArray {
        val corrected = correctedBitmap(source, width, height, mode, nearest, correction)
        try {
            return if (asPng) encodePng(corrected) else bitmapToRgbBytes(corrected)
        } finally {
            corrected.recycle()
        }
    }
}
