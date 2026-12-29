// ABOUTME: State machine for the Vibes browser — selected vibe, shuffle mode/duration,
// ABOUTME: favorites, and the current preset; computes the engine playlist + persists choices.
//
// The invariant that keeps everything simple: THE LIST THE BROWSER SHOWS IS THE PLAYLIST
// THE ENGINE PLAYS, index-aligned. Selecting row N is exactly `jump(N)`; there is no
// name-matching between display order and playlist order (the Android favorites headache).
// ContentView owns pushing `playlistPaths` / auto-advance into ProjectMController whenever
// a mutator here changes them.

import Foundation
import Observation

@MainActor
@Observable
final class VibeState {
    /// Android VibeSettings.ShuffleMode parity: Off = hold the selected preset forever,
    /// Vibe = random walk within the selected vibe, All = random walk across the library.
    enum ShuffleMode: String, CaseIterable, Identifiable {
        case off, vibe, all
        var id: String { rawValue }
        var displayName: String {
            switch self {
            case .off: return "Off"
            case .vibe: return "Vibe"
            case .all: return "All"
            }
        }
    }

    /// The pseudo-vibe the browser prepends before the real categories (Android parity:
    /// Favorites is Mood.entries[0]).
    static let favoritesVibeID = "favorites"
    /// Android's duration options (seconds), plus 45 s — the signature rotation's
    /// contrast-sequenced dwell (and the tvOS out-of-box default).
    static let shuffleDurations = [30, 45, 60, 90]

    let library: VibeLibrary
    let favorites: VibeFavorites

    private(set) var selectedVibeID: String
    private(set) var shuffleMode: ShuffleMode
    private(set) var shuffleDuration: Int
    /// Stable id of the preset currently on screen (from the engine's preset callback).
    private(set) var currentPresetID: String?
    /// Bumped on every favorites mutation so SwiftUI rows depending on favorite state
    /// refresh (VibeFavorites itself isn't @Observable).
    private(set) var favoritesVersion = 0
    /// Bumped when a new snapshot is published (revision). Used to reject stale
    /// panel focus/selection work after a newer structural change.
    private(set) var browseRevision = 0
    /// The immutable browse snapshot the panel renders. Recomputed only on a structural
    /// change (vibe, shuffle order, cinematic pref, favorites membership while browsing
    /// Favorites). Returned by reference so a metadata update (now playing, heart) never
    /// changes its identity and never rebuilds the 9k-row list.
    private(set) var browseSnapshot: VibeBrowseSnapshot
    /// Every panel selection submits the preset id + the revision it was displayed at;
    /// the engine index is resolved here at execution time (no stale captured index).
    private(set) var selectionGeneration = 0

    /// When false (tests), mutations skip UserDefaults persistence.
    private let persists: Bool
    /// In-memory copy of the cinematic Ambient pref. ContentView keeps it in sync with
    /// `ServerConfig.cinematicAmbient`; tests pass it explicitly (default off when `persists` is false).
    private(set) var cinematicAmbientEnabled: Bool

    init(
        library: VibeLibrary,
        favorites: VibeFavorites = VibeFavorites(),
        selectedVibeID: String? = nil,
        shuffleMode: ShuffleMode? = nil,
        shuffleDuration: Int? = nil,
        cinematicAmbientEnabled: Bool? = nil,
        persists: Bool = true
    ) {
        self.library = library
        self.favorites = favorites
        self.persists = persists
        let wantedVibe = selectedVibeID ?? (persists ? ServerConfig.vibeID : "signature")
        let resolvedVibe = Self.sanitizeVibeID(wantedVibe, library: library)
        let resolvedShuffle = shuffleMode
            ?? (persists ? ShuffleMode(rawValue: ServerConfig.vibeShuffleModeRaw) ?? .vibe : .vibe)
        let resolvedDuration = shuffleDuration
            ?? (persists ? ServerConfig.vibeShuffleDuration : Self.shuffleDurations[0])
        let resolvedCinematic = cinematicAmbientEnabled
            ?? (persists ? ServerConfig.cinematicAmbient : false)
        self.selectedVibeID = resolvedVibe
        self.shuffleMode = resolvedShuffle
        self.shuffleDuration = resolvedDuration
        self.cinematicAmbientEnabled = resolvedCinematic
        // Placeholder (same structural token inputs as the real snapshot) — replaced by
        // recomputeBrowseSnapshot right after all stored properties are initialized.
        self.browseSnapshot = VibeBrowseSnapshot(
            revision: 0,
            presets: [],
            vibeID: resolvedVibe,
            isAllShuffle: resolvedShuffle == .all,
            showsDuration: resolvedShuffle != .off,
            isFavoritesScope: false
        )
        self.snapshotShuffleMode = resolvedShuffle
        self.snapshotCinematicScenes = resolvedCinematic && resolvedShuffle != .all
            && resolvedVibe == CinematicAmbientPolicy.ambientVibeID
        self.snapshotMembershipToken = 0 // favoritesVersion starts at 0
        self.recomputeBrowseSnapshot(force: true)
    }

    /// A stale/unknown vibe id (renamed folder, cleared pack) falls back to signature,
    /// then ambient, then the first available vibe. Favorites is always valid (may be empty).
    private static func sanitizeVibeID(_ id: String, library: VibeLibrary) -> String {
        if id == favoritesVibeID || library.vibe(id: id) != nil { return id }
        if library.vibe(id: "signature") != nil { return "signature" }
        if library.vibe(id: "ambient") != nil { return "ambient" }
        return library.vibes.first?.id ?? favoritesVibeID
    }

    // MARK: - Derived lists

    /// Browsable vibe ids: Favorites first, then the library's canonical order.
    var vibeIDs: [String] { [Self.favoritesVibeID] + library.vibes.map(\.id) }

    func vibeDisplayName(_ id: String) -> String {
        if id == Self.favoritesVibeID { return "Favorites" }
        return library.vibe(id: id)?.displayName ?? id
    }

    func vibePresetCount(_ id: String) -> Int {
        if id == Self.favoritesVibeID { return favoritePresets.count }
        if cinematicAmbientEnabled, shuffleMode != .all, id == CinematicAmbientPolicy.ambientVibeID {
            return CinematicCatalog.browsePresets.count
        }
        return library.vibe(id: id)?.presets.count ?? 0
    }

    /// Cinematic overlay: Ambient vibe + pref on + not All-shuffle. Favorites stay milks.
    var showsCinematicScenes: Bool {
        cinematicAmbientEnabled
            && selectedVibeID == CinematicAmbientPolicy.ambientVibeID
            && shuffleMode != .all
    }

    /// Favorites resolved against the live library (dangling ids from a removed preset
    /// are hidden, not crashed on), display-sorted.
    var favoritePresets: [VibeLibrary.Preset] {
        _ = favoritesVersion // observation dependency
        return favorites.ids
            .compactMap { library.preset(id: $0) }
            .sorted { $0.displayName.localizedCaseInsensitiveCompare($1.displayName) == .orderedAscending }
    }

    /// The rows the browser shows == the playlist the engine plays (index-aligned).
    /// All-mode overrides the vibe selection, exactly like Android's browser.
    /// When cinematic Ambient is on, Ambient's list is the six GLSL scenes (not the 28 milks).
    /// Reads the revisioned snapshot — never rebuilds the list per body evaluation.
    var browsePresets: [VibeLibrary.Preset] { browseSnapshot.presets }

    /// Browsing Favorites outside All mode: the only scope where a favorites mutation
    /// changes list membership. Elsewhere it only updates hearts.
    var browsingFavorites: Bool {
        shuffleMode != .all && selectedVibeID == Self.favoritesVibeID
    }

    /// Rebuild the browse snapshot when its structural inputs changed; bump the revision
    /// only when they did. A metadata mutation (now playing, a heart) is a no-op here —
    /// the snapshot keeps its identity.
    private func recomputeBrowseSnapshot(force: Bool = false) {
        let favoritesScope = browsingFavorites
        // Favorites ordering depends on favoritesVersion; everything else does not.
        let membershipToken = favoritesScope ? favoritesVersion : 0
        if !force,
           membershipToken == snapshotMembershipToken,
           selectedVibeID == browseSnapshot.vibeID,
           shuffleMode == snapshotShuffleMode,
           showsCinematicScenes == snapshotCinematicScenes {
            return
        }
        let presets: [VibeLibrary.Preset]
        if shuffleMode == .all {
            presets = library.allPresets
        } else if selectedVibeID == Self.favoritesVibeID {
            presets = favoritePresets
        } else if showsCinematicScenes {
            presets = CinematicCatalog.browsePresets
        } else {
            presets = library.vibe(id: selectedVibeID)?.presets ?? []
        }
        snapshotMembershipToken = membershipToken
        snapshotShuffleMode = shuffleMode
        snapshotCinematicScenes = showsCinematicScenes
        let nextRevision = browseRevision + 1
        browseRevision = nextRevision
        browseSnapshot = VibeBrowseSnapshot(
            revision: nextRevision,
            presets: presets,
            vibeID: selectedVibeID,
            isAllShuffle: shuffleMode == .all,
            showsDuration: shuffleMode != .off,
            isFavoritesScope: favoritesScope
        )
    }

    /// What the engine should be playing from, in browse order.
    var playlistPaths: [String] { browseSnapshot.paths }

    /// nil = hold the current preset forever (shuffle Off).
    var autoAdvanceInterval: TimeInterval? {
        shuffleMode == .off ? nil : TimeInterval(shuffleDuration)
    }

    /// Random-walk auto-advance whenever shuffling (Android sets projectM shuffle=true
    /// for Vibe and All).
    var advanceRandomly: Bool { shuffleMode != .off }

    /// Index of the on-screen preset within the browse list, if it's there (O(1) map).
    var currentBrowseIndex: Int? {
        guard let id = currentPresetID else { return nil }
        return browseSnapshot.index(of: id)
    }

    /// Display name for the on-screen preset (falls back to cleaning the raw stem so
    /// even a preset outside the library — e.g. stale playlist — reads nicely).
    var currentPresetDisplayName: String? {
        guard let id = currentPresetID else { return nil }
        if let preset = library.preset(id: id) { return preset.displayName }
        if let scene = CinematicCatalog.scenes.first(where: { $0.id == id }) { return scene.displayName }
        if let row = browsePresets.first(where: { $0.id == id }) { return row.displayName }
        return VibeLibrary.cleanName(String(id.split(separator: "/").last ?? Substring(id)))
    }

    // MARK: - Mutations (ContentView re-applies the engine playlist after these)

    func selectVibe(_ id: String) {
        selectedVibeID = Self.sanitizeVibeID(id, library: library)
        if persists { ServerConfig.vibeID = selectedVibeID }
        recomputeBrowseSnapshot()
    }

    func setShuffleMode(_ mode: ShuffleMode) {
        shuffleMode = mode
        if persists { ServerConfig.vibeShuffleModeRaw = mode.rawValue }
        // Duration-only changes are not structural; a shuffle mode flip is.
        recomputeBrowseSnapshot()
    }

    func setShuffleDuration(_ seconds: Int) {
        shuffleDuration = seconds
        if persists { ServerConfig.vibeShuffleDuration = seconds }
    }

    func setCinematicAmbientEnabled(_ enabled: Bool) {
        let structural = enabled != cinematicAmbientEnabled
        cinematicAmbientEnabled = enabled
        if structural { recomputeBrowseSnapshot() }
    }

    /// Engine callback: the preset at `path` is now on screen. Milk paths become
    /// `category/stem`; cinematic scene ids (`ambient/Moonlit Cloudsea`) pass through.
    func noteCurrentPreset(path: String) {
        currentPresetID = VibeLibrary.presetID(forPath: path) ?? path
    }

    func isFavorite(_ id: String) -> Bool {
        _ = favoritesVersion
        return favorites.isFavorite(id)
    }

    /// Toggle a preset in/out of favorites. Returns the new state. Rebuilds the snapshot
    /// only while browsing Favorites (membership); elsewhere just hearts update.
    @discardableResult
    func toggleFavorite(_ id: String) -> Bool {
        let nowFavorite = favorites.toggle(id)
        favoritesVersion += 1
        recomputeBrowseSnapshot()
        return nowFavorite
    }

    /// Resolve a panel selection at execution time. Returns the engine playlist index
    /// only when the preset id is still in the snapshot at the submitted revision;
    /// a stale generation (a structural change landed after the row was rendered) or
    /// a vanished id resolves to nil instead of jumping a different preset.
    func resolveSelection(presetID: String, revision: Int) -> Int? {
        guard revision == browseSnapshot.revision else { return nil }
        guard let index = browseSnapshot.index(of: presetID) else { return nil }
        selectionGeneration += 1
        return index
    }

    /// Toggle the on-screen preset (the stage long-press gesture). Returns the display
    /// name + new state for the toast, or nil when nothing is loaded yet.
    func toggleFavoriteCurrent() -> (name: String, isFavorite: Bool)? {
        guard let id = currentPresetID, let name = currentPresetDisplayName else { return nil }
        return (name, toggleFavorite(id))
    }

    /// True when a favorites mutation changes the active playlist (browsing Favorites
    /// outside All-mode) — ContentView must re-push the playlist then.
    var favoritesDrivePlaylist: Bool {
        browsingFavorites
    }

    // Snapshot inputs (compared in recomputeBrowseSnapshot).
    private var snapshotMembershipToken = -1
    private var snapshotShuffleMode: ShuffleMode = .vibe
    private var snapshotCinematicScenes = false
}
