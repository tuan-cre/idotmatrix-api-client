package com.tuancr.idotmatrix

import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.pow
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * Turns the loudness of 16 frequency bands into bar heights (0..12), relative to a running
 * peak so quiet music fills the bars as well. Below [minPeak] everything counts as silence,
 * otherwise the noise of an idle microphone would dance at full height.
 *
 * An exponential gain rising with band index compensates the natural falloff of
 * music spectra (bass magnitudes dwarf treble ones): without it the bars — in the
 * phone preview and on the panel's symmetric scenes alike — lean hard to the
 * left and the treble end dies under the floor below. The same scaled values
 * feed preview and panel, so they stay in sync. Full pink flattening would be
 * ~1.155^band; 1.10^band is the deliberate halfway point (top band ~4.2x the
 * bottom band's gain), lifting treble without amplifying room hiss as much.
 * Silence is judged on the raw (ungained) peak so the compensation cannot
 * promote quiet-room noise over [minPeak].
 */
class BandScaler(private val minPeak: Float) {

    private var peak = 0f
    private var rawPeak = 0f

    fun scale(bands: FloatArray): IntArray {
        val gained = FloatArray(bands.size)
        var gain = 1f
        for (i in bands.indices) {
            gained[i] = bands[i] * gain
            gain *= BAND_GAIN_BASE
        }
        // once per frame, not per band: the bars of one frame must share a scale
        peak = maxOf(gained.max(), peak * 0.98f)
        rawPeak = maxOf(bands.max(), rawPeak * 0.98f)
        if (rawPeak < minPeak) return IntArray(bands.size)
        val floor = peak * 0.12f
        return IntArray(bands.size) { i ->
            ((gained[i] - floor) / (peak - floor) * MAX_LEVEL + 0.5f).toInt().coerceIn(0, MAX_LEVEL)
        }
    }

    companion object {
        const val MAX_LEVEL = 12

        /** Per-band gain multiplier, applied exponentially: band i gets BAND_GAIN_BASE^i. */
        const val BAND_GAIN_BASE = 1.10f
    }
}

/**
 * Minimal radix-2 FFT for the rhythm spectrum: turns microphone samples (or the FFT of the
 * music player) into 16 log-spaced frequency bands between 80 Hz and 8 kHz, like the
 * official app's `VisualizerUtil.getSendWave`. Not thread safe, use one per source.
 */
class Fft {

    private val re = FloatArray(SIZE)
    private val im = FloatArray(SIZE)

    /** The 16 band magnitudes of the newest [SIZE] of the first [length] samples (16-bit PCM). */
    fun bands(samples: ShortArray, length: Int, sampleRate: Int): FloatArray {
        val n = minOf(length, SIZE)
        val offset = length - n
        re.fill(0f)
        im.fill(0f)
        for (i in 0 until n) {
            val window = 0.5f * (1f - cos(2.0 * PI * i / n).toFloat()) // Hann
            re[i] = samples[offset + i] / 32768f * window
        }
        transform()
        val magnitudes = FloatArray(SIZE / 2) { sqrt(re[it] * re[it] + im[it] * im[it]) }
        return groupIntoBands(magnitudes, sampleRate)
    }

    private fun transform() {
        var j = 0
        for (i in 1 until SIZE) { // bit reversal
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
                for (b in 0 until half) {
                    val c = COS[b * step]
                    val s = SIN[b * step]
                    val oddRe = re[i + b + half] * c + im[i + b + half] * s
                    val oddIm = im[i + b + half] * c - re[i + b + half] * s
                    re[i + b + half] = re[i + b] - oddRe
                    im[i + b + half] = im[i + b] - oddIm
                    re[i + b] += oddRe
                    im[i + b] += oddIm
                }
            }
            len = len shl 1
        }
    }

    companion object {
        /** 2048 samples at 44.1 kHz: 46 ms, bins 21.5 Hz apart, enough to separate the low bands. */
        const val SIZE = 2048
        const val BAND_COUNT = 16

        private const val MIN_HZ = 80.0
        private const val MAX_HZ = 8000.0

        private val COS = FloatArray(SIZE / 2) { cos(2.0 * PI * it / SIZE).toFloat() }
        private val SIN = FloatArray(SIZE / 2) { sin(2.0 * PI * it / SIZE).toFloat() }

        /**
         * Averages [magnitudes] (bin 0 = DC, the last bin just below half of [sampleRate]) into
         * the bands. Every band covers at least one bin: with few bins the low bands are
         * narrower than a bin and would otherwise always stay empty.
         */
        fun groupIntoBands(magnitudes: FloatArray, sampleRate: Int): FloatArray {
            val bins = magnitudes.size
            val binHz = sampleRate / 2.0 / bins
            fun edge(i: Int): Int {
                val hz = MIN_HZ * (MAX_HZ / MIN_HZ).pow(i / BAND_COUNT.toDouble())
                return (hz / binHz).toInt().coerceIn(1, bins - 1)
            }
            return FloatArray(BAND_COUNT) { band ->
                val from = edge(band)
                val to = edge(band + 1).coerceIn(from + 1, bins)
                var sum = 0f
                for (bin in from until to) sum += magnitudes[bin]
                sum / (to - from)
            }
        }

        /**
         * The bands of an `android.media.audiofx.Visualizer` FFT capture: byte 0 is DC, byte 1
         * Nyquist, then real/imaginary pairs. The visualizer reports its sampling rate in
         * **milli**hertz ([samplingRateMilliHz]).
         */
        fun bandsOfVisualizer(fft: ByteArray, samplingRateMilliHz: Int): FloatArray? {
            val bins = fft.size / 2
            val sampleRate = samplingRateMilliHz / 1000
            if (sampleRate <= 0 || bins < 2) return null
            val magnitudes = FloatArray(bins)
            for (k in 1 until bins) {
                val real = fft[k * 2].toFloat()
                val imaginary = fft[k * 2 + 1].toFloat()
                magnitudes[k] = sqrt(real * real + imaginary * imaginary) / 128f
            }
            return groupIntoBands(magnitudes, sampleRate)
        }
    }
}
