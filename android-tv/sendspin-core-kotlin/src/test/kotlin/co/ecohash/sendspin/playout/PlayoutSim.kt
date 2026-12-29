package co.ecohash.sendspin.playout

import kotlin.math.abs
import kotlin.random.Random

/**
 * Deterministic DAC + software-queue model for the Sync v6 acceptance
 * simulation (docs/SYNC-V6-SPEC.md test 8). TEST SOURCES ONLY.
 *
 * It drives the pure core exactly the way the companion app `SendspinAudioPlayer`
 * loop does (Phase 1 accumulate → Phase 2 prime/skip/hold → Phase 3 steady
 * state), with the v6 changes wired in:
 *  - prime: `primeSkipCount(allowDrain = true)`; an all-stale or short remnant
 *    re-accumulates instead of `play()`, falling back to the old prime after
 *    [SyncScheduler.PRIME_MAX_WAIT_MS] since the underrun;
 *  - Phase 3: raw err → [SyncCorrector.observe] on every tick; [Correction.HARD_SKIP]
 *    → [SyncScheduler.hardSkipPlan] (in place of `shouldCatchUp`, before the
 *    underrun panic); timeline hold gated by [SyncScheduler.isTimelineHold];
 *    `decide()` WRITE → [SyncCorrector.framesToAdjust] on real audio only.
 *
 * Physics: the DAC consumes at `sampleRate × (1 + dacPpm·1e-6)` frames/s while
 * playing, stalls (plays silence, playhead frozen) when empty — AudioTrack
 * underrun behaviour — and pause+flush discards its contents. The player only
 * sees a noisy playhead (uniform ±[noiseUs], seeded), like Android's
 * `playbackHeadPosition` granularity. TRUE audible error is measured from the
 * frame actually rendering at each tick versus its group-timeline instant.
 *
 * Server: chunk k (85 ms at 48 kHz = 4080 frames) is due at `t0 + k·85 ms` and
 * is sent `TARGET_DEPTH_MS + queueDepthUs` ahead, so [queueDepthUs] is the
 * steady software-queue depth (jitter reserve). A [Stall] holds back every chunk
 * scheduled inside it, then releases the backlog in order at one chunk per
 * `burstIntervalUs` (TCP catch-up) — the kitchen trace's "burst of already-late
 * chunks". The clock is perfect and static delay 0: errors come only from the
 * DAC crystal, the network and the player's decisions.
 */
class PlayoutSim(
    val queueDepthUs: Long = 2_000_000,
    val dacPpm: Double = 50.0,
    val noiseUs: Long = 10_000,
    val tickUs: Long = 2_000,
    val stalls: List<Stall> = emptyList(),
    /** v6 prime (allowDrain + re-accumulate). false = pre-v6 never-drain prime. */
    val v6Prime: Boolean = true,
    /** v6 corrector (micro + hard skip). false = pre-v6: no correction at all. */
    val corrector: Boolean = true,
    /**
     * For this long after each `play()` the REPORTED playhead stays at its pre-play value
     * while the DAC really renders (AudioTrack.playbackHeadPosition start-up lag, field
     * 2026-09-25). 0 = an ideal playhead.
     */
    val headReportLagUs: Long = 0,
    /** v6.1 start-up guard ([SyncCorrector.onPlaybackStarted]). false = plain reset() at play(). */
    val startupGuard: Boolean = true,
    seed: Int = 6,
) {
    data class Stall(val startUs: Long, val durUs: Long, val burstIntervalUs: Long = 20_000)

    private class Chunk(var dueUs: Long, var frames: Int)

    /** A run of frames in the DAC: audio mapped linearly onto the timeline, or silence (NaN). */
    private class Seg(val startFrame: Long, val len: Long, val timelineUs: Double, val usPerFrame: Double)

    companion object {
        const val RATE = 48_000
        const val CHUNK_FRAMES = 4_080                    // 85 ms at 48 kHz
        const val CHUNK_US = 85_000L
        const val T0_US = 6_000_000L                      // first chunk's due time
        const val SILENCE_PAD_MS = 20L                    // the companion app SILENCE_PAD_MS
    }

    private val rng = Random(seed)
    private val corr = SyncCorrector(RATE)
    private val target = SyncScheduler.TARGET_DEPTH_MS
    private val floor = SyncScheduler.floorMs(target)
    private val leadUs = target * 1000 + queueDepthUs

    // --- server / network ---
    private var nextK = 0
    private var lastDeliveryUs = Long.MIN_VALUE
    private val queue = ArrayDeque<Chunk>()

    // --- DAC ---
    private var playing = false
    private var written = 0L                  // frames written since last flush
    private var played = 0.0                  // frames consumed since last flush
    private val segs = ArrayDeque<Seg>()

    // --- player state ---
    private enum class Phase { ACCUMULATE, PRIME_HOLD, PLAYING }
    private var phase = Phase.ACCUMULATE
    private var holding = false
    private var firstPrimedDueUs = 0L
    private var holdStartUs = 0L
    private var underrunAtUs = 0L

    // --- observations (public for the test) ---
    var t = 0L; private set
    val trueErr = ArrayList<LongArray>()      // (tUs, trueErrUs) every 10 ms while audio renders
    var staleWrites = 0; private set          // real-audio chunks written already late beyond PRIME_SKIP_TOLERANCE
    var hardSkips = 0; private set
    var primeStaleDrops = 0; private set
    var primeFallbacks = 0; private set
    var rebuffers = 0; private set
    var adjFrames = 0L; private set
    var maxAbsCorrPpm = 0; private set

    private val burstGapUs = stalls.maxOfOrNull { it.burstIntervalUs } ?: 0L

    private fun deliveryUs(k: Int): Long {
        var d = T0_US + k * CHUNK_US - leadUs
        for (s in stalls) {
            if (d >= s.startUs && d < s.startUs + s.durUs) d = s.startUs + s.durUs
        }
        // In-order delivery at most one chunk per burst interval: a released backlog
        // drains at that rate; normal 85 ms cadence is never throttled by it.
        if (lastDeliveryUs != Long.MIN_VALUE) d = maxOf(d, lastDeliveryUs + burstGapUs)
        return d
    }

    private fun deliver() {
        while (true) {
            val d = deliveryUs(nextK)
            if (d > t) return
            queue.addLast(Chunk(T0_US + nextK * CHUNK_US, CHUNK_FRAMES))
            lastDeliveryUs = d
            nextK++
        }
    }

    private fun framesToUs(frames: Long): Long = frames * 1_000_000L / RATE
    private fun queueUs(): Long = queue.sumOf { framesToUs(it.frames.toLong()) }

    /** Player's view of DAC occupancy (frames), with playhead-granularity noise. */
    private var noiseThisTick = 0L
    private var playStartUs = Long.MIN_VALUE
    private var playedAtStart = 0.0
    private fun bufferedFramesSeen(): Long {
        val reported = if (playing && t - playStartUs < headReportLagUs) playedAtStart else played
        return (written - reported.toLong()) + noiseThisTick * RATE / 1_000_000L
    }

    private fun writeAudio(c: Chunk, adjust: Int) {
        val len = (c.frames + adjust).toLong()
        segs.addLast(Seg(written, len, c.dueUs.toDouble(), framesToUs(c.frames.toLong()).toDouble() / len))
        written += len
        adjFrames += adjust
        // "Stale" = handed to the DAC already late beyond the prime tolerance, measured
        // at the instant its first sample will actually render.
        val renderUs = if (playing) t + framesToUs(written - len - played.toLong()) else t
        if (renderUs - c.dueUs > SyncScheduler.PRIME_SKIP_TOLERANCE_US) staleWrites++
    }

    private fun writeSilence(frames: Long) {
        segs.addLast(Seg(written, frames, Double.NaN, 0.0))
        written += frames
    }

    private fun flush() {
        playing = false
        written = 0; played = 0.0
        segs.clear()
    }

    private fun resetCorrection() { if (corrector) corr.reset() }

    fun run(untilUs: Long) {
        val perUs = RATE * (1 + dacPpm * 1e-6) / 1_000_000.0
        while (t < untilUs) {
            t += tickUs
            // DAC physics for the elapsed tick.
            if (playing) played = minOf(written.toDouble(), played + perUs * tickUs)
            while (segs.isNotEmpty() && segs.first().startFrame + segs.first().len <= played.toLong()) segs.removeFirst()
            if (playing && t % 10_000 == 0L) sampleTrueError()

            deliver()
            noiseThisTick = if (noiseUs > 0) rng.nextLong(-noiseUs, noiseUs + 1) else 0L
            step()
        }
    }

    private fun sampleTrueError() {
        val s = segs.firstOrNull() ?: return
        if (s.timelineUs.isNaN() || played.toLong() < s.startFrame || played >= written.toDouble()) return
        val timeline = s.timelineUs + (played - s.startFrame) * s.usPerFrame
        trueErr.add(longArrayOf(t, (t - timeline).toLong()))
    }

    private fun step() {
        when (phase) {
            Phase.ACCUMULATE -> accumulate()
            Phase.PRIME_HOLD -> primeHold()
            Phase.PLAYING -> steady()
        }
    }

    private fun accumulate() {
        if (queueUs() < target * 1000) return
        val fallback = t - underrunAtUs > SyncScheduler.PRIME_MAX_WAIT_MS * 1000
        val allowDrain = v6Prime && !fallback
        if (v6Prime && fallback) primeFallbacks++
        val skip = SyncScheduler.primeSkipCount(queue.map { it.dueUs }, t, allowDrain = allowDrain)
        val drainedAll = skip == queue.size
        repeat(skip) { queue.removeFirst() }
        if (allowDrain && (drainedAll || queueUs() < target * 1000)) {
            if (drainedAll) primeStaleDrops++
            return                                   // back to Phase-1 accumulation, no play()
        }
        firstPrimedDueUs = queue.first().dueUs
        while (framesToUs(written) < target * 1000) {
            val c = queue.removeFirstOrNull() ?: break
            writeAudio(c, 0)
        }
        holdStartUs = t
        phase = Phase.PRIME_HOLD
    }

    private fun primeHold() {
        if (SyncScheduler.shouldHoldPrime(t, firstPrimedDueUs, 0) &&
            t - holdStartUs < SyncScheduler.PRIME_MAX_WAIT_MS * 1000
        ) return
        playing = true
        playStartUs = t
        playedAtStart = played
        phase = Phase.PLAYING
        holding = false
        if (corrector) { if (startupGuard) corr.onPlaybackStarted(t) else corr.reset() }
    }

    private fun steady() {
        while (true) {
            val head = queue.firstOrNull() ?: return
            val bufferedFrames = bufferedFramesSeen()
            val bufferedMs = bufferedFrames * 1000 / RATE
            val playTimeUs = t + bufferedFrames * 1_000_000L / RATE
            val deltaUs = SyncScheduler.playoutDeltaUs(head.dueUs, playTimeUs, 0)

            if (corrector) {
                corr.observe(t, -deltaUs)
                maxAbsCorrPpm = maxOf(maxAbsCorrPpm, abs(corr.correctionPpm))
                if (corr.plan() == Correction.HARD_SKIP) {
                    val plan = SyncScheduler.hardSkipPlan(
                        queue.asSequence().map { it.dueUs }.asIterable(),
                        queue.asSequence().map { framesToUs(it.frames.toLong()) }.asIterable(),
                        playTimeUs,
                    )
                    repeat(plan.wholeChunks) { queue.removeFirst() }
                    val next = queue.firstOrNull()
                    if (next != null && plan.trimUsOfNext > 0) {
                        val trim = corr.trimFrames(plan.trimUsOfNext).toInt().coerceAtMost(next.frames - 1)
                        next.frames -= trim
                        next.dueUs += framesToUs(trim.toLong())
                    }
                    corr.reset()
                    hardSkips++
                    holding = false
                    continue
                }
            }

            // Underrun panic: head due and DAC under the floor → pause + flush + re-prime.
            if (bufferedMs < floor && deltaUs <= 0) {
                rebuffers++
                flush()
                phase = Phase.ACCUMULATE
                holding = false
                underrunAtUs = t
                resetCorrection()
                return
            }

            val wasHolding = holding
            if (SyncScheduler.isTimelineHold(deltaUs, wasHolding)) {
                holding = true
                if (bufferedMs < floor && deltaUs < 1_000_000L) writeSilence(RATE * SILENCE_PAD_MS / 1000)
                return
            }

            when (SyncScheduler.decide(bufferedMs, deltaUs, target, holding = wasHolding)) {
                SyncAction.WAIT -> return
                SyncAction.DROP -> { queue.removeFirst() }
                SyncAction.WRITE -> {
                    queue.removeFirst()
                    val adj = if (corrector) corr.framesToAdjust(head.frames) else 0
                    writeAudio(head, adj)
                    holding = false
                }
            }
        }
    }

    // ---- measurements ----

    fun maxAbsTrueErrUs(fromUs: Long, toUs: Long = Long.MAX_VALUE): Long =
        trueErr.filter { it[0] in fromUs..toUs }.maxOfOrNull { abs(it[1]) } ?: -1

    fun meanTrueErrUs(fromUs: Long, toUs: Long): Long {
        val xs = trueErr.filter { it[0] in fromUs..toUs }
        return if (xs.isEmpty()) Long.MIN_VALUE else xs.sumOf { it[1] } / xs.size
    }

    /** Last instant at/after [fromUs] where |true err| ≥ [boundUs]; [fromUs] if none. */
    fun lastViolationUs(fromUs: Long, boundUs: Long): Long =
        trueErr.lastOrNull { it[0] >= fromUs && abs(it[1]) >= boundUs }?.get(0) ?: fromUs

    /** Longest continuous run (µs) of true err above [boundUs] late; a rendering gap ends a run. */
    fun longestParkUs(boundUs: Long): Long {
        var best = 0L
        var start = -1L
        var prevT = Long.MIN_VALUE
        for (sample in trueErr) {
            val ts = sample[0]
            if (sample[1] > boundUs) {
                if (start < 0 || ts - prevT > 20_000) start = ts
                best = maxOf(best, ts - start)
            } else start = -1
            prevT = ts
        }
        return best
    }
}
