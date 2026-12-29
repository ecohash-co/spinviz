package co.ecohash.sendspin.playout

import kotlin.math.abs

/** What the continuous sync loop wants done this tick (Sync v6 §4). */
enum class Correction {
    /** Inside the deadband (or filter not ready): write audio unmodified. */
    NONE,

    /** Drop/insert frames on each real-audio WRITE at [SyncCorrector.correctionPpm]. */
    MICRO,

    /** Filtered lateness past [SyncScheduler.HARD_LATE_US]: execute [SyncScheduler.hardSkipPlan]. */
    HARD_SKIP,
}

/**
 * The continuous correction loop of Sync v6 (D2 — the dead zone).
 *
 * Pre-v6 nothing corrected a standing error inside (−800 ms, +250 ms): catch-up
 * fired only below −800 ms, the timeline hold only above +250 ms early, and
 * there was no rate correction at all — so a rebuffer's +510 ms (kitchen,
 * 2026-09-24 10:00:59) parked for the rest of the stream, and crystal drift
 * integrated freely (living_room −37 ms in 80 min). This closes the band:
 *
 *  - `|filtered err| > HARD_LATE_US` late → [Correction.HARD_SKIP] (one
 *    DAC-aware skip, [SyncScheduler.hardSkipPlan]);
 *  - outside the deadband → [Correction.MICRO]: proportional drop/insert of
 *    frames, `ppm = |err| / CORRECTION_HORIZON_S`, capped at
 *    [SyncScheduler.MAX_CORRECTION_PPM];
 *  - early by more than [SyncScheduler.MAX_EARLY_US] stays with the existing
 *    timeline-hold path (the caller's `isTimelineHold` gate), not here.
 *
 * Deadband hysteresis: engages at `|f| > DEADBAND_ENTER_US`, then stays engaged
 * until `|f| < DEADBAND_EXIT_US`. The latch updates on [observe], so [plan],
 * [correctionPpm] and [framesToAdjust] are consistent between observations.
 *
 * Sign convention (unchanged, [SyncScheduler.syncErrorUs]): `+` = this device
 * renders LATE. Late ⇒ speed up (drop frames, `correctionPpm > 0`); early ⇒
 * slow down (insert frames, `correctionPpm < 0`).
 *
 * Caller contract: call [framesToAdjust] ONLY when writing real audio — never
 * on a silence pad, never while holding — apply it with [SampleAdjust.apply],
 * and count the ADJUSTED frames into `framesWritten`. Reset on flush, underrun,
 * hard skip, `stream/clear`, `stream/start`; at every `play()` (initial prime and
 * re-prime) call [onPlaybackStarted] instead, which resets AND arms the start-up
 * guard ([SyncScheduler.STARTUP_GUARD_US]). Not thread-safe.
 *
 * @param sampleRate output sample rate (Hz); used by [trimFrames] for the
 *        frame-aligned hard-skip trim.
 */
class SyncCorrector(val sampleRate: Int) {

    init {
        require(sampleRate > 0) { "sampleRate must be positive, was $sampleRate" }
    }

    private val filter = SyncErrorFilter()
    private var engaged = false

    /** Fractional frames owed; positive = frames to DROP (device late). */
    private var accFrames = 0.0

    /** Samples observed before this instant (µs) are ignored — the post-`play()` start-up guard. */
    private var guardUntilUs = Long.MIN_VALUE

    /** The filter's current median (µs), or null while not ready — the `sync_err_f_us` telemetry field. */
    val filteredErrUs: Long? get() = filter.filteredErrUs

    /** Forward a raw Phase-3 error sample (µs, + = late) to the filter and update the deadband latch. */
    fun observe(nowUs: Long, rawErrUs: Long) {
        // Start-up guard: the playhead a DAC reports right after play() lags the audio it is
        // already rendering, so these samples read phantom lateness. Dropping them (rather than
        // just suppressing HARD_SKIP) keeps them out of the median too.
        if (nowUs < guardUntilUs) return
        filter.observe(nowUs, rawErrUs)
        val f = filter.filteredErrUs
        engaged = when {
            f == null -> false
            engaged -> abs(f) >= SyncScheduler.DEADBAND_EXIT_US
            else -> abs(f) > SyncScheduler.DEADBAND_ENTER_US
        }
    }

    /** What to do this tick. Early heads past MAX_EARLY_US are the hold path's job, not this. */
    fun plan(): Correction {
        val f = filter.filteredErrUs ?: return Correction.NONE
        if (f > SyncScheduler.HARD_LATE_US) return Correction.HARD_SKIP
        return if (engaged) Correction.MICRO else Correction.NONE
    }

    /**
     * Signed correction rate (ppm): `+` = speeding up (dropping frames, device
     * late), `−` = slowing down (inserting, device early). 0 when [plan] is NONE.
     */
    val correctionPpm: Int
        get() {
            if (plan() == Correction.NONE) return 0
            val f = filter.filteredErrUs ?: return 0
            val mag = (abs(f) / SyncScheduler.CORRECTION_HORIZON_S)
                .coerceIn(0L, SyncScheduler.MAX_CORRECTION_PPM)
            return if (f >= 0) mag.toInt() else -mag.toInt()
        }

    /**
     * Frames to adjust in a chunk of [framesInChunk] real-audio frames about to
     * be written: NEGATIVE = drop that many, POSITIVE = insert. The fractional
     * remainder carries across calls (so 1000 ppm over 48 × 1024-frame chunks
     * totals −49, not 48 × 0). Clamped to `framesInChunk / 100` per chunk.
     */
    fun framesToAdjust(framesInChunk: Int): Int {
        if (framesInChunk <= 0) return 0
        accFrames += framesInChunk.toDouble() * correctionPpm / 1_000_000.0
        val limit = (framesInChunk / 100).toDouble()
        val emit = accFrames.toLong().toDouble().coerceIn(-limit, limit)   // truncate toward zero
        accFrames -= emit
        return -emit.toInt()
    }

    /** Hard-skip trim in whole frames: `trimUs × sampleRate / 1e6`, rounded down (frame-aligned). */
    fun trimFrames(trimUs: Long): Long = trimUs * sampleRate / 1_000_000L

    /** Clear the filter, the fractional accumulator, the deadband latch and any start-up guard. */
    fun reset() {
        filter.reset()
        engaged = false
        accFrames = 0.0
        guardUntilUs = Long.MIN_VALUE
    }

    /**
     * Call at every `play()` — the initial prime and every re-prime — in place of [reset]:
     * resets, then ignores samples for [SyncScheduler.STARTUP_GUARD_US] after [nowUs] so the
     * DAC's start-up transient can never trigger a HARD_SKIP (the 2026-09-25 overshoot).
     */
    fun onPlaybackStarted(nowUs: Long) {
        reset()
        guardUntilUs = nowUs + SyncScheduler.STARTUP_GUARD_US
    }
}
