// ABOUTME: Thin Swift wrapper around the libprojectM C handle: lifecycle, preset
// ABOUTME: loading/cycling, texture path, PCM feed, and per-frame render.
// All calls must run with the GL context current (the caller guarantees this).

import Foundation
import OpenGLES
import QuartzCore
import CProjectM
import SendspinKit

/// Thread-safe hand-off of decoded real-audio PCM from the SendspinKit actor world
/// to the projectM GL render loop.
///
/// `ConnectionModel` pushes decoded interleaved float frames in (off the render
/// thread); `ProjectMEngine.feedAudio()` drains them once per rendered frame (on the
/// GL thread). It is intentionally drop-friendly: a bounded FIFO discards the oldest
/// samples if the visualizer ever falls behind, so audio delivery never blocks.
///
/// When real audio stops flowing (paused/idle/silence), `drain` returns `nil` after a
/// short staleness window, which lets the engine fall back to the synthetic feed so an
/// idle screen keeps animating.
final class RealPCMBus: @unchecked Sendable {
    static let shared = RealPCMBus()

    private let lock = NSLock()
    private var samples: [Float] = []
    private var channels: Int = 2
    /// Negotiated stream sample rate (updated by the audio tap; 48 kHz for demo/no-stream).
    private var sampleRate: Int = 48_000
    private var lastPushAt: TimeInterval = 0
    /// Hard cap on buffered interleaved samples (~0.5 s of 48 kHz stereo). Bounds
    /// memory if the render loop stalls; oldest samples are dropped past this.
    private let maxSamples = 48_000

    /// Per-second audio diagnostics accumulated by the producers (the audio tap runs on
    /// the audio thread, so the counters live under the same lock as the sample queue).
    struct Stats: Sendable {
        var buffers: Int = 0
        var samples: Int = 0
        var channels: Int = 0
        var sampleRate: Int = 0
        var rms: Float = 0
    }

    private var stats = Stats()
    private var sumSquares: Double = 0

    init() {
        // Reserve once so appends never reallocate (the tap can run on the audio thread).
        samples.reserveCapacity(maxSamples)
    }

    /// Push newly decoded interleaved float PCM. Safe to call from any thread.
    func push(_ newSamples: [Float], channelCount: Int, sampleRate: Int = 0) {
        guard !newSamples.isEmpty else { return }
        newSamples.withUnsafeBufferPointer {
            push(samples: $0, channelCount: channelCount, sampleRate: sampleRate)
        }
    }

    /// Push interleaved float PCM from a borrowed buffer, accumulating diagnostics.
    /// Never allocates: `process()` on the audio thread uses this.
    func push(samples newSamples: UnsafeBufferPointer<Float>, channelCount: Int, sampleRate: Int = 0) {
        guard let base = newSamples.baseAddress, newSamples.count > 0 else { return }
        lock.lock()
        defer { lock.unlock() }
        channels = max(1, channelCount)
        if sampleRate > 0 { self.sampleRate = sampleRate }
        if samples.count + newSamples.count > maxSamples {
            let overflow = samples.count + newSamples.count - maxSamples
            if overflow >= samples.count {
                samples.removeAll(keepingCapacity: true)
            } else {
                samples.removeFirst(overflow)
            }
        }
        samples.append(contentsOf: UnsafeBufferPointer(start: base, count: newSamples.count))
        lastPushAt = Date().timeIntervalSinceReferenceDate

        stats.buffers += 1
        stats.samples += newSamples.count
        stats.channels = channels
        if sampleRate > 0 { stats.sampleRate = sampleRate }
        for value in newSamples { sumSquares += Double(value) * Double(value) }
        stats.rms = stats.samples > 0
            ? Float((sumSquares / Double(stats.samples)).squareRoot())
            : 0
    }

    /// Take the diagnostics accumulated since the last call and reset them.
    func consumeStats() -> Stats {
        lock.lock()
        defer { lock.unlock() }
        let out = stats
        stats = Stats()
        sumSquares = 0
        return out
    }

    /// Result of a render-thread drain. 60 fps ticks often find an empty bus
    /// between 20 ms Opus frames — that is idle, not silence.
    enum Drain: Sendable {
        case samples([Float], channels: Int, sampleRate: Int)
        /// Last push was recent; nothing queued this tick. Keep last analysis.
        case idle
        /// No audio for `stalenessSec`. Decay / synthetic idle is appropriate.
        case stale
    }

    /// Drain pending interleaved samples.
    func drain(stalenessSec: TimeInterval = 0.25) -> Drain {
        lock.lock()
        defer { lock.unlock() }
        let now = Date().timeIntervalSinceReferenceDate
        if lastPushAt == 0 || now - lastPushAt > stalenessSec {
            samples.removeAll(keepingCapacity: true)
            return .stale
        }
        if samples.isEmpty { return .idle }
        let out = samples
        samples.removeAll(keepingCapacity: true)
        return .samples(out, channels: channels, sampleRate: sampleRate)
    }
}

/// Audio-thread tap onto SendspinKit's `PlayerConfiguration.processCallback`.
///
/// Upstream exposes no decoded-PCM async stream, so the local visualizer feed is taken from
/// the final PCM buffer handed to AudioQueue (full-scale, before volume/mute). The callback
/// runs on the audio thread, so this only does two things: convert into a preallocated
/// scratch buffer and hand a borrowed slice to `RealPCMBus` (also preallocated). No
/// allocation, and the only lock is `RealPCMBus`'s short critical section — the same shape
/// upstream's own `fillBuffer` already uses on this thread.
final class AudioTap: @unchecked Sendable {
    /// Interleaved float conversion target. AudioQueue callbacks for one queue are serial.
    private var scratch = [Float](repeating: 0, count: 32_768)

    func process(_ buffer: UnsafeMutableRawBufferPointer, _ format: AudioFormatSpec) {
        guard let base = buffer.baseAddress, buffer.count > 0 else { return }
        // AudioPlayer decodes everything except 16/32-bit PCM passthrough into Int32.
        let isInt16 = format.codec == .pcm && format.bitDepth == 16
        let sampleCount = buffer.count / (isInt16 ? 2 : 4)
        guard sampleCount > 0 else { return }

        let channels = max(1, format.channels)
        let usable = min(sampleCount, scratch.count) / channels * channels
        guard usable > 0 else { return }

        var peak: Float = 0
        scratch.withUnsafeMutableBufferPointer { out in
            guard let dest = out.baseAddress else { return }
            if isInt16 {
                let src = base.assumingMemoryBound(to: Int16.self)
                for i in 0 ..< usable {
                    let v = Float(src[i]) / 32_768
                    dest[i] = v
                    peak = max(peak, abs(v))
                }
            } else {
                let src = base.assumingMemoryBound(to: Int32.self)
                for i in 0 ..< usable {
                    let v = Float(src[i]) / 2_147_483_648
                    dest[i] = v
                    peak = max(peak, abs(v))
                }
            }
        }
        // AudioQueue refills with memset-zero padding whenever no PCM is queued. Pushing
        // that would keep `RealPCMBus` permanently "fresh" and starve the idle/synthetic
        // fallback, so exact digital silence is not forwarded (real decoded audio is never
        // all-zero across a whole buffer in practice).
        guard peak > 0 else { return }
        // Debug-only latency calibration: a decoded buffer above ~-20 dBFS marks the
        // arrival time of a click/impulse (projectM has no exposed analyzer beat).
        if CalibrationConfig.active && peak > 0.1 {
            CalibrationConfig.noteAudioTap(CACurrentMediaTime() * 1000.0)
        }
        scratch.withUnsafeBufferPointer { out in
            RealPCMBus.shared.push(
                samples: UnsafeBufferPointer(rebasing: out[0 ..< usable]),
                channelCount: channels,
                sampleRate: format.sampleRate
            )
        }
    }
}

// projectM log callback → NSLog so we can see WHY create/render fails.
private func projectMLog(_ message: UnsafePointer<CChar>?,
                        _ level: projectm_log_level,
                        _ userData: UnsafeMutableRawPointer?) {
    guard let message = message else { return }
    NSLog("[projectM/lib] (\(level.rawValue)) \(String(cString: message))")
}

// GL function-pointer resolver for projectM's GLAD loader. projectM's built-in
// default resolver can't find the GLES entry points on tvOS, so we supply one
// that pulls them out of the already-linked OpenGLES.framework via the dynamic
// linker (RTLD_DEFAULT searches all loaded images in the process).
//
// The rebuilt engine (patches/tvos-gles30.patch) gates on native GLES 3.0 and
// probes the EAGL context itself, so every symbol — including glGetString /
// glGetIntegerv — now resolves straight to the real driver. No app-side spoof.
private func projectMGLLoader(_ name: UnsafePointer<CChar>?,
                             _ userData: UnsafeMutableRawPointer?) -> UnsafeMutableRawPointer? {
    guard let name = name else { return nil }
    // RTLD_DEFAULT == (void*)-2 on Darwin.
    let rtldDefault = UnsafeMutableRawPointer(bitPattern: -2)
    return dlsym(rtldDefault, name)
}

// projectM only reports preset-load failures via this callback (projectm_load_preset_file
// itself is fire-and-forget) — without it a bad preset just silently falls back to
// projectM's idle "M" logo with nothing logged anywhere. No per-instance state needed
// (RemoteLog is a singleton), so this mirrors projectMLog above: a stateless free
// function registered with user_data = nil.
private func projectMPresetSwitchFailed(_ presetFilename: UnsafePointer<CChar>?,
                                       _ message: UnsafePointer<CChar>?,
                                       _ userData: UnsafeMutableRawPointer?) {
    let name = presetFilename.map { (String(cString: $0) as NSString).lastPathComponent } ?? "?"
    let reason = message.map { String(cString: $0) } ?? "?"
    RemoteLog.shared.log("preset switch FAILED: \(name) — \(reason)", level: "error", category: "preset")
}

final class ProjectMEngine {
    private var handle: projectm_handle?
    private var feeder = SyntheticPcmFeeder()
    private var pcmScratch = [Float](repeating: 0, count: 2048)

    // MARK: - Server-visualizer resynthesis state (visualizer@v1)

    /// Persistent per-bin oscillator phases for re-synthesizing PCM from the server's
    /// display-binned spectrum. Kept across frames so the sinusoids stay phase-continuous
    /// (no per-frame clicks); resized whenever the negotiated bin count changes.
    private var oscPhases: [Double] = []
    /// Phase of the low-frequency "thump" oscillator that renders a server beat marker as a
    /// bass transient so projectM's own beat detector fires exactly on the server's beat.
    private var thumpPhase: Double = 0
    /// Synthesis sample rate. projectM FFTs whatever PCM we hand it; generating at a fixed
    /// 44.1 kHz maps the server's Hz-denominated bin frequencies onto projectM's analysis
    /// bands the same way its real-audio path does.
    private let synthSampleRate: Double = 44_100

    private(set) var presetPaths: [String] = []
    private(set) var currentIndex: Int = 0
    private var lastSwitch = Date()
    /// Seconds between automatic preset switches; nil = hold the current preset forever
    /// (shuffle Off). GL-thread state — mutated only via the command queue.
    private var autoAdvanceInterval: TimeInterval? = 15
    /// Random-walk auto-advance (shuffle Vibe/All) vs. sequential. GL-thread state.
    private var advanceRandomly = false

    /// Name (filename) of the preset currently displayed, for diagnostics/UI.
    var currentPresetName: String {
        guard presetPaths.indices.contains(currentIndex) else { return "—" }
        return (presetPaths[currentIndex] as NSString).lastPathComponent
    }

    /// Full path of the preset currently displayed (nil before a playlist loads).
    var currentPresetPath: String? {
        guard presetPaths.indices.contains(currentIndex) else { return nil }
        return presetPaths[currentIndex]
    }

    var isReady: Bool { handle != nil }

    /// Comfort policy for projectM: reduceMotion forces the CALM mapping
    /// (beat sensitivity 1.0 × 0.35 = 0.35, PCM gain 0.6). Defaults identity.
    /// GL-thread state — mutated only by the queued `.setComfort` command.
    private var comfort = ComfortSettings.off

    /// Queue a comfort change; `drainCommands()` applies it on the render tick with
    /// the GL context current (the C API must never be called off that thread).
    func setComfort(_ settings: ComfortSettings) {
        enqueue(.setComfort(settings))
    }

    /// Scale PCM amplitude in place for the comfort PCM gain (identity = no-op).
    private func applyComfortGain(_ samples: inout [Float], count: Int) {
        let gain = comfort.projectmPcmGain
        guard gain != 1.0 else { return }
        let n = min(count, samples.count)
        for i in 0..<n { samples[i] *= gain }
    }

    /// Creates the projectM instance. Requires a current GL context.
    func start(width: Int, height: Int) {
        guard handle == nil else { return }

        // Surface projectM warnings/errors (shader compile failures, etc.).
        let ver = glGetString(GLenum(GL_VERSION)).map { String(cString: $0) } ?? "nil"
        NSLog("[ProjectM] real GL_VERSION=\(ver) (engine gates on native GLES 3.0 — no app-side spoof)")
        projectm_set_log_callback(projectMLog, false, nil)
        projectm_set_log_level(PROJECTM_LOG_LEVEL_WARN, false)

        guard let h = projectm_create_with_opengl_load_proc(projectMGLLoader, nil) else {
            NSLog("[ProjectM] projectm_create() returned NULL — GL context not usable")
            RemoteLog.shared.log("projectM create FAILED — GL context not usable (GL_VERSION=\(ver))",
                                 level: "error", category: "visuals")
            return
        }
        handle = h
        projectm_set_preset_switch_failed_event_callback(h, projectMPresetSwitchFailed, nil)

        projectm_set_window_size(h, width, height)
        projectm_set_fps(h, 60)
        // Device-tier mesh (see DeviceTier.swift): Apple TV HD keeps 32x24, every
        // 4K model + unknown-future defaults get 48x36 (Android HIGH parity).
        let model = DeviceTier.currentModel
        let mesh = DeviceTier.meshSize(forModel: model)
        projectm_set_mesh_size(h, mesh.width, mesh.height)
        projectm_set_aspect_correction(h, true)
        projectm_set_preset_duration(h, autoAdvanceInterval ?? 86_400)
        projectm_set_soft_cut_duration(h, 2.5)
        projectm_set_hard_cut_enabled(h, false)
        projectm_set_beat_sensitivity(h, comfort.projectmBeatSensitivity)

        configureTextures(h)
        // The playlist is injected by the UI (VibeState → command queue) rather than
        // scanned here: the first `.setPlaylist` normally lands in the same render tick
        // via drainCommands(). If it arrived while GL was still coming up, load it now.
        if !presetPaths.isEmpty {
            load(index: min(currentIndex, presetPaths.count - 1), smooth: false)
        } else {
            NSLog("[ProjectM] awaiting playlist — rendering idle preset")
        }

        var major: Int32 = 0, minor: Int32 = 0, patch: Int32 = 0
        projectm_get_version_components(&major, &minor, &patch)
        NSLog("[ProjectM] engine started: v\(major).\(minor).\(patch), \(presetPaths.count) presets, \(width)x\(height), mesh=\(mesh.width)x\(mesh.height) (model=\(model))")
        RemoteLog.shared.log(
            "projectM started — v\(major).\(minor).\(patch), presets=\(presetPaths.count), size=\(width)x\(height), GL_VERSION=\(ver)",
            level: "info", category: "visuals"
        )
        RemoteLog.shared.log(
            "mesh tier: \(mesh.width)x\(mesh.height) (model=\(model))",
            level: "info", category: "visuals"
        )
    }

    private func configureTextures(_ h: projectm_handle) {
        guard let dir = Bundle.main.resourceURL?.appendingPathComponent("textures", isDirectory: true),
              FileManager.default.fileExists(atPath: dir.path) else {
            NSLog("[ProjectM] no bundled textures directory")
            return
        }
        let path = dir.path
        path.withCString { cstr in
            var paths: [UnsafePointer<CChar>?] = [cstr]
            paths.withUnsafeMutableBufferPointer { buf in
                projectm_set_texture_search_paths(h, buf.baseAddress, 1)
            }
        }
    }

    private func load(index: Int, smooth: Bool) {
        guard let h = handle, presetPaths.indices.contains(index) else { return }
        currentIndex = index
        // Logged BEFORE the call so Loki shows attempt -> (optional) failure pairs —
        // projectm_load_preset_file itself never returns success/failure.
        RemoteLog.shared.log("preset: loading \(currentPresetName)", level: "info", category: "preset")
        presetPaths[index].withCString { projectm_load_preset_file(h, $0, smooth) }
        lastSwitch = Date()
        NSLog("[ProjectM] loaded preset [\(index)] \(currentPresetName)")
        RemoteLog.shared.log("preset -> [\(index)] \(currentPresetName)", level: "info", category: "visuals")
    }

    func advancePresetIfDue() {
        guard !presetPaths.isEmpty, let interval = autoAdvanceInterval else { return }
        if Date().timeIntervalSince(lastSwitch) >= interval {
            load(index: nextAutoIndex(), smooth: true)
        }
    }

    /// Next index for the auto-cycle: a random OTHER preset while shuffling (Android
    /// parity: projectM shuffle=true for Vibe/All), sequential otherwise.
    private func nextAutoIndex() -> Int {
        let n = presetPaths.count
        guard n > 1 else { return currentIndex }
        if advanceRandomly {
            var idx = Int.random(in: 0 ..< (n - 1))
            if idx >= currentIndex { idx += 1 } // uniform over the n-1 others
            return idx
        }
        return (currentIndex + 1) % n
    }

    // MARK: - Manual preset commands

    /// A user/UI-requested change. Enqueued off the render thread (from the remote
    /// handler or the Vibes browser) and applied on the render thread in `drainCommands()`.
    enum PresetCommand {
        case next, previous
        /// Jump to an index within the current playlist (the Vibes browser rows are
        /// index-aligned with the playlist by construction).
        case jump(Int)
        /// Replace the playlist. `jumpTo` non-nil loads that index immediately; nil
        /// keeps the currently-displayed preset when it survives into the new playlist
        /// (shuffle-mode flips), else falls back to index 0.
        case setPlaylist([String], jumpTo: Int?)
        /// Reconfigure the auto-cycle: interval seconds (nil = hold forever) + random walk.
        case setAutoAdvance(TimeInterval?, random: Bool)
        /// Apply the comfort policy (beat sensitivity); queued from Settings/lifecycle
        /// updates so `projectm_set_beat_sensitivity` runs on the GL thread.
        case setComfort(ComfortSettings)
    }

    private let cmdLock = NSLock()
    private var pendingCommands: [PresetCommand] = []
    /// Cap so button-mashing can't backlog; drop the oldest past this.
    private let maxPendingCommands = 8

    /// Enqueue a manual preset change from any thread.
    func enqueue(_ command: PresetCommand) {
        cmdLock.lock()
        if pendingCommands.count >= maxPendingCommands { pendingCommands.removeFirst() }
        pendingCommands.append(command)
        cmdLock.unlock()
    }

    /// Soft-cut duration for blended preset transitions (Issue 5). 0 → hard cut.
    var softCutSeconds: Double = 0.65 {
        didSet {
            if let h = handle {
                projectm_set_soft_cut_duration(h, max(0.05, softCutSeconds))
            }
        }
    }
    /// When true, loads use hard cut (instant switch).
    var preferHardCut: Bool = false

    /// Apply any queued preset/playlist changes. MUST be called from the render tick with
    /// the GL context current. Soft-cut by default (Issue 5); hard-cut only when
    /// `preferHardCut` is set. `load()` resets `lastSwitch`, so the auto-cycle restarts cleanly.
    func drainCommands() {
        cmdLock.lock()
        let cmds = pendingCommands
        pendingCommands.removeAll(keepingCapacity: true)
        cmdLock.unlock()

        guard !cmds.isEmpty else { return }
        // Coalesce: walk the commands accumulating the final target index, then load once.
        var target: Int? = nil
        for cmd in cmds {
            let n = presetPaths.count
            switch cmd {
            case .next:
                guard n > 0 else { continue }
                target = ((target ?? currentIndex) + 1) % n
            case .previous:
                guard n > 0 else { continue }
                target = ((target ?? currentIndex) - 1 + n) % n
            case .jump(let index):
                guard n > 0 else { continue }
                target = min(max(0, index), n - 1)
            case .setPlaylist(let paths, let jumpTo):
                let displayedPath = currentPresetPath
                presetPaths = paths
                if let jumpTo {
                    target = paths.isEmpty ? nil : min(max(0, jumpTo), paths.count - 1)
                } else if let displayedPath, let keep = paths.firstIndex(of: displayedPath) {
                    // The on-screen preset survives into the new playlist (e.g. a
                    // shuffle-mode flip): keep showing it, just remap the index.
                    currentIndex = keep
                    target = nil
                } else {
                    currentIndex = 0
                    target = paths.isEmpty ? nil : 0
                }
            case .setAutoAdvance(let interval, let random):
                autoAdvanceInterval = interval
                advanceRandomly = random
                // Mirror into projectM so preset-internal `progress` pacing matches
                // (Android applyShuffleSettings does the same; 86400 ≈ never).
                if let h = handle { projectm_set_preset_duration(h, interval ?? 86_400) }
            case .setComfort(let settings):
                comfort = settings
                if let h = handle {
                    projectm_set_beat_sensitivity(h, settings.projectmBeatSensitivity)
                }
            }
        }
        if let target, presetPaths.indices.contains(target) {
            load(index: target, smooth: !preferHardCut)
        }
    }

    /// Feed one frame's worth of PCM to projectM. Priority:
    ///   1. SERVER visualizer@v1 features (`VisualizerFeatureBus`) — group-synchronized
    ///      beat/downbeat + spectrum, re-synthesized into PCM so every client in the group
    ///      reacts identically. This is the differentiator.
    ///   2. REAL decoded audio (`RealPCMBus`, the local SendspinKit PCM tap) — the fallback
    ///      whenever the server feed is stale/absent (e.g. server produced no visualizer
    ///      stream); still perfectly reactive, just locally analyzed.
    ///   3. Synthetic 128 BPM pulse — so an idle screen keeps animating.
    func feedAudio() {
        guard let h = handle else { return }

        // (1) Server-computed features, re-synthesized to PCM.
        if let features = VisualizerFeatureBus.shared.snapshot(),
           synthesizeServerFeatures(features, into: &pcmScratch, count: 735) {
            applyComfortGain(&pcmScratch, count: 735)
            pcmScratch.withUnsafeBufferPointer { buf in
                projectm_pcm_add_float(h, buf.baseAddress, 735, PROJECTM_MONO)
            }
            return
        }

        // (2) Local decoded audio.
        switch RealPCMBus.shared.drain() {
        case .samples(let samples, let channelCount, _):
            let ch = max(1, channelCount)
            let perChannel = UInt32(samples.count / ch)
            if perChannel > 0 {
                let channels: projectm_channels = ch >= 2 ? PROJECTM_STEREO : PROJECTM_MONO
                if comfort.projectmPcmGain != 1.0 {
                    var scaled = samples
                    applyComfortGain(&scaled, count: scaled.count)
                    scaled.withUnsafeBufferPointer { buf in
                        projectm_pcm_add_float(h, buf.baseAddress, perChannel, channels)
                    }
                } else {
                    samples.withUnsafeBufferPointer { buf in
                        projectm_pcm_add_float(h, buf.baseAddress, perChannel, channels)
                    }
                }
                return
            }
        case .idle:
            return
        case .stale:
            break
        }

        // (3) Fallback: synthetic pulse (~real-time chunk at 60 fps).
        let count = 736 // 44100 / 60 ≈ real-time so the 128 BPM kick keeps tempo
        feeder.fill(into: &pcmScratch, count: count)
        applyComfortGain(&pcmScratch, count: count)
        pcmScratch.withUnsafeBufferPointer { buf in
            projectm_pcm_add_float(h, buf.baseAddress, UInt32(count), PROJECTM_MONO)
        }
    }

    /// Re-synthesize a mono PCM frame from the server's display-binned spectrum plus a beat
    /// transient, writing `count` samples into `buffer`. Additive: each spectrum bin becomes
    /// a phase-continuous cosine at the bin's centre frequency, weighted by its magnitude; a
    /// recent server beat adds a decaying ~55 Hz bass thump (louder on a downbeat) so
    /// projectM's beat detector triggers on the server's marker. Returns false when there is
    /// nothing to synthesize (empty spectrum), so the caller falls through to local PCM.
    private func synthesizeServerFeatures(_ f: VisualizerFeatures,
                                          into buffer: inout [Float],
                                          count: Int) -> Bool {
        let bins = f.spectrum
        let n = bins.count
        guard n > 0, count > 0, count <= buffer.count else { return false }

        if oscPhases.count != n { oscPhases = [Double](repeating: 0, count: n) }

        // Per-bin angular increment for its centre frequency (constant within this frame).
        var incr = [Double](repeating: 0, count: n)
        for i in 0 ..< n {
            let frac = (Double(i) + 0.5) / Double(n)
            let freq = Self.binCentreHz(frac, scale: f.scale, fMin: f.fMin, fMax: f.fMax)
            incr[i] = 2 * .pi * freq / synthSampleRate
        }
        // Normalize the additive sum so a full-scale spectrum stays within [-1, 1].
        let norm = 0.85 / Double(n).squareRoot()

        // Beat transient: decays over the beat window, stronger on a downbeat.
        var beatGain = 0.0
        if let age = f.beatAgeSec {
            let env = max(0, 1 - age / 0.18)
            beatGain = 0.5 * env * (f.isDownbeat ? 1.0 : 0.6)
        }
        let thumpIncr = 2 * .pi * 55.0 / synthSampleRate

        for s in 0 ..< count {
            var sample = 0.0
            for i in 0 ..< n {
                oscPhases[i] += incr[i]
                sample += Double(bins[i]) * cos(oscPhases[i])
            }
            sample *= norm
            if beatGain > 0 {
                thumpPhase += thumpIncr
                sample += beatGain * sin(thumpPhase)
            }
            buffer[s] = Float(max(-1, min(1, sample)))
        }
        return true
    }

    /// Centre frequency (Hz) of the display bin at normalized position `frac` (0…1), for the
    /// negotiated binning scale. Mirrors aiosendspin's spectrum binning so the resynthesized
    /// energy lands where the server put it.
    private static func binCentreHz(_ frac: Double, scale: SpectrumScale, fMin: Double, fMax: Double) -> Double {
        switch scale {
        case .lin:
            return fMin + (fMax - fMin) * frac
        case .log:
            let lo = max(1, fMin)
            return lo * pow(fMax / lo, frac)
        case .mel:
            let melMin = 2595 * log10(1 + fMin / 700)
            let melMax = 2595 * log10(1 + fMax / 700)
            let m = melMin + (melMax - melMin) * frac
            return 700 * (pow(10, m / 2595) - 1)
        }
    }

    func setWindowSize(width: Int, height: Int) {
        guard let h = handle else { return }
        projectm_set_window_size(h, width, height)
    }

    /// Renders projectM's output directly into the given framebuffer object.
    /// tvOS/iOS has no usable default framebuffer 0, so the plain render_frame()
    /// (which targets FBO 0) draws to nowhere — render_frame_fbo targets ours.
    func renderFrame(intoFBO fbo: GLuint) {
        guard let h = handle else { return }
        projectm_opengl_render_frame_fbo(h, fbo)
    }

    deinit {
        if let h = handle { projectm_destroy(h) }
    }
}
