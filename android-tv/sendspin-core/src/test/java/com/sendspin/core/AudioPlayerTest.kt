package com.sendspin.core

import co.ecohash.sendspin.playout.SyncAction
import co.ecohash.sendspin.playout.SyncScheduler
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * [AudioPlayer] tests are limited to pieces that don't touch AudioTrack (which
 * is an Android SDK native class). The queue backpressure path is purely
 * array bookkeeping and exercises easily on the JVM.
 *
 * Synchronized-playout scheduling decisions live in shared
 * [SyncScheduler] (sendspin-core-kotlin). The cases below pin the Wave-5
 * contract that AudioPlayer now delegates to — same defaults as the donor
 * copy that used to live in [AudioPlayer] (target=500ms, floor=150ms,
 * maxEarly=3s, maxLate=-1500ms). The fuller suite is
 * `SyncSchedulerTest` in the shared module.
 */
class AudioPlayerTest {

    @Test fun `enqueue rejects newest when queue exceeds MAX_QUEUE_MS`() {
        // 48kHz stereo 16-bit = 192000 bytes/sec = 192 bytes/ms.
        // One 100ms chunk = 19200 bytes. MAX_QUEUE_MS = 20000ms cap.
        val player = AudioPlayer(sampleRate = 48_000, channels = 2)

        // Fill ~200 seconds of audio — well above the 180s cap.
        val chunkMs = 100
        val chunkBytes = 48_000 * 2 * 2 * chunkMs / 1000
        repeat(2_000) {
            player.enqueue(AudioPlayer.QueuedFrame(ByteArray(chunkBytes), it.toLong()))
        }

        // Backpressure counter should be positive — some chunks were dropped.
        assertTrue(
            "expected some backpressure drops, got ${player.chunksDroppedBackpressure}",
            player.chunksDroppedBackpressure > 0L,
        )

        val level = player.getBufferLevelMs()
        assertTrue("queue exceeded cap: ${level}ms", level <= 181_000)
    }

    @Test fun `server full write-ahead lead fits under the cap without drops`() {
        // The Wave 5 stall regression check: we advertised buffer_capacity=2MB,
        // which decodes to ~10.07s of 96kHz stereo PCM. The old 10s cap sat a
        // hair UNDER that, so drop-oldest continuously discarded the due-next
        // chunks — re-dating the queue head into the future and stalling the
        // scheduler. The server's full lead must fit with room to spare.
        val player = AudioPlayer(sampleRate = 96_000, channels = 2)
        val chunkBytes = 96_000 * 2 * 2 * 100 / 1000
        // ~11 seconds decoded — just over the server's real maximum lead.
        repeat(110) {
            player.enqueue(AudioPlayer.QueuedFrame(ByteArray(chunkBytes), it.toLong()))
        }
        assertEquals(0L, player.chunksDroppedBackpressure)
    }

    // ---- Synchronized-playout scheduling (delegates to SyncScheduler) --------

    @Test fun `below target with a due chunk writes to fill the buffer`() {
        assertEquals(
            SyncAction.WRITE,
            SyncScheduler.decide(bufferedMs = 200, deltaUs = 0),
        )
    }

    @Test fun `at or above target waits so it does not overfill or play early`() {
        assertEquals(
            SyncAction.WAIT,
            SyncScheduler.decide(bufferedMs = 500, deltaUs = 0),
        )
        assertEquals(
            SyncAction.WAIT,
            SyncScheduler.decide(bufferedMs = 700, deltaUs = 10_000),
        )
    }

    @Test fun `genuinely late chunk is dropped to hold sync`() {
        assertEquals(
            SyncAction.DROP,
            SyncScheduler.decide(bufferedMs = 300, deltaUs = -2_000_000),
        )
    }

    @Test fun `late within the tolerance window is still written not dropped`() {
        assertEquals(
            SyncAction.WRITE,
            SyncScheduler.decide(bufferedMs = 300, deltaUs = -1_000_000),
        )
    }

    @Test fun `server lead stays in the software queue not the DAC`() {
        // 1 s of required_lead is jitter reserve. Writing it into AudioTrack is
        // how kitchen/MBR locked in a ~3 s standing offset (2026-09-10).
        assertEquals(
            SyncAction.WAIT,
            SyncScheduler.decide(bufferedMs = 100, deltaUs = 1_000_000),
        )
        assertEquals(
            SyncAction.WAIT,
            SyncScheduler.decide(bufferedMs = 100, deltaUs = 1_800_000),
        )
        // Fill slack still WRITEs a 100 ms-early chunk below target (RC2);
        // Sync v6 narrowed the slack to 120 ms, so 200 ms early now WAITs.
        assertEquals(
            SyncAction.WRITE,
            SyncScheduler.decide(bufferedMs = 200, deltaUs = 100_000),
        )
        assertEquals(
            SyncAction.WAIT,
            SyncScheduler.decide(bufferedMs = 200, deltaUs = 200_000),
        )
    }

    @Test fun `absurd future gap waits even at the floor`() {
        assertEquals(
            SyncAction.WAIT,
            SyncScheduler.decide(bufferedMs = 300, deltaUs = 4_000_000),
        )
        assertEquals(
            SyncAction.WAIT,
            SyncScheduler.decide(bufferedMs = 100, deltaUs = 4_000_000),
        )
    }

    @Test fun `write window is decoupled from the panic floor`() {
        for (depth in longArrayOf(0, 149, 150, 300, 499)) {
            assertEquals(
                "depth=$depth should WRITE to fill",
                SyncAction.WRITE,
                SyncScheduler.decide(bufferedMs = depth, deltaUs = 0),
            )
        }
    }

    @Test fun `shared SyncScheduler constants match the Wave-5 live-verified model`() {
        // Pin the numbers that were live-verified for grouped 96 kHz. A silent
        // drift in the shared module would re-introduce the sawtooth.
        assertEquals(500L, SyncScheduler.TARGET_DEPTH_MS)
        assertEquals(150L, SyncScheduler.UNDERRUN_FLOOR_MS)
        // Sync v6: 250 → 120 ms early slack, 80 → 30 ms hold release.
        assertEquals(120_000L, SyncScheduler.MAX_EARLY_US)
        assertEquals(30_000L, SyncScheduler.HOLD_RELEASE_US)
        assertEquals(120_000L, SyncScheduler.HARD_LATE_US)
        assertEquals(-1_500_000L, SyncScheduler.MAX_LATE_US)
        assertEquals(8_000L, SyncScheduler.PRIME_MAX_WAIT_MS)
        assertTrue(SyncScheduler.UNDERRUN_FLOOR_MS < SyncScheduler.TARGET_DEPTH_MS)
    }

    @Test fun `updateSyncState mid-stream sets pendingReprime and bumps syncGeneration`() {
        val player = AudioPlayer(sampleRate = 48_000, channels = 2)
        player.updateSyncState(true)
        assertFalse(player.isPendingReprime())
        assertEquals(0, player.syncGeneration())

        player.markPlaybackStartedForTest()
        player.updateSyncState(false)
        player.updateSyncState(true)
        assertTrue(player.isPendingReprime())
        assertEquals(1, player.syncGeneration())

        // Already synchronized — not another re-prime.
        player.updateSyncState(true)
        assertEquals(1, player.syncGeneration())
    }

    @Test fun `setUnderrunMute zeros output without clobbering retained pcmVolume`() {
        val player = AudioPlayer(sampleRate = 48_000, channels = 2)
        player.setVolume(0.8f)
        assertEquals(0.8f, player.retainedPcmVolume(), 0f)
        assertEquals(0.8f, player.effectiveOutputVolume(), 0f)

        player.setUnderrunMute(true)
        assertTrue(player.isUnderrunMuted())
        assertEquals(0.8f, player.retainedPcmVolume(), 0f)
        assertEquals(0f, player.effectiveOutputVolume(), 0f)

        // Volume/duck change during starve is remembered, not applied.
        player.setVolume(0.4f)
        assertEquals(0.4f, player.retainedPcmVolume(), 0f)
        assertEquals(0f, player.effectiveOutputVolume(), 0f)

        player.setUnderrunMute(false)
        assertFalse(player.isUnderrunMuted())
        assertEquals(0.4f, player.effectiveOutputVolume(), 0f)
    }

    @Test fun `prime skip-to-due discards already-late prefix, drains only at prime`() {
        // A2: queue head is 200ms late, second chunk is on-time → skip 1.
        val now = 1_000_000L
        val due = listOf(now - 200_000L, now + 50_000L, now + 150_000L)
        assertEquals(1, SyncScheduler.primeSkipCount(due, nowLocalUs = now))
        // All late beyond tolerance: mid-stream never drains…
        val allLate = listOf(now - 500_000L, now - 400_000L)
        assertEquals(0, SyncScheduler.primeSkipCount(allLate, nowLocalUs = now))
        // …but the prime path (Sync v6 §1, allowDrain) drops the whole stale burst.
        assertEquals(2, SyncScheduler.primeSkipCount(allLate, nowLocalUs = now, allowDrain = true))
    }

    @Test fun `software queue holds at least 12 s of 96 kHz audio without drops (Sync v6)`() {
        // buffer_capacity=4 MB ≈ 10 s of worst-case FLAC 96k send-ahead; the
        // decoded queue must hold ≥ 12 s at the stream rate.
        val player = AudioPlayer(sampleRate = 96_000, channels = 2)
        val chunkBytes = 96_000 * 2 * 2 * 100 / 1000
        repeat(130) {
            player.enqueue(AudioPlayer.QueuedFrame(ByteArray(chunkBytes), it.toLong()))
        }
        assertEquals(0L, player.chunksDroppedBackpressure)
        assertTrue(player.getBufferLevelMs() >= 12_000)
    }

    @Test fun `client hello advertises the fixed Sync v6 buffer_capacity`() {
        assertEquals(4_000_000, SendspinProtocol.PLAYER_BUFFER_CAPACITY_BYTES)
    }
}
