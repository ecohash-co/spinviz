// ABOUTME: Pure revisioned browse-snapshot + focus/re-anchor policy for the tvOS Vibes panel.
// ABOUTME: Foundation-only (no SwiftUI/GL) so snapshot lookup and every focus fallback are unit-tested.

import Foundation

/// One immutable view of the preset rows the Vibes panel shows. Rebuilt only on a
/// structural change (selected vibe, shuffle order, cinematic Ambient, favorites
/// membership while browsing Favorites). Now-playing and favorite-heart changes are
/// metadata: they never rebuild this snapshot, never scroll, never move focus.
struct VibeBrowseSnapshot {
    /// Monotonic structural revision (1-based). Stale async focus/selection tokens are
    /// rejected against it.
    let revision: Int
    let presets: [VibeLibrary.Preset]
    /// Engine playlist paths for this snapshot (index-aligned with `presets`).
    let paths: [String]
    /// The selected vibe id (even while `isAllShuffle` overrides the list order).
    let vibeID: String
    let isAllShuffle: Bool
    /// False when shuffle is Off (the "Switch every" duration row is hidden).
    let showsDuration: Bool
    /// True when the list is the Favorites pseudo-vibe outside All mode — the only
    /// case where a favorites mutation changes list membership.
    let isFavoritesScope: Bool
    private let indexByID: [String: Int]

    init(
        revision: Int,
        presets: [VibeLibrary.Preset],
        vibeID: String,
        isAllShuffle: Bool,
        showsDuration: Bool,
        isFavoritesScope: Bool
    ) {
        self.revision = revision
        self.presets = presets
        self.paths = presets.map(\.path)
        self.vibeID = vibeID
        self.isAllShuffle = isAllShuffle
        self.showsDuration = showsDuration
        self.isFavoritesScope = isFavoritesScope
        var map: [String: Int] = [:]
        map.reserveCapacity(presets.count)
        for (index, preset) in presets.enumerated() where map[preset.id] == nil {
            map[preset.id] = index
        }
        self.indexByID = map
    }

    var count: Int { presets.count }
    var isEmpty: Bool { presets.isEmpty }
    var ids: [String] { presets.map(\.id) }

    /// First index of the stable preset id ("category/stem"), O(1).
    func index(of presetID: String) -> Int? { indexByID[presetID] }
    func contains(_ presetID: String) -> Bool { indexByID[presetID] != nil }
    func preset(at index: Int) -> VibeLibrary.Preset? {
        presets.indices.contains(index) ? presets[index] : nil
    }
}

/// Stable focus identity inside the tvOS Vibes panel. The panel owns its own
/// `@FocusState<VibeBrowserFocus?>`; every focusable control maps to one case so
/// re-anchoring is by identity, not by an integer row index.
enum VibeBrowserFocus: Hashable {
    case done
    case vibeChip(String)
    case shuffle
    case duration
    case settings
    case preset(String)

    /// True for option controls that sit above the preset list.
    var isControl: Bool {
        switch self {
        case .vibeChip, .shuffle, .duration, .settings: return true
        case .done, .preset: return false
        }
    }

    var presetID: String? {
        if case .preset(let id) = self { return id }
        return nil
    }
}

/// Which structural change produced a new snapshot (drives the re-anchor rule).
enum VibeBrowseStructuralChange: Equatable {
    case vibe
    case order
    case favoritesMembership
}

/// Result of reconciling focus after a structural revision.
struct VibeReanchor: Equatable {
    /// Focus target the panel should move to; nil leaves focus where it is.
    var focus: VibeBrowserFocus?
    /// Preset row to reveal / the list-entry anchor for the next Down into the list.
    var anchorPresetID: String?
}

/// Pure, unit-tested decisions for the Vibes panel: open-at-current, list entry anchor,
/// structural re-anchoring and fallbacks. No SwiftUI, no state.
enum VibeBrowsePolicy {
    /// Focus when the list is empty: Vibe chip so the user can recover (Done stays
    /// reachable); in All mode the chips are disabled, so fall back to Done.
    static func emptyFallback(_ snapshot: VibeBrowseSnapshot) -> VibeBrowserFocus {
        snapshot.isAllShuffle ? .done : .vibeChip(snapshot.vibeID)
    }

    /// Where Down enters the preset list: the current preset if it is in the list,
    /// otherwise the first row.
    static func entryAnchorID(_ snapshot: VibeBrowseSnapshot, currentPresetID: String?) -> String? {
        if let id = currentPresetID, snapshot.contains(id) { return id }
        return snapshot.presets.first?.id
    }

    /// Fresh open: current preset if present, else the first preset, else Vibe/Done.
    static func openTarget(_ snapshot: VibeBrowseSnapshot, currentPresetID: String?) -> VibeBrowserFocus {
        if let id = currentPresetID, snapshot.contains(id) { return .preset(id) }
        if let first = snapshot.presets.first { return .preset(first.id) }
        return emptyFallback(snapshot)
    }

    /// `.defaultFocus` is only the actual fallback: nil while a preset row owns the open
    /// focus request, so a header/control default can never race a deep row.
    static func defaultFocusTarget(
        _ snapshot: VibeBrowseSnapshot,
        currentPresetID: String?
    ) -> VibeBrowserFocus? {
        if case .preset = openTarget(snapshot, currentPresetID: currentPresetID) { return nil }
        return emptyFallback(snapshot)
    }

    static func classify(
        old: VibeBrowseSnapshot,
        new: VibeBrowseSnapshot
    ) -> VibeBrowseStructuralChange {
        if old.vibeID != new.vibeID { return .vibe }
        if old.isFavoritesScope && new.isFavoritesScope { return .favoritesMembership }
        return .order
    }

    /// Keep a control-focused user on a control that still exists; if their control
    /// disappeared (Duration row hidden, vibe chips disabled by All mode) move to Shuffle.
    static func controlFallback(
        _ new: VibeBrowseSnapshot,
        _ current: VibeBrowserFocus?
    ) -> VibeBrowserFocus? {
        guard let current else { return nil }
        switch current {
        case .vibeChip:
            return new.isAllShuffle ? .shuffle : nil
        case .duration:
            return new.showsDuration ? nil : .shuffle
        case .shuffle, .settings, .done, .preset:
            return nil
        }
    }

    /// Reconcile focus after a structural revision:
    /// - Vibe change: keep focus on the Vibe control; set the list entry anchor
    ///   (current preset if it survives, else first).
    /// - Removing the focused favorite (while browsing Favorites): focus the row now at
    ///   that position (old next), else old previous, else Vibe/Done.
    /// - Shuffle/order change: preserve the focused surviving preset id, else the current
    ///   preset, else the nearest surviving row (old index clamped), else the first.
    ///   Controls keep focus unless their slot disappeared.
    /// Metadata changes never call this.
    static func reanchor(
        old: VibeBrowseSnapshot?,
        new: VibeBrowseSnapshot,
        focused: VibeBrowserFocus?,
        currentPresetID: String?
    ) -> VibeReanchor {
        guard let old, old.revision != new.revision else {
            return VibeReanchor(focus: nil, anchorPresetID: nil)
        }

        switch classify(old: old, new: new) {
        case .vibe:
            return VibeReanchor(
                focus: .vibeChip(new.vibeID),
                anchorPresetID: entryAnchorID(new, currentPresetID: currentPresetID)
            )

        case .favoritesMembership:
            if let id = focused?.presetID {
                if new.contains(id) {
                    return VibeReanchor(focus: nil, anchorPresetID: nil)
                }
                let oldIndex = old.index(of: id) ?? 0
                if oldIndex < new.count {
                    let nextID = new.presets[oldIndex].id // the row that moved into its slot
                    return VibeReanchor(focus: .preset(nextID), anchorPresetID: nextID)
                }
                if let previous = new.presets.last {
                    return VibeReanchor(focus: .preset(previous.id), anchorPresetID: previous.id)
                }
                return VibeReanchor(focus: emptyFallback(new), anchorPresetID: nil)
            }
            return VibeReanchor(
                focus: controlFallback(new, focused),
                anchorPresetID: entryAnchorID(new, currentPresetID: currentPresetID)
            )

        case .order:
            if let id = focused?.presetID {
                if new.contains(id) {
                    return VibeReanchor(focus: .preset(id), anchorPresetID: id)
                }
                if let current = currentPresetID, new.contains(current) {
                    return VibeReanchor(focus: .preset(current), anchorPresetID: current)
                }
                if new.isEmpty {
                    return VibeReanchor(focus: emptyFallback(new), anchorPresetID: nil)
                }
                let oldIndex = old.index(of: id) ?? 0
                let nearest = min(max(oldIndex, 0), new.count - 1)
                let nearestID = new.presets[nearest].id
                return VibeReanchor(focus: .preset(nearestID), anchorPresetID: nearestID)
            }
            return VibeReanchor(
                focus: controlFallback(new, focused),
                anchorPresetID: entryAnchorID(new, currentPresetID: currentPresetID)
            )
        }
    }
}
