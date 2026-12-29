package co.ecohash.sendspin.playout

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.abs

/**
 * Sync v6 required tests 1–7 (+2b), docs/SYNC-V6-SPEC.md "Required tests".
 * Case names match the Swift mirror in SendspinKit. The acceptance simulation
 * (test 8) lives in [SyncV6SimulationTest].
 */
class SyncV6Test {

    // ---- 1. primeSkipCount all-stale ----

    @Test fun `1 primeSkipCount all-stale drains only when allowed`() {
        // Kitchen 2026-09-24 10:00:59: a stall's backlog arrived all-stale and the
        // never-drain guard primed it — +510 ms for the rest of the stream.
        val now = 10_000_000L
        val allStale = listOf(now - 583_000, now - 498_000, now - 413_000, now - 328_000, now - 243_000, now - 158_000)
        assertEquals(0, SyncScheduler.primeSkipCount(allStale, now, allowDrain = false))
        assertEquals(6, SyncScheduler.primeSkipCount(allStale, now, allowDrain = true))
        // Default stays the mid-stream never-drain guarantee.
        assertEquals(0, SyncScheduler.primeSkipCount(allStale, now))
        // allowDrain changes nothing when an anchor exists, or on an empty queue.
        val mixed = allStale + (now + 10_000)
        assertEquals(6, SyncScheduler.primeSkipCount(mixed, now, allowDrain = true))
        assertEquals(6, SyncScheduler.primeSkipCount(mixed, now, allowDrain = false))
        assertEquals(0, SyncScheduler.primeSkipCount(emptyList(), now, allowDrain = true))
    }

    // ---- 2. SyncErrorFilter ----

    private fun SyncErrorFilter.feed(startUs: Long, stepUs: Long, values: List<Long>): Long {
        var t = startUs
        for (v in values) { observe(t, v); t += stepUs }
        return t
    }

    @Test fun `2 filter not ready below min samples or min span`() {
        val few = SyncErrorFilter()
        // 7 samples spanning 600 ms: span ok, count short.
        few.feed(0, 100_000, List(SyncScheduler.ERR_FILTER_MIN_SAMPLES - 1) { 1_000L })
        assertNull(few.filteredErrUs)
        few.observe(700_000, 1_000)
        assertEquals(1_000L, few.filteredErrUs)

        val short = SyncErrorFilter()
        // 12 samples 25 ms apart: count ok, span 275 ms < 300 ms.
        short.feed(0, 25_000, List(12) { 2_000L })
        assertNull(short.filteredErrUs)
        short.observe(300_000, 2_000)   // span now exactly 300 ms
        assertEquals(2_000L, short.filteredErrUs)
    }

    @Test fun `2 filter median of odd and even counts`() {
        val odd = SyncErrorFilter()
        odd.feed(0, 50_000, listOf(5, 1, 9, 3, 7, 2, 8, 4, 6).map { it * 1_000L })
        assertEquals(5_000L, odd.filteredErrUs)

        val even = SyncErrorFilter()
        even.feed(0, 50_000, listOf(10, 1, 9, 2, 8, 3, 7, 4, 6, 5).map { it * 1_000L })
        // Even count → LOWER-middle element (deterministic, integer).
        assertEquals(5_000L, even.filteredErrUs)
    }

    @Test fun `2 filter evicts by age and by capacity`() {
        val f = SyncErrorFilter()
        f.feed(0, 50_000, List(11) { 100_000L })              // t = 0 … 500 ms
        f.feed(1_000_000, 50_000, List(13) { -100_000L })     // t = 1.0 … 1.6 s
        // At now = 1.6 s the window starts at 0.6 s: every +100 ms sample aged out.
        assertEquals(-100_000L, f.filteredErrUs)
        assertEquals(13, f.sampleCount)

        // Capacity: 100 samples 20 ms apart would be 2 s; the ring keeps ≤ 64.
        val c = SyncErrorFilter()
        c.feed(0, SyncScheduler.ERR_FILTER_MIN_INTERVAL_US, List(100) { it.toLong() })
        assertTrue(c.sampleCount <= SyncScheduler.ERR_FILTER_MAX_SAMPLES)
    }

    @Test fun `2 filter reset forgets everything`() {
        val f = SyncErrorFilter()
        f.feed(0, 50_000, List(10) { 7_000L })
        assertEquals(7_000L, f.filteredErrUs)
        f.reset()
        assertNull(f.filteredErrUs)
        assertEquals(0, f.sampleCount)
        // Decimation is reset too: a sample right after reset is accepted.
        f.observe(460_001, 1)
        assertEquals(1, f.sampleCount)
    }

    // ---- 2b. decimation ----

    @Test fun `2b filter decimates a 2 ms tick and still becomes ready`() {
        val f = SyncErrorFilter()
        var t = 0L
        repeat(100) { f.observe(t, 3_000); t += 2_000 }       // 100 observes over 198 ms
        assertTrue("accepted ${f.sampleCount}", f.sampleCount <= 10)
        assertNull(f.filteredErrUs)
        // Keep ticking every 2 ms: ready once the ACCEPTED samples span 300 ms (≥ 8 of them).
        var readyAt = -1L
        while (t <= 1_000_000) {
            f.observe(t, 3_000)
            if (readyAt < 0 && f.filteredErrUs != null) readyAt = t
            t += 2_000
        }
        assertEquals(SyncScheduler.ERR_FILTER_MIN_SPAN_US, readyAt)
        assertTrue(f.sampleCount >= SyncScheduler.ERR_FILTER_MIN_SAMPLES)
        assertEquals(3_000L, f.filteredErrUs)
    }

    // ---- 3. deadband hysteresis ----

    /** Fill the corrector's window with [errUs] (1.1 s of 20 ms-spaced samples). */
    private fun SyncCorrector.hold(errUs: Long, fromUs: Long): Long {
        var t = fromUs
        repeat(56) { observe(t, errUs); t += SyncScheduler.ERR_FILTER_MIN_INTERVAL_US }
        return t
    }

    @Test fun `3 corrector deadband hysteresis`() {
        val c = SyncCorrector(48_000)
        assertEquals(Correction.NONE, c.plan())                  // not ready
        var t = c.hold(4_000, 0)
        assertEquals(Correction.NONE, c.plan())                  // 4 ms: inside enter edge
        t = c.hold(6_000, t)
        assertEquals(Correction.MICRO, c.plan())                 // 6 ms: engaged
        t = c.hold(3_000, t)
        assertEquals(Correction.MICRO, c.plan())                 // 3 ms: latched (≥ exit edge)
        c.hold(1_500, t)
        assertEquals(Correction.NONE, c.plan())                  // 1.5 ms: released
        assertEquals(0, c.correctionPpm)
    }

    // ---- 4. ppm gain and clamp ----

    @Test fun `4 ppm gain clamp and sign`() {
        val late = SyncCorrector(48_000).apply { hold(50_000, 0) }
        assertEquals(Correction.MICRO, late.plan())
        assertEquals(2_000, late.correctionPpm)                   // 5000 → clamped
        val early = SyncCorrector(48_000).apply { hold(-50_000, 0) }
        assertEquals(-2_000, early.correctionPpm)

        val lateTen = SyncCorrector(48_000).apply { hold(10_000, 0) }
        assertEquals(1_000, lateTen.correctionPpm)                // 10 ms / 10 s
        val earlyTen = SyncCorrector(48_000).apply { hold(-10_000, 0) }
        assertEquals(-1_000, earlyTen.correctionPpm)
        // Past HARD_LATE the plan escalates; early never does (hold path owns it).
        val parked = SyncCorrector(48_000).apply { hold(510_000, 0) }
        assertEquals(Correction.HARD_SKIP, parked.plan())
        val farEarly = SyncCorrector(48_000).apply { hold(-510_000, 0) }
        assertEquals(Correction.MICRO, farEarly.plan())
    }

    // ---- 5. framesToAdjust fractions ----

    @Test fun `5 framesToAdjust accumulates fractions`() {
        val late = SyncCorrector(48_000).apply { hold(10_000, 0) }
        assertEquals(1_000, late.correctionPpm)
        val lateTotal = (1..48).sumOf { late.framesToAdjust(1024) }
        // 48 × 1024 × 1000e-6 = 49.152 → drop 49 (the remainder carries, not lost per call).
        assertTrue("late total $lateTotal", abs(lateTotal - (-49)) <= 1)

        val early = SyncCorrector(48_000).apply { hold(-10_000, 0) }
        val earlyTotal = (1..48).sumOf { early.framesToAdjust(1024) }
        assertTrue("early total $earlyTotal", abs(earlyTotal - 49) <= 1)

        // Safety clamp: never more than n/100 frames from one chunk.
        val c = SyncCorrector(48_000).apply { hold(50_000, 0) }   // 2000 ppm
        assertTrue(abs(c.framesToAdjust(100_000)) <= 1_000)
        // Inside the deadband nothing is adjusted.
        val idle = SyncCorrector(48_000).apply { hold(1_000, 0) }
        assertEquals(0, (1..100).sumOf { idle.framesToAdjust(4080) })
        // reset() clears the accumulator and the latch.
        late.reset()
        assertEquals(Correction.NONE, late.plan())
        assertEquals(0, late.framesToAdjust(1024))
    }

    // ---- 6. hardSkipPlan ----

    @Test fun `6 hardSkipPlan whole chunks trim drain and noop`() {
        val dur = 85_000L
        val dues = listOf(0L, 85_000, 170_000, 255_000)
        val durs = List(dues.size) { dur }
        // playTime 200 ms: chunks 0 and 1 end ≤ 200 ms → skip; chunk 2 starts 30 ms before → trim 30 ms.
        assertEquals(SkipPlan(2, 30_000), SyncScheduler.hardSkipPlan(dues, durs, 200_000))
        // A chunk ending exactly at playTime is skipped whole, with no trim of the next.
        assertEquals(SkipPlan(2, 0), SyncScheduler.hardSkipPlan(dues, durs, 170_000))
        // All stale: drains the whole queue (the §1 re-prime then re-anchors).
        assertEquals(SkipPlan(4, 0), SyncScheduler.hardSkipPlan(dues, durs, 1_000_000))
        // Nothing late → (0, 0).
        assertEquals(SkipPlan(0, 0), SyncScheduler.hardSkipPlan(dues, durs, -10_000))
        assertEquals(SkipPlan(0, 0), SyncScheduler.hardSkipPlan(emptyList(), emptyList(), 5_000))
        // Trim is frame-aligned by the caller.
        assertEquals(1_440L, SyncCorrector(48_000).trimFrames(30_000))
    }

    // ---- 7. SampleAdjust ----

    private fun mono(vararg v: Int): ByteArray = ByteArray(v.size * 2).also { b ->
        v.forEachIndexed { i, s -> b[2 * i] = (s and 0xFF).toByte(); b[2 * i + 1] = ((s shr 8) and 0xFF).toByte() }
    }

    private fun samples(b: ByteArray): IntArray = IntArray(b.size / 2) {
        (b[2 * it].toInt() and 0xFF) or (b[2 * it + 1].toInt() shl 8)
    }

    @Test fun `7 SampleAdjust length and identity`() {
        val pcm = mono(*IntArray(4080) { it })
        for (d in listOf(-40, -1, 1, 40)) {
            assertEquals((4080 + d) * 2, SampleAdjust.apply(pcm, 2, d).size)
        }
        val stereo = ByteArray(1024 * 4)
        assertEquals((1024 - 7) * 4, SampleAdjust.apply(stereo, 4, -7).size)
        assertEquals((1024 + 7) * 4, SampleAdjust.apply(stereo, 4, 7).size)
        assertSame(pcm, SampleAdjust.apply(pcm, 2, 0))
    }

    @Test fun `7 SampleAdjust dropped positions are deterministic`() {
        // p_i = floor((i + 0.5) × 10 / 3) = 1, 5, 8.
        val out = SampleAdjust.apply(mono(0, 1, 2, 3, 4, 5, 6, 7, 8, 9), 2, -3)
        assertArrayEquals(intArrayOf(0, 2, 3, 4, 6, 7, 9), samples(out))
        // Same input, same output.
        assertArrayEquals(out, SampleAdjust.apply(mono(0, 1, 2, 3, 4, 5, 6, 7, 8, 9), 2, -3))
    }

    @Test fun `7 SampleAdjust inserted frame is neighbour average`() {
        // p_i = floor((i + 0.5) × 4 / 2) = 1, 3 → inserted before frames 1 and 3.
        val out = SampleAdjust.apply(mono(0, 100, 200, 300), 2, 2)
        assertArrayEquals(intArrayOf(0, 50, 100, 200, 250, 300), samples(out))
        // Stereo, signed: per-channel average of (L,R) = (-100, 1000) and (300, -2000).
        val st = mono(-100, 1000, 300, -2000)
        assertArrayEquals(intArrayOf(-100, 1000, 100, -500, 300, -2000), samples(SampleAdjust.apply(st, 4, 1)))
        // Edge: position 0 duplicates frame 0.
        assertArrayEquals(intArrayOf(-7, -7), samples(SampleAdjust.apply(mono(-7), 2, 1)))
    }

    @Test fun `7 SampleAdjust round-trip keeps the untouched frames`() {
        val pcm = mono(*IntArray(4080) { (it * 7) % 30_000 - 15_000 })
        val dropped = samples(SampleAdjust.apply(pcm, 2, -8))
        val src = samples(pcm)
        val removed = (0 until 8).map { SampleAdjust.position(it, 4080, 8) }.toSet()
        assertEquals(8, removed.size)
        assertArrayEquals(src.filterIndexed { i, _ -> i !in removed }.toIntArray(), dropped)
    }

    @Test fun `9 start-up guard ignores samples for STARTUP_GUARD_US after play`() {
        val c = SyncCorrector(48_000)
        val start = 10_000_000L
        c.onPlaybackStarted(start)
        // A second of phantom +200 ms lateness (the reported playhead has not moved yet).
        var t = start
        while (t < start + SyncScheduler.STARTUP_GUARD_US) { c.observe(t, 200_000); t += 20_000 }
        assertNull("guarded samples reached the filter", c.filteredErrUs)
        assertEquals(Correction.NONE, c.plan())
        assertEquals(0, c.correctionPpm)
        // After the guard, real samples flow and the filter becomes ready on them alone.
        repeat(20) { c.observe(t, 1_000); t += 20_000 }
        assertEquals(1_000L, c.filteredErrUs)
        assertEquals(Correction.NONE, c.plan())
    }

    @Test fun `9 reset clears the guard and onPlaybackStarted re-arms it`() {
        val c = SyncCorrector(48_000)
        c.onPlaybackStarted(0)
        c.reset()                                   // e.g. a hard skip mid-stream: no guard
        var t = 0L
        repeat(20) { c.observe(t, 200_000); t += 20_000 }
        assertEquals(Correction.HARD_SKIP, c.plan())
        c.onPlaybackStarted(t)                      // re-prime: state cleared, guard armed
        assertNull(c.filteredErrUs)
        repeat(20) { c.observe(t, 200_000); t += 20_000 }
        assertEquals(Correction.NONE, c.plan())
    }
}
