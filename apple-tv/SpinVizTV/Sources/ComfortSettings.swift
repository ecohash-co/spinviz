// ABOUTME: Accessibility / comfort controls (Reduce flashes, Reduce motion) applied
// ABOUTME: at the engine level — pure value type, no UIKit / GL, logic-test safe.

import Foundation

/// Comfort policy shared by the cinematic shader, fluid and projectM engines.
///
/// Both flags default OFF and every derived value is the exact identity
/// (1.0 / 0.2 s / 1.0) when both are OFF, so the default look is unchanged.
///
/// Numeric policy (mirrors Android `ComfortSettings`):
///  - reduceFlashes: beat amplitude ×0.6; beat cooldown ≥0.4 s (≤2.5 beats/s);
///    bloom ×0.6. Feedback unchanged.
///  - reduceMotion: beat amplitude ×0.6; beat decay half-life ×1.5 (calmer, longer
///    tail); bloom ×0.6; feedback ×0.5; fluid speed ×0.6 / intensity ×0.7;
///    projectM intensity forced to CALM (beat sensitivity 1.0 → 0.35, PCM gain 0.6).
///  - Both on: combine defensively (min of scales, max of cooldowns, OR of flags).
///
/// Limitations (engine-level overlay only): no frame-to-frame luminance slew cap;
/// scene camera drift (`u_time`) is not reduced; v1 scenes without post have no
/// bloom knob.
struct ComfortSettings: Equatable, Sendable {
    var reduceFlashes: Bool = false
    var reduceMotion: Bool = false

    static let `default` = ComfortSettings()
    static let off = ComfortSettings()

    /// Default beat cooldown (seconds) — the non-comfort app path.
    static let defaultBeatCooldown: Double = 0.2
    /// Reduce-flashes beat cooldown (seconds) → ≤2.5 beat events per second.
    static let comfortBeatCooldown: Double = 0.4
    /// projectM beat-sensitivity baseline (matches Android ENERGETIC = 1.0).
    static let projectMBaseBeatSensitivity: Float = 1.0
    /// projectM CALM mapping (mirrors Android `VizPrefs.Intensity.CALM`: 0.35).
    static let calmBeatSensitivityFraction: Float = 0.35
    static let calmPcmGain: Float = 0.6

    /// Scale applied to the delivered beat (u_beat in cinematic scenes).
    var beatAmplitudeScale: Float { (reduceFlashes || reduceMotion) ? 0.6 : 1.0 }

    /// Minimum interval between beat events, seconds.
    var beatCooldown: Double { reduceFlashes ? Self.comfortBeatCooldown : Self.defaultBeatCooldown }

    /// Multiplier on the post bloom amount.
    var bloomScale: Float { (reduceFlashes || reduceMotion) ? 0.6 : 1.0 }

    /// Multiplier on the post temporal-feedback amount.
    var feedbackScale: Float { reduceMotion ? 0.5 : 1.0 }

    /// Multiplier on the beat decay half-life (1.5 = 142.2 ms → 213.3 ms).
    var beatDecayScale: Float { reduceMotion ? 1.5 : 1.0 }

    /// Multiplier on the fluid sim speed (dt scale).
    var fluidSpeedScale: Float { reduceMotion ? 0.6 : 1.0 }

    /// Multiplier on the fluid splat dye + bloom intensity.
    var fluidIntensityScale: Float { reduceMotion ? 0.7 : 1.0 }

    /// True when projectM should ignore the default intensity and use CALM values.
    var projectmCalm: Bool { reduceMotion }

    /// projectM beat sensitivity for this comfort state (1.0 default; 0.35 CALM).
    var projectmBeatSensitivity: Float {
        projectmCalm ? Self.projectMBaseBeatSensitivity * Self.calmBeatSensitivityFraction
            : Self.projectMBaseBeatSensitivity
    }

    /// PCM amplitude multiplier fed to projectM (1.0 default; 0.6 CALM).
    var projectmPcmGain: Float { projectmCalm ? Self.calmPcmGain : 1.0 }

    /// Effective fluid motion axis: user setting × comfort speed scale.
    func fluidSpeed(userSetting: Float) -> Float { userSetting * fluidSpeedScale }

    /// Effective fluid intensity axis: user setting × comfort intensity scale.
    func fluidIntensity(userSetting: Float) -> Float { userSetting * fluidIntensityScale }

    /// Build from UserDefaults (absent keys → OFF), for tests with a custom suite.
    static func load(from defaults: UserDefaults) -> ComfortSettings {
        ComfortSettings(
            reduceFlashes: defaults.bool(forKey: ServerConfig.reduceFlashesKey),
            reduceMotion: defaults.bool(forKey: ServerConfig.reduceMotionKey)
        )
    }

    /// Build from the standard defaults (the live app path).
    static func current() -> ComfortSettings { load(from: .standard) }
}
