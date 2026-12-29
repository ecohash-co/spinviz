// ABOUTME: Demo Mode — plays the bundled DemoTrack.m4a locally (AVAudioEngine) and
// ABOUTME: feeds its PCM into the SAME RealPCMBus tap the Sendspin network path uses,
// ABOUTME: so the full product (reactive visuals, HUD, Vibes) works with no server.
//
// Why this exists: App Review has no Music Assistant server, and a store user's first
// launch shouldn't be a dead "searching…" screen. Demo Mode routes a bundled
// instrumental to BOTH the speaker and the visualizer ingestion point:
//
//   AVAudioFile (DemoTrack.m4a, loudness-normalized at load)
//     └─ AVAudioPlayerNode ── seamless .loops buffer ──► mainMixer ──► speaker
//            └─ installTap: planar float32 → DemoAudioMath.interleave →
//               RealPCMBus.shared.push(...)   ← the same bus ConnectionModel's audio tap
//                                               feeds from real playback
//
// ProjectMEngine.feedAudio() then drains RealPCMBus exactly as it does for a live MA
// stream (the server visualizer@v1 feed is absent in demo, so the real-PCM branch wins),
// making the visuals behave identically to real playback.
//
// Demo NEVER touches ConnectionModel: discovery/reconnect keep running underneath, and
// the DemoStateMachine guarantees a real Sendspin stream always wins (stream/start
// stops the demo; see ContentView's .onChange(of: model.streamActive) wiring).

import Foundation
import Observation
import AVFAudio

/// UI-facing Demo Mode model: owns the pure state machine and performs its effects on
/// the audio engine. Main-actor because the UI drives it; the engine's tap callback
/// stays off-actor and only touches thread-safe sinks (RealPCMBus, its own lock).
@MainActor
@Observable
final class DemoMode {
    private var machine = DemoStateMachine()
    private let engine = DemoAudioEngine()

    /// Published mirrors of the machine, so SwiftUI observation works without
    /// exposing the mutable machine itself.
    private(set) var isActive = false
    private(set) var isPaused = false
    /// Why the last demo session ended (drives the right toast).
    private(set) var lastExitReason: DemoStateMachine.ExitReason?

    /// User pressed "Try the Visuals (Demo)".
    func requestStart() {
        perform(machine.requestStart())
    }

    /// User exited (Menu/BACK on the clean screen, or the HUD button).
    func requestExit() {
        perform(machine.requestExit())
    }

    /// Siri-Remote play/pause while in demo.
    func togglePause() {
        perform(machine.togglePause())
    }

    /// Wired from ContentView's .onChange(of: model.streamActive). A real Sendspin
    /// stream starting stops the demo (server always wins); its end does nothing.
    func serverStreamChanged(active: Bool) {
        perform(machine.serverStreamChanged(active: active))
    }

    private func perform(_ effect: DemoStateMachine.Effect?) {
        guard let effect else { return }
        switch effect {
        case .startEngine:
            lastExitReason = nil
            do {
                try engine.start()
                RemoteLog.shared.log("demo mode started — bundled track playing", level: "info", category: "demo")
            } catch {
                RemoteLog.shared.log(
                    "demo engine failed to start: \(error.localizedDescription)",
                    level: "error", category: "demo"
                )
                perform(machine.engineFailed())
                syncMirrors()
                return
            }
        case .pauseEngine:
            engine.pause()
        case .resumeEngine:
            engine.resume()
        case let .stopEngine(reason):
            lastExitReason = reason
            // On a server takeover keep the shared AVAudioSession active — the incoming
            // Sendspin stream needs it; deactivating would race its AudioQueue start.
            engine.stop(deactivateSession: reason != .serverStreamStarted)
            RemoteLog.shared.log("demo mode stopped — reason=\(reason)", level: "info", category: "demo")
        }
        syncMirrors()
    }

    private func syncMirrors() {
        isActive = machine.isActive
        isPaused = machine.state == .paused
    }
}

/// The playback half: decode the bundled track once, loudness-normalize it in place,
/// loop it seamlessly through AVAudioEngine, and mirror every rendered buffer into
/// RealPCMBus. Not actor-isolated: all control calls come from the main actor, while
/// the render tap runs on Core Audio's thread and touches only thread-safe state.
final class DemoAudioEngine {
    /// Single well-named bundle resource. Swapping in the real track ("Let's Get Live —
    /// SpinViz Demo Track") = replace this one file; loudness is re-normalized at load.
    static let resourceName = "DemoTrack"
    static let resourceExtension = "m4a"

    /// True while the demo engine is rendering. Read by NowPlayingCoordinator so its
    /// connection-driven session teardown never yanks the session out from under the
    /// demo (the coordinator is a ConnectionModel observer and knows nothing else
    /// about demo mode). Lock-boxed so the shared static is Sendable under Swift 6
    /// strict concurrency (reads/writes happen on main today, but keep it formally safe).
    private final class LockedFlag: @unchecked Sendable {
        private let lock = NSLock()
        private var value = false
        func get() -> Bool { lock.lock(); defer { lock.unlock() }; return value }
        func set(_ newValue: Bool) { lock.lock(); value = newValue; lock.unlock() }
    }
    private static let runningFlag = LockedFlag()
    static var isEngineRunning: Bool { runningFlag.get() }
    private static func setRunning(_ value: Bool) { runningFlag.set(value) }

    private let engine = AVAudioEngine()
    private let player = AVAudioPlayerNode()
    private var loopBuffer: AVAudioPCMBuffer?

    // Per-second RMS logging state, touched ONLY from the tap thread.
    private let tapStats = TapStats()

    enum DemoAudioError: LocalizedError {
        case resourceMissing
        case bufferAllocationFailed

        var errorDescription: String? {
            switch self {
            case .resourceMissing:
                return "\(DemoAudioEngine.resourceName).\(DemoAudioEngine.resourceExtension) is not in the app bundle"
            case .bufferAllocationFailed:
                return "could not allocate the demo PCM buffer"
            }
        }
    }

    /// Decode + normalize + start looping playback with the visualizer tap installed.
    /// Idempotent: a second start while running is a no-op.
    func start() throws {
        guard !Self.isEngineRunning else { return }

        let buffer = try loadedLoopBuffer()

        // The session category (.playback) is configured once by NowPlayingCoordinator;
        // activation here is idempotent with its stream-start activation.
        try? AVAudioSession.sharedInstance().setActive(true)

        engine.attach(player)
        engine.connect(player, to: engine.mainMixerNode, format: buffer.format)

        // Tap the PLAYER node (pre-mixer): exactly what the demo track renders, at the
        // file's own sample rate/channel count — the same facts the network tap reports.
        let format = buffer.format
        player.removeTap(onBus: 0)
        player.installTap(onBus: 0, bufferSize: 1024, format: format) { [tapStats] tapBuffer, _ in
            Self.forwardToVisualizer(tapBuffer, stats: tapStats)
        }

        engine.prepare()
        try engine.start()

        // .loops re-queues the same decoded buffer with zero gap — a seamless loop
        // (the AAC priming/remainder frames were already trimmed by AVAudioFile).
        player.scheduleBuffer(buffer, at: nil, options: .loops)
        player.play()
        Self.setRunning(true)

        let seconds = Double(buffer.frameLength) / format.sampleRate
        RemoteLog.shared.log(
            String(format: "demo engine started — %.1fs loop · %dch @%.0fHz",
                   seconds, format.channelCount, format.sampleRate),
            level: "info", category: "demo"
        )
    }

    func pause() {
        guard Self.isEngineRunning else { return }
        player.pause()
        engine.pause()
    }

    func resume() {
        guard Self.isEngineRunning else { return }
        do {
            try engine.start()
            player.play()
        } catch {
            RemoteLog.shared.log(
                "demo engine resume failed: \(error.localizedDescription)",
                level: "error", category: "demo"
            )
        }
    }

    /// Stop and tear down. `deactivateSession` is false on a server takeover so the
    /// incoming real stream inherits the active session.
    func stop(deactivateSession: Bool) {
        guard Self.isEngineRunning else { return }
        Self.setRunning(false)
        player.removeTap(onBus: 0)
        player.stop()
        engine.stop()
        engine.detach(player)
        if deactivateSession {
            try? AVAudioSession.sharedInstance().setActive(false, options: [.notifyOthersOnDeactivation])
        }
    }

    // MARK: - Decode + normalize

    /// Decode the bundled track fully into one PCM buffer (float32, the file's native
    /// layout) and loudness-normalize it in place. Cached after the first load.
    private func loadedLoopBuffer() throws -> AVAudioPCMBuffer {
        if let loopBuffer { return loopBuffer }

        guard let url = Bundle.main.url(
            forResource: Self.resourceName, withExtension: Self.resourceExtension
        ) else { throw DemoAudioError.resourceMissing }

        let file = try AVAudioFile(forReading: url)
        let frameCount = AVAudioFrameCount(file.length)
        guard frameCount > 0,
              let buffer = AVAudioPCMBuffer(pcmFormat: file.processingFormat, frameCapacity: frameCount)
        else { throw DemoAudioError.bufferAllocationFailed }
        try file.read(into: buffer)

        normalizeLoudness(buffer)
        loopBuffer = buffer
        return buffer
    }

    /// One cheap pass: measure RMS+peak across all channels, then scale every sample by
    /// `DemoAudioMath.normalizationGain` so any swapped-in track lands at the loudness
    /// real MA streams produce through this pipeline (and never clips).
    private func normalizeLoudness(_ buffer: AVAudioPCMBuffer) {
        guard let data = buffer.floatChannelData else { return }
        let channels = Int(buffer.format.channelCount)
        let frames = Int(buffer.frameLength)
        guard channels > 0, frames > 0 else { return }

        var sum: Double = 0
        var peak: Float = 0
        for c in 0 ..< channels {
            let ch = data[c]
            for f in 0 ..< frames {
                let s = ch[f]
                sum += Double(s) * Double(s)
                peak = max(peak, abs(s))
            }
        }
        let rms = Float((sum / Double(channels * frames)).squareRoot())
        let gain = DemoAudioMath.normalizationGain(sourceRMS: rms, sourcePeak: peak)
        if abs(gain - 1) > 0.01 {
            for c in 0 ..< channels {
                let ch = data[c]
                for f in 0 ..< frames { ch[f] *= gain }
            }
        }
        RemoteLog.shared.log(
            String(format: "demo track normalized — sourceRMS=%.4f peak=%.3f gain=%.2f", rms, peak, gain),
            level: "info", category: "demo"
        )
    }

    // MARK: - Visualizer tap (Core Audio render thread)

    /// Per-second RMS accounting for the demo feed, mirroring ConnectionModel's network
    /// PCM logging so sim/TestFlight verification can prove "visuals react to demo audio"
    /// from the same style of log line.
    private final class TapStats: @unchecked Sendable {
        private let lock = NSLock()
        private var sumSquares: Double = 0
        private var sampleCount = 0
        private var windowStart = Date().timeIntervalSinceReferenceDate
        private var remoteSummarizer = DemoLogSummarizer()

        /// Fold one per-second window into the ~30 s RemoteLog summary. The
        /// per-second line stays local (NSLog); Loki gets one line per interval.
        func summarizeForRemote(rms: Double, samples: Int) -> DemoLogSummarizer.Summary? {
            lock.lock()
            defer { lock.unlock() }
            return remoteSummarizer.add(
                rms: rms, samplesPerSecond: samples,
                at: Date().timeIntervalSinceReferenceDate
            )
        }

        /// Accumulate; returns (rms, samplesPerSec) once per second, else nil.
        func accumulate(_ samples: [Float]) -> (rms: Double, samples: Int)? {
            lock.lock()
            defer { lock.unlock() }
            for s in samples { sumSquares += Double(s) * Double(s) }
            sampleCount += samples.count
            let now = Date().timeIntervalSinceReferenceDate
            guard now - windowStart >= 1.0, sampleCount > 0 else { return nil }
            let rms = (sumSquares / Double(sampleCount)).squareRoot()
            let n = sampleCount
            sumSquares = 0
            sampleCount = 0
            windowStart = now
            return (rms, n)
        }
    }

    /// Convert one rendered planar buffer to the interleaved layout the network path
    /// produces and push it into the SAME ingestion point (`RealPCMBus.shared.push`).
    private static func forwardToVisualizer(_ buffer: AVAudioPCMBuffer, stats: TapStats) {
        guard let data = buffer.floatChannelData else { return }
        let channelCount = Int(buffer.format.channelCount)
        let frames = Int(buffer.frameLength)
        guard channelCount > 0, frames > 0 else { return }

        var planar: [[Float]] = []
        planar.reserveCapacity(channelCount)
        for c in 0 ..< channelCount {
            planar.append([Float](UnsafeBufferPointer(start: data[c], count: frames)))
        }
        let interleaved = DemoAudioMath.interleave(planar, frameCount: frames)
        RealPCMBus.shared.push(
            interleaved, channelCount: channelCount,
            sampleRate: Int(buffer.format.sampleRate.rounded())
        )

        if let window = stats.accumulate(interleaved) {
            NSLog("[SpinViz] demo PCM: %d samples/s · %dch @%.0fHz · RMS=%.4f",
                  window.samples, channelCount, buffer.format.sampleRate, window.rms)
            // Loki gets ONE summary line per ~30 s, not the per-second firehose —
            // a TestFlight device POSTing every second is noise, not signal.
            if let summary = stats.summarizeForRemote(rms: window.rms, samples: window.samples) {
                RemoteLog.shared.log(
                    String(format: "demo PCM summary — %d windows · %d samp/s · %dch @%.0fHz · RMS avg=%.4f min=%.4f max=%.4f",
                           summary.windows, summary.samplesPerSecond, channelCount,
                           buffer.format.sampleRate, summary.avgRMS, summary.minRMS, summary.maxRMS),
                    level: "debug", category: "demo"
                )
            }
        }
    }
}
