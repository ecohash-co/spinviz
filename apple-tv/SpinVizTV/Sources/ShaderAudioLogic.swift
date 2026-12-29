// ABOUTME: Pure cinematic audio envelopes — phrase mix, EMA, pause decay toward 0.
// ABOUTME: No Accelerate / GL; shared by ShaderAudio and SpinVizTVLogicTests.

import Foundation

/// Spec envelopes at ~47 Hz FFT cadence (48 kHz / 1024).
/// Beat decay and render lerp are time-based (anchor 1/30 s, half-life 142.2 ms).
enum ShaderAudioLogic {
    static let slowEnergyAlpha: Float = 0.015
    static let phraseAlpha: Float = 0.002
    static let phraseEnergyWeight: Float = 0.6
    static let phraseBassWeight: Float = 0.4
    /// Decay per anchor step (1/30 s): half-life ≈142.2 ms at any call cadence.
    static let beatDecay: Float = 0.85
    static let beatAnchorDt: Float = 1.0 / 30.0
    /// Longest single decay step (pause / stream gap).
    static let maxBeatDt: Float = 0.25
    /// Render-frame `u_beat` lerp rate at the 1/30 s anchor.
    static let beatSmoothRate: Float = 0.25
    static let beatFloor: Float = 0.01

    static func clamp01(_ x: Float) -> Float {
        min(1, max(0, x))
    }

    static func ema(_ prev: Float, _ current: Float, alpha: Float = 0.3) -> Float {
        prev + alpha * (current - prev)
    }

    /// Phrase driver: `0.6 * energy + 0.4 * bass`, clamped to 0…1.
    static func phraseTarget(energy: Float, bass: Float) -> Float {
        clamp01(phraseEnergyWeight * energy + phraseBassWeight * bass)
    }

    /// Stereo PCM: average L+R (channel 0 and 1).
    static func mixStereo(left: Float, right: Float) -> Float {
        0.5 * (left + right)
    }

    /// Decay factor for elapsed `dt`: 0.85^(dt / (1/30 s)), dt clamped to [0, 0.25 s].
    /// `decayScale` multiplies the half-life (1.0 = default; comfort reduceMotion = 1.5).
    static func beatDecayFactor(dt: Float, decayScale: Float = 1.0) -> Float {
        let clamped = min(max(dt, 0), maxBeatDt)
        if decayScale == 1.0 && clamped == beatAnchorDt { return beatDecay }
        let anchor = beatAnchorDt * max(decayScale, 0.01)
        return Float(pow(Double(beatDecay), Double(clamped / anchor)))
    }

    /// Render-frame `u_beat` lerp alpha for elapsed `dt`: 1 − 0.75^(dt / (1/30 s)).
    /// 0.25 at 30 fps; same time constant at any refresh rate.
    static func beatSmoothAlpha(dt: Float) -> Float {
        let clamped = min(max(dt, 0), maxBeatDt)
        if clamped == beatAnchorDt { return beatSmoothRate }
        return Float(1.0 - pow(Double(1.0 - beatSmoothRate), Double(clamped / beatAnchorDt)))
    }

    static func decayBeat(_ beat: Float, dt: Float, decayScale: Float = 1.0) -> Float {
        let next = beat * beatDecayFactor(dt: dt, decayScale: decayScale)
        return next < beatFloor ? 0 : next
    }

    /// Empty-PCM tick: same live alphas, target 0, so a pause does not freeze weather.
    static func decayTowardSilence(
        slowEnergy: Float,
        phrase: Float,
        beat: Float,
        dt: Float,
        decayScale: Float = 1.0
    ) -> (slowEnergy: Float, phrase: Float, beat: Float) {
        (
            ema(slowEnergy, 0, alpha: slowEnergyAlpha),
            ema(phrase, 0, alpha: phraseAlpha),
            decayBeat(beat, dt: dt, decayScale: decayScale)
        )
    }
}
