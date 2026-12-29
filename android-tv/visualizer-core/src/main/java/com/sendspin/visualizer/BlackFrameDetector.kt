package com.sendspin.visualizer

/**
 * Pure state machine that decides when the currently-rendered preset is "dead"
 * (renders solid black while music is playing) so the renderer can auto-skip
 * it and add it to the runtime blacklist.
 *
 * The caller (GL thread) samples the framebuffer on its own cadence and feeds
 * one observation per sample:
 *  - [presetKey]  identity of the preset being rendered (playlist item path).
 *    Any key change resets the state — a fresh preset gets its full warmup.
 *  - [isBlack]    whether every sampled pixel was (near-)pure black.
 *  - [audioActive] whether PCM with audible amplitude reached the renderer
 *    recently. Dark-but-alive presets during silence must never be flagged,
 *    so any sample without active audio resets the consecutive-black count.
 *
 * A preset is confirmed dead only after [requiredConsecutive] consecutive
 * all-black samples, all with audio active, and only once at least [warmupMs]
 * has elapsed since the preset became current (shader warmup + soft-cut
 * transition blending are excluded). [sample] returns true exactly once per
 * preset; the caller performs the skip/blacklist side effects.
 *
 * Kept free of Android/GL dependencies so it is unit-testable on the JVM.
 */
class BlackFrameDetector(
    private val warmupMs: Long = DEFAULT_WARMUP_MS,
    private val requiredConsecutive: Int = DEFAULT_REQUIRED_CONSECUTIVE,
) {
    companion object {
        /** Skip detection for this long after a preset becomes current. */
        const val DEFAULT_WARMUP_MS = 3_000L

        /** Consecutive all-black samples (with audio) required to confirm dead. */
        const val DEFAULT_REQUIRED_CONSECUTIVE = 6
    }

    private var currentKey: String? = null
    private var keySinceMs = 0L
    private var consecutiveBlack = 0
    private var firedForKey = false

    /**
     * Feed one observation. Returns true exactly once per preset, at the
     * moment the preset is confirmed dead.
     */
    fun sample(presetKey: String, nowMs: Long, isBlack: Boolean, audioActive: Boolean): Boolean {
        if (presetKey != currentKey) {
            currentKey = presetKey
            keySinceMs = nowMs
            consecutiveBlack = 0
            firedForKey = false
        }
        if (firedForKey) return false
        if (nowMs - keySinceMs < warmupMs) return false
        if (!audioActive || !isBlack) {
            consecutiveBlack = 0
            return false
        }
        consecutiveBlack++
        if (consecutiveBlack >= requiredConsecutive) {
            firedForKey = true
            return true
        }
        return false
    }

    /** Forget all state (e.g. after a playlist reload). */
    fun reset() {
        currentKey = null
        keySinceMs = 0L
        consecutiveBlack = 0
        firedForKey = false
    }
}
