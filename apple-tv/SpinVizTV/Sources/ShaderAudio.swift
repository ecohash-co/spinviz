// ABOUTME: Drain RealPCMBus, 1024-point vDSP FFT, band/energy/beat uniforms for the
// ABOUTME: cinematic GLSL engine. Thread-safe snapshot; call `tick()` from the shader GL loop.

import Accelerate
import Foundation
import QuartzCore

/// Audio analysis for cinematic shaders. Only `tick()` while the shader display-link
/// is running — `RealPCMBus` is a single-consumer drain shared with projectM.
final class ShaderAudio: @unchecked Sendable {
    static let shared = ShaderAudio()

    static let fftSize = 1024
    static let magCount = 512

    struct Snapshot: Sendable {
        var bass: Float = 0
        var mid: Float = 0
        var treble: Float = 0
        var energy: Float = 0
        var beat: Float = 0
        var tempo: Float = 0
        var slowEnergy: Float = 0
        var phrase: Float = 0
        var fftMagnitudes: [Float] = [Float](repeating: 0, count: ShaderAudio.magCount)
        var waveform: [Float] = [Float](repeating: 0, count: ShaderAudio.fftSize)
        /// Analysis-rate features for the fluid engine (rig-calibrated chain —
        /// see FluidAudioAnalyzer). Cinematic scenes keep using the fields above.
        var fluid: FluidAudioFeatures = FluidAudioFeatures()
    }

    private let lock = NSLock()
    private var published = Snapshot()

    private let fftSize = ShaderAudio.fftSize
    private let magCount = ShaderAudio.magCount
    private let log2n: vDSP_Length = 10
    private var fftSetup: FFTSetup?
    private var window: [Float]
    private var ring: [Float]
    private var ringWrite = 0
    private var accumulated = 0
    private var windowed: [Float]
    private var waveformScratch: [Float]
    private var realp: [Float]
    private var imagp: [Float]
    private var magScratch: [Float]
    /// Negotiated stream rate from `RealPCMBus` (48 kHz fallback for demo/no-stream).
    private var sampleRate: Float = 48_000

    private var smoothBass: Float = 0
    private var smoothMid: Float = 0
    private var smoothTreble: Float = 0
    private var smoothEnergy: Float = 0
    private var beat: Float = 0
    private var slowEnvelope: Float = 0
    private var lastBeatAt: TimeInterval = 0
    private var lastStaleTickAt: TimeInterval = 0
    private var slowEnergy: Float = 0
    private var phrase: Float = 0
    /// Comfort policy — main-thread writer (setComfort), audio/GL readers
    /// under `lock` in the ingest path; identity when both toggles are OFF.
    private var comfort = ComfortSettings.off
    private var rawBeat: Float = 0

    // Fluid-engine feature chain, fed the same magnitude spectrum at analysis
    // rate. magScale 0.5: vDSP_fft_zrip output is 2× the mathematical DFT, and
    // the fluid conditioner gains are calibrated to the rig's |DFT|/512 chain.
    private let fluidAnalyzer = FluidAudioAnalyzer(magScale: 0.5)

    private init() {
        window = [Float](repeating: 0, count: ShaderAudio.fftSize)
        vDSP_hann_window(&window, vDSP_Length(ShaderAudio.fftSize), Int32(vDSP_HANN_DENORM))
        ring = [Float](repeating: 0, count: ShaderAudio.fftSize)
        windowed = [Float](repeating: 0, count: ShaderAudio.fftSize)
        waveformScratch = [Float](repeating: 0, count: ShaderAudio.fftSize)
        realp = [Float](repeating: 0, count: ShaderAudio.magCount)
        imagp = [Float](repeating: 0, count: ShaderAudio.magCount)
        magScratch = [Float](repeating: 0, count: ShaderAudio.magCount)
        fftSetup = vDSP_create_fftsetup(log2n, FFTRadix(kFFTRadix2))
    }

    deinit {
        if let fftSetup { vDSP_destroy_fftsetup(fftSetup) }
    }

    func snapshot() -> Snapshot {
        lock.lock()
        defer { lock.unlock() }
        return published
    }

    /// Update the comfort policy (idempotent; identity when OFF).
    func setComfort(_ settings: ComfortSettings) {
        lock.lock()
        comfort = settings
        fluidAnalyzer.setComfort(settings)
        lock.unlock()
    }

    /// Drain pending PCM and refresh the published snapshot. Call from the shader tick.
    func tick() {
        switch RealPCMBus.shared.drain() {
        case .samples(let samples, let channels, let rate):
            lock.lock()
            lastStaleTickAt = 0
            if rate > 0 {
                sampleRate = Float(rate)
                fluidAnalyzer.setSampleRate(Float(rate))
            }
            ingestUnlocked(interleaved: samples, channels: channels)
            lock.unlock()
        case .idle:
            // 60 fps vs ~50 Opus frames/s: most ticks have nothing new. Do not
            // decay — that was the 8–10 s visual freeze whenever a PCM hole
            // or an empty tick looked like silence.
            break
        case .stale:
            lock.lock()
            // Stale ticks arrive at display-link cadence; decay by real elapsed
            // time so a paused/idle tail has the same half-life at 30 and 60 Hz.
            let now = Date().timeIntervalSinceReferenceDate
            let dt = lastStaleTickAt == 0 ? ShaderAudioLogic.beatAnchorDt
                : Float(now - lastStaleTickAt)
            lastStaleTickAt = now
            let decayed = ShaderAudioLogic.decayTowardSilence(
                slowEnergy: slowEnergy, phrase: phrase, beat: rawBeat, dt: dt,
                decayScale: comfort.beatDecayScale)
            rawBeat = decayed.beat
            slowEnergy = decayed.slowEnergy
            phrase = decayed.phrase
            beat = decayed.beat * comfort.beatAmplitudeScale
            fluidAnalyzer.decayTowardSilence(dt: dt)
            publishUnlocked()
            lock.unlock()
        }
    }

    private func ingestUnlocked(interleaved: [Float], channels: Int) {
        let ch = max(1, channels)
        let frames = interleaved.count / ch
        guard frames > 0 else { return }
        for f in 0..<frames {
            let sample: Float
            if ch == 1 {
                sample = interleaved[f]
            } else {
                sample = ShaderAudioLogic.mixStereo(
                    left: interleaved[f * ch],
                    right: interleaved[f * ch + 1]
                )
            }
            ring[ringWrite] = sample
            ringWrite += 1
            if ringWrite == fftSize { ringWrite = 0 }
            accumulated += 1
            if accumulated >= fftSize {
                accumulated = 0
                analyzeUnlocked()
            }
        }
    }

    private func analyzeUnlocked() {
        for i in 0..<fftSize {
            let sample = ring[(ringWrite + i) % fftSize]
            waveformScratch[i] = sample
            windowed[i] = sample * window[i]
        }

        var rms: Float = 0
        vDSP_rmsqv(waveformScratch, 1, &rms, vDSP_Length(fftSize))

        if let setup = fftSetup {
            for i in 0..<magCount {
                realp[i] = windowed[i * 2]
                imagp[i] = windowed[i * 2 + 1]
            }
            realp.withUnsafeMutableBufferPointer { rPtr in
                imagp.withUnsafeMutableBufferPointer { iPtr in
                    magScratch.withUnsafeMutableBufferPointer { mPtr in
                        guard let r = rPtr.baseAddress,
                              let im = iPtr.baseAddress,
                              let mags = mPtr.baseAddress else { return }
                        var split = DSPSplitComplex(realp: r, imagp: im)
                        vDSP_fft_zrip(setup, &split, 1, log2n, FFTDirection(kFFTDirection_Forward))
                        vDSP_zvabs(&split, 1, mags, 1, vDSP_Length(magCount))
                    }
                }
            }
            var scale: Float = 1.0 / Float(magCount)
            vDSP_vsmul(magScratch, 1, &scale, &magScratch, 1, vDSP_Length(magCount))
            var lo: Float = 0
            var hi: Float = 1
            vDSP_vclip(magScratch, 1, &lo, &hi, &magScratch, 1, vDSP_Length(magCount))
        }

        let binHz = sampleRate / Float(fftSize)
        let bassEnd = max(1, min(magCount, Int(250 / binHz)))
        let midEnd = max(bassEnd, min(magCount, Int(4000 / binHz)))
        let rawBass = bandMean(0, bassEnd)
        let rawMid = bandMean(bassEnd, midEnd)
        let rawTreble = bandMean(midEnd, magCount)
        let rawEnergy = ShaderAudioLogic.clamp01(rms)

        smoothBass = ShaderAudioLogic.ema(smoothBass, rawBass)
        smoothMid = ShaderAudioLogic.ema(smoothMid, rawMid)
        smoothTreble = ShaderAudioLogic.ema(smoothTreble, rawTreble)
        smoothEnergy = ShaderAudioLogic.ema(smoothEnergy, rawEnergy)

        slowEnvelope += 0.05 * (smoothBass - slowEnvelope)
        let now = Date().timeIntervalSinceReferenceDate
        if smoothBass > 1.4 * slowEnvelope, slowEnvelope > 0.01, now - lastBeatAt > comfort.beatCooldown {
            rawBeat = 1
            lastBeatAt = now
        } else {
            // Each analyze() consumes exactly one FFT hop (1024 samples) of audio
            // time, so the hop duration is the exact decay dt regardless of tick rate.
            let hopDt = Float(fftSize) / sampleRate
            rawBeat = ShaderAudioLogic.decayBeat(rawBeat, dt: hopDt, decayScale: comfort.beatDecayScale)
        }
        // Delivered beat is amplitude-scaled; the internal rawBeat stays 0..1 so
        // fluid's rising-edge detector still sees every beat.
        beat = rawBeat * comfort.beatAmplitudeScale
        // Debug-only latency calibration: beat edge → t_tap (monotonic ms).
        if CalibrationConfig.active {
            CalibrationConfig.observeAnalyzerBeat(rawBeat, nowMs: CACurrentMediaTime() * 1000.0)
        }

        slowEnergy = ShaderAudioLogic.ema(
            slowEnergy, smoothEnergy, alpha: ShaderAudioLogic.slowEnergyAlpha)
        phrase = ShaderAudioLogic.ema(
            phrase,
            ShaderAudioLogic.phraseTarget(energy: smoothEnergy, bass: smoothBass),
            alpha: ShaderAudioLogic.phraseAlpha
        )

        fluidAnalyzer.ingest(mags: magScratch, time: now)

        publishUnlocked()
    }

    /// Publish a consistent snapshot. Array assignment is CoW (same as the v1 path).
    private func publishUnlocked() {
        published = Snapshot(
            bass: ShaderAudioLogic.clamp01(smoothBass),
            mid: ShaderAudioLogic.clamp01(smoothMid),
            treble: ShaderAudioLogic.clamp01(smoothTreble),
            energy: ShaderAudioLogic.clamp01(smoothEnergy),
            beat: beat,
            tempo: 0,
            slowEnergy: ShaderAudioLogic.clamp01(slowEnergy),
            phrase: ShaderAudioLogic.clamp01(phrase),
            fftMagnitudes: magScratch,
            waveform: waveformScratch,
            fluid: fluidAnalyzer.features
        )
    }

    private func bandMean(_ from: Int, _ to: Int) -> Float {
        guard from < to else { return 0 }
        var sum: Float = 0
        for i in from..<to { sum += magScratch[i] }
        return sum / Float(to - from)
    }
}
