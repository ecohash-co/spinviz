package co.ecohash.sendspin.state

/**
 * Pure logic for the per-device output-latency term that [StaticDelay] cannot
 * express — closing the "output-latency blind spot" that keeps grouped audio
 * short of the < 100 ms inter-device sync target (I-6 follow-up).
 *
 * Why it exists: the clients' sync metric `sync_err_us` is derived from the
 * SOFTWARE frame counter (`framesWritten - playbackHeadPosition`), so it
 * reports how far audio has been handed to the output pipeline, not how far
 * behind the speaker's DAC is. Two devices can therefore both report ≈0 µs
 * while being audibly tens of milliseconds apart — the physical output latency
 * (AudioTrack buffer + device DSP) is invisible to that metric. [StaticDelay]
 * cannot cover the gap: `static_delay_ms` is an operator trim clamped to
 * 0–5000, so its 0 floor refuses any device that must be told to play *later*
 * (an early device needs a negative trim), and it carries no notion of what
 * the device itself measured.
 *
 * So this object UNIONS the two contributions into the one value the playout
 * scheduler already subtracts: the device's own measured output latency (µs,
 * straight from the platform — Android's `AudioTrack.getTimestamp()` /
 * `AudioManager.PROPERTY_OUTPUT_FRAMES_PER_BUFFER`) plus the operator's extra
 * trim. [UNKNOWN_US] means "the device did not report a usable latency"; the
 * union then contributes no device term at all, so a missing or failed
 * measurement leaves playout byte-identical to the pre-measurement behaviour
 * (ADDITIVE ONLY — a failed measurement must never silently move audio).
 *
 * How to APPLY it (same contract as [StaticDelay]):
 *
 * ```
 * effectiveStaticDelayUs = OutputLatency.toStaticDelayUs(measuredUs, operatorMs)
 * playoutTargetUs = serverTimestampInLocalUs - effectiveStaticDelayUs
 * ```
 *
 * Calibration is deliberately out of scope: nothing here derives a latency
 * from field measurements, it only sanitises reports and makes the invisible
 * term visible and total.
 */
object OutputLatency {

    /** Sentinel for "the device did not report a usable latency" (µs). */
    const val UNKNOWN_US = -1L

    /** Upper clamp for a plausible device output latency (µs). */
    const val MAX_US = 1_000_000L

    /**
     * True when [measuredUs] is a usable device report — not [UNKNOWN_US] and
     * not any other negative encoding the platform may hand back.
     */
    fun isMeasured(measuredUs: Long): Boolean = measuredUs >= 0L

    /**
     * Sanitise a raw device report into `0..[MAX_US]`, or [UNKNOWN_US] when the
     * report is unusable. Total for every `Long`: the report is an integer, so
     * there is no NaN/Infinity to reject — a negative value (the platform's
     * error encoding) is the only unusable case, and an implausibly large one
     * is clamped rather than trusted.
     */
    fun sanitize(measuredUs: Long): Long = when {
        measuredUs < 0L -> UNKNOWN_US
        measuredUs > MAX_US -> MAX_US
        else -> measuredUs
    }

    /**
     * Effective static delay (µs) to subtract at playout: the sanitised device
     * latency plus the operator's extra trim (ms, matching [StaticDelay]'s
     * unit). An unusable measurement contributes 0 µs — never a guess — while
     * `operatorMs` is floored at 0, so the result can never schedule audio
     * later than the server asked and is never negative.
     */
    fun toStaticDelayUs(measuredUs: Long, operatorMs: Int): Long {
        val sanitizedUs = sanitize(measuredUs)
        val deviceUs = if (isMeasured(sanitizedUs)) sanitizedUs else 0L
        val operatorUs = operatorMs.coerceAtLeast(0).toLong() * 1_000L
        return deviceUs + operatorUs
    }
}