// ABOUTME: Pure Siri-Remote navigation policy mirroring Android RemoteNavModel —
// ABOUTME: Select short = play/pause, long Select = mode-aware menu (Vibes or Photos).

import Foundation

/// Canonical remote map for SpinViz TV (Siri Remote + Android DPAD parity).
///
/// | Input | Action |
/// |---|---|
/// | **Select short** | Play / Pause |
/// | **Select long (750 ms)** | Mode-aware menu (Vibes or Photos) |
/// | **Menu / Back** | Dismiss overlay / exit ambient / system Home |
/// | **Swipe L/R (clean)** | Prev / next preset |
/// | **Swipe U/D (clean)** | Show HUD |
/// | Play/Pause button | Toggle playback |
///
/// Favorites: long-press a preset row **inside** the Vibes browser (context menu).
enum RemoteNavPolicy {
    static let longPressSeconds: TimeInterval = 0.75

    enum MenuKind: Equatable {
        case vibeBrowser
        case photosMenu
    }

    enum SelectAction: Equatable {
        case playPause
        case openMenu
    }

    /// Idle-stage Select release (not on a HUD control).
    static func selectAction(heldSeconds: TimeInterval) -> SelectAction {
        heldSeconds >= longPressSeconds ? .openMenu : .playPause
    }

    /// Which panel the mode-aware menu opens.
    static func menuKind(displayMode: DisplayMode) -> MenuKind {
        displayMode == .photos ? .photosMenu : .vibeBrowser
    }

    /// Photos-menu row taxonomy (focus indices).
    static let photosMenuRows = 4
    static let photosRowChannel = 0
    static let photosRowMode = 1
    static let photosRowURL = 2
    static let photosRowSettings = 3

    static func clampPhotosRow(_ row: Int) -> Int {
        min(photosMenuRows - 1, max(0, row))
    }

    static func cycleChannelIndex(current: Int, size: Int, delta: Int) -> Int {
        guard size > 0 else { return 0 }
        return ((current + delta) % size + size) % size
    }
}
