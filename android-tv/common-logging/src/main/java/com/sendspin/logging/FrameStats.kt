package com.sendspin.logging

import java.util.Locale
import kotlin.math.ceil

/**
 * Allocation-free frame-time histogram behind the 5 s `perf` telemetry line
 * (docs/BLACK-SCREEN-TRIAGE-2026-12-28.md §5).
 *
 * Call [onFrame] once per rendered frame with a monotonic timestamp in ms
 * (`System.nanoTime() / 1_000_000.0`); it returns non-null exactly when a
 * window of [windowMs] wall time has elapsed with at least one frame recorded.
 * Percentiles are read from a fixed 2048-bucket histogram (0.5 ms buckets up
 * to 1024 ms) so a frame costs one timestamp subtraction, one clamp and one
 * bucket increment. Nothing is allocated per frame.
 *
 * A gap larger than [PAUSE_GAP_MS] (surface pause / resume, context loss) is
 * treated as a discontinuity: the partial window is dropped and the next
 * frame becomes the new baseline, so a pause is never counted as a missed
 * frame. The first frame after [reset] is always a baseline (no dt). A frame is
 * counted as missed when its interval exceeds [budgetMs] + [MISSED_TOLERANCE_MS]
 * (1.0 ms) so nominal 60 Hz display-link jitter (~16.7–17.0 ms) is not counted
 * as missed.
 */
class FrameStats(
    @Volatile var budgetMs: Double = 1000.0 / 60.0,
    private val windowMs: Double = 5000.0,
) {
    private val hist = IntArray(BUCKET_COUNT)
    private var frames = 0
    private var missed = 0
    private var maxMs = 0.0
    private var windowStartMs = -1.0
    private var lastFrameMs = -1.0

    /** Record a rendered frame at monotonic [nowMs]; returns a snapshot when the window is due. */
    fun onFrame(nowMs: Double): Snapshot? {
        if (!nowMs.isFinite()) return null
        if (lastFrameMs < 0.0) {
            lastFrameMs = nowMs
            return null
        }
        val dtMs = nowMs - lastFrameMs
        lastFrameMs = nowMs
        if (dtMs < 0.0 || dtMs > PAUSE_GAP_MS) {
            clearWindow()
            return null
        }
        if (windowStartMs < 0.0) windowStartMs = nowMs

        val clamped = if (dtMs > MAX_TRACKED_MS) MAX_TRACKED_MS else dtMs
        val idx = (clamped * BUCKETS_PER_MS).toInt().coerceIn(0, BUCKET_COUNT - 1)
        hist[idx]++
        frames++
        if (clamped > maxMs) maxMs = clamped
        // 1.0 ms tolerance absorbs 60 Hz display-link jitter (~16.7–17.0 vs 16.7 ms).
        if (dtMs > budgetMs + MISSED_TOLERANCE_MS) missed++

        val elapsed = nowMs - windowStartMs
        if (elapsed < windowMs) return null
        return snapshot(elapsed)
    }

    /** Drop everything, including the frame-time baseline (call on surface create/pause). */
    fun reset() {
        clearWindow()
        lastFrameMs = -1.0
    }

    private fun clearWindow() {
        hist.fill(0)
        frames = 0
        missed = 0
        maxMs = 0.0
        windowStartMs = -1.0
    }

    private fun snapshot(elapsedMs: Double): Snapshot {
        val snap = Snapshot(
            fps = frames * 1000.0 / elapsedMs,
            frames = frames,
            p50Ms = percentile(0.50),
            p95Ms = percentile(0.95),
            p99Ms = percentile(0.99),
            maxMs = maxMs,
            missed = missed,
            budgetMs = budgetMs,
        )
        clearWindow()
        return snap
    }

    /** Conservative percentile: upper edge of the bucket holding the rank sample. */
    private fun percentile(p: Double): Double {
        if (frames <= 0) return 0.0
        val rank = ceil(p * frames).toInt().coerceIn(1, frames)
        var cum = 0
        for (i in hist.indices) {
            cum += hist[i]
            if (cum >= rank) return (i + 1) * BUCKET_WIDTH_MS
        }
        return MAX_TRACKED_MS
    }

    /** One 5 s window, formatted as the shared `perf` line grammar. */
    data class Snapshot(
        val fps: Double,
        val frames: Int,
        val p50Ms: Double,
        val p95Ms: Double,
        val p99Ms: Double,
        val maxMs: Double,
        val missed: Int,
        val budgetMs: Double,
    ) {
        fun line(engine: String, scene: String, drawable: String, post: Boolean): String =
            String.format(
                Locale.US,
                "perf fps=%.1f frames=%d p50_ms=%.1f p95_ms=%.1f p99_ms=%.1f max_ms=%.1f " +
                    "missed=%d/%d budget_ms=%.1f engine=%s scene=%s drawable=%s post=%d",
                fps, frames, p50Ms, p95Ms, p99Ms, maxMs,
                missed, frames, budgetMs, engine, sanitizeScene(scene), drawable, if (post) 1 else 0,
            )
    }

    companion object {
        /** Logcat tag + SpinLog tag for the perf line; LokiSink maps it to category `visuals`. */
        const val TAG = "SpinVizPerf"

        const val BUCKET_WIDTH_MS = 0.5
        const val BUCKET_COUNT = 2048
        const val MAX_TRACKED_MS = BUCKET_WIDTH_MS * BUCKET_COUNT
        const val PAUSE_GAP_MS = 2000.0

        /**
         * Absorbs display-link jitter: 1.0 ms on 16.7 ms (~6%) so nominal 60 Hz frames
         * (16.7–17.0 ms) are not counted as missed while a genuinely slow frame
         * (e.g. 33 ms) still is.
         */
        const val MISSED_TOLERANCE_MS = 1.0
        private const val BUCKETS_PER_MS = 1.0 / BUCKET_WIDTH_MS

        /**
         * Scene/preset name for the line: basename, optional extension stripped,
         * non [A-Za-z0-9._-] -> `_`, max 32 chars (no spaces, log-safe).
         */
        fun sanitizeScene(raw: String, stripExtension: Boolean = true): String {
            var s = raw.substringAfterLast('/').substringAfterLast('\\')
            if (stripExtension) {
                val dot = s.lastIndexOf('.')
                if (dot > 0) s = s.substring(0, dot)
            }
            val sb = StringBuilder(s.length)
            for (c in s) {
                sb.append(if (c.isLetterOrDigit() || c == '_' || c == '-' || c == '.') c else '_')
            }
            val out = if (sb.isEmpty()) "unknown" else sb.toString()
            return if (out.length > 32) out.substring(0, 32) else out
        }
    }
}
