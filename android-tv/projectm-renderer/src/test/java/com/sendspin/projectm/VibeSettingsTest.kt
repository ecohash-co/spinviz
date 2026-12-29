package com.sendspin.projectm

import org.junit.Assert.assertEquals
import org.junit.Test

class VibeSettingsTest {

    @Test
    fun `defaults shuffle the signature rotation at its authored dwell`() {
        val defaults = VibeSettings()
        // VIBE: first run must never sit on one frozen preset.
        assertEquals(ShuffleMode.VIBE, defaults.shuffleMode)
        // 45s: the signature rotation is contrast-sequenced for a 45s dwell.
        assertEquals(45, defaults.shuffleDuration)
    }

    @Test
    fun `unknown shuffle key falls back to vibe`() {
        assertEquals(ShuffleMode.VIBE, ShuffleMode.fromPrefsKey("bogus"))
    }
}
