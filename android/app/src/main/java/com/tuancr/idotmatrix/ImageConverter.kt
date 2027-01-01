package com.tuancr.idotmatrix

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Rect
import java.io.ByteArrayOutputStream
import kotlin.math.abs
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

        /** Largest crop centred as close as possible to this crop's centre with [aspect]'s pixel ratio. */
        fun fittedToAspect(aspect: CropAspect, sourceWidth: Int, sourceHeight: Int): CropRect {
            require(sourceWidth > 0 && sourceHeight > 0) { "sizes must be positive" }
            val ratio = aspect.ratio ?: return normalized()
            val imageRatio = sourceWidth.toFloat() / sourceHeight
            val w: Float
            val h: Float
            if (imageRatio >= ratio) {
                h = 1f
                w = (ratio * sourceHeight / sourceWidth).coerceIn(1e-6f, 1f)
            } else {
                w = 1f
                h = (sourceWidth / ratio / sourceHeight).coerceIn(1e-6f, 1f)
            }
            val c = normalized()
            val cx = (c.left + c.right) / 2f
            val cy = (c.top + c.bottom) / 2f
            val l = (cx - w / 2f).coerceIn(0f, 1f - w)
            val t = (cy - h / 2f).coerceIn(0f, 1f - h)
            return CropRect(l, t, l + w, t + h)
        }

        /**
         * Resize by [corner] to keep [aspect]'s pixel ratio, anchored on the opposite corner.
         * [dragXPixels]/[dragYPixels] are the pointer movement in source pixels.
         */
        fun resizedWithAspect(
            corner: CropCorner,
            dragXPixels: Float,
            dragYPixels: Float,
            sourceWidth: Int,
            sourceHeight: Int,
            aspect: CropAspect,
        ): CropRect {
            require(sourceWidth > 0 && sourceHeight > 0) { "sizes must be positive" }
            val ratio = aspect.ratio ?: return normalized()
            val c = normalized()
            val l = c.left * sourceWidth
            val t = c.top * sourceHeight
            val r = c.right * sourceWidth
            val b = c.bottom * sourceHeight
            val anchorX = if (corner == CropCorner.TOP_LEFT || corner == CropCorner.BOTTOM_LEFT) r else l
            val anchorY = if (corner == CropCorner.TOP_LEFT || corner == CropCorner.TOP_RIGHT) b else t
            val sx = if (corner == CropCorner.TOP_LEFT || corner == CropCorner.BOTTOM_LEFT) -1f else 1f
            val sy = if (corner == CropCorner.TOP_LEFT || corner == CropCorner.TOP_RIGHT) -1f else 1f
            val signedW = dragXPixels * sx
            val signedH = dragYPixels * sy
            // Follow whichever axis the finger moved most, then derive the other from the ratio.
            val desiredW = if (abs(signedW) >= abs(signedH * ratio)) {
                (r - l) + signedW
            } else {
                ((b - t) + signedH) * ratio
            }
            val availW = if (sx > 0f) sourceWidth - anchorX else anchorX
            val availH = if (sy > 0f) sourceHeight - anchorY else anchorY
            val maxW = minOf(availW, availH * ratio).coerceAtLeast(1f)
            val minW = minOf(
                maxW,
                maxOf(MIN_CROP_FRACTION * sourceWidth, MIN_CROP_FRACTION * sourceHeight * ratio, 1f),
            )
            val newW = desiredW.coerceIn(minW, maxW)
            val newH = newW / ratio
            val draggedX = anchorX + sx * newW
            val draggedY = anchorY + sy * newH
            return CropRect(
                minOf(anchorX, draggedX) / sourceWidth,
                minOf(anchorY, draggedY) / sourceHeight,
                maxOf(anchorX, draggedX) / sourceWidth,
                maxOf(anchorY, draggedY) / sourceHeight,
            ).normalized()
        }

        companion object {
            const val MIN_CROP_FRACTION = 0.05f
            val FULL = CropRect(0f, 0f, 1f, 1f)
        }
    }

    /** Aspect-ratio presets offered by the crop dialog; [ratio] is pixel width / pixel height. */
    enum class CropAspect(val label: String, val ratio: Float?) {
        FREE("Free", null),
        SQUARE("1:1", 1f),
        FOUR_THREE("4:3", 4f / 3f),
        THREE_FOUR("3:4", 3f / 4f),
        SIXTEEN_NINE("16:9", 16f / 9f),
        NINE_SIXTEEN("9:16", 9f / 16f);

        companion object {
            /** True when [crop]'s selected pixels already have [aspect]'s ratio (small rounding tolerance). */
            fun matches(crop: CropRect, aspect: CropAspect, sourceWidth: Int, sourceHeight: Int): Boolean {
                require(sourceWidth > 0 && sourceHeight > 0) { "sizes must be positive" }
                val target = aspect.ratio ?: return true
                val c = crop.normalized()
                val w = (c.right - c.left) * sourceWidth
                val h = (c.bottom - c.top) * sourceHeight
                if (w <= 0f || h <= 0f) return false
                return abs(w / h - target) <= 0.002f * target
            }

            /** The matching preset for [crop], or [FREE] when it has no fixed aspect ratio. */
            fun match(crop: CropRect, sourceWidth: Int, sourceHeight: Int): CropAspect =
                values().firstOrNull { it.ratio != null && matches(crop, it, sourceWidth, sourceHeight) } ?: FREE
        }
    }

    enum class CropCorner { TOP_LEFT, TOP_RIGHT, BOTTOM_LEFT, BOTTOM_RIGHT }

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
