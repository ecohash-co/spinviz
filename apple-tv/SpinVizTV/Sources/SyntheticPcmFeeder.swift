// ABOUTME: Deterministic synthetic PCM generator (128 BPM kick + tone + noise) so
// ABOUTME: beat-reactive Milkdrop presets visibly pulse without real audio yet.
// Swift port of android-tv .../capture/SyntheticPcmFeeder.kt, emitting mono Float
// samples in [-1, 1] suitable for projectm_pcm_add_float(..., PROJECTM_MONO).

import Foundation

final class SyntheticPcmFeeder {
    private let sampleRate: Double
    private let bpm: Double

    private var phaseBass = 0.0
    private var phaseMid = 0.0
    private var phaseSparkle = 0.0
    private var globalSamples: Int64 = 0

    // Simple deterministic LCG so the pulse is byte-for-byte repeatable.
    private var rngState: UInt64 = 0xB0551EED

    private let beatPeriodSec: Double
    private let hatPeriodSec: Double

    init(sampleRate: Double = 44_100, bpm: Double = 128.0) {
        self.sampleRate = sampleRate
        self.bpm = bpm
        self.beatPeriodSec = 60.0 / bpm
        self.hatPeriodSec = (60.0 / bpm) / 2.0
    }

    private func nextRand() -> Double {
        // xorshift64
        rngState ^= rngState << 13
        rngState ^= rngState >> 7
        rngState ^= rngState << 17
        // map to [0, 1)
        return Double(rngState >> 11) * (1.0 / 9_007_199_254_740_992.0)
    }

    /// Fills `buffer` with `count` mono samples of the synthetic mix.
    func fill(into buffer: inout [Float], count: Int) {
        if buffer.count < count { buffer = [Float](repeating: 0, count: count) }

        let twoPi = 2.0 * Double.pi
        let bassStep = twoPi * 60.0 / sampleRate
        let midStep = twoPi * 440.0 / sampleRate
        let sparkleStep = twoPi * 2400.0 / sampleRate

        let kickDecayK = -1.0 / 0.15
        let hatDecayK = -1.0 / 0.04

        for i in 0..<count {
            let tSec = Double(globalSamples) / sampleRate

            let beatT = tSec.truncatingRemainder(dividingBy: beatPeriodSec)
            let kickEnv = exp(kickDecayK * beatT)
            let hatT = tSec.truncatingRemainder(dividingBy: hatPeriodSec)
            let hatEnv = exp(hatDecayK * hatT)

            let kickBass = sin(phaseBass) * 0.55 * kickEnv
            let kickNoise = (nextRand() - 0.5) * 0.35 * kickEnv
            let hat = (nextRand() - 0.5) * 0.20 * hatEnv
            let midPad = sin(phaseMid) * 0.08
            let sparkle = (asin(sin(phaseSparkle)) / (Double.pi / 2.0)) * 0.04

            let mixed = kickBass + kickNoise + hat + midPad + sparkle
            buffer[i] = Float(min(0.98, max(-0.98, mixed)))

            phaseBass += bassStep
            phaseMid += midStep
            phaseSparkle += sparkleStep
            globalSamples += 1
        }
    }
}
