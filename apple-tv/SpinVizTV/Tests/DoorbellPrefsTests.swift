// ABOUTME: DoorbellPrefs enum / parse / UserDefaults round-trip tests.

import XCTest

final class DoorbellPrefsTests: XCTestCase {
    func testDurationDefaultsToMedium15s() {
        XCTAssertEqual(DoorbellPrefs.Duration.fromKey(nil), .medium)
        XCTAssertEqual(DoorbellPrefs.Duration.fromKey("nope"), .medium)
        XCTAssertEqual(DoorbellPrefs.Duration.medium.seconds, 15)
        XCTAssertEqual(DoorbellPrefs.Duration.medium.millis, 15_000)
    }

    func testDurationOptionsCover10_15_30() {
        XCTAssertEqual(DoorbellPrefs.Duration.short.seconds, 10)
        XCTAssertEqual(DoorbellPrefs.Duration.medium.seconds, 15)
        XCTAssertEqual(DoorbellPrefs.Duration.long.seconds, 30)
    }

    func testDuckLevelsAreLocalFractionsUnder1() {
        for d in DoorbellPrefs.DuckLevel.allCases {
            XCTAssertGreaterThan(d.factor, 0)
            XCTAssertLessThan(d.factor, 1)
        }
        XCTAssertEqual(DoorbellPrefs.DuckLevel.medium.factor, 0.25, accuracy: 0.001)
        XCTAssertEqual(DoorbellPrefs.DuckLevel.fromKey(nil), .medium)
        XCTAssertEqual(DoorbellPrefs.DuckLevel.light.factor, 0.50, accuracy: 0.001)
        XCTAssertEqual(DoorbellPrefs.DuckLevel.heavy.factor, 0.10, accuracy: 0.001)
    }

    func testEntityParseSplitsCommasNewlinesAndLowercases() {
        let raw = "binary_sensor.Front_Door_Ding, camera.x\nbinary_sensor.side_door"
        let set = DoorbellPrefs.watchedEntitySet(from: raw)
        XCTAssertEqual(
            set,
            [
                "binary_sensor.front_door_ding",
                "camera.x",
                "binary_sensor.side_door",
            ]
        )
    }

    func testFeatureArmedRequiresEnableHaAndEntities() {
        XCTAssertFalse(DoorbellPrefs.isFeatureArmed(enabled: false, haReady: true, entities: "binary_sensor.x"))
        XCTAssertFalse(DoorbellPrefs.isFeatureArmed(enabled: true, haReady: false, entities: "binary_sensor.x"))
        XCTAssertFalse(DoorbellPrefs.isFeatureArmed(enabled: true, haReady: true, entities: "  ,  "))
        XCTAssertTrue(DoorbellPrefs.isFeatureArmed(enabled: true, haReady: true, entities: "binary_sensor.x"))
    }

    func testSnapshotRoundTripThroughUserDefaultsSuite() {
        let suite = "spinviz.doorbell.test.\(UUID().uuidString)"
        guard let defaults = UserDefaults(suiteName: suite) else {
            return XCTFail("could not open suite")
        }
        defaults.removePersistentDomain(forName: suite)
        defer {
            defaults.removePersistentDomain(forName: suite)
        }

        let original = DoorbellPrefs.Snapshot(
            enabled: true,
            doorbellEntities: "binary_sensor.Front_Door_Ding; binary_sensor.side",
            cameraEntity: "  camera.front_door  ",
            announcementTitle: "  Ding  ",
            duration: .long,
            duck: .heavy
        )
        DoorbellPrefs.save(original, to: defaults)
        let loaded = DoorbellPrefs.load(from: defaults)
        XCTAssertTrue(loaded.enabled)
        XCTAssertEqual(loaded.doorbellEntities, "binary_sensor.Front_Door_Ding; binary_sensor.side")
        XCTAssertEqual(loaded.cameraEntity, "camera.front_door")
        XCTAssertEqual(loaded.announcementTitle, "Ding")
        XCTAssertEqual(loaded.duration, .long)
        XCTAssertEqual(loaded.duck, .heavy)
        XCTAssertEqual(
            DoorbellPrefs.watchedEntitySet(from: loaded.doorbellEntities),
            ["binary_sensor.front_door_ding", "binary_sensor.side"]
        )
    }

    func testEmptyTitleFallsBackToDefaultOnSave() {
        let suite = "spinviz.doorbell.test.\(UUID().uuidString)"
        guard let defaults = UserDefaults(suiteName: suite) else {
            return XCTFail("could not open suite")
        }
        defaults.removePersistentDomain(forName: suite)
        defer { defaults.removePersistentDomain(forName: suite) }

        var snap = DoorbellPrefs.Snapshot.default
        snap.announcementTitle = "   "
        DoorbellPrefs.save(snap, to: defaults)
        XCTAssertEqual(DoorbellPrefs.load(from: defaults).announcementTitle, DoorbellPrefs.defaultTitle)
    }

    func testDefaultSnapshotIsOptInOff() {
        XCTAssertFalse(DoorbellPrefs.Snapshot.default.enabled)
        XCTAssertEqual(DoorbellPrefs.Snapshot.default.duration, .medium)
        XCTAssertEqual(DoorbellPrefs.Snapshot.default.duck, .medium)
    }
}
