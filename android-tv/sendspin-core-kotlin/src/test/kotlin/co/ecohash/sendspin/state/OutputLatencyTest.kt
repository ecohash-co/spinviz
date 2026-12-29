package co.ecohash.sendspin.state

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Output-latency pure logic. The point of these tests is the ADDITIVE-ONLY
 * guarantee: a missing/failed device measurement must leave playout exactly as
 * it was before measurement existed (device term 0, operator trim intact),
 * while a real measurement adds the term the software frame counter cannot
 * see (see [OutputLatency] for why that blind spot exists and why
 * [StaticDelay]'s 0–5000 clamp cannot express it).
 */
class OutputLatencyTest {

    @Test fun `sanitize rejects negative reports as unmeasured`() {
        assertEquals(OutputLatency.UNKNOWN_US, OutputLatency.sanitize(-1))
        assertEquals(OutputLatency.UNKNOWN_US, OutputLatency.sanitize(-100_000))
        assertEquals(OutputLatency.UNKNOWN_US, OutputLatency.sanitize(Long.MIN_VALUE))
    }

    @Test fun `sanitize passes through plausible reports`() {
        assertEquals(0L, OutputLatency.sanitize(0))
        assertEquals(250_000L, OutputLatency.sanitize(250_000))
        assertEquals(OutputLatency.MAX_US, OutputLatency.sanitize(OutputLatency.MAX_US))
    }

    @Test fun `sanitize clamps implausibly large reports`() {
        assertEquals(OutputLatency.MAX_US, OutputLatency.sanitize(5_000_000))
        assertEquals(OutputLatency.MAX_US, OutputLatency.sanitize(Long.MAX_VALUE))
        // Clamped, not rejected: a slow device is still a measured device.
        assertTrue(OutputLatency.isMeasured(OutputLatency.sanitize(5_000_000)))
    }

    @Test fun `isMeasured accepts the usable range including zero`() {
        assertTrue(OutputLatency.isMeasured(0))
        assertTrue(OutputLatency.isMeasured(120_000))
        assertTrue(OutputLatency.isMeasured(OutputLatency.MAX_US))
        // Above MAX_US is still a (clamped) measurement; only negatives are not.
        assertTrue(OutputLatency.isMeasured(5_000_000))

        assertFalse(OutputLatency.isMeasured(OutputLatency.UNKNOWN_US))
        assertFalse(OutputLatency.isMeasured(-1))
        assertFalse(OutputLatency.isMeasured(Long.MIN_VALUE))
    }

    @Test fun `a failed measurement leaves playout unchanged`() {
        assertEquals(0L, OutputLatency.toStaticDelayUs(OutputLatency.UNKNOWN_US, 0))
        assertEquals(0L, OutputLatency.toStaticDelayUs(-100_000, 0))
    }

    @Test fun `operator extra still applies when the measurement failed`() {
        assertEquals(250_000L, OutputLatency.toStaticDelayUs(OutputLatency.UNKNOWN_US, 250))
        assertEquals(250_000L, OutputLatency.toStaticDelayUs(-100_000, 250))
    }

    @Test fun `a measured device latency is added to the operator extra`() {
        assertEquals(120_000L, OutputLatency.toStaticDelayUs(120_000, 0))
        assertEquals(370_000L, OutputLatency.toStaticDelayUs(120_000, 250))
    }

    @Test fun `an out-of-range report is clamped before it is applied`() {
        // The clamped excess is dropped from the union, not carried past MAX_US.
        assertEquals(OutputLatency.MAX_US, OutputLatency.toStaticDelayUs(5_000_000, 0))
        assertEquals(OutputLatency.MAX_US, OutputLatency.toStaticDelayUs(Long.MAX_VALUE, 0))
    }

    @Test fun `a negative operator extra is floored and never yields a negative delay`() {
        assertEquals(0L, OutputLatency.toStaticDelayUs(0, -5))
        assertEquals(0L, OutputLatency.toStaticDelayUs(OutputLatency.UNKNOWN_US, -5))
        // Only the operator term is floored — a measured device term survives.
        assertEquals(50_000L, OutputLatency.toStaticDelayUs(50_000, -250))
    }

    @Test fun `the delay is non-negative and monotonic across the whole input space`() {
        val measurements = listOf(
            Long.MIN_VALUE,
            -1_000_000L,
            -1L,
            0L,
            1L,
            250_000L,
            OutputLatency.MAX_US,
            OutputLatency.MAX_US + 1,
            Long.MAX_VALUE,
        )
        val operatorExtras = listOf(Int.MIN_VALUE, -5_000, -1, 0, 1, 250, 5_000, Int.MAX_VALUE)

        for (operatorMs in operatorExtras) {
            var previousUs = -1L
            for (measuredUs in measurements) {
                val delayUs = OutputLatency.toStaticDelayUs(measuredUs, operatorMs)
                assertTrue(
                    "toStaticDelayUs($measuredUs, $operatorMs) = $delayUs must be >= 0",
                    delayUs >= 0L,
                )
                // More measured latency can never schedule audio earlier.
                assertTrue(
                    "toStaticDelayUs must be non-decreasing in measuredUs ($operatorMs)",
                    delayUs >= previousUs,
                )
                previousUs = delayUs
            }
        }
    }

    @Test fun `the operator term survives an absurd operator delay`() {
        // Guards against an overflow/negation bug in the ms → µs step: the
        // largest Int still converts to a positive microsecond term.
        assertTrue(OutputLatency.toStaticDelayUs(0, Int.MAX_VALUE) > 0L)
        assertEquals(0L, OutputLatency.toStaticDelayUs(0, Int.MIN_VALUE))
    }
}