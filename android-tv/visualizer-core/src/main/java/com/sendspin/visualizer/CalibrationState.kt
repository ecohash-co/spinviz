package com.sendspin.visualizer

import java.util.Locale
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

/**
 * Debug-only latency calibration mode — shared runtime config.
 *
 * [active] is set from `MainActivity` only when `BuildConfig.DEBUG` is true AND the
 * launch intent carried `--ez calibration true`. Release builds never set it, so the
 * overlay/log path is unreachable there (see [CalibrationState.enabled]).
 */
object CalibrationConfig {
    /** True only in a debug build launched with the calibration extra. */
    @Volatile
    var active: Boolean = false

    /** Monotonic time (`System.nanoTime()` / 1e6 ms) of the latest beat snap / click. */
    @Volatile
    var tTapMs: Double = 0.0

    /** Platform-reported audio output latency estimate (ms); NaN formats as `na`. */
    @Volatile
    var audioLatencyMs: Double = Double.NaN

    /**
     * Optional provider for the audio-output latency estimate (set by MainActivity in a
     * debug build to `client.audioOutputLatencyMs()`). Invoked only when a `calib` line
     * is emitted with [active] true. Null → [audioLatencyMs] (NaN → `na`).
     */
    @Volatile
    var audioLatencyProvider: (() -> Double)? = null

    private val pendingTrigger = AtomicBoolean(false)

    /** Previous beat value as raw bits; atomic RMW so concurrent audio threads are safe. */
    private val prevBeatBits = AtomicInteger(0)

    /**
     * Record the tap time of a beat/impulse. [triggerForNextFrame] is for engines with
     * no exposed analyzer beat (projectM): the next GL frame feeds one synthetic beat
     * edge to [CalibrationState].
     */
    fun noteTap(tapMs: Double, triggerForNextFrame: Boolean = false) {
        tTapMs = tapMs
        if (triggerForNextFrame) pendingTrigger.set(true)
    }

    /**
     * Audio-thread hook: on a rising edge of the analyzer beat (or click) crossing
     * 0.99, stamp [tTapMs] with [nowMs] — the monotonic time the PCM chunk containing
     * the impulse was fed. No-op while calibration is inactive.
     */
    fun observeBeat(beat: Float, nowMs: Double) {
        if (!active) return
        val prev = java.lang.Float.intBitsToFloat(prevBeatBits.getAndSet(java.lang.Float.floatToRawIntBits(beat)))
        if (beat >= CalibrationState.EDGE_THRESHOLD && prev < CalibrationState.EDGE_THRESHOLD) {
            tTapMs = nowMs
            pendingTrigger.set(true)
        }
    }

    /** Consume the synthetic trigger (GL thread). True once per recorded click. */
    fun consumeTrigger(): Boolean = pendingTrigger.getAndSet(false)

    fun reset() {
        active = false
        tTapMs = 0.0
        audioLatencyMs = Double.NaN
        pendingTrigger.set(false)
        prevBeatBits.set(0)
        audioLatencyProvider = null
    }
}

/**
 * Pure latency-calibration state machine (no Android/GL imports — JVM-testable).
 *
 * Implements the marker timing of the calibration spec (§4.1):
 *  - rising edge on `u_beat` crossing [EDGE_THRESHOLD] (0 → ≥0.99);
 *  - marker held for exactly [HOLD_FRAMES] rendered frames (2);
 *  - [COOLDOWN_MS] (200 ms) between accepted edges (and log lines);
 *  - 8-bit frame counter stripe, MSB left ([stripeBits]);
 *  - `calib t_tap=… t_present=… frame=… audio_latency_ms=…` line ([formatLogLine]).
 *
 * Disabled by default: with the default [enabledProvider] (always false) or when
 * [enabled] returns false, [update] returns null and resets its state.
 */
class CalibrationState(
    private val enabledProvider: () -> Boolean = { false },
) {
    data class Frame(
        val markerOn: Boolean,
        /** 8 bits, MSB left (index 0 = bit 7). */
        val stripe: IntArray,
        val logLine: String?,
        val frameIndex: Int,
    )

    private var prevBeat = 0f
    private var holdFramesLeft = 0
    private var lastEdgeMs = Double.NEGATIVE_INFINITY
    private var wasEnabled = false

    /**
     * Feed one rendered frame.
     * [nowMs] is the monotonic present time (same clock as [tTapMs]); when an edge is
     * accepted it is used as `t_present` in the returned log line.
     * Returns null while disabled.
     */
    fun update(
        beat: Float,
        frameIndex: Int,
        nowMs: Double,
        tTapMs: Double,
        audioLatencyMs: Double? = null,
    ): Frame? {
        if (!enabledProvider()) {
            reset()
            return null
        }
        if (!wasEnabled) {
            prevBeat = 0f
            holdFramesLeft = 0
            lastEdgeMs = Double.NEGATIVE_INFINITY
            wasEnabled = true
        }
        val rising = prevBeat < EDGE_THRESHOLD && beat >= EDGE_THRESHOLD
        prevBeat = beat
        var logLine: String? = null
        if (rising && nowMs - lastEdgeMs >= COOLDOWN_MS) {
            lastEdgeMs = nowMs
            holdFramesLeft = HOLD_FRAMES
            logLine = formatLogLine(
                tTapMs = tTapMs,
                tPresentMs = nowMs,
                frame = frameIndex,
                audioLatencyMs = audioLatencyMs,
            )
        }
        val markerOn = holdFramesLeft > 0
        if (holdFramesLeft > 0) holdFramesLeft--
        return Frame(
            markerOn = markerOn,
            stripe = stripeBits(frameIndex),
            logLine = logLine,
            frameIndex = frameIndex,
        )
    }

    fun reset() {
        prevBeat = 0f
        holdFramesLeft = 0
        lastEdgeMs = Double.NEGATIVE_INFINITY
        wasEnabled = false
    }

    companion object {
        const val EDGE_THRESHOLD = 0.99f
        const val HOLD_FRAMES = 2
        const val COOLDOWN_MS = 200.0
        const val LOG_TAG = "Calibration"

        /** Debug-only gate: calibration is reachable only when built as debug AND requested. */
        fun enabled(debug: Boolean, requested: Boolean): Boolean = debug && requested

        /** Frame index modulo 256 as 8 bits, MSB left. */
        fun stripeBits(frameIndex: Int): IntArray {
            val v = frameIndex and 0xFF
            return IntArray(8) { i -> (v ushr (7 - i)) and 1 }
        }

        /**
         * `calib t_tap=<ms> t_present=<ms> frame=<n> audio_latency_ms=<x|na>`, times and
         * latency with 1 decimal. NaN/null latency formats as `na`.
         */
        fun formatLogLine(
            tTapMs: Double,
            tPresentMs: Double,
            frame: Int,
            audioLatencyMs: Double?,
        ): String {
            val lat = if (audioLatencyMs == null || audioLatencyMs.isNaN()) {
                "na"
            } else {
                String.format(Locale.US, "%.1f", audioLatencyMs)
            }
            return String.format(
                Locale.US,
                "calib t_tap=%.1f t_present=%.1f frame=%d audio_latency_ms=%s",
                tTapMs,
                tPresentMs,
                frame,
                lat,
            )
        }
    }
}
