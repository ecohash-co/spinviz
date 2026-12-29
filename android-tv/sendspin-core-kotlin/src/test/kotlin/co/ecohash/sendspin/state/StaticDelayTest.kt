package co.ecohash.sendspin.state

import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * I-6 static-delay pure logic. Range is the SPEC range 0–5000 (see
 * [StaticDelay] for the deliberate reconciliation away from the companion app's old
 * −5000 floor: negative values only arrive from an out-of-spec server and now
 * clamp to 0).
 */
class StaticDelayTest {

    @Test fun `clamp passes through in-range values`() {
        assertEquals(0, StaticDelay.clamp(0))
        assertEquals(250, StaticDelay.clamp(250))
        assertEquals(5_000, StaticDelay.clamp(5_000))
    }

    @Test fun `clamp caps at the spec ceiling`() {
        assertEquals(StaticDelay.MAX_MS, StaticDelay.clamp(5_001))
        assertEquals(StaticDelay.MAX_MS, StaticDelay.clamp(999_999))
    }

    @Test fun `clamp floors negative out-of-spec values at zero`() {
        // Spec: static_delay_ms is 0–5000; there is no negative wire value.
        assertEquals(StaticDelay.MIN_MS, StaticDelay.clamp(-1))
        assertEquals(StaticDelay.MIN_MS, StaticDelay.clamp(-250))
        assertEquals(StaticDelay.MIN_MS, StaticDelay.clamp(-999_999))
        assertEquals(0, StaticDelay.MIN_MS)
    }

    @Test fun `resolve clamps a present value`() {
        assertEquals(250, StaticDelay.resolve(250, fallbackMs = 100))
        assertEquals(5_000, StaticDelay.resolve(80_000, fallbackMs = 100))
        assertEquals(0, StaticDelay.resolve(-42, fallbackMs = 100))
    }

    @Test fun `resolve falls back when the command carried no value`() {
        // Android TV keeps its current value; the companion app passes fallback 0.
        assertEquals(100, StaticDelay.resolve(null, fallbackMs = 100))
        assertEquals(0, StaticDelay.resolve(null, fallbackMs = 0))
        // Even the fallback is clamped (defensive: a stale persisted value).
        assertEquals(5_000, StaticDelay.resolve(null, fallbackMs = 99_999))
    }

    @Test fun `toMicros converts for the playout-target subtraction`() {
        assertEquals(0L, StaticDelay.toMicros(0))
        assertEquals(250_000L, StaticDelay.toMicros(250))
        assertEquals(5_000_000L, StaticDelay.toMicros(5_000))
    }
}
