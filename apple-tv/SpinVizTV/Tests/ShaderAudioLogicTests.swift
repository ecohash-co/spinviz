// ABOUTME: Pure cinematic audio envelope math — phrase mix, EMA alphas, pause decay.

import XCTest

final class ShaderAudioLogicTests: XCTestCase {
    func testPhraseMixIsWeightedEnergyAndBass() {
        XCTAssertEqual(ShaderAudioLogic.phraseTarget(energy: 1, bass: 0), 0.6, accuracy: 0.0001)
        XCTAssertEqual(ShaderAudioLogic.phraseTarget(energy: 0, bass: 1), 0.4, accuracy: 0.0001)
        XCTAssertEqual(ShaderAudioLogic.phraseTarget(energy: 0.5, bass: 0.5), 0.5, accuracy: 0.0001)
        XCTAssertEqual(ShaderAudioLogic.phraseTarget(energy: 1, bass: 1), 1.0, accuracy: 0.0001)
        XCTAssertEqual(ShaderAudioLogic.phraseTarget(energy: 2, bass: 2), 1.0, accuracy: 0.0001)
    }

    func testEnvelopeAlphasMatchSpec() {
        XCTAssertEqual(ShaderAudioLogic.slowEnergyAlpha, 0.015, accuracy: 1e-7)
        XCTAssertEqual(ShaderAudioLogic.phraseAlpha, 0.002, accuracy: 1e-7)
    }

    func testPauseDecayMovesWeatherTowardZeroWithSameAlphas() {
        let start: Float = 0.8
        let decayed = ShaderAudioLogic.decayTowardSilence(
            slowEnergy: start, phrase: start, beat: 1, dt: ShaderAudioLogic.beatAnchorDt)
        XCTAssertEqual(decayed.slowEnergy, start * (1 - ShaderAudioLogic.slowEnergyAlpha), accuracy: 0.0001)
        XCTAssertEqual(decayed.phrase, start * (1 - ShaderAudioLogic.phraseAlpha), accuracy: 0.0001)
        XCTAssertEqual(decayed.beat, 0.85, accuracy: 0.0001)
        XCTAssertLessThan(decayed.slowEnergy, start)
        XCTAssertLessThan(decayed.phrase, start)
        XCTAssertGreaterThan(decayed.slowEnergy, 0)
        XCTAssertGreaterThan(decayed.phrase, 0)
        // Phrase uses the smaller alpha, so it lags (stays closer to the last value).
        XCTAssertGreaterThan(decayed.phrase, decayed.slowEnergy)
    }

    func testSlowEnergyLagsEnergyAndPhraseLagsMore() {
        var energy: Float = 0
        var slow: Float = 0
        var phrase: Float = 0
        let raw: Float = 1
        for _ in 0..<20 {
            energy = ShaderAudioLogic.ema(energy, raw, alpha: 0.3)
            slow = ShaderAudioLogic.ema(slow, energy, alpha: ShaderAudioLogic.slowEnergyAlpha)
            phrase = ShaderAudioLogic.ema(
                phrase,
                ShaderAudioLogic.phraseTarget(energy: energy, bass: 0),
                alpha: ShaderAudioLogic.phraseAlpha
            )
        }
        XCTAssertGreaterThan(energy, slow)
        XCTAssertGreaterThan(slow, phrase)
        XCTAssertGreaterThan(phrase, 0)
        XCTAssertLessThan(energy, raw)
    }

    func testStereoAverageIsLeftRightMean() {
        XCTAssertEqual(ShaderAudioLogic.mixStereo(left: 1, right: -1), 0, accuracy: 0.0001)
        XCTAssertEqual(ShaderAudioLogic.mixStereo(left: 0.2, right: 0.4), 0.3, accuracy: 0.0001)
    }

    func testDecayBeatFloorsTinyValues() {
        let anchor = ShaderAudioLogic.beatAnchorDt
        XCTAssertEqual(ShaderAudioLogic.decayBeat(1, dt: anchor), 0.85, accuracy: 0.0001)
        XCTAssertEqual(ShaderAudioLogic.decayBeat(0.01, dt: anchor), 0, accuracy: 0.0001)
        XCTAssertEqual(ShaderAudioLogic.decayBeat(0, dt: anchor), 0, accuracy: 0.0001)
        // The 0.01 floor applies after any dt, including a long gap.
        XCTAssertEqual(ShaderAudioLogic.decayBeat(0.02, dt: 0.25), 0, accuracy: 0.0001)
    }

    func testBeatDecayFactorMatchesVectorsAndHalfLife() {
        XCTAssertEqual(ShaderAudioLogic.beatDecayFactor(dt: 0), 1, accuracy: 1e-5)
        XCTAssertEqual(ShaderAudioLogic.beatDecayFactor(dt: 1.0 / 30.0), 0.85, accuracy: 1e-5)
        XCTAssertEqual(ShaderAudioLogic.beatDecayFactor(dt: 1.0 / 60.0), 0.92195, accuracy: 1e-4)
        XCTAssertEqual(ShaderAudioLogic.beatDecayFactor(dt: 0.05), 0.78366, accuracy: 1e-4)
        XCTAssertEqual(ShaderAudioLogic.beatDecayFactor(dt: 0.1), 0.614125, accuracy: 1e-4)
        // 142.2 ms half-life at any cadence.
        XCTAssertEqual(ShaderAudioLogic.beatDecayFactor(dt: 0.1422), 0.5, accuracy: 0.002)
        // dt clamped to 0.25 s so a stream gap cannot leap the decay.
        XCTAssertEqual(
            ShaderAudioLogic.beatDecayFactor(dt: 0.25),
            ShaderAudioLogic.beatDecayFactor(dt: 10),
            accuracy: 1e-6)
    }

    func testBeatDecayIsIndependentOfCallCadence() {
        func beatAfter(_ total: Float, steps: Int) -> Float {
            var beat: Float = 1
            let dt = total / Float(steps)
            for _ in 0..<steps {
                beat = ShaderAudioLogic.decayBeat(beat, dt: dt)
            }
            return beat
        }
        for (total, splits) in [
            (Float(1.0 / 30.0), [1, 2, 3, 6]),
            (0.05, [1, 2, 3, 6]),
            (0.1, [1, 2, 3, 6]),
            (0.5, [3, 4, 6, 10, 15, 30]),
        ] {
            let reference = beatAfter(total, steps: splits[0])
            for n in splits.dropFirst() {
                XCTAssertEqual(
                    beatAfter(total, steps: n), reference, accuracy: 2e-4,
                    "beat at \(total)s after \(n) calls must match the reference cadence")
            }
        }
    }

    func testDecayScaleIsIdentityOffAndLongerHalfLifeWithReduceMotion() {
        // Default (scale 1.0) reproduces the exact vectors.
        XCTAssertEqual(ShaderAudioLogic.beatDecayFactor(dt: 1.0 / 30.0), 0.85, accuracy: 1e-5)
        XCTAssertEqual(ShaderAudioLogic.beatDecayFactor(dt: 0.1422, decayScale: 1.0), 0.5, accuracy: 0.002)
        // Reduce motion: half-life 142.2 ms × 1.5 = 213.3 ms.
        XCTAssertEqual(ShaderAudioLogic.beatDecayFactor(dt: 0.2133, decayScale: 1.5), 0.5, accuracy: 0.002)
        // At the default anchor one step is 0.85^(2/3).
        XCTAssertEqual(
            ShaderAudioLogic.beatDecayFactor(dt: 1.0 / 30.0, decayScale: 1.5),
            Float(pow(0.85, 2.0 / 3.0)),
            accuracy: 1e-5)
        XCTAssertEqual(ShaderAudioLogic.decayBeat(1, dt: 1.0 / 30.0, decayScale: 1.5),
                       Float(pow(0.85, 2.0 / 3.0)), accuracy: 1e-5)
        let pause = ShaderAudioLogic.decayTowardSilence(
            slowEnergy: 0, phrase: 0, beat: 1, dt: 1.0 / 30.0, decayScale: 1.5)
        XCTAssertEqual(pause.beat, Float(pow(0.85, 2.0 / 3.0)), accuracy: 1e-5)
        // Default decayTowardSilence stays exactly 0.85.
        let defaultPause = ShaderAudioLogic.decayTowardSilence(
            slowEnergy: 0, phrase: 0, beat: 1, dt: 1.0 / 30.0)
        XCTAssertEqual(defaultPause.beat, 0.85, accuracy: 1e-5)
    }

    func testBeatSmoothAlphaIsTimeBasedWith30fpsAnchor() {
        XCTAssertEqual(ShaderAudioLogic.beatSmoothAlpha(dt: 1.0 / 30.0), 0.25, accuracy: 1e-6)
        let a60 = ShaderAudioLogic.beatSmoothAlpha(dt: 1.0 / 60.0)
        XCTAssertEqual(a60, 0.13397, accuracy: 1e-4)
        // Two 60 fps steps leave the same residual as one 30 fps step.
        XCTAssertEqual((1 - a60) * (1 - a60), 0.75, accuracy: 1e-4)
        XCTAssertEqual(
            ShaderAudioLogic.beatSmoothAlpha(dt: 0.25),
            ShaderAudioLogic.beatSmoothAlpha(dt: 5),
            accuracy: 1e-6)
    }
}
