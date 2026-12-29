// ABOUTME: Debug-only latency calibration — pure state machine, frame-counter stripe
// ABOUTME: encoding and `calib` log-line formatting. No GL/UIKit; in SpinVizTVLogicTests.
//
// Mirrors Android visualizer-core CalibrationState.kt (same vectors/thresholds):
//  - rising edge on u_beat crossing 0.99 (0 → ≥0.99);
//  - marker held for exactly 2 rendered frames;
//  - 200 ms cooldown between accepted edges;
//  - 8-bit frame counter stripe, MSB left;
//  - `calib t_tap=<ms> t_present=<ms> frame=<n> audio_latency_ms=<x|na>` (1 decimal).

import Foundation

/// Shared runtime config for the calibration mode (set by the GL views / audio).
/// `active` is true only in a DEBUG build launched with `-spinviz.calibration YES`.
enum CalibrationConfig {
    #if DEBUG
    /// True only in a DEBUG build launched with `-spinviz.calibration YES`
    /// (launch args land in UserDefaults' NSArgumentDomain).
    nonisolated(unsafe) static var active: Bool = UserDefaults.standard.bool(forKey: "spinviz.calibration")
    #else
    /// Release: calibration is compiled out (constant false — never reads UserDefaults).
    static let active: Bool = false
    #endif
    /// Monotonic time (`CACurrentMediaTime()` seconds → ms) of the latest beat snap.
    nonisolated(unsafe) static var tTapMs: Double = 0
    /// Platform-reported audio output latency (ms); `.nan` formats as `na`.
    nonisolated(unsafe) static var audioLatencyMs: Double = .nan

    private static let lock = NSLock()
    nonisolated(unsafe) private static var pendingTrigger = false
    nonisolated(unsafe) private static var prevBeat: Float = 0
    nonisolated(unsafe) private static var lastChunkTapMs: Double = 0
    nonisolated(unsafe) private static var hasFreshTap = false

    static func noteTap(_ tapMs: Double, triggerForNextFrame: Bool = false) {
        lock.lock()
        tTapMs = tapMs
        if triggerForNextFrame { pendingTrigger = true }
        lock.unlock()
    }

    /// Audio-thread hook (AudioTap): the PCM chunk containing an impulse/click was
    /// handed to the queue at `tapMs` (monotonic ms). Throttled to 150 ms so one
    /// click's packet burst counts once. No-op while calibration is inactive.
    static func noteAudioTap(_ tapMs: Double) {
        guard active else { return }
        lock.lock()
        if tapMs - lastChunkTapMs > 150 || tapMs < lastChunkTapMs {
            lastChunkTapMs = tapMs
            hasFreshTap = true
        }
        lock.unlock()
    }

    /// Analyzer-thread hook: on a rising edge of the raw beat crossing 0.99, stamp
    /// `t_tap` with the chunk-arrival time (or `nowMs` if stale) and latch a trigger
    /// for the next GL frame. No-op while calibration is inactive.
    static func observeAnalyzerBeat(_ beat: Float, nowMs: Double) {
        guard active else { return }
        lock.lock()
        if beat >= CalibrationState.edgeThreshold && prevBeat < CalibrationState.edgeThreshold {
            tTapMs = (nowMs - lastChunkTapMs >= 0 && nowMs - lastChunkTapMs < 500) ? lastChunkTapMs : nowMs
            pendingTrigger = true
        }
        prevBeat = beat
        lock.unlock()
    }

    /// projectM (no exposed analyzer beat): consume the freshest impulse arrival
    /// recorded by the audio tap. Returns its tap time (ms) exactly once, else nil.
    static func consumeTapArrival() -> Double? {
        lock.lock()
        defer { lock.unlock() }
        guard hasFreshTap else { return nil }
        hasFreshTap = false
        return lastChunkTapMs
    }

    /// Consume the synthetic trigger (projectM / no exposed beat analyzer).
    static func consumeTrigger() -> Bool {
        lock.lock()
        defer { lock.unlock() }
        let t = pendingTrigger
        pendingTrigger = false
        return t
    }

    static func reset() {
        #if DEBUG
        active = false
        #endif
        tTapMs = 0
        audioLatencyMs = .nan
        lock.lock()
        pendingTrigger = false
        prevBeat = 0
        lastChunkTapMs = 0
        hasFreshTap = false
        lock.unlock()
    }
}

/// Pure calibration state machine (Foundation only).
final class CalibrationState {
    struct Frame: Equatable {
        let markerOn: Bool
        /// 8 bits, MSB left (index 0 = bit 7).
        let stripe: [Int]
        let logLine: String?
        let frameIndex: Int
    }

    static let edgeThreshold: Float = 0.99
    static let holdFrames = 2
    static let cooldownMs: Double = 200.0
    static let logTag = "Calibration"

    private let enabledProvider: () -> Bool
    private var prevBeat: Float = 0
    private var holdFramesLeft = 0
    private var lastEdgeMs: Double = -.infinity
    private var wasEnabled = false

    init(enabledProvider: @escaping () -> Bool = { false }) {
        self.enabledProvider = enabledProvider
    }

    /// Feed one rendered frame. `nowMs` is the monotonic present time (same clock as
    /// `tTapMs`). Returns nil while disabled.
    func update(
        beat: Float,
        frameIndex: Int,
        nowMs: Double,
        tTapMs: Double,
        audioLatencyMs: Double? = nil
    ) -> Frame? {
        guard enabledProvider() else {
            reset()
            return nil
        }
        if !wasEnabled {
            prevBeat = 0
            holdFramesLeft = 0
            lastEdgeMs = -.infinity
            wasEnabled = true
        }
        let rising = prevBeat < Self.edgeThreshold && beat >= Self.edgeThreshold
        prevBeat = beat
        var logLine: String? = nil
        if rising && nowMs - lastEdgeMs >= Self.cooldownMs {
            lastEdgeMs = nowMs
            holdFramesLeft = Self.holdFrames
            logLine = Self.formatLogLine(
                tTapMs: tTapMs,
                tPresentMs: nowMs,
                frame: frameIndex,
                audioLatencyMs: audioLatencyMs
            )
        }
        let markerOn = holdFramesLeft > 0
        if holdFramesLeft > 0 { holdFramesLeft -= 1 }
        return Frame(
            markerOn: markerOn,
            stripe: Self.stripeBits(frameIndex: frameIndex),
            logLine: logLine,
            frameIndex: frameIndex
        )
    }

    func reset() {
        prevBeat = 0
        holdFramesLeft = 0
        lastEdgeMs = -.infinity
        wasEnabled = false
    }

    /// Debug-only gate: reachable only in DEBUG builds AND when requested by launch arg.
    static func enabled(debug: Bool, requested: Bool) -> Bool {
        debug && requested
    }

    /// Frame index modulo 256 as 8 bits, MSB left.
    static func stripeBits(frameIndex: Int) -> [Int] {
        let v = frameIndex & 0xFF
        return (0..<8).map { i in (v >> (7 - i)) & 1 }
    }

    /// `calib t_tap=<ms> t_present=<ms> frame=<n> audio_latency_ms=<x|na>`, 1 decimal.
    static func formatLogLine(
        tTapMs: Double,
        tPresentMs: Double,
        frame: Int,
        audioLatencyMs: Double?
    ) -> String {
        let lat: String
        if let a = audioLatencyMs, !a.isNaN {
            lat = String(format: "%.1f", locale: Locale(identifier: "en_US_POSIX"), a)
        } else {
            lat = "na"
        }
        return String(
            format: "calib t_tap=%.1f t_present=%.1f frame=%d audio_latency_ms=%@",
            locale: Locale(identifier: "en_US_POSIX"),
            tTapMs, tPresentMs, frame, lat
        )
    }
}
