// ABOUTME: Tests for the demo-PCM RemoteLog summarizer — one aggregated line per
// ABOUTME: ~30 s instead of the per-second Loki firehose.

import XCTest

final class DemoLogSummarizerTests: XCTestCase {
    func testNoSummaryBeforeIntervalElapses() {
        var summarizer = DemoLogSummarizer(interval: 30)
        for second in 0 ..< 30 {
            let summary = summarizer.add(rms: 0.1, samplesPerSecond: 96_000, at: TimeInterval(second))
            XCTAssertNil(summary, "no summary expected at t=\(second)")
        }
    }

    func testEmitsAggregateAtInterval() throws {
        var summarizer = DemoLogSummarizer(interval: 30)
        var emitted: DemoLogSummarizer.Summary?
        for second in 0 ... 30 {
            let rms = second == 7 ? 0.05 : (second == 21 ? 0.2 : 0.1)
            emitted = summarizer.add(rms: rms, samplesPerSecond: 96_000 + second, at: TimeInterval(second))
            if second < 30 { XCTAssertNil(emitted) }
        }
        let summary = try XCTUnwrap(emitted)
        XCTAssertEqual(summary.windows, 31)
        XCTAssertEqual(summary.minRMS, 0.05)
        XCTAssertEqual(summary.maxRMS, 0.2)
        XCTAssertEqual(summary.samplesPerSecond, 96_030, "last window's rate is reported")
        XCTAssertEqual(summary.avgRMS, (29 * 0.1 + 0.05 + 0.2) / 31, accuracy: 1e-9)
    }

    func testRestartsAggregationAfterEmit() throws {
        var summarizer = DemoLogSummarizer(interval: 30)
        for second in 0 ... 30 {
            _ = summarizer.add(rms: 0.5, samplesPerSecond: 1, at: TimeInterval(second))
        }
        // Next window starts a fresh interval: nothing for another 29 s…
        for second in 31 ..< 61 {
            XCTAssertNil(summarizer.add(rms: 0.1, samplesPerSecond: 2, at: TimeInterval(second)))
        }
        // …and the second summary contains only post-restart windows.
        let summary = try XCTUnwrap(summarizer.add(rms: 0.1, samplesPerSecond: 2, at: 61))
        XCTAssertEqual(summary.windows, 31)
        XCTAssertEqual(summary.maxRMS, 0.1)
    }

    func testGapsInPlaybackDoNotEmitEarly() {
        var summarizer = DemoLogSummarizer(interval: 30)
        XCTAssertNil(summarizer.add(rms: 0.1, samplesPerSecond: 1, at: 0))
        // A long silent gap then one window: interval elapsed since first fold.
        let summary = summarizer.add(rms: 0.3, samplesPerSecond: 1, at: 100)
        XCTAssertEqual(summary?.windows, 2)
    }
}
