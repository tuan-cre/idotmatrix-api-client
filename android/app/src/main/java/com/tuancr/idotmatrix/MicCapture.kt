package com.tuancr.idotmatrix

import android.annotation.SuppressLint
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import kotlin.math.sqrt

/**
 * Listens to the phone microphone and reports every ~62 ms how loud it is and which
 * frequencies are in it. The caller holds the RECORD_AUDIO permission.
 */
class MicCapture(
    /** Called on the capture thread: loudness (RMS, 0..1) and the 16 band levels (0..12). */
    private val onFrame: (rms: Double, bands: IntArray) -> Unit,
    /** Called on the capture thread when recording ends by itself. */
    private val onFailed: () -> Unit,
) {

    @Volatile
    private var record: AudioRecord? = null

    @SuppressLint("MissingPermission")
    fun start(): Boolean {
        val minBuffer = AudioRecord.getMinBufferSize(SAMPLE_RATE, CHANNEL, ENCODING)
        if (minBuffer <= 0) return false
        var created: AudioRecord? = null
        try {
            created = AudioRecord(MediaRecorder.AudioSource.MIC, SAMPLE_RATE, CHANNEL, ENCODING, maxOf(minBuffer * 2, Fft.SIZE * 4))
            if (created.state != AudioRecord.STATE_INITIALIZED) throw IllegalStateException("not initialised")
            created.startRecording()
        } catch (_: Exception) {
            created?.release()
            return false
        }
        record = created
        Thread({ capture(created) }, "mic-rhythm").start()
        return true
    }

    /** The capture thread notices and releases the recorder itself, so it never reads a released one. */
    fun stop() {
        record = null
    }

    private fun capture(recorder: AudioRecord) {
        val fft = Fft()
        val scaler = BandScaler(minPeak = 0.12f)
        val buffer = ShortArray(SAMPLE_RATE / 16)
        var failed = false
        try {
            while (record === recorder) {
                val count = recorder.read(buffer, 0, buffer.size)
                if (count <= 0) { // an error code: it does not recover by reading again
                    failed = record === recorder
                    break
                }
                var sumSquares = 0.0
                for (i in 0 until count) {
                    val sample = buffer[i] / 32768.0
                    sumSquares += sample * sample
                }
                if (record === recorder) {
                    onFrame(sqrt(sumSquares / count), scaler.scale(fft.bands(buffer, count, SAMPLE_RATE)))
                }
            }
        } finally {
            try {
                recorder.stop()
            } catch (_: Exception) {
            }
            recorder.release()
            if (failed) onFailed()
        }
    }

    private companion object {
        const val SAMPLE_RATE = 44100
        const val CHANNEL = AudioFormat.CHANNEL_IN_MONO
        const val ENCODING = AudioFormat.ENCODING_PCM_16BIT
    }
}
