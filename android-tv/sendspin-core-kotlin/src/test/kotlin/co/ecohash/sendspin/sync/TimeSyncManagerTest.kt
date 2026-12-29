package co.ecohash.sendspin.sync

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.abs

/**
 * Tests for the 2-D Kalman [TimeSyncManager] (shared core).
 *
 * These drive the internal `update(sample, clientReceivedUs)` overload so the
 * receive timestamp is deterministic — all values live in a synthetic
 * monotonic-µs domain, mirroring how System.nanoTime()/1000 feeds it in
 * production. A sign error or unit mixup here silently breaks multi-room sync.
 */
class TimeSyncManagerTest {

    /** Base monotonic time in µs (arbitrary, well away from 0). */
    private val base = 1_000_000_000L

    /**
     * Build a synthetic server/time sample plus the matching receive stamp for a
     * given true server-minus-client [offsetUs] and round-trip [rttUs]. Assumes a
     * symmetric path and zero server processing time so the recovered offset
     * equals [offsetUs] exactly.
     */
    private fun sampleFor(
        t1: Long,
        offsetUs: Long,
        rttUs: Long
    ): Pair<TimeSample, Long> {
        val serverReceived = t1 + rttUs / 2 + offsetUs
        val serverTransmitted = serverReceived
        val clientReceived = t1 + rttUs
        return TimeSample(
            clientTransmitted = t1,
            serverReceived = serverReceived,
            serverTransmitted = serverTransmitted
        ) to clientReceived
    }

    @Test fun `negative rtt samples are rejected`() {
        val mgr = TimeSyncManager()
        // clientReceived earlier than clientTransmitted => rtt < 0.
        val sample = TimeSample(
            clientTransmitted = base + 1_000_000L,
            serverReceived = base,
            serverTransmitted = base + 1_000L
        )
        mgr.update(sample, base)  // receive far before transmit
        assertEquals(0L, mgr.offsetUs.value)
        assertEquals(0L, mgr.rttUs.value)
        assertFalse(mgr.isSynchronized.value)
    }

    @Test fun `absurdly high rtt is rejected`() {
        val mgr = TimeSyncManager()
        val (s, rx) = sampleFor(base, offsetUs = 5_000L, rttUs = 500_000L) // 500ms >> cap
        mgr.update(s, rx)
        assertEquals(0L, mgr.offsetUs.value)
    }

    @Test fun `first valid sample seeds offset and rtt`() {
        val mgr = TimeSyncManager()
        val (s, rx) = sampleFor(base, offsetUs = 123_000L, rttUs = 20_000L)
        mgr.update(s, rx)
        assertEquals("first sample seeds raw offset", 123_000L, mgr.offsetUs.value)
        assertEquals("rtt recovered exactly", 20_000L, mgr.rttUs.value)
    }

    @Test fun `converges to true offset and flips isSynchronized`() {
        val mgr = TimeSyncManager()
        val trueOffset = 250_000L
        var t = base
        repeat(30) {
            val (s, rx) = sampleFor(t, offsetUs = trueOffset, rttUs = 20_000L)
            mgr.update(s, rx)
            t += 1_000_000L // 1s between samples
        }
        val delta = abs(mgr.offsetUs.value - trueOffset)
        assertTrue("offset should converge near true (delta=$delta)", delta < 5_000L)
        assertTrue("filter should report synchronized after clean convergence", mgr.isSynchronized.value)
    }

    @Test fun `outlier is rejected after convergence`() {
        val mgr = TimeSyncManager()
        val trueOffset = 100_000L
        var t = base
        repeat(30) {
            val (s, rx) = sampleFor(t, offsetUs = trueOffset, rttUs = 10_000L)
            mgr.update(s, rx)
            t += 1_000_000L
        }
        val converged = mgr.offsetUs.value
        // A wildly different offset (500ms) at a normal RTT is far outside the
        // tightened covariance — normalized innovation >> 4σ => rejected.
        val (bad, badRx) = sampleFor(t, offsetUs = 600_000L, rttUs = 10_000L)
        mgr.update(bad, badRx)
        val moved = abs(mgr.offsetUs.value - converged)
        assertTrue("outlier must be rejected (moved=$moved)", moved < 20_000L)
    }

    @Test fun `sync interval tightens as filter converges`() {
        val mgr = TimeSyncManager()
        // Before any samples: fast cadence.
        assertEquals(200L, mgr.syncIntervalMs())
        val trueOffset = 0L
        var t = base
        repeat(30) {
            val (s, rx) = sampleFor(t, offsetUs = trueOffset, rttUs = 4_000L)
            mgr.update(s, rx)
            t += 1_000_000L
        }
        assertTrue(mgr.isSynchronized.value)
        // Once synchronized with a tight offset estimate the interval widens.
        assertTrue("interval should widen past the 200ms floor once synced", mgr.syncIntervalMs() >= 500L)
    }

    @Test fun `drift estimate is clamped to physical crystal bounds`() {
        val mgr = TimeSyncManager()
        // Feed samples whose offset ramps 50 ms per second — an implied drift of
        // 50 000 µs/s, physically impossible (real crystals are <±200 ppm).
        // Without the clamp, early loose-covariance updates chase this slope and
        // the coasting projection then swings by seconds (the 96 kHz stall).
        var t = base
        repeat(20) { i ->
            val (s, rx) = sampleFor(t, offsetUs = i * 50_000L, rttUs = 20_000L)
            mgr.update(s, rx)
            assertTrue(
                "drift must stay clamped (got ${mgr.driftPpm()} µs/s at sample $i)",
                abs(mgr.driftPpm()) <= 500.0
            )
            t += 1_000_000L
        }
    }

    @Test fun `re-seeds after a run of clean-RTT samples the filter rejects`() {
        val mgr = TimeSyncManager()
        // Converge tightly at offset A.
        var t = base
        repeat(30) {
            val (s, rx) = sampleFor(t, offsetUs = 100_000L, rttUs = 10_000L)
            mgr.update(s, rx)
            t += 1_000_000L
        }
        assertTrue(mgr.isSynchronized.value)
        // Reality moves to offset B (e.g. the filter had locked onto flood-biased
        // garbage, or the server clock stepped). Every clean-RTT sample at B is a
        // huge σ-outlier vs the tight state — without the escape hatch the filter
        // rejects them forever and never heals.
        repeat(6) {
            val (s, rx) = sampleFor(t, offsetUs = 600_000L, rttUs = 10_000L)
            mgr.update(s, rx)
            t += 1_000_000L
        }
        val delta = abs(mgr.offsetUs.value - 600_000L)
        assertTrue("filter should re-seed onto the new consistent offset (delta=$delta)", delta < 10_000L)
    }

    @Test fun `high-rtt rejection storm coasts on the locked offset without re-seeding`() {
        val mgr = TimeSyncManager()
        var t = base
        repeat(30) {
            val (s, rx) = sampleFor(t, offsetUs = 100_000L, rttUs = 10_000L)
            mgr.update(s, rx)
            t += 1_000_000L
        }
        val locked = mgr.offsetUs.value
        // Audio-flood conditions: RTT far over the cap AND head-of-line-blocking
        // bias in the measured offset. These must all be cap-rejected — the
        // clean-RTT re-seed hatch must NOT fire, and the offset must coast.
        repeat(20) {
            val (s, rx) = sampleFor(t, offsetUs = 900_000L, rttUs = 250_000L)
            mgr.update(s, rx)
            t += 500_000L
        }
        val moved = abs(mgr.offsetUs.value - locked)
        assertTrue("flood storm must coast, not re-seed (moved=$moved)", moved < 5_000L)
    }

    @Test fun `serverToLocalTime subtracts the converged offset`() {
        val mgr = TimeSyncManager()
        val trueOffset = 80_000L
        var t = base
        repeat(30) {
            val (s, rx) = sampleFor(t, offsetUs = trueOffset, rttUs = 6_000L)
            mgr.update(s, rx)
            t += 1_000_000L
        }
        val serverTs = 5_000_000_000L
        val local = mgr.serverToLocalTime(serverTs)
        val recoveredOffset = serverTs - local
        val delta = abs(recoveredOffset - trueOffset)
        assertTrue("serverToLocalTime should invert the offset (delta=$delta)", delta < 5_000L)
    }
}
