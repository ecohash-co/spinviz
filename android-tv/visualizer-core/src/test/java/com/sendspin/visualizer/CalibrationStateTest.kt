package com.sendspin.visualizer

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class CalibrationStateTest {

    private fun enabledState() = CalibrationState { true }

    @Test fun `enabled gate rejects non-debug builds`() {
        assertFalse(CalibrationState.enabled(debug = false, requested = true))
        assertFalse(CalibrationState.enabled(debug = false, requested = false))
        assertFalse(CalibrationState.enabled(debug = true, requested = false))
        assertTrue(CalibrationState.enabled(debug = true, requested = true))
    }

    @Test fun `disabled by default`() {
        val state = CalibrationState()
        assertNull(state.update(beat = 1f, frameIndex = 0, nowMs = 1000.0, tTapMs = 900.0))
        assertNull(state.update(beat = 1f, frameIndex = 1, nowMs = 1200.0, tTapMs = 1100.0))
    }

    @Test fun `disabled state resets when gated off`() {
        var on = true
        val state = CalibrationState { on }
        val first = state.update(1f, 0, 1000.0, 990.0)
        assertNotNull(first)
        on = false
        assertNull(state.update(1f, 1, 1016.0, 1000.0))
        on = true
        // Fresh edge required after re-enable (prevBeat was reset).
        val after = state.update(1f, 2, 1033.0, 1020.0)
        assertTrue(after!!.markerOn)
        assertNotNull(after.logLine)
    }

    @Test fun `rising edge lights marker for exactly two frames`() {
        val state = enabledState()
        // quiet first
        assertFalse(state.update(0f, 0, 900.0, 0.0)!!.markerOn)
        val edge = state.update(1f, 10, 1000.0, 980.0)!!
        assertTrue(edge.markerOn)
        assertNotNull(edge.logLine)
        assertEquals(10, edge.frameIndex)
        // held frame 2 (beat still high — not a new edge)
        val hold = state.update(1f, 11, 1016.0, 980.0)!!
        assertTrue(hold.markerOn)
        assertNull(hold.logLine)
        // frame 3: off
        val off = state.update(0.5f, 12, 1033.0, 980.0)!!
        assertFalse(off.markerOn)
        assertNull(off.logLine)
    }

    @Test fun `no edge without crossing threshold`() {
        val state = enabledState()
        state.update(0.0f, 0, 1000.0, 0.0)
        val below = state.update(0.98f, 1, 1033.0, 1000.0)!!
        assertFalse(below.markerOn)
        assertNull(below.logLine)
        // staying high is not a new edge
        val high = state.update(1.0f, 2, 1066.0, 1040.0)!!
        assertTrue(high.markerOn)
        val stillHigh = state.update(1.0f, 3, 1100.0, 1040.0)!!
        assertTrue(stillHigh.markerOn) // second hold frame
        val after = state.update(1.0f, 4, 1133.0, 1040.0)!!
        assertFalse(after.markerOn) // hold expired, no new edge
        assertNull(after.logLine)
    }

    @Test fun `edge within cooldown is ignored`() {
        val state = enabledState()
        val first = state.update(1f, 0, 1000.0, 980.0)!!
        assertNotNull(first.logLine)
        // decay then re-rise at +100 ms (< 200 ms cooldown)
        state.update(0.2f, 1, 1016.0, 980.0)
        val early = state.update(1f, 2, 1100.0, 1090.0)!!
        assertFalse(early.markerOn)
        assertNull(early.logLine)
        // after cooldown elapses the next edge is accepted
        state.update(0.2f, 3, 1150.0, 1090.0)
        val accepted = state.update(1f, 4, 1250.0, 1240.0)!!
        assertTrue(accepted.markerOn)
        assertNotNull(accepted.logLine)
        assertEquals(4, accepted.frameIndex)
    }

    @Test fun `frame counter stripe is modulo 256 MSB left`() {
        assertArrayEquals(intArrayOf(0, 0, 0, 0, 0, 0, 0, 0), CalibrationState.stripeBits(0))
        assertArrayEquals(intArrayOf(0, 0, 0, 0, 0, 0, 0, 1), CalibrationState.stripeBits(1))
        assertArrayEquals(intArrayOf(0, 0, 0, 0, 0, 0, 1, 0), CalibrationState.stripeBits(2))
        assertArrayEquals(intArrayOf(1, 0, 0, 0, 0, 0, 0, 0), CalibrationState.stripeBits(128))
        assertArrayEquals(intArrayOf(1, 1, 1, 1, 1, 1, 1, 1), CalibrationState.stripeBits(255))
        assertArrayEquals(intArrayOf(0, 0, 0, 0, 0, 0, 0, 0), CalibrationState.stripeBits(256))
        assertArrayEquals(intArrayOf(0, 0, 0, 0, 0, 0, 0, 1), CalibrationState.stripeBits(257))
        assertArrayEquals(
            intArrayOf(0, 1, 0, 1, 1, 0, 1, 0),
            CalibrationState.stripeBits(0x5A),
        )
    }

    @Test fun `log line format`() {
        assertEquals(
            "calib t_tap=1000.0 t_present=1016.7 frame=42 audio_latency_ms=37.5",
            CalibrationState.formatLogLine(1000.0, 1016.7, 42, 37.5),
        )
        assertEquals(
            "calib t_tap=1000.0 t_present=1016.7 frame=42 audio_latency_ms=na",
            CalibrationState.formatLogLine(1000.0, 1016.7, 42, null),
        )
        assertEquals(
            "calib t_tap=1000.0 t_present=1016.7 frame=42 audio_latency_ms=na",
            CalibrationState.formatLogLine(1000.0, 1016.7, 42, Double.NaN),
        )
        assertEquals(
            "calib t_tap=0.0 t_present=0.0 frame=0 audio_latency_ms=0.0",
            CalibrationState.formatLogLine(0.0, 0.0, 0, 0.0),
        )
    }

    @Test fun `log line carries tap and present times from the accepted edge`() {
        val state = enabledState()
        val frame = state.update(beat = 1f, frameIndex = 7, nowMs = 1234.56, tTapMs = 1200.24, audioLatencyMs = 12.34)!!
        assertEquals(
            "calib t_tap=1200.2 t_present=1234.6 frame=7 audio_latency_ms=12.3",
            frame.logLine,
        )
        assertEquals(7, frame.frameIndex)
    }
}
