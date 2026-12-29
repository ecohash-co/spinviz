package com.sendspin.tv.nav

import com.sendspin.core.SendspinClient

/**
 * Pure remote navigation policy for the minimal Android TV remote
 * (OK / CENTER + DPAD arrows + Back + Home — **no MENU key required**).
 *
 * ## Button map (canonical — keep STATUS.md in sync)
 *
 * | Input | Action |
 * |---|---|
 * | **OK short** | Play / Pause; while ADVERTISING, start Demo; while demo is active, toggle demo pause; when transport is expanded, activate the focused control |
 * | **OK long (750 ms)** | Open mode-aware Menu (also when transport is expanded; does not activate) |
 * | **MENU key** | Open mode-aware Menu (same as long OK, regardless of expanded state) |
 * | **UP short** | Reveal now-playing → expand transport controls |
 * | **UP long** | Multiroom panel (only when HA multiroom is configured) |
 * | **DOWN short** | Collapse controls / hide now-playing card |
 * | **DOWN long** | Toggle diagnostics (DEBUG builds only) |
 * | **LEFT / RIGHT short** | Prev / next preset (or cycle focused control when expanded) |
 * | **LEFT / RIGHT long** | Cycle vibe / mood |
 * | **BACK** | Close overlay → exit Demo (if active) → exit confirm → finish |
 * | Media keys | Direct transport (unchanged) |
 * | Volume keys | MA volume only while CONNECTED or PLAYING; otherwise system volume |
 *
 * ## Menu content (mode-aware)
 * - [DisplayMode.VISUALIZER] → Vibe Browser (presets / shuffle)
 * - [DisplayMode.PHOTOS] → Photos Menu (rustFrame channel / mode / settings)
 * - [DisplayMode.AMBIENT] → Ambient Menu (GLSL shader preset / mode / settings)
 *
 * Favorites: long-OK used to toggle ♥; that gesture is now "open menu".
 * Favorite toggle lives in the Vibe Browser (long-OK on a preset row).
 *
 * This object is intentionally pure so the decision table is unit-testable
 * without Android key plumbing.
 */
object RemoteNavModel {

    const val LONG_PRESS_MS = 750L

    /** What the mode-aware menu should open. */
    enum class MenuKind {
        /** projectM vibe / preset browser. */
        VIBE_BROWSER,
        /** rustFrame channel + display-mode menu. */
        PHOTOS_MENU,
        /** GLSL shader preset + display-mode menu. */
        AMBIENT_MENU,
    }

    /**
     * CENTER/OK release decision (idle surface or expanded transport; no overlay).
     *
     * | State | Short (<750 ms) | Long (≥750 ms) |
     * |---|---|---|
     * | Idle | [PLAY_PAUSE] | [OPEN_MENU] |
     * | Transport expanded | [ACTIVATE_FOCUSED] | [OPEN_MENU] (does not also activate) |
     */
    enum class CenterReleaseAction {
        PLAY_PAUSE,
        OPEN_MENU,
        /** Browser open on a preset row: long-OK favorites the highlighted preset. */
        TOGGLE_FAVORITE,
        /** Transport expanded: short-OK fires the focused prev / play-pause / next. */
        ACTIVATE_FOCUSED,
    }

    /**
     * Short-OK on the idle (not-expanded) visualizer surface.
     *
     * Demo starts only while advertising (no MA stream). Once a demo session
     * is active, short-OK toggles local pause — never a Music Assistant
     * play/pause command. A live MA connection keeps the existing play/pause.
     */
    enum class IdleOkAction {
        START_DEMO,
        TOGGLE_DEMO_PAUSE,
        PLAY_PAUSE,
    }

    fun idleOkAction(
        connectionState: SendspinClient.ConnectionState,
        demoActive: Boolean,
    ): IdleOkAction {
        if (demoActive) return IdleOkAction.TOGGLE_DEMO_PAUSE
        return if (connectionState == SendspinClient.ConnectionState.ADVERTISING) {
            IdleOkAction.START_DEMO
        } else {
            IdleOkAction.PLAY_PAUSE
        }
    }

    /**
     * Decide what a CENTER/OK release does on the visualizer surface.
     *
     * Long-OK always opens the mode-aware menu, including while transport is
     * expanded. Short-OK is play/pause when idle, or the focused transport
     * control when expanded. The hold ring is started on key-down in both
     * states; activation happens on release so a long press cannot also fire
     * the focused control.
     *
     * @param heldMs how long CENTER was held
     * @param controlsExpanded whether the now-playing transport row is expanded
     */
    fun centerReleaseAction(heldMs: Long, controlsExpanded: Boolean = false): CenterReleaseAction {
        if (heldMs >= LONG_PRESS_MS) return CenterReleaseAction.OPEN_MENU
        return if (controlsExpanded) {
            CenterReleaseAction.ACTIVATE_FOCUSED
        } else {
            CenterReleaseAction.PLAY_PAUSE
        }
    }

    /**
     * VOLUME_UP/DOWN are consumed (and forwarded as MA volume) only while the
     * Sendspin client can actually take a volume command. Otherwise the event
     * must fall through so the TV handles system volume.
     */
    fun shouldConsumeVolumeKeys(state: SendspinClient.ConnectionState): Boolean =
        when (state) {
            SendspinClient.ConnectionState.CONNECTED,
            SendspinClient.ConnectionState.PLAYING -> true
            SendspinClient.ConnectionState.STOPPED,
            SendspinClient.ConnectionState.ADVERTISING,
            SendspinClient.ConnectionState.CONNECTING,
            SendspinClient.ConnectionState.ERROR -> false
        }

    /**
     * Inside the vibe browser, long-OK on the preset list favorites; short-OK
     * still plays. Other rows ignore hold length (activate on press).
     */
    fun browserCenterAction(heldMs: Long, onPresetRow: Boolean): CenterReleaseAction {
        return if (onPresetRow && heldMs >= LONG_PRESS_MS) {
            CenterReleaseAction.TOGGLE_FAVORITE
        } else {
            CenterReleaseAction.PLAY_PAUSE // means "activate focused row"
        }
    }

    /** Which menu to open for the current display mode key. */
    fun menuKindForDisplayMode(displayModeName: String): MenuKind {
        return when {
            displayModeName.equals("PHOTOS", ignoreCase = true) -> MenuKind.PHOTOS_MENU
            displayModeName.equals("AMBIENT", ignoreCase = true) -> MenuKind.AMBIENT_MENU
            else -> MenuKind.VIBE_BROWSER
        }
    }

    /**
     * Photos-menu row taxonomy (focus indices):
     *   0 = Channel
     *   1 = Display mode toggle
     *   2 = Host URL (display only)
     *   3 = Full Settings
     */
    const val PHOTOS_MENU_ROWS = 4
    const val PHOTOS_ROW_CHANNEL = 0
    const val PHOTOS_ROW_MODE = 1
    const val PHOTOS_ROW_URL = 2
    const val PHOTOS_ROW_SETTINGS = 3

    fun clampPhotosMenuRow(row: Int): Int = row.coerceIn(0, PHOTOS_MENU_ROWS - 1)

    fun nextPhotosMenuRow(row: Int): Int = clampPhotosMenuRow(row + 1)
    fun prevPhotosMenuRow(row: Int): Int = clampPhotosMenuRow(row - 1)

    /** Cycle channel index left/right; empty list → 0. */
    fun cycleChannelIndex(current: Int, size: Int, delta: Int): Int {
        if (size <= 0) return 0
        return ((current + delta) % size + size) % size
    }

    /**
     * Ambient-menu row taxonomy (focus indices):
     *   0 = Shader preset
     *   1 = Display mode
     *   2 = Full Settings
     */
    const val AMBIENT_MENU_ROWS = 3
    const val AMBIENT_ROW_SHADER = 0
    const val AMBIENT_ROW_MODE = 1
    const val AMBIENT_ROW_SETTINGS = 2

    fun clampAmbientMenuRow(row: Int): Int = row.coerceIn(0, AMBIENT_MENU_ROWS - 1)

    fun nextAmbientMenuRow(row: Int): Int = clampAmbientMenuRow(row + 1)
    fun prevAmbientMenuRow(row: Int): Int = clampAmbientMenuRow(row - 1)
}
