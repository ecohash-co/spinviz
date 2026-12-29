// ABOUTME: Drives the on-screen overlay state for the tvOS visualizer — a dismissable,
// ABOUTME: auto-hiding HUD, the Speakers/Queue/Vibes focus panels, an idle Ambient card, plus toasts.

import Foundation
import Observation

/// Owns the "what chrome is on screen" state so the visualizer can be genuinely clean by
/// default. The HUD auto-hides after a few idle seconds and reappears on any remote
/// interaction; the Speakers/Queue panels stay up until dismissed; and after a long idle
/// while playing, an Ambient now-playing card fades in (screensaver parity). A small toast
/// can flash over any of these.
///
/// `overlay` is an enum (not a Bool) on purpose so new panels slot in without reworking call sites.
@MainActor
@Observable
final class OverlayModel {
    /// Speakers/Queue/Vibes/Photos are sheet panels; ambient is the idle card.
    enum Overlay: Equatable { case none, hud, speakers, queue, vibes, photos, ambient }

    /// A transient message (preset name, play/pause confirmation). The `id` lets the
    /// view animate each new toast even when the text repeats.
    struct Toast: Equatable { let text: String; let id: UUID }

    private(set) var overlay: Overlay {
        didSet { if overlay != oldValue { scheduleAmbient() } }
    }
    private(set) var toast: Toast?

    /// While pinned (e.g. a failed/blocked connection), the HUD stays up and
    /// auto-hide is suspended so a broken state is never silently invisible.
    private(set) var pinned: Bool = false
    /// True when the pin came from the explicit `-spinviz.pinHUD YES` screenshot hook
    /// (not a failed connection). Demo Mode must not clear an explicit hook pin, but it
    /// does take over from a failed-connection pin.
    private(set) var pinnedByHook: Bool = false

    /// First-run / disconnected hold: HUD stays up so Demo is reachable, but Menu
    /// still dismisses it (unlike `pinned`, which is for the failed Retry state).
    private var holdingForConnect: Bool = false

    /// Pin HUD while disconnected (Demo reachable) but not during Demo playback
    /// and not after a real connection. Failed still uses `setPinned`.
    static func shouldHoldForConnect(connected: Bool, demoActive: Bool) -> Bool {
        !connected && !demoActive
    }

    /// Pin the HUD for a failed connection — but not while the demo runs. A failed
    /// state must never be silently invisible, BUT the demo is the user's explicit
    /// choice and owns the screen; the HUD reappears with Retry the moment the demo
    /// ends (ContentView re-applies this on every demo exit).
    static func shouldPin(failed: Bool, demoActive: Bool) -> Bool {
        failed && !demoActive
    }

    /// Set by ContentView: true only while the app is foreground, connected, and playing —
    /// the sole condition under which the Ambient card may engage. Flipping it false exits
    /// ambient immediately and cancels the pending timer.
    private(set) var ambientAllowed: Bool = false

    /// True while D-pad focus sits on a HUD control (anything but the stage). ContentView
    /// keeps this in sync from its @FocusState. While active, auto-hide switches to the
    /// longer `focusedAutoHideSeconds` fuse so the HUD never vanishes mid-navigation —
    /// and every focus MOVE additionally restarts the fuse via `noteInteraction()`.
    var hudFocusActive: Bool = false {
        didSet {
            guard hudFocusActive != oldValue, overlay == .hud else { return }
            scheduleAutoHide()
        }
    }

    private var hideTask: Task<Void, Never>?
    private var toastTask: Task<Void, Never>?
    private var ambientTask: Task<Void, Never>?
    private let autoHideSeconds: Double
    /// Longer idle fuse used while the user's focus is parked on a HUD control — reaching
    /// the far end of the control row takes several presses and must never race the timer.
    private let focusedAutoHideSeconds: Double

    /// - Parameters:
    ///   - startShown: show the HUD once on launch (useful first-run orientation).
    ///   - autoHideSeconds: idle seconds before the HUD fades away.
    ///   - focusedAutoHideSeconds: idle seconds while focus is on a HUD control.
    init(startShown: Bool = true, autoHideSeconds: Double = 8, focusedAutoHideSeconds: Double = 15) {
        self.autoHideSeconds = autoHideSeconds
        self.focusedAutoHideSeconds = max(autoHideSeconds, focusedAutoHideSeconds)
        self.overlay = startShown ? .hud : .none
        scheduleAutoHide()
    }

    /// Summon the HUD and (re)start the auto-hide timer.
    func showHUD() {
        overlay = .hud
        scheduleAutoHide()
    }

    /// Dismiss the HUD (no-op while pinned for a failed connection).
    /// First-run hold does NOT block this — Menu must still hide the HUD.
    func hideHUD() {
        guard !pinned else { return }
        holdingForConnect = false
        hideTask?.cancel()
        overlay = .none
    }

    /// Start Demo Mode's clean stage: clears the connect hold and, when the failure pin
    /// was just suppressing the HUD, returns to the clean stage instead of a HUD the
    /// failed connection would otherwise re-pin. Returns false when the HUD must stay
    /// (pinned by an explicit `-spinviz.pinHUD` hook).
    @discardableResult
    func enterDemoStage() -> Bool {
        holdingForConnect = false
        if pinned && !pinnedByHook { setPinned(false) }
        guard !pinned else { return false }
        // Only the HUD gives way to the demo's clean stage. An explicitly-open panel
        // (e.g. -spinviz.autoOpenVibes with -spinviz.autoDemo) stays up over the demo.
        if overlay == .hud { hideHUD() }
        return true
    }

    /// Keep the HUD up while we are searching / disconnected so Demo stays on
    /// screen. Unlike `setPinned`, Menu still dismisses.
    func setHoldForConnect(_ hold: Bool) {
        guard hold != holdingForConnect else { return }
        holdingForConnect = hold
        if hold {
            hideTask?.cancel()
            // Keep an explicitly-open panel (Vibes/Speakers/Queue/Photos) on top while
            // disconnected; the hold's HUD shows when that panel dismisses.
            if overlay != .speakers && overlay != .queue && overlay != .vibes
                && overlay != .photos && overlay != .ambient {
                overlay = .hud
            }
        } else if !pinned {
            scheduleAutoHide()
        }
    }

    /// Open the Speakers panel (stays up until dismissed).
    func showSpeakers() {
        hideTask?.cancel()
        overlay = .speakers
    }

    /// Open the Queue panel (stays up until dismissed).
    func showQueue() {
        hideTask?.cancel()
        overlay = .queue
    }

    /// Open the Vibes browser panel (stays up until dismissed).
    func showVibes() {
        hideTask?.cancel()
        overlay = .vibes
    }

    /// Open the rustFrame Photos menu (Art & Photos mode only).
    func showPhotos() {
        hideTask?.cancel()
        overlay = .photos
    }

    /// Return from the Speakers/Queue panel to the HUD (never straight to the clean stage:
    /// the user's mental context is "I'm in the controls" — dropping to nothing feels like
    /// the app died, and dropping there also used to strand focus). The normal auto-hide
    /// takes it from there. Works even while pinned (pinned wants the HUD anyway) so a
    /// failed connection can never re-present a dismissed sheet — Menu is never trapped.
    func dismissPanel() {
        overlay = .hud
        scheduleAutoHide()
    }

    /// Any user interaction while the HUD is up: keep it up, restart the timer.
    func bump() {
        guard overlay == .hud else { return }
        scheduleAutoHide()
    }

    /// A Siri-Remote-originated interaction from anywhere. Wakes the ambient card back to the
    /// clean visualizer, keeps the HUD alive if it's up, and always restarts the ambient idle
    /// fuse. NOTE: do NOT call this for Watch/Control-Center/server-driven events — those must
    /// update the card, not wake it (research §3c).
    func noteInteraction() {
        if overlay == .ambient { overlay = .none } // first press only wakes
        bump()
        scheduleAmbient()
    }

    /// Flash a short-lived toast over whatever is on screen.
    func flashToast(_ text: String) {
        toast = Toast(text: text, id: UUID())
        toastTask?.cancel()
        toastTask = Task { [weak self] in
            try? await Task.sleep(for: .seconds(2))
            guard !Task.isCancelled else { return }
            self?.toast = nil
        }
    }

    /// Pin/unpin the HUD. Pinning forces it visible and suspends auto-hide;
    /// unpinning resumes the normal idle timeout.
    func setPinned(_ pinned: Bool, hook: Bool = false) {
        guard pinned != self.pinned else {
            if pinned && hook { pinnedByHook = true }
            return
        }
        self.pinned = pinned
        self.pinnedByHook = pinned && hook
        if pinned {
            hideTask?.cancel()
            ambientTask?.cancel()
            // A pinned HUD means "failed connection, show Retry" — never clobber a panel
            // the user (or a launch hook) deliberately opened on top of the failure. The
            // HUD returns when that panel dismisses (dismissPanel → .hud, still pinned).
            if overlay != .speakers && overlay != .queue && overlay != .vibes
                && overlay != .photos && overlay != .ambient {
                overlay = .hud
            }
        } else {
            scheduleAutoHide()
        }
    }

    /// Verify hook only (`-spinviz.forceAmbient YES`): force the ambient card on-screen
    /// regardless of the idle gate, so the simulator pass can screenshot it.
    func debugShowAmbient() {
        hideTask?.cancel()
        overlay = .ambient
    }

    // MARK: - Ambient / idle

    /// ContentView keeps this in sync with (foreground && connected && playing). Setting it
    /// false while ambient is showing hands the screen back immediately.
    func setAmbientAllowed(_ allowed: Bool) {
        guard allowed != ambientAllowed else { return }
        ambientAllowed = allowed
        if !allowed, overlay == .ambient { overlay = .none }
        scheduleAmbient()
    }

    /// (Re)arm the ambient idle timer. Fires only when still idle on the clean stage and the
    /// gate is open; a 0 delay means "never" (feature off).
    private func scheduleAmbient() {
        ambientTask?.cancel()
        guard ServerConfig.ambientEnabled, ambientAllowed, !pinned, overlay == .none else { return }
        let secs = ServerConfig.ambientAfterSeconds
        guard secs > 0 else { return }
        ambientTask = Task { [weak self] in
            try? await Task.sleep(for: .seconds(Double(secs)))
            guard !Task.isCancelled, let self else { return }
            guard self.ambientAllowed, !self.pinned, self.overlay == .none else { return }
            self.overlay = .ambient
        }
    }

    private func scheduleAutoHide() {
        hideTask?.cancel()
        guard !pinned, !holdingForConnect, overlay == .hud else { return }
        let secs = hudFocusActive ? focusedAutoHideSeconds : autoHideSeconds
        hideTask = Task { [weak self] in
            try? await Task.sleep(for: .seconds(secs))
            guard !Task.isCancelled, let self, !self.pinned, !self.holdingForConnect, self.overlay == .hud else { return }
            self.overlay = .none
        }
    }
}
