package com.tuancr.idotmatrix

import android.media.audiofx.Visualizer

/**
 * Drives the rhythm from the music player itself (like the stock app's
 * `VisualizerUtil`): attaches to the MediaPlayer's audio session, reads its FFT
 * about every 60 ms and turns it into the same 16 log-spaced band values the
 * phone-mic path produces. [start] returns false where the engine is unavailable.
 */
class PlayerVisualizer(private val sessionId: Int, private val onBands: (IntArray) -> Unit) {

    private var visualizer: Visualizer? = null
    private val scaler = BandScaler(minPeak = 0.02f)

    fun start(): Boolean {
        return try {
            val v = Visualizer(sessionId)
            visualizer = v // right away, so a failure below still releases it
            v.captureSize = Visualizer.getCaptureSizeRange()[1]
            v.setDataCaptureListener(
                object : Visualizer.OnDataCaptureListener {
                    override fun onWaveFormDataCapture(visualizer: Visualizer, waveform: ByteArray, samplingRate: Int) {}

                    override fun onFftDataCapture(visualizer: Visualizer, fft: ByteArray, samplingRate: Int) {
                        Fft.bandsOfVisualizer(fft, samplingRate)?.let { onBands(scaler.scale(it)) }
                    }
                },
                minOf(16000, Visualizer.getMaxCaptureRate()), // millihertz: every 62 ms, like the official app
                false,
                true,
            )
            v.enabled = true
            true
        } catch (_: Exception) {
            // No RECORD_AUDIO, engine missing, or the ROM blocks the session.
            stop()
            false
        }
    }

    fun stop() {
        try {
            visualizer?.enabled = false
        } catch (_: Exception) {
        }
        visualizer?.release()
        visualizer = null
    }
}
