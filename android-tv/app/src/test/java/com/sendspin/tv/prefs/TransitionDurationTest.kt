package com.sendspin.tv.prefs

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class TransitionDurationTest {

    @Test
    fun `defaults to medium`() {
        assertEquals(VizPrefs.TransitionDuration.MEDIUM, VizPrefs.TransitionDuration.fromKey(null))
        assertEquals(VizPrefs.TransitionDuration.MEDIUM, VizPrefs.TransitionDuration.fromKey("nope"))
    }

    @Test
    fun `off is hard cut with zero seconds`() {
        val off = VizPrefs.TransitionDuration.OFF
        assertTrue(off.hardCut)
        assertEquals(0.0, off.seconds, 0.0)
        assertEquals(0, off.millis)
    }

    @Test
    fun `soft options are in the 300-800ms-ish band`() {
        for (td in listOf(
            VizPrefs.TransitionDuration.SHORT,
            VizPrefs.TransitionDuration.MEDIUM,
            VizPrefs.TransitionDuration.LONG,
        )) {
            assertFalse(td.hardCut)
            assertTrue("${td.name} too short", td.seconds >= 0.3)
            assertTrue("${td.name} too long", td.seconds <= 1.0)
            assertEquals((td.seconds * 1000).toInt(), td.millis)
        }
    }
}
