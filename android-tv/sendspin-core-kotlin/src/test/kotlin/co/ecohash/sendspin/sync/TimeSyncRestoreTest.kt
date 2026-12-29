package co.ecohash.sendspin.sync

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.abs

/**
 * Carrying clock convergence across a client restart.
 *
 * This exists because of a measured failure (the companion app, 2026-08-05): an app
 * restart 25 s before playback left the filter cold, so the player started in
 * immediate mode ~1.4 s out of phase with the other speaker in the group and
 * stayed there for 1m44s. Cold convergence is slow on a noisy path — with
 * rtt≈67 ms the measurement noise is (16.8 ms)², so σ_offset needs ~70 accepted
 * samples to cross the 2 ms sync threshold.
 *
 * The restore path is security-of-timing critical in the same way the filter
 * math is: a sign error on the suspend correction, or trusting a snapshot from
 * a previous boot, would put a speaker confidently and silently out of phase —
 * which is worse than being obviously unsynchronized.
 */
class TimeSyncRestoreTest {

    private val base = 1_000_000_000L

    private fun sampleFor(t1: Long, offsetUs: Long, rttUs: Long): Pair<TimeSample, Long> {
        val serverReceived = t1 + rttUs / 2 + offsetUs
        return TimeSample(
            clientTransmitted = t1,
            serverReceived = serverReceived,
            serverTransmitted = serverReceived
        ) to (t1 + rttUs)
    }

    /** Drive a filter to convergence at a known offset and return it. */
    private fun converged(offsetUs: Long, rttUs: Long = 2_000L, samples: Int = 60): TimeSyncManager {
        val f = TimeSyncManager()
        repeat(samples) { i ->
            val (s, rx) = sampleFor(base + i * 200_000L, offsetUs, rttUs)
            f.update(s, rx)
        }
        return f
    }

    @Test
    fun `a converged filter yields a snapshot, a fresh one does not`() {
        assertNull(TimeSyncManager().snapshot())
        val snap = converged(offsetUs = 5_000_000L).snapshot()
        assertNotNull(snap)
        assertTrue(abs(snap!!.offsetUs - 5_000_000L) < 2_000L)
    }

    @Test
    fun `restoring skips the cold convergence entirely`() {
        val snap = converged(offsetUs = 5_000_000L).snapshot()!!

        val fresh = TimeSyncManager()
        assertFalse("a fresh filter is not synchronized", fresh.isSynchronized.value)

        // Restore one second later in the same monotonic epoch.
        val restoredAt = snap.anchorMonotonicUs + 1_000_000L
        assertTrue(fresh.restore(snap, monotonicFrozenUs = 0L, nowUs = restoredAt))

        // The whole point: synchronized immediately, with no live samples at all.
        assertTrue("restore must not require live samples", fresh.isSynchronized.value)
        assertTrue(abs(fresh.offsetUs.value - 5_000_000L) < 10_000L)
    }

    @Test
    fun `suspend is added to the offset, not subtracted`() {
        // The sign here is the whole ballgame: CLOCK_MONOTONIC freezes in deep
        // sleep while the server's clock keeps running, so the offset
        // (server - local) GROWS by the frozen duration. Getting this backwards
        // would double the error instead of removing it.
        val snap = converged(offsetUs = 5_000_000L).snapshot()!!
        val frozenUs = 30_000_000L  // 30 s asleep

        val f = TimeSyncManager()
        assertTrue(
            f.restore(
                snap,
                monotonicFrozenUs = frozenUs,
                nowUs = snap.anchorMonotonicUs + 1_000_000L
            )
        )
        val expected = 5_000_000L + frozenUs
        assertTrue(
            "offset should be ~${expected}µs, was ${f.offsetUs.value}",
            abs(f.offsetUs.value - expected) < 50_000L
        )
    }

    @Test
    fun `a snapshot from a different monotonic epoch is refused`() {
        // A reboot restarts CLOCK_MONOTONIC, so "now" lands before the anchor.
        // Restoring across that would apply an offset measured against a clock
        // that no longer exists.
        val snap = converged(offsetUs = 5_000_000L).snapshot()!!
        val f = TimeSyncManager()
        assertFalse(f.restore(snap, nowUs = snap.anchorMonotonicUs - 1_000L))
        assertFalse(f.isSynchronized.value)
    }

    @Test
    fun `a stale snapshot is refused`() {
        val snap = converged(offsetUs = 5_000_000L).snapshot()!!
        val f = TimeSyncManager()
        // Older than MAX_SNAPSHOT_AGE_US (6 h).
        assertFalse(f.restore(snap, nowUs = snap.anchorMonotonicUs + 7L * 3600L * 1_000_000L))
    }

    @Test
    fun `a live filter is never clobbered`() {
        val live = converged(offsetUs = 5_000_000L)
        val other = converged(offsetUs = 9_000_000L).snapshot()!!
        assertFalse(live.restore(other, nowUs = other.anchorMonotonicUs + 1_000L))
        assertTrue("the live estimate must survive", abs(live.offsetUs.value - 5_000_000L) < 10_000L)
    }

    @Test
    fun `a wrong restored offset is abandoned once live samples disagree`() {
        // The case no boot check can catch: the SERVER's clock stepped while we
        // were gone, so the restored offset is confidently wrong. Live samples
        // all disagree, and the filter must give up on the claim rather than
        // reject good measurements forever.
        val snap = converged(offsetUs = 5_000_000L).snapshot()!!
        val f = TimeSyncManager()
        assertTrue(f.restore(snap, nowUs = snap.anchorMonotonicUs + 1_000_000L))
        assertTrue(f.isSynchronized.value)

        val trueOffset = 5_000_000L + 3_000_000L  // server jumped 3 s
        var t = snap.anchorMonotonicUs + 2_000_000L
        repeat(40) {
            val (s, rx) = sampleFor(t, trueOffset, 2_000L)
            f.update(s, rx)
            t += 200_000L
        }

        assertTrue(
            "filter should have re-seeded onto the true offset, was ${f.offsetUs.value}",
            abs(f.offsetUs.value - trueOffset) < 50_000L
        )
    }

    @Test
    fun `an agreeing sample confirms the restore and keeps the estimate`() {
        val snap = converged(offsetUs = 5_000_000L).snapshot()!!
        val f = TimeSyncManager()
        assertTrue(f.restore(snap, nowUs = snap.anchorMonotonicUs + 1_000_000L))

        var t = snap.anchorMonotonicUs + 2_000_000L
        repeat(20) {
            val (s, rx) = sampleFor(t, 5_000_000L, 2_000L)
            f.update(s, rx)
            t += 200_000L
        }
        assertTrue(f.isSynchronized.value)
        assertTrue(abs(f.offsetUs.value - 5_000_000L) < 10_000L)
    }

    @Test
    fun `garbage snapshots are refused rather than poisoning the filter`() {
        val f = TimeSyncManager()
        val anchor = base
        assertFalse(
            f.restore(
                TimeSyncManager.ClockSnapshot(0L, Double.NaN, 1.0, 0.0, 1.0, anchor),
                nowUs = anchor + 1000L
            )
        )
        assertFalse(
            f.restore(
                TimeSyncManager.ClockSnapshot(0L, 0.0, -1.0, 0.0, 1.0, anchor),
                nowUs = anchor + 1000L
            )
        )
        assertFalse(
            f.restore(
                TimeSyncManager.ClockSnapshot(0L, 0.0, 1.0, 0.0, 1.0, anchor),
                monotonicFrozenUs = -5L,
                nowUs = anchor + 1000L
            )
        )
        assertFalse("no garbage may leave the filter initialized", f.isSynchronized.value)
    }

    @Test
    fun `drift is inherited, which is the expensive half to relearn`() {
        // Offset re-seeds from a single sample; drift does not — it starts at
        // (1000 ppm)² variance and takes many samples to pin down. Inheriting it
        // is what keeps the restored estimate accurate as it projects forward.
        val f = TimeSyncManager()
        var t = base
        // A server clock running 20 ppm fast relative to ours.
        repeat(120) { i ->
            val trueOffset = 5_000_000L + (20.0 * (i * 0.2)).toLong()
            val (s, rx) = sampleFor(t, trueOffset, 2_000L)
            f.update(s, rx)
            t += 200_000L
        }
        val snap = f.snapshot()!!
        assertTrue("drift should have been learned, was ${snap.driftPpm}", abs(snap.driftPpm) > 5.0)

        val restored = TimeSyncManager()
        assertTrue(restored.restore(snap, nowUs = snap.anchorMonotonicUs + 1_000L))
        assertEquals(snap.driftPpm, restored.driftPpm(), 0.001)
    }
}
