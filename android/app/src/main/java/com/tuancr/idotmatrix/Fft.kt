package com.tuancr.idotmatrix

/**
 * Minimal radix-2 FFT for the rhythm spectrum: turns a chunk of microphone
 * samples into 16 log-spaced frequency-band amplitudes (0..12), like the
 * official app's `VisualizerUtil.getSendWave`.
 */
object Fft {

    /** 512 samples @44.1 kHz gives ~86 Hz bins — plenty for 16 coarse bands. */
    private const val SIZE = 512

    private val cosTable = FloatArray(SIZE / 2) { kotlin.math.cos(2.0 * Math.PI * it / SIZE).toFloat() }
    private val sinTable = FloatArray(SIZE / 2) { kotlin.math.sin(2.0 * Math.PI * it / SIZE).toFloat() }
    private val re = FloatArray(SIZE)
    private val im = FloatArray(SIZE)

    /** Log-spaced band edges in FFT-bin indices (bin 0 = DC, bin 1 ≈ 86 Hz, Nyquist ≈ 22 kHz). */
    private val bandEdges: IntArray = run {
        val minHz = 80f
        val maxHz = 8000f
        IntArray(17) { i ->
            val hz = minHz * Math.pow((maxHz / minHz).toDouble(), i / 16.0).toFloat()
            (hz / 44100f * SIZE).toInt().coerceIn(1, SIZE / 2)
        }
    }

    /**
     * Computes 16 band levels (0..12) from the newest [samples] (16-bit PCM, any length;
     * only the last [SIZE] samples are used). [peak] is a running-peak holder with decay
     * so quiet input still uses the bar range: pass the same array on every call.
     */
    fun bandLevels(samples: ShortArray, length: Int, peak: FloatArray): IntArray {
        val n = minOf(length, SIZE)
        val offset = length - n
        // Hann window + copy into the real part
        for (i in 0 until n) {
            val w = 0.5f * (1f - cosTable[(i * SIZE / (2 * n)) and (SIZE / 2 - 1)])
            re[i] = samples[offset + i] / 32768f * w
            if (i < n) im[i] = 0f
        }
        java.util.Arrays.fill(re, n, SIZE, 0f)
        java.util.Arrays.fill(im, 0, SIZE, 0f)
        fft()
        val out = IntArray(16)
        for (b in 0 until 16) {
            var sum = 0f
            var count = 0
            for (bin in bandEdges[b] until bandEdges[b + 1]) {
                if (bin <= 0 || bin >= SIZE / 2) continue
                val mag = Math.sqrt((re[bin] * re[bin] + im[bin] * im[bin]).toDouble()).toFloat()
                sum += mag
                count++
            }
            val avg = if (count > 0) sum / count else 0f
            // running peak with slow decay keeps quiet music visible on the bars
            if (avg > peak[0]) peak[0] = avg else peak[0] = peak[0] * 0.94f + avg * 0.06f
            val floor = peak[0] * 0.12f
            val normalized = if (peak[0] <= 0f) 0f else (avg - floor) / (peak[0] - floor)
            out[b] = (normalized * 12f).toInt().coerceIn(0, 12)
        }
        return out
    }

    /** In-place radix-2 FFT on [re]/[im]. */
    private fun fft() {
        // bit reversal
        var j = 0
        for (i in 1 until SIZE) {
            var bit = SIZE shr 1
            while (j and bit != 0) {
                j = j xor bit
                bit = bit shr 1
            }
            j = j or bit
            if (i < j) {
                var t = re[i]; re[i] = re[j]; re[j] = t
                t = im[i]; im[i] = im[j]; im[j] = t
            }
        }
        var len = 2
        while (len <= SIZE) {
            val half = len / 2
            val step = SIZE / len
            for (i in 0 until SIZE step len) {
                var k = 0
                for (b in 0 until half) {
                    val c = cosTable[k]
                    val s = sinTable[k]
                    k += step
                    val evenRe = re[i + b]
                    val evenIm = im[i + b]
                    val oddRe = re[i + b + half] * c - im[i + b + half] * s
                    val oddIm = re[i + b + half] * s + im[i + b + half] * c
                    re[i + b] = evenRe + oddRe
                    im[i + b] = evenIm + oddIm
                    re[i + b + half] = evenRe - oddRe
                    im[i + b + half] = evenIm - oddIm
                }
            }
            len = len shl 1
        }
    }
}
