// ABOUTME: Pure tests for the tvOS Vibes browse snapshot, ID-based selection generations,
// ABOUTME: open-at-current anchors, structural re-anchoring and favorites fallbacks.

import XCTest

final class VibeBrowsePolicyTests: XCTestCase {
    private func preset(_ id: String) -> VibeLibrary.Preset {
        let parts = id.split(separator: "/", maxSplits: 1).map(String.init)
        return VibeLibrary.Preset(
            id: id,
            category: parts.first ?? "vibe",
            path: "/p/\(id).milk",
            displayName: id
        )
    }

    private func snapshot(
        _ ids: [String],
        revision: Int = 1,
        vibeID: String = "ambient",
        all: Bool = false,
        showsDuration: Bool = true,
        favorites: Bool = false
    ) -> VibeBrowseSnapshot {
        VibeBrowseSnapshot(
            revision: revision,
            presets: ids.map(preset),
            vibeID: vibeID,
            isAllShuffle: all,
            showsDuration: showsDuration,
            isFavoritesScope: favorites
        )
    }

    // MARK: - Snapshot

    func testIndexMapIsO1AndDuplicateIdsResolveToFirst() {
        let snap = snapshot(["a/1", "a/2", "a/3"])
        XCTAssertEqual(snap.index(of: "a/1"), 0)
        XCTAssertEqual(snap.index(of: "a/3"), 2)
        XCTAssertNil(snap.index(of: "a/missing"))
        XCTAssertEqual(snap.paths, ["/p/a/1.milk", "/p/a/2.milk", "/p/a/3.milk"])
        XCTAssertEqual(snap.count, 3)
    }

    // MARK: - Open-at-current

    func testOpenTargetFocusesCurrentWhenPresent() {
        let snap = snapshot(["a/1", "a/2", "a/3"])
        XCTAssertEqual(VibeBrowsePolicy.openTarget(snap, currentPresetID: "a/2"), .preset("a/2"))
        XCTAssertNil(VibeBrowsePolicy.defaultFocusTarget(snap, currentPresetID: "a/2"),
                     "no header default may race a preset row's open focus")
    }

    func testOpenTargetFallsBackToFirstWhenCurrentAbsent() {
        let snap = snapshot(["a/1", "a/2"])
        XCTAssertEqual(VibeBrowsePolicy.openTarget(snap, currentPresetID: "b/9"), .preset("a/1"))
        XCTAssertEqual(VibeBrowsePolicy.openTarget(snap, currentPresetID: nil), .preset("a/1"))
    }

    func testEmptyListFallsBackToVibeOrDoneInAllMode() {
        let normal = snapshot([], all: false)
        XCTAssertEqual(VibeBrowsePolicy.openTarget(normal, currentPresetID: "a/1"), .vibeChip("ambient"))
        XCTAssertEqual(VibeBrowsePolicy.defaultFocusTarget(normal, currentPresetID: "a/1"), .vibeChip("ambient"))

        let all = snapshot([], all: true)
        XCTAssertEqual(VibeBrowsePolicy.openTarget(all, currentPresetID: "a/1"), .done)
    }

    func testEntryAnchorPrefersCurrentThenFirst() {
        let snap = snapshot(["a/1", "a/2", "a/3"])
        XCTAssertEqual(VibeBrowsePolicy.entryAnchorID(snap, currentPresetID: "a/3"), "a/3")
        XCTAssertEqual(VibeBrowsePolicy.entryAnchorID(snap, currentPresetID: "gone/x"), "a/1")
        XCTAssertNil(VibeBrowsePolicy.entryAnchorID(snapshot([]), currentPresetID: "a/1"))
    }

    // MARK: - Structural classification

    func testClassifyVibeOrderFavorites() {
        let base = snapshot(["a/1", "a/2"], vibeID: "ambient", favorites: false)
        let newVibe = snapshot(["b/1"], revision: 2, vibeID: "sparkle", favorites: false)
        XCTAssertEqual(VibeBrowsePolicy.classify(old: base, new: newVibe), .vibe)

        let reordered = snapshot(["a/2", "a/1"], revision: 2)
        XCTAssertEqual(VibeBrowsePolicy.classify(old: base, new: reordered), .order)

        let favOld = snapshot(["a/1", "a/2"], vibeID: "favorites", favorites: true)
        let favNew = snapshot(["a/1"], revision: 2, vibeID: "favorites", favorites: true)
        XCTAssertEqual(VibeBrowsePolicy.classify(old: favOld, new: favNew), .favoritesMembership)
    }

    // MARK: - Re-anchoring

    func testVibeChangeKeepsFocusOnVibeControlAndSetsEntryAnchor() {
        let old = snapshot(["a/1", "a/2"], vibeID: "ambient")
        let new = snapshot(["b/1", "b/2"], revision: 2, vibeID: "sparkle")
        let decision = VibeBrowsePolicy.reanchor(
            old: old, new: new, focused: .vibeChip("ambient"), currentPresetID: "b/2"
        )
        XCTAssertEqual(decision.focus, .vibeChip("sparkle"))
        XCTAssertEqual(decision.anchorPresetID, "b/2", "entry anchor is the current preset if it survives")
    }

    func testVibeChangeFromPresetRowStillLandsOnVibeControl() {
        let old = snapshot(["a/1", "a/2"], vibeID: "ambient")
        let new = snapshot(["b/1"], revision: 2, vibeID: "sparkle")
        let decision = VibeBrowsePolicy.reanchor(
            old: old, new: new, focused: .preset("a/1"), currentPresetID: "gone/x"
        )
        XCTAssertEqual(decision.focus, .vibeChip("sparkle"))
        XCTAssertEqual(decision.anchorPresetID, "b/1")
    }

    func testShuffleOrderPreservesFocusedSurvivingPreset() {
        let old = snapshot(["a/1", "a/2", "a/3"], vibeID: "ambient")
        let new = snapshot(["a/3", "a/1", "a/2"], revision: 2, vibeID: "ambient")
        let decision = VibeBrowsePolicy.reanchor(
            old: old, new: new, focused: .preset("a/2"), currentPresetID: "a/1"
        )
        XCTAssertEqual(decision.focus, .preset("a/2"), "focused surviving id wins over current")
        XCTAssertEqual(decision.anchorPresetID, "a/2")
    }

    func testShuffleOrderFallsBackToCurrentThenNearestThenFirst() {
        let old = snapshot(["a/1", "a/2", "a/3"])
        // Focused not surviving, current present → current.
        let dropFocused = snapshot(["a/2", "a/3"], revision: 2)
        XCTAssertEqual(
            VibeBrowsePolicy.reanchor(old: old, new: dropFocused, focused: .preset("a/1"), currentPresetID: "a/3").focus,
            .preset("a/3")
        )
        // Neither surviving → nearest index clamped.
        let dropBoth = snapshot(["a/3", "a/4"], revision: 2) // old a/1 was index 0 → nearest index 0
        XCTAssertEqual(
            VibeBrowsePolicy.reanchor(old: old, new: dropBoth, focused: .preset("a/1"), currentPresetID: "a/2").focus,
            .preset("a/3")
        )
        // Old index 2, new count 1 → clamp to last (only row).
        let shorter = snapshot(["a/9"], revision: 2)
        XCTAssertEqual(
            VibeBrowsePolicy.reanchor(old: old, new: shorter, focused: .preset("a/3"), currentPresetID: nil).focus,
            .preset("a/9")
        )
        // Empty → Vibe fallback.
        let empty = snapshot([], revision: 2)
        XCTAssertEqual(
            VibeBrowsePolicy.reanchor(old: old, new: empty, focused: .preset("a/1"), currentPresetID: nil).focus,
            .vibeChip("ambient")
        )
    }

    func testShuffleAllPreservesFocusedSurvivingIdAcrossVibe() {
        // Current is in All mode; flipping Vibe↔All is an order change (vibeID unchanged).
        let old = snapshot(["a/1", "a/2"], vibeID: "ambient")
        let all = snapshot(["a/1", "a/2", "b/1", "b/2"], revision: 2, vibeID: "ambient", all: true)
        let decision = VibeBrowsePolicy.reanchor(
            old: old, new: all, focused: .preset("a/2"), currentPresetID: "a/1"
        )
        XCTAssertEqual(decision.focus, .preset("a/2"))
    }

    func testDurationHiddenMovesFocusToShuffle() {
        let old = snapshot(["a/1"], showsDuration: true)
        let new = snapshot(["a/1"], revision: 2, showsDuration: false)
        let decision = VibeBrowsePolicy.reanchor(
            old: old, new: new, focused: .duration, currentPresetID: "a/1"
        )
        XCTAssertEqual(decision.focus, .shuffle)
    }

    func testShuffleAllDisablesVibeChipsSoFocusMovesToShuffle() {
        let old = snapshot(["a/1"], all: false)
        let new = snapshot(["a/1", "b/1"], revision: 2, all: true)
        let decision = VibeBrowsePolicy.reanchor(
            old: old, new: new, focused: .vibeChip("ambient"), currentPresetID: "a/1"
        )
        XCTAssertEqual(decision.focus, .shuffle)
    }

    func testControlFocusSurvivesOrderChange() {
        let old = snapshot(["a/1", "a/2"])
        let new = snapshot(["a/2", "a/1"], revision: 2)
        let decision = VibeBrowsePolicy.reanchor(
            old: old, new: new, focused: .shuffle, currentPresetID: "a/1"
        )
        XCTAssertNil(decision.focus)
        XCTAssertEqual(decision.anchorPresetID, "a/1")
    }

    // MARK: - Removing a focused favorite

    func testRemovingFocusedFavoriteFocusesNextRow() {
        let old = snapshot(["f/1", "f/2", "f/3"], vibeID: "favorites", favorites: true)
        let new = snapshot(["f/1", "f/3"], revision: 2, vibeID: "favorites", favorites: true)
        let decision = VibeBrowsePolicy.reanchor(
            old: old, new: new, focused: .preset("f/2"), currentPresetID: "f/1"
        )
        XCTAssertEqual(decision.focus, .preset("f/3"), "old next row occupies the removed slot")
        XCTAssertEqual(decision.anchorPresetID, "f/3")
    }

    func testRemovingLastFocusedFavoriteFocusesPreviousRow() {
        let old = snapshot(["f/1", "f/2", "f/3"], vibeID: "favorites", favorites: true)
        let new = snapshot(["f/1", "f/2"], revision: 2, vibeID: "favorites", favorites: true)
        let decision = VibeBrowsePolicy.reanchor(
            old: old, new: new, focused: .preset("f/3"), currentPresetID: "f/1"
        )
        XCTAssertEqual(decision.focus, .preset("f/2"))
    }

    func testRemovingLastRemainingFavoriteFallsBackToVibe() {
        let old = snapshot(["f/1"], vibeID: "favorites", favorites: true)
        let new = snapshot([], revision: 2, vibeID: "favorites", favorites: true)
        let decision = VibeBrowsePolicy.reanchor(
            old: old, new: new, focused: .preset("f/1"), currentPresetID: "f/1"
        )
        XCTAssertEqual(decision.focus, .vibeChip("favorites"))
        XCTAssertNil(decision.anchorPresetID)
    }

    func testRemovingNonFocusedFavoriteLeavesFocusAlone() {
        let old = snapshot(["f/1", "f/2", "f/3"], vibeID: "favorites", favorites: true)
        let new = snapshot(["f/1", "f/3"], revision: 2, vibeID: "favorites", favorites: true)
        let decision = VibeBrowsePolicy.reanchor(
            old: old, new: new, focused: .preset("f/1"), currentPresetID: "f/1"
        )
        XCTAssertNil(decision.focus)
    }

    func testNoRevisionChangeIsANoOp() {
        let old = snapshot(["a/1"])
        let decision = VibeBrowsePolicy.reanchor(
            old: old, new: old, focused: .preset("a/1"), currentPresetID: "a/1"
        )
        XCTAssertEqual(decision, VibeReanchor(focus: nil, anchorPresetID: nil))
    }
}

// MARK: - VibeState snapshot + selection generation

@MainActor
final class VibeStateBrowseSnapshotTests: XCTestCase {
    private let suite = "VibeStateBrowseSnapshotTests"

    private func makeState(
        vibe: String = "sparkle",
        mode: VibeState.ShuffleMode = .off
    ) -> VibeState {
        let defaults = UserDefaults(suiteName: suite)!
        defaults.removePersistentDomain(forName: suite)
        let lib = VibeLibrary.build(fromPaths: [
            "/p/ambient/Calm One.milk",
            "/p/ambient/Calm Two.milk",
            "/p/sparkle/Glitter.milk",
            "/p/sparkle/Shimmer.milk",
            "/p/sparkle/Twinkle.milk",
        ])
        return VibeState(
            library: lib,
            favorites: VibeFavorites(defaults: defaults),
            selectedVibeID: vibe,
            shuffleMode: mode,
            shuffleDuration: 30,
            persists: false
        )
    }

    func testInitialSnapshotHasRevisionAndIDMap() {
        let state = makeState()
        let snap = state.browseSnapshot
        XCTAssertEqual(snap.revision, state.browseRevision)
        XCTAssertEqual(snap.ids, ["sparkle/Glitter", "sparkle/Shimmer", "sparkle/Twinkle"])
        XCTAssertEqual(snap.index(of: "sparkle/Shimmer"), 1)
        XCTAssertEqual(state.playlistPaths, snap.paths)
    }

    func testMetadataChangesDoNotRebuildSnapshot() {
        let state = makeState()
        let before = state.browseSnapshot
        state.noteCurrentPreset(path: "/p/sparkle/Shimmer.milk")
        // Favoriting outside the Favorites vibe only updates hearts — not membership.
        state.toggleFavorite("sparkle/Glitter")
        XCTAssertEqual(state.browseSnapshot.revision, before.revision)
        XCTAssertEqual(state.browseSnapshot.revision, state.browseRevision)
        XCTAssertEqual(state.browseSnapshot.ids, before.ids)
        XCTAssertEqual(state.currentBrowseIndex, 1)
    }

    func testFavoritesMembershipRebuildsOnlyWhileBrowsingFavorites() {
        let state = makeState(vibe: VibeState.favoritesVibeID)
        let rev0 = state.browseRevision
        state.toggleFavorite("sparkle/Glitter")
        XCTAssertEqual(state.browseRevision, rev0 + 1)
        XCTAssertEqual(state.browseSnapshot.ids, ["sparkle/Glitter"])
        XCTAssertTrue(state.browseSnapshot.isFavoritesScope)

        state.selectVibe("sparkle")
        let rev1 = state.browseRevision
        state.toggleFavorite("sparkle/Shimmer")
        XCTAssertEqual(state.browseRevision, rev1, "non-Favorites vibe: heart only")
    }

    func testVibeAndShuffleChangeRevisionDurationDoesNot() {
        let state = makeState()
        let rev0 = state.browseRevision
        state.setShuffleDuration(60)
        XCTAssertEqual(state.browseRevision, rev0, "duration is not structural")
        state.setShuffleMode(.all)
        XCTAssertEqual(state.browseRevision, rev0 + 1)
        XCTAssertEqual(state.browseSnapshot.count, 5)
        state.selectVibe("ambient")
        XCTAssertEqual(state.browseRevision, rev0 + 2)
        XCTAssertEqual(state.browseSnapshot.count, 5, "All mode overrides vibe list")
        XCTAssertEqual(state.browseSnapshot.vibeID, "ambient")
    }

    func testSelectingSameVibeDoesNotBumpRevision() {
        let state = makeState()
        let rev0 = state.browseRevision
        state.selectVibe("sparkle")
        XCTAssertEqual(state.browseRevision, rev0)
    }

    func testSelectionResolvesIDAtCurrentGeneration() {
        let state = makeState()
        let snap = state.browseSnapshot
        let gen0 = state.selectionGeneration
        XCTAssertEqual(state.resolveSelection(presetID: "sparkle/Twinkle", revision: snap.revision), 2)
        XCTAssertEqual(state.selectionGeneration, gen0 + 1)

        // Structural change: the old (id, revision) pair is rejected, never remapped.
        state.selectVibe("ambient")
        let stale = state.browseSnapshot.revision
        state.setShuffleMode(.all)
        XCTAssertNil(state.resolveSelection(presetID: "sparkle/Twinkle", revision: stale))
        XCTAssertEqual(state.selectionGeneration, gen0 + 1, "rejected selection does not execute")

        // Vanished id at the current revision is rejected too.
        XCTAssertNil(state.resolveSelection(presetID: "sparkle/Gone", revision: state.browseSnapshot.revision))
    }

    func testFavoritesSelectionAtRightRevisionAfterRemovalIsRejected() {
        let state = makeState(vibe: VibeState.favoritesVibeID)
        state.toggleFavorite("sparkle/Glitter")
        state.toggleFavorite("sparkle/Shimmer")
        let before = state.browseSnapshot
        state.toggleFavorite("sparkle/Glitter") // removes membership → new revision
        XCTAssertNil(state.resolveSelection(presetID: "sparkle/Shimmer", revision: before.revision),
                     "a row rendered at an older revision must not jump after a structural change")
        XCTAssertEqual(state.resolveSelection(presetID: "sparkle/Shimmer",
                                              revision: state.browseSnapshot.revision), 0)
    }
}
