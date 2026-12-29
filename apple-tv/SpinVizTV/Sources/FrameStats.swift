// ABOUTME: Allocation-free frame-time histogram behind the 5 s `perf` telemetry line
// ABOUTME: (docs/BLACK-SCREEN-TRIAGE-2026-12-28.md §5). Pure Foundation logic, unit-tested
// ABOUTME: in FrameStatsTests; identical grammar to Android common-logging FrameStats.kt.

import Foundation

/// Call `onFrame(nowMs:)` once per rendered frame with a monotonic timestamp in ms
/// (`CADisplayLink.timestamp * 1000` or `CACurrentMediaTime() * 1000`). It returns a
/// snapshot exactly when a window of `windowMs` wall time has elapsed with at least one
/// frame interval recorded. Percentiles come from a fixed 2048-bucket histogram
/// (0.5 ms buckets up to 1024 ms) — one subtraction + one bucket increment per frame,
/// no per-frame allocation. A gap larger than `pauseGapMs` (surface pause/resume or
/// context loss) is a discontinuity: the partial window is dropped and the next frame is
/// the new baseline, so a pause is never counted as a missed frame. A frame is counted as
/// missed when its interval exceeds `budgetMs + missedToleranceMs` (1.0 ms) so nominal
/// 60 Hz display-link jitter (~16.7–17.0 ms) is not counted as missed.
struct FrameStats {
    struct Snapshot: Equatable, Sendable {
        let fps: Double
        let frames: Int
        let p50Ms: Double
        let p95Ms: Double
        let p99Ms: Double
        let maxMs: Double
        let missed: Int
        let budgetMs: Double

        /// Shared `perf` line grammar (identical on Android + tvOS).
        func line(engine: String, scene: String, drawable: String, post: Bool) -> String {
            String(
                format: "perf fps=%.1f frames=%d p50_ms=%.1f p95_ms=%.1f p99_ms=%.1f max_ms=%.1f " +
                    "missed=%d/%d budget_ms=%.1f engine=%@ scene=%@ drawable=%@ post=%d",
                locale: Locale(identifier: "en_US_POSIX"),
                fps, frames, p50Ms, p95Ms, p99Ms, maxMs,
                missed, frames, budgetMs, engine, FrameStats.sanitizeScene(scene), drawable, post ? 1 : 0
            )
        }
    }

    static let bucketWidthMs = 0.5
    static let bucketCount = 2048
    static let maxTrackedMs = bucketWidthMs * Double(bucketCount)
    static let pauseGapMs = 2000.0
    /// Absorbs display-link jitter: 1.0 ms on 16.7 ms (~6%) so 16.7–17.0 ms 60 Hz frames
    /// are not missed while a genuinely slow frame (e.g. 33 ms) still is.
    static let missedToleranceMs = 1.0
    private static let bucketsPerMs = 1.0 / bucketWidthMs

    /// Frame budget in ms (33.3 at 30 fps, 16.7 at 60 fps). Mutable so a caller can
    /// follow a runtime target-cadence change (e.g. ambient 2 fps card).
    var budgetMs: Double
    let windowMs: Double

    private var hist = [Int](repeating: 0, count: FrameStats.bucketCount)
    private var frames = 0
    private var missed = 0
    private var maxMs = 0.0
    private var windowStartMs = -1.0
    private var lastFrameMs = -1.0

    init(budgetMs: Double = 1000.0 / 60.0, windowMs: Double = 5000.0) {
        self.budgetMs = budgetMs
        self.windowMs = windowMs
    }

    /// Record a rendered frame at monotonic `nowMs`; returns a snapshot when due.
    mutating func onFrame(nowMs: Double) -> Snapshot? {
        guard nowMs.isFinite else { return nil }
        if lastFrameMs < 0 {
            lastFrameMs = nowMs
            return nil
        }
        let dtMs = nowMs - lastFrameMs
        lastFrameMs = nowMs
        if dtMs < 0 || dtMs > FrameStats.pauseGapMs {
            clearWindow()
            return nil
        }
        if windowStartMs < 0 { windowStartMs = nowMs }

        let clamped = min(dtMs, FrameStats.maxTrackedMs)
        let idx = min(max(Int(clamped * FrameStats.bucketsPerMs), 0), FrameStats.bucketCount - 1)
        hist[idx] += 1
        frames += 1
        if clamped > maxMs { maxMs = clamped }
        if dtMs > budgetMs + FrameStats.missedToleranceMs { missed += 1 }

        let elapsed = nowMs - windowStartMs
        guard elapsed >= windowMs else { return nil }
        return snapshot(elapsedMs: elapsed)
    }

    /// Drop everything including the frame-time baseline (call on surface (re)create/pause).
    mutating func reset() {
        clearWindow()
        lastFrameMs = -1
    }

    private mutating func clearWindow() {
        for i in hist.indices { hist[i] = 0 }
        frames = 0
        missed = 0
        maxMs = 0
        windowStartMs = -1
    }

    private mutating func snapshot(elapsedMs: Double) -> Snapshot {
        let snap = Snapshot(
            fps: Double(frames) * 1000.0 / elapsedMs,
            frames: frames,
            p50Ms: percentile(0.50),
            p95Ms: percentile(0.95),
            p99Ms: percentile(0.99),
            maxMs: maxMs,
            missed: missed,
            budgetMs: budgetMs
        )
        clearWindow()
        return snap
    }

    /// Conservative percentile: upper edge of the bucket holding the rank sample.
    private func percentile(_ p: Double) -> Double {
        guard frames > 0 else { return 0 }
        let rank = min(max(Int(ceil(p * Double(frames))), 1), frames)
        var cum = 0
        for i in hist.indices {
            cum += hist[i]
            if cum >= rank { return Double(i + 1) * FrameStats.bucketWidthMs }
        }
        return FrameStats.maxTrackedMs
    }

    /// Scene/preset name for the line: basename, optional extension stripped,
    /// anything outside `[A-Za-z0-9._-]` -> `_`, max 32 chars (no spaces).
    static func sanitizeScene(_ raw: String, stripExtension: Bool = true) -> String {
        var s = raw
        if let slash = s.lastIndex(where: { $0 == "/" || $0 == "\\" }) {
            s = String(s[s.index(after: slash)...])
        }
        if stripExtension, let dot = s.lastIndex(of: "."), dot != s.startIndex {
            s = String(s[..<dot])
        }
        var out = ""
        out.reserveCapacity(s.count)
        for c in s {
            if c.isLetter || c.isNumber || c == "_" || c == "-" || c == "." {
                out.append(c)
            } else {
                out.append("_")
            }
        }
        if out.isEmpty { return "unknown" }
        return out.count > 32 ? String(out.prefix(32)) : out
    }
}
