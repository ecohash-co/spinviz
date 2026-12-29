import XCTest

final class FrameStatsTests: XCTestCase {

    func testPercentilesComeFromTheHistogram() {
        var stats = FrameStats(budgetMs: 16.7, windowMs: 1000.0)
        XCTAssertNil(stats.onFrame(nowMs: 0.0))
        var t = 0.0
        for _ in 0..<98 {
            t += 10.0
            XCTAssertNil(stats.onFrame(nowMs: t))
        }
        t += 20.0
        XCTAssertNil(stats.onFrame(nowMs: t))
        t += 40.0
        guard let snap = stats.onFrame(nowMs: t) else {
            return XCTFail("expected a snapshot after 1030 ms")
        }
        XCTAssertEqual(snap.frames, 100)
        // Conservative upper bucket edge (0.5 ms buckets): 10 ms -> 10.5, 20 ms -> 20.5.
        XCTAssertEqual(snap.p50Ms, 10.5, accuracy: 1e-9)
        XCTAssertEqual(snap.p95Ms, 10.5, accuracy: 1e-9)
        XCTAssertEqual(snap.p99Ms, 20.5, accuracy: 1e-9)
        XCTAssertEqual(snap.maxMs, 40.0, accuracy: 1e-6)
        XCTAssertEqual(snap.missed, 2)
        XCTAssertEqual(snap.budgetMs, 16.7, accuracy: 1e-9)
        XCTAssertEqual(snap.fps, 100_000.0 / 1030.0, accuracy: 1e-6)
    }

    func testMissedCountsOverBudgetPlusTolerance() {
        var stats = FrameStats(budgetMs: 33.3, windowMs: 160.0)
        XCTAssertNil(stats.onFrame(nowMs: 0.0))
        var t = 0.0
        for _ in 0..<5 {
            t += 33.0
            XCTAssertNil(stats.onFrame(nowMs: t))
        }
        t += 35.0
        let snap = stats.onFrame(nowMs: t)!
        XCTAssertEqual(snap.frames, 6)
        XCTAssertEqual(snap.missed, 1)
    }

    func test60HzJitterIsNotMissedButSlowFramesAre() {
        // 60 Hz display-link jitter 16.7–17.0 ms vs budget 16.7 ms: tolerated, missed 0.
        var stats = FrameStats(budgetMs: 16.7, windowMs: 1000.0)
        XCTAssertNil(stats.onFrame(nowMs: 0.0))
        let jitter = [16.7, 16.8, 17.0, 16.9, 16.7, 17.0]
        var t = 0.0
        var snap: FrameStats.Snapshot?
        var i = 0
        while snap == nil {
            t += jitter[i % jitter.count]
            snap = stats.onFrame(nowMs: t)
            i += 1
        }
        XCTAssertEqual(snap!.missed, 0)
        XCTAssertTrue((58...62).contains(snap!.frames), "frames=\(snap!.frames)")
        XCTAssertEqual(snap!.p50Ms, 17.0, accuracy: 0.5)
        XCTAssertEqual(snap!.budgetMs, 16.7, accuracy: 1e-9)

        // Genuinely slow frames (~2× budget) still count as missed at 60 Hz.
        var slow = FrameStats(budgetMs: 16.7, windowMs: 160.0)
        XCTAssertNil(slow.onFrame(nowMs: 0.0))
        var ts = 0.0
        var slowSnap: FrameStats.Snapshot?
        while slowSnap == nil {
            ts += 33.0
            slowSnap = slow.onFrame(nowMs: ts)
        }
        XCTAssertEqual(slowSnap!.frames, 6)
        XCTAssertEqual(slowSnap!.missed, 6)
    }

    func testWindowResetsAfterReporting() {
        var stats = FrameStats(budgetMs: 16.7)
        XCTAssertNil(stats.onFrame(nowMs: 0.0))
        var t = 0.0
        var snap: FrameStats.Snapshot?
        while snap == nil {
            t += 1000.0 / 60.0
            snap = stats.onFrame(nowMs: t)
        }
        XCTAssertTrue((295...305).contains(snap!.frames), "frames=\(snap!.frames)")
        XCTAssertEqual(snap!.missed, 0)
        XCTAssertEqual(snap!.fps, 60.0, accuracy: 0.5)

        // Next window starts fresh from the next frame — no carry-over frames.
        var snap2: FrameStats.Snapshot?
        while snap2 == nil {
            t += 1000.0 / 60.0
            snap2 = stats.onFrame(nowMs: t)
        }
        XCTAssertTrue((295...305).contains(snap2!.frames), "frames=\(snap2!.frames)")
        XCTAssertEqual(snap2!.missed, 0)
    }

    func testZeroFramesNeverReports() {
        var stats = FrameStats(budgetMs: 16.7)
        XCTAssertNil(stats.onFrame(nowMs: 0.0))
        XCTAssertNil(stats.onFrame(nowMs: 10_000.0)) // pause gap -> reset
        XCTAssertNil(stats.onFrame(nowMs: 20_000.0))
        stats.reset()
        XCTAssertNil(stats.onFrame(nowMs: 30_000.0))
    }

    func testPauseGapIsSkippedNotMissed() {
        var stats = FrameStats(budgetMs: 16.7)
        XCTAssertNil(stats.onFrame(nowMs: 0.0))
        var t = 0.0
        for _ in 0..<10 {
            t += 16.0
            XCTAssertNil(stats.onFrame(nowMs: t))
        }
        t += 30_000.0
        XCTAssertNil(stats.onFrame(nowMs: t))
        var out: FrameStats.Snapshot?
        while out == nil {
            t += 16.0
            out = stats.onFrame(nowMs: t)
        }
        XCTAssertEqual(out!.missed, 0)
        XCTAssertTrue((310...318).contains(out!.frames), "frames=\(out!.frames)")
    }

    func testDtIsClampedToHistogramTop() {
        var stats = FrameStats(budgetMs: 16.7, windowMs: 100.0)
        XCTAssertNil(stats.onFrame(nowMs: 0.0))
        XCTAssertNil(stats.onFrame(nowMs: 1500.0)) // < pause gap, > 1024 ms cap
        var t = 1500.0
        var out: FrameStats.Snapshot?
        while out == nil {
            t += 16.0
            out = stats.onFrame(nowMs: t)
        }
        XCTAssertEqual(out!.maxMs, FrameStats.maxTrackedMs, accuracy: 0.0)
        XCTAssertEqual(out!.missed, 1)
    }

    func testLineGrammarAndSanitizedScene() {
        let snap = FrameStats.Snapshot(
            fps: 59.73, frames: 298, p50Ms: 16.5, p95Ms: 17.0, p99Ms: 33.5,
            maxMs: 41.0, missed: 2, budgetMs: 16.7
        )
        let line = snap.line(engine: "glsl", scene: "Candle Choir.glsl", drawable: "1280x720", post: true)
        XCTAssertEqual(
            line,
            "perf fps=59.7 frames=298 p50_ms=16.5 p95_ms=17.0 p99_ms=33.5 max_ms=41.0 " +
                "missed=2/298 budget_ms=16.7 engine=glsl scene=Candle_Choir drawable=1280x720 post=1"
        )
        // Exact string above proves the decimal separator is "." (POSIX-pinned).
        XCTAssertFalse(line.contains("59,7"))
        XCTAssertEqual(FrameStats.sanitizeScene("shader/candle_choir.glsl"), "candle_choir")
        XCTAssertEqual(FrameStats.sanitizeScene(""), "unknown")
        let longName = "1234567890abcdefghij1234567890abcdefghij"
        let s = FrameStats.sanitizeScene(longName)
        XCTAssertEqual(s.count, 32)
        XCTAssertTrue(longName.hasPrefix(s))
    }
}
