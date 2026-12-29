// ABOUTME: Thread-safe hand-off of server-computed visualizer features (visualizer@v1)
// ABOUTME: from the SendspinKit actor world to the projectM GL render loop.
//
// This is the group-synchronized-visuals feed. Music Assistant computes beat/downbeat +
// a display-binned spectrum + loudness SERVER-SIDE (once, for the whole speaker group) and
// pushes them as binary frames (types 16-21); SendspinKit decodes them into `VisualizerFrame`
// and ConnectionModel funnels each frame here. `ProjectMEngine.feedAudio()` reads the latest
// snapshot once per rendered frame and re-synthesizes a PCM waveform from it so projectM
// reacts to the SAME analysis every client in the group sees — visuals stay in lockstep, and
// the beat detection is exact (server-marked) rather than re-derived per client.
//
// It is intentionally *drop-friendly* and snapshot-based (like `RealPCMBus`): the render
// loop reads whatever is newest; a slow consumer just misses intermediate frames. When the
// server feed goes stale (`snapshot` returns nil), the engine falls back to the local
// decoded-PCM analysis, then to the synthetic idle pulse.

import Foundation
import SendspinKit

/// A coalesced snapshot of the latest server visualizer features, safe to hand to the
/// render thread. Values are normalized: spectrum/loudness in 0…1, `beatAgeSec` is the
/// time since the most recent server beat marker (nil if none is recent).
struct VisualizerFeatures: Sendable {
    /// Display-binned magnitudes, low→high frequency, each normalized to 0…1.
    var spectrum: [Float]
    /// Binning scale + range the server used, needed to map each bin to a centre frequency.
    var scale: SpectrumScale
    var fMin: Double
    var fMax: Double
    /// Overall loudness 0…1 (0 when the server hasn't sent a loudness frame yet).
    var loudness: Float
    /// Seconds since the most recent beat marker, or nil if no recent beat.
    var beatAgeSec: Double?
    /// Whether that most recent beat was a downbeat (bar boundary).
    var isDownbeat: Bool
}

/// Thread-safe latest-wins store for server visualizer features. Written from the
/// SendspinKit event actor (`ConnectionModel.handle`), read from the GL render thread.
final class VisualizerFeatureBus: @unchecked Sendable {
    static let shared = VisualizerFeatureBus()

    private let lock = NSLock()

    private var spectrumNorm: [Float] = []
    private var scale: SpectrumScale = .log
    private var fMin: Double = 40
    private var fMax: Double = 16_000
    private var loudnessNorm: Float = 0

    /// Reference-clock instants of the newest beat and of any frame at all.
    private var lastBeatAt: TimeInterval = 0
    private var lastBeatWasDownbeat = false
    private var lastSpectrumAt: TimeInterval = 0

    /// A beat older than this is no longer "recent" and stops contributing a transient.
    private let beatWindowSec: Double = 0.18

    /// Merge one raw server frame. On the v1 wire each binary frame carries exactly one
    /// feature type, so this updates only the fields that frame populated. Upstream hands
    /// over the raw payload (`VisualizerFrame.data`), so the u16 big-endian decode lives here.
    ///
    /// Payload shapes (Sendspin visualizer spec):
    /// - `.spectrum`: `n_disp_bins` × u16 BE magnitudes
    /// - `.loudness`: one u16 BE level
    /// - `.beat`: one byte, bit 0 = downbeat
    /// - `.peak` / `.fPeak`: not consumed by the resynthesis (the fork parsed them but the
    ///   projectM feed never used them)
    func ingest(_ type: VisualizerType, data: Data, scale: SpectrumScale, fMin: Int, fMax: Int) {
        let now = Date().timeIntervalSinceReferenceDate
        switch type {
        case .spectrum:
            let bins = data.withUnsafeBytes { raw -> [UInt16] in
                let usable = data.count / 2
                guard usable > 0, let base = raw.baseAddress else { return [] }
                let src = base.assumingMemoryBound(to: UInt16.self)
                var out = [UInt16](repeating: 0, count: usable)
                for i in 0 ..< usable { out[i] = UInt16(bigEndian: src[i]) }
                return out
            }
            guard !bins.isEmpty else { return }
            lock.lock()
            // Raw wire values are u16 (0…65535); normalize to 0…1.
            spectrumNorm = bins.map { Float($0) / 65_535 }
            self.scale = scale
            self.fMin = Double(fMin)
            self.fMax = Double(fMax)
            lastSpectrumAt = now
            lock.unlock()

        case .loudness:
            guard data.count >= 2 else { return }
            let raw = data.withUnsafeBytes { $0.loadUnaligned(as: UInt16.self) }
            lock.lock()
            loudnessNorm = Float(UInt16(bigEndian: raw)) / 65_535
            lock.unlock()

        case .beat:
            guard let flags = data.first else { return }
            lock.lock()
            lastBeatAt = now
            lastBeatWasDownbeat = flags & 0x01 != 0
            lock.unlock()

        case .peak, .fPeak:
            break
        }
    }

    /// The freshest features, or nil when no server spectrum has arrived within
    /// `stalenessSec` (the caller then falls back to local decoded PCM). Gated on a
    /// non-empty spectrum so an idle/absent visualizer stream cleanly yields the fallback.
    func snapshot(stalenessSec: TimeInterval = 0.4) -> VisualizerFeatures? {
        lock.lock()
        defer { lock.unlock() }
        let now = Date().timeIntervalSinceReferenceDate
        guard !spectrumNorm.isEmpty, now - lastSpectrumAt <= stalenessSec else { return nil }
        let beatAge = lastBeatAt > 0 ? now - lastBeatAt : nil
        return VisualizerFeatures(
            spectrum: spectrumNorm,
            scale: scale,
            fMin: fMin,
            fMax: fMax,
            loudness: loudnessNorm,
            beatAgeSec: (beatAge.map { $0 <= beatWindowSec ? $0 : nil }) ?? nil,
            isDownbeat: lastBeatWasDownbeat
        )
    }

    /// Drop all state (on disconnect/retry) so a stale spectrum never bleeds across sessions.
    func reset() {
        lock.lock()
        spectrumNorm = []
        loudnessNorm = 0
        lastBeatAt = 0
        lastSpectrumAt = 0
        lastBeatWasDownbeat = false
        lock.unlock()
    }
}
