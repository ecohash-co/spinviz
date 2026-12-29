package co.ecohash.sendspin.playout

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.abs

/**
 * Sync v6 required test 8 — the acceptance test for Alex's requirement:
 * "plenty of buffer to work with … that buffer [must not] cause playback sync
 * issues". Drives the pure core through [PlayoutSim] (48 kHz, 85 ms chunks,
 * 2 ms player tick, seeded ±10 ms playhead noise) and asserts on the TRUE
 * audible error, not the player's noisy estimate of it.
 *
 * Each case prints a `SIM8x` line with its measured numbers (JUnit XML
 * system-out) so a regression shows by how much, not just that it failed.
 */
class SyncV6SimulationTest {

    private val t0 = PlayoutSim.T0_US
    private val tenMinUs = 600_000_000L

    private fun ms(us: Long) = "%.2f".format(us / 1000.0)

    @Test fun `8a drifting DAC converges and holds true error under 5 ms for 10 minutes`() {
        val sim = PlayoutSim(queueDepthUs = 2_000_000, dacPpm = 50.0, noiseUs = 10_000)
        sim.run(t0 + tenMinUs)
        val maxErr = sim.maxAbsTrueErrUs(t0, t0 + tenMinUs)
        val worstLastMinute = sim.maxAbsTrueErrUs(t0 + tenMinUs - 60_000_000, t0 + tenMinUs)
        println(
            "SIM8a max|true err|=${ms(maxErr)}ms last-60s max=${ms(worstLastMinute)}ms " +
                "adj_frames=${sim.adjFrames} max|corr_ppm|=${sim.maxAbsCorrPpm} " +
                "hard_skips=${sim.hardSkips} rebuffers=${sim.rebuffers} samples=${sim.trueErr.size}"
        )
        assertTrue("no audio rendered", sim.trueErr.size > 50_000)
        assertEquals(0, sim.rebuffers)
        assertEquals(0, sim.hardSkips)
        // Uncorrected, +50 ppm is −30 ms by the end: the corrector must be doing the work.
        assertTrue("corrector never inserted frames (adj=${sim.adjFrames})", sim.adjFrames > 0)
        assertTrue("max |true err| ${ms(maxErr)} ms ≥ 5 ms", maxErr < 5_000)
    }

    @Test fun `8b final error is independent of software queue depth`() {
        val finals = listOf(500_000L, 2_000_000L, 5_000_000L).associateWith { q ->
            val sim = PlayoutSim(queueDepthUs = q, dacPpm = 50.0, noiseUs = 10_000)
            sim.run(t0 + tenMinUs)
            sim.meanTrueErrUs(t0 + tenMinUs - 1_000_000, t0 + tenMinUs)
        }
        println("SIM8b final true err by queue depth: " + finals.entries.joinToString { "${it.key / 1000}ms→${ms(it.value)}ms" })
        val spread = finals.values.max() - finals.values.min()
        assertTrue("final err spread ${ms(spread)} ms across queue depths", spread <= 2_000)
    }

    @Test fun `8c a 1_2 s stall and burst recovers within 60 s and never parks`() {
        val stallStart = t0 + 60_000_000
        val stall = PlayoutSim.Stall(stallStart, 1_200_000, burstIntervalUs = 20_000)
        val stallEnd = stallStart + stall.durUs
        for (q in listOf(500_000L, 2_000_000L, 5_000_000L)) {
            val sim = PlayoutSim(queueDepthUs = q, stalls = listOf(stall))
            sim.run(stallEnd + 120_000_000)
            val recoveryUs = sim.lastViolationUs(stallStart, 15_000) - stallEnd
            val park = sim.longestParkUs(SyncScheduler.HARD_LATE_US)
            val after = sim.maxAbsTrueErrUs(stallEnd + 60_000_000)
            println(
                "SIM8c q=${q / 1000}ms recovery=${ms(maxOf(0, recoveryUs))}ms " +
                    "longest park>${SyncScheduler.HARD_LATE_US / 1000}ms=${ms(park)}ms " +
                    "max|err| after +60s=${ms(after)}ms rebuffers=${sim.rebuffers} " +
                    "hard_skips=${sim.hardSkips} prime_stale_drops=${sim.primeStaleDrops} stale_writes=${sim.staleWrites}"
            )
            assertTrue("q=$q: recovery ${ms(recoveryUs)} ms > 60 s", recoveryUs <= 60_000_000)
            assertTrue("q=$q: |err| ${ms(after)} ms after +60 s", after in 0 until 15_000)
            assertTrue(
                "q=$q: parked > HARD_LATE for ${ms(park)} ms",
                park <= SyncScheduler.TARGET_DEPTH_MS * 1000
            )
        }
    }

    /**
     * Kitchen 2026-09-24 10:00:59: a WiFi stall long enough to drain the DAC
     * (`SYNC underrun … head=-583ms`), then the backlog arrives as a burst of
     * already-late chunks. Pre-v6 primed 6 of them (`skipped=0, held=0ms`) and
     * parked +510 ms for the rest of the stream.
     */
    private val kitchenStall = PlayoutSim.Stall(t0 + 60_000_000, 1_600_000, burstIntervalUs = 20_000)
    private val kitchenEnd = kitchenStall.startUs + kitchenStall.durUs

    private fun kitchen(v6Prime: Boolean, corrector: Boolean) =
        PlayoutSim(queueDepthUs = 500_000, stalls = listOf(kitchenStall), v6Prime = v6Prime, corrector = corrector)
            .also { it.run(kitchenEnd + 120_000_000) }

    @Test fun `8d kitchen trace re-prime never writes a stale chunk`() {
        val v6 = kitchen(v6Prime = true, corrector = true)
        val old = kitchen(v6Prime = false, corrector = false)
        val fallback = kitchen(v6Prime = false, corrector = true)
        val v6Err = v6.maxAbsTrueErrUs(kitchenEnd)
        val oldPark = old.meanTrueErrUs(kitchenEnd + 60_000_000, kitchenEnd + 120_000_000)
        val fbPark = fallback.longestParkUs(SyncScheduler.HARD_LATE_US)
        val fbAfter = fallback.maxAbsTrueErrUs(kitchenEnd + 60_000_000)
        println(
            "SIM8d v6: stale_writes=${v6.staleWrites} prime_stale_drops=${v6.primeStaleDrops} " +
                "rebuffers=${v6.rebuffers} max|err| after stall=${ms(v6Err)}ms " +
                "recovery<15ms=${ms(maxOf(0, v6.lastViolationUs(kitchenEnd, 15_000) - kitchenEnd))}ms | " +
                "pre-v6 control: stale_writes=${old.staleWrites} parked=${ms(oldPark)}ms | " +
                "old prime + v6 corrector: hard_skips=${fallback.hardSkips} longest park=${ms(fbPark)}ms " +
                "max|err| after +60s=${ms(fbAfter)}ms"
        )
        // The harness reproduces the field defect, so the v6 result below means something.
        assertTrue("control did not reproduce the stale prime", old.staleWrites > 0)
        assertTrue("control did not park late (${ms(oldPark)} ms)", oldPark > SyncScheduler.HARD_LATE_US)
        // v6: the all-stale queue was actually hit, dropped, and nothing stale reached the DAC.
        assertTrue("scenario never produced an all-stale prime", v6.primeStaleDrops >= 1)
        assertEquals(0, v6.staleWrites)
        assertTrue("v6 |err| after the stall ${ms(v6Err)} ms", v6Err <= SyncScheduler.PRIME_SKIP_TOLERANCE_US)
        // Belt and braces: even the pre-v6 prime is repaired by the hard skip within
        // start-up guard + filter readiness + one DAC depth, and does not stay parked.
        // (v6.1: the fallback prime is a play() too, so the guard delays this repair by up to
        // STARTUP_GUARD_US — 0.84 s became 1.86 s. Accepted: this path only runs after
        // PRIME_MAX_WAIT_MS of recurring all-stale queues, and the guard is what stops every
        // ordinary start from overshooting.)
        assertTrue("fallback hard skip never fired", fallback.hardSkips >= 1)
        assertTrue(
            "fallback parked ${ms(fbPark)} ms",
            fbPark <= SyncScheduler.STARTUP_GUARD_US + SyncScheduler.ERR_FILTER_MIN_SPAN_US +
                SyncScheduler.TARGET_DEPTH_MS * 1000 + 100_000
        )
        assertTrue("fallback |err| ${ms(fbAfter)} ms after +60 s", abs(fbAfter) < 15_000)
    }

    @Test fun `8e start-up playhead lag never triggers a hard skip`() {
        // Field 2026-09-25, the companion app 0.1.636: AudioTrack's REPORTED playhead sits still after
        // play() while the DAC already renders, so readings ramp up as phantom lateness. The
        // field skip fired AND both tablets showed rebuffers=0. Scanned 100–800 ms: below ~300 ms
        // the phantom never fires a skip; from ~400 ms the frozen view drains the DAC into a real
        // start-up rebuffer (not seen in the field). 330–380 ms reproduces both field facts —
        // an unguarded phantom skip with a ~37 ms overshoot and no rebuffer — so pin that band.
        val runTo = t0 + 90_000_000L
        for (lagUs in listOf(330_000L, 380_000L)) {
            val unguarded = PlayoutSim(headReportLagUs = lagUs, startupGuard = false, noiseUs = 10_000)
            unguarded.run(runTo)
            val guarded = PlayoutSim(headReportLagUs = lagUs, startupGuard = true, noiseUs = 10_000)
            guarded.run(runTo)
            val uMax = unguarded.maxAbsTrueErrUs(t0, runTo)
            val gMax = guarded.maxAbsTrueErrUs(t0, runTo)
            val gLast = guarded.maxAbsTrueErrUs(runTo - 30_000_000, runTo)
            println(
                "SIM8e lag=${ms(lagUs)}ms unguarded: hard_skips=${unguarded.hardSkips} max|true err|=${ms(uMax)}ms | " +
                    "guarded: hard_skips=${guarded.hardSkips} max|true err|=${ms(gMax)}ms last-30s max=${ms(gLast)}ms " +
                    "rebuffers=${guarded.rebuffers}/${unguarded.rebuffers} samples=${guarded.trueErr.size}/${unguarded.trueErr.size} adj=${guarded.adjFrames}"
            )
            // Control: without the guard the phantom lateness fires a skip and overshoots early.
            // (Field overshoot sizes varied — kitchen 9 ms, living_room 78 ms — so pin the mechanism:
            // a phantom-triggered skip that leaves a real error well beyond the guarded run's.)
            assertTrue("lag ${ms(lagUs)}: control did not fire a phantom skip", unguarded.hardSkips >= 1)
            assertTrue("lag ${ms(lagUs)}: control overshoot ${ms(uMax)} ms not reproduced", uMax > 20_000 && uMax > 5 * gMax)
            // With the guard: no skip, and the start is simply accurate.
            assertEquals("lag ${ms(lagUs)}", 0, guarded.hardSkips)
            assertEquals("lag ${ms(lagUs)}: unguarded rebuffers", 0, unguarded.rebuffers)
            assertEquals("lag ${ms(lagUs)}: guarded rebuffers", 0, guarded.rebuffers)
            assertTrue("lag ${ms(lagUs)}: guarded max |true err| ${ms(gMax)} ms >= 35 ms", gMax < 35_000)
            assertTrue("lag ${ms(lagUs)}: guarded did not settle", gLast < 5_000)
        }
    }
}
