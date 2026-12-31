package com.tuancr.idotmatrix

import kotlin.math.PI
import kotlin.math.sin
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class SpectrumTest {

    private fun tone(hz: Double, amplitude: Double = 0.5) =
        ShortArray(Fft.SIZE) { (sin(2 * PI * hz * it / 44100) * amplitude * 32767).toInt().toShort() }

    private fun loudest(bands: FloatArray) = bands.indices.maxByOrNull { bands[it] }!!

    @Test
    fun aToneShowsUpInItsBand() {
        // 16 bands from 80 Hz to 8 kHz, each 1.33 times as high as the one before
        for ((hz, band) in listOf(95.0 to 0, 440.0 to 5, 1000.0 to 8, 7000.0 to 15)) {
            val found = loudest(Fft().bands(tone(hz), Fft.SIZE, 44100))
            assertTrue("$hz Hz in band $found instead of $band", found in band - 1..band + 1)
        }
    }

    @Test
    fun everyBandCanLightUpWithFewBins() { // the smallest capture of a Visualizer
        val bands = Fft.groupIntoBands(FloatArray(64) { 1f }, 44100)
        assertTrue(bands.all { it > 0f })
    }

    @Test
    fun visualizerRateIsInMillihertz() {
        val fft = ByteArray(1024)
        val bin = (1000 / (44100 / 2.0 / 512)).toInt() // 1 kHz
        fft[bin * 2] = 100
        assertTrue(loudest(Fft.bandsOfVisualizer(fft, 44_100_000)!!) in 7..9)
    }

    @Test
    fun silenceShowsNothingAndMusicFillsTheBars() {
        val scaler = BandScaler(minPeak = 0.12f)
        assertTrue(scaler.scale(FloatArray(16) { 0.01f }).all { it == 0 })
        val levels = scaler.scale(FloatArray(16) { it.toFloat() })
        assertEquals(BandScaler.MAX_LEVEL, levels.max())
        assertEquals(0, levels.min())
    }

    @Test
    fun compensationKeepsFlatInputFromLeaningLeft() {
        // Flat (per-band equal) magnitudes must not render as a left-leaning slope:
        // the rising per-band gain lifts the treble end so all bars fill evenly.
        val scaler = BandScaler(minPeak = 0.01f)
        val levels = scaler.scale(FloatArray(16) { 1f })
        assertEquals(BandScaler.MAX_LEVEL, levels[15])
        assertTrue(levels[15] > levels[0])
        assertTrue((0 until levels.lastIndex).all { levels[it] <= levels[it + 1] })
    }

    @Test
    fun quietRoomNoiseStaysSilent() {
        val random = java.util.Random(3)
        val noise = ShortArray(Fft.SIZE) { (random.nextGaussian() * 40).toInt().toShort() } // about -58 dB
        val scaler = BandScaler(minPeak = 0.12f)
        assertTrue(scaler.scale(Fft().bands(noise, Fft.SIZE, 44100)).all { it == 0 })
    }
}
