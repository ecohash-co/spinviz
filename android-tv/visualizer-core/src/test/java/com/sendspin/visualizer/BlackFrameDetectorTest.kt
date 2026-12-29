package com.sendspin.visualizer

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class BlackFrameDetectorTest {

    private fun detector() = BlackFrameDetector(warmupMs = 3_000, requiredConsecutive = 3)

    @Test
    fun `fires after warmup plus required consecutive black samples with audio`() {
        val d = detector()
        // t=0 establishes the preset; warmup runs until t=3000.
        assertFalse(d.sample("a", 0, isBlack = true, audioActive = true))
        assertFalse(d.sample("a", 1_000, isBlack = true, audioActive = true))
        assertFalse(d.sample("a", 2_999, isBlack = true, audioActive = true))
        // Post-warmup: three consecutive black samples confirm.
        assertFalse(d.sample("a", 3_000, isBlack = true, audioActive = true))
        assertFalse(d.sample("a", 3_700, isBlack = true, audioActive = true))
        assertTrue(d.sample("a", 4_400, isBlack = true, audioActive = true))
    }

    @Test
    fun `fires only once per preset`() {
        val d = detector()
        d.sample("a", 0, isBlack = true, audioActive = true)
        d.sample("a", 3_000, isBlack = true, audioActive = true)
        d.sample("a", 3_700, isBlack = true, audioActive = true)
        assertTrue(d.sample("a", 4_400, isBlack = true, audioActive = true))
        // Continued black frames never re-fire for the same preset.
        assertFalse(d.sample("a", 5_100, isBlack = true, audioActive = true))
        assertFalse(d.sample("a", 60_000, isBlack = true, audioActive = true))
    }

    @Test
    fun `non-black sample resets the consecutive count`() {
        val d = detector()
        d.sample("a", 0, isBlack = true, audioActive = true)
        d.sample("a", 3_000, isBlack = true, audioActive = true)
        d.sample("a", 3_700, isBlack = true, audioActive = true)
        // A single lit frame proves the preset renders — start over.
        assertFalse(d.sample("a", 4_400, isBlack = false, audioActive = true))
        assertFalse(d.sample("a", 5_100, isBlack = true, audioActive = true))
        assertFalse(d.sample("a", 5_800, isBlack = true, audioActive = true))
        assertTrue(d.sample("a", 6_500, isBlack = true, audioActive = true))
    }

    @Test
    fun `silence never accumulates evidence`() {
        val d = detector()
        d.sample("a", 0, isBlack = true, audioActive = true)
        // Black frames without audio are expected (nothing to react to).
        assertFalse(d.sample("a", 3_000, isBlack = true, audioActive = false))
        assertFalse(d.sample("a", 3_700, isBlack = true, audioActive = false))
        assertFalse(d.sample("a", 4_400, isBlack = true, audioActive = false))
        assertFalse(d.sample("a", 60_000, isBlack = true, audioActive = false))
        // Audio pause mid-count resets accumulated evidence.
        d.sample("a", 61_000, isBlack = true, audioActive = true)
        d.sample("a", 62_000, isBlack = true, audioActive = true)
        assertFalse(d.sample("a", 63_000, isBlack = true, audioActive = false))
        assertFalse(d.sample("a", 64_000, isBlack = true, audioActive = true))
        assertFalse(d.sample("a", 65_000, isBlack = true, audioActive = true))
        assertTrue(d.sample("a", 66_000, isBlack = true, audioActive = true))
    }

    @Test
    fun `preset change resets warmup and count`() {
        val d = detector()
        d.sample("a", 0, isBlack = true, audioActive = true)
        d.sample("a", 3_000, isBlack = true, audioActive = true)
        d.sample("a", 3_700, isBlack = true, audioActive = true)
        // Switch to preset b: warmup restarts from t=4400.
        assertFalse(d.sample("b", 4_400, isBlack = true, audioActive = true))
        assertFalse(d.sample("b", 6_000, isBlack = true, audioActive = true))
        // Post-warmup for b (>= 7400).
        assertFalse(d.sample("b", 7_400, isBlack = true, audioActive = true))
        assertFalse(d.sample("b", 8_100, isBlack = true, audioActive = true))
        assertTrue(d.sample("b", 8_800, isBlack = true, audioActive = true))
    }

    @Test
    fun `reset clears fired state`() {
        val d = detector()
        d.sample("a", 0, isBlack = true, audioActive = true)
        d.sample("a", 3_000, isBlack = true, audioActive = true)
        d.sample("a", 3_700, isBlack = true, audioActive = true)
        assertTrue(d.sample("a", 4_400, isBlack = true, audioActive = true))
        d.reset()
        // Same preset key can be re-confirmed after a reset (fresh playlist load).
        assertFalse(d.sample("a", 10_000, isBlack = true, audioActive = true))
        assertFalse(d.sample("a", 13_000, isBlack = true, audioActive = true))
        assertFalse(d.sample("a", 13_700, isBlack = true, audioActive = true))
        assertTrue(d.sample("a", 14_400, isBlack = true, audioActive = true))
    }
}
