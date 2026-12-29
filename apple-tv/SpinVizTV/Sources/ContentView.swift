// ABOUTME: Primary tvOS screen — the projectM Milkdrop visualizer full-screen, with a
// ABOUTME: dismissable auto-hiding HUD and Siri-Remote control (presets, play/pause).

import SwiftUI
#if canImport(UIKit)
import UIKit
#endif

struct ContentView: View {
    let model: ConnectionModel

    @State private var presetName: String = "…"
    @State private var overlay = OverlayModel()
    @State private var projectM = ProjectMController()
    @State private var shader = ShaderController()
    @State private var fluid = FluidController()
    // True while the selected cinematic catalog row is the fluid engine
    // (engine: .fluid) — the base layer then swaps ShaderView for FluidView.
    @State private var fluidSceneActive = false
    /// Material id of the selected fluid row. One FluidGLView per material —
    /// the overlay is baked in at init and the display pass is compiled from
    /// the material's variant, so switching materials rebuilds the view.
    @State private var fluidMaterialID = "aurora"
    @State private var speakers = SpeakersModel()
    // The Vibes browser state: bundled preset library + favorites + shuffle settings.
    // Library scan is a one-time bundle enumeration (~10k entries, tens of ms).
    @State private var vibeState = VibeState(library: .bundled)
    // Demo Mode: local playback of the bundled track through the same RealPCMBus
    // ingestion the network path uses. Never touches ConnectionModel — discovery/
    // reconnect keep running underneath, and a real stream starting kills the demo
    // (see the .onChange(of: model.streamActive) wiring below).
    @State private var demo = DemoMode()
    @State private var showSettings = false
    @State private var doorbell = DoorbellRuntime()
    // Set by a panel's "Open Settings" shortcut: dismiss the panel sheet FIRST, then present
    // Settings from the sheet's onDismiss (sheet-on-sheet presentation is unreliable on tvOS).
    @State private var pendingSettingsAfterPanel = false
    /// Vibes panel's "Settings" shortcut: close the inline panel, then present Settings.
    @State private var pendingSettingsFromVibes = false
    /// Bumped to ask the inline Vibes panel to restore its last focus target
    /// (doorbell hide / foreground). The panel owns its own @FocusState.
    @State private var vibesRestoreToken = 0
    @FocusState private var focus: FocusTarget?
    @Environment(\.scenePhase) private var scenePhase

    // User toggle for the compact now-playing card over the clean visualizer. Backed by the
    // same UserDefaults key the Settings toggle writes, so flipping it there updates here.
    @AppStorage(ServerConfig.showNowPlayingOverlayKey) private var showNowPlayingOverlay = true

    // Main-screen display mode (projectM vs rustFrame photos). Settings writes the same keys.
    @AppStorage(ServerConfig.displayModeKey) private var displayModeRaw = DisplayMode.visualizer.rawValue
    @AppStorage(ServerConfig.rustFrameBaseURLKey) private var rustFrameBaseURL = RustFrameClient.defaultBaseURL
    @AppStorage(ServerConfig.rustFrameChannelIDKey) private var rustFrameChannelID = RustFrameClient.defaultChannelID
    @AppStorage(ServerConfig.navHintDismissedKey) private var navHintDismissed = false
    @AppStorage(DoorbellPrefs.enabledKey) private var doorbellEnabled = false
    @AppStorage(ServerConfig.haEnabledKey) private var haEnabled = false
    @AppStorage(ServerConfig.haTokenKey) private var haTokenStored = ""
    @AppStorage(ServerConfig.transitionDurationKey) private var transitionDurationRaw =
        ServerConfig.TransitionDuration.medium.rawValue
    @AppStorage(ServerConfig.cinematicAmbientKey) private var cinematicAmbient = true
    // Comfort controls (Settings writes the same keys; flipping them re-renders
    // and pushes the new policy into each GL view via updateUIView).
    @AppStorage(ServerConfig.reduceFlashesKey) private var reduceFlashes = false
    @AppStorage(ServerConfig.reduceMotionKey) private var reduceMotion = false

    private var comfort: ComfortSettings {
        ComfortSettings(reduceFlashes: reduceFlashes, reduceMotion: reduceMotion)
    }

    private var displayMode: DisplayMode { DisplayMode.fromStored(displayModeRaw) }
    private var transitionDuration: ServerConfig.TransitionDuration {
        ServerConfig.TransitionDuration.fromStored(transitionDurationRaw)
    }

    /// GLSL cinematic engine vs projectM. Photos is a different layer (unchanged).
    private var cinematicActive: Bool {
        CinematicAmbientPolicy.showingCinematic(
            displayMode: displayMode,
            selectedVibeID: vibeState.selectedVibeID,
            cinematicAmbient: cinematicAmbient
        )
    }

    // Mini-card placement, all backed by the same UserDefaults keys Settings writes, so
    // changes apply live to the card behind the sheet. Corner is stored as a raw String
    // (MiniCardCorner.rawValue); offsets are point nudges from the anchored corner.
    @AppStorage(ServerConfig.miniCardCornerKey) private var miniCardCornerRaw =
        ServerConfig.MiniCardCorner.bottomTrailing.rawValue
    @AppStorage(ServerConfig.miniCardOffsetXKey) private var miniCardOffsetX = 0
    @AppStorage(ServerConfig.miniCardOffsetYKey) private var miniCardOffsetY = 0

    // Not private: TransportControlsView binds the same @FocusState so the transport
    // buttons live in the shared focus scope with the preset/settings row.
    enum FocusTarget: Hashable {
        case stage
        case trackPrev, playPause, trackNext, volDown, volUp
        case shuffle, repeatMode, seekBack, seekForward
        case presetPrev, presetNext, settings, speakers, queue, vibes, retry, demo
        case doorbell
    }

    var body: some View {
        sheetedRoot
            .onAppear(perform: setup)
            .modifier(ContentLifecycle(
                overlay: overlay,
                focus: $focus,
                model: model,
                demoActive: demo.isActive,
                showSettings: showSettings,
                transitionDurationRaw: transitionDurationRaw,
                doorbell: doorbell,
                doorbellEnabled: doorbellEnabled,
                haEnabled: haEnabled,
                haTokenStored: haTokenStored,
                handleOverlayChange: handleOverlayChange,
                handleStatusChange: handleStatusChange,
                handleServerStreamChange: handleServerStreamChange,
                handleSettingsChange: handleSettingsChange,
                applyTransitionPrefs: applyTransitionPrefs,
                updateIdleAndAmbient: updateIdleAndAmbient,
                cinematicAmbient: cinematicAmbient,
                displayModeRaw: displayModeRaw,
                handleCinematicPrefChange: handleCinematicPrefChange,
                handleDisplayModeChange: handleDisplayModeChange,
                restoreVibesFocus: restoreVibesFocus,
                restoreFocusAfterForeground: restoreFocusAfterForeground
            ))
    }

    /// Sheets + animation sit on their own computed view so `body` type-checks.
    private var sheetedRoot: some View {
        rootStack
            .animation(.easeInOut(duration: 0.35), value: overlay.overlay)
            .animation(.easeInOut(duration: 0.35), value: showMiniCard)
            .animation(.easeInOut(duration: 0.25), value: overlay.toast)
            .sheet(isPresented: $showSettings) { SettingsView(model: model) }
            .sheet(isPresented: speakersSheet, onDismiss: { panelDidDismiss(returnTo: .speakers) }) {
                SpeakersView(speakers: speakers, openSettings: requestSettingsFromPanel)
            }
            .sheet(isPresented: queueSheet, onDismiss: { panelDidDismiss(returnTo: .queue) }) {
                QueueView(speakers: speakers, openSettings: requestSettingsFromPanel)
            }
            .sheet(isPresented: photosSheet, onDismiss: { panelDidDismiss(returnTo: .settings) }) {
                PhotosMenuView(
                    channelID: $rustFrameChannelID,
                    displayModeRaw: $displayModeRaw,
                    hostURL: rustFrameBaseURL,
                    openSettings: requestSettingsFromPanel
                )
            }
    }

    /// The full-screen ZStack: visualizer + focusable stage + all overlays.
    private var rootStack: some View {
        ZStack {
            // Base layer: projectM, cinematic GLSL, or rustFrame photos.
            // Soft crossfade between modes (Issue 5) — never a hard black cut.
            ZStack {
                ProjectMView(controller: projectM, onPresetChange: handlePresetChange, comfort: comfort)
                    .opacity(displayMode == .visualizer && !cinematicActive ? 1 : 0)
                    .allowsHitTesting(displayMode == .visualizer && !cinematicActive)
                ShaderView(controller: shader, onSceneChange: handleSceneChange, comfort: comfort)
                    .opacity(displayMode == .visualizer && cinematicActive && !fluidSceneActive ? 1 : 0)
                    .allowsHitTesting(displayMode == .visualizer && cinematicActive && !fluidSceneActive)
                // Gen-5 fluid engine (Aurora Drift): created only while its catalog
                // row is selected — leaving the row destroys the view so the fluid
                // FBO memory never sits under projectM (design doc §5.1/§5.2).
                if displayMode == .visualizer && cinematicActive && fluidSceneActive {
                    FluidView(
                        controller: fluid,
                        material: fluidMaterialID,
                        onUnavailable: handleFluidUnavailable,
                        comfort: comfort
                    )
                    // Keyed on the material so SwiftUI tears the old GL view
                    // down and builds a new one when the row changes; two
                    // fluid views must never hold FBOs at once.
                    .id(fluidMaterialID)
                    .transition(.opacity)
                }
                PhotoModeView(
                    baseURL: rustFrameBaseURL,
                    channelID: rustFrameChannelID,
                    transitionSeconds: transitionDuration.seconds,
                    isActive: displayMode == .photos
                )
                .opacity(displayMode == .photos ? 1 : 0)
                .allowsHitTesting(displayMode == .photos)
            }
            .animation(
                transitionDuration.hardCut
                    ? .linear(duration: 0)
                    : .easeInOut(duration: max(0.05, transitionDuration.seconds)),
                value: displayModeRaw
            )
            .animation(
                transitionDuration.hardCut
                    ? .linear(duration: 0)
                    : .easeInOut(duration: max(0.05, transitionDuration.seconds)),
                value: cinematicActive
            )
            .animation(
                transitionDuration.hardCut
                    ? .linear(duration: 0)
                    : .easeInOut(duration: max(0.05, transitionDuration.seconds)),
                value: fluidSceneActive
            )
            .ignoresSafeArea()

            // Invisible focusable "stage" that owns the remote in the clean state.
            stage

            // Ambient / idle now-playing card over black. Any Siri-Remote press (handled by
            // the stage above) wakes back to the visualizer. Only meaningful over projectM;
            // photo mode already is ambient imagery — still allow the card if the user enabled it.
            if overlay.overlay == .ambient {
                AmbientView(model: model)
                    .ignoresSafeArea()
                    .transition(.opacity)
                    .allowsHitTesting(false)
            }

            if overlay.overlay == .hud {
                hud
                    .padding(60)
                    .frame(maxWidth: .infinity, maxHeight: .infinity, alignment: .topLeading)
                    .transition(.opacity)
            }

            // Inline leading-side Vibes panel (approved: replaces the near-full-screen
            // sheet so previews and in-panel feedback are visible). It owns its own
            // @FocusState; the stage/HUD are non-focusable while it is up. The toast
            // layer below stays above it, and the doorbell stays topmost.
            if overlay.overlay == .vibes {
                VibeBrowserView(
                    state: vibeState,
                    restoreToken: vibesRestoreToken,
                    onClose: closeVibes,
                    onSelectVibe: selectVibe,
                    onSetShuffleMode: setShuffleMode,
                    onSetDuration: setShuffleDuration,
                    onSelectPreset: selectVibePreset,
                    onToggleFavorite: toggleFavorite,
                    onOpenSettings: openSettingsFromVibes
                )
                .transition(.move(edge: .leading).combined(with: .opacity))
            }

            if showMiniCard {
                MiniNowPlayingCard(model: model)
                    .offset(x: miniCardOffset.width, y: miniCardOffset.height)
                    .padding(60)
                    .frame(maxWidth: .infinity, maxHeight: .infinity, alignment: miniCardAlignment)
                    .transition(.opacity)
            }

            if let toast = overlay.toast {
                toastView(toast.text)
                    .id(toast.id)
                    .frame(maxWidth: .infinity, maxHeight: .infinity, alignment: .bottom)
                    .padding(.bottom, 60)
                    .transition(.opacity)
                    .allowsHitTesting(false)
            }

            // Doorbell / camera overlay (Issue 7) — topmost when visible.
            // Hidden on App Store / TestFlight device binaries (StoreSurface).
            if StoreSurface.doorbellExposed, doorbell.coordinator.state.visible {
                DoorbellOverlay(
                    state: doorbell.coordinator.state,
                    haBaseURL: ServerConfig.haNormalizedBaseURL,
                    haToken: ServerConfig.haToken,
                    liveRefresh: doorbell.coordinator.phase != .dismissing,
                    onDismiss: { doorbell.coordinator.dismiss() }
                )
                .ignoresSafeArea()
                .focusable()
                .focusEffectDisabled()
                .focused($focus, equals: .doorbell)
                .transition(.opacity)
            }

            // First-run discoverable remote hint (mirrors Android nav hint).
            if showNavHint {
                Text("Select play/pause  ·  Hold Select for menu")
                    .font(.callout.weight(.medium))
                    .foregroundStyle(.white)
                    .padding(.horizontal, 20)
                    .padding(.vertical, 12)
                    .background(Capsule().fill(.black.opacity(0.7)))
                    .frame(maxWidth: .infinity, maxHeight: .infinity, alignment: .bottom)
                    .padding(.bottom, 36)
                    .transition(.opacity)
                    .allowsHitTesting(false)
            }
        }
    }

    /// True until the user opens a menu once (persisted via navHintDismissed).
    private var showNavHint: Bool {
        !navHintDismissed && overlay.overlay == .none && !showSettings
    }

    // MARK: - State-change handlers

    private func handleOverlayChange(_ oldValue: OverlayModel.Overlay, _ newValue: OverlayModel.Overlay) {
        // Only re-bind engines when the 2 fps ambient-card throttle actually
        // changes. HUD hide (.hud → .none) used to call this every 8 s.
        if oldValue == .ambient || newValue == .ambient {
            syncVisualizerEngines()
        }
        // Focus choreography: if focus isn't returned to the stage when the HUD hides, every
        // remote command dies. Land on play/pause (or Retry when failed) when the HUD opens.
        // The programmatic set is deferred one runloop turn: assigning @FocusState in the
        // same frame a view appears is racy on tvOS (the target isn't focusable yet), and
        // `.defaultFocus` on the HUD covers the first-appearance case declaratively.
        switch newValue {
        case .hud:
            if pendingSettingsFromVibes {
                // Vibes panel's Settings shortcut: the panel just closed; present
                // Settings now that no other panel is on screen.
                pendingSettingsFromVibes = false
                showSettings = true
                return
            }
            if oldValue == .vibes {
                // Closing the Vibes panel returns focus to its invoker — the HUD Vibes
                // (or Photos) button — never a dead target. ContentView regains focus
                // ownership once the panel is gone.
                DispatchQueue.main.async { focus = .vibes }
                return
            }
            let target: FocusTarget = hudDefaultFocus
            DispatchQueue.main.async { focus = target }
        case .none, .ambient:
            focus = .stage
        case .vibes:
            // The inline panel owns focus (its own @FocusState) — release ContentView's
            // focus so the stage/HUD can never retain it behind the panel.
            focus = nil
        case .speakers, .queue, .photos:
            break // the sheet owns focus; reasserted in panelDidDismiss on the way back
        }
    }

    private var hudDefaultFocus: FocusTarget {
        if model.status.isFailed { return .retry }
        if model.status != .connected && !demo.isActive { return .demo }
        return .playPause
    }

    private func handleStatusChange(_ newStatus: ConnectionModel.Status) {
        updateIdleAndAmbient()
        // Pin the HUD while failed so a broken state is never silently invisible —
        // except during the demo, which owns the screen until it ends.
        let pin = OverlayModel.shouldPin(failed: newStatus.isFailed, demoActive: demo.isActive)
        overlay.setPinned(pin)
        overlay.setHoldForConnect(
            OverlayModel.shouldHoldForConnect(
                connected: newStatus == .connected,
                demoActive: demo.isActive
            )
        )
        // Only take root focus when the HUD is the topmost overlay — an open inline
        // panel (launch hooks) owns its own focus and must not be stomped by a failed
        // connection landing on Retry/Demo behind it.
        if overlay.overlay == .hud {
            if pin {
                DispatchQueue.main.async { focus = .retry }
            } else if OverlayModel.shouldHoldForConnect(
                connected: newStatus == .connected,
                demoActive: demo.isActive
            ) {
                DispatchQueue.main.async { focus = .demo }
            }
        }
    }

    /// A panel's "Open Settings" shortcut: close the sheet first (sheet-on-sheet is
    /// unreliable on tvOS); its onDismiss then presents Settings.
    private func requestSettingsFromPanel() {
        pendingSettingsAfterPanel = true
        overlay.dismissPanel()
    }

    /// Ask the inline Vibes panel to put focus back on its last valid target (doorbell
    /// hide / foreground). The panel ignores the request when it already has focus.
    private func restoreVibesFocus() {
        guard overlay.overlay == .vibes else { return }
        vibesRestoreToken += 1
    }

    /// After returning to the foreground: if the inline Vibes panel is still up, restore
    /// its focus target by identity (foreground restoration never relies on a stale index).
    private func restoreFocusAfterForeground() {
        if showSettings || doorbell.coordinator.state.visible { return }
        if overlay.overlay == .vibes {
            restoreVibesFocus()
        } else if overlay.overlay == .hud, focus == nil {
            DispatchQueue.main.async { focus = hudDefaultFocus }
        }
    }

    /// Done / Menu inside the inline Vibes panel: dismiss back to the HUD (the
    /// .vibes → .hud branch of handleOverlayChange lands focus on the Vibes button).
    private func closeVibes() {
        overlay.noteInteraction()
        overlay.dismissPanel()
    }

    /// Vibes panel "Settings": close the panel first, then present Settings from the
    /// .vibes → .hud transition (one modal workflow at a time).
    private func openSettingsFromVibes() {
        pendingSettingsFromVibes = true
        overlay.dismissPanel()
    }

    /// After a Speakers/Queue sheet fully dismisses: either chain into Settings (the
    /// panel's "Open Settings" shortcut) or land focus back on the HUD button that
    /// opened the panel — never dead focus, never all the way out to the clean stage.
    private func panelDidDismiss(returnTo target: FocusTarget) {
        if pendingSettingsAfterPanel {
            pendingSettingsAfterPanel = false
            showSettings = true
            return
        }
        overlay.showHUD()
        DispatchQueue.main.async { focus = target }
    }

    private func handleSettingsChange(_ isShown: Bool) {
        updateIdleAndAmbient()
        if isShown {
            // Only one modal workflow at a time: opening Settings closes Vibes.
            if overlay.overlay == .vibes {
                pendingSettingsFromVibes = false
                overlay.dismissPanel()
            }
            return
        }
        // Returning from Settings: re-apply engine (cinematic vs classic) and land focus
        // on the HUD, otherwise the remote can come back dead.
        if !isShown {
            vibeState.setCinematicAmbientEnabled(ServerConfig.cinematicAmbient)
            applyVibeConfig()
            doorbell.sync()
            overlay.showHUD()
            DispatchQueue.main.async { focus = .settings }
        }
    }

    private func handleCinematicPrefChange(_ enabled: Bool) {
        vibeState.setCinematicAmbientEnabled(enabled)
        applyVibeConfig(jumpTo: 0)
    }

    private func handleDisplayModeChange() {
        applyVibeConfig()
    }

    /// The stage may hold focus ONLY in the clean/ambient states. While the HUD or any
    /// sheet is up it must be unfocusable — otherwise focus can escape the HUD onto the
    /// invisible stage, where the next press does stage actions (preset flips / HUD
    /// re-show): the second half of the build-19 "glitchy nav" bug.
    private var stageFocusable: Bool {
        (overlay.overlay == .none || overlay.overlay == .ambient)
            && !showSettings
            && !doorbell.coordinator.state.visible
    }

    /// Invisible focusable "stage" that owns the remote in the clean state.
    ///
    /// Button map (mirrors Android RemoteNavModel — see RemoteNavPolicy):
    ///   Select short → play/pause
    ///   Select long  → mode-aware menu (Vibes or Photos)
    ///   Swipe L/R    → prev/next preset (visualizer only)
    ///   Swipe U/D    → show HUD
    ///   Play/Pause   → toggle playback
    private var stage: some View {
        Color.clear
            .contentShape(Rectangle())
            .focusable(stageFocusable)
            .focused($focus, equals: .stage)
            .focusEffectDisabled()
            // Short Select = play/pause (most common action).
            .onTapGesture {
                if !wokeFromAmbient() {
                    dismissNavHintIfNeeded()
                    togglePlayback()
                }
            }
            // Long Select = mode-aware menu (Vibes in visualizer, Photos in photos mode).
            .onLongPressGesture(minimumDuration: RemoteNavPolicy.longPressSeconds) {
                openModeAwareMenu()
            }
            .onMoveCommand(perform: handleMove)
            .onPlayPauseCommand(perform: togglePlayback)
            // While the ambient card is up, trap Menu to WAKE rather than exit the app
            // (research §3c). Attached only during ambient so Menu is never trapped
            // in the normal clean state.
            .modifier(WakeOnMenu(enabled: overlay.overlay == .ambient) { _ = wokeFromAmbient() })
            // While the DEMO is running on the clean stage, BACK/Menu exits the demo
            // first (mirrors the ambient wake convention — one intercepted press with a
            // clear result, never a permanent trap): the next Menu exits to Home as usual.
            .modifier(WakeOnMenu(enabled: demo.isActive && overlay.overlay != .ambient) { exitDemo() })
            .modifier(WakeOnMenu(enabled: doorbell.coordinator.state.visible) {
                doorbell.coordinator.dismiss()
            })
            .ignoresSafeArea()
    }

    // MARK: - Mini now-playing card

    /// The user-chosen corner, resolved from the persisted raw string (fallback: the default).
    private var miniCardCorner: ServerConfig.MiniCardCorner {
        ServerConfig.MiniCardCorner(rawValue: miniCardCornerRaw) ?? .bottomTrailing
    }

    /// Frame alignment for the chosen corner — where the card sits inside the full-screen
    /// layer before the fine offset is applied.
    private var miniCardAlignment: Alignment {
        switch miniCardCorner {
        case .topLeading: return .topLeading
        case .topTrailing: return .topTrailing
        case .bottomLeading: return .bottomLeading
        case .bottomTrailing: return .bottomTrailing
        }
    }

    /// The fine offset as a signed vector, chosen so a POSITIVE user offset always moves the
    /// card AWAY from its anchored edges toward screen center — intuitive regardless of corner.
    /// SwiftUI `.offset` is +x→right, +y→down, so:
    ///   • leading corners anchor the left edge  → +x moves right (toward center): sign +1
    ///   • trailing corners anchor the right edge → +x moves left  (toward center): sign −1
    ///   • top corners anchor the top edge        → +y moves down  (toward center): sign +1
    ///   • bottom corners anchor the bottom edge  → +y moves up    (toward center): sign −1
    private var miniCardOffset: CGSize {
        let xSign: CGFloat
        switch miniCardCorner {
        case .topLeading, .bottomLeading: xSign = 1
        case .topTrailing, .bottomTrailing: xSign = -1
        }
        let ySign: CGFloat
        switch miniCardCorner {
        case .topLeading, .topTrailing: ySign = 1
        case .bottomLeading, .bottomTrailing: ySign = -1
        }
        let x = CGFloat(ServerConfig.clampOffset(miniCardOffsetX)) * xSign
        let y = CGFloat(ServerConfig.clampOffset(miniCardOffsetY)) * ySign
        return CGSize(width: x, height: y)
    }

    /// Show the compact card only when the clean stage is up (HUD hidden — never both the
    /// mini card and the full HUD at once), the user hasn't turned it off, there's actually
    /// something to show, and we're playing or paused (not stopped/idle).
    private var showMiniCard: Bool {
        // Debug/verify hook: `-spinviz.forceMiniCard YES` forces the card on (placeholder
        // content when nothing's playing) so the simulator verify pass can screenshot its
        // layout without live playback. Harmless/absent in normal use.
        if UserDefaults.standard.bool(forKey: "spinviz.forceMiniCard") { return true }
        return overlay.overlay == .none
            && showNowPlayingOverlay
            && model.hasMetadata
            && (model.playbackStatus == .playing || model.playbackStatus == .paused)
    }

    // MARK: - Panels (Speakers / Queue) sheet bindings

    /// Presents the Speakers sheet while `overlay == .speakers`; dismissing returns to clean.
    private var speakersSheet: Binding<Bool> {
        Binding(get: { overlay.overlay == .speakers },
                set: { if !$0, overlay.overlay == .speakers { overlay.dismissPanel() } })
    }
    private var queueSheet: Binding<Bool> {
        Binding(get: { overlay.overlay == .queue },
                set: { if !$0, overlay.overlay == .queue { overlay.dismissPanel() } })
    }
    private var photosSheet: Binding<Bool> {
        Binding(get: { overlay.overlay == .photos },
                set: { if !$0, overlay.overlay == .photos { overlay.dismissPanel() } })
    }

    // MARK: - Idle timer + ambient gating

    /// Tie `UIApplication.isIdleTimerDisabled` to (foreground && connected && playing) — but
    /// only when the user hasn't disabled "keep awake" — and open/close the ambient gate on the
    /// same condition (minus any modal). Called from every relevant state change (research §3b).
    private func updateIdleAndAmbient(foreground: Bool = true) {
        let connectedAndPlaying = model.status == .connected && model.isPlaying
        #if canImport(UIKit)
        // Demo playback counts as "playing" for the keep-awake gate — the demo IS the
        // screen content. (It does NOT open the ambient gate below: ambient is the
        // connected now-playing card.)
        let keepAwake = foreground && (connectedAndPlaying || demo.isActive)
            && ServerConfig.keepAwakeWhilePlaying
        UIApplication.shared.isIdleTimerDisabled = keepAwake
        #endif
        // Ambient may engage only while foreground, connected+playing, and no modal is up.
        overlay.setAmbientAllowed(foreground && connectedAndPlaying && !showSettings)
    }

    /// If the ambient card is showing, treat the event as a wake-only: exit ambient and
    /// swallow the action (mirrors screensaver behavior). Returns true if it woke.
    private func wokeFromAmbient() -> Bool {
        guard overlay.overlay == .ambient else { return false }
        overlay.noteInteraction()
        return true
    }

    /// Attaches `onExitCommand` to WAKE from ambient, only while enabled.
    private struct WakeOnMenu: ViewModifier {
        let enabled: Bool
        let action: () -> Void
        func body(content: Content) -> some View {
            if enabled { content.onExitCommand(perform: action) } else { content }
        }
    }

    // MARK: - Setup

    private func setup() {
        overlay.setHoldForConnect(
            OverlayModel.shouldHoldForConnect(
                connected: model.status == .connected,
                demoActive: demo.isActive
            )
        )
        // Pin the HUD for a deterministic screenshot in the verify pass. Marked as a
        // hook pin so `-spinviz.autoDemo YES` still keeps the pinned HUD (with DEMO badge)
        // while a server-less failure pin is cleared for the demo's clean stage.
        if UserDefaults.standard.bool(forKey: "spinviz.pinHUD") {
            overlay.setPinned(true, hook: true)
        }
        // Automation hook: open Settings on launch for the simulator verify pass.
        if UserDefaults.standard.bool(forKey: "spinviz.autoOpenSettings") {
            showSettings = true
        }
        // Automation hook: open a panel on launch for the simulator verify pass.
        if UserDefaults.standard.bool(forKey: "spinviz.autoOpenSpeakers") { overlay.showSpeakers() }
        if UserDefaults.standard.bool(forKey: "spinviz.autoOpenQueue") { overlay.showQueue() }
        if UserDefaults.standard.bool(forKey: "spinviz.autoOpenVibes") { overlay.showVibes() }
        // Push the persisted vibe playlist + shuffle config into the engine (it starts
        // idle and applies these in its first render tick).
        vibeState.setCinematicAmbientEnabled(cinematicAmbient)
        applyVibeConfig(jumpTo: 0)
        // Automation hook: `-spinviz.autoFluidScene YES` jumps straight to the
        // fluid-engine row (simulator verify pass / screenshots).
        // `-spinviz.fluidMaterial <id>` picks one material's row; plain
        // `-spinviz.autoFluidScene YES` lands on the first fluid row (Aurora).
        let wantMaterial = UserDefaults.standard.string(forKey: "spinviz.fluidMaterial")
        if UserDefaults.standard.bool(forKey: "spinviz.autoFluidScene") || wantMaterial != nil {
            let idx = CinematicCatalog.scenes.firstIndex { row in
                row.engine == .fluid && (wantMaterial == nil || row.material == wantMaterial)
            }
            if let idx { shader.jumpToPreset(at: idx, manual: false) }
        }
        applyTransitionPrefs()
        doorbell.attach(model: model)
        doorbell.sync()
        // Automation hook: force the ambient card for a deterministic screenshot.
        if UserDefaults.standard.bool(forKey: "spinviz.forceAmbient") { overlay.debugShowAmbient() }
        // Automation hook: `-spinviz.autoDemo YES` starts Demo Mode on launch, for the
        // simulator verify pass / App Store screenshot automation.
        if UserDefaults.standard.bool(forKey: "spinviz.autoDemo") {
            DispatchQueue.main.async { startDemo() }
        }
        // HUD is shown on launch (OverlayModel default) → focus its primary control
        // (play/pause); otherwise the stage owns focus so the remote is live immediately.
        // An inline panel / sheet owns its own focus (handleOverlayChange releases ours).
        focus = overlay.overlay == .hud ? .playPause : .stage
        // Seed the idle-timer + ambient gate from the current state.
        updateIdleAndAmbient()
    }

    // MARK: - Remote handlers

    private func handleMove(_ direction: MoveCommandDirection) {
        if wokeFromAmbient() { return } // first press only wakes
        overlay.noteInteraction()
        dismissNavHintIfNeeded()
        switch direction {
        case .left:
            if displayMode == .visualizer {
                if cinematicActive { shader.previousPreset() } else { projectM.previousPreset() }
            } else { overlay.showHUD() }
        case .right:
            if displayMode == .visualizer {
                if cinematicActive { shader.nextPreset() } else { projectM.nextPreset() }
            } else { overlay.showHUD() }
        case .up, .down:
            overlay.showHUD()
        @unknown default:
            break
        }
    }

    /// Long-Select / mode-aware menu entry: Vibes browser in Live Visualizer,
    /// rustFrame Photos menu in Art & Photos. Never shows vibe UI over photos.
    private func openModeAwareMenu() {
        if wokeFromAmbient() { return }
        overlay.noteInteraction()
        dismissNavHintIfNeeded()
        switch RemoteNavPolicy.menuKind(displayMode: displayMode) {
        case .photosMenu:
            overlay.showPhotos()
        case .vibeBrowser:
            overlay.showVibes()
        }
    }

    private func dismissNavHintIfNeeded() {
        guard !navHintDismissed else { return }
        navHintDismissed = true
    }

    private func togglePlayback() {
        if wokeFromAmbient() { return } // first press only wakes
        overlay.noteInteraction()
        // In demo mode play/pause controls the local demo track, not MA.
        if demo.isActive {
            demo.togglePause()
            overlay.flashToast(demo.isPaused ? "⏸ Demo paused" : "▶ Demo")
            return
        }
        guard model.canPlayPause else {
            overlay.flashToast("Play/pause not available")
            return
        }
        let willPlay = !model.isPlaying
        Task { await model.togglePlayPause() }
        overlay.flashToast(willPlay ? "▶ Play" : "⏸ Pause")
    }

    private func handlePresetChange(_ path: String) {
        vibeState.noteCurrentPreset(path: path)
        presetName = vibeState.currentPresetDisplayName ?? (path as NSString).lastPathComponent
        // Only toast preset names the user asked for, not the auto-cycle.
        if projectM.manualChangePending {
            projectM.manualChangePending = false
            overlay.flashToast(presetName)
        }
    }

    private func handleSceneChange(_ scene: CinematicScene) {
        vibeState.noteCurrentPreset(path: scene.id)
        presetName = scene.displayName
        if scene.engine == .fluid && scene.material != fluidMaterialID {
            fluidMaterialID = scene.material
            // Material swap rebuilds FluidGLView (.id). Re-apply pause/fps
            // so the new view is not left paused (black) under the old intent.
            syncVisualizerEngines()
        }
        if fluidSceneActive != (scene.engine == .fluid) {
            fluidSceneActive = (scene.engine == .fluid)
            syncVisualizerEngines()
        }
        if shader.manualChangePending {
            shader.manualChangePending = false
            overlay.flashToast(presetName)
        }
    }

    /// The fluid engine could not initialize (no ES3 / no renderable format —
    /// not expected on any shipped Apple TV): fall back to a cinematic scene.
    /// Never a crash, never a black screen (design doc §2.3).
    /// The fluid engine reported it cannot run. If only this material's
    /// display variant failed, hide that material's row(s) and leave the rest
    /// of the family selectable; otherwise the engine is unusable on this GPU
    /// and every fluid row goes. Either way we land on a cinematic scene —
    /// never a crash, never a black screen.
    private func handleFluidUnavailable() {
        let materialOnly = fluid.view?.materialFailure ?? false
        if materialOnly {
            let id = fluidMaterialID
            CinematicCatalog.markUnavailable(ids: CinematicCatalog.sceneIDs(material: id))
            RemoteLog.shared.log(
                "fluid material '\(id)' unavailable — hiding its row",
                level: "warn", category: "visuals"
            )
        } else {
            CinematicCatalog.markUnavailable(ids: CinematicCatalog.fluidSceneIDs)
            RemoteLog.shared.log(
                "fluid engine unavailable — hiding all fluid rows",
                level: "warn", category: "visuals"
            )
        }
        fluidSceneActive = false
        shader.jumpToPreset(at: CinematicCatalog.fluidFallbackIndex, manual: false)
        syncVisualizerEngines()
    }

    // MARK: - Demo Mode

    /// HUD button / autoDemo hook: start local demo playback. The state machine refuses
    /// while a real Sendspin stream is active, so this is always safe to call.
    private func startDemo() {
        demo.serverStreamChanged(active: model.streamActive) // seed, in case no change fired yet
        demo.requestStart()
        if demo.isActive {
            // Demo owns the clean stage. A failed connection pins the HUD; clear that
            // pin (and the connect hold) so the demo is actually visible — except when
            // `-spinviz.pinHUD YES` explicitly asks for a pinned HUD screenshot, where
            // the HUD (with its DEMO badge) stays up (enterDemoStage returns false).
            overlay.flashToast("▶ Demo — bundled track")
            _ = overlay.enterDemoStage()
        } else {
            overlay.flashToast(model.streamActive ? "Music Assistant is playing" : "Demo unavailable")
        }
    }

    /// BACK/Menu on the clean stage or the HUD's Exit Demo button.
    private func exitDemo() {
        guard demo.isActive else { return }
        demo.requestExit()
        overlay.setHoldForConnect(
            OverlayModel.shouldHoldForConnect(
                connected: model.status == .connected,
                demoActive: demo.isActive
            )
        )
        repinIfFailedAfterDemo()
        overlay.flashToast("Demo ended")
    }

    /// After the demo ends, resurface the failed-connection HUD (with Retry focused)
    /// that `shouldPin` suppressed while the demo owned the screen.
    private func repinIfFailedAfterDemo() {
        let pin = OverlayModel.shouldPin(failed: model.status.isFailed, demoActive: demo.isActive)
        overlay.setPinned(pin)
        if pin {
            DispatchQueue.main.async { focus = .retry }
        }
    }

    /// A real Sendspin stream started/ended. Starting one stops the demo (server always
    /// wins); the toast tells the user why their demo just ended.
    private func handleServerStreamChange(_ active: Bool) {
        let wasActive = demo.isActive
        demo.serverStreamChanged(active: active)
        if wasActive, !demo.isActive {
            // A stream starting implies a live connection, so this is normally a
            // no-op; kept so every demo exit path applies the same pin rule.
            repinIfFailedAfterDemo()
            overlay.flashToast("Music Assistant stream started — demo ended")
        }
    }

    // MARK: - Vibes browser plumbing

    /// Push the current VibeState playlist + auto-cycle config into the active engine.
    /// Cinematic Ambient does not load milks into projectM; LEFT/RIGHT / shuffle walk the 6 scenes.
    /// - Parameter jumpTo: index to load immediately; nil keeps the on-screen preset
    ///   when it survives into the new playlist (shuffle flips), else falls back to 0.
    private func applyVibeConfig(jumpTo: Int? = nil) {
        if cinematicActive {
            projectM.setAutoAdvance(nil, random: false)
            shader.setAutoAdvance(vibeState.autoAdvanceInterval, random: vibeState.advanceRandomly)
            if let jumpTo {
                shader.jumpToPreset(at: jumpTo, manual: false)
            }
        } else {
            shader.setAutoAdvance(nil, random: false)
            projectM.setPlaylist(vibeState.playlistPaths, jumpTo: jumpTo)
            projectM.setAutoAdvance(vibeState.autoAdvanceInterval, random: vibeState.advanceRandomly)
        }
        syncVisualizerEngines()
    }

    /// Exactly one GL display-link at full rate. `preferredFramesPerSecond(0)` is the
    /// system max, not pause — use `setPaused` to stop a loop (and PCM drain).
    private func syncVisualizerEngines() {
        let photos = displayMode == .photos
        let ambientCard = overlay.overlay == .ambient
        if photos {
            shader.setPaused(true)
            fluid.setPaused(true)
            projectM.setPaused(false)
            projectM.setPreferredFramesPerSecond(2)
        } else if cinematicActive {
            projectM.setPaused(true)
            if fluidSceneActive {
                // Fluid owns GPU + ShaderAudio. Do not run a 5 fps cinematic
                // display-link; next/prev is pumped in ShaderController.send.
                shader.setPaused(true)
                fluid.setPaused(false)
                fluid.setPreferredFramesPerSecond(ambientCard ? 2 : 0)
            } else {
                fluid.setPaused(true)
                shader.setPaused(false)
                shader.setPreferredFramesPerSecond(ambientCard ? 2 : 0)
            }
        } else {
            shader.setPaused(true)
            fluid.setPaused(true)
            projectM.setPaused(false)
            projectM.setPreferredFramesPerSecond(ambientCard ? 2 : 0)
        }
    }

    private func applyTransitionPrefs() {
        let td = transitionDuration
        // ProjectMController is a thin wrapper — soft-cut lives on the engine.
        projectM.setTransition(seconds: td.seconds, hardCut: td.hardCut)
    }

    /// Vibe chip selected: switch the playlist and start playing that vibe now
    /// (Android parity — setMood loads the directory immediately).
    private func selectVibe(_ id: String) {
        vibeState.selectVibe(id)
        // A vibe change loads the new playlist from index 0; note that first preset as
        // current right away so the browser's list-entry anchor and now-playing marker
        // reflect the new vibe before the engine callback arrives (the callback confirms).
        if let first = vibeState.browseSnapshot.presets.first {
            vibeState.noteCurrentPreset(path: first.path)
            presetName = vibeState.currentPresetDisplayName ?? first.displayName
        }
        if cinematicActive {
            shader.manualChangePending = true
        } else {
            projectM.manualChangePending = true
        }
        applyVibeConfig(jumpTo: 0)
    }

    private func setShuffleMode(_ mode: VibeState.ShuffleMode) {
        vibeState.setShuffleMode(mode)
        // No forced jump: if the on-screen preset is in the new playlist (Vibe↔All
        // flips usually keep it), keep showing it.
        applyVibeConfig()
    }

    private func setShuffleDuration(_ seconds: Int) {
        vibeState.setShuffleDuration(seconds)
        if cinematicActive {
            shader.setAutoAdvance(vibeState.autoAdvanceInterval, random: vibeState.advanceRandomly)
        } else {
            projectM.setAutoAdvance(vibeState.autoAdvanceInterval, random: vibeState.advanceRandomly)
        }
    }

    /// Browser row clicked: resolve the stable preset id against the revision it was
    /// displayed at, at execution time. A stale generation or vanished id is a no-op
    /// (never plays a different preset by a stale index). The panel stays open.
    private func selectVibePreset(_ presetID: String, revision: Int) {
        guard let index = vibeState.resolveSelection(presetID: presetID, revision: revision) else {
            return
        }
        if cinematicActive {
            shader.jumpToPreset(at: index)
        } else {
            projectM.jumpToPreset(at: index)
        }
    }

    /// Browser row long-pressed: toggle the preset in/out of Favorites. Returns the new
    /// state for the panel's in-place footer confirmation. When the favorites list IS
    /// the active playlist, re-push it so the engine stays aligned.
    private func toggleFavorite(_ preset: VibeLibrary.Preset) -> Bool {
        let nowFavorite = vibeState.toggleFavorite(preset.id)
        if vibeState.favoritesDrivePlaylist { applyVibeConfig() }
        return nowFavorite
    }

    // MARK: - HUD overlay

    private var hud: some View {
        VStack(alignment: .leading, spacing: 20) {
            HStack(spacing: 12) {
                statusDot
                Text("SpinViz")
                    .font(.system(size: 26, weight: .semibold, design: .rounded))
                    .foregroundStyle(.white)
                if demo.isActive {
                    Text("DEMO")
                        .font(.caption2.weight(.bold))
                        .tracking(1.4)
                        .foregroundStyle(.white.opacity(0.9))
                        .padding(.horizontal, 10)
                        .padding(.vertical, 4)
                        .background(Capsule().fill(HUDTheme.accent.opacity(0.28)))
                        .overlay(Capsule().stroke(HUDTheme.accent.opacity(0.55), lineWidth: 1))
                }
                Spacer(minLength: 16)
                Text("\(model.status.label) · \(presetName)")
                    .font(.footnote.weight(.medium))
                    .foregroundStyle(.white.opacity(0.52))
                    .lineLimit(1)
                    .truncationMode(.tail)
            }

            NowPlayingCard(model: model)

            TransportControlsView(
                model: model,
                focus: $focus,
                demoActive: demo.isActive,
                demoPaused: demo.isPaused,
                onPlayPause: { togglePlayback() }
            )

            if model.status != .connected {
                Text(model.statusDetail)
                    .font(.callout)
                    .foregroundStyle(.white.opacity(0.7))
                    .lineLimit(2)
            }

            if demo.isActive {
                controlButton("Exit Demo", systemImage: "stop.circle", target: .demo) {
                    exitDemo()
                }
            } else if model.status != .connected {
                controlButton("Try the Visuals (Demo)", systemImage: "sparkles.tv", target: .demo) {
                    startDemo()
                }
            }

            HStack(spacing: 8) {
                Image(systemName: (model.audioIsLive || demo.isActive) ? "waveform" : "waveform.slash")
                    .font(.caption.weight(.semibold))
                Text(demo.isActive
                     ? (demo.isPaused ? "Demo paused — press Play to resume"
                                      : "Demo — “Let’s Get Live” · Team Ecohash")
                     : (model.audioIsLive ? "Visuals reacting to live audio"
                                          : "Waiting for music — demo motion"))
            }
            .font(.caption)
            .foregroundStyle(.white.opacity(0.48))

            controlRow
        }
        .padding(32)
        .frame(maxWidth: HUDTheme.panelWidth, alignment: .leading)
        .background { HUDTheme.panelBackground }
        .focusSection()
        // Declarative first-focus for the HUD's appearance (the programmatic set in
        // handleOverlayChange is the deferred fallback — same-frame assignment is racy).
        .defaultFocus($focus, hudDefaultFocus)
        // Menu hides the HUD — but ONLY when it's dismissable. While pinned (a failed
        // connection), we don't attach onExitCommand at all so Menu falls through to
        // the system and exits to Home (never trap Menu — App Review rejects that).
        .modifier(HideOnMenu(enabled: !overlay.pinned && !doorbell.coordinator.state.visible) { overlay.hideHUD() })
    }

    /// Attaches `onExitCommand` only when enabled, so Menu is never trapped when the
    /// HUD isn't meant to be dismissable.
    private struct HideOnMenu: ViewModifier {
        let enabled: Bool
        let action: () -> Void
        func body(content: Content) -> some View {
            if enabled { content.onExitCommand(perform: action) } else { content }
        }
    }

    /// Ordered by what users actually reach for from the HUD: Speakers and Queue FIRST
    /// (one Down from play/pause, Select — 2 presses total), then the visualizer preset
    /// pair, then Settings. Retry leads only while the connection is failed.
    ///
    /// Sizing: this row must NEVER overflow the HUD frame. Buttons that spill past the
    /// panel edge render over the raw visualizer AND sit outside the HUD's focus section,
    /// where the focus engine can't reach them (live-QA: Next-preset and Settings were
    /// unreachable). ViewThatFits steps down through three densities — full labels,
    /// compact labels, icons only — so the row always fits regardless of which
    /// mode-dependent buttons are present.
    private var controlRow: some View {
        ViewThatFits(in: .horizontal) {
            controlRowContent(font: .title3.weight(.semibold), spacing: 20, iconOnly: false)
            controlRowContent(font: .callout.weight(.semibold), spacing: 12, iconOnly: false)
            controlRowContent(font: .callout.weight(.semibold), spacing: 12, iconOnly: true)
        }
        // One focus region for the whole row: Down from the transport section lands here,
        // and Left/Right walk every button — including the rightmost — without escaping.
        .focusSection()
    }

    private func controlRowContent(font: Font, spacing: CGFloat, iconOnly: Bool) -> some View {
        HStack(spacing: spacing) {
            if model.status.isFailed {
                controlButton("Retry", systemImage: "arrow.clockwise", target: .retry,
                              iconOnly: iconOnly, font: font) {
                    Task { await model.retry() }
                }
            }

            controlButton("Speakers", systemImage: "hifispeaker.2.fill", target: .speakers,
                          iconOnly: iconOnly, font: font) {
                overlay.showSpeakers()
            }

            controlButton("Queue", systemImage: "list.bullet", target: .queue,
                          iconOnly: iconOnly, font: font) {
                overlay.showQueue()
            }

            // Mode-aware: Vibes in Live Visualizer, Photos menu in Art & Photos.
            if displayMode == .photos {
                controlButton("Photos", systemImage: "photo.on.rectangle", target: .vibes,
                              iconOnly: iconOnly, font: font) {
                    overlay.showPhotos()
                }
            } else {
                controlButton("Vibes", systemImage: "sparkles", target: .vibes,
                              iconOnly: iconOnly, font: font) {
                    overlay.showVibes()
                }
                // Icon-only preset chevrons — meaningless over rustFrame photos.
                controlButton("Previous preset", systemImage: "chevron.left.2", target: .presetPrev,
                              iconOnly: true, font: font) {
                    if cinematicActive { shader.previousPreset() } else { projectM.previousPreset() }
                }
                controlButton("Next preset", systemImage: "chevron.right.2", target: .presetNext,
                              iconOnly: true, font: font) {
                    if cinematicActive { shader.nextPreset() } else { projectM.nextPreset() }
                }
            }

            controlButton("Settings", systemImage: "gearshape.fill", target: .settings,
                          iconOnly: iconOnly, font: font) {
                overlay.bump()
                showSettings = true
            }
        }
    }

    private func controlButton(
        _ title: String, systemImage: String, target: FocusTarget,
        iconOnly: Bool = false,
        font: Font = .title3.weight(.semibold),
        action: @escaping () -> Void
    ) -> some View {
        Button(action: action) {
            Label(title, systemImage: systemImage)
                .labelStyle(ConditionalIconOnlyLabelStyle(iconOnly: iconOnly))
                .font(font)
                .lineLimit(1)
                .fixedSize()
        }
        .buttonStyle(HUDButtonStyle())
        .accessibilityLabel(title)
        .focused($focus, equals: target)
    }

    /// `.iconOnly` when asked, `.titleAndIcon` otherwise (a plain conditional on the
    /// label style — kept as a style so the call site stays declarative).
    private struct ConditionalIconOnlyLabelStyle: LabelStyle {
        let iconOnly: Bool
        func makeBody(configuration: Configuration) -> some View {
            if iconOnly {
                configuration.icon
            } else {
                Label(configuration)
            }
        }
    }

    private func toastView(_ text: String) -> some View {
        Text(text)
            .font(.system(size: 28, weight: .semibold, design: .rounded))
            .foregroundStyle(.white)
            .padding(.horizontal, 32)
            .padding(.vertical, 16)
            .background(Capsule().fill(.black.opacity(0.6)))
            .overlay(Capsule().stroke(.white.opacity(0.15), lineWidth: 1))
    }

    private var statusDot: some View {
        Circle()
            .fill(statusColor)
            .frame(width: 10, height: 10)
            .shadow(color: statusColor.opacity(0.9), radius: 6)
    }

    private var statusColor: Color {
        switch model.status {
        case .idle: return .gray
        case .discovering, .connecting: return .yellow
        case .connected: return .green
        case .failed: return .red
        }
    }

    /// Splits the onChange chain off `body` so the type checker can finish.
    private struct ContentLifecycle: ViewModifier {
        let overlay: OverlayModel
        var focus: FocusState<FocusTarget?>.Binding
        let model: ConnectionModel
        let demoActive: Bool
        let showSettings: Bool
        let transitionDurationRaw: String
        let doorbell: DoorbellRuntime
        let doorbellEnabled: Bool
        let haEnabled: Bool
        let haTokenStored: String
        let handleOverlayChange: (OverlayModel.Overlay, OverlayModel.Overlay) -> Void
        let handleStatusChange: (ConnectionModel.Status) -> Void
        let handleServerStreamChange: (Bool) -> Void
        let handleSettingsChange: (Bool) -> Void
        let applyTransitionPrefs: () -> Void
        let updateIdleAndAmbient: (Bool) -> Void
        let cinematicAmbient: Bool
        let displayModeRaw: String
        let handleCinematicPrefChange: (Bool) -> Void
        let handleDisplayModeChange: () -> Void
        let restoreVibesFocus: () -> Void
        let restoreFocusAfterForeground: () -> Void
        @Environment(\.scenePhase) private var scenePhase

        func body(content: Content) -> some View {
            content
                .onChange(of: overlay.overlay) { oldValue, newValue in
                    handleOverlayChange(oldValue, newValue)
                }
                .onChange(of: focus.wrappedValue) { _, newFocus in
                    overlay.hudFocusActive = (newFocus != nil && newFocus != .stage)
                    if overlay.overlay == .hud { overlay.noteInteraction() }
                }
                .onChange(of: model.playbackStatus) { _, _ in updateIdleAndAmbient(true) }
                .onChange(of: model.status) { _, newStatus in handleStatusChange(newStatus) }
                .onChange(of: model.streamActive) { _, active in handleServerStreamChange(active) }
                .onChange(of: demoActive) { _, _ in updateIdleAndAmbient(true) }
                .onChange(of: showSettings) { _, isShown in handleSettingsChange(isShown) }
                .onChange(of: transitionDurationRaw) { _, _ in applyTransitionPrefs() }
                .onChange(of: cinematicAmbient) { _, enabled in handleCinematicPrefChange(enabled) }
                .onChange(of: displayModeRaw) { _, _ in handleDisplayModeChange() }
                .onChange(of: scenePhase) { _, phase in
                    updateIdleAndAmbient(phase == .active)
                    if phase == .active { restoreFocusAfterForeground() }
                }
                .modifier(DoorbellLifecycle(
                    doorbell: doorbell,
                    doorbellEnabled: doorbellEnabled,
                    haEnabled: haEnabled,
                    haTokenStored: haTokenStored,
                    overlay: overlay,
                    showSettings: showSettings,
                    focus: focus,
                    restoreVibesFocus: restoreVibesFocus
                ))
        }
    }

    private struct DoorbellLifecycle: ViewModifier {
        let doorbell: DoorbellRuntime
        let doorbellEnabled: Bool
        let haEnabled: Bool
        let haTokenStored: String
        let overlay: OverlayModel
        let showSettings: Bool
        var focus: FocusState<FocusTarget?>.Binding
        let restoreVibesFocus: () -> Void

        func body(content: Content) -> some View {
            content
                .onChange(of: doorbellEnabled) { _, _ in doorbell.sync() }
                .onChange(of: haEnabled) { _, _ in doorbell.sync() }
                .onChange(of: haTokenStored) { _, _ in doorbell.sync() }
                .onChange(of: doorbell.coordinator.state.visible) { _, visible in
                    if visible {
                        DispatchQueue.main.async { focus.wrappedValue = .doorbell }
                    } else {
                        // Restore focus by the TOPMOST overlay after the doorbell hides:
                        // Settings sheet → leave focus to the sheet; Vibes inline panel →
                        // ask it to restore its prior target; HUD → default; else stage.
                        if showSettings {
                            focus.wrappedValue = nil
                        } else if overlay.overlay == .vibes {
                            // Release the hidden doorbell target; the panel restores its
                            // prior Vibes focus target by identity.
                            focus.wrappedValue = nil
                            restoreVibesFocus()
                        } else if overlay.overlay == .hud {
                            DispatchQueue.main.async { focus.wrappedValue = .playPause }
                        } else {
                            focus.wrappedValue = .stage
                        }
                    }
                }
        }
    }
}
