package co.ecohash.sendspin.playout

/** Per-tick scheduling decision for a synchronized-playout loop. */
enum class SyncAction { WRITE, WAIT, DROP }

/**
 * Result of [SyncScheduler.hardSkipPlan]: poll-and-discard [wholeChunks] from
 * the queue head, then trim [trimUsOfNext] µs from the front of the next chunk
 * (frame-aligned by the caller: `frames = trimUs × sampleRate / 1e6`, advancing
 * that chunk's timestamp by the same frames). `(0, 0)` = nothing is late.
 */
data class SkipPlan(val wholeChunks: Int, val trimUsOfNext: Long)

/**
 * Pure synchronized-playout scheduling model shared by both Kotlin clients
 * (Wave 5 — the "96 kHz grouped underrun / static prime-time offset" fix).
 *
 * Lineage: SpinViz android-tv `AudioPlayer.decideSyncAction` (where the bug was
 * first diagnosed and fixed) → extracted here so the companion app's
 * `SendspinAudioPlayer` runs the SAME model instead of a fork
 * (`docs/SENDSPIN_SYNC_DIAGNOSIS_2026-08-03.md` in the companion app repo).
 *
 * ## The two bugs this model removes
 *
 * **RC2 — the sawtooth.** The old scheduler wrote a chunk only when its play
 * time was within `MAX_EARLY_US` (50 ms) of now, while the underrun detector
 * panicked below `UNDERRUN_THRESHOLD_MS` (50 ms). Those numbers were EQUAL, so
 * the scheduler could never build the hardware buffer past the same line the
 * panic fired under — any WiFi/decode jitter dipped under it and rebuffered
 * forever (depth sawtoothing to ~0 with `dropped=0`, because chunks were held
 * as "too early", never late). The fix: the WRITE window is governed by the
 * MAINTAINED depth ([TARGET_DEPTH_MS]) AND capped by the early-head slack
 * ([MAX_EARLY_US]) — the MINIMUM of the two — so a head further ahead than the
 * slack is never written at any depth, while the panic threshold stays a
 * fraction of the depth ([UNDERRUN_FLOOR_MS]). The two can no longer collide,
 * and the slack can no longer be traded away to refill.
 *
 * **RC1 — the timestamp-blind prime.** Phase 2 used to drain whatever happened
 * to be queued and play immediately, so the primed depth was just the device's
 * WiFi arrival phase — and that became its standing playout offset for the rest
 * of the stream (measured: 763 ms between two identically-configured tablets,
 * static to ±2 ms over 8 minutes, re-rolled at every stream start / underrun
 * re-prime). The fix has two halves, both applied by the caller:
 *  1. prime to a FIXED depth ([TARGET_DEPTH_MS]) rather than "whatever arrived";
 *  2. hold the primed-but-paused buffer until the first primed sample is
 *     actually due on the server timeline ([shouldHoldPrime], bounded by
 *     [PRIME_MAX_WAIT_MS]).
 *
 * **RC3 — the at-floor early write.** The early-head WAIT used to be skipped
 * whenever the buffer sat at or below the floor (`deltaUs > maxEarlyUs &&
 * bufferedMs > floorMs`), so the one state that had just drained wrote
 * timestamp-blind early chunks — and that write became the device's standing
 * offset for the whole group session, re-rolled at every underrun. the companion app
 * office measured `sync_err_us=+1_295_747` against ±60 ms for kitchen and
 * living_room. [decide] now holds an early head at ANY depth, and
 * [isTimelineHold] carries the hysteresis that keeps the hold from chattering
 * on the boundary.
 *
 * Everything here is pure: no `android.*`, no clocks, no I/O. The caller owns
 * the AudioTrack, the threading, and the telemetry.
 */
object SyncScheduler {

    /**
     * Maintained hardware-buffer depth in synchronized mode (ms). The scheduler
     * fills to this depth and holds it; the rest of the negotiated lead budget
     * stays in the software queue as jitter reserve. On the order of the
     * negotiated `min_buffer_ms=500` / `required_lead_time_ms=1000` budget.
     */
    const val TARGET_DEPTH_MS = 500L

    /**
     * Rebuffer-panic threshold (ms) — ~0.3× the maintained depth, far enough
     * below it that ordinary drain-and-refill never trips it. Only genuine
     * producer starvation (empty queue) drains this far.
     */
    const val UNDERRUN_FLOOR_MS = 150L

    /**
     * How far ahead of the hardware playhead a chunk may be and still be WRITEen
     * into the DAC (µs). This is the *hardware fill slack*, not the server
     * send-ahead. Lead (required_lead_time_ms ≈ 1000) belongs in the software
     * queue; writing it into AudioTrack makes the speakers play that far early
     * and the offset sticks for the rest of the stream.
     *
     * 2026-09-10 BRAVIAs on vc314: kitchen `sync_err_ms≈-2985`, MBR `≈-2397`
     * with `MAX_EARLY_US=3s`. vc320 with 800 ms still parked kitchen ~800 ms
     * early (the slack *is* the standing offset). 250 ms is enough jitter to
     * fill a 500 ms target without locking rooms a beat apart.
     *
     * the companion app 2026-09-21: the same defect, measured cross-device — office sat
     * at `sync_err_us=+1.3 s` against kitchen/living_room at ±60 ms, with
     * office's 1500 ms AudioTrack absorbing 2× the early writes.
     *
     * While a hold is active `decide()` uses the stricter [HOLD_RELEASE_US].
     *
     * Sync v6 (2026-09-24): 250 ms → 120 ms. The slack is a *standing-offset
     * budget*, not jitter reserve — whatever early audio it admits into the DAC
     * plays early, and 250 ms of admissible earliness dwarfs the 5 ms
     * [DEADBAND_ENTER_US] the continuous corrector now holds. 120 ms mirrors
     * [HARD_LATE_US] so the early and late envelopes are symmetric: inside
     * ±120 ms the [SyncCorrector] micro-rate owns the error, outside it a
     * discrete action (hold early / hard skip late) does. Jitter reserve is the
     * software queue's job (docs/SYNC-V6-SPEC.md "Buffer depth").
     */
    const val MAX_EARLY_US = 120_000L

    /**
     * Leave a timeline hold once the head is this close (hysteresis vs MAX_EARLY).
     *
     * Sync v6: 80 ms → 30 ms. The release edge IS the residual error a hold
     * leaves behind; an 80 ms release left a hold-exited device parked 80 ms
     * early for the corrector to grind down at [MAX_CORRECTION_PPM] (40 s).
     * 30 ms is the same figure as [PRIME_SKIP_TOLERANCE_US], the other
     * start-of-audio residual, so both entry paths hand the corrector the same
     * worst case (15 s at the rate cap).
     */
    const val HOLD_RELEASE_US = 30_000L

    /**
     * Late window (µs, negative). A chunk past its play time by more than this
     * is dropped to hold group sync rather than played stale. Lossless codecs
     * (FLAC 96 kHz decode ≈ 200 ms) plus WiFi jitter mean chunks arriving
     * modestly "late" are still useful, hence −1500 ms rather than −50 ms.
     */
    const val MAX_LATE_US = -1_500_000L

    /**
     * Upper bound (ms) on the prime-alignment hold. Must exceed the standing
     * early offset we are willing to wait out (server lead + a re-prime).
     * 2.5 s was shorter than the 3 s early window, so the hold expired and
     * play() locked in a ~0.5–3 s standing offset. 8 s covers a 3 s lead with
     * margin; a cold clock still cannot stall forever.
     */
    const val PRIME_MAX_WAIT_MS = 8_000L

    /**
     * Prime skip tolerance (µs). At prime time a chunk that is late by LESS than
     * this is played as-is: starting immediately costs an offset equal to its
     * lateness, whereas skipping it costs a whole chunk of silence (~85 ms at
     * 96 kHz) to buy back only that same lateness. Skip only when the trade is
     * worth it.
     */
    const val PRIME_SKIP_TOLERANCE_US = 30_000L

    /**
     * Lateness past which a device should STOP INTEGRATING and skip its queue
     * forward to the group timeline (µs, negative).
     *
     * [MAX_LATE_US] (−1.5 s) is deliberately generous — modest lateness is still
     * worth playing — but that generosity is exactly the defect: a device parked
     * 1.3–1.4 s late sits *inside* the late window, so [decide] keeps returning
     * WRITE and the offset never corrects. Playback error becomes a free
     * integrator. Measured on the 2026-09-18 UR3 stall (1426 ms late, still
     * WRITE) and on the companion app office (`sync_err_us=+1295747`).
     *
     * Catch-up fires between this and [MAX_LATE_US]: −1.5 s…−0.8 s is "skip to
     * due"; past −1.5 s the ordinary DROP already applies.
     *
     * Deprecated by Sync v6 (D2 — the dead zone): nothing corrected a standing
     * error inside (−800 ms, +250 ms), and kitchen parked at +510 ms for the
     * rest of the stream on 2026-09-24. [SyncCorrector] + [hardSkipPlan] now
     * own every lateness past [HARD_LATE_US].
     */
    @Deprecated("Sync v6: lateness is corrected by SyncCorrector + hardSkipPlan at HARD_LATE_US")
    const val MAX_LATE_WRITE_US = -800_000L

    /**
     * Minimum software-queue depth (ms) before catch-up may skip. Skipping a
     * thin queue would starve the DAC and re-roll the very offset catch-up
     * exists to remove; with a fat queue the skipped prefix is pure slack.
     *
     * Deprecated by Sync v6: a queue-depth gate on a *timing* correction is the
     * exact coupling the v6 requirement forbids (buffer depth must never set the
     * playout instant). [hardSkipPlan] may drain the queue; the corrected
     * [primeSkipCount] re-prime then re-anchors by construction.
     */
    @Deprecated("Sync v6: no timing decision may read queue depth; see hardSkipPlan")
    const val CATCHUP_MIN_QUEUE_MS = 1_000L

    // ---- Sync v6: continuous correction (docs/SYNC-V6-SPEC.md) ----

    /**
     * Engage micro-correction once |filtered err| exceeds this (µs).
     *
     * Amended 15 → 5 ms (spec 2026-09-24): the reference players engage at
     * 0.1–2 ms, and a 15 ms band let an in-band device sit 15 ms off its
     * neighbour indefinitely — audible as flam on transients between open-plan
     * rooms (kitchen ↔ living_room). 5 ms sits ~5σ above the 1 s median of
     * Android's ±10 ms `playbackHeadPosition` quantisation (σ_median ≈ 1 ms at
     * ~50 samples), so noise alone does not engage the resampler. Paired with
     * [DEADBAND_EXIT_US] for hysteresis.
     */
    const val DEADBAND_ENTER_US = 5_000L

    /**
     * Once engaged, keep micro-correcting until |filtered err| is under this
     * (µs). Hysteresis against the [DEADBAND_ENTER_US] edge: a single threshold
     * would toggle the resampler on and off every tick of a slow drift —
     * living_room drifted −37 ms in 80 min (≈8 ppm), which sits on any single
     * edge for minutes. Amended 5 → 2 ms with the enter edge.
     */
    const val DEADBAND_EXIT_US = 2_000L

    /**
     * Filtered lateness past which micro-correction is too slow and the device
     * takes one DAC-aware hard skip ([hardSkipPlan] against `playTime`, not
     * `now`) (µs). At [MAX_CORRECTION_PPM] 120 ms would take 60 s to grind
     * down; kitchen's +510 ms park would take over 4 min. The pre-v6 catch-up
     * targeted `now`, so it could never remove lateness already in the DAC —
     * this skip does, within one DAC depth. Mirrors [MAX_EARLY_US].
     */
    const val HARD_LATE_US = 120_000L

    /**
     * Micro-correction rate cap (ppm): at most 2 ms of audio added/removed per
     * second of audio. 2000 ppm is ~40× the worst crystal error on the fleet
     * (living_room's −37 ms / 80 min is ≈8 ppm; consumer DACs sit inside
     * ±50 ppm), so drift is always outrun, while a 0.2 % frame drop/dup spread
     * evenly by [SampleAdjust] stays inaudible on music.
     */
    const val MAX_CORRECTION_PPM = 2_000L

    /**
     * Proportional-gain horizon (s): `ppm = |err µs| / CORRECTION_HORIZON_S`,
     * i.e. the rate that would remove the whole error in 10 s. 10 s keeps the
     * loop an order of magnitude slower than the error filter's 1 s window
     * ([ERR_FILTER_WINDOW_US]) so the filter's lag cannot make it overshoot.
     */
    const val CORRECTION_HORIZON_S = 10L

    /**
     * Median window of [SyncErrorFilter] (µs). Raw `sync_err_us` carries clock-
     * filter steps and `playbackHeadPosition` quantisation; a 1 s median
     * rejects those without hiding a real rebuffer-sized step for more than
     * half a window.
     */
    const val ERR_FILTER_WINDOW_US = 1_000_000L

    /** [SyncErrorFilter] is not ready below this many samples… */
    const val ERR_FILTER_MIN_SAMPLES = 8

    /**
     * …or while its samples span less than this (µs). Both conditions guard the
     * first moments after a reset (flush / underrun / re-prime / hard skip),
     * when the raw error is dominated by the start transient; acting on it is
     * how one correction triggers the next.
     */
    const val ERR_FILTER_MIN_SPAN_US = 300_000L

    /** Ring capacity of [SyncErrorFilter]. */
    const val ERR_FILTER_MAX_SAMPLES = 64

    /**
     * [SyncErrorFilter.observe] ignores a sample arriving less than this after
     * the last ACCEPTED one (µs). The Phase-3 loop ticks every 2–5 ms
     * (`delay(2)` on WAIT); undecimated, [ERR_FILTER_MAX_SAMPLES] samples span
     * only 128–320 ms, under [ERR_FILTER_MIN_SPAN_US], so the filter would
     * never be ready and the corrector would never act. 20 ms → ≤50 samples
     * per window, inside the ring.
     */
    const val ERR_FILTER_MIN_INTERVAL_US = 20_000L

    /**
     * After every `play()` (initial prime and every re-prime) the corrector ignores
     * error samples for this long (µs), so neither the filter nor a HARD_SKIP ever
     * acts on the DAC's start-up transient.
     *
     * Field 2026-09-25 (the companion app 0.1.636, two tablets, first v6 start): the
     * reported AudioTrack playhead sits at 0 for ~100 ms after `play()` while the
     * DAC is already rendering, so the first readings looked +80–96 ms late; the
     * filter (ready after only [ERR_FILTER_MIN_SPAN_US]) fired a HARD_SKIP on that
     * phantom and overshot living_room to −78 ms EARLY, which MICRO then took ~40 s
     * to walk back. The Sendspin Python reference client skips correction for its
     * first 750 ms for the same reason (sendspin 7.5.0 audio.py:138); 1 s leaves margin.
     */
    const val STARTUP_GUARD_US = 1_000_000L

    /** Never maintain a depth thinner than this, whatever the buffer sizing. */
    const val MIN_TARGET_DEPTH_MS = 100L

    /** Never panic above this, whatever the maintained depth. */
    const val MIN_FLOOR_MS = 50L

    /**
     * Maintained depth for a track whose hardware buffer holds
     * [audioTrackBufferMs] of audio: [TARGET_DEPTH_MS] where it fits, scaled
     * down to ~2/3 of capacity on a small buffer (a target the buffer cannot
     * physically hold would make every tick WRITE and hand pacing back to
     * blocking writes), and never below [MIN_TARGET_DEPTH_MS].
     */
    fun targetDepthMs(audioTrackBufferMs: Long, ceilingMs: Long = TARGET_DEPTH_MS): Long {
        val fitted = minOf(ceilingMs, audioTrackBufferMs * 2 / 3)
        return maxOf(MIN_TARGET_DEPTH_MS, fitted)
    }

    /** Panic threshold for a given maintained depth (~0.3×, floored at [MIN_FLOOR_MS]). */
    fun floorMs(targetDepthMs: Long): Long =
        maxOf(MIN_FLOOR_MS, targetDepthMs * 3 / 10)

    /**
     * How far in the future a chunk is due, relative to when the currently
     * buffered audio will have finished playing (I-6 static-delay applied).
     *
     * `static_delay_ms` is the client's known EXTRA downstream output latency,
     * so the chunk must be handed to the local pipeline that much EARLIER for
     * the audible result to stay group-aligned:
     *
     *     playoutTargetUs = serverTimestampInLocalUs − staticDelayUs
     *
     * @return >0 the chunk is early (plays in the future), <0 it is late.
     */
    fun playoutDeltaUs(localTimestampUs: Long, playTimeUs: Long, staticDelayUs: Long): Long =
        (localTimestampUs - staticDelayUs) - playTimeUs

    /**
     * Signed playout error (µs) for telemetry: how much LATER than the group
     * timeline this device will actually render the chunk. Positive = this
     * device is behind the timeline (plays late), negative = ahead.
     *
     * Two devices in one group differ by exactly the audible offset, which is
     * what turns "one of the tablets sounds late" into a Grafana panel — the
     * diagnosis's fix D. It is the negation of [playoutDeltaUs] by definition;
     * named separately because the sign convention is the whole point.
     */
    fun syncErrorUs(localTimestampUs: Long, playTimeUs: Long, staticDelayUs: Long): Long =
        -playoutDeltaUs(localTimestampUs, playTimeUs, staticDelayUs)

    /**
     * Prime alignment (RC1's second half): should the primed-but-paused buffer
     * keep waiting before `play()`?
     *
     * True while the first primed sample is not yet due on the local clock. The
     * caller re-evaluates each iteration with a freshly converted
     * `firstPrimedLocalUs` (lazy server→local conversion), so a clock re-lock
     * during the hold takes effect immediately, and bounds the wait with
     * [PRIME_MAX_WAIT_MS].
     */
    fun shouldHoldPrime(nowLocalUs: Long, firstPrimedLocalUs: Long, staticDelayUs: Long): Boolean =
        nowLocalUs < firstPrimedLocalUs - staticDelayUs

    /**
     * Prime alignment, the other half (A2 — "skip-to-due"): how many leading
     * chunks to DISCARD before priming, so the anchor chunk is one that has not
     * already gone past.
     *
     * [shouldHoldPrime] can only ever *delay* a start. When the queue head is
     * already past due — which the 2026-08-03 fleet measurement found to be the
     * case at every cold start (`held=0ms`) — a hold is a no-op and playout
     * begins at whatever moment this device's Phase-1 accumulation happened to
     * finish. Two devices then start milliseconds-to-hundreds-of-milliseconds
     * apart and that difference IS the audible offset (measured: a 237 ms
     * difference in `play()` times produced a 213 ms offset). Dropping the
     * already-due prefix lets the start be anchored from either side.
     *
     * Two guards make this safe:
     *  - **Tolerance.** Chunks late by less than [toleranceUs] are kept: playing
     *    one costs its lateness, skipping it costs a whole chunk of silence.
     *  - **Never skip everything** (mid-stream, `allowDrain = false`). If NO
     *    chunk in the queue is still playable (all are late beyond tolerance),
     *    return 0 and let the caller start late exactly as before.
     *
     * Sync v6 (D1 — the stale prime): at PRIME the never-drain guard is the
     * defect. After a WiFi stall the backlog arrives as a burst of
     * already-late chunks; returning 0 wrote ~500 ms of late audio into the
     * DAC and [shouldHoldPrime] was a no-op. Kitchen 2026-09-24 10:00:59:
     * `primed 6 chunks to 512ms (skipped=0, held=0ms)` → `sync_err_us` parked
     * at +510 ms for the rest of the stream. The prime path MUST pass
     * `allowDrain = true`: an all-stale queue then returns the full count, and
     * the caller drops it and re-accumulates instead of calling `play()`
     * (bounded by [PRIME_MAX_WAIT_MS]; docs/SYNC-V6-SPEC.md §1).
     *
     * @param dueUsInQueueOrder each queued chunk's playout target in local µs
     *        (server timestamp already converted and static-delay applied),
     *        head first. Consumed lazily — pass a sequence, not a materialized
     *        copy of a 10-second queue.
     * @param allowDrain true at prime: an all-stale queue returns its full
     *        count. false (default) keeps the mid-stream never-drain guarantee.
     * @return number of chunks to poll-and-discard from the head.
     */
    fun primeSkipCount(
        dueUsInQueueOrder: Iterable<Long>,
        nowLocalUs: Long,
        toleranceUs: Long = PRIME_SKIP_TOLERANCE_US,
        allowDrain: Boolean = false,
    ): Int {
        val cutoff = nowLocalUs - toleranceUs
        var late = 0
        for (dueUs in dueUsInQueueOrder) {
            if (dueUs >= cutoff) return late   // found the anchor — skip what precedes it
            late++
        }
        // Nothing playable. Mid-stream: don't drain the queue. Prime: drain it —
        // priming stale audio is the +510 ms park.
        return if (allowDrain) late else 0
    }

    /**
     * DAC-aware hard skip (Sync v6 §3): how much of the queue head to discard so
     * the next WRITTEN sample lands on the group timeline.
     *
     * The target is `playTimeUs` (`now + DAC-buffered`), the instant the next
     * written sample will actually render — NOT `now`. The pre-v6 catch-up
     * skipped to `now`, which leaves every chunk due in (now, playTime] in the
     * queue, so the lateness already sitting in the DAC survived the skip: the
     * `Sync catch-up: discarded 7 already-due chunk(s)` → still +510 ms trace.
     *
     * Whole chunks are skipped while `due + dur <= playTimeUs`; then if the next
     * chunk starts before `playTimeUs`, its front is trimmed by `playTimeUs −
     * due`. May drain the whole queue — the device then starves and the
     * corrected ([primeSkipCount] `allowDrain = true`) re-prime re-anchors it,
     * which is correct by construction. Queue depth is deliberately not an
     * input (the v6 requirement: depth never sets the playout instant).
     *
     * @param dueUsInQueueOrder each chunk's playout target (local µs, static
     *        delay applied — same values as for [primeSkipCount]), head first.
     * @param chunkDurUsInQueueOrder each chunk's duration (µs), same order.
     *        Both are consumed lazily, in lockstep, up to the first chunk kept.
     * @param playTimeUs `now + DAC-buffered` (µs, local).
     */
    fun hardSkipPlan(
        dueUsInQueueOrder: Iterable<Long>,
        chunkDurUsInQueueOrder: Iterable<Long>,
        playTimeUs: Long,
    ): SkipPlan {
        val dues = dueUsInQueueOrder.iterator()
        val durs = chunkDurUsInQueueOrder.iterator()
        var whole = 0
        while (dues.hasNext() && durs.hasNext()) {
            val due = dues.next()
            val dur = durs.next()
            if (due + dur <= playTimeUs) {
                whole++
                continue
            }
            return SkipPlan(whole, if (due < playTimeUs) playTimeUs - due else 0L)
        }
        return SkipPlan(whole, 0L)   // whole queue is behind playTime: drain it
    }

    /**
     * Timeline-hold predicate with hysteresis (RC: "pause/resume looping on the
     * MAX_EARLY edge"). Entry is at [MAX_EARLY_US]; release only once the head
     * closes to [HOLD_RELEASE_US], which is strictly tighter. Re-admitting at the
     * entry boundary chatters the DAC — the head oscillates either side of one
     * threshold and the playhead never settles.
     *
     * Callers MUST gate on this BEFORE [decide]: while [holding] is true the head
     * may sit inside the write slack (e.g. 200 µs < 250 µs) and [decide] would
     * say WRITE. Hysteresis means the release bar is the stricter one.
     */
    fun isTimelineHold(deltaUs: Long, holding: Boolean): Boolean =
        if (holding) deltaUs > HOLD_RELEASE_US else deltaUs > MAX_EARLY_US

    /**
     * Should the player skip already-late chunks to rejoin the group timeline?
     *
     * True when the head is past [MAX_LATE_WRITE_US] (too late to just play) and
     * the software queue is deep enough ([CATCHUP_MIN_QUEUE_MS]) that discarding
     * the late prefix costs nothing audible.
     *
     * The threshold is [MAX_LATE_WRITE_US] (−800 ms), NOT [MAX_EARLY_US]
     * (−250 ms). The decision path no longer has the at-floor WRITE escape that
     * SpinViz's original catch-up relied on, so using the early window here would
     * make a merely-250 ms-late head skip and hold forever — a livelock between
     * catch-up and hold. −800 ms keeps the two windows disjoint and non-oscillating.
     *
     * Deprecated by Sync v6: it could not see lateness inside (−800 ms, +250 ms)
     * and skipped to `now` rather than `playTime`. Use [SyncCorrector.plan] →
     * [Correction.HARD_SKIP] → [hardSkipPlan] at the same call site.
     */
    @Deprecated("Sync v6: use SyncCorrector.plan() == Correction.HARD_SKIP with hardSkipPlan")
    @Suppress("DEPRECATION")
    fun shouldCatchUp(deltaUs: Long, queuedMs: Long): Boolean =
        deltaUs < MAX_LATE_WRITE_US && queuedMs > CATCHUP_MIN_QUEUE_MS

    /**
     * The per-tick decision: given the current hardware-buffer depth and how far
     * the head chunk's scheduled play time is from the buffered end, WRITE it
     * (fill toward the maintained depth), WAIT (already at the maintained depth,
     * or an early head held for the group timeline), or DROP it (genuinely past
     * — dropped to keep group sync).
     *
     * The invariant that kills the sawtooth: the WRITE window is governed by
     * [targetDepthMs], NOT by a tight early window equal to the panic threshold.
     * A chunk is written whenever the buffer is below the maintained depth, so
     * drain is refilled long before it can reach [floorMs].
     *
     * The early-head WAIT is deliberately depth-blind — it takes no `floorMs`
     * escape. The old `deltaUs > maxEarlyUs && bufferedMs > floorMs` let a
     * drained device write timestamp-blind early chunks, and that write WAS the
     * standing grouped-play offset: once the chunk is in the DAC nothing
     * downstream has a reason to re-time it (RC3 in the class KDoc). At the
     * floor too, an early head means pause-and-hold, not flush.
     *
     * `holding` carries the caller's timeline-hold hysteresis ([isTimelineHold])
     * into the decision. While it is true the early-head bar is the stricter
     * [holdReleaseUs] (default [HOLD_RELEASE_US]) instead of [maxEarlyUs], so a
     * head that entered the hold at [MAX_EARLY_US] is still held while it sits
     * inside the fill slack, and the hold releases only once the head has
     * genuinely closed. Re-admitting at the entry edge chatters the DAC.
     *
     * @param bufferedMs    current hardware-buffer depth (ms).
     * @param deltaUs       [playoutDeltaUs] for the head chunk (µs).
     * @param targetDepthMs maintained depth to fill toward (ms).
     * @param maxEarlyUs    early-head bar while NOT holding (µs).
     * @param maxLateUs     past-due drop threshold (µs, negative).
     * @param holding       true while the caller is in a timeline hold.
     * @param holdReleaseUs early-head bar while holding (µs) — the release edge.
     */
    fun decide(
        bufferedMs: Long,
        deltaUs: Long,
        targetDepthMs: Long = TARGET_DEPTH_MS,
        maxEarlyUs: Long = MAX_EARLY_US,
        maxLateUs: Long = MAX_LATE_US,
        holding: Boolean = false,
        holdReleaseUs: Long = HOLD_RELEASE_US,
    ): SyncAction {
        // Genuinely late — drop rather than play stale audio behind the group.
        if (deltaUs < maxLateUs) return SyncAction.DROP
        // Already at/above the maintained depth — don't overfill. This cap is
        // also what bounds how early primed/steady audio can play.
        if (bufferedMs >= targetDepthMs) return SyncAction.WAIT
        // Head is further ahead of the playhead than the hardware fill slack
        // allows. WAIT even at the floor: the caller must pause-and-hold, not
        // flush (flush+reprime is how grouped devices re-roll a standing
        // offset). RC2 starvation was WAIT on *50 ms* early at a *50 ms* floor;
        // waiting on a 250 ms-early head is the group timeline, not that
        // sawtooth. While holding, the bar is the stricter release edge, so a
        // head inside the slack stays held.
        if (deltaUs > if (holding) holdReleaseUs else maxEarlyUs) return SyncAction.WAIT
        return SyncAction.WRITE
    }
}
