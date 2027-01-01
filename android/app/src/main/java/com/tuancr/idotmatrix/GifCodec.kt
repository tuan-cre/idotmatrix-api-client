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
 *   disposal 1, looping forever; the first frame is full, later frames are delta
 *   sub-rectangles with a transparent index (the cloud gallery layout);
 * - delays follow the Python rules: no/<=10 ms delay becomes 100 ms, minimum 20 ms,
 *   stored in centiseconds.
 *
 * The LZW routines are a direct port of an algorithm validated against Pillow
 * (decode of real GIFs byte-for-byte, and encode -> Pillow decode round-trip).
 */
object GifDecoder {

    // 4 megapixels: enough for 1920x1080 and 2048x2048 GIFs while keeping
    // the compositing canvas (4 bytes/px) and per-frame bitmap within memory.
    private const val MAX_LOGICAL_PIXELS = 4 * 1024 * 1024
    private const val MAX_FRAMES = 4096

    /**
     * Decodes [data] and calls [onFrame] with a composited copy of each frame and its
     * delay in milliseconds. The bitmap is recycled after the callback returns.
     */
    fun decode(data: ByteArray, onFrame: (Bitmap, Int) -> Unit) {
        decodePixels(data) { pixels, width, height, delayMs ->
            val bitmap = toBitmap(pixels, width, height)
            try {
                onFrame(bitmap, delayMs)
            } finally {
                bitmap.recycle()
            }
            true
        }
    }

    /** Only the first frame, without decoding the rest. The caller owns the bitmap. */
    fun firstFrame(data: ByteArray): Bitmap {
        var first: Bitmap? = null
        decodePixels(data) { pixels, width, height, _ ->
            first = toBitmap(pixels, width, height)
            false
        }
        return first ?: throw IllegalArgumentException("GIF contains no frames")
    }

    /**
     * The frame that represents the animation in a thumbnail: the first one with something on
     * it. Many animations fade or build up from an empty picture. The caller owns the bitmap.
     */
    fun posterFrame(data: ByteArray): Bitmap {
        val (pixels, width, height) = posterPixels(data)
        return toBitmap(pixels, width, height)
    }

    internal fun posterPixels(data: ByteArray): Triple<IntArray, Int, Int> {
        var best: Triple<IntArray, Int, Int>? = null
        var bestContent = -1
        decodePixels(data) { pixels, width, height, _ ->
            val plain = pixels.toList().groupingBy { it }.eachCount().maxByOrNull { it.value }!!.key
            val content = pixels.count { pixel -> // noise in an almost plain picture does not count
                (0..24 step 8).any { kotlin.math.abs((pixel shr it and 0xFF) - (plain shr it and 0xFF)) > 40 }
            }
            if (content > bestContent) {
                bestContent = content
                best = Triple(pixels.copyOf(), width, height)
            }
            content < pixels.size / 8 // enough to see something: stop
        }
        return best ?: throw IllegalArgumentException("GIF contains no frames")
    }

    private fun toBitmap(pixels: IntArray, width: Int, height: Int): Bitmap =
        Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888).apply {
            setPixels(pixels, 0, width, 0, 0, width, height)
        }

    /**
     * The decoder itself, free of Android classes. [onFrame] gets the canvas (ARGB, reused for
     * the next frame), its size and the delay in ms, and returns false to stop. A file that is
     * cut off or damaged after its first frame plays as far as it goes, like in a browser.
     */
    fun decodePixels(data: ByteArray, onFrame: (IntArray, Int, Int, Int) -> Boolean) {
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
        require(isSupportedSize(logicalWidth, logicalHeight)) {
            "GIF size ${logicalWidth}x$logicalHeight is not supported"
        }
        val globalPalette: IntArray? = if (packed and 0x80 != 0) {
            readPalette(reader, 2 shl (packed and 0x07))
        } else null

        val canvas = IntArray(logicalWidth * logicalHeight)
        var frameCount = 0
        var prev: Frame? = null
        var snapshotBeforePrev: IntArray? = null
        while (true) {
            val frame = try {
                nextFrame(reader, globalPalette)
            } catch (e: IllegalArgumentException) {
                if (frameCount > 0) null else throw e
            } ?: break
            require(frameCount < MAX_FRAMES) { "GIF has too many frames" }

            // apply the previous frame's disposal before drawing this one
            when (prev?.disposal) {
                2 -> fillRect(canvas, logicalWidth, logicalHeight, prev.left, prev.top, prev.width, prev.height, 0)
                3 -> snapshotBeforePrev?.copyInto(canvas)
            }
            if (frame.disposal == 3) snapshotBeforePrev = canvas.copyOf()
            draw(frame, canvas, logicalWidth, logicalHeight)
            frameCount++
            prev = frame
            if (!onFrame(canvas, logicalWidth, logicalHeight, frame.delayMs)) return
        }
        require(frameCount > 0) { "GIF contains no frames" }
    }

    private class Frame(
        val left: Int, val top: Int, val width: Int, val height: Int,
        val palette: IntArray, val interlaced: Boolean, val indices: ByteArray,
        val delayMs: Int, val disposal: Int, val transparentIndex: Int,
    )

    /** Long arithmetic: 65535 x 65535 overflows an Int and would pass the check. */
    internal fun isSupportedSize(width: Int, height: Int): Boolean =
        width > 0 && height > 0 && width.toLong() * height <= MAX_LOGICAL_PIXELS

    /** Reads up to and including the next image; null at the end of the file. */
    private fun nextFrame(reader: Reader, globalPalette: IntArray?): Frame? {
        var delayMs = 0
        var disposal = 0
        var transparentIndex = -1
        while (true) {
            when (val block = reader.u8OrNull() ?: return null) {
                0x3B -> return null // trailer
                0x21 -> if (reader.u8() == 0xF9) { // graphic control
                    val blockSize = reader.u8()
                    require(blockSize >= 4) { "damaged GIF control block" }
                    val packed = reader.u8()
                    delayMs = reader.u16le() * 10
                    val index = reader.u8()
                    disposal = (packed shr 2) and 0x07
                    transparentIndex = if (packed and 0x01 != 0) index else -1
                    reader.skip(blockSize - 4)
                    reader.u8() // block terminator
                } else {
                    skipSubBlocks(reader)
                }
                0x2C -> {
                    val left = reader.u16le()
                    val top = reader.u16le()
                    val width = reader.u16le()
                    val height = reader.u16le()
                    require(isSupportedSize(width, height)) { "GIF frame size ${width}x$height is not supported" }
                    val packed = reader.u8()
                    val palette = if (packed and 0x80 != 0) {
                        readPalette(reader, 2 shl (packed and 0x07))
                    } else globalPalette ?: throw IllegalArgumentException("GIF frame has no color table")
                    val minCodeSize = reader.u8()
                    val indices = lzwDecode(readSubBlocks(reader), minCodeSize, width * height)
                    return Frame(
                        left, top, width, height, palette, packed and 0x40 != 0, indices,
                        delayMs, disposal, transparentIndex,
                    )
                }
                else -> throw IllegalArgumentException("unexpected GIF block 0x${block.toString(16)}")
            }
        }
    }

    private fun draw(frame: Frame, canvas: IntArray, canvasWidth: Int, canvasHeight: Int) {
        val rowOrder = if (frame.interlaced) interlaceOrder(frame.height) else null
        for (encodedRow in 0 until frame.height) {
            val destY = frame.top + (rowOrder?.get(encodedRow) ?: encodedRow)
            if (destY >= canvasHeight) continue
            val rowBase = destY * canvasWidth
            val srcBase = encodedRow * frame.width
            for (x in 0 until minOf(frame.width, canvasWidth - frame.left)) {
                if (srcBase + x >= frame.indices.size) return // cut off: keep what is below
                val index = frame.indices[srcBase + x].toInt() and 0xFF
                if (index == frame.transparentIndex) continue
                val rgb = if (index < frame.palette.size) frame.palette[index] else 0
                canvas[rowBase + frame.left + x] = (0xFF shl 24) or rgb
            }
        }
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

    /**
     * LZW decode; the growth/KwKwK rules here were validated byte-for-byte against Pillow.
     * Stops after [expected] bytes: a crafted file could otherwise unpack to gigabytes.
     */
    fun lzwDecode(data: ByteArray, minCodeSize: Int, expected: Int): ByteArray {
        require(minCodeSize in 1..8) { "damaged GIF: LZW code size $minCodeSize" }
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

        while (out.size() < expected) {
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
                require(prev >= 0) { "corrupt GIF: first code is a dictionary reference" }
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
        val decoded = out.toByteArray()
        return if (decoded.size > expected) decoded.copyOf(expected) else decoded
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
        return encodePixels(framePixels, width, height, durationsMs)
    }

    /** One frame compressed once: its rectangle (full frame for the first) and LZW bytes. */
    class CompressedFrame(
        val left: Int, val top: Int, val width: Int, val height: Int,
        val transparent: Boolean, val lzw: ByteArray,
    )

    /**
     * A GIF prepared for assembly: one shared palette and palette indices computed once
     * for every frame, so thinning trials only re-assemble subsets (delta compression is
     * cached per selected-predecessor pair) instead of re-encoding from pixels. Frames
     * after the first selected one are delta rectangles — changed pixels only, transparent
     * elsewhere, disposal 1 — the layout the cloud gallery files use and the panel plays.
     */
    class Prepared(
        val width: Int,
        val height: Int,
        val palette: List<Int>,
        /** Palette slot reserved for transparency, or -1 for single-frame encodings. */
        val transparentIndex: Int,
        val tableSize: Int,
        val minCodeSize: Int,
        val indexedFrames: List<ByteArray>,
    ) {
        private val deltaCache = mutableMapOf<Pair<Int, Int>, CompressedFrame>()

        /** Delta-compresses [frameIndex] against the previously selected frame [prevIndex] (full frame when null), cached per pair. */
        private fun deltaFrame(frameIndex: Int, prevIndex: Int?): CompressedFrame {
            val key = frameIndex to (prevIndex ?: -1)
            deltaCache[key]?.let { return it }
            val indices = indexedFrames[frameIndex]
            val compressed = if (prevIndex == null) {
                CompressedFrame(0, 0, width, height, false, lzwEncode(indices, minCodeSize))
            } else {
                val prev = indexedFrames[prevIndex]
                var minX = width; var minY = height; var maxX = -1; var maxY = -1
                for (y in 0 until height) {
                    for (x in 0 until width) {
                        if (indices[y * width + x] != prev[y * width + x]) {
                            if (x < minX) minX = x
                            if (x > maxX) maxX = x
                            if (y < minY) minY = y
                            if (y > maxY) maxY = y
                        }
                    }
                }
                if (maxX < 0) {
                    // Unchanged frame: a 1x1 transparent pixel, so its delay still elapses.
                    CompressedFrame(0, 0, 1, 1, true, lzwEncode(byteArrayOf(transparentIndex.toByte()), minCodeSize))
                } else {
                    val w = maxX - minX + 1
                    val h = maxY - minY + 1
                    val rectIndices = ByteArray(w * h)
                    for (y in minY..maxY) {
                        for (x in minX..maxX) {
                            val i = y * width + x
                            rectIndices[(y - minY) * w + (x - minX)] =
                                if (indices[i] == prev[i]) transparentIndex.toByte() else indices[i]
                        }
                    }
                    CompressedFrame(minX, minY, w, h, true, lzwEncode(rectIndices, minCodeSize))
                }
            }
            deltaCache[key] = compressed
            return compressed
        }

        fun assemble(
            indices: List<Int>,
            durationsMs: List<Int>,
            preserveDelays: Boolean = false,
        ): ByteArray {
            require(indices.size == durationsMs.size) { "one duration per frame is required" }
            val out = ByteArrayOutputStream()
            out.write("GIF89a".toByteArray(Charsets.US_ASCII))
            writeU16le(out, width)
            writeU16le(out, height)
            val tableBits = Integer.numberOfTrailingZeros(tableSize) // 1..8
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
            var prevSelected: Int? = null
            indices.forEachIndexed { outIndex, frameIndex ->
                val frame = deltaFrame(frameIndex, prevSelected)
                prevSelected = frameIndex
                val delayCs = if (preserveDelays) {
                    (durationsMs[outIndex] / 10).coerceIn(0, 0xFFFF)
                } else {
                    normalizeDelayCs(durationsMs[outIndex])
                }
                // graphic control extension: block size 4, disposal 1 (leave in place), transparency on delta frames
                out.write(byteArrayOf(
                    0x21, 0xF9.toByte(), 0x04,
                    ((if (frame.transparent) 0x01 else 0x00) or 0x04).toByte(),
                ))
                writeU16le(out, delayCs)
                out.write(byteArrayOf(transparentIndex.coerceAtLeast(0).toByte(), 0x00))
                out.write(0x2C)
                writeU16le(out, frame.left); writeU16le(out, frame.top)
                writeU16le(out, frame.width); writeU16le(out, frame.height)
                out.write(0)
                out.write(minCodeSize)
                writeSubBlocks(out, frame.lzw)
            }
            out.write(0x3B)
            return out.toByteArray()
        }
    }

    /** The encoder itself, free of Android classes: [framePixels] are RGB pixels, row by row. */
    fun prepare(framePixels: List<IntArray>, width: Int, height: Int): Prepared {
        require(framePixels.isNotEmpty()) { "no frames to encode" }
        require(framePixels.all { it.size == width * height }) { "all frames must be $width x $height" }
        val multi = framePixels.size > 1
        // Reserve one palette slot for transparency when delta frames are possible.
        val palette = buildPalette(framePixels, if (multi) 255 else 256)
        val transparentIndex = if (multi) palette.size else -1
        var tableSize = 2
        val needed = palette.size + if (multi) 1 else 0
        while (tableSize < needed) tableSize *= 2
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

        // Palette indices once per frame; delta compression happens lazily in assemble(),
        // against whichever frame ends up selected before it.
        val indexedFrames = mutableListOf<ByteArray>()
        for (pixels in framePixels) {
            val indices = ByteArray(pixels.size) { i ->
                val p = pixels[i]
                val rgb = ((p shr 16) and 0xFF shl 16) or ((p shr 8) and 0xFF shl 8) or (p and 0xFF)
                indexOf(rgb).toByte()
            }
            indexedFrames.add(indices)
        }
        return Prepared(width, height, palette, transparentIndex, tableSize, minCodeSize, indexedFrames)
    }

    fun encodePixels(framePixels: List<IntArray>, width: Int, height: Int, durationsMs: List<Int>): ByteArray {
        require(durationsMs.size == framePixels.size) { "one duration per frame is required" }
        return prepare(framePixels, width, height).assemble(framePixels.indices.toList(), durationsMs)
    }

    /** Python rules from `GifModule._frame_durations`: <=10 ms becomes 100 ms, minimum 20 ms. */
    internal fun normalizeDelayMs(durationMs: Int): Int = if (durationMs <= 10) 100 else maxOf(20, durationMs)

    internal fun normalizeDelayCs(durationMs: Int): Int = (normalizeDelayMs(durationMs) / 10).coerceIn(1, 0xFFFF)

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

    /**
     * @param keepOriginalFps keeps every frame and its stored delay as-is (no 96-frame cap,
     * no 200 KB thinning, no delay normalisation) — larger uploads, original motion.
     * The panel plays the encoded delays itself; see `android/GAME-RENDERING.md`.
     */
    fun convert(
        gifData: ByteArray,
        targetWidth: Int,
        targetHeight: Int,
        mode: ImageConverter.ResizeMode,
        nearest: Boolean,
        correction: ColorCorrection,
        keepOriginalFps: Boolean = false,
        crop: ImageConverter.CropRect = ImageConverter.CropRect.FULL,
    ): Result {
        // Panel-size pixel arrays only — no retained Bitmap list.
        val frames = mutableListOf<IntArray>()
        val durations = mutableListOf<Int>()
        GifDecoder.decode(gifData) { frame, delayMs ->
            val scaled = ImageConverter.correctedBitmap(
                frame, targetWidth, targetHeight, mode, nearest, correction, crop = crop,
            )
            val pixels = IntArray(targetWidth * targetHeight)
            scaled.getPixels(pixels, 0, targetWidth, 0, 0, targetWidth, targetHeight)
            if (scaled !== frame) scaled.recycle()
            frames.add(pixels)
            // Normal mode normalises before thinning: it adds delays up, and "0" means 100 ms per frame.
            durations.add(if (keepOriginalFps) delayMs else GifEncoder.normalizeDelayMs(delayMs))
        }
        require(frames.isNotEmpty()) { "GIF has no frames" }

        // Palette + delta compression happen once; size trials only re-assemble subsets.
        val prepared = GifEncoder.prepare(frames, targetWidth, targetHeight)
        if (keepOriginalFps) {
            return Result(
                prepared.assemble(frames.indices.toList(), durations, preserveDelays = true),
                frames.size,
            )
        }
        // Uniformly thin frames over the whole loop, folding dropped delays into the kept frames.
        var keep = minOf(frames.size, MAX_FRAMES)
        while (true) {
            val (indices, delays) = thinIndices(frames.size, durations, keep)
            val encoded = prepared.assemble(indices, delays)
            if (encoded.size <= MAX_BYTES || keep <= 24) {
                return Result(encoded, indices.size)
            }
            keep = (keep * 0.7).toInt().coerceAtLeast(24)
            if (keep == indices.size) return Result(encoded, indices.size)
        }
    }

    /** Picks [count] evenly spaced frame indices and sums each skipped frame's delay into its kept frame. */
    private fun thinIndices(total: Int, durations: List<Int>, count: Int): Pair<List<Int>, List<Int>> {
        if (count >= total) return (0 until total).toList() to durations
        val kept = mutableListOf<Int>()
        val delays = mutableListOf<Int>()
        val span = total.toDouble() / count
        for (i in 0 until count) {
            val start = (i * span).toInt()
            val end = ((i + 1) * span).toInt().coerceAtMost(total)
            kept.add(start)
            delays.add((start until end).sumOf { durations[it] }.coerceIn(20, 655350))
        }
        return kept to delays
    }

    /** One still picture as a 1-frame GIF (for alarm pictures). Takes ownership of nothing. */
    fun encodeStill(bitmap: Bitmap): ByteArray = GifEncoder.encode(listOf(bitmap), listOf(100))
}
