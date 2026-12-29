// ABOUTME: Analysis-rate audio features for the fluid conductor — rig-faithful port
// ABOUTME: of the post-FFT chain in scripts/gen5-fluid/harness/fluid_gate.cpp (AudioSim).
//
// The fluid engine's conditioner gains (FP.gain_*) were MEASURED on the gpu-rig rig
// against the Android-faithful analysis chain (design doc §3.1): band means of
// |DFT|/512 magnitudes, EMA α 0.3, slowEnergy α 0.015, phrase α 0.002, the
// 64-frame-history BeatDetector, plus the two derived features (log-normalized
// spectral centroid, self-normalized spectral flux). ShaderAudio's own envelopes
// serve the cinematic scenes and differ (RMS energy, different beat detector),
// so the fluid engine gets THIS analyzer, fed the same magnitude spectrum at the
// same analysis cadence (~46.9 Hz).
//
// magScale: ShaderAudio's vDSP_fft_zrip magnitudes are scaled 1/512 but zrip's
// packed-real output is 2× the mathematical DFT, so tvOS passes magScale 0.5 to
// land on the rig's |DFT|/512 calibration.
//
// Pure Foundation — no Accelerate, no GL — so it runs in SpinVizTVLogicTests.

import Foundation
import QuartzCore

struct FluidAudioFeatures: Sendable {
    var energy: Float = 0      // spectral mean (rig rawEnergy chain), EMA 0.3
    var bass: Float = 0        // 20–250 Hz band mean, EMA 0.3
    var mid: Float = 0         // 250–4000 Hz
    var treble: Float = 0      // 4000–16000 Hz
    var slowEnergy: Float = 0  // α 0.015 of energy
    var phrase: Float = 0      // α 0.002 of clamp01(0.6·energy + 0.4·bass)
    var beat: Float = 0        // snaps to 1, time-based decay (ShaderAudioLogic.decayBeat)
    var rawBeat: Float = 0     // unscaled internal beat (comfort keeps peaks at 1.0 for edges)
    var centroid: Float = 0.3  // log-normalized 80 Hz–8 kHz, EMA 0.1
    var fluxRatio: Float = 0   // flux EMA / its own slow running mean
}

final class FluidAudioAnalyzer {
    static let magCount = 512

    private(set) var features = FluidAudioFeatures()

    /// Comfort policy — identity when both toggles are OFF (api parity with ShaderAudio).
    private var comfort = ComfortSettings.off
    /// Unscaled internal beat (peak 1.0); `features.beat` is comfort-amplitude-scaled.
    private var rawBeat: Float = 0

    private let magScale: Float
    private var sampleRate: Float
    private var binHz: Float { sampleRate / 1024.0 }
    private var prevMags = [Float](repeating: 0, count: FluidAudioAnalyzer.magCount)

    // Beat detector state (rig AudioSim.beatProcess: 64-frame bass history,
    // 1.4× adaptive threshold, 0.2 s cooldown, time-based decay shared with
    // ShaderAudioLogic: anchor 0.85 per 1/30 s → half-life 142.2 ms).
    private var energyHistory = [Float](repeating: 0, count: 64)
    private var histPos = 0
    private var histFilled = 0
    private var lastBeatTime: Double = -1e9
    private var lastIngestTime: Double = -1e9

    // Derived-feature state.
    private var fluxEma: Float = 0
    private var fluxMean: Float = 0

    init(magScale: Float = 1.0, sampleRate: Float = 48_000) {
        self.magScale = magScale
        self.sampleRate = sampleRate
    }

    /// Mono sample rate for frequency-bin mapping (called from the analysis consumer).
    func setSampleRate(_ rate: Float) {
        guard rate > 0 else { return }
        sampleRate = rate
    }

    /// One analysis frame: `mags` is the 512-bin magnitude spectrum (ShaderAudio's
    /// magScratch), `time` a monotonic-enough clock for the beat cooldown.
    func ingest(mags rawMags: [Float], time: Double) {
        var totalEnergy: Float = 0
        var mags = [Float](repeating: 0, count: Self.magCount)
        let n = min(rawMags.count, Self.magCount)
        for i in 0..<n {
            let m = rawMags[i] * magScale
            mags[i] = min(m, 1)
            totalEnergy += m
        }

        var bassEnd = Int(250.0 / binHz)
        if bassEnd < 1 { bassEnd = 1 }
        if bassEnd > Self.magCount { bassEnd = Self.magCount }
        var midEnd = Int(4000.0 / binHz)
        if midEnd < bassEnd { midEnd = bassEnd }
        if midEnd > Self.magCount { midEnd = Self.magCount }
        var trebEnd = Int(16000.0 / binHz)
        if trebEnd < midEnd { trebEnd = midEnd }
        if trebEnd > Self.magCount { trebEnd = Self.magCount }

        let rawBass = bandMean(mags, 0, bassEnd)
        let rawMid = bandMean(mags, bassEnd, midEnd)
        let rawTreble = bandMean(mags, midEnd, trebEnd)
        let rawEnergy = totalEnergy / Float(Self.magCount)

        let alpha: Float = 0.3
        features.bass += alpha * (rawBass - features.bass)
        features.mid += alpha * (rawMid - features.mid)
        features.treble += alpha * (rawTreble - features.treble)
        features.energy += alpha * (rawEnergy - features.energy)

        features.slowEnergy += 0.015 * (features.energy - features.slowEnergy)
        var phraseTarget = 0.6 * features.energy + 0.4 * features.bass
        if phraseTarget > 1 { phraseTarget = 1 }
        features.phrase += 0.002 * (phraseTarget - features.phrase)

        // --- beat (rig cadence note: the rig calls this per rendered frame at
        // 30 fps; here it runs per analysis frame at ~46.9 Hz — the adaptive
        // window is ~1.4 s instead of ~2.1 s, the threshold/cooldown identical).
        let bass = features.bass
        energyHistory[histPos] = bass
        histPos = (histPos + 1) % 64
        if histFilled < 64 { histFilled += 1 }
        var sum: Float = 0
        for i in 0..<histFilled { sum += energyHistory[i] }
        let avg = sum / Float(histFilled)
        let dt = Float(time - lastIngestTime)
        lastIngestTime = time
        if bass > 1.4 * avg && avg > 0.01 && time - lastBeatTime > comfort.beatCooldown {
            lastBeatTime = time
            rawBeat = 1.0
        } else {
            rawBeat = ShaderAudioLogic.decayBeat(rawBeat, dt: dt, decayScale: comfort.beatDecayScale)
        }
        features.rawBeat = rawBeat
        features.beat = rawBeat * comfort.beatAmplitudeScale
        // Debug-only latency calibration: beat edge → t_tap (monotonic ms).
        if CalibrationConfig.active {
            CalibrationConfig.observeAnalyzerBeat(rawBeat, nowMs: CACurrentMediaTime() * 1000.0)
        }

        // --- derived features (design §3.1): centroid + flux --------------
        var nb = FP.spectrum_bins
        if nb > Self.magCount - 1 { nb = Self.magCount - 1 }
        var num = 0.0, den = 0.0
        var fluxNow: Float = 0
        for i in 1...nb {
            let m = mags[i]
            num += Double(i) * Double(m) * Double(m)
            den += Double(m) * Double(m)
            let d = m - prevMags[i]
            if d > 0 { fluxNow += d }
        }
        prevMags = mags
        if den > 1e-12 {
            var f = Float(num / den) * binHz
            if f < 1.0 { f = 1.0 }
            let c = min(max(logf(f / FP.centroid_f_lo) /
                            logf(FP.centroid_f_hi / FP.centroid_f_lo), 0), 1)
            features.centroid += FP.centroid_ema * (c - features.centroid)
        }
        fluxEma += FP.flux_ema * (fluxNow - fluxEma)
        fluxMean += FP.flux_mean_alpha * (fluxEma - fluxMean)
        features.fluxRatio = fluxMean > 1e-9 ? fluxEma / fluxMean : 0
    }

    /// Stale-bus tick (pause/idle): decay everything toward silence at the same
    /// alphas a stream of silent analysis frames would, so the conductor's
    /// silence detection engages instead of freezing on the last loud frame.
    func decayTowardSilence(dt: Float) {
        let alpha: Float = 0.3
        features.bass -= alpha * features.bass
        features.mid -= alpha * features.mid
        features.treble -= alpha * features.treble
        features.energy -= alpha * features.energy
        features.slowEnergy += 0.015 * (features.energy - features.slowEnergy)
        features.phrase -= 0.002 * features.phrase
        rawBeat = ShaderAudioLogic.decayBeat(rawBeat, dt: dt, decayScale: comfort.beatDecayScale)
        features.rawBeat = rawBeat
        features.beat = rawBeat * comfort.beatAmplitudeScale
        fluxEma -= FP.flux_ema * fluxEma
        fluxMean += FP.flux_mean_alpha * (fluxEma - fluxMean)
        features.fluxRatio = fluxMean > 1e-9 ? fluxEma / fluxMean : 0
    }

    /// Update the comfort policy (identity when OFF).
    func setComfort(_ settings: ComfortSettings) {
        comfort = settings
    }

    private func bandMean(_ mags: [Float], _ from: Int, _ to: Int) -> Float {
        guard from < to else { return 0 }
        var s: Float = 0
        for i in from..<to { s += mags[i] }
        return s / Float(to - from)
    }
}
