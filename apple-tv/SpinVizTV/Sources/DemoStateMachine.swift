// ABOUTME: Pure logic for Demo Mode — the state machine deciding when the bundled
// ABOUTME: demo track may play (server stream ALWAYS wins), plus the sample-format
// ABOUTME: math (planar→interleaved, loudness-normalization gain) the engine uses.
//
// Foundation-only on purpose: compiled into SpinVizTVLogicTests so the transitions
// and the format handling are testable without AVFoundation or the app host.

import Foundation

/// The Demo Mode decision core. All inputs arrive as explicit events; every mutation
/// returns the side `Effect` the caller (DemoMode → DemoAudioEngine) must perform.
/// Invariants:
///   • A real Sendspin stream ALWAYS wins: demo can't start while one is active, and a
///     stream starting mid-demo stops the demo immediately.
///   • Idempotent: repeated starts/exits/stream events never emit duplicate effects.
struct DemoStateMachine: Equatable {
    enum State: Equatable { case inactive, playing, paused }

    /// Why the demo stopped — surfaced so the UI can toast the right message
    /// ("Demo ended" vs "Music Assistant is playing — demo ended").
    enum ExitReason: Equatable { case userExit, serverStreamStarted, engineFailure }

    /// The side effect the caller must perform after a transition.
    enum Effect: Equatable {
        case startEngine
        case pauseEngine
        case resumeEngine
        case stopEngine(ExitReason)
    }

    private(set) var state: State = .inactive
    /// Mirror of ConnectionModel.streamActive (between stream/start and stream/end).
    private(set) var serverStreamActive: Bool = false

    var isActive: Bool { state != .inactive }

    /// User pressed "Try the Visuals". Refused while a real stream is active (the
    /// server always wins) and while already active (idempotent).
    mutating func requestStart() -> Effect? {
        guard state == .inactive, !serverStreamActive else { return nil }
        state = .playing
        return .startEngine
    }

    /// User exited the demo (Menu/BACK on the clean screen, or the HUD button).
    mutating func requestExit() -> Effect? {
        guard state != .inactive else { return nil }
        state = .inactive
        return .stopEngine(.userExit)
    }

    /// Siri-Remote play/pause while in demo: toggle local playback.
    mutating func togglePause() -> Effect? {
        switch state {
        case .inactive: return nil
        case .playing: state = .paused; return .pauseEngine
        case .paused: state = .playing; return .resumeEngine
        }
    }

    /// ConnectionModel.streamActive changed. A stream STARTING kills the demo (even a
    /// paused one — the incoming audio owns the output); a stream ending never
    /// auto-restarts the demo (the user asks explicitly).
    mutating func serverStreamChanged(active: Bool) -> Effect? {
        serverStreamActive = active
        guard active, state != .inactive else { return nil }
        state = .inactive
        return .stopEngine(.serverStreamStarted)
    }

    /// The audio engine failed (missing resource, session error): drop to inactive so
    /// the UI never shows a "demo playing" state with no audio.
    mutating func engineFailed() -> Effect? {
        guard state != .inactive else { return nil }
        state = .inactive
        return .stopEngine(.engineFailure)
    }
}

/// Sample-format math for the demo engine, kept pure for tests.
enum DemoAudioMath {
    /// Interleave planar (per-channel) float PCM into the frame-interleaved layout
    /// `RealPCMBus`/projectM expect — the SAME shape the audio tap produces for network
    /// audio, so downstream handling is byte-identical to the Sendspin path. Truncates to
    /// the shortest channel; empty input yields [].
    static func interleave(_ channels: [[Float]], frameCount: Int) -> [Float] {
        guard !channels.isEmpty, frameCount > 0 else { return [] }
        let frames = min(frameCount, channels.map(\.count).min() ?? 0)
        guard frames > 0 else { return [] }
        if channels.count == 1 { return Array(channels[0].prefix(frames)) }
        var out = [Float](repeating: 0, count: frames * channels.count)
        for f in 0 ..< frames {
            let base = f * channels.count
            for c in 0 ..< channels.count {
                out[base + c] = channels[c][f]
            }
        }
        return out
    }

    /// RMS of a sample block (0 for empty input).
    static func rms(_ samples: [Float]) -> Float {
        guard !samples.isEmpty else { return 0 }
        var sum: Double = 0
        for s in samples { sum += Double(s) * Double(s) }
        return Float((sum / Double(samples.count)).squareRoot())
    }

    /// One-shot loudness-normalization gain applied to the decoded demo buffer at load
    /// (cheap: a single multiply pass). Targets the RMS real MA music lands at through
    /// this pipeline (~0.09–0.17), capped so the peak never clips and a near-silent or
    /// broken file can't be blasted by a huge gain. A zero/invalid RMS returns 1.
    static func normalizationGain(
        sourceRMS: Float,
        sourcePeak: Float,
        targetRMS: Float = 0.15,
        maxGain: Float = 8
    ) -> Float {
        guard sourceRMS > 0, sourceRMS.isFinite else { return 1 }
        var gain = targetRMS / sourceRMS
        if sourcePeak > 0, sourcePeak.isFinite {
            gain = min(gain, 0.98 / sourcePeak) // never push the peak into clipping
        }
        return max(0, min(gain, maxGain))
    }
}

/// Aggregates the per-second demo-PCM windows into one summary per ~30 s for
/// RemoteLog. The per-second cadence stays in the local NSLog for live
/// debugging, but shipping a Loki POST every second from every TestFlight
/// device is pure noise — one summary line carries the same signal. Pure and
/// caller-clocked for tests.
struct DemoLogSummarizer: Equatable {
    /// Seconds of per-second windows folded into one emitted summary.
    let interval: TimeInterval

    private var windowCount = 0
    private var rmsSum: Double = 0
    private var rmsMin: Double = .infinity
    private var rmsMax: Double = 0
    private var lastSamplesPerSecond = 0
    private var startedAt: TimeInterval?

    init(interval: TimeInterval = 30) {
        self.interval = interval
    }

    /// One emitted summary line's worth of aggregated windows.
    struct Summary: Equatable {
        let windows: Int
        let avgRMS: Double
        let minRMS: Double
        let maxRMS: Double
        let samplesPerSecond: Int
    }

    /// Fold in one per-second window; returns a Summary once `interval` has
    /// elapsed since the first folded window (then restarts the aggregation).
    mutating func add(rms: Double, samplesPerSecond: Int, at now: TimeInterval) -> Summary? {
        if startedAt == nil { startedAt = now }
        windowCount += 1
        rmsSum += rms
        rmsMin = min(rmsMin, rms)
        rmsMax = max(rmsMax, rms)
        lastSamplesPerSecond = samplesPerSecond

        guard let startedAt, now - startedAt >= interval else { return nil }
        let summary = Summary(
            windows: windowCount,
            avgRMS: rmsSum / Double(windowCount),
            minRMS: rmsMin,
            maxRMS: rmsMax,
            samplesPerSecond: lastSamplesPerSecond
        )
        self = DemoLogSummarizer(interval: interval)
        return summary
    }
}
