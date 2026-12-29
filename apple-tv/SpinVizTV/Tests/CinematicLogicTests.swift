// ABOUTME: Logic tests for the cinematic Ambient engine — catalog order/ids, the
// ABOUTME: cinematicAmbient default, engine-selection policy, and vibe playlist overlay.

import XCTest

final class CinematicCatalogTests: XCTestCase {
    func testShippedAmbientIsTheFluidFamily() {
        let shipped = CinematicCatalog.scenes.filter(\.shipped)
        XCTAssertEqual(shipped.map(\.displayName), [
            "Aurora Drift",
            "Ink Drift",
            "Smoke",
            "Paint Marble",
            "Café con Leche",
            "Holly Berry",
            "Candle Choir",
            "Sea of Champagne",
        ])
        XCTAssertEqual(shipped.map(\.material),
                       ["aurora", "ink", "smoke", "marble", "cafe", "holly", "", ""])
        XCTAssertTrue(CinematicCatalog.scenes.contains { $0.displayName == "Suminagashi Flow" && !$0.shipped })
        XCTAssertEqual(CinematicCatalog.browsePresets.map(\.displayName), shipped.map(\.displayName))
        // The first scene-engine row is the shipped GLSL native (Candle Choir), not the
        // unshipped Suminagashi fallback that predated the holiday natives.
        XCTAssertEqual(CinematicCatalog.fluidFallbackIndex,
                       CinematicCatalog.scenes.firstIndex { $0.id == "ambient/Candle Choir" })
        XCTAssertEqual(CinematicCatalog.firstAvailable(from: 0, step: 1), 0)
    }

    func testBrowsePresetsSkipUnshippedNativesAndLandscapes() {
        XCTAssertFalse(CinematicCatalog.browsePresets.contains { $0.displayName == "Suminagashi Flow" })
        XCTAssertFalse(CinematicCatalog.browsePresets.contains { $0.displayName == "Incense" })
        XCTAssertFalse(CinematicCatalog.browsePresets.contains { $0.displayName == "Sumi Ink" })
        XCTAssertFalse(CinematicCatalog.browsePresets.contains { $0.displayName == "Moonlit Cloudsea" })
        for (i, preset) in CinematicCatalog.browsePresets.enumerated() {
            XCTAssertEqual(preset.id, CinematicCatalog.scenes[i].id)
            XCTAssertTrue(CinematicCatalog.scenes[i].shipped)
        }
    }

    func testBloomAndFeedbackMatchShippedSpec() {
        let expected: [(name: String, bloom: Float, feedback: Float)] = [
            ("Aurora Drift", 0, 0),
            ("Ink Drift", 0, 0),
            ("Smoke", 0, 0),
            ("Paint Marble", 0, 0),
            ("Café con Leche", 0, 0),
            ("Holly Berry", 0, 0),
            ("Candle Choir", 0.80, 0.12),
            ("Sea of Champagne", 0.70, 0.12),
        ]
        let shipped = CinematicCatalog.scenes.filter(\.shipped)
        XCTAssertEqual(shipped.count, expected.count)
        for (scene, want) in zip(shipped, expected) {
            XCTAssertEqual(scene.displayName, want.name)
            XCTAssertEqual(scene.bloomAmount, want.bloom, accuracy: 0.0001, "\(want.name) bloom")
            XCTAssertEqual(scene.feedbackAmount, want.feedback, accuracy: 0.0001, "\(want.name) feedback")
        }
    }

    func testBundleURLDoesNotCrash() {
        _ = CinematicCatalog.bundleURL(filename: "moonlit_cloudsea.glsl")
        _ = CinematicCatalog.vertexSource()
    }
}

final class CinematicAmbientPrefTests: XCTestCase {
    func testKeyName() {
        XCTAssertEqual(ServerConfig.cinematicAmbientKey, "spinviz.cinematicAmbient")
    }

    func testAbsentDefaultsTrue() {
        let suite = "spinviz.cinematicAmbient.test.\(UUID().uuidString)"
        guard let defaults = UserDefaults(suiteName: suite) else {
            return XCTFail("could not open suite")
        }
        defaults.removePersistentDomain(forName: suite)
        defer { defaults.removePersistentDomain(forName: suite) }

        XCTAssertTrue(ServerConfig.cinematicAmbientValue(in: defaults), "absent → true")
        defaults.set(false, forKey: ServerConfig.cinematicAmbientKey)
        XCTAssertFalse(ServerConfig.cinematicAmbientValue(in: defaults))
        defaults.set(true, forKey: ServerConfig.cinematicAmbientKey)
        XCTAssertTrue(ServerConfig.cinematicAmbientValue(in: defaults))
    }
}

final class CinematicAmbientPolicyTests: XCTestCase {
    func testVisualizerAmbientPlusPrefIsCinematic() {
        XCTAssertTrue(
            CinematicAmbientPolicy.showingCinematic(
                displayMode: .visualizer,
                selectedVibeID: "ambient",
                cinematicAmbient: true
            )
        )
    }

    func testVisualizerDancerIsNotCinematic() {
        XCTAssertFalse(
            CinematicAmbientPolicy.showingCinematic(
                displayMode: .visualizer,
                selectedVibeID: "dancer",
                cinematicAmbient: true
            )
        )
    }

    func testVisualizerAmbientPrefOffIsNotCinematic() {
        XCTAssertFalse(
            CinematicAmbientPolicy.showingCinematic(
                displayMode: .visualizer,
                selectedVibeID: "ambient",
                cinematicAmbient: false
            )
        )
    }

    func testFavoritesIsNotCinematic() {
        XCTAssertFalse(
            CinematicAmbientPolicy.showingCinematic(
                displayMode: .visualizer,
                selectedVibeID: "favorites",
                cinematicAmbient: true
            )
        )
    }

    func testPhotosIsNeverCinematic() {
        XCTAssertFalse(
            CinematicAmbientPolicy.showingCinematic(
                displayMode: .photos,
                selectedVibeID: "ambient",
                cinematicAmbient: true
            )
        )
        XCTAssertFalse(
            CinematicAmbientPolicy.showingCinematic(
                displayMode: .photos,
                selectedVibeID: "dancer",
                cinematicAmbient: true
            )
        )
    }
}

@MainActor
final class CinematicVibeStateTests: XCTestCase {
    private let suite = "CinematicVibeStateTests"

    private func makeLibrary() -> VibeLibrary {
        VibeLibrary.build(fromPaths: [
            "/p/ambient/Calm One.milk",
            "/p/ambient/Calm Two.milk",
            "/p/sparkle/Glitter.milk",
            "/p/sparkle/Shimmer.milk",
            "/p/dancer/Groove.milk",
        ])
    }

    private func makeState(
        vibe: String = "ambient",
        mode: VibeState.ShuffleMode = .off,
        cinematic: Bool = false
    ) -> VibeState {
        let defaults = UserDefaults(suiteName: suite)!
        defaults.removePersistentDomain(forName: suite)
        return VibeState(
            library: makeLibrary(),
            favorites: VibeFavorites(defaults: defaults),
            selectedVibeID: vibe,
            shuffleMode: mode,
            shuffleDuration: 30,
            cinematicAmbientEnabled: cinematic,
            persists: false
        )
    }

    func testCinematicOverlaySubstitutesShippedAmbient() {
        let state = makeState(vibe: "ambient", cinematic: true)
        XCTAssertEqual(state.browsePresets.map(\.displayName), [
            "Aurora Drift", "Ink Drift", "Smoke", "Paint Marble", "Café con Leche", "Holly Berry",
            "Candle Choir", "Sea of Champagne",
        ])
        XCTAssertEqual(state.playlistPaths, CinematicCatalog.browsePresets.map(\.path))
        XCTAssertEqual(state.vibePresetCount("ambient"), 8)
        XCTAssertTrue(state.showsCinematicScenes)
    }

    func testCinematicOverlayDoesNotApplyToDancer() {
        let state = makeState(vibe: "dancer", cinematic: true)
        XCTAssertEqual(state.browsePresets.map(\.id), ["dancer/Groove"])
        XCTAssertFalse(state.showsCinematicScenes)
        XCTAssertEqual(state.vibePresetCount("ambient"), 8, "Ambient chip still shows the cinematic count")
    }

    func testCinematicOverlaySkippedInAllMode() {
        let state = makeState(vibe: "ambient", mode: .all, cinematic: true)
        XCTAssertEqual(state.browsePresets.count, 5, "All-mode still lists the milk library")
        XCTAssertFalse(state.showsCinematicScenes)
    }

    func testCinematicOffKeepsMilkAmbient() {
        let state = makeState(vibe: "ambient", cinematic: false)
        XCTAssertEqual(state.browsePresets.count, 2)
        XCTAssertEqual(state.browsePresets.map(\.id), ["ambient/Calm One", "ambient/Calm Two"])
        XCTAssertFalse(state.showsCinematicScenes)
    }

    func testCinematicDoesNotOverrideFavoritesBrowse() {
        let state = makeState(cinematic: true)
        state.toggleFavorite("ambient/Calm One")
        state.selectVibe(VibeState.favoritesVibeID)
        XCTAssertEqual(state.browsePresets.map(\.id), ["ambient/Calm One"])
        XCTAssertFalse(state.showsCinematicScenes)
    }

    func testNoteCurrentCinematicSceneIdAndIndex() {
        let state = makeState(vibe: "ambient", cinematic: true)
        // Shipped Ambient row #3 (0-based) since 7733a33 un-shipped the GLSL
        // landscapes (Ember Sky is no longer in the browse list).
        state.noteCurrentPreset(path: "ambient/Paint Marble")
        XCTAssertEqual(state.currentPresetID, "ambient/Paint Marble")
        XCTAssertEqual(state.currentBrowseIndex, 3)
        XCTAssertEqual(state.currentPresetDisplayName, "Paint Marble")
    }

    func testMilkPathStillDerivesIdWhenCinematicOff() {
        let state = makeState(vibe: "ambient", cinematic: false)
        state.noteCurrentPreset(path: "/p/ambient/Calm Two.milk")
        XCTAssertEqual(state.currentPresetID, "ambient/Calm Two")
        XCTAssertEqual(state.currentBrowseIndex, 1)
    }
}
