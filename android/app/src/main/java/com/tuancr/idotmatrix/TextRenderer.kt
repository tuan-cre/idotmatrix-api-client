package com.tuancr.idotmatrix

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Typeface

/**
 * Renders text into the per-character bitmaps the device expects, the Android port of
 * `TextModule._string_to_bitmaps` in the Python library.
 *
 * Two fixed cell sizes exist: compact 8x16 (separator `02 FF FF FF`, what the official app
 * uses at its default font size) and full 16x32 (`05 FF FF FF`). Each character is drawn
 * centred into its cell and packed row by row, least significant bit first, one byte per
 * 8 pixel columns. The device then applies the mode (marquee, blinking, …), speed and
 * color mode from the packet header built by [Protocol.textCommand].
 */
object TextRenderer {

    /** The characters of [text] as the panel shows them: line breaks become spaces, emoji stay whole. */
    fun glyphs(text: String): List<String> =
        text.replace(Regex("\\s"), " ").codePoints().toArray()
            .filterNot { it == 0x200D || it in 0xFE00..0xFE0F } // joiners and variation selectors draw nothing
            .map { String(Character.toChars(it)) }

    /** Separator before every character cell: 8x16 (`02 FF FF FF`) or 16x32 (`05 FF FF FF`). */
    fun separator(largeCells: Boolean): ByteArray =
        byteArrayOf(if (largeCells) 0x05 else 0x02, 0xFF.toByte(), 0xFF.toByte(), 0xFF.toByte())

    /**
     * Packs one rendered character cell the way the device expects: [separator], then the
     * rows top to bottom, each row as (cellWidth / 8) bytes, bit 0 = leftmost pixel, a pixel
     * lit when its red channel is above 127. Pure Kotlin, unit-testable.
     */
    fun packCell(pixels: IntArray, cellWidth: Int, cellHeight: Int, largeCells: Boolean): ByteArray {
        require(cellWidth == 8 || cellWidth == 16) { "cell width must be 8 or 16" }
        require(pixels.size == cellWidth * cellHeight) { "expected ${cellWidth * cellHeight} pixels" }
        val out = java.io.ByteArrayOutputStream()
        out.write(separator(largeCells))
        for (y in 0 until cellHeight) {
            var byte = 0
            for (x in 0 until cellWidth) {
                val p = pixels[y * cellWidth + x]
                val lit = ((p shr 16) and 0xFF) > 127
                if (lit) byte = byte or (1 shl (x % 8))
                if (x % 8 == 7) {
                    out.write(byte)
                    byte = 0
                }
            }
        }
        return out.toByteArray()
    }

    fun renderTextBitmaps(glyphs: List<String>, largeCells: Boolean): ByteArray {
        val cellWidth = if (largeCells) 16 else 8
        val cellHeight = if (largeCells) 32 else 16
        val paint = Paint().apply {
            isAntiAlias = false
            color = Color.WHITE
            typeface = Typeface.DEFAULT
            textSize = if (largeCells) 26f else 13f
        }

        val out = java.io.ByteArrayOutputStream()
        val pixels = IntArray(cellWidth * cellHeight)
        for (glyph in glyphs) {
            val cell = Bitmap.createBitmap(cellWidth, cellHeight, Bitmap.Config.ARGB_8888)
            try {
                val canvas = Canvas(cell)
                canvas.drawColor(Color.BLACK)
                // wide letters (W, M, emoji) are squeezed into the cell instead of cut off
                paint.textScaleX = 1f
                val natural = paint.measureText(glyph)
                if (natural > cellWidth) paint.textScaleX = cellWidth / natural
                val width = paint.measureText(glyph)
                val metrics = paint.fontMetrics
                val textHeight = metrics.descent - metrics.ascent
                val x = (cellWidth - width) / 2f
                val baseline = (cellHeight - textHeight) / 2f - metrics.ascent
                canvas.drawText(glyph, x, baseline, paint)
                cell.getPixels(pixels, 0, cellWidth, 0, 0, cellWidth, cellHeight)
            } finally {
                cell.recycle()
            }
            out.write(packCell(pixels, cellWidth, cellHeight, largeCells))
        }
        return out.toByteArray()
    }
}
