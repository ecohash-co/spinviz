// ABOUTME: Tests for Demo Mode's pure logic — the state machine (server stream always
// ABOUTME: wins, idempotent transitions) and the sample-format math (planar→interleaved
// ABOUTME: conversion, loudness-normalization gain) the audio engine relies on.

import XCTest

final class DemoStateMachineTests: XCTestCase {
    // MARK: - Start

    func testStartFromInactiveStartsEngine() {
        var m = DemoStateMachine()
        XCTAssertEqual(m.requestStart(), .startEngine)
        XCTAssertTrue(m.isActive)
        XCTAssertEqual(m.state, .playing)
    }

    func testStartIsIdempotent() {
        var m = DemoStateMachine()
        _ = m.requestStart()
        XCTAssertNil(m.requestStart(), "second start must not emit a duplicate effect")
    }

    // THE core invariant: the server always wins — demo can't even start while a real
    // Sendspin stream is active.
    func testStartRefusedWhileServerStreamActive() {
        var m = DemoStateMachine()
        XCTAssertNil(m.serverStreamChanged(active: true))
        XCTAssertNil(m.requestStart(), "demo must not start over a live server stream")
        XCTAssertFalse(m.isActive)
    }

    func testStartAllowedAgainAfterServerStreamEnds() {
        var m = DemoStateMachine()
        _ = m.serverStreamChanged(active: true)
        _ = m.serverStreamChanged(active: false)
        XCTAssertEqual(m.requestStart(), .startEngine)
    }

    // MARK: - Server takeover

    func testServerStreamStartStopsPlayingDemo() {
        var m = DemoStateMachine()
        _ = m.requestStart()
        XCTAssertEqual(m.serverStreamChanged(active: true), .stopEngine(.serverStreamStarted))
        XCTAssertFalse(m.isActive)
    }

    func testServerStreamStartStopsPausedDemoToo() {
        var m = DemoStateMachine()
        _ = m.requestStart()
        _ = m.togglePause()
        XCTAssertEqual(m.state, .paused)
        XCTAssertEqual(m.serverStreamChanged(active: true), .stopEngine(.serverStreamStarted))
        XCTAssertFalse(m.isActive)
    }

    func testServerStreamEndNeverAutoRestartsDemo() {
        var m = DemoStateMachine()
        _ = m.requestStart()
        _ = m.serverStreamChanged(active: true) // demo killed
        XCTAssertNil(m.serverStreamChanged(active: false), "stream end must not restart the demo")
        XCTAssertFalse(m.isActive)
    }

    func testServerStreamStartWhileInactiveEmitsNothing() {
        var m = DemoStateMachine()
        XCTAssertNil(m.serverStreamChanged(active: true))
        XCTAssertNil(m.serverStreamChanged(active: false))
    }

    // MARK: - Exit / pause / failure

    func testUserExitStopsEngine() {
        var m = DemoStateMachine()
        _ = m.requestStart()
        XCTAssertEqual(m.requestExit(), .stopEngine(.userExit))
        XCTAssertFalse(m.isActive)
    }

    func testExitWhileInactiveIsANoOp() {
        var m = DemoStateMachine()
        XCTAssertNil(m.requestExit())
    }

    func testTogglePauseCycles() {
        var m = DemoStateMachine()
        XCTAssertNil(m.togglePause(), "pause before start must no-op")
        _ = m.requestStart()
        XCTAssertEqual(m.togglePause(), .pauseEngine)
        XCTAssertEqual(m.state, .paused)
        XCTAssertTrue(m.isActive, "paused demo is still an active demo session")
        XCTAssertEqual(m.togglePause(), .resumeEngine)
        XCTAssertEqual(m.state, .playing)
    }

    func testEngineFailureDropsToInactive() {
        var m = DemoStateMachine()
        _ = m.requestStart()
        XCTAssertEqual(m.engineFailed(), .stopEngine(.engineFailure))
        XCTAssertFalse(m.isActive)
        XCTAssertNil(m.engineFailed(), "failure while inactive must no-op")
    }

    func testRestartAfterExit() {
        var m = DemoStateMachine()
        _ = m.requestStart()
        _ = m.requestExit()
        XCTAssertEqual(m.requestStart(), .startEngine, "demo must be restartable after exit")
    }
}

final class DemoAudioMathTests: XCTestCase {
    // MARK: - interleave (the network-path sample layout)

    func testInterleaveStereo() {
        let left: [Float] = [1, 2, 3]
        let right: [Float] = [10, 20, 30]
        XCTAssertEqual(
            DemoAudioMath.interleave([left, right], frameCount: 3),
            [1, 10, 2, 20, 3, 30],
            "must produce the frame-interleaved L R L R … layout PCMFrame.samples uses"
        )
    }

    func testInterleaveMonoIsPassthrough() {
        XCTAssertEqual(DemoAudioMath.interleave([[1, 2, 3]], frameCount: 3), [1, 2, 3])
    }

    func testInterleaveTruncatesToShortestChannel() {
        let out = DemoAudioMath.interleave([[1, 2, 3], [10, 20]], frameCount: 3)
        XCTAssertEqual(out, [1, 10, 2, 20], "must truncate to the shortest channel, never read past it")
    }

    func testInterleaveRespectsFrameCount() {
        XCTAssertEqual(DemoAudioMath.interleave([[1, 2, 3], [10, 20, 30]], frameCount: 2), [1, 10, 2, 20])
    }

    func testInterleaveEmptyInputs() {
        XCTAssertEqual(DemoAudioMath.interleave([], frameCount: 8), [])
        XCTAssertEqual(DemoAudioMath.interleave([[], []], frameCount: 8), [])
        XCTAssertEqual(DemoAudioMath.interleave([[1], [2]], frameCount: 0), [])
    }

    // MARK: - rms

    func testRMS() {
        XCTAssertEqual(DemoAudioMath.rms([0.5, -0.5, 0.5, -0.5]), 0.5, accuracy: 1e-6)
        XCTAssertEqual(DemoAudioMath.rms([]), 0)
    }

    // MARK: - normalizationGain (loudness normalization at load)

    func testQuietSourceIsBoostedToTarget() {
        // RMS 0.05 → gain 3 lands exactly on the 0.15 target (peak leaves headroom).
        let gain = DemoAudioMath.normalizationGain(sourceRMS: 0.05, sourcePeak: 0.2)
        XCTAssertEqual(gain, 3.0, accuracy: 1e-4)
    }

    func testLoudSourceIsAttenuated() {
        let gain = DemoAudioMath.normalizationGain(sourceRMS: 0.3, sourcePeak: 0.9)
        XCTAssertEqual(gain, 0.5, accuracy: 1e-4)
    }

    func testPeakCapPreventsClipping() {
        // RMS says ×3, but the peak of 0.5 only allows ×1.96 before hitting 0.98.
        let gain = DemoAudioMath.normalizationGain(sourceRMS: 0.05, sourcePeak: 0.5)
        XCTAssertEqual(gain, 0.98 / 0.5, accuracy: 1e-4)
        XCTAssertLessThanOrEqual(gain * 0.5, 0.98)
    }

    func testMaxGainClampForNearSilentSource() {
        let gain = DemoAudioMath.normalizationGain(sourceRMS: 0.001, sourcePeak: 0.004)
        XCTAssertLessThanOrEqual(gain, 8, "a near-silent file must not be blasted by a huge gain")
    }

    func testDegenerateInputsReturnUnityGain() {
        XCTAssertEqual(DemoAudioMath.normalizationGain(sourceRMS: 0, sourcePeak: 0), 1)
        XCTAssertEqual(DemoAudioMath.normalizationGain(sourceRMS: .nan, sourcePeak: 1), 1)
        XCTAssertEqual(DemoAudioMath.normalizationGain(sourceRMS: .infinity, sourcePeak: 1), 1)
    }
}
