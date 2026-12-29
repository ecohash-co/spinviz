import XCTest

final class CalibrationStateTests: XCTestCase {

    private func enabledState() -> CalibrationState {
        CalibrationState(enabledProvider: { true })
    }

    func testEnabledGateRejectsNonDebugBuilds() {
        XCTAssertFalse(CalibrationState.enabled(debug: false, requested: true))
        XCTAssertFalse(CalibrationState.enabled(debug: false, requested: false))
        XCTAssertFalse(CalibrationState.enabled(debug: true, requested: false))
        XCTAssertTrue(CalibrationState.enabled(debug: true, requested: true))
    }

    func testDisabledByDefault() {
        let state = CalibrationState()
        XCTAssertNil(state.update(beat: 1, frameIndex: 0, nowMs: 1000, tTapMs: 900))
        XCTAssertNil(state.update(beat: 1, frameIndex: 1, nowMs: 1200, tTapMs: 1100))
    }

    func testDisabledStateResetsWhenGatedOff() {
        var on = true
        let state = CalibrationState(enabledProvider: { on })
        let first = state.update(beat: 1, frameIndex: 0, nowMs: 1000, tTapMs: 990)
        XCTAssertNotNil(first)
        on = false
        XCTAssertNil(state.update(beat: 1, frameIndex: 1, nowMs: 1016, tTapMs: 1000))
        on = true
        let after = state.update(beat: 1, frameIndex: 2, nowMs: 1033, tTapMs: 1020)
        XCTAssertEqual(after?.markerOn, true)
        XCTAssertNotNil(after?.logLine)
    }

    func testRisingEdgeLightsMarkerForExactlyTwoFrames() {
        let state = enabledState()
        XCTAssertEqual(state.update(beat: 0, frameIndex: 0, nowMs: 900, tTapMs: 0)?.markerOn, false)
        let edge = state.update(beat: 1, frameIndex: 10, nowMs: 1000, tTapMs: 980)
        XCTAssertEqual(edge?.markerOn, true)
        XCTAssertNotNil(edge?.logLine)
        XCTAssertEqual(edge?.frameIndex, 10)
        let hold = state.update(beat: 1, frameIndex: 11, nowMs: 1016, tTapMs: 980)
        XCTAssertEqual(hold?.markerOn, true)
        XCTAssertNil(hold?.logLine)
        let off = state.update(beat: 0.5, frameIndex: 12, nowMs: 1033, tTapMs: 980)
        XCTAssertEqual(off?.markerOn, false)
        XCTAssertNil(off?.logLine)
    }

    func testNoEdgeWithoutCrossingThreshold() {
        let state = enabledState()
        _ = state.update(beat: 0, frameIndex: 0, nowMs: 1000, tTapMs: 0)
        let below = state.update(beat: 0.98, frameIndex: 1, nowMs: 1033, tTapMs: 1000)
        XCTAssertEqual(below?.markerOn, false)
        XCTAssertNil(below?.logLine)
        let high = state.update(beat: 1.0, frameIndex: 2, nowMs: 1066, tTapMs: 1040)
        XCTAssertEqual(high?.markerOn, true)
        let stillHigh = state.update(beat: 1.0, frameIndex: 3, nowMs: 1100, tTapMs: 1040)
        XCTAssertEqual(stillHigh?.markerOn, true)
        let after = state.update(beat: 1.0, frameIndex: 4, nowMs: 1133, tTapMs: 1040)
        XCTAssertEqual(after?.markerOn, false)
        XCTAssertNil(after?.logLine)
    }

    func testEdgeWithinCooldownIsIgnored() {
        let state = enabledState()
        let first = state.update(beat: 1, frameIndex: 0, nowMs: 1000, tTapMs: 980)
        XCTAssertNotNil(first?.logLine)
        _ = state.update(beat: 0.2, frameIndex: 1, nowMs: 1016, tTapMs: 980)
        let early = state.update(beat: 1, frameIndex: 2, nowMs: 1100, tTapMs: 1090)
        XCTAssertEqual(early?.markerOn, false)
        XCTAssertNil(early?.logLine)
        _ = state.update(beat: 0.2, frameIndex: 3, nowMs: 1150, tTapMs: 1090)
        let accepted = state.update(beat: 1, frameIndex: 4, nowMs: 1250, tTapMs: 1240)
        XCTAssertEqual(accepted?.markerOn, true)
        XCTAssertNotNil(accepted?.logLine)
        XCTAssertEqual(accepted?.frameIndex, 4)
    }

    func testFrameCounterStripeIsModulo256MSBLeft() {
        XCTAssertEqual(CalibrationState.stripeBits(frameIndex: 0), [0, 0, 0, 0, 0, 0, 0, 0])
        XCTAssertEqual(CalibrationState.stripeBits(frameIndex: 1), [0, 0, 0, 0, 0, 0, 0, 1])
        XCTAssertEqual(CalibrationState.stripeBits(frameIndex: 2), [0, 0, 0, 0, 0, 0, 1, 0])
        XCTAssertEqual(CalibrationState.stripeBits(frameIndex: 128), [1, 0, 0, 0, 0, 0, 0, 0])
        XCTAssertEqual(CalibrationState.stripeBits(frameIndex: 255), [1, 1, 1, 1, 1, 1, 1, 1])
        XCTAssertEqual(CalibrationState.stripeBits(frameIndex: 256), [0, 0, 0, 0, 0, 0, 0, 0])
        XCTAssertEqual(CalibrationState.stripeBits(frameIndex: 257), [0, 0, 0, 0, 0, 0, 0, 1])
        XCTAssertEqual(CalibrationState.stripeBits(frameIndex: 0x5A), [0, 1, 0, 1, 1, 0, 1, 0])
    }

    func testLogLineFormat() {
        XCTAssertEqual(
            CalibrationState.formatLogLine(tTapMs: 1000.0, tPresentMs: 1016.7, frame: 42, audioLatencyMs: 37.5),
            "calib t_tap=1000.0 t_present=1016.7 frame=42 audio_latency_ms=37.5"
        )
        XCTAssertEqual(
            CalibrationState.formatLogLine(tTapMs: 1000.0, tPresentMs: 1016.7, frame: 42, audioLatencyMs: nil),
            "calib t_tap=1000.0 t_present=1016.7 frame=42 audio_latency_ms=na"
        )
        XCTAssertEqual(
            CalibrationState.formatLogLine(tTapMs: 1000.0, tPresentMs: 1016.7, frame: 42, audioLatencyMs: .nan),
            "calib t_tap=1000.0 t_present=1016.7 frame=42 audio_latency_ms=na"
        )
        XCTAssertEqual(
            CalibrationState.formatLogLine(tTapMs: 0, tPresentMs: 0, frame: 0, audioLatencyMs: 0),
            "calib t_tap=0.0 t_present=0.0 frame=0 audio_latency_ms=0.0"
        )
    }

    func testLogLineCarriesTapAndPresentTimesFromAcceptedEdge() {
        let state = enabledState()
        let frame = state.update(
            beat: 1, frameIndex: 7, nowMs: 1234.56, tTapMs: 1200.24, audioLatencyMs: 12.34
        )
        XCTAssertEqual(
            frame?.logLine,
            "calib t_tap=1200.2 t_present=1234.6 frame=7 audio_latency_ms=12.3"
        )
        XCTAssertEqual(frame?.frameIndex, 7)
    }
}
