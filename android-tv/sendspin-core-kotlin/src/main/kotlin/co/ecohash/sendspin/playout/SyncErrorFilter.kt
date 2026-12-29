package co.ecohash.sendspin.playout

/**
 * Sliding-window median of the raw playout error (Sync v6 §2).
 *
 * Raw `sync_err_us` ([SyncScheduler.syncErrorUs]) is `playTime − due`, and
 * `playTime` rides on Android's `playbackHeadPosition`, which advances in
 * ~10 ms bursts — the raw error is a ±10 ms sawtooth around the truth, plus
 * clock-filter steps. Acting on it directly makes the corrector chase the
 * quantisation. A median over [SyncScheduler.ERR_FILTER_WINDOW_US] rejects both
 * without the lag a mean would carry after a genuine step (a rebuffer-sized
 * jump flips the median after half a window, never smears across it).
 *
 * Readiness: `null` until the ring holds [SyncScheduler.ERR_FILTER_MIN_SAMPLES]
 * AND they span [SyncScheduler.ERR_FILTER_MIN_SPAN_US] — right after a reset the
 * raw error is the start transient, and acting on it is how one correction
 * triggers the next. Feed it on every Phase-3 tick; [observe] decimates to
 * [SyncScheduler.ERR_FILTER_MIN_INTERVAL_US] itself (the loop ticks every
 * 2–5 ms, which would otherwise fill the 64-slot ring in < 300 ms and keep the
 * filter permanently not-ready). Reset on flush, underrun, re-prime, hard skip,
 * `stream/clear` and `stream/start`.
 *
 * Deterministic and integer-only: an even count's median is the LOWER-middle
 * element, so Kotlin and Swift produce bit-identical values from identical
 * inputs. Not thread-safe — owned by the single player loop.
 */
class SyncErrorFilter {

    private val cap = SyncScheduler.ERR_FILTER_MAX_SAMPLES
    private val times = LongArray(cap)
    private val errs = LongArray(cap)
    private val scratch = LongArray(cap)
    private var head = 0          // index of the oldest sample
    private var size = 0
    private var lastAcceptedUs = Long.MIN_VALUE

    /** Number of samples currently in the window (after age/capacity eviction). */
    val sampleCount: Int get() = size

    /**
     * Offer one raw error sample taken at [nowUs] (local monotonic µs).
     * Ignored if it arrives less than [SyncScheduler.ERR_FILTER_MIN_INTERVAL_US]
     * after the last accepted sample. Evicts samples older than the window
     * (relative to [nowUs]) and the oldest sample when the ring is full.
     */
    fun observe(nowUs: Long, rawErrUs: Long) {
        if (lastAcceptedUs != Long.MIN_VALUE &&
            nowUs - lastAcceptedUs < SyncScheduler.ERR_FILTER_MIN_INTERVAL_US
        ) return
        lastAcceptedUs = nowUs
        evictOlderThan(nowUs - SyncScheduler.ERR_FILTER_WINDOW_US)
        if (size == cap) dropOldest()
        val slot = (head + size) % cap
        times[slot] = nowUs
        errs[slot] = rawErrUs
        size++
    }

    /**
     * Median of the samples in the window, or `null` while fewer than
     * [SyncScheduler.ERR_FILTER_MIN_SAMPLES] are held or they span less than
     * [SyncScheduler.ERR_FILTER_MIN_SPAN_US]. Even count → lower-middle element.
     */
    val filteredErrUs: Long?
        get() {
            if (size < SyncScheduler.ERR_FILTER_MIN_SAMPLES) return null
            val span = times[(head + size - 1) % cap] - times[head]
            if (span < SyncScheduler.ERR_FILTER_MIN_SPAN_US) return null
            for (i in 0 until size) scratch[i] = errs[(head + i) % cap]
            scratch.sort(0, size)
            return scratch[(size - 1) / 2]
        }

    /** Forget everything (flush / underrun / re-prime / hard skip / stream start+clear). */
    fun reset() {
        head = 0
        size = 0
        lastAcceptedUs = Long.MIN_VALUE
    }

    private fun evictOlderThan(cutoffUs: Long) {
        while (size > 0 && times[head] < cutoffUs) dropOldest()
    }

    private fun dropOldest() {
        head = (head + 1) % cap
        size--
    }
}
