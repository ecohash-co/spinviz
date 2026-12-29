package com.sendspin.visualizer

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * visualizer@v1 consumption: mapping raw wire frame fields into normalized
 * [ServerAudioFeatures] and merging them onto a local-FFT snapshot (server
 * wins where present, local FFT is the fallback).
 */
class ServerVisualizerMappingTest {

    private fun localFft() = AudioUniforms(
        bass = 0.1f, mid = 0.2f, treble = 0.3f, energy = 0.4f, beat = 0.5f
    )

    @Test fun `mergeServer with null server is a no-op (pure local FFT fallback)`() {
        val local = localFft()
        assertEquals(local, local.mergeServer(null))
    }

    @Test fun `mergeServer overlays server fields and keeps local where server is null`() {
        val local = localFft()
        val server = ServerAudioFeatures(loudness = 0.9f, beat = 1f, bass = null, mid = 0.7f)
        val merged = local.mergeServer(server)
        assertEquals("server loudness wins → energy", 0.9f, merged.energy, 1e-6f)
        assertEquals("server beat wins", 1f, merged.beat, 1e-6f)
        assertEquals("server mid wins", 0.7f, merged.mid, 1e-6f)
        // bass had no server value → local FFT fallback retained.
        assertEquals("local bass fallback", 0.1f, merged.bass, 1e-6f)
        assertEquals("local treble fallback", 0.3f, merged.treble, 1e-6f)
    }

    @Test fun `features normalizes u16 loudness and u8 peak`() {
        val f = ServerVisualizerMapping.features(
            loudness = 65535, isDownbeat = null, peakStrength = 255, spectrum = null,
            scale = "log", fMin = 40, fMax = 16_000
        )
        assertEquals(1f, f.loudness!!, 1e-6f)
        // No downbeat but full onset strength → beat from peak.
        assertEquals(1f, f.beat!!, 1e-6f)
    }

    @Test fun `features downbeat is a full beat pulse regardless of peak`() {
        val f = ServerVisualizerMapping.features(
            loudness = null, isDownbeat = true, peakStrength = 0, spectrum = null,
            scale = "log", fMin = 40, fMax = 16_000
        )
        assertEquals(1f, f.beat!!, 1e-6f)
    }

    @Test fun `features with no beat inputs leaves beat null (local FFT fallback)`() {
        val f = ServerVisualizerMapping.features(
            loudness = 100, isDownbeat = null, peakStrength = null, spectrum = null,
            scale = "log", fMin = 40, fMax = 16_000
        )
        assertNull(f.beat)
        assertNull(f.bass)  // no spectrum → no bands
    }

    @Test fun `spectrum bands split by centre frequency`() {
        // 48 log-spaced bins from 40..16000 Hz. Put energy only in the first bin
        // (≈40 Hz → bass) and last bin (≈16000 Hz → treble).
        val bins = IntArray(48) { 0 }
        bins[0] = 65535   // ~40 Hz → bass band
        bins[47] = 65535  // ~16000 Hz → treble band
        val f = ServerVisualizerMapping.features(
            loudness = null, isDownbeat = null, peakStrength = null, spectrum = bins,
            scale = "log", fMin = 40, fMax = 16_000
        )
        assertTrue("bass band should be energized", f.bass!! > 0f)
        assertTrue("treble band should be energized", f.treble!! > 0f)
        assertEquals("mid band silent", 0f, f.mid!!, 1e-6f)
        assertEquals("normalized spectrum length preserved", 48, f.spectrum!!.size)
    }

    @Test fun `bandsFromSpectrum log scale classifies known bins`() {
        val bins = FloatArray(48) { 1f }  // flat spectrum
        val (bass, mid, treble) = ServerVisualizerMapping.bandsFromSpectrum(bins, "log", 40, 16_000)
        // Flat input → each occupied band averages to 1.0.
        assertEquals(1f, bass, 1e-6f)
        assertEquals(1f, mid, 1e-6f)
        assertEquals(1f, treble, 1e-6f)
    }
}
