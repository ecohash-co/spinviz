package com.sendspin.core

import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioTrack
import co.ecohash.sendspin.playout.Correction
import co.ecohash.sendspin.playout.SampleAdjust
import co.ecohash.sendspin.playout.SyncAction
import co.ecohash.sendspin.playout.SyncCorrector
import co.ecohash.sendspin.playout.SyncScheduler
import com.sendspin.logging.SpinLog
import java.io.File
import java.util.concurrent.ConcurrentLinkedDeque
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

/**
 * Synchronized PCM audio player with three-phase buffering.
 *
 * Phase 1 (Buffering): Accumulate chunks until we have ~75% of bufferMs worth of audio.
 * Phase 2 (Prime & Start): Write buffered chunks to AudioTrack, call play().
 * Phase 3 (Steady-State Sync): Compare chunk timestamps to AudioTrack position,
 *          drop late chunks, wait for early chunks. Detect underruns and rebuffer.
 *
 * Ported from the companion app's SendspinAudioPlayer — adapted for SpinViz's thread-based
 * architecture (no coroutines dependency in sendspin-core).
 *
 * ## Known stall: AudioTrack start threshold (API 31+)
 * A streaming AudioTrack defaults to a full-buffer start threshold — `play()` sits
 * in PLAYSTATE_PLAYING with `playbackHeadPosition == 0` until the threshold is met.
 * The sync scheduler only maintains [SyncScheduler.TARGET_DEPTH_MS] of write-ahead,
 * so depth can sit at ~512 ms forever while every subsequent chunk is marked late
 * (`played=6 dropped=N head=0 queue=20s`). We lower the threshold on API 31+, size
 * the hardware buffer relative to the target depth, force-fill until the head moves,
 * and fall back to non-gated writes if the head stays frozen.
 */
class AudioPlayer(
    private val sampleRate: Int,
    private val channels: Int,
    private val bufferMs: Int = 1000  // 1000ms default — FLAC 96kHz needs headroom
) {
    private var audioTrack: AudioTrack? = null
    // Deque (not queue) so a Sync v6 hard skip can replace the head with its
    // front-trimmed remainder. Producer offers at the tail; only the play
    // thread touches the head.
    private val queue = ConcurrentLinkedDeque<QueuedFrame>()
    // Running total of bytes currently queued. Maintained incrementally so
    // enqueue()/getBufferLevelMs() don't do an O(n) queue.sumOf scan ~40×/s.
    private val queuedBytes = AtomicLong(0)
    @Volatile private var running = false
    private var playThread: Thread? = null

    // Linear PCM gain 0.0-1.0 applied to AudioTrack. Reflects MA volume/mute
    // via server/command. Held so it survives (re)start of the track and is
    // NOT clobbered by I-5 underrun mute (see [underrunMuted]).
    @Volatile private var pcmVolume = 1.0f
    // I-5: zeros output independently of [pcmVolume]. Recovery unmutes to the
    // retained volume (× duck, applied via setVolume / applyOutputVolume).
    private val underrunMuted = AtomicBoolean(false)

    // Optional playback-time PCM tap. Invoked from writeChunk with the exact
    // chunk being written to AudioTrack — this is what the visualizer should
    // consume so FFT/beat line up with the speakers instead of leading them
    // by the AudioTrack occupancy (the decode-time onPcmFrame tap leads audio).
    @Volatile var onPcmPlayback: ((ByteArray) -> Unit)? = null

    /**
     * Platform audio-output latency estimate from [AudioTrack.getTimestamp] (ms), or
     * NaN when unavailable (no track yet, no timestamp yet, or API < 24). Read by the
     * debug-only latency calibration mode.
     */
    fun outputLatencyMs(): Double {
        val track = audioTrack ?: return Double.NaN
        if (android.os.Build.VERSION.SDK_INT < android.os.Build.VERSION_CODES.N) return Double.NaN
        return try {
            val ts = android.media.AudioTimestamp()
            if (!track.getTimestamp(ts)) return Double.NaN
            // ts.framePosition is the playback head at ts.nanoTime (future vs now).
            val framesAtNow = ts.framePosition +
                (ts.nanoTime - System.nanoTime()) * sampleRate / 1_000_000_000.0
            val latencyFrames = framesWritten.get().toDouble() - framesAtNow
            if (latencyFrames.isNaN() || latencyFrames < 0) Double.NaN
            else latencyFrames * 1000.0 / sampleRate.coerceAtLeast(1)
        } catch (e: Exception) {
            Double.NaN
        }
    }

    // Lazy server→local timestamp conversion (Wave 5 iteration #2). When set,
    // QueuedFrame.timestampUs is in the SERVER clock domain and is converted to
    // local-monotonic playout time AT SCHEDULING TIME, each tick, via this
    // callback (TimeSyncManager.serverToLocalTime). Converting at enqueue time
    // froze whatever clock offset existed at arrival into 10+ seconds of queue —
    // a 96 kHz stream start floods the WebSocket, starves time-sync, and any
    // offset garbage acquired then permanently poisoned every queued chunk even
    // after the clock re-locked. With lazy conversion the queue re-times itself
    // the moment the filter heals. When null (tests / legacy), timestamps are
    // treated as already local.
    @Volatile var serverToLocalUs: ((Long) -> Long)? = null

    private fun toLocalUs(timestampUs: Long): Long =
        serverToLocalUs?.invoke(timestampUs) ?: timestampUs

    // I-5 underrun signal hooks (ADDITIVE — do not change buffering timing).
    @Volatile var onUnderrun: (() -> Unit)? = null
    @Volatile var onRecovered: (() -> Unit)? = null

    // Optional path for operator-pullable playback health (set by SendspinClient).
    @Volatile var healthLogFile: File? = null

    // Synchronized playback tracking
    private val framesWritten = AtomicLong(0)
    private val playbackStarted = AtomicBoolean(false)

    // Sync state — when false, use immediate-write fallback (single-device playback).
    // When true, use timestamp-gated Phase 3 for multi-device sync.
    // Default false: single-TV works out of the box without waiting for sync convergence.
    private val isSynchronized = AtomicBoolean(false)

    // When true, skip timestamp gating and write as data arrives (head-stall recovery).
    // Cleared once the head actually moves — salvage must not exile the device
    // from grouped sync for the rest of the stream.
    private val forceImmediate = AtomicBoolean(false)

    // Mid-stream Kalman lock (or forceImmediate lift while already sync'd)
    // while playing: the play loop pause+flushes hardware and re-enters
    // Phase 1/2 instead of dropping into Phase 3 on a timestamp-blind buffer.
    private val pendingReprime = AtomicBoolean(false)
    private val syncGeneration = AtomicInteger(0)

    // Server-calibrated fixed output-delay compensation (server/command
    // set_static_delay, Invariant I-6). Subtracted from each chunk's playout
    // timestamp in the Phase-3 scheduler.
    @Volatile private var staticDelayUs: Long = 0L

    /** Apply the server-calibrated static output delay (ms). */
    fun setStaticDelayMs(ms: Int) {
        staticDelayUs = ms.toLong() * 1000L
    }

    // ---- Sync v6 (sendspin-core-kotlin docs/SYNC-V6-SPEC.md) ----
    // Continuous correction loop: median-filtered sync error → micro drop/insert
    // of frames on real-audio writes, or one DAC-aware hard skip past
    // HARD_LATE_US. Play-thread only (not thread-safe): other threads request a
    // reset through [correctorResetRequested].
    private val corrector = SyncCorrector(sampleRate.coerceAtLeast(1))
    private val correctorResetRequested = AtomicBoolean(false)
    @Volatile var hardSkips = 0L; private set
    @Volatile var primeStaleDrops = 0L; private set
    /** Signed cumulative frames inserted (+) / dropped (−) by micro-correction. */
    @Volatile var adjFramesTotal = 0L; private set

    // Statistics (visible to diagnostics)
    @Volatile var chunksPlayed = 0L; private set
    @Volatile var chunksDropped = 0L; private set
    @Volatile var chunksDroppedBackpressure = 0L; private set

    /**
     * Feed Kalman convergence into the player. Rising-edge lock while already
     * playing requests a re-prime (the loop pause+flushes hardware and
     * re-enters Phase 1/2 with A2 skip + shouldHoldPrime). Does **not**
     * silently enter Phase 3 on a timestamp-blind buffer.
     */
    fun updateSyncState(synchronized: Boolean) {
        val was = isSynchronized.getAndSet(synchronized)
        if (PlaybackSyncPolicy.shouldRequestReprimeOnSyncLock(
                wasSynchronized = was,
                nowSynchronized = synchronized,
                playbackStarted = playbackStarted.get(),
            )
        ) {
            pendingReprime.set(true)
            val gen = syncGeneration.incrementAndGet()
            SpinLog.i(TAG, "Kalman locked mid-stream — pending re-prime gen=$gen " +
                    "(not entering Phase 3 on timestamp-blind buffer)")
        }
    }

    /**
     * Set linear PCM gain (0.0-1.0). Retained across track restarts and
     * across I-5 underrun mute. While underrun-muted the AudioTrack stays
     * silent; the new level is applied on unmute.
     */
    fun setVolume(volume: Float) {
        pcmVolume = volume.coerceIn(0f, 1f)
        applyTrackVolume()
    }

    /**
     * I-5 underrun mute: zeros **output** without changing [pcmVolume].
     * Recovery ([setUnderrunMute] false) restores the retained volume.
     */
    fun setUnderrunMute(muted: Boolean) {
        if (underrunMuted.getAndSet(muted) == muted) return
        applyTrackVolume()
        SpinLog.i(TAG, "Underrun mute=$muted (retained pcmVolume=$pcmVolume)")
    }

    /** Output gain actually applied to AudioTrack (0 while underrun-muted). */
    fun effectiveOutputVolume(): Float =
        PlaybackSyncPolicy.effectiveOutputVolume(pcmVolume, underrunMuted.get())

    internal fun retainedPcmVolume(): Float = pcmVolume
    internal fun isUnderrunMuted(): Boolean = underrunMuted.get()
    internal fun isPendingReprime(): Boolean = pendingReprime.get()
    internal fun syncGeneration(): Int = syncGeneration.get()
    internal fun isForceImmediate(): Boolean = forceImmediate.get()
    /** Test hook: the play loop is the only production writer of this flag. */
    internal fun markPlaybackStartedForTest() { playbackStarted.set(true) }

    private fun applyTrackVolume() {
        val out = effectiveOutputVolume()
        try {
            audioTrack?.setVolume(out)
        } catch (e: Exception) {
            SpinLog.w(TAG, "setVolume failed: ${e.message}")
        }
    }

    /** [timestampUs] is in the SERVER clock domain when [serverToLocalUs] is
     *  set (production — converted lazily at scheduling time), or already-local
     *  when it is null (tests / immediate-only use). */
    data class QueuedFrame(val data: ByteArray, val timestampUs: Long)

    fun start() {
        if (running) return
        val channelMask = if (channels == 1) AudioFormat.CHANNEL_OUT_MONO else AudioFormat.CHANNEL_OUT_STEREO
        val encoding = AudioFormat.ENCODING_PCM_16BIT
        val minBuffer = AudioTrack.getMinBufferSize(sampleRate, channelMask, encoding)

        // AudioTrack hardware buffer: large enough for jitter, but not so large
        // that a full-buffer start threshold can never be reached while the
        // scheduler only maintains TARGET_DEPTH_MS of write-ahead.
        val bytesPerFrame = channels * 2 // 16-bit output
        val bytesPerMs = sampleRate * bytesPerFrame / 1000
        // ~2× target depth (1 s at default 500 ms target) or 1.5× bufferMs, whichever larger.
        val audioTrackBufferMs = maxOf(
            (bufferMs * 3) / 2,
            (SyncScheduler.TARGET_DEPTH_MS * 2).toInt(),
        )
        val configuredBufferSize = bytesPerMs * audioTrackBufferMs
        val bufferSize = maxOf(minBuffer, configuredBufferSize)

        SpinLog.i(TAG, "AudioTrack: ${sampleRate}Hz ${channels}ch, buffer=${bufferSize / bytesPerMs}ms, " +
                "prePlay=${bufferMs * 3 / 4}ms, lateThreshold=${-SyncScheduler.MAX_LATE_US / 1000}ms")

        audioTrack = AudioTrack.Builder()
            .setAudioAttributes(
                AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_MEDIA)
                    .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC)
                    .build()
            )
            .setAudioFormat(
                AudioFormat.Builder()
                    .setSampleRate(sampleRate)
                    .setChannelMask(channelMask)
                    .setEncoding(encoding)
                    .build()
            )
            .setTransferMode(AudioTrack.MODE_STREAM)
            .setBufferSizeInBytes(bufferSize)
            .build()

        if (audioTrack?.state != AudioTrack.STATE_INITIALIZED) {
            SpinLog.e(TAG, "AudioTrack failed to initialize")
            audioTrack?.release()
            audioTrack = null
            return
        }

        // CRITICAL for synchronized mode (API 31+): a streaming AudioTrack's
        // default START THRESHOLD is the full buffer capacity — play() does not
        // begin rendering until that many frames are buffered. Immediate mode
        // survives this by accident (blocking writes eventually fill the
        // buffer), but the sync scheduler deliberately holds only
        // SyncScheduler.TARGET_DEPTH_MS (~500 ms) of write-ahead, so
        // the track sits in PLAYSTATE_PLAYING forever with a frozen head
        // position and renders nothing (the "played=6, depth=512ms, head=0"
        // stall). Lower the threshold so rendering starts once the primed
        // audio is in.
        if (android.os.Build.VERSION.SDK_INT >= 31) {
            try {
                val thresholdFrames = (sampleRate / 10).coerceAtLeast(1) // ~100 ms
                audioTrack?.setStartThresholdInFrames(thresholdFrames)
                SpinLog.i(TAG, "AudioTrack start threshold lowered to $thresholdFrames frames " +
                        "(~100ms; default is full buffer = never reached in sync mode)")
            } catch (e: Exception) {
                SpinLog.w(TAG, "setStartThresholdInFrames failed: ${e.message}")
            }
        }

        // Apply retained volume/mute (survives track restarts on new streams).
        applyTrackVolume()

        // Don't call play() here — the playback loop handles it after buffering
        playbackStarted.set(false)
        framesWritten.set(0)
        chunksPlayed = 0
        chunksDropped = 0
        forceImmediate.set(false)
        pendingReprime.set(false)
        // Sync v6: reset on stream/start (a new stream builds a new player,
        // but a restart of this one must not inherit the old filter).
        corrector.reset()
        correctorResetRequested.set(false)
        hardSkips = 0
        primeStaleDrops = 0
        adjFramesTotal = 0
        running = true
        playThread = Thread { loop() }.also { it.start() }
    }

    fun stop() {
        running = false
        val thread = playThread
        playThread = null
        try { thread?.interrupt() } catch (e: Exception) { SpinLog.w(TAG, "Error interrupting play thread: ${e.message}") }
        // Join briefly so the play thread is out of track.write() before we
        // tear down the AudioTrack — cross-thread release() while a write is in
        // flight is the documented crash vector (IllegalStateException on a bare
        // Thread => process death). writeChunk also guards defensively.
        try { thread?.join(300) } catch (_: InterruptedException) {}
        try {
            audioTrack?.pause()
            audioTrack?.flush()
            audioTrack?.release()
        } catch (e: Exception) {
            SpinLog.w(TAG, "Error stopping AudioTrack: ${e.message}")
        }
        audioTrack = null
        queue.clear()
        queuedBytes.set(0)
        playbackStarted.set(false)
        framesWritten.set(0)
        forceImmediate.set(false)
        pendingReprime.set(false)
        underrunMuted.set(false)
    }

    /**
     * Seek/flush: discard queued + hardware-buffered audio. AudioTrack.flush()
     * is a documented no-op unless the track is paused or stopped, so we
     * pause → flush → play rather than flushing mid-play (which left up to
     * ~2s of stale audio in the hardware buffer after a seek).
     */
    fun clear() {
        queue.clear()
        queuedBytes.set(0)
        try {
            val track = audioTrack
            if (track != null && playbackStarted.get()) {
                track.pause()
                track.flush()
                track.play()
            } else {
                track?.flush()
            }
        } catch (e: Exception) {
            SpinLog.w(TAG, "Error during clear(): ${e.message}")
        }
        framesWritten.set(0)
        // Sync v6: flush / stream/clear resets the corrector. The corrector is
        // play-thread-only, so request it; the loop honours it next tick.
        correctorResetRequested.set(true)
    }

    /**
     * Queue a decoded PCM frame for playback.
     *
     * Bounded: if the queue already holds [MAX_QUEUE_MS], **reject the newest**
     * frame. Dropping the oldest (due-next) audio during a timeline hold is
     * how the head stays ~20 s in the future forever and grouped sync never
     * catches the playhead.
     */
    fun enqueue(frame: QueuedFrame) {
        val bytesPerMs = sampleRate * channels * 2 / 1000
        if (bytesPerMs > 0) {
            val maxBytes = (MAX_QUEUE_MS * bytesPerMs).toLong()
            if (queuedBytes.get() > maxBytes) {
                chunksDroppedBackpressure++
                if (chunksDroppedBackpressure == 1L || chunksDroppedBackpressure % 200 == 0L) {
                    SpinLog.w(TAG, "Backpressure drop newest #$chunksDroppedBackpressure " +
                            "(queue=${getBufferLevelMs()}ms cap=${MAX_QUEUE_MS}ms)")
                }
                return
            }
        }
        queue.offer(frame)
        queuedBytes.addAndGet(frame.data.size.toLong())
    }

    /** Poll the queue, keeping the [queuedBytes] counter in sync. */
    private fun pollFrame(): QueuedFrame? {
        val frame = queue.poll() ?: return null
        queuedBytes.addAndGet(-frame.data.size.toLong())
        return frame
    }

    /**
     * Get current software buffer level in milliseconds. O(1) — reads the
     * incrementally-maintained byte counter rather than scanning the queue.
     */
    fun getBufferLevelMs(): Int {
        val bytesPerFrame = channels * 2
        val bytesPerMs = sampleRate * bytesPerFrame / 1000
        if (bytesPerMs <= 0) return 0
        return (queuedBytes.get() / bytesPerMs).toInt()
    }

    private fun loop() {
        val track = audioTrack ?: return
        val bytesPerFrame = channels * 2 // 16-bit output
        val targetBufferMs = bufferMs * 3 / 4 // Pre-play: buffer 75% before starting
        var rebufferCount = 0
        var primeDeadlineMs = 0L
        // Throttle for the rich synchronized-playout telemetry.
        var lastSyncTelemetryMs = 0L
        // Last chunksPlayed value the health log fired at (see below).
        var lastHealthLoggedAt = -1L
        var consecutiveDrops = 0L
        var headEverMoved = false
        // Sync v6 timeline-hold hysteresis (SyncScheduler.isTimelineHold).
        var holding = false
        // Sync v6 §1 fallback clock: when the current (re-)prime epoch began
        // (loop start / underrun / re-prime), and how many stale drains it saw.
        var primeEpochMs = System.currentTimeMillis()
        var staleDropsThisEpoch = 0

        SpinLog.d(TAG, "Playback loop started (bufferMs=$bufferMs, targetBufferMs=$targetBufferMs, " +
                "syncTargetDepth=${SyncScheduler.TARGET_DEPTH_MS}ms syncFloor=${SyncScheduler.UNDERRUN_FLOOR_MS}ms, " +
                "sync=${isSynchronized.get()})")

        while (running) {
            val headPosition = try {
                track.playbackHeadPosition.toLong() and 0xFFFFFFFFL
            } catch (_: Exception) {
                0L
            }
            if (headPosition > 0L) headEverMoved = true

            // Sync v6: flush / stream/clear from another thread → reset here. v6.1: clear()
            // pause/flush/play()s a running DAC, so this is a restart: arm the start-up guard.
            if (correctorResetRequested.getAndSet(false)) {
                corrector.onPlaybackStarted(System.nanoTime() / 1000L)
                holding = false
            }

            // Head-stall salvage must not exile this device from the group forever.
            if (PlaybackSyncPolicy.shouldClearForceImmediate(forceImmediate.get(), headEverMoved)) {
                forceImmediate.set(false)
                SpinLog.i(TAG, "Cleared forceImmediate after head moved (head=$headPosition)")
                if (PlaybackSyncPolicy.shouldRequestReprimeOnForceImmediateClear(
                        clearedForceImmediate = true,
                        nowSynchronized = isSynchronized.get(),
                        playbackStarted = playbackStarted.get(),
                    )
                ) {
                    pendingReprime.set(true)
                    val gen = syncGeneration.incrementAndGet()
                    SpinLog.i(TAG, "Pending re-prime after forceImmediate clear gen=$gen")
                }
            }

            // Kalman lock (or forceImmediate lift) while already playing: re-enter
            // Phase 1/2. Pause+flush hardware only — keep the software queue.
            if (PlaybackSyncPolicy.shouldHonorPendingReprime(
                    pendingReprime.get(),
                    isSynchronized.get(),
                    playbackStarted.get(),
                    forceImmediate.get(),
                )
            ) {
                pendingReprime.set(false)
                SpinLog.i(TAG, "Re-prime for grouped sync: pause+flush hardware, keep " +
                        "software queue (${getBufferLevelMs()}ms), gen=${syncGeneration.get()}")
                flushHardwareForReprime(track)
                headEverMoved = false
                consecutiveDrops = 0
                holding = false
                primeEpochMs = System.currentTimeMillis()
                staleDropsThisEpoch = 0
                corrector.reset()
                continue
            }

            // ---- Sync not converged OR force-immediate recovery ----
            // Single-device playback: skip timestamp gating, write chunks as they arrive.
            // Also used when the AudioTrack head is stuck (start-threshold stall).
            if (!isSynchronized.get() || forceImmediate.get()) {
                // Prime ~PRIME_MS of audio before the first play() so the
                // hardware buffer doesn't immediately underrun on the opening
                // chunk. Bounded by PRIME_MAX_WAIT_MS so a short/stuttering
                // stream still starts instead of stalling forever.
                if (!playbackStarted.get()) {
                    if (getBufferLevelMs() < PRIME_MS) {
                        if (primeDeadlineMs == 0L) primeDeadlineMs = System.currentTimeMillis() + PRIME_MAX_WAIT_MS
                        if (System.currentTimeMillis() < primeDeadlineMs && getBufferLevelMs() > 0) {
                            try { Thread.sleep(5) } catch (_: InterruptedException) { break }
                            continue
                        }
                        if (getBufferLevelMs() == 0) {
                            try { Thread.sleep(5) } catch (_: InterruptedException) { break }
                            continue
                        }
                    }
                    var primed = 0
                    while (true) {
                        val f = pollFrame() ?: break
                        writeChunk(track, f, bytesPerFrame)
                        primed++
                    }
                    track.play()
                    playbackStarted.set(true)
                    primeDeadlineMs = 0L
                    forceFillUntilHeadMoves(track, bytesPerFrame)
                    SpinLog.i(TAG, "AudioTrack started (immediate mode): primed $primed chunks " +
                            "(forceImmediate=${forceImmediate.get()})")
                    continue
                }
                val chunk = pollFrame()
                if (chunk == null) {
                    try { Thread.sleep(5) } catch (_: InterruptedException) { break }
                    continue
                }
                writeChunk(track, chunk, bytesPerFrame)
                continue
            }

            // ---- Phase 1: Buffering (initial or rebuffer) ----
            if (!playbackStarted.get()) {
                val bufferLevel = getBufferLevelMs()
                if (bufferLevel < targetBufferMs) {
                    try { Thread.sleep(5) } catch (_: InterruptedException) { break }
                    continue
                }

                // A2 skip-to-due, Sync v6 §1 (D1 — the stale prime): discard the
                // already-late prefix so prime anchors on a chunk still on the
                // timeline. allowDrain=true: after a WiFi stall the backlog is a
                // burst of already-late chunks, and priming it is the kitchen
                // +510 ms park. Fallback: if stale drains keep recurring for
                // PRIME_MAX_WAIT_MS since the underrun, prime anyway (old
                // behaviour) — the hard skip repairs it within one DAC depth,
                // which bounds the outage if the clock estimate itself is wrong.
                val nowLocalUs = System.nanoTime() / 1000L
                val primeFallback = staleDropsThisEpoch > 0 &&
                    System.currentTimeMillis() - primeEpochMs > SyncScheduler.PRIME_MAX_WAIT_MS
                var examined = 0
                val skip = SyncScheduler.primeSkipCount(
                    dueUsInQueueOrder = sequence {
                        // Snapshot due times without consuming — the deque
                        // iterator is weakly consistent; good enough for a count.
                        for (f in queue) {
                            examined++
                            yield(toLocalUs(f.timestampUs) - staticDelayUs)
                        }
                    }.asIterable(),
                    nowLocalUs = nowLocalUs,
                    allowDrain = !primeFallback,
                )
                val drainedAll = !primeFallback && skip > 0 && skip == examined
                var skipped = 0
                var skippedUs = 0L
                while (skipped < skip) {
                    val f = pollFrame() ?: break
                    skippedUs += frameDurUs(f, bytesPerFrame)
                    skipped++
                    chunksDropped++
                }
                if (drainedAll) {
                    primeStaleDrops++
                    staleDropsThisEpoch++
                    SpinLog.w(TAG, "Prime: all $skipped queued chunk(s) stale (${skippedUs / 1000} ms) " +
                            "- dropped, re-accumulating")
                    continue
                }
                if (!primeFallback && getBufferLevelMs() < SyncScheduler.TARGET_DEPTH_MS) {
                    // Never prime short on the remnant of a stale burst.
                    if (skipped > 0) {
                        staleDropsThisEpoch++
                        SpinLog.i(TAG, "Prime skip-to-due: discarded $skipped already-late chunks; " +
                                "remnant ${getBufferLevelMs()}ms < ${SyncScheduler.TARGET_DEPTH_MS}ms - re-accumulating")
                    }
                    continue
                }
                if (primeFallback) {
                    SpinLog.w(TAG, "Prime: stale re-accumulation exceeded ${SyncScheduler.PRIME_MAX_WAIT_MS}ms " +
                            "since underrun ($staleDropsThisEpoch stale drain(s)) - priming anyway " +
                            "(hard skip will re-join the timeline)")
                } else if (skipped > 0) {
                    SpinLog.i(TAG, "Prime skip-to-due: discarded $skipped already-late chunks")
                }

                // ---- Phase 2: Prime & Start (reconciled with Phase-3) ----
                // Fill the AudioTrack to the MAINTAINED target depth — NOT "dump
                // the whole accumulation".
                var primedChunks = 0
                var firstPrimedServerTsUs = Long.MIN_VALUE
                while ((framesWritten.get() * 1000L / maxOf(1, sampleRate)) < SyncScheduler.TARGET_DEPTH_MS) {
                    val buffered = pollFrame() ?: break
                    if (firstPrimedServerTsUs == Long.MIN_VALUE) firstPrimedServerTsUs = buffered.timestampUs
                    writeChunk(track, buffered, bytesPerFrame)
                    primedChunks++
                }
                // Align start to the group timeline: hold the (paused) primed
                // buffer until the first primed sample is actually due.
                val holdStartMs = System.currentTimeMillis()
                if (firstPrimedServerTsUs != Long.MIN_VALUE) {
                    val startDeadlineMs = holdStartMs + SyncScheduler.PRIME_MAX_WAIT_MS
                    while (running &&
                        SyncScheduler.shouldHoldPrime(
                            nowLocalUs = System.nanoTime() / 1000L,
                            firstPrimedLocalUs = toLocalUs(firstPrimedServerTsUs),
                            staticDelayUs = staticDelayUs,
                        ) &&
                        System.currentTimeMillis() < startDeadlineMs
                    ) {
                        try { Thread.sleep(2) } catch (_: InterruptedException) { break }
                    }
                }
                val heldMs = System.currentTimeMillis() - holdStartMs
                val primedMs = framesWritten.get() * 1000L / maxOf(1, sampleRate)
                track.play()
                playbackStarted.set(true)
                holding = false
                // Sync v6: a (re-)prime starts a fresh error history. v6.1: and arms the start-up
                // guard — right after play() the reported playhead lags the audio already
                // rendering; acting on that phantom lateness overshot a tablet to −78 ms (2026-09-25).
                corrector.onPlaybackStarted(System.nanoTime() / 1000L)
                staleDropsThisEpoch = 0
                // Unstick start-threshold stalls before entering Phase 3.
                when (val extra = forceFillUntilHeadMoves(track, bytesPerFrame)) {
                    -1 -> {
                        SpinLog.w(TAG, "Head still frozen after force-fill — switching to force-immediate")
                        forceImmediate.set(true)
                    }
                    0 -> headEverMoved = true
                    else -> {
                        // UR3: ~1.3 s of silence to unstick, then 1.4 s late forever
                        // because 1.4 s is inside MAX_LATE. Flush the stall audio
                        // and re-anchor on due chunks (once).
                        headEverMoved = true
                        recoverStartStall(track, bytesPerFrame, extra)
                        // v6.1: recoverStartStall re-play()s the track — a restart, so guard it.
                        corrector.onPlaybackStarted(System.nanoTime() / 1000L)
                    }
                }
                if (rebufferCount > 0) {
                    SpinLog.i(TAG, "Resumed after rebuffer #$rebufferCount: primed $primedChunks chunks " +
                            "to ${primedMs}ms (skipped=$skipped, held=${heldMs}ms, " +
                            "target=${SyncScheduler.TARGET_DEPTH_MS}ms, ${bufferLevel}ms accumulated)")
                    try { onRecovered?.invoke() } catch (e: Exception) { SpinLog.w(TAG, "onRecovered hook failed: ${e.message}") }
                } else {
                    SpinLog.i(TAG, "AudioTrack started: primed $primedChunks chunks to ${primedMs}ms " +
                            "(skipped=$skipped, held=${heldMs}ms, " +
                            "target=${SyncScheduler.TARGET_DEPTH_MS}ms, ${bufferLevel}ms accumulated)")
                }
                continue
            }

            // ---- Phase 3: Steady-State Sync ----
            val chunk = queue.peek()
            if (chunk == null) {
                try { Thread.sleep(2) } catch (_: InterruptedException) { break }
                continue
            }

            // Calculate AudioTrack buffer occupancy (head observed at loop top)
            val written = framesWritten.get()
            val framesBuffered = written - headPosition
            val bufferedMs = if (sampleRate > 0) framesBuffered * 1000L / sampleRate else 0L

            // Mid-stream head stall: written frames but head never advanced.
            // Force-fill once more; if still stuck, abandon timestamp gating so
            // audio still reaches the speakers (single-TV salvage path).
            if (!headEverMoved && PlaybackTelemetry.isHeadStalled(
                    head = headPosition,
                    framesWritten = written,
                    playState = track.playState,
                )
            ) {
                SpinLog.w(TAG, "SYNC head stall detected (head=0 written=${written}): force-filling")
                if (forceFillUntilHeadMoves(track, bytesPerFrame) < 0) {
                    forceImmediate.set(true)
                    consecutiveDrops = 0
                    continue
                }
                headEverMoved = true
            }

            val nowUs = System.nanoTime() / 1000L
            val playTimeUs = if (sampleRate > 0) {
                nowUs + (framesBuffered * 1_000_000L / sampleRate)
            } else {
                nowUs
            }

            val deltaUs = SyncScheduler.playoutDeltaUs(
                localTimestampUs = toLocalUs(chunk.timestampUs),
                playTimeUs = playTimeUs,
                staticDelayUs = staticDelayUs,
            )
            val rawErrUs = -deltaUs   // sync_err_us: + = this device renders late

            // Sync v6 §4: feed the raw error to the corrector on EVERY Phase-3
            // tick (it decimates to 20 ms internally), then act on its plan.
            // HARD_SKIP replaces the pre-v6 catch-up (which fired only at
            // -MAX_EARLY_US with a fat queue and skipped to `now`, so it could
            // never remove lateness already in the DAC). The skip target is
            // playTime, and it may drain the queue — the corrected re-prime
            // then re-anchors by construction.
            corrector.observe(nowUs, rawErrUs)
            if (corrector.plan() == Correction.HARD_SKIP) {
                val lateMs = (corrector.filteredErrUs ?: rawErrUs) / 1000
                val (skippedChunks, trimmedUs) = executeHardSkip(playTimeUs, bytesPerFrame)
                corrector.reset()
                hardSkips++
                holding = false
                consecutiveDrops = 0
                SpinLog.w(TAG, "SYNC hard skip: $lateMs ms late (filtered) - skipped $skippedChunks chunk(s) + " +
                        "${trimmedUs / 1000} ms trim to re-join the group timeline")
                continue
            }

            // Underrun panic: producer starvation only (head is due/late and
            // the hardware has bled under the floor). Early heads are the
            // timeline hold's job (silence pad below), not a flush.
            if (sampleRate > 0 && framesBuffered >= 0 && bufferedMs < SyncScheduler.UNDERRUN_FLOOR_MS &&
                deltaUs <= 0
            ) {
                rebufferCount++
                SpinLog.w(TAG, "SYNC underrun: ${bufferedMs}ms < floor ${SyncScheduler.UNDERRUN_FLOOR_MS}ms " +
                        "(rebuffer #$rebufferCount, played=$chunksPlayed, dropped=$chunksDropped, " +
                        "queue=${getBufferLevelMs()}ms, head=${deltaUs / 1000}ms)")
                try { onUnderrun?.invoke() } catch (e: Exception) { SpinLog.w(TAG, "onUnderrun hook failed: ${e.message}") }
                track.pause()
                track.flush()
                playbackStarted.set(false)
                framesWritten.set(0)
                headEverMoved = false
                holding = false
                primeEpochMs = System.currentTimeMillis()
                staleDropsThisEpoch = 0
                corrector.reset()
                continue
            }

            // Timeline hold (early head past MAX_EARLY_US, released at the
            // stricter HOLD_RELEASE_US). Do NOT pause() — grouped play waits in
            // the software queue, not by stopping the speakers. If the hardware
            // still has cushion, just don't write; if it's about to starve, pad
            // silence so the playhead stays on the group clock (a gap, not a
            // reprime/offset re-roll). Pads are never micro-adjusted.
            val wasHolding = holding
            if (SyncScheduler.isTimelineHold(deltaUs, wasHolding)) {
                holding = true
                consecutiveDrops = 0
                // Only pad a *small* hole. A 20 s-early head after track change
                // must not become 20 s of zeros — that's the "takes forever" start.
                if (bufferedMs < SyncScheduler.UNDERRUN_FLOOR_MS &&
                    deltaUs < 1_000_000L
                ) {
                    writeSilence(track, bytesPerFrame)
                }
                val holdNow = System.currentTimeMillis()
                if (PlaybackTelemetry.shouldEmit(holdNow, lastSyncTelemetryMs)) {
                    lastSyncTelemetryMs = holdNow
                    SpinLog.i(TAG, PlaybackTelemetry.formatSyncLine(
                        syncHealth(track, bufferedMs, deltaUs, rebufferCount, headPosition, 0, false, consecutiveDrops)
                    ))
                }
                try { Thread.sleep(2) } catch (_: InterruptedException) { break }
                continue
            }

            when (SyncScheduler.decide(bufferedMs = bufferedMs, deltaUs = deltaUs, holding = wasHolding)) {
                SyncAction.WAIT -> {
                    consecutiveDrops = 0
                    try { Thread.sleep(2) } catch (_: InterruptedException) { break }
                }
                SyncAction.DROP -> {
                    // Chunk is genuinely late (past its play time) — drop to hold sync.
                    pollFrame()
                    chunksDropped++
                    consecutiveDrops++
                    if (chunksDropped <= 10 || chunksDropped % 100 == 0L) {
                        SpinLog.w(TAG, "Dropped chunk (late by ${-deltaUs / 1000}ms), " +
                                "total dropped=$chunksDropped, buffered=${bufferedMs}ms")
                    }
                    // Cascade protection: if we are mass-dropping while the
                    // software queue is huge, skip forward to the first still-
                    // playable chunk instead of drip-dropping one per tick.
                    if (consecutiveDrops >= CONSECUTIVE_DROP_SKIP_THRESHOLD &&
                        getBufferLevelMs() > 2_000
                    ) {
                        val skipNow = System.nanoTime() / 1000L
                        val skip = SyncScheduler.primeSkipCount(
                            dueUsInQueueOrder = sequence {
                                for (f in queue) {
                                    yield(toLocalUs(f.timestampUs) - staticDelayUs)
                                }
                            }.asIterable(),
                            nowLocalUs = skipNow,
                        )
                        if (skip > 0) {
                            var n = 0
                            while (n < skip) {
                                pollFrame() ?: break
                                n++
                                chunksDropped++
                            }
                            SpinLog.w(TAG, "Late-cascade skip: discarded $n queued chunks " +
                                    "(consecutiveDrops=$consecutiveDrops queue=${getBufferLevelMs()}ms)")
                            consecutiveDrops = 0
                        }
                    }
                }
                SyncAction.WRITE -> {
                    consecutiveDrops = 0
                    holding = false
                    pollFrame()
                    // Sync v6 §4/§5: micro-correction on real audio only —
                    // drop (−) / insert (+) evenly spaced frames. writeChunk
                    // counts the ADJUSTED frames into framesWritten.
                    val framesInChunk = chunk.data.size / bytesPerFrame
                    val adjust = corrector.framesToAdjust(framesInChunk)
                    writeChunk(track, chunk, bytesPerFrame, adjust)
                }
            }

            // Rich synchronized-playout telemetry (throttled). Grep `SYNC depth=`.
            val nowMs = System.currentTimeMillis()
            if (PlaybackTelemetry.shouldEmit(nowMs, lastSyncTelemetryMs, PlaybackTelemetry.SYNC_INTERVAL_MS)) {
                lastSyncTelemetryMs = nowMs
                val ur = if (android.os.Build.VERSION.SDK_INT >= 24) {
                    try { track.underrunCount } catch (_: Exception) { -1 }
                } else -1
                val health = syncHealth(
                    track, bufferedMs, deltaUs, rebufferCount, headPosition, ur,
                    headStalled = !headEverMoved && headPosition == 0L && written > 0L,
                    consecutiveDrops = consecutiveDrops,
                )
                SpinLog.i(TAG, PlaybackTelemetry.formatSyncLine(health))
                PlaybackTelemetry.appendToFile(healthLogFile, health, nowMs)
            }

            // Periodic health logging keyed on played counter advancement.
            if (chunksPlayed > 0 && chunksPlayed % HEALTH_LOG_INTERVAL == 0L && chunksPlayed != lastHealthLoggedAt) {
                lastHealthLoggedAt = chunksPlayed
                val queueMs = getBufferLevelMs()
                val dropRate = if (chunksPlayed + chunksDropped > 0) {
                    chunksDropped * 100 / (chunksPlayed + chunksDropped)
                } else 0
                SpinLog.i(TAG, "Buffer health: played=$chunksPlayed, dropped=$chunksDropped (${dropRate}%), " +
                        "audioTrack=${bufferedMs}ms, queue=${queueMs}ms")
            }
        }

        SpinLog.d(TAG, "Playback loop ended (played=$chunksPlayed, dropped=$chunksDropped, rebuffers=$rebufferCount)")
    }

    /**
     * Pause+flush the hardware buffer for a grouped-sync re-prime. Does not
     * touch the software queue — Phase 1/2 will A2-skip already-late prefix
     * and shouldHoldPrime on the first still-due chunk.
     */
    private fun flushHardwareForReprime(track: AudioTrack) {
        try {
            track.pause()
            track.flush()
        } catch (e: Exception) {
            SpinLog.w(TAG, "Re-prime pause/flush failed: ${e.message}")
        }
        playbackStarted.set(false)
        framesWritten.set(0)
    }

    /**
     * After play(), ensure [AudioTrack.getPlaybackHeadPosition] advances.
     * Force-fills with silence until the head moves or we time out.
     *
     * @return 0 already moving, N>0 unstuck after N extra silence chunks,
     *         -1 still frozen.
     */
    private fun forceFillUntilHeadMoves(track: AudioTrack, bytesPerFrame: Int): Int {
        if (framesWritten.get() == 0L) return 0
        val head0 = track.playbackHeadPosition.toLong() and 0xFFFFFFFFL
        if (head0 > 0L) return 0

        SpinLog.w(TAG, "AudioTrack head=0 after play() with ${framesWritten.get()} frames written — force-filling past start threshold")
        val deadline = System.currentTimeMillis() + HEAD_STALL_RECOVERY_MS
        var extra = 0
        while (running && System.currentTimeMillis() < deadline) {
            val head = track.playbackHeadPosition.toLong() and 0xFFFFFFFFL
            if (head > 0L) {
                SpinLog.i(TAG, "Head unstuck after force-fill ($extra extra chunks, head=$head)")
                return extra.coerceAtLeast(1)
            }
            // Unstick with silence, not future PCM. Dumping the software
            // queue here is what shoved 21 early chunks into MBR's DAC and
            // then spent 20s silence-padding until the group clock caught up.
            writeSilence(track, bytesPerFrame)
            extra++
            try { Thread.sleep(2) } catch (_: InterruptedException) { break }
        }
        val head = track.playbackHeadPosition.toLong() and 0xFFFFFFFFL
        return if (head > 0L) extra.coerceAtLeast(1) else -1
    }

    /**
     * UR3 start-threshold stall: force-fill silence makes the first real PCM
     * ~1.3 s late, which is still WRITE under MAX_LATE. Discard the stall
     * audio and re-prime from the first still-due chunk.
     */
    private fun recoverStartStall(track: AudioTrack, bytesPerFrame: Int, extra: Int) {
        SpinLog.w(TAG, "Start-stall recovery: flushing $extra silence pads and re-anchoring")
        try {
            track.pause()
            track.flush()
        } catch (e: Exception) {
            SpinLog.w(TAG, "Start-stall flush failed: ${e.message}")
        }
        framesWritten.set(0)
        // Sync v6 §1: this is a prime path — drain an all-stale queue rather
        // than prime late audio (an empty prime starves → corrected re-prime).
        skipQueuedToDue(allowDrain = true)
        var primed = 0
        var firstTs = Long.MIN_VALUE
        while ((framesWritten.get() * 1000L / maxOf(1, sampleRate)) < SyncScheduler.TARGET_DEPTH_MS) {
            val buffered = pollFrame() ?: break
            if (firstTs == Long.MIN_VALUE) firstTs = buffered.timestampUs
            writeChunk(track, buffered, bytesPerFrame)
            primed++
        }
        if (firstTs != Long.MIN_VALUE) {
            val deadline = System.currentTimeMillis() + SyncScheduler.PRIME_MAX_WAIT_MS
            while (running &&
                SyncScheduler.shouldHoldPrime(
                    nowLocalUs = System.nanoTime() / 1000L,
                    firstPrimedLocalUs = toLocalUs(firstTs),
                    staticDelayUs = staticDelayUs,
                ) &&
                System.currentTimeMillis() < deadline
            ) {
                try { Thread.sleep(2) } catch (_: InterruptedException) { break }
            }
        }
        try { track.play() } catch (e: Exception) {
            SpinLog.w(TAG, "Start-stall re-play failed: ${e.message}")
        }
        val extra2 = forceFillUntilHeadMoves(track, bytesPerFrame)
        SpinLog.i(TAG, "Start-stall recovery primed $primed chunks (second fill extra=$extra2)")
        if (extra2 < 0) forceImmediate.set(true)
    }

    /** Drop already-late heads so the next write is on the group clock. */
    private fun skipQueuedToDue(
        cutoffLocalUs: Long = System.nanoTime() / 1000L,
        allowDrain: Boolean = false,
    ): Int {
        val skip = SyncScheduler.primeSkipCount(
            dueUsInQueueOrder = sequence {
                for (f in queue) {
                    yield(toLocalUs(f.timestampUs) - staticDelayUs)
                }
            }.asIterable(),
            nowLocalUs = cutoffLocalUs,
            allowDrain = allowDrain,
        )
        var n = 0
        while (n < skip) {
            pollFrame() ?: break
            n++
            chunksDropped++
        }
        return n
    }

    /** Duration of a queued chunk (µs) at this player's output rate. */
    private fun frameDurUs(f: QueuedFrame, bytesPerFrame: Int): Long =
        if (sampleRate > 0) (f.data.size / bytesPerFrame).toLong() * 1_000_000L / sampleRate else 0L

    /**
     * Sync v6 §3 DAC-aware hard skip: discard whole chunks that finish before
     * [playTimeUs] (the instant the next written sample renders), then
     * frame-align-trim the front of the next chunk that starts before it,
     * advancing that chunk's timestamp by the trimmed frames. May drain the
     * queue (the device then starves and the corrected re-prime re-anchors).
     *
     * @return (whole chunks skipped, µs trimmed from the next chunk).
     */
    private fun executeHardSkip(playTimeUs: Long, bytesPerFrame: Int): Pair<Int, Long> {
        val plan = SyncScheduler.hardSkipPlan(
            dueUsInQueueOrder = sequence {
                for (f in queue) yield(toLocalUs(f.timestampUs) - staticDelayUs)
            }.asIterable(),
            chunkDurUsInQueueOrder = sequence {
                for (f in queue) yield(frameDurUs(f, bytesPerFrame))
            }.asIterable(),
            playTimeUs = playTimeUs,
        )
        var skipped = 0
        while (skipped < plan.wholeChunks) {
            pollFrame() ?: break
            skipped++
            chunksDropped++
        }
        var trimmedUs = 0L
        if (plan.trimUsOfNext > 0) {
            val head = queue.peekFirst()
            if (head != null) {
                val frames = head.data.size / bytesPerFrame
                val trim = corrector.trimFrames(plan.trimUsOfNext)
                    .coerceAtMost((frames - 1).toLong()).toInt()
                if (trim > 0) {
                    // Only the play thread touches the head: swap it for its
                    // remainder, re-dated by exactly the frames removed.
                    pollFrame()
                    val trimmedData = head.data.copyOfRange(trim * bytesPerFrame, head.data.size)
                    val advanceUs = trim.toLong() * 1_000_000L / sampleRate
                    val rest = QueuedFrame(trimmedData, head.timestampUs + advanceUs)
                    queue.offerFirst(rest)
                    queuedBytes.addAndGet(rest.data.size.toLong())
                    trimmedUs = advanceUs
                }
            }
        }
        return skipped to trimmedUs
    }

    /** Snapshot for the Sync v6 SYNC telemetry line (docs/SYNC-V6-SPEC.md §Telemetry). */
    private fun syncHealth(
        track: AudioTrack,
        bufferedMs: Long,
        deltaUs: Long,
        rebuffers: Int,
        head: Long,
        underrunCount: Int,
        headStalled: Boolean,
        consecutiveDrops: Long,
    ) = PlaybackHealth(
        bufferedMs = bufferedMs,
        targetMs = SyncScheduler.TARGET_DEPTH_MS,
        floorMs = SyncScheduler.UNDERRUN_FLOOR_MS,
        deltaMs = deltaUs / 1000L,
        rebuffers = rebuffers,
        dropped = chunksDropped,
        played = chunksPlayed,
        queueMs = getBufferLevelMs(),
        playState = track.playState,
        head = head,
        underrunCount = underrunCount,
        synchronized = isSynchronized.get() && !forceImmediate.get(),
        headStalled = headStalled,
        consecutiveDrops = consecutiveDrops,
        syncErrUs = -deltaUs,
        syncErrFilteredUs = corrector.filteredErrUs,
        corrPpm = corrector.correctionPpm,
        adjFrames = adjFramesTotal,
        hardSkips = hardSkips,
        primeStaleDrops = primeStaleDrops,
        outLatMs = -1,
    )

    /** Keep the DAC rolling on the group clock without pause() or flush(). */
    private fun writeSilence(track: AudioTrack, bytesPerFrame: Int) {
        val bytes = (sampleRate * bytesPerFrame * SILENCE_PAD_MS / 1000).coerceAtLeast(bytesPerFrame)
        val pad = ByteArray(bytes)
        val written = try {
            track.write(pad, 0, pad.size)
        } catch (e: Exception) {
            SpinLog.w(TAG, "AudioTrack silence pad threw: ${e.message}")
            return
        }
        if (written > 0) {
            framesWritten.addAndGet((written / bytesPerFrame).toLong())
        }
    }

    /**
     * Write one real-audio chunk. [adjustFrames] is the Sync v6 micro-correction
     * for this chunk ([SyncCorrector.framesToAdjust]: negative = drop, positive
     * = insert), applied with [SampleAdjust]; framesWritten counts the ADJUSTED
     * frames, so playTime stays exact. Prime / immediate-mode writes pass 0.
     */
    private fun writeChunk(track: AudioTrack, chunk: QueuedFrame, bytesPerFrame: Int, adjustFrames: Int = 0) {
        var pcm = chunk.data
        if (adjustFrames != 0 && pcm.size % bytesPerFrame == 0 && pcm.size / bytesPerFrame > 0) {
            try {
                pcm = SampleAdjust.apply(pcm, bytesPerFrame, adjustFrames)
                adjFramesTotal += adjustFrames
            } catch (e: IllegalArgumentException) {
                SpinLog.w(TAG, "SampleAdjust rejected chunk (${pcm.size}B, d=$adjustFrames): ${e.message}")
                pcm = chunk.data
            }
        }
        // Guard the write: a cross-thread stop()/clear() can release/flush the
        // track while we're blocked here. AudioTrack.write() then throws
        // IllegalStateException — on a bare Thread that means process death.
        val written = try {
            track.write(pcm, 0, pcm.size)
        } catch (e: Exception) {
            SpinLog.w(TAG, "AudioTrack write threw (${e.javaClass.simpleName}): ${e.message}")
            return
        }
        if (written > 0) {
            val framesInChunk = written / bytesPerFrame
            framesWritten.addAndGet(framesInChunk.toLong())
            chunksPlayed++
            // Playback-time PCM tap: feed the visualizer the audio as it hits
            // the speakers, not at decode time (which leads by the AudioTrack
            // occupancy). Best-effort — never let a listener break playback.
            onPcmPlayback?.let { sink ->
                try { sink(pcm) } catch (e: Exception) {
                    SpinLog.w(TAG, "onPcmPlayback listener threw: ${e.message}")
                }
            }
        } else if (written < 0) {
            SpinLog.w(TAG, "AudioTrack write error: $written")
        }
    }

    companion object {
        private const val TAG = "AudioPlayer"

        // Immediate-mode priming: accumulate this many ms before first play().
        private const val PRIME_MS = 300
        // ...but don't wait longer than this for the buffer to reach PRIME_MS.
        private const val PRIME_MAX_WAIT_MS = 400L

        // How long to force-fill after play() while head stays at 0.
        private const val HEAD_STALL_RECOVERY_MS = 1_500L

        // After this many consecutive late drops with a fat queue, skip-to-due.
        private const val CONSECUTIVE_DROP_SKIP_THRESHOLD = 50L

        // Decoded PCM jitter reserve. Grouped sync is WHEN we hand samples to
        // the DAC, not how much we hold. 3 min at 96 kHz stereo 16-bit ≈ 69 MB
        // (largeHeap). MA write-ahead is flow-controlled by buffer_capacity;
        // this cap is the decoded side so a 30 s lead never drop-newest's the
        // timeline prefix.
        private const val MAX_QUEUE_MS = 180_000
        // Digital silence written when the DAC is starving but the head is
        // still early — keeps the playhead on the group clock without pause().
        private const val SILENCE_PAD_MS = 20

        // Buffer health logging interval (chunks played)
        private const val HEALTH_LOG_INTERVAL = 200L
    }
}
