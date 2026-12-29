package co.ecohash.sendspin.playout

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Wave-5 synchronized-playout model. These pin the invariants that the
 * 2026-08-03 the companion app sync-drift diagnosis traced the 763 ms inter-device
 * offset to: the WRITE window must be governed by the maintained depth (never
 * by a window equal to the panic threshold — RC2), and the prime must be held
 * until the first sample is due on the group timeline (RC1).
 *
 * The 2026-09-18 / 09-21 additions pin the pair that corrects an already-drifted
 * device: the timeline hold ([SyncScheduler.isTimelineHold] + [SyncScheduler.decide])
 * and skip-to-due ([SyncScheduler.shouldCatchUp]). Their windows must stay
 * disjoint — a delta that holds must never skip, or the player livelocks — and
 * the skip must demand a queue fat enough to absorb it.
 */
@Suppress("DEPRECATION") // shouldCatchUp & co. stay pinned until every caller is on v6
class SyncSchedulerTest {

    // ---- RC2: the write window and the panic floor must not collide ----

    @Test fun `thresholds are decoupled`() {
        // The whole bug was TARGET == FLOOR (50 ms == 50 ms). Keep them apart.
        // MAX_EARLY is hardware fill slack (target + jitter), not server lead.
        assertTrue(SyncScheduler.UNDERRUN_FLOOR_MS < SyncScheduler.TARGET_DEPTH_MS)
        // Sync v6: 250 → 120 ms (symmetric with HARD_LATE_US), release 80 → 30 ms.
        assertEquals(120_000L, SyncScheduler.MAX_EARLY_US)
        assertEquals(30_000L, SyncScheduler.HOLD_RELEASE_US)
        assertEquals(SyncScheduler.HARD_LATE_US, SyncScheduler.MAX_EARLY_US)
        assertTrue(SyncScheduler.HOLD_RELEASE_US < SyncScheduler.MAX_EARLY_US)
        assertEquals(8_000L, SyncScheduler.PRIME_MAX_WAIT_MS)
    }

    @Test fun `below target the scheduler writes within fill slack`() {
        assertEquals(SyncAction.WRITE, SyncScheduler.decide(bufferedMs = 200, deltaUs = 100_000))
        // 200 ms early is past the (v6: 120 ms) fill slack — hold for the group timeline.
        assertEquals(SyncAction.WAIT, SyncScheduler.decide(bufferedMs = 200, deltaUs = 200_000))
        assertEquals(SyncAction.WAIT, SyncScheduler.decide(bufferedMs = 200, deltaUs = 400_000))
        assertEquals(SyncAction.WAIT, SyncScheduler.decide(bufferedMs = 0, deltaUs = 900_000))
    }

    @Test fun `at or above target the scheduler waits`() {
        assertEquals(SyncAction.WAIT, SyncScheduler.decide(bufferedMs = 500, deltaUs = 10_000))
        assertEquals(SyncAction.WAIT, SyncScheduler.decide(bufferedMs = 900, deltaUs = -10_000))
    }

    @Test fun `three-second-early head waits even at the floor`() {
        // 2026-09-10 kitchen/MBR: delta≈2.4–3.0 s with depth at target. Writing
        // those chunks is the standing grouped-play offset.
        assertEquals(SyncAction.WAIT, SyncScheduler.decide(bufferedMs = 500, deltaUs = 2_985_000))
        assertEquals(SyncAction.WAIT, SyncScheduler.decide(bufferedMs = 144, deltaUs = 2_985_000))
        assertEquals(SyncAction.WAIT, SyncScheduler.decide(bufferedMs = 0, deltaUs = 2_400_000))
    }

    @Test fun `a far-future gap holds at the floor too`() {
        val early = SyncScheduler.MAX_EARLY_US + 1
        assertEquals(SyncAction.WAIT, SyncScheduler.decide(bufferedMs = 300, deltaUs = early))
        // Timeline hold applies at the floor too — the player pauses rather than
        // flushing. Writing early audio here is how grouped devices drifted.
        assertEquals(SyncAction.WAIT, SyncScheduler.decide(bufferedMs = 150, deltaUs = early))
        assertEquals(SyncAction.WAIT, SyncScheduler.decide(bufferedMs = 10, deltaUs = early))
    }

    // ---- Timeline-hold hysteresis (the caller gates on this before decide) ----

    @Test fun `holding tightens the early-head bar to the release edge`() {
        // Inside fill slack and not holding: WRITE — the head is 100 ms ahead,
        // not 400 ms of server lead. Same depth and head while holding: WAIT,
        // because the release bar is the stricter HOLD_RELEASE_US.
        assertEquals(
            SyncAction.WRITE,
            SyncScheduler.decide(bufferedMs = 200, deltaUs = 100_000, holding = false)
        )
        assertEquals(
            SyncAction.WAIT,
            SyncScheduler.decide(bufferedMs = 200, deltaUs = 100_000, holding = true)
        )
        assertEquals(
            SyncAction.WAIT,
            SyncScheduler.decide(bufferedMs = 200, deltaUs = 400_000, holding = true)
        )
        // Holding is depth-blind: a drained buffer must hold, not flush. Writing
        // timestamp-blind early chunks at the floor is the standing offset.
        assertEquals(
            SyncAction.WAIT,
            SyncScheduler.decide(bufferedMs = 0, deltaUs = 100_000, holding = true)
        )
        // Below the 30 ms release bar the hold ends and the DAC refills.
        assertEquals(
            SyncAction.WRITE,
            SyncScheduler.decide(bufferedMs = 200, deltaUs = 20_000, holding = true)
        )
    }

    @Test fun `timeline hold enters at the early bar and releases tighter`() {
        // Entry boundary is MAX_EARLY_US, release boundary HOLD_RELEASE_US — one
        // threshold would chatter the DAC on the edge.
        assertFalse(SyncScheduler.isTimelineHold(100_000, holding = false))
        assertTrue(SyncScheduler.isTimelineHold(100_000, holding = true))
        assertFalse(SyncScheduler.isTimelineHold(20_000, holding = true))
        assertTrue(SyncScheduler.isTimelineHold(SyncScheduler.MAX_EARLY_US + 1, holding = false))
        assertTrue(SyncScheduler.isTimelineHold(SyncScheduler.HOLD_RELEASE_US + 1, holding = true))
    }

    @Test fun `a 1_4s-late prefix is skipped to due not written`() {
        // UR3 force-fill can leave a device ~1426 ms late, inside MAX_LATE so
        // decide() WRITEs. primeSkipCount must still discard that prefix.
        val now = 10_000_000L
        val due = listOf(
            now - 1_426_000L,
            now - 1_340_000L,
            now - 1_250_000L,
            now - 20_000L, // within skip tolerance — keep
            now + 80_000L,
        )
        assertEquals(3, SyncScheduler.primeSkipCount(due, nowLocalUs = now))
        // Modest FLAC jitter (300 ms late) is still useful — decide WRITEs it
        // below target. 1.4 s late is also WRITE (inside MAX_LATE); catch-up
        // is AudioPlayer skip-to-due, not decide() DROP.
        assertEquals(SyncAction.WRITE, SyncScheduler.decide(bufferedMs = 100, deltaUs = -300_000))
        assertEquals(SyncAction.WRITE, SyncScheduler.decide(bufferedMs = 100, deltaUs = -1_426_000))
    }

    @Test fun `genuinely late chunks drop regardless of depth`() {
        val late = SyncScheduler.MAX_LATE_US - 1
        assertEquals(SyncAction.DROP, SyncScheduler.decide(bufferedMs = 0, deltaUs = late))
        assertEquals(SyncAction.DROP, SyncScheduler.decide(bufferedMs = 800, deltaUs = late))
        // Modestly late (FLAC decode + WiFi jitter) is still useful audio.
        assertEquals(SyncAction.WRITE, SyncScheduler.decide(bufferedMs = 100, deltaUs = -300_000))
    }

    @Test fun `no depth-delta pair can both starve and refuse to write`() {
        // Sweep the *due* window: whenever the buffer is at or below the floor
        // and the head is not a timeline-hold, the decision must be WRITE or
        // DROP — never WAIT. Waiting on a far-early head is the group timeline.
        val holdMs = SyncScheduler.MAX_EARLY_US / 1000
        var checked = 0
        for (depth in 0L..SyncScheduler.UNDERRUN_FLOOR_MS step 10L) {
            for (deltaMs in -1_400L..holdMs step 100L) {
                val action = SyncScheduler.decide(depth, deltaMs * 1000L)
                assertTrue(
                    "depth=${depth}ms delta=${deltaMs}ms must not WAIT at/below the floor",
                    action != SyncAction.WAIT
                )
                checked++
            }
        }
        assertTrue(checked > 0)
    }

    // ---- Depth sizing vs the configured buffer ----

    @Test fun `target depth fits the hardware buffer`() {
        // the companion app fleet: sendspin_buffer_ms=500 → 750 ms AudioTrack → 500 ms target.
        assertEquals(500L, SyncScheduler.targetDepthMs(750))
        // SpinViz default: 1000 ms buffer → 1500 ms track, still capped at 500.
        assertEquals(500L, SyncScheduler.targetDepthMs(1500))
        // Small buffer: scale down rather than demand a depth it cannot hold.
        assertEquals(200L, SyncScheduler.targetDepthMs(300))
        assertEquals(SyncScheduler.MIN_TARGET_DEPTH_MS, SyncScheduler.targetDepthMs(60))
    }

    @Test fun `floor stays a fraction of the depth and never meets it`() {
        for (buffer in listOf(60L, 150L, 300L, 750L, 1500L, 7500L)) {
            val target = SyncScheduler.targetDepthMs(buffer)
            val floor = SyncScheduler.floorMs(target)
            assertTrue("floor $floor must stay under target $target", floor < target)
        }
        assertEquals(SyncScheduler.UNDERRUN_FLOOR_MS, SyncScheduler.floorMs(SyncScheduler.TARGET_DEPTH_MS))
    }

    // ---- RC1: prime alignment ----

    @Test fun `prime holds until the first sample is due`() {
        val due = 10_000_000L
        assertTrue(SyncScheduler.shouldHoldPrime(nowLocalUs = due - 300_000, firstPrimedLocalUs = due, staticDelayUs = 0))
        assertFalse(SyncScheduler.shouldHoldPrime(nowLocalUs = due, firstPrimedLocalUs = due, staticDelayUs = 0))
        // Already-due audio (gapless boundary / underrun re-prime) adds no wait.
        assertFalse(SyncScheduler.shouldHoldPrime(nowLocalUs = due + 500_000, firstPrimedLocalUs = due, staticDelayUs = 0))
    }

    @Test fun `static delay releases the prime earlier`() {
        val due = 10_000_000L
        val now = due - 40_000L
        assertTrue(SyncScheduler.shouldHoldPrime(now, due, staticDelayUs = 0))
        // A device with 40 ms known extra output latency must start 40 ms early.
        assertFalse(SyncScheduler.shouldHoldPrime(now, due, staticDelayUs = 40_000))
    }

    // ---- A2: skip-to-due ----

    @Test fun `skips the already-due prefix and anchors on the first playable chunk`() {
        val now = 10_000_000L
        // Three chunks 200/100 ms past due, then one due in 50 ms.
        val dues = listOf(now - 200_000, now - 100_000, now - 40_000, now + 50_000)
        assertEquals(3, SyncScheduler.primeSkipCount(dues, now))
    }

    @Test fun `keeps chunks late by less than the tolerance`() {
        val now = 10_000_000L
        // 10 ms late: playing it costs 10 ms of offset, skipping it costs a whole
        // chunk of silence to buy back those same 10 ms. Keep it.
        assertEquals(0, SyncScheduler.primeSkipCount(listOf(now - 10_000, now + 75_000), now))
    }

    @Test fun `skips nothing when the head is already in the future`() {
        val now = 10_000_000L
        assertEquals(0, SyncScheduler.primeSkipCount(listOf(now + 400_000, now + 485_000), now))
    }

    @Test fun `never drains the queue when everything is late`() {
        // The safety property: if NOTHING is playable, skipping every chunk would
        // starve the prime, bounce back to accumulation and repeat — silence, not
        // sync. Start late instead (pre-A2 behavior).
        val now = 10_000_000L
        val allLate = listOf(now - 900_000, now - 800_000, now - 700_000)
        assertEquals(0, SyncScheduler.primeSkipCount(allLate, now))
        assertEquals(0, SyncScheduler.primeSkipCount(emptyList(), now))
    }

    @Test fun `consumes the queue lazily`() {
        // The caller passes a sequence over a queue that can hold ~10 s of audio;
        // the scan must stop at the anchor, not walk the whole thing.
        val now = 10_000_000L
        var visited = 0
        val dues = generateSequence(0) { it + 1 }.map {
            visited++
            if (it < 2) now - 500_000 + it * 100_000L else now + 100_000L
        }.take(500).asIterable()
        assertEquals(2, SyncScheduler.primeSkipCount(dues, now))
        assertTrue("scanned $visited chunks; must stop at the anchor", visited <= 3)
    }

    @Test fun `skip and hold are complementary`() {
        // Together they anchor the start from either side: skip pulls a late start
        // forward to the timeline, hold pushes an early one back to it.
        val now = 10_000_000L
        val dues = listOf(now - 300_000, now + 60_000)
        val skip = SyncScheduler.primeSkipCount(dues, now)
        assertEquals(1, skip)
        val anchor = dues[skip]
        assertTrue(SyncScheduler.shouldHoldPrime(now, anchor, staticDelayUs = 0))
        assertFalse(SyncScheduler.shouldHoldPrime(anchor, anchor, staticDelayUs = 0))
    }

    // ---- Playout delta / sync error sign conventions ----

    @Test fun `playout delta applies the static trim`() {
        assertEquals(25_000L, SyncScheduler.playoutDeltaUs(1_000_025_000L, 1_000_000_000L, 0L))
        assertEquals(-15_000L, SyncScheduler.playoutDeltaUs(1_000_025_000L, 1_000_000_000L, 40_000L))
    }

    @Test fun `sync error is positive when the device renders late`() {
        // Buffered end plays at 1_000_100_000 but the chunk was due at
        // 1_000_000_000 → this device is 100 ms BEHIND the group timeline.
        assertEquals(
            100_000L,
            SyncScheduler.syncErrorUs(
                localTimestampUs = 1_000_000_000L,
                playTimeUs = 1_000_100_000L,
                staticDelayUs = 0L
            )
        )
        // Ahead of the timeline reads negative — two grouped devices' values
        // differ by exactly the audible offset.
        assertEquals(
            -60_000L,
            SyncScheduler.syncErrorUs(1_000_100_000L, 1_000_040_000L, 0L)
        )
    }

    // ---- Catch-up vs timeline hold: the two windows must stay disjoint ----

    @Test fun `hold and catch-up can never both be active for one delta`() {
        // Livelock guard. With the at-floor WRITE escape gone (RC3) an early
        // head WAITs and a late head skips; if one delta satisfied both, the
        // player would alternate skip → hold → skip and never write a sample.
        // The skip bar is MAX_LATE_WRITE_US (−800 ms), NOT SpinViz's original
        // −MAX_EARLY_US (then −250 ms) — that threshold sits where decide() WRITEs.
        assertFalse(SyncScheduler.isTimelineHold(SyncScheduler.MAX_LATE_WRITE_US, holding = false))
        assertFalse(SyncScheduler.isTimelineHold(SyncScheduler.MAX_LATE_WRITE_US, holding = true))
        val fat = SyncScheduler.CATCHUP_MIN_QUEUE_MS * 2
        assertFalse(SyncScheduler.shouldCatchUp(SyncScheduler.MAX_EARLY_US + 1, queuedMs = fat))
        assertFalse(SyncScheduler.shouldCatchUp(-SyncScheduler.MAX_EARLY_US, queuedMs = fat))
        // Sweep the whole delta axis for every queue depth: the conjunction must
        // be unsatisfiable, and the sweep must still reach a real skip (a
        // vacuous sweep would pin nothing).
        var skips = 0
        for (queuedMs in listOf(0L, 500L, fat)) {
            for (deltaUs in -2_000_000L..2_000_000L step 25_000L) {
                val catchUp = SyncScheduler.shouldCatchUp(deltaUs, queuedMs)
                if (catchUp) skips++
                assertFalse(
                    "delta=${deltaUs}us queued=${queuedMs}ms: skip and hold overlap",
                    catchUp && SyncScheduler.isTimelineHold(deltaUs, holding = false)
                )
                assertFalse(
                    "delta=${deltaUs}us queued=${queuedMs}ms: skip overlaps an active hold",
                    catchUp && SyncScheduler.isTimelineHold(deltaUs, holding = true)
                )
            }
        }
        assertTrue("sweep never reached a skip — the guard was vacuous", skips > 0)
    }

    @Test fun `catch-up refuses to skip a queue it would then starve`() {
        // 2026-09-18 UR3: parked 1.4 s late and still WRITEing. The skip is the
        // correction, but a thin queue cannot absorb it — the DAC starves,
        // returns to accumulation and re-rolls the very offset the skip removed.
        assertFalse(SyncScheduler.shouldCatchUp(-1_400_000, queuedMs = 500))
        // Depth bar is exclusive: at exactly CATCHUP_MIN_QUEUE_MS there is no
        // slack to discard, one ms more there is.
        assertFalse(SyncScheduler.shouldCatchUp(-1_400_000, SyncScheduler.CATCHUP_MIN_QUEUE_MS))
        assertTrue(SyncScheduler.shouldCatchUp(-1_400_000, SyncScheduler.CATCHUP_MIN_QUEUE_MS + 1))
        assertTrue(SyncScheduler.shouldCatchUp(-1_400_000, queuedMs = 1_500))
    }

    @Test fun `catch-up fires only past the late-write bar, never in band`() {
        val fat = 1_500L
        // Merely late (FLAC decode ≈ 200 ms + WiFi jitter) is wanted audio:
        // decide() WRITEs it and no skip may fire on it.
        assertFalse(SyncScheduler.shouldCatchUp(-300_000, queuedMs = fat))
        assertEquals(SyncAction.WRITE, SyncScheduler.decide(bufferedMs = 100, deltaUs = -300_000))
        // Exclusive bar: exactly −800 ms is still a write, 1 µs further is a skip.
        assertFalse(SyncScheduler.shouldCatchUp(SyncScheduler.MAX_LATE_WRITE_US, queuedMs = fat))
        assertTrue(SyncScheduler.shouldCatchUp(SyncScheduler.MAX_LATE_WRITE_US - 1, queuedMs = fat))
        // The skip bar must sit strictly inside the late window, above its DROP
        // edge — otherwise catch-up only applies to audio decide() already drops
        // and the +1.3 s standing offset can never be corrected.
        assertTrue(SyncScheduler.MAX_LATE_US < SyncScheduler.MAX_LATE_WRITE_US)
        val justInsideLateWindow = SyncScheduler.MAX_LATE_US + 1
        assertEquals(
            SyncAction.WRITE,
            SyncScheduler.decide(bufferedMs = 100, deltaUs = justInsideLateWindow)
        )
        assertTrue(SyncScheduler.shouldCatchUp(justInsideLateWindow, queuedMs = fat))
    }

    @Test fun `the hysteresis band waits while holding and writes once free`() {
        // 75 ms is inside the band (30 ms release edge … 120 ms entry). Both
        // directions matter: the same head must WAIT while the caller holds and
        // WRITE once it does not, or the player either chatters the DAC or
        // flushes early audio the moment the hold lifts.
        assertEquals(
            SyncAction.WAIT,
            SyncScheduler.decide(bufferedMs = 200, deltaUs = 75_000, holding = true)
        )
        assertEquals(
            SyncAction.WRITE,
            SyncScheduler.decide(bufferedMs = 200, deltaUs = 75_000, holding = false)
        )
        assertTrue(SyncScheduler.isTimelineHold(75_000, holding = true))
        assertFalse(SyncScheduler.isTimelineHold(75_000, holding = false))
        // The band is the whole interval between the release edge and the entry
        // bar, not one lucky point.
        for (deltaUs in (SyncScheduler.HOLD_RELEASE_US + 1)..SyncScheduler.MAX_EARLY_US step 5_000L) {
            assertEquals(
                "holding at ${deltaUs}us must hold, not write",
                SyncAction.WAIT,
                SyncScheduler.decide(bufferedMs = 200, deltaUs = deltaUs, holding = true)
            )
            assertEquals(
                "free at ${deltaUs}us must write, not hold",
                SyncAction.WRITE,
                SyncScheduler.decide(bufferedMs = 200, deltaUs = deltaUs, holding = false)
            )
        }
    }

    @Test fun `prime skip counts the due prefix and never drains the queue`() {
        val now = 10_000_000L
        val tolerance = SyncScheduler.PRIME_SKIP_TOLERANCE_US
        // All past due → 0, including a chunk a single µs past the tolerance
        // edge: nothing playable means start late, never drain-and-reaccumulate.
        assertEquals(
            0,
            SyncScheduler.primeSkipCount(
                listOf(now - 5_000_000L, now - 1_500_000L, now - tolerance - 1),
                nowLocalUs = now
            )
        )
        // Mixed list: exactly the leading due-past prefix, with the anchor kept.
        val mixed = listOf(
            now - 400_000L,      // due 400 ms ago — skip
            now - 100_000L,      // skip
            now - tolerance - 1, // skip (just past the tolerance edge)
            now - tolerance,     // at the edge: kept, this is the anchor
            now + 250_000L,
        )
        assertEquals(3, SyncScheduler.primeSkipCount(mixed, nowLocalUs = now))
        // Late chunks *after* the anchor must not be counted — it is a prefix
        // scan, not a count of everything late in the queue.
        assertEquals(
            0,
            SyncScheduler.primeSkipCount(
                listOf(now + 10L, now - 400_000L, now - 300_000L),
                nowLocalUs = now
            )
        )
    }
}
