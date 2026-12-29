// ABOUTME: Comfort controls policy tests — defaults identity, per-toggle values, combine.

import XCTest

final class ComfortSettingsTests: XCTestCase {
    func testBothOffIsExactIdentity() {
        let c = ComfortSettings.off
        XCTAssertEqual(c.beatAmplitudeScale, 1.0)
        XCTAssertEqual(c.beatCooldown, 0.2, accuracy: 1e-9)
        XCTAssertEqual(c.bloomScale, 1.0)
        XCTAssertEqual(c.feedbackScale, 1.0)
        XCTAssertEqual(c.beatDecayScale, 1.0)
        XCTAssertEqual(c.fluidSpeedScale, 1.0)
        XCTAssertEqual(c.fluidIntensityScale, 1.0)
        XCTAssertFalse(c.projectmCalm)
        XCTAssertEqual(c.projectmBeatSensitivity, 1.0)
        XCTAssertEqual(c.projectmPcmGain, 1.0)
        XCTAssertEqual(c.fluidSpeed(userSetting: 1.0), 1.0)
        XCTAssertEqual(c.fluidIntensity(userSetting: 1.0), 1.0)
        XCTAssertEqual(c.fluidSpeed(userSetting: 1.4), 1.4)
        XCTAssertEqual(c.fluidIntensity(userSetting: 0.7), 0.7)
    }

    func testReduceFlashesOnly() {
        let c = ComfortSettings(reduceFlashes: true, reduceMotion: false)
        XCTAssertEqual(c.beatAmplitudeScale, 0.6)
        XCTAssertEqual(c.beatCooldown, 0.4, accuracy: 1e-9)
        XCTAssertEqual(c.bloomScale, 0.6)
        XCTAssertEqual(c.feedbackScale, 1.0)
        XCTAssertEqual(c.beatDecayScale, 1.0)
        XCTAssertEqual(c.fluidSpeedScale, 1.0)
        XCTAssertEqual(c.fluidIntensityScale, 1.0)
        XCTAssertFalse(c.projectmCalm)
        XCTAssertEqual(c.projectmBeatSensitivity, 1.0)
        XCTAssertEqual(c.projectmPcmGain, 1.0)
    }

    func testReduceMotionOnly() {
        let c = ComfortSettings(reduceFlashes: false, reduceMotion: true)
        XCTAssertEqual(c.beatAmplitudeScale, 0.6)
        XCTAssertEqual(c.beatCooldown, 0.2, accuracy: 1e-9)
        XCTAssertEqual(c.bloomScale, 0.6)
        XCTAssertEqual(c.feedbackScale, 0.5)
        XCTAssertEqual(c.beatDecayScale, 1.5)
        XCTAssertEqual(c.fluidSpeedScale, 0.6)
        XCTAssertEqual(c.fluidIntensityScale, 0.7)
        XCTAssertTrue(c.projectmCalm)
        XCTAssertEqual(c.projectmBeatSensitivity, 0.35, accuracy: 1e-5)
        XCTAssertEqual(c.projectmPcmGain, 0.6)
    }

    func testBothOnCombinesDefensively() {
        let c = ComfortSettings(reduceFlashes: true, reduceMotion: true)
        XCTAssertEqual(c.beatAmplitudeScale, 0.6)
        XCTAssertEqual(c.beatCooldown, 0.4, accuracy: 1e-9)
        XCTAssertEqual(c.bloomScale, 0.6)
        XCTAssertEqual(c.feedbackScale, 0.5)
        XCTAssertEqual(c.beatDecayScale, 1.5)
        XCTAssertEqual(c.fluidSpeedScale, 0.6)
        XCTAssertEqual(c.fluidIntensityScale, 0.7)
        XCTAssertTrue(c.projectmCalm)
    }

    func testFluidAxisComposition() {
        let c = ComfortSettings(reduceFlashes: false, reduceMotion: true)
        XCTAssertEqual(c.fluidSpeed(userSetting: 1.0), 0.6, accuracy: 1e-6)
        XCTAssertEqual(c.fluidIntensity(userSetting: 1.0), 0.7, accuracy: 1e-6)
        XCTAssertEqual(c.fluidSpeed(userSetting: 1.4), 1.4 * 0.6, accuracy: 1e-6)
        XCTAssertEqual(c.fluidIntensity(userSetting: 1.3), 1.3 * 0.7, accuracy: 1e-6)
    }

    func testLoadFromDefaultsAndKeys() {
        let suite = "ComfortSettingsTests-\(UUID().uuidString)"
        let d = UserDefaults(suiteName: suite)!
        defer { d.removePersistentDomain(forName: suite) }
        XCTAssertEqual(ServerConfig.reduceFlashesKey, "spinviz.reduceFlashes")
        XCTAssertEqual(ServerConfig.reduceMotionKey, "spinviz.reduceMotion")
        // Absent keys → OFF (identity).
        XCTAssertEqual(ComfortSettings.load(from: d), ComfortSettings.off)
        d.set(true, forKey: ServerConfig.reduceFlashesKey)
        XCTAssertEqual(
            ComfortSettings.load(from: d),
            ComfortSettings(reduceFlashes: true, reduceMotion: false)
        )
        d.set(true, forKey: ServerConfig.reduceMotionKey)
        XCTAssertEqual(
            ComfortSettings.load(from: d),
            ComfortSettings(reduceFlashes: true, reduceMotion: true)
        )
        d.set(false, forKey: ServerConfig.reduceFlashesKey)
        d.set(false, forKey: ServerConfig.reduceMotionKey)
        XCTAssertEqual(ComfortSettings.load(from: d), ComfortSettings.off)
    }
}
