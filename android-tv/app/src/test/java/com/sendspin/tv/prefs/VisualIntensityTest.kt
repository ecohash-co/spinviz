package com.sendspin.tv.prefs

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Pure-logic tests for the visual-intensity mapping. The enum is nested in
 * VizPrefs but doesn't touch Context, so it's JVM-testable without Robolectric.
 */
class VisualIntensityTest {

    @Test fun `unknown or null key falls back to ENERGETIC default`() {
        assertEquals(VizPrefs.Intensity.ENERGETIC, VizPrefs.Intensity.fromKey(null))
        assertEquals(VizPrefs.Intensity.ENERGETIC, VizPrefs.Intensity.fromKey(""))
        assertEquals(VizPrefs.Intensity.ENERGETIC, VizPrefs.Intensity.fromKey("NOPE"))
    }

    @Test fun `each level round-trips by name`() {
        for (level in VizPrefs.Intensity.entries) {
            assertEquals(level, VizPrefs.Intensity.fromKey(level.name))
        }
    }

    @Test fun `reactivity increases monotonically calm to energetic`() {
        val order = listOf(
            VizPrefs.Intensity.CALM,
            VizPrefs.Intensity.BALANCED,
            VizPrefs.Intensity.ENERGETIC,
        )
        for (i in 1 until order.size) {
            assertTrue("beatSensitivity must rise", order[i].beatSensitivity > order[i - 1].beatSensitivity)
            assertTrue("pcmGain must rise", order[i].pcmGain >= order[i - 1].pcmGain)
        }
    }

    @Test fun `energetic preserves full-strength signal`() {
        assertEquals(1.0f, VizPrefs.Intensity.ENERGETIC.beatSensitivity)
        assertEquals(1.0f, VizPrefs.Intensity.ENERGETIC.pcmGain)
    }
}
