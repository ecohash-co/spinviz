package com.sendspin.visualizer.fluid

import com.sendspin.visualizer.AudioUniforms
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.pow

/**
 * Audio-conditioner gates (design §3.1/§7.1): the MEASURED gain table, the
 * rig-style FFT-mean energy (NOT the app's time-domain RMS), spectral
 * centroid on synthetic spectra, flux self-normalization, and the sticky
 * beat edge.
 */
class FluidConditionerTest {

    private fun uniforms(
        bass: Float = 0f,
        mid: Float = 0f,
        treble: Float = 0f,
        mags: FloatArray = FloatArray(512),
    ) = AudioUniforms(bass = bass, mid = mid, treble = treble, fftMagnitudes = mags)

    @Test
    fun `measured gain table conditions band drives`() {
        val c = FluidConditioner()
        // Typical measured magnitudes (gen-5 incense finding).
        val f = c.update(uniforms(bass = 0.04f, mid = 0.002f, treble = 0.0008f), beatValue = 0f)
        assertEquals((0.04f * 12f).pow(0.8f), f.nB, 1e-5f)
        assertEquals((0.002f * 150f).pow(0.8f), f.nM, 1e-5f)
        assertEquals((0.0008f * 400f).pow(0.8f), f.nT, 1e-5f)
    }

    @Test
    fun `drives clamp to one before shaping`() {
        val c = FluidConditioner()
        val f = c.update(uniforms(bass = 0.5f), beatValue = 0f) // 0.5*12 = 6 -> clamp 1
        assertEquals(1f, f.nB, 1e-6f)
    }

    @Test
    fun `energy is rig-style fft mean, not time-domain rms`() {
        val c = FluidConditioner()
        // Flat magnitude 0.0016 across all bins -> mean 0.0016; EMA 0.3 of it.
        val mags = FloatArray(512) { 0.0016f }
        var f = FluidConductor.Features()
        repeat(200) { f = c.update(uniforms(mags = mags), beatValue = 0f) }
        val settled = 0.0016f // EMA converges to the raw mean
        assertEquals((settled * 300f).coerceAtMost(1f).pow(0.8f), f.nE, 5e-3f)
        // And slowEnergy converges to the same level (alpha 0.015 is slower).
        assertTrue("nS should be rising toward nE", f.nS > 0.1f)
    }

    @Test
    fun `centroid maps low and high tones to window ends`() {
        // Pure ~100 Hz: bin 2 at 46.9 Hz/bin.
        val low = FluidConditioner()
        val lowMags = FloatArray(512).also { it[2] = 0.5f }
        var f = FluidConductor.Features()
        repeat(100) { f = low.update(uniforms(mags = lowMags), beatValue = 0f) }
        assertTrue("100 Hz should sit near the low end (got ${f.cent})", f.cent < 0.15f)

        // Pure ~5 kHz: bin 107.
        val high = FluidConditioner()
        val highMags = FloatArray(512).also { it[107] = 0.5f }
        repeat(100) { f = high.update(uniforms(mags = highMags), beatValue = 0f) }
        assertTrue("5 kHz should sit near the high end (got ${f.cent})", f.cent > 0.8f)
    }

    @Test
    fun `flux self-normalizes to its running mean`() {
        val c = FluidConditioner()
        val quiet = FloatArray(512) { 0.001f }
        val loud = FloatArray(512) { 0.002f }
        var f = FluidConductor.Features()
        // Alternate small changes to establish a baseline flux mean.
        repeat(400) {
            f = c.update(uniforms(mags = if (it % 2 == 0) loud else quiet), beatValue = 0f)
        }
        val baseline = f.nFlux
        assertTrue("baseline flux ratio should be O(1), got $baseline", baseline in 0.2f..3f)
        // A spike 10x the alternation must push the ratio well above the
        // burst gate.
        val spike = FloatArray(512) { 0.012f }
        f = c.update(uniforms(mags = spike), beatValue = 0f)
        assertTrue("spike should exceed burst gate (got ${f.nFlux})", f.nFlux > 2.0f)
    }

    @Test
    fun `beat edge is rising-edge only and sticky until consumed`() {
        val c = FluidConditioner()
        c.update(uniforms(), beatValue = 0f)
        var f = c.update(uniforms(), beatValue = 1f)
        assertTrue("rising edge", f.beatEdge)
        f = c.update(uniforms(), beatValue = 1f)
        assertFalse("held high is not a new edge", f.beatEdge)
        // Sticky hand-off: the edge waits for the GL thread.
        assertTrue(c.consumeBeatEdge())
        assertFalse("consumed edge does not repeat", c.consumeBeatEdge())
        // Decay below then re-fire.
        c.update(uniforms(), beatValue = 0.5f)
        f = c.update(uniforms(), beatValue = 1f)
        assertTrue(f.beatEdge)
        assertTrue(c.consumeBeatEdge())
    }
}
