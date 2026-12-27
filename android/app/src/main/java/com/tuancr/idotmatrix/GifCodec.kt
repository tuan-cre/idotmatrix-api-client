package com.tuancr.idotmatrix

import android.graphics.Bitmap
import java.io.ByteArrayOutputStream

/**
 * GIF decoding/encoding for uploads, mirroring what the Python library does with Pillow in
 * `GifModule._load_gif_and_adapt_to_canvas` / `_save_gif`:
 *
 * - the decoded animation is composited frame by frame (disposal methods 0-3),
 *   scaled to the panel, flattened onto black, and color-balanced per frame;
 * - the result is written as a GIF89a whose frames all use one global color table
 *   (the device garbles/drops frames whose color tables have different sizes),
 *   disposal 1, looping forever, full frames (no sub-rectangle optimization — at
 *   32x32 the extra bytes are cheap, and full frames are always inside the screen);
 * - delays follow the Python rules: no/<=10 ms delay becomes 100 ms, minimum 20 ms,
 *   stored in centiseconds.
 *
 * The LZW routines are a direct port of an algorithm validated against Pillow
 * (decode of real GIFs byte-for-byte, and encode -> Pillow decode round-trip).
 */
object GifDecoder {

    private const val MAX_LOGICAL_PIXELS = 1024 * 1024
    private const val MAX_FRAMES = 4096

    /**
     * Decodes [data] and calls [onFrame] with a composited copy of each frame and its
     * delay in milliseconds. The bitmap is recycled after the callback returns.
     */
    fun decode(data: ByteArray, onFrame: (Bitmap, Int) -> Unit) {
        val reader = Reader(data)
        val header = reader.bytes(6)
        require(header.contentEquals("GIF87a".toByteArray()) || header.contentEquals("GIF89a".toByteArray())) {
            "not a GIF file"
        }
        val logicalWidth = reader.u16le()
        val logicalHeight = reader.u16le()
        val packed = reader.u8()
        reader.u8() // background color index (unused; frames flatten later)
        reader.u8() // pixel aspect ratio
        require(logicalWidth > 0 && logicalHeight > 0 && logicalWidth * logicalHeight <= MAX_LOGICAL_PIXELS) {
            "GIF logical size ${logicalWidth}x$logicalHeight is not supported"
        }
        val globalPalette: IntArray? = if (packed and 0x80 != 0) {
            readPalette(reader, 2 shl (packed and 0x07))
        } else null

        val canvas = IntArray(logicalWidth * logicalHeight)
        var frameCount = 0
        var prevDisposal = 0
        var prevLeft = 0; var prevTop = 0; var prevWidth = 0; var prevHeight = 0
        var snapshotBeforePrev: IntArray? = null

        var delayCs = 0
        var disposal = 0
        var transparentIndex = -1

        loop@ while (true) {
            val block = reader.u8OrNull() ?: break
            when (block) {
                0x3B -> break@loop // trailer
                0x21 -> { // extension
                    val label = reader.u8()
                    if (label == 0xF9) { // graphic control
                        val blockSize = reader.u8()
                        val gcePacked = reader.u8()
                        delayCs = reader.u16le()
                        val transIdx = reader.u8()
                        disposal = (gcePacked shr 2) and 0x07
                        transparentIndex = if (gcePacked and 0x01 != 0) transIdx else -1
                        repeat(blockSize - 4) { reader.u8() }
                        reader.u8() // block terminator
                    } else {
                        skipSubBlocks(reader)
                    }
                }
                0x2C -> { // image descriptor
                    require(frameCount < MAX_FRAMES) { "GIF has too many frames" }
                    val left = reader.u16le()
                    val top = reader.u16le()
                    val width = reader.u16le()
                    val height = reader.u16le()
                    val imagePacked = reader.u8()
                    val palette = if (imagePacked and 0x80 != 0) {
                        readPalette(reader, 2 shl (imagePacked and 0x07))
                    } else globalPalette ?: throw IllegalArgumentException("GIF frame has no color table")
                    val interlaced = imagePacked and 0x40 != 0
                    val minCodeSize = reader.u8()
                    val compressed = readSubBlocks(reader)
                    val indices = lzwDecode(compressed, minCodeSize, width * height)

                    // apply the previous frame's disposal before drawing this one
                    when (prevDisposal) {
                        2 -> fillRect(canvas, logicalWidth, logicalHeight, prevLeft, prevTop, prevWidth, prevHeight, 0)
                        3 -> snapshotBeforePrev?.let { System.arraycopy(it, 0, canvas, 0, canvas.size) }
                    }
                    if (disposal == 3) snapshotBeforePrev = canvas.copyOf()

                    val rowOrder = if (interlaced) interlaceOrder(height) else IntArray(height) { it }
                    for (encodedRow in 0 until height) {
                        val destY = top + rowOrder[encodedRow]
                        if (destY !in 0 until logicalHeight) continue
                        val rowBase = destY * logicalWidth
                        val srcBase = encodedRow * width
                        for (x in 0 until width) {
                            val destX = left + x
                            if (destX !in 0 until logicalWidth) continue
                            val idx = if (srcBase + x < indices.size) indices[srcBase + x].toInt() and 0xFF else 0
                            if (idx == transparentIndex) continue
                            val rgb = if (idx < palette.size) palette[idx] else 0
                            canvas[rowBase + destX] = (0xFF shl 24) or rgb
                        }
                    }

                    val bitmap = Bitmap.createBitmap(logicalWidth, logicalHeight, Bitmap.Config.ARGB_8888)
                    bitmap.setPixels(canvas, 0, logicalWidth, 0, 0, logicalWidth, logicalHeight)
                    try {
                        onFrame(bitmap, delayCs * 10)
                    } finally {
                        bitmap.recycle()
                    }
                    frameCount++
                    prevDisposal = disposal
                    prevLeft = left; prevTop = top; prevWidth = width; prevHeight = height
                    // graphic control applies to one frame only
                    delayCs = 0; disposal = 0; transparentIndex = -1
                }
                else -> throw IllegalArgumentException("unexpected GIF block 0x${block.toString(16)}")
            }
        }
        require(frameCount > 0) { "GIF contains no frames" }
    }

    private fun interlaceOrder(height: Int): IntArray {
        val order = IntArray(height)
        var i = 0
        for ((start, step) in listOf(0 to 8, 4 to 8, 2 to 4, 1 to 2)) {
            var row = start
            while (row < height && i < height) {
                order[i++] = row
                row += step
            }
        }
        return order
    }

    private fun fillRect(canvas: IntArray, canvasW: Int, canvasH: Int, left: Int, top: Int, w: Int, h: Int, value: Int) {
        for (y in top until minOf(top + h, canvasH)) {
            if (y < 0) continue
            for (x in left until minOf(left + w, canvasW)) {
                if (x < 0) continue
                canvas[y * canvasW + x] = value
            }
        }
    }

    private fun readPalette(reader: Reader, entries: Int): IntArray {
        val palette = IntArray(entries)
        for (i in 0 until entries) {
            val r = reader.u8(); val g = reader.u8(); val b = reader.u8()
            palette[i] = (r shl 16) or (g shl 8) or b
        }
        return palette
    }

    private fun skipSubBlocks(reader: Reader) {
        while (true) {
            val size = reader.u8()
            if (size == 0) return
            reader.skip(size)
        }
    }

    private fun readSubBlocks(reader: Reader): ByteArray {
        val out = ByteArrayOutputStream()
        while (true) {
            val size = reader.u8()
            if (size == 0) break
            out.write(reader.bytes(size))
        }
        return out.toByteArray()
    }

    private class Reader(private val data: ByteArray) {
        var pos = 0
            private set

        fun u8OrNull(): Int? = if (pos < data.size) data[pos++].toInt() and 0xFF else null

        fun u8(): Int = u8OrNull() ?: throw IllegalArgumentException("unexpected end of GIF")

        fun u16le(): Int = u8() or (u8() shl 8)

        fun bytes(n: Int): ByteArray {
            require(pos + n <= data.size) { "unexpected end of GIF" }
            val result = data.copyOfRange(pos, pos + n)
            pos += n
            return result
        }

        fun skip(n: Int) {
            require(pos + n <= data.size) { "unexpected end of GIF" }
            pos += n
        }
    }

    /** LZW decode; the growth/KwKwK rules here were validated byte-for-byte against Pillow. */
    fun lzwDecode(data: ByteArray, minCodeSize: Int, expected: Int): ByteArray {
        val clear = 1 shl minCodeSize
        val eoi = clear + 1
        val out = ByteArrayOutputStream(expected.coerceIn(0, MAX_LOGICAL_PIXELS))
        var bitPos = 0

        fun read(codeSize: Int): Int? {
            if (bitPos + codeSize > data.size * 8) return null
            var value = 0
            var got = 0
            while (got < codeSize) {
                val byteIdx = bitPos ushr 3
                val bitIdx = bitPos and 7
                val take = minOf(8 - bitIdx, codeSize - got)
                value = value or (((data[byteIdx].toInt() ushr bitIdx) and ((1 shl take) - 1)) shl got)
                got += take
                bitPos += take
            }
            return value
        }

        val prefix = IntArray(4096) { -1 }
        val suffix = ByteArray(4096)
        val stack = ByteArray(4096)
        var codeSize = minCodeSize + 1
        var nextCode = eoi + 1
        for (i in 0 until clear) suffix[i] = i.toByte()
        var prev = -1

        while (true) {
            val code = read(codeSize) ?: break
            if (code == clear) {
                codeSize = minCodeSize + 1
                nextCode = eoi + 1
                prev = -1
                continue
            }
            if (code == eoi) break
            var sp = 0
            var cur = code
            if (cur == nextCode) {
                check(prev >= 0) { "corrupt GIF: first code is a dictionary reference" }
                var root = prev
                while (root > clear) root = prefix[root]
                stack[sp++] = suffix[root]
                cur = prev
            } else if (cur > nextCode) {
                throw IllegalArgumentException("corrupt GIF LZW code $cur")
            }
            while (cur > clear) {
                stack[sp++] = suffix[cur]
                cur = prefix[cur]
            }
            stack[sp++] = suffix[cur]
            val firstChar = stack[sp - 1]
            while (sp > 0) {
                out.write(stack[--sp].toInt() and 0xFF)
            }
            if (prev >= 0 && nextCode < 4096) {
                prefix[nextCode] = prev
                suffix[nextCode] = firstChar
                nextCode++
                if (nextCode > (1 shl codeSize) - 1 && codeSize < 12) codeSize++
            }
            prev = code
        }
        return out.toByteArray()
    }
}

object GifEncoder {

    /**
     * Encodes same-sized [frames] as a looping GIF89a with one shared global color table
     * (median-cut palette over all frames, padded to a power of two), disposal 1.
     */
    fun encode(frames: List<Bitmap>, durationsMs: List<Int>): ByteArray {
        require(frames.isNotEmpty()) { "no frames to encode" }
        val width = frames[0].width
        val height = frames[0].height
        require(frames.all { it.width == width && it.height == height }) { "all GIF frames must have the same size" }
        require(durationsMs.size == frames.size) { "one duration per frame is required" }

        val framePixels = frames.map { bmp ->
            val pixels = IntArray(width * height)
            bmp.getPixels(pixels, 0, width, 0, 0, width, height)
            pixels
        }
        val palette = buildPalette(framePixels, 256)
        var tableSize = 2
        while (tableSize < palette.size) tableSize *= 2
        val tableBits = Integer.numberOfTrailingZeros(tableSize) // 1..8
        val minCodeSize = maxOf(2, tableBits)

        // pixel -> palette index (cache by RGB; frames are tiny, palette <= 256)
        val indexCache = HashMap<Int, Int>()
        fun indexOf(rgb: Int): Int = indexCache.getOrPut(rgb) {
            var best = 0
            var bestDist = Int.MAX_VALUE
            val r = (rgb shr 16) and 0xFF; val g = (rgb shr 8) and 0xFF; val b = rgb and 0xFF
            for ((i, p) in palette.withIndex()) {
                val dr = r - ((p shr 16) and 0xFF); val dg = g - ((p shr 8) and 0xFF); val db = b - (p and 0xFF)
                val d = dr * dr + dg * dg + db * db
                if (d < bestDist) {
                    bestDist = d; best = i
                }
            }
            best
        }

        val out = ByteArrayOutputStream()
        out.write("GIF89a".toByteArray(Charsets.US_ASCII))
        writeU16le(out, width)
        writeU16le(out, height)
        out.write(0x80 or 0x70 or (tableBits - 1)) // global table present, 8-bit color resolution
        out.write(0) // background color index
        out.write(0) // pixel aspect ratio
        for (i in 0 until tableSize) {
            val rgb = if (i < palette.size) palette[i] else 0
            out.write((rgb shr 16) and 0xFF); out.write((rgb shr 8) and 0xFF); out.write(rgb and 0xFF)
        }
        // NETSCAPE2.0 looping extension, loop count 0 = forever
        out.write(byteArrayOf(0x21, 0xFF.toByte(), 0x0B))
        out.write("NETSCAPE2.0".toByteArray(Charsets.US_ASCII))
        out.write(byteArrayOf(0x03, 0x01, 0x00, 0x00, 0x00))
        framePixels.forEachIndexed { frameIndex, pixels ->
            val indices = ByteArray(pixels.size) { i ->
                val p = pixels[i]
                val rgb = ((p shr 16) and 0xFF shl 16) or ((p shr 8) and 0xFF shl 8) or (p and 0xFF)
                indexOf(rgb).toByte()
            }
            val delayCs = normalizeDelayCs(durationsMs[frameIndex])
            // graphic control extension: disposal 1 (leave in place)
            out.write(byteArrayOf(0x21, 0xF9.toByte(), 0x04, 0x04))
            writeU16le(out, delayCs)
            out.write(byteArrayOf(0x00, 0x00))
            // image descriptor: full frame at 0,0, no local table
            out.write(0x2C)
            writeU16le(out, 0); writeU16le(out, 0); writeU16le(out, width); writeU16le(out, height)
            out.write(0)
            out.write(minCodeSize)
            writeSubBlocks(out, lzwEncode(indices, minCodeSize))
        }
        out.write(0x3B)
        return out.toByteArray()
    }

    /** Python rules from `GifModule._frame_durations`: <=10 ms becomes 100 ms, minimum 20 ms. */
    internal fun normalizeDelayCs(durationMs: Int): Int {
        val normalized = if (durationMs <= 10) 100 else maxOf(20, durationMs)
        return (normalized / 10).coerceIn(1, 0xFFFF)
    }

    private fun writeU16le(out: ByteArrayOutputStream, value: Int) {
        out.write(value and 0xFF)
        out.write((value ushr 8) and 0xFF)
    }

    private fun writeSubBlocks(out: ByteArrayOutputStream, data: ByteArray) {
        var offset = 0
        while (offset < data.size) {
            val chunk = minOf(255, data.size - offset)
            out.write(chunk)
            out.write(data, offset, chunk)
            offset += chunk
        }
        out.write(0)
    }

    /** LZW encode; growth/reset rules mirror the decoder above (validated against Pillow). */
    fun lzwEncode(indices: ByteArray, minCodeSize: Int): ByteArray {
        val clear = 1 shl minCodeSize
        val eoi = clear + 1
        val writer = BitWriter()
        var codeSize = minCodeSize + 1
        var nextCode = eoi + 1
        val dictionary = HashMap<Int, Int>()

        fun emit(code: Int) = writer.write(code, codeSize)

        emit(clear)
        if (indices.isEmpty()) {
            emit(eoi)
            return writer.finish()
        }
        var prev = indices[0].toInt() and 0xFF
        for (i in 1 until indices.size) {
            val pixel = indices[i].toInt() and 0xFF
            val key = (prev shl 8) or pixel
            val existing = dictionary[key]
            if (existing != null) {
                prev = existing
                continue
            }
            emit(prev)
            dictionary[key] = nextCode
            nextCode++
            if (nextCode - 1 > (1 shl codeSize) - 1 && codeSize < 12) codeSize++
            if (nextCode == 4096) {
                emit(clear)
                dictionary.clear()
                nextCode = eoi + 1
                codeSize = minCodeSize + 1
            }
            prev = pixel
        }
        emit(prev)
        emit(eoi)
        return writer.finish()
    }

    private class BitWriter {
        private val out = ByteArrayOutputStream()
        private var acc = 0
        private var nbits = 0

        fun write(code: Int, size: Int) {
            acc = acc or (code shl nbits)
            nbits += size
            while (nbits >= 8) {
                out.write(acc and 0xFF)
                acc = acc ushr 8
                nbits -= 8
            }
        }

        fun finish(): ByteArray {
            if (nbits > 0) out.write(acc and 0xFF)
            return out.toByteArray()
        }
    }

    // --- palette building (median cut over the color histogram of all frames) ---

    private fun buildPalette(framePixels: List<IntArray>, maxColors: Int): List<Int> {
        val counts = HashMap<Int, Int>()
        for (pixels in framePixels) {
            for (p in pixels) {
                val rgb = p and 0xFFFFFF
                counts[rgb] = (counts[rgb] ?: 0) + 1
            }
        }
        val entries = counts.entries.map { (rgb, count) -> rgb to count }
        if (entries.size <= maxColors) {
            return entries.sortedByDescending { it.second }.map { it.first }
        }

        fun channelOf(rgb: Int, channel: Int): Int = when (channel) {
            0 -> (rgb shr 16) and 0xFF
            1 -> (rgb shr 8) and 0xFF
            else -> rgb and 0xFF
        }

        class Box(var colors: List<Pair<Int, Int>>) {
            fun population(): Int = colors.sumOf { it.second }
            fun channelRange(channel: Int): Int {
                var min = 255; var max = 0
                for ((rgb, _) in colors) {
                    val v = channelOf(rgb, channel)
                    if (v < min) min = v
                    if (v > max) max = v
                }
                return max - min
            }
            fun maxRangeChannel(): Int = (0..2).maxByOrNull { channelRange(it) } ?: 0
        }

        val boxes = mutableListOf(Box(entries))
        while (boxes.size < maxColors) {
            val box = boxes.filter { it.colors.size > 1 }
                .maxWithOrNull(compareBy<Box> { it.population() }.thenBy { it.channelRange(it.maxRangeChannel()) })
                ?: break
            val channel = box.maxRangeChannel()
            val sorted = box.colors.sortedBy { channelOf(it.first, channel) }
            val half = box.population() / 2
            var cumulative = 0
            var split = sorted.size - 1
            for ((i, entry) in sorted.withIndex()) {
                cumulative += entry.second
                if (cumulative >= half) {
                    split = (i + 1).coerceIn(1, sorted.size - 1)
                    break
                }
            }
            boxes.remove(box)
            boxes.add(Box(sorted.subList(0, split)))
            boxes.add(Box(sorted.subList(split, sorted.size)))
        }
        return boxes.map { box ->
            var r = 0L; var g = 0L; var b = 0L; var total = 0L
            for ((rgb, count) in box.colors) {
                r += ((rgb shr 16) and 0xFF) * count
                g += ((rgb shr 8) and 0xFF) * count
                b += (rgb and 0xFF) * count
                total += count
            }
            if (total == 0L) 0 else (((r / total).toInt() shl 16) or ((g / total).toInt() shl 8) or (b / total).toInt())
        }
    }
}

/** Converts GIF bytes to a device-ready GIF: scale/flatten every frame, balance, re-encode.
 *  Long GIFs are temporally downsampled to keep the upload short while preserving loop duration. */
object GifConverter {

    data class Result(val data: ByteArray, val frameCount: Int)

    private const val MAX_FRAMES = 96
    private const val MAX_BYTES = 200 * 1024

    fun convert(
        gifData: ByteArray,
        targetWidth: Int,
        targetHeight: Int,
        mode: ImageConverter.ResizeMode,
        nearest: Boolean,
        correction: ColorCorrection,
    ): Result {
        val frames = mutableListOf<Bitmap>()
        val durations = mutableListOf<Int>()
        try {
            GifDecoder.decode(gifData) { frame, delayMs ->
                frames.add(
                    ImageConverter.correctedBitmap(frame, targetWidth, targetHeight, mode, nearest, correction)
                )
                durations.add(delayMs)
            }
            require(frames.isNotEmpty()) { "GIF has no frames" }
            // Uniformly thin frames over the whole loop, folding dropped delays into the kept frames.
            var keep = minOf(frames.size, MAX_FRAMES)
            while (true) {
                val (thinFrames, thinDelays) = thin(frames, durations, keep)
                val encoded = GifEncoder.encode(thinFrames, thinDelays)
                if (encoded.size <= MAX_BYTES || keep <= 24) {
                    return Result(encoded, thinFrames.size)
                }
                keep = (keep * 0.7).toInt().coerceAtLeast(24)
                if (keep == thinFrames.size) return Result(encoded, thinFrames.size)
            }
        } finally {
            frames.forEach { it.recycle() }
        }
    }

    /** Picks [count] evenly spaced frames and sums each skipped frame's delay into its kept frame. */
    private fun thin(frames: List<Bitmap>, durations: List<Int>, count: Int): Pair<List<Bitmap>, List<Int>> {
        if (count >= frames.size) return frames to durations
        val kept = mutableListOf<Bitmap>()
        val delays = mutableListOf<Int>()
        val span = frames.size.toDouble() / count
        for (i in 0 until count) {
            val start = (i * span).toInt()
            val end = ((i + 1) * span).toInt().coerceAtMost(frames.size)
            kept.add(frames[start])
            delays.add((start until end).sumOf { durations[it] }.coerceIn(20, 655350))
        }
        return kept to delays
    }

    /** One still picture as a 1-frame GIF (for alarm pictures). Takes ownership of nothing. */
    fun encodeStill(bitmap: Bitmap): ByteArray = GifEncoder.encode(listOf(bitmap), listOf(100))
}
