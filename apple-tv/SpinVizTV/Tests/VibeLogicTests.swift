// ABOUTME: Logic tests for the Vibes browser — library construction from preset paths,
// ABOUTME: favorites persistence, and the VibeState playlist/shuffle state machine.

import XCTest

// MARK: - VibeLibrary

final class VibeLibraryTests: XCTestCase {
    private let paths = [
        "/bundle/presets/ambient/SpinViz - Desert Sunset.milk",
        "/bundle/presets/ambient/SpinViz_Chalk.milk",
        "/bundle/presets/reaction/$$$ Royal - Mashup (127).milk",
        "/bundle/presets/particles/A Particle Thing.milk",
        "/bundle/presets/zzz-custom/Extra One.milk",
        "/bundle/presets/ambient/notes.txt", // non-.milk → skipped
    ]

    func testBuildGroupsByCategoryInCanonicalOrder() {
        let lib = VibeLibrary.build(fromPaths: paths)
        // ambient < particles < reaction (canonical order), unknown category last.
        XCTAssertEqual(lib.vibes.map(\.id), ["ambient", "particles", "reaction", "zzz-custom"])
        XCTAssertEqual(lib.vibe(id: "ambient")?.presets.count, 2)
        XCTAssertEqual(lib.allPresets.count, 5)
    }

    func testPresetIdIsCategorySlashStem() {
        let lib = VibeLibrary.build(fromPaths: paths)
        let preset = lib.preset(id: "ambient/SpinViz - Desert Sunset")
        XCTAssertNotNil(preset)
        XCTAssertEqual(preset?.category, "ambient")
        XCTAssertEqual(preset?.path, "/bundle/presets/ambient/SpinViz - Desert Sunset.milk")
    }

    func testCleanNameMatchesAndroidRenderer() {
        // Underscores → spaces, " - " → em-dash (MoodPresetManager.cleanPresetName parity).
        XCTAssertEqual(VibeLibrary.cleanName("SpinViz_Chalk"), "SpinViz Chalk")
        XCTAssertEqual(VibeLibrary.cleanName("Geiss - Cosmic Dust"), "Geiss — Cosmic Dust")
        XCTAssertEqual(VibeLibrary.cleanName("  plain  "), "plain")
    }

    func testDisplayNamesAreCleaned() {
        let lib = VibeLibrary.build(fromPaths: paths)
        XCTAssertEqual(lib.preset(id: "ambient/SpinViz_Chalk")?.displayName, "SpinViz Chalk")
    }

    func testVibePresetsSortedByDisplayName() {
        let lib = VibeLibrary.build(fromPaths: [
            "/p/ambient/Zebra.milk",
            "/p/ambient/apple.milk",
            "/p/ambient/Mango.milk",
        ])
        XCTAssertEqual(lib.vibe(id: "ambient")?.presets.map(\.displayName),
                       ["apple", "Mango", "Zebra"])
    }

    func testPresetIDForPath() {
        XCTAssertEqual(VibeLibrary.presetID(forPath: "/a/b/presets/sparkle/Shiny Thing.milk"),
                       "sparkle/Shiny Thing")
        XCTAssertNil(VibeLibrary.presetID(forPath: "/a/b/presets/sparkle/readme.txt"))
    }

    func testUnknownCategoriesSortAlphabeticallyAfterCanonical() {
        let lib = VibeLibrary.build(fromPaths: [
            "/p/bbb/x.milk", "/p/aaa/y.milk", "/p/dancer/z.milk",
        ])
        XCTAssertEqual(lib.vibes.map(\.id), ["dancer", "aaa", "bbb"])
    }

    func testParseStarterListIgnoresCommentsAndBlankLines() {
        let text = """
        # comment
        ambient/SpinViz - Desert Sunset
        dancer/foo.milk

        particles/bar
        """
        let set = VibeLibrary.parseStarterList(text)
        XCTAssertEqual(set, [
            "ambient/SpinViz - Desert Sunset",
            "dancer/foo",
            "particles/bar",
        ])
    }

    func testSignatureSortsFirstInCanonicalOrder() {
        let lib = VibeLibrary.build(fromPaths: [
            "/p/ambient/x.milk", "/p/signature/SpinViz - Ion Tunnel.milk", "/p/particles/y.milk",
        ])
        XCTAssertEqual(lib.vibes.map(\.id), ["signature", "ambient", "particles"])
    }

    func testAllowListMatchesStemsWithTrailingWhitespace() throws {
        // A handful of bundled .milk stems end in a space ("… plumage .milk").
        // parseStarterList trims list lines, so the loader must trim stems too or
        // those presets silently drop from the starter pack.
        let fm = FileManager.default
        let root = fm.temporaryDirectory.appendingPathComponent("viz-allow-\(UUID().uuidString)")
        let dancer = root.appendingPathComponent("dancer", isDirectory: true)
        try fm.createDirectory(at: dancer, withIntermediateDirectories: true)
        defer { try? fm.removeItem(at: root) }
        try Data().write(to: dancer.appendingPathComponent("Lotus plumage .milk"))
        try Data().write(to: dancer.appendingPathComponent("Not listed.milk"))
        let lib = VibeLibrary.load(fromRoot: root, allowList: ["dancer/Lotus plumage"])
        XCTAssertEqual(lib.vibe(id: "dancer")?.presets.count, 1)
        // The preset keeps its raw (untrimmed) stem id — favorites persist on it.
        XCTAssertEqual(lib.vibe(id: "dancer")?.presets.first?.id, "dancer/Lotus plumage ")
    }

    func testEnsureCategoriesCreatesEmptyVibes() {
        let lib = VibeLibrary.build(
            fromPaths: ["/p/ambient/one.milk"],
            ensureCategories: ["ambient", "dancer", "ink"]
        )
        XCTAssertEqual(lib.vibe(id: "ambient")?.presets.count, 1)
        XCTAssertEqual(lib.vibe(id: "dancer")?.presets.count, 0)
        XCTAssertEqual(lib.vibe(id: "ink")?.presets.count, 0)
    }
}

// MARK: - RemoteNavPolicy

final class RemoteNavPolicyTests: XCTestCase {
    func testShortSelectIsPlayPause() {
        XCTAssertEqual(RemoteNavPolicy.selectAction(heldSeconds: 0.1), .playPause)
        XCTAssertEqual(
            RemoteNavPolicy.selectAction(heldSeconds: RemoteNavPolicy.longPressSeconds - 0.01),
            .playPause
        )
    }

    func testLongSelectOpensMenu() {
        XCTAssertEqual(
            RemoteNavPolicy.selectAction(heldSeconds: RemoteNavPolicy.longPressSeconds),
            .openMenu
        )
    }

    func testMenuKindIsRustFrameAware() {
        XCTAssertEqual(RemoteNavPolicy.menuKind(displayMode: .photos), .photosMenu)
        XCTAssertEqual(RemoteNavPolicy.menuKind(displayMode: .visualizer), .vibeBrowser)
    }

    func testChannelIndexCycles() {
        XCTAssertEqual(RemoteNavPolicy.cycleChannelIndex(current: 0, size: 3, delta: 1), 1)
        XCTAssertEqual(RemoteNavPolicy.cycleChannelIndex(current: 2, size: 3, delta: 1), 0)
        XCTAssertEqual(RemoteNavPolicy.cycleChannelIndex(current: 0, size: 3, delta: -1), 2)
    }
}

// MARK: - VibeFavorites

final class VibeFavoritesTests: XCTestCase {
    private var defaults: UserDefaults!
    private let suite = "VibeFavoritesTests"

    override func setUp() {
        super.setUp()
        defaults = UserDefaults(suiteName: suite)
        defaults.removePersistentDomain(forName: suite)
    }

    override func tearDown() {
        defaults.removePersistentDomain(forName: suite)
        super.tearDown()
    }

    func testToggleAddsThenRemoves() {
        let fav = VibeFavorites(defaults: defaults)
        XCTAssertFalse(fav.isFavorite("ambient/A"))
        XCTAssertTrue(fav.toggle("ambient/A"), "first toggle adds → returns true")
        XCTAssertTrue(fav.isFavorite("ambient/A"))
        XCTAssertEqual(fav.count, 1)
        XCTAssertFalse(fav.toggle("ambient/A"), "second toggle removes → returns false")
        XCTAssertFalse(fav.isFavorite("ambient/A"))
        XCTAssertEqual(fav.count, 0)
    }

    func testPersistsAcrossInstances() {
        VibeFavorites(defaults: defaults).toggle("sparkle/B")
        let reloaded = VibeFavorites(defaults: defaults)
        XCTAssertTrue(reloaded.isFavorite("sparkle/B"))
        XCTAssertEqual(reloaded.ids, ["sparkle/B"])
    }

    func testPreservesInsertionOrder() {
        let fav = VibeFavorites(defaults: defaults)
        fav.toggle("a/1")
        fav.toggle("b/2")
        fav.toggle("a/3")
        fav.toggle("b/2") // remove the middle one
        XCTAssertEqual(fav.ids, ["a/1", "a/3"])
    }
}

// MARK: - VibeState

@MainActor
final class VibeStateTests: XCTestCase {
    private let suite = "VibeStateTests"

    private func makeLibrary() -> VibeLibrary {
        VibeLibrary.build(fromPaths: [
            "/p/ambient/Calm One.milk",
            "/p/ambient/Calm Two.milk",
            "/p/sparkle/Glitter.milk",
            "/p/sparkle/Shimmer.milk",
            "/p/sparkle/Twinkle.milk",
        ])
    }

    private func makeState(
        vibe: String = "ambient",
        mode: VibeState.ShuffleMode = .off,
        duration: Int = 30
    ) -> VibeState {
        let defaults = UserDefaults(suiteName: suite)!
        defaults.removePersistentDomain(forName: suite)
        return VibeState(
            library: makeLibrary(),
            favorites: VibeFavorites(defaults: defaults),
            selectedVibeID: vibe,
            shuffleMode: mode,
            shuffleDuration: duration,
            persists: false
        )
    }

    func testBrowseListIsSelectedVibeSorted() {
        let state = makeState(vibe: "sparkle")
        XCTAssertEqual(state.browsePresets.map(\.displayName), ["Glitter", "Shimmer", "Twinkle"])
        XCTAssertEqual(state.playlistPaths.first, "/p/sparkle/Glitter.milk")
    }

    func testAllModeOverridesVibeSelection() {
        let state = makeState(vibe: "ambient", mode: .all)
        XCTAssertEqual(state.browsePresets.count, 5, "All mode plays the whole library")
    }

    func testAutoAdvanceMapping() {
        XCTAssertNil(makeState(mode: .off).autoAdvanceInterval, "Off holds the preset forever")
        XCTAssertFalse(makeState(mode: .off).advanceRandomly)
        let vibing = makeState(mode: .vibe, duration: 60)
        XCTAssertEqual(vibing.autoAdvanceInterval, 60)
        XCTAssertTrue(vibing.advanceRandomly)
        XCTAssertTrue(makeState(mode: .all).advanceRandomly)
    }

    func testUnknownVibeFallsBackToAmbient() {
        // Library has no signature vibe → the chain lands on ambient.
        let state = makeState(vibe: "no-such-vibe")
        XCTAssertEqual(state.selectedVibeID, "ambient")
    }

    func testUnknownVibePrefersSignatureWhenPresent() {
        let library = VibeLibrary.build(fromPaths: [
            "/p/ambient/Calm One.milk",
            "/p/signature/SpinViz - Ion Tunnel.milk",
        ])
        let state = VibeState(
            library: library,
            favorites: VibeFavorites(defaults: UserDefaults(suiteName: suite)!),
            selectedVibeID: "no-such-vibe",
            persists: false
        )
        XCTAssertEqual(state.selectedVibeID, "signature")
    }

    func testShuffleDurationsInclude45sDwell() {
        XCTAssertEqual(VibeState.shuffleDurations, [30, 45, 60, 90])
    }

    func testFavoritesVibeShowsResolvedSortedFavorites() {
        let state = makeState()
        state.toggleFavorite("sparkle/Twinkle")
        state.toggleFavorite("ambient/Calm One")
        state.toggleFavorite("gone/Missing") // dangling id → hidden, not crashed on
        state.selectVibe(VibeState.favoritesVibeID)
        XCTAssertEqual(state.browsePresets.map(\.id), ["ambient/Calm One", "sparkle/Twinkle"])
        XCTAssertEqual(state.vibePresetCount(VibeState.favoritesVibeID), 2)
    }

    func testFavoritesDrivePlaylistOnlyWhenBrowsingFavoritesOutsideAllMode() {
        let state = makeState()
        XCTAssertFalse(state.favoritesDrivePlaylist)
        state.selectVibe(VibeState.favoritesVibeID)
        XCTAssertTrue(state.favoritesDrivePlaylist)
        state.setShuffleMode(.all)
        XCTAssertFalse(state.favoritesDrivePlaylist, "All mode plays everything — favorites edits don't swap the playlist")
    }

    func testNoteCurrentPresetDerivesIdAndIndex() {
        let state = makeState(vibe: "sparkle")
        state.noteCurrentPreset(path: "/p/sparkle/Shimmer.milk")
        XCTAssertEqual(state.currentPresetID, "sparkle/Shimmer")
        XCTAssertEqual(state.currentBrowseIndex, 1)
        XCTAssertEqual(state.currentPresetDisplayName, "Shimmer")
    }

    func testCurrentPresetOutsideBrowseListHasNoIndexButCleanName() {
        let state = makeState(vibe: "ambient")
        state.noteCurrentPreset(path: "/p/sparkle/Glitter.milk")
        XCTAssertNil(state.currentBrowseIndex)
        XCTAssertEqual(state.currentPresetDisplayName, "Glitter")
    }

    func testToggleFavoriteCurrent() {
        let state = makeState(vibe: "ambient")
        XCTAssertNil(state.toggleFavoriteCurrent(), "nothing on screen yet")
        state.noteCurrentPreset(path: "/p/ambient/Calm Two.milk")
        let result = state.toggleFavoriteCurrent()
        XCTAssertEqual(result?.name, "Calm Two")
        XCTAssertEqual(result?.isFavorite, true)
        XCTAssertTrue(state.isFavorite("ambient/Calm Two"))
        XCTAssertEqual(state.toggleFavoriteCurrent()?.isFavorite, false)
    }

    func testVibeIDsPrependFavorites() {
        let state = makeState()
        XCTAssertEqual(state.vibeIDs, ["favorites", "ambient", "sparkle"])
        XCTAssertEqual(state.vibeDisplayName("favorites"), "Favorites")
        XCTAssertEqual(state.vibeDisplayName("ambient"), "Ambient")
    }
}
