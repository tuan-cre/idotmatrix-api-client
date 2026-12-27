package com.tuancr.idotmatrix

import android.media.audiofx.Visualizer

/**
 * Drives the rhythm from the music player itself (like the stock app's
 * `VisualizerUtil`): attaches to the MediaPlayer's audio session, reads its FFT
 * about every 60 ms and turns it into the same 16 log-spaced band values the
 * phone-mic path produces. Falls back cleanly where the engine is unavailable.
 */
class PlayerVisualizer(private val sessionId: Int, private val onBands: (IntArray) -> Unit) {

    private var visualizer: Visualizer? = null
    private val peak = FloatArray(1)

    fun start(): Boolean {
        return try {
            val v = Visualizer(sessionId)
            v.captureSize = 256
            v.setDataCaptureListener(
                object : Visualizer.OnDataCaptureListener {
                    override fun onWaveFormDataCapture(visualizer: Visualizer, waveform: ByteArray, samplingRate: Int) {}

                    override fun onFftDataCapture(visualizer: Visualizer, fft: ByteArray, samplingRate: Int) {
                        val bands = bandsFromFft(fft, samplingRate)
                        if (bands != null) onBands(bands)
                    }
                },
                16000, // ~every 62 ms, like the official app
                false,
                true,
            )
            v.enabled = true
            visualizer = v
            true
        } catch (_: Exception) {
            // No RECORD_AUDIO, engine missing, or the ROM blocks the session.
            stop()
            false
        }
    }

    fun stop() {
        visualizer?.let {
            try {
                it.enabled = false
                it.release()
            } catch (_: Exception) {
            }
        }
        visualizer = null
    }

    /** Maps the Visualizer's FFT bytes onto 16 bands (0..12) over 80 Hz - 8 kHz. */
    private fun bandsFromFft(fft: ByteArray, samplingRate: Int): IntArray? {
        if (samplingRate <= 0) return null
        val bins = fft.size / 2
        if (bins < 2) return null
        val nyquist = samplingRate / 2f
        // Band edges in FFT-bin indices, log-spaced like Fft.bandLevels.
        val edges = IntArray(17) { i ->
            val hz = 80f * Math.pow((8000f / 80f).toDouble(), i / 16.0).toFloat()
            (hz / nyquist * bins).toInt().coerceIn(1, bins - 1)
        }
        val mags = FloatArray(bins)
        // Layout: fft[0]=DC, fft[1]=Nyquist, then re/im pairs for bin k at 2k / 2k+1.
        for (k in 1 until bins) {
            val re = fft[k * 2].toInt()
            val im = fft[k * 2 + 1].toInt()
            mags[k] = Math.sqrt((re * re + im * im).toDouble()).toFloat() / 128f
        }
        val out = IntArray(16)
        for (b in 0 until 16) {
            var sum = 0f
            var count = 0
            for (bin in edges[b] until edges[b + 1]) {
                sum += mags[bin]
                count++
            }
            val avg = if (count > 0) sum / count else 0f
            if (avg > peak[0]) peak[0] = avg else peak[0] = peak[0] * 0.94f + avg * 0.06f
            val floor = peak[0] * 0.12f
            val normalized = if (peak[0] <= 0f) 0f else (avg - floor) / (peak[0] - floor)
            out[b] = (normalized * 12f).toInt().coerceIn(0, 12)
        }
        return out
    }
}
