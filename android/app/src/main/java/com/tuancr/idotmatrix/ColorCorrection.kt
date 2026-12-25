package com.tuancr.idotmatrix

import android.graphics.Bitmap

/**
 * Adjusts pictures/animations before they are sent to the display — the Android port of
 * `idotmatrix/util/color_correction.py`.
 *
 * The panels are cheap RGB LED matrices and their white often looks blue. Lowering [blue]
 * (or raising [red]/[green]) warms the colors so white looks neutral. 1.0 leaves a value
 * unchanged, 0.5 halves it. The order matches the Python version: saturation, then contrast,
 * then the per-channel gains, applied after scaling and before any palette reduction.
 *
 * In the app these are shown as percentages (100 = unchanged), per device, because every
 * panel unit differs a bit.
 */
data class ColorCorrection(
    val red: Double = 1.0,
    val green: Double = 1.0,
    val blue: Double = 1.0,
    val saturation: Double = 1.0,
    val contrast: Double = 1.0,
) {
    init {
        val factors = listOf(
            "red" to red, "green" to green, "blue" to blue,
            "saturation" to saturation, "contrast" to contrast,
        )
        for ((name, value) in factors) {
            require(value.isFinite() && value >= 0.0) { "$name must be a finite number >= 0, got $value" }
        }
    }

    val isIdentity: Boolean
        get() = red == 1.0 && green == 1.0 && blue == 1.0 &&
            saturation == 1.0 && contrast == 1.0

    /** Applies the correction to every pixel of [source]; returns [source] itself if identity. */
    fun apply(source: Bitmap): Bitmap {
        if (isIdentity) return source
        val width = source.width
        val height = source.height
        val pixels = IntArray(width * height)
        source.getPixels(pixels, 0, width, 0, 0, width, height)

        // Contrast in PIL is centred on the mean luminance of the whole image.
        val meanLuminance: Int = if (contrast != 1.0) {
            var sum = 0L
            for (p in pixels) sum += luminance(redOf(p), greenOf(p), blueOf(p))
            (sum / pixels.size).toInt()
        } else 0

        val contrastLut = IntArray(256) { clamp255(((it - meanLuminance) * contrast + meanLuminance).roundToInt()) }
        val redLut = IntArray(256) { clamp255((it * red).roundToInt()) }
        val greenLut = IntArray(256) { clamp255((it * green).roundToInt()) }
        val blueLut = IntArray(256) { clamp255((it * blue).roundToInt()) }

        for (i in pixels.indices) {
            val p = pixels[i]
            var r = redOf(p)
            var g = greenOf(p)
            var b = blueOf(p)

            if (saturation != 1.0) {
                val gray = luminance(r, g, b)
                r = clamp255((gray + (r - gray) * saturation).roundToInt())
                g = clamp255((gray + (g - gray) * saturation).roundToInt())
                b = clamp255((gray + (b - gray) * saturation).roundToInt())
            }
            if (contrast != 1.0) {
                r = contrastLut[r]; g = contrastLut[g]; b = contrastLut[b]
            }
            if (red != 1.0 || green != 1.0 || blue != 1.0) {
                r = redLut[r]; g = greenLut[g]; b = blueLut[b]
            }
            pixels[i] = (0xFF shl 24) or (r shl 16) or (g shl 8) or b
        }

        val out = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
        out.setPixels(pixels, 0, width, 0, 0, width, height)
        return out
    }

    /**
     * Corrects a single color (e.g. for the fullscreen-color command). Contrast is centred on
     * mid-gray here instead of an image mean — there is no image.
     */
    fun applyToRgb(rIn: Int, gIn: Int, bIn: Int): IntArray {
        if (isIdentity) return intArrayOf(rIn, gIn, bIn)
        var r = rIn; var g = gIn; var b = bIn
        if (saturation != 1.0) {
            val gray = luminance(r, g, b)
            r = clamp255((gray + (r - gray) * saturation).roundToInt())
            g = clamp255((gray + (g - gray) * saturation).roundToInt())
            b = clamp255((gray + (b - gray) * saturation).roundToInt())
        }
        if (contrast != 1.0) {
            val mean = 128
            r = clamp255(((r - mean) * contrast + mean).roundToInt())
            g = clamp255(((g - mean) * contrast + mean).roundToInt())
            b = clamp255(((b - mean) * contrast + mean).roundToInt())
        }
        return intArrayOf(
            clamp255((r * red).roundToInt()),
            clamp255((g * green).roundToInt()),
            clamp255((b * blue).roundToInt()),
        )
    }

    companion object {
        /** The UI works in percent: 100 = unchanged, 50 = half. */
        fun fromPercents(red: Int, green: Int, blue: Int, saturation: Int, contrast: Int): ColorCorrection =
            ColorCorrection(red / 100.0, green / 100.0, blue / 100.0, saturation / 100.0, contrast / 100.0)

        private fun clamp255(v: Int): Int = v.coerceIn(0, 255)

        // ITU-R 601-2 luma, the same weights PIL uses for its grayscale conversion.
        private fun luminance(r: Int, g: Int, b: Int): Int = (299 * r + 587 * g + 114 * b) / 1000

        private fun redOf(p: Int): Int = (p ushr 16) and 0xFF
        private fun greenOf(p: Int): Int = (p ushr 8) and 0xFF
        private fun blueOf(p: Int): Int = p and 0xFF

        private fun Double.roundToInt(): Int = kotlin.math.round(this).toInt()
    }
}
