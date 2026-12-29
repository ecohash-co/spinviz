package com.sendspin.visualizer

import kotlin.math.pow

/**
 * Energy onset beat detector with BPM estimation.
 * Tracks bass energy, fires on threshold crossing with cooldown.
 * BPM estimated from median of recent inter-beat intervals.
 *
 * Beat decay is time-based: [BEAT_DECAY] applies per [BEAT_ANCHOR_DT] (1/30 s)
 * of elapsed time, so the half-life is 142.2 ms at any caller cadence.
 */
class BeatDetector(
    beatAmplitudeScale: Float = 1f,
    cooldownMs: Long = DEFAULT_COOLDOWN_MS,
    decayScale: Float = 1f,
    private val clockMs: () -> Long = { System.currentTimeMillis() },
) {

    constructor(comfort: ComfortSettings) : this(
        beatAmplitudeScale = comfort.beatAmplitudeScale,
        cooldownMs = comfort.beatCooldownMs,
        decayScale = comfort.beatDecayScale,
    )

    companion object {
        private const val THRESHOLD_MULTIPLIER = 1.4f
        const val DEFAULT_COOLDOWN_MS = 200L
        /** Decay per anchor step (1/30 s): half-life ln(0.5)/ln(0.85) × (1/30 s) ≈ 142.2 ms. */
        const val BEAT_DECAY = 0.85f
        const val BEAT_ANCHOR_DT = 1f / 30f
        /** Longest single decay step (pause / stream gap); longer gaps keep decaying on later calls. */
        const val MAX_DECAY_DT = 0.25f
        /** Render-frame lerp rate for u_beat at the 1/30 s anchor. */
        const val BEAT_SMOOTH_RATE = 0.25f
        private const val HISTORY_SIZE = 64
        private const val BPM_HISTORY_SIZE = 16
        private const val MIN_BPM = 40f
        private const val MAX_BPM = 200f
        private const val ENERGY_EMA_ALPHA = 0.05f

        /**
         * Decay factor for elapsed [dtSeconds]: 0.85^(dt / (1/30 s)), dt clamped to [0, 0.25 s].
         * [decayScale] multiplies the half-life (1.0 = default; comfort reduceMotion = 1.5).
         */
        fun decayFactor(dtSeconds: Float, decayScale: Float = 1f): Float {
            val dt = dtSeconds.coerceIn(0f, MAX_DECAY_DT)
            if (decayScale == 1f && dt == BEAT_ANCHOR_DT) return BEAT_DECAY
            val anchor = BEAT_ANCHOR_DT * decayScale.coerceAtLeast(0.01f)
            return BEAT_DECAY.toDouble().pow((dt / anchor).toDouble()).toFloat()
        }

        /**
         * Render-lerp alpha for u_beat at elapsed [dtSeconds]: 1 − 0.75^(dt / (1/30 s)).
         * Matches 0.25 at 30 fps and gives the same time constant at any refresh rate.
         */
        fun beatSmoothAlpha(dtSeconds: Float): Float {
            val dt = dtSeconds.coerceIn(0f, MAX_DECAY_DT)
            if (dt == BEAT_ANCHOR_DT) return BEAT_SMOOTH_RATE
            return (1.0 - (1.0 - BEAT_SMOOTH_RATE).toDouble()
                .pow((dt / BEAT_ANCHOR_DT).toDouble())).toFloat()
        }
    }

    // Running average of bass energy
    private val energyHistory = FloatArray(HISTORY_SIZE)
    private var historyPos = 0
    private var historyFilled = 0
    private var runningAvg = 0f

    // Comfort tuning (live-updatable via applyComfort; defaults are identity).
    @Volatile private var amplitudeScale = beatAmplitudeScale
    @Volatile private var cooldown = cooldownMs
    @Volatile private var decay = decayScale

    // Beat state
    private var lastBeatTimeMs = 0L
    private var beatValue = 0f

    /** Apply comfort toggles live (defaults reproduce identity). */
    fun applyComfort(comfort: ComfortSettings) {
        amplitudeScale = comfort.beatAmplitudeScale
        cooldown = comfort.beatCooldownMs
        decay = comfort.beatDecayScale
    }

    // BPM estimation from inter-beat intervals
    private val beatIntervalsMs = LongArray(BPM_HISTORY_SIZE)
    private var intervalPos = 0
    private var intervalCount = 0
    private var estimatedBpm = 0f

    /**
     * Process a new bass energy value. Call once per analysis/audio step.
     * [dtSeconds] is the elapsed time since the previous call (seconds); decay is
     * time-based so call cadence does not change the beat half-life (142.2 ms).
     * Returns current beat value (0-1, decays after detection).
     */
    fun process(bassEnergy: Float, dtSeconds: Float): Float {
        val now = clockMs()

        // Update running average
        energyHistory[historyPos] = bassEnergy
        historyPos = (historyPos + 1) % HISTORY_SIZE
        if (historyFilled < HISTORY_SIZE) historyFilled++

        var sum = 0f
        for (i in 0 until historyFilled) sum += energyHistory[i]
        runningAvg = sum / historyFilled

        // Beat detection: current > threshold * running average, with cooldown
        if (bassEnergy > THRESHOLD_MULTIPLIER * runningAvg &&
            runningAvg > 0.01f &&
            now - lastBeatTimeMs > cooldown
        ) {
            // Record inter-beat interval for BPM
            if (lastBeatTimeMs > 0) {
                val interval = now - lastBeatTimeMs
                if (interval in 300..1500) { // reasonable beat interval range
                    beatIntervalsMs[intervalPos] = interval
                    intervalPos = (intervalPos + 1) % BPM_HISTORY_SIZE
                    if (intervalCount < BPM_HISTORY_SIZE) intervalCount++
                    estimatedBpm = calculateBpm()
                }
            }
            lastBeatTimeMs = now
            beatValue = 1f
        } else {
            // Time-based decay (dt clamped in decayFactor); same 0.01 floor as before
            beatValue *= decayFactor(dtSeconds, decay)
            if (beatValue < 0.01f) beatValue = 0f
        }

        return beatValue * amplitudeScale
    }

    /** Current estimated BPM, clamped to 40-200 range. 0 if insufficient data. */
    val bpm: Float get() = estimatedBpm

    /** Delivered beat intensity (0-1, amplitude-scaled by comfort). */
    val beat: Float get() = beatValue * amplitudeScale

    /**
     * Unscaled internal beat (peak 1.0), used by the fluid conditioner's rising-
     * edge detector (>0.99) so comfort amplitude limiting does not erase pulses.
     */
    val rawBeat: Float get() = beatValue

    private fun calculateBpm(): Float {
        if (intervalCount < 3) return 0f

        // Get sorted intervals for median
        val intervals = LongArray(intervalCount)
        for (i in 0 until intervalCount) intervals[i] = beatIntervalsMs[i]
        intervals.sort()

        val median = intervals[intervalCount / 2]
        if (median <= 0) return 0f

        val bpm = 60000f / median
        return bpm.coerceIn(MIN_BPM, MAX_BPM)
    }
}
