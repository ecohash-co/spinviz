package com.sendspin.logging

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class FrameStatsTest {

    @Test
    fun percentilesComeFromTheHistogram() {
        val stats = FrameStats(budgetMs = 16.7, windowMs = 1000.0)
        assertNull(stats.onFrame(0.0))
        var t = 0.0
        repeat(98) { t += 10.0; assertNull(stats.onFrame(t)) }
        t += 20.0; assertNull(stats.onFrame(t))
        t += 40.0
        val snap = stats.onFrame(t)
        assertNotNull(snap)
        snap!!
        assertEquals(100, snap.frames)
        // Conservative upper bucket edge (0.5 ms buckets): 10 ms -> 10.5, 20 ms -> 20.5.
        assertEquals(10.5, snap.p50Ms, 0.0)
        assertEquals(10.5, snap.p95Ms, 0.0)
        assertEquals(20.5, snap.p99Ms, 0.0)
        assertEquals(40.0, snap.maxMs, 1e-6)
        assertEquals(2, snap.missed)
        assertEquals(16.7, snap.budgetMs, 0.0)
        assertEquals(100_000.0 / 1030.0, snap.fps, 1e-6)
    }

    @Test
    fun missedCountsOverBudgetPlusTolerance() {
        val stats = FrameStats(budgetMs = 33.3, windowMs = 160.0)
        assertNull(stats.onFrame(0.0))
        var t = 0.0
        repeat(5) { t += 33.0; assertNull(stats.onFrame(t)) }
        t += 35.0
        val snap = stats.onFrame(t)!!
        assertEquals(6, snap.frames)
        assertEquals(1, snap.missed)
    }

    @Test
    fun sixtyHzJitterIsNotMissedButSlowFramesAre() {
        // 60 Hz display-link jitter 16.7–17.0 ms vs budget 16.7 ms: tolerated, missed 0.
        val stats = FrameStats(budgetMs = 16.7, windowMs = 1000.0)
        assertNull(stats.onFrame(0.0))
        val jitter = doubleArrayOf(16.7, 16.8, 17.0, 16.9, 16.7, 17.0)
        var t = 0.0
        var snap: FrameStats.Snapshot? = null
        var i = 0
        while (snap == null) {
            t += jitter[i % jitter.size]
            snap = stats.onFrame(t)
            i++
        }
        assertEquals(0, snap.missed)
        assertTrue("frames=${snap.frames}", snap.frames in 58..62)
        assertEquals(17.0, snap.p50Ms, 0.5)
        assertEquals(16.7, snap.budgetMs, 0.0)

        // Genuinely slow frames (~2× budget) still count as missed at 60 Hz.
        val slow = FrameStats(budgetMs = 16.7, windowMs = 160.0)
        assertNull(slow.onFrame(0.0))
        var ts = 0.0
        var slowSnap: FrameStats.Snapshot? = null
        while (slowSnap == null) {
            ts += 33.0
            slowSnap = slow.onFrame(ts)
        }
        assertEquals(6, slowSnap.frames)
        assertEquals(6, slowSnap.missed)
    }

    @Test
    fun windowResetsAfterReporting() {
        val stats = FrameStats(budgetMs = 16.7)
        assertNull(stats.onFrame(0.0))
        var t = 0.0
        var snap: FrameStats.Snapshot? = null
        while (snap == null) {
            t += 1000.0 / 60.0
            snap = stats.onFrame(t)
        }
        assertTrue("frames=${snap.frames}", snap.frames in 295..305)
        assertEquals(0, snap.missed)
        assertEquals(60.0, snap.fps, 0.5)

        // Next window starts fresh from the next frame — no carry-over frames.
        var snap2: FrameStats.Snapshot? = null
        while (snap2 == null) {
            t += 1000.0 / 60.0
            snap2 = stats.onFrame(t)
        }
        assertTrue("frames=${snap2.frames}", snap2.frames in 295..305)
        assertEquals(0, snap2.missed)
    }

    @Test
    fun zeroFramesNeverReports() {
        val stats = FrameStats(budgetMs = 16.7)
        // Baseline only: no dt sample, no report no matter how much wall time passes.
        assertNull(stats.onFrame(0.0))
        assertNull(stats.onFrame(10_000.0)) // pause gap -> reset
        assertNull(stats.onFrame(20_000.0))
        stats.reset()
        assertNull(stats.onFrame(30_000.0))
    }

    @Test
    fun pauseGapIsSkippedNotMissed() {
        val stats = FrameStats(budgetMs = 16.7)
        assertNull(stats.onFrame(0.0))
        var t = 0.0
        repeat(10) { t += 16.0; assertNull(stats.onFrame(t)) }
        // 30 s pause (app backgrounded): the first frame after resume is a gap, not a miss.
        t += 30_000.0
        assertNull(stats.onFrame(t))
        var out: FrameStats.Snapshot? = null
        while (out == null) {
            t += 16.0
            out = stats.onFrame(t)
        }
        assertEquals(0, out.missed)
        assertTrue("frames=${out.frames}", out.frames in 310..318)
    }

    @Test
    fun dtIsClampedToHistogramTop() {
        val stats = FrameStats(budgetMs = 16.7, windowMs = 100.0)
        assertNull(stats.onFrame(0.0))
        // 1500 ms < pause gap (2000) but beyond the 1024 ms histogram cap.
        assertNull(stats.onFrame(1500.0))
        var t = 1500.0
        var out: FrameStats.Snapshot? = null
        while (out == null) {
            t += 16.0
            out = stats.onFrame(t)
        }
        assertEquals(FrameStats.MAX_TRACKED_MS, out.maxMs, 0.0)
        assertEquals(1, out.missed)
    }

    @Test
    fun lineGrammarAndSanitizedScene() {
        val snap = FrameStats.Snapshot(
            fps = 59.73, frames = 298, p50Ms = 16.5, p95Ms = 17.0, p99Ms = 33.5,
            maxMs = 41.0, missed = 2, budgetMs = 16.7,
        )
        val line = snap.line("glsl", "Candle Choir.glsl", "1280x720", true)
        assertEquals(
            "perf fps=59.7 frames=298 p50_ms=16.5 p95_ms=17.0 p99_ms=33.5 max_ms=41.0 " +
                "missed=2/298 budget_ms=16.7 engine=glsl scene=Candle_Choir drawable=1280x720 post=1",
            line,
        )
        assertEquals("candle_choir", FrameStats.sanitizeScene("shader/candle_choir.glsl"))
        assertEquals("unknown", FrameStats.sanitizeScene(""))
        val longName = "1234567890abcdefghij1234567890abcdefghij"
        val s = FrameStats.sanitizeScene(longName)
        assertEquals(32, s.length)
        assertTrue(longName.startsWith(s))
    }
}
