package com.sendspin.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

class PlaybackTelemetryTest {

    private fun sample(
        played: Long = 6,
        dropped: Long = 100,
        head: Long = 0,
        writtenImplied: Boolean = true,
    ): PlaybackHealth {
        return PlaybackHealth(
            bufferedMs = 512,
            targetMs = 500,
            floorMs = 150,
            deltaMs = -1427,
            rebuffers = 0,
            dropped = dropped,
            played = played,
            queueMs = 19882,
            playState = 3,
            head = head,
            underrunCount = 0,
            synchronized = true,
            headStalled = head == 0L && played > 0,
        )
    }

    @Test
    fun `formatSyncLine is grep-friendly and includes key fields`() {
        val line = PlaybackTelemetry.formatSyncLine(sample())
        assertTrue(line.startsWith("SYNC depth="))
        assertTrue(line.contains("target=500 "))
        assertTrue(line.contains("floor=150 "))
        assertTrue(line.contains("delta=-1427ms"))
        assertTrue(line.contains("sync_err_us=1427000 "))
        assertTrue(line.contains("dropped=100"))
        assertTrue(line.contains("played=6"))
        assertTrue(line.contains("queue=19882 "))
        assertTrue(line.contains("head=0"))
        assertTrue(line.contains("stall=1"))
        assertTrue(line.contains("sync=1"))
    }

    @Test
    fun `sync_err is the negation of deltaMs`() {
        assertEquals(1427L, sample().syncErrMs)
        val early = sample().copy(deltaMs = 250, syncErrUs = -250_000)
        assertEquals(-250L, early.syncErrMs)
        val line = PlaybackTelemetry.formatSyncLine(early)
        assertTrue(line.contains("delta=250ms"))
        assertTrue(line.contains("sync_err_us=-250000 "))
    }

    @Test
    fun `Sync v6 SYNC line carries the cross-fleet keys in spec order`() {
        // docs/SYNC-V6-SPEC.md §Telemetry — identical keys on all three clients.
        val h = sample().copy(
            bufferedMs = 498, queueMs = 6100, rebuffers = 1,
            syncErrUs = 3_400, syncErrFilteredUs = -2_100, corrPpm = -210,
            adjFrames = 37, hardSkips = 2, primeStaleDrops = 1, outLatMs = -1,
        )
        val line = PlaybackTelemetry.formatSyncLine(h)
        val contract = "SYNC depth=498 target=500 floor=150 sync_err_us=3400 sync_err_f_us=-2100 " +
            "corr_ppm=-210 adj_frames=37 hard_skips=2 prime_stale_drops=1 out_lat_ms=-1 " +
            "rebuffers=1 queue=6100"
        assertTrue(line, line.startsWith("$contract "))
        // Filter not ready → NA.
        val na = PlaybackTelemetry.formatSyncLine(sample().copy(syncErrFilteredUs = null))
        assertTrue(na.contains(" sync_err_f_us=NA "))
    }

    @Test
    fun `drop rate percent`() {
        assertEquals(0, sample(played = 0, dropped = 0).dropRatePercent)
        assertEquals(50, sample(played = 50, dropped = 50).dropRatePercent)
        assertEquals(94, sample(played = 6, dropped = 100).dropRatePercent)
    }

    @Test
    fun `shouldEmit respects interval`() {
        assertTrue(PlaybackTelemetry.shouldEmit(nowMs = 3000, lastEmitMs = 0, intervalMs = 2000))
        assertFalse(PlaybackTelemetry.shouldEmit(nowMs = 1500, lastEmitMs = 0, intervalMs = 2000))
        assertTrue(PlaybackTelemetry.shouldEmit(nowMs = 2000, lastEmitMs = 0, intervalMs = 2000))
    }

    @Test
    fun `isHeadStalled matches the Wave-5 frozen-head signature`() {
        assertTrue(PlaybackTelemetry.isHeadStalled(head = 0, framesWritten = 24000, playState = 3))
        assertFalse(PlaybackTelemetry.isHeadStalled(head = 100, framesWritten = 24000, playState = 3))
        assertFalse(PlaybackTelemetry.isHeadStalled(head = 0, framesWritten = 0, playState = 3))
        assertFalse(PlaybackTelemetry.isHeadStalled(head = 0, framesWritten = 24000, playState = 2))
    }

    @Test
    fun `appendToFile writes a health line`() {
        val dir = createTempDir(prefix = "spinviz-health-")
        try {
            val file = File(dir, "playback_health.log")
            // Force interval by using a large nowMs delta from 0.
            PlaybackTelemetry.appendToFile(file, sample(), nowMs = PlaybackTelemetry.FILE_INTERVAL_MS + 1)
            // Second call within interval should no-op (may or may not write depending
            // on CAS from parallel tests — use a much later timestamp).
            PlaybackTelemetry.appendToFile(file, sample(played = 10), nowMs = PlaybackTelemetry.FILE_INTERVAL_MS * 3)
            assertTrue(file.exists())
            val text = file.readText()
            assertTrue(text.contains("PLAYBACK_HEALTH"))
            assertTrue(text.contains("SYNC depth="))
        } finally {
            dir.deleteRecursively()
        }
    }
}
