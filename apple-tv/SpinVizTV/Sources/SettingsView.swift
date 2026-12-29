// ABOUTME: Minimal, D-pad-friendly tvOS Settings screen. Shows the live connection
// ABOUTME: status + which server is in use, and lets the user edit the Music
// ABOUTME: Assistant server address (persisted, then reconnect on Save).
//
// Kept deliberately simple and legible at 10 feet — a functional settings pass,
// not a nav overhaul. The full-screen tvOS keyboard opens when the address field
// is focused and Select is pressed.

import SwiftUI

struct SettingsView: View {
    let model: ConnectionModel
    @Environment(\.dismiss) private var dismiss

    /// Seeded from the persisted value so the field shows the current server.
    @State private var address: String = ServerConfig.rawAddress

    /// The user-chosen player name ("" = use the derived default). Saved (with the
    /// address) by Save & Reconnect; the new name goes out in the reconnect hello,
    /// which RENAMES this player in Music Assistant (the client id never changes).
    @State private var playerName: String = ClientIdentity.customPlayerName

    /// The mini now-playing card toggle — same UserDefaults key ContentView reads, so the
    /// change takes effect immediately on the visualizer behind this sheet.
    @AppStorage(ServerConfig.showNowPlayingOverlayKey) private var showNowPlayingOverlay = true

    /// Mini-card placement — same keys ContentView reads, so nudges apply live behind the sheet.
    @AppStorage(ServerConfig.miniCardCornerKey) private var miniCardCornerRaw =
        ServerConfig.MiniCardCorner.bottomTrailing.rawValue
    @AppStorage(ServerConfig.miniCardOffsetXKey) private var miniCardOffsetX = 0
    @AppStorage(ServerConfig.miniCardOffsetYKey) private var miniCardOffsetY = 0

    /// Point size of a single ± offset step.
    private let offsetStep = 10

    // Home Assistant side-channel (groups + queue). URL/token are edited here and saved
    // on "Save Home Assistant"; the enable toggle persists immediately via @AppStorage.
    @State private var haBaseURL: String = ServerConfig.haRawBaseURL
    @State private var haToken: String = ServerConfig.haToken
    @AppStorage(ServerConfig.haEnabledKey) private var haEnabled = false

    // Issue 7 doorbell overlay (opt-in; lives under the HA / Multiroom area).
    @AppStorage(DoorbellPrefs.enabledKey) private var doorbellEnabled = false
    @AppStorage(DoorbellPrefs.entitiesKey) private var doorbellEntities = DoorbellPrefs.defaultEntities
    @AppStorage(DoorbellPrefs.cameraKey) private var doorbellCamera = DoorbellPrefs.defaultCamera
    @AppStorage(DoorbellPrefs.titleKey) private var doorbellTitle = DoorbellPrefs.defaultTitle
    @AppStorage(DoorbellPrefs.durationKey) private var doorbellDurationRaw = DoorbellPrefs.Duration.medium.rawValue
    @AppStorage(DoorbellPrefs.duckKey) private var doorbellDuckRaw = DoorbellPrefs.DuckLevel.medium.rawValue

    // Ambient / idle mode.
    @AppStorage(ServerConfig.keepAwakeWhilePlayingKey) private var keepAwake = true
    @AppStorage(ServerConfig.ambientEnabledKey) private var ambientEnabled = true
    @AppStorage(ServerConfig.ambientAfterSecondsKey) private var ambientAfterSeconds = 300

    // Main-screen display mode + rustFrame provider.
    @AppStorage(ServerConfig.displayModeKey) private var displayModeRaw = DisplayMode.visualizer.rawValue
    @State private var rustFrameBaseURL: String = ServerConfig.rustFrameBaseURL
    @AppStorage(ServerConfig.rustFrameChannelIDKey) private var rustFrameChannelID = RustFrameClient.defaultChannelID
    @State private var channels: [RustFrameClient.Channel] = []
    @State private var channelsError: String?
    @State private var channelsLoading = false
    @AppStorage(ServerConfig.presetPackKey) private var presetPackRaw = ServerConfig.PresetPack.starter.rawValue
    @AppStorage(ServerConfig.transitionDurationKey) private var transitionDurationRaw =
        ServerConfig.TransitionDuration.medium.rawValue
    /// Ambient vibe: cinematic GLSL (default) vs Classic MilkDrop. Absent key → true.
    @AppStorage(ServerConfig.cinematicAmbientKey) private var cinematicAmbient = true
    /// Fluid engine (Aurora Drift) tuning axes — 1.0 = the rig-tuned defaults.
    @AppStorage(ServerConfig.fluidAnimationSpeedKey) private var fluidAnimationSpeed = 1.0
    @AppStorage(ServerConfig.fluidIntensityKey) private var fluidIntensity = 1.0
    /// Comfort controls (engine-level; default OFF = today's look). Read live by
    /// the GL views from the same keys.
    @AppStorage(ServerConfig.reduceFlashesKey) private var reduceFlashes = false
    @AppStorage(ServerConfig.reduceMotionKey) private var reduceMotion = false

    /// About / Open-Source Licenses (the in-app LGPL surface for libprojectM).
    @State private var showLicenses = false

    var body: some View {
        ScrollViewReader { proxy in
            ScrollView {
                VStack(alignment: .leading, spacing: 48) {
                    Text("Settings")
                        .font(.system(size: 56, weight: .bold, design: .rounded))
                        .foregroundStyle(.white)

                    connectionSection
                    serverSection
                    playerSection
                    displayModeSection
                    transitionSection
                    presetPackSection
                    homeAssistantSection
                    if StoreSurface.doorbellExposed {
                        doorbellSection
                    }
                    ambientSection
                        .id("ambient")
                    overlaySection
                    aboutSection
                    buttons
                }
                .padding(80)
                .frame(maxWidth: .infinity, alignment: .leading)
            }
            .sheet(isPresented: $showLicenses) { AboutLicensesView() }
            .onAppear {
                // Verify hook (`-spinviz.settingsScrollAmbient YES`): jump to the Screen /
                // ambient section so the simulator pass can screenshot it below the fold.
                if UserDefaults.standard.bool(forKey: "spinviz.settingsScrollAmbient") {
                    proxy.scrollTo("ambient", anchor: .top)
                }
                // Verify hook (`-spinviz.autoOpenLicenses YES`): present the About /
                // Open-Source Licenses sheet so the simulator pass can screenshot it.
                if UserDefaults.standard.bool(forKey: "spinviz.autoOpenLicenses") {
                    showLicenses = true
                }
            }
        }
    }

    // MARK: - Current connection status

    private var connectionSection: some View {
        VStack(alignment: .leading, spacing: 14) {
            sectionLabel("Connection")
            HStack(spacing: 16) {
                Circle()
                    .fill(statusColor)
                    .frame(width: 24, height: 24)
                Text(model.status.label)
                    .font(.title2.weight(.semibold))
                    .foregroundStyle(statusColor)
            }
            Text(model.statusDetail)
                .font(.title3)
                .foregroundStyle(.white.opacity(0.75))
                .fixedSize(horizontal: false, vertical: true)
            row("Server in use", model.targetURL?.absoluteString ?? "—")
        }
        .cardBackground()
    }

    // MARK: - Editable server address

    private var serverSection: some View {
        VStack(alignment: .leading, spacing: 16) {
            sectionLabel("Music Assistant server address")
            TextField("host or host:port", text: $address)
                .textFieldStyle(.plain)
                .font(.title2)
                .padding(24)
                .background(
                    RoundedRectangle(cornerRadius: 16, style: .continuous)
                        .fill(.white.opacity(0.08))
                )
                .textContentType(.URL)
                .autocorrectionDisabled(true)
            Text("Examples: host:8927  ·  ws://host:8927/sendspin")
                .font(.callout)
                .foregroundStyle(.white.opacity(0.5))
        }
        .cardBackground()
    }

    // MARK: - Player name (how this TV appears in Music Assistant)

    private var playerSection: some View {
        VStack(alignment: .leading, spacing: 16) {
            sectionLabel("Player name")
            TextField(ClientIdentity.effectivePlayerName(), text: $playerName)
                .textFieldStyle(.plain)
                .font(.title2)
                .padding(24)
                .background(
                    RoundedRectangle(cornerRadius: 16, style: .continuous)
                        .fill(.white.opacity(0.08))
                )
                .autocorrectionDisabled(true)
            Text("How this TV appears in Music Assistant (e.g. \"Living Room SpinViz\"). Leave empty for the default. Renames this player — it never creates a new one.")
                .font(.callout)
                .foregroundStyle(.white.opacity(0.5))
                .fixedSize(horizontal: false, vertical: true)
        }
        .cardBackground()
    }

    // MARK: - Home Assistant (groups + queue side-channel)

    private var homeAssistantSection: some View {
        VStack(alignment: .leading, spacing: 16) {
            sectionLabel("Home Assistant (speaker groups + queue)")
            Toggle("Use Home Assistant", isOn: $haEnabled)
                .font(.title2.weight(.semibold))
                .foregroundStyle(.white)
            Text("Speaker grouping and the play queue aren't part of Sendspin, so SpinViz reaches them through your Home Assistant server. Core playback works with this off.")
                .font(.callout)
                .foregroundStyle(.white.opacity(0.5))
                .fixedSize(horizontal: false, vertical: true)

            Text("Home Assistant address")
                .font(.title3.weight(.semibold))
                .foregroundStyle(.white)
                .padding(.top, 8)
            TextField("host or host:port", text: $haBaseURL)
                .textFieldStyle(.plain)
                .font(.title2)
                .padding(24)
                .background(RoundedRectangle(cornerRadius: 16, style: .continuous).fill(.white.opacity(0.08)))
                .textContentType(.URL)
                .autocorrectionDisabled(true)
            Text("Examples: 192.168.1.7:8123  ·  http://homeassistant.local:8123")
                .font(.callout)
                .foregroundStyle(.white.opacity(0.5))

            Text("Long-lived access token")
                .font(.title3.weight(.semibold))
                .foregroundStyle(.white)
                .padding(.top, 8)
            SecureField("Paste a long-lived access token", text: $haToken)
                .textFieldStyle(.plain)
                .font(.title2)
                .padding(24)
                .background(RoundedRectangle(cornerRadius: 16, style: .continuous).fill(.white.opacity(0.08)))
                .autocorrectionDisabled(true)
            Text("Create one in Home Assistant → your profile → Long-Lived Access Tokens.")
                .font(.callout)
                .foregroundStyle(.white.opacity(0.5))

            Button {
                ServerConfig.haRawBaseURL = haBaseURL.trimmingCharacters(in: .whitespacesAndNewlines)
                ServerConfig.haToken = haToken.trimmingCharacters(in: .whitespacesAndNewlines)
            } label: {
                Text("Save Home Assistant")
                    .font(.title3.weight(.semibold))
                    .padding(.horizontal, 12)
            }
            .padding(.top, 4)
            .disabled(!haEnabled)
            .opacity(haEnabled ? 1 : 0.35)
        }
        .cardBackground()
    }

    // MARK: - Doorbell overlay (Issue 7)

    private var doorbellToggleEnabled: Bool {
        haEnabled && !haToken.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty
    }

    private var doorbellSection: some View {
        VStack(alignment: .leading, spacing: 16) {
            sectionLabel("Doorbell overlay")
            Text("When someone rings (or a watched binary sensor flips on), duck the music on this TV and show the door camera. Opt-in only — needs a Home Assistant token. Other speakers stay full volume.")
                .font(.callout)
                .foregroundStyle(.white.opacity(0.5))
                .fixedSize(horizontal: false, vertical: true)

            Toggle("Show doorbell on this TV", isOn: Binding(
                get: { doorbellEnabled && doorbellToggleEnabled },
                set: { doorbellEnabled = $0 }
            ))
                .font(.title2.weight(.semibold))
                .foregroundStyle(.white)
                .disabled(!doorbellToggleEnabled)
                .opacity(doorbellToggleEnabled ? 1 : 0.35)

            if !doorbellToggleEnabled {
                Text("Enable Home Assistant and store a token first.")
                    .font(.callout)
                    .foregroundStyle(.yellow.opacity(0.85))
            }

            Text("Doorbell entities (comma-separated)")
                .font(.title3.weight(.semibold))
                .foregroundStyle(.white)
                .padding(.top, 8)
            TextField("binary_sensor.front_door_ding", text: $doorbellEntities)
                .textFieldStyle(.plain)
                .font(.title2)
                .padding(24)
                .background(RoundedRectangle(cornerRadius: 16, style: .continuous).fill(.white.opacity(0.08)))
                .autocorrectionDisabled(true)
                .disabled(!doorbellToggleEnabled)
                .opacity(doorbellToggleEnabled ? 1 : 0.35)

            Text("Camera entity")
                .font(.title3.weight(.semibold))
                .foregroundStyle(.white)
                .padding(.top, 8)
            TextField("camera.front_door", text: $doorbellCamera)
                .textFieldStyle(.plain)
                .font(.title2)
                .padding(24)
                .background(RoundedRectangle(cornerRadius: 16, style: .continuous).fill(.white.opacity(0.08)))
                .autocorrectionDisabled(true)
                .disabled(!doorbellToggleEnabled)
                .opacity(doorbellToggleEnabled ? 1 : 0.35)

            Text("Announcement title")
                .font(.title3.weight(.semibold))
                .foregroundStyle(.white)
                .padding(.top, 8)
            TextField(DoorbellPrefs.defaultTitle, text: $doorbellTitle)
                .textFieldStyle(.plain)
                .font(.title2)
                .padding(24)
                .background(RoundedRectangle(cornerRadius: 16, style: .continuous).fill(.white.opacity(0.08)))
                .disabled(!doorbellToggleEnabled)
                .opacity(doorbellToggleEnabled ? 1 : 0.35)

            Text("Duration")
                .font(.title3.weight(.semibold))
                .foregroundStyle(.white)
                .padding(.top, 8)
            Picker("Duration", selection: $doorbellDurationRaw) {
                ForEach(DoorbellPrefs.Duration.allCases) { d in
                    Text(d.label).tag(d.rawValue)
                }
            }
            .pickerStyle(.segmented)
            .disabled(!doorbellToggleEnabled)
            .opacity(doorbellToggleEnabled ? 1 : 0.35)

            Text("Duck")
                .font(.title3.weight(.semibold))
                .foregroundStyle(.white)
                .padding(.top, 8)
            Picker("Duck", selection: $doorbellDuckRaw) {
                ForEach(DoorbellPrefs.DuckLevel.allCases) { level in
                    Text(level.label).tag(level.rawValue)
                }
            }
            .pickerStyle(.segmented)
            .disabled(!doorbellToggleEnabled)
            .opacity(doorbellToggleEnabled ? 1 : 0.35)
        }
        .cardBackground()
        .onChange(of: doorbellEnabled) { _, on in
            if !on && !doorbellToggleEnabled { doorbellEnabled = false }
        }
    }

    // MARK: - Display mode (projectM vs rustFrame photos)

    private var displayModeSection: some View {
        VStack(alignment: .leading, spacing: 16) {
            sectionLabel("Display mode")
            Text("What fills the screen while music plays. Live Visualizer is the default.")
                .font(.callout)
                .foregroundStyle(.white.opacity(0.5))
                .fixedSize(horizontal: false, vertical: true)

            Picker("Display mode", selection: $displayModeRaw) {
                ForEach(DisplayMode.allCases) { mode in
                    Text(mode.label).tag(mode.rawValue)
                }
            }
            .pickerStyle(.segmented)

            Text("Ambient visuals")
                .font(.title3.weight(.semibold))
                .foregroundStyle(.white)
                .padding(.top, 8)
            Picker("Ambient visuals", selection: $cinematicAmbient) {
                Text("Cinematic").tag(true)
                Text("Classic (MilkDrop)").tag(false)
            }
            .pickerStyle(.segmented)
            Text("Cinematic is the default for the Ambient vibe (six GLSL scenes). Classic uses the MilkDrop pack.")
                .font(.callout)
                .foregroundStyle(.white.opacity(0.5))
                .fixedSize(horizontal: false, vertical: true)

            if cinematicAmbient {
                Text("Aurora Drift (fluid scene)")
                    .font(.title3.weight(.semibold))
                    .foregroundStyle(.white)
                    .padding(.top, 8)
                Picker("Fluid motion", selection: $fluidAnimationSpeed) {
                    Text("Calm").tag(0.6)
                    Text("Normal").tag(1.0)
                    Text("Brisk").tag(1.4)
                }
                .pickerStyle(.segmented)
                Picker("Fluid intensity", selection: $fluidIntensity) {
                    Text("Soft").tag(0.7)
                    Text("Normal").tag(1.0)
                    Text("Vivid").tag(1.3)
                }
                .pickerStyle(.segmented)
                Text("Motion scales how fast the fluid flows; intensity scales the paint and glow. Applies to the Aurora Drift scene in the Ambient vibe.")
                    .font(.callout)
                    .foregroundStyle(.white.opacity(0.5))
                    .fixedSize(horizontal: false, vertical: true)
            }

            if displayModeRaw == DisplayMode.photos.rawValue {
                Text("rustFrame URL")
                    .font(.title3.weight(.semibold))
                    .foregroundStyle(.white)
                    .padding(.top, 8)
                TextField("http://host:8085", text: $rustFrameBaseURL)
                    .textFieldStyle(.plain)
                    .font(.title2)
                    .padding(24)
                    .background(RoundedRectangle(cornerRadius: 16, style: .continuous).fill(.white.opacity(0.08)))
                    .textContentType(.URL)
                    .autocorrectionDisabled(true)
                    .onChange(of: rustFrameBaseURL) { _, newValue in
                        ServerConfig.rustFrameBaseURL = newValue
                        Task { await loadChannels() }
                    }

                Text("Channel")
                    .font(.title3.weight(.semibold))
                    .foregroundStyle(.white)
                    .padding(.top, 8)
                if channelsLoading {
                    Text("Loading channels…")
                        .font(.callout)
                        .foregroundStyle(.white.opacity(0.5))
                } else if let channelsError {
                    Text("Could not load channels: \(channelsError)")
                        .font(.callout)
                        .foregroundStyle(.white.opacity(0.5))
                } else if channels.isEmpty {
                    Text("No channels returned.")
                        .font(.callout)
                        .foregroundStyle(.white.opacity(0.5))
                } else {
                    Picker("Channel", selection: $rustFrameChannelID) {
                        ForEach(channels) { ch in
                            Text(ch.name).tag(ch.id)
                        }
                    }
                    .pickerStyle(.menu)
                }
            }
        }
        .cardBackground()
        .onAppear {
            if displayModeRaw == DisplayMode.photos.rawValue {
                Task { await loadChannels() }
            }
        }
        .onChange(of: displayModeRaw) { _, newValue in
            if newValue == DisplayMode.photos.rawValue {
                Task { await loadChannels() }
            }
        }
    }

    @MainActor
    private func loadChannels() async {
        channelsLoading = true
        channelsError = nil
        guard RustFrameClient.isConfigured(rustFrameBaseURL) else {
            channels = []
            channelsError = "Enter a photo server URL to load channels."
            channelsLoading = false
            return
        }
        do {
            let list = try await RustFrameClient.fetchChannels(baseURL: rustFrameBaseURL)
            channels = list
            // Keep selection valid if the previous channel vanished.
            if !list.contains(where: { $0.id == rustFrameChannelID }), let first = list.first {
                rustFrameChannelID = first.id
            }
        } catch {
            channelsError = error.localizedDescription
            channels = []
        }
        channelsLoading = false
    }

    // MARK: - Transitions (Issue 5)

    private var transitionSection: some View {
        VStack(alignment: .leading, spacing: 16) {
            sectionLabel("Transitions")
            Text("Crossfade between visualizations. Soft cuts blend outgoing and incoming frames — no hard black flash.")
                .font(.callout)
                .foregroundStyle(.white.opacity(0.5))
                .fixedSize(horizontal: false, vertical: true)
            Picker("Transitions", selection: $transitionDurationRaw) {
                ForEach(ServerConfig.TransitionDuration.allCases) { td in
                    Text(td.label).tag(td.rawValue)
                }
            }
            .pickerStyle(.segmented)
            .onChange(of: transitionDurationRaw) { _, newValue in
                ServerConfig.transitionDuration = ServerConfig.TransitionDuration.fromStored(newValue)
            }
        }
        .cardBackground()
    }

    // MARK: - Preset library (starter vs full)

    private var presetPackSection: some View {
        VStack(alignment: .leading, spacing: 16) {
            sectionLabel("Preset library")
            Text("Starter pack (~200 curated visuals across every vibe) is the default and fits small disks. Full library (~9,100 presets) is larger; restart the app after switching.")
                .font(.callout)
                .foregroundStyle(.white.opacity(0.5))
                .fixedSize(horizontal: false, vertical: true)
            Picker("Preset library", selection: $presetPackRaw) {
                ForEach(ServerConfig.PresetPack.allCases) { pack in
                    Text(pack.label).tag(pack.rawValue)
                }
            }
            .pickerStyle(.segmented)
            .onChange(of: presetPackRaw) { _, newValue in
                ServerConfig.preferredPresetPack = ServerConfig.PresetPack.fromStored(newValue)
            }
        }
        .cardBackground()
    }

    // MARK: - Ambient / idle mode

    private var ambientSection: some View {
        VStack(alignment: .leading, spacing: 16) {
            sectionLabel("Screen")
            Toggle("Keep the visualizer on while playing", isOn: $keepAwake)
                .font(.title2.weight(.semibold))
                .foregroundStyle(.white)
            Text("Prevents the tvOS screensaver from interrupting playback. When paused or stopped, the TV screensaves and sleeps normally.")
                .font(.callout)
                .foregroundStyle(.white.opacity(0.5))
                .fixedSize(horizontal: false, vertical: true)

            Toggle("Reduce flashes", isOn: $reduceFlashes)
                .font(.title2.weight(.semibold))
                .foregroundStyle(.white)
            Text("Caps beat flashes (amplitude ×0.6, at most 2.5 beats/s) and bloom ×0.6. Does not alter the scene (camera drift is not reduced).")
                .font(.callout)
                .foregroundStyle(.white.opacity(0.5))
                .fixedSize(horizontal: false, vertical: true)

            Toggle("Reduce motion", isOn: $reduceMotion)
                .font(.title2.weight(.semibold))
                .foregroundStyle(.white)
            Text("Calmer beat tail (×1.5 longer), bloom ×0.6, feedback ×0.5, slower fluid (speed ×0.6, paint ×0.7), projectM at Calm intensity.")
                .font(.callout)
                .foregroundStyle(.white.opacity(0.5))
                .fixedSize(horizontal: false, vertical: true)

            // One control, no mystery: Off = ALWAYS show the visualizer; a time = after
            // that long with no remote input, fade to the dim ambient album-art card.
            VStack(alignment: .leading, spacing: 10) {
                Text("Ambient screen")
                    .font(.title2.weight(.semibold))
                    .foregroundStyle(.white)
                Picker("Ambient screen", selection: ambientSelection) {
                    Text("Off").tag(0)
                    Text("5 min").tag(300)
                    Text("15 min").tag(900)
                    Text("30 min").tag(1800)
                }
                .pickerStyle(.segmented)
                .labelsHidden()
                Text("After this long with no remote input while music plays, the visuals dim to an album-art card (press any button to bring them back). Off keeps the visualizer on screen the whole time.")
                    .font(.callout)
                    .foregroundStyle(.white.opacity(0.5))
                    .fixedSize(horizontal: false, vertical: true)
            }
            .padding(.top, 8)
        }
        .cardBackground()
    }

    /// The single ambient control, bridged onto the two persisted values: tag 0 = Off
    /// (ambientEnabled false — fully disables engagement, keep-awake untouched); any other
    /// tag = enabled with that idle delay. Legacy delays (2/10 min from the old picker)
    /// display as the nearest current option and re-persist on the next change.
    private var ambientSelection: Binding<Int> {
        Binding(
            get: {
                guard ambientEnabled, ambientAfterSeconds > 0 else { return 0 }
                return [300, 900, 1800].contains(ambientAfterSeconds) ? ambientAfterSeconds : 300
            },
            set: { newValue in
                if newValue == 0 {
                    ambientEnabled = false
                } else {
                    ambientEnabled = true
                    ambientAfterSeconds = newValue
                }
            }
        )
    }

    // MARK: - Now-playing overlay toggle

    private var overlaySection: some View {
        VStack(alignment: .leading, spacing: 16) {
            sectionLabel("Now playing")
            Toggle("Show now-playing overlay", isOn: $showNowPlayingOverlay)
                .font(.title2.weight(.semibold))
                .foregroundStyle(.white)
            Text("A small album-art card over the visualizer while a track plays. Turn off for a pure clean visualizer.")
                .font(.callout)
                .foregroundStyle(.white.opacity(0.5))
                .fixedSize(horizontal: false, vertical: true)

            // Placement controls — only meaningful when the card is shown, so gate them on
            // the toggle (kept visible but disabled/dimmed so the layout doesn't jump).
            placementControls
                .disabled(!showNowPlayingOverlay)
                .opacity(showNowPlayingOverlay ? 1 : 0.35)
        }
        .cardBackground()
    }

    /// Corner picker + fine X/Y offset steppers for the mini card. All bound to the same
    /// @AppStorage keys ContentView reads, so adjustments apply live behind the sheet.
    private var placementControls: some View {
        VStack(alignment: .leading, spacing: 20) {
            Divider()
                .overlay(.white.opacity(0.12))
                .padding(.vertical, 4)

            // Corner: a segmented picker reads cleanly at 10ft and is D-pad reachable.
            VStack(alignment: .leading, spacing: 10) {
                Text("Corner")
                    .font(.title3.weight(.semibold))
                    .foregroundStyle(.white)
                Picker("Corner", selection: $miniCardCornerRaw) {
                    Text("Top Left").tag(ServerConfig.MiniCardCorner.topLeading.rawValue)
                    Text("Top Right").tag(ServerConfig.MiniCardCorner.topTrailing.rawValue)
                    Text("Bottom Left").tag(ServerConfig.MiniCardCorner.bottomLeading.rawValue)
                    Text("Bottom Right").tag(ServerConfig.MiniCardCorner.bottomTrailing.rawValue)
                }
                .pickerStyle(.segmented)
                .labelsHidden()
            }

            // Fine offset: no good tvOS slider, so ± stepper rows at 10pt increments. A
            // positive value nudges the card away from its corner toward screen center.
            offsetRow(label: "Nudge X", value: $miniCardOffsetX)
            offsetRow(label: "Nudge Y", value: $miniCardOffsetY)

            Button {
                miniCardOffsetX = 0
                miniCardOffsetY = 0
            } label: {
                Label("Reset nudge", systemImage: "arrow.counterclockwise")
                    .font(.callout.weight(.semibold))
            }
            .disabled(miniCardOffsetX == 0 && miniCardOffsetY == 0)
        }
    }

    /// One ± stepper row: label, then a [− value +] cluster. Clamped to the configured range;
    /// the − / + buttons disable at the ends so focus never lands on a dead control.
    private func offsetRow(label: String, value: Binding<Int>) -> some View {
        HStack(spacing: 24) {
            Text(label)
                .font(.title3.weight(.semibold))
                .foregroundStyle(.white)
                .frame(width: 180, alignment: .leading)

            Button {
                value.wrappedValue = ServerConfig.clampOffset(value.wrappedValue - offsetStep)
            } label: {
                Image(systemName: "minus")
                    .font(.title3.weight(.bold))
                    .frame(minWidth: 44)
            }
            .disabled(value.wrappedValue <= ServerConfig.miniCardOffsetRange.lowerBound)

            Text("\(value.wrappedValue) pt")
                .font(.title3.weight(.medium).monospacedDigit())
                .foregroundStyle(.white)
                .frame(width: 120)

            Button {
                value.wrappedValue = ServerConfig.clampOffset(value.wrappedValue + offsetStep)
            } label: {
                Image(systemName: "plus")
                    .font(.title3.weight(.bold))
                    .frame(minWidth: 44)
            }
            .disabled(value.wrappedValue >= ServerConfig.miniCardOffsetRange.upperBound)
        }
    }

    // MARK: - About / Open-Source Licenses

    private var aboutSection: some View {
        VStack(alignment: .leading, spacing: 16) {
            sectionLabel("About")
            Button {
                showLicenses = true
            } label: {
                Label("About & Open-Source Licenses", systemImage: "info.circle")
                    .font(.title3.weight(.semibold))
                    .padding(.horizontal, 12)
            }
            Text("Credits and license texts for the open-source software SpinViz is built on, including the projectM visualizer engine (LGPL-2.1).")
                .font(.callout)
                .foregroundStyle(.white.opacity(0.5))
                .fixedSize(horizontal: false, vertical: true)

            // Support (passion-project donation ask; tvOS has no usable browser,
            // so show the URL as text the user can visit on a phone/computer)
            Divider().background(.white.opacity(0.2))
            Text("Support SpinViz")
                .font(.title3.weight(.semibold))
            Text("SpinViz is a free, open-source passion project — no ads, no accounts, no data collection. If it brings joy to your living room, you can buy the developer a coffee:")
                .font(.callout)
                .foregroundStyle(.white.opacity(0.5))
                .fixedSize(horizontal: false, vertical: true)
            Text("buymeacoffee.com/ecohash_co")
                .font(.body.weight(.medium))
                .foregroundStyle(.white.opacity(0.8))
        }
        .cardBackground()
    }

    // MARK: - Actions

    private var buttons: some View {
        HStack(spacing: 32) {
            Button {
                // Save the player name alongside the address: the reconnect's hello
                // carries the new name (same client id → MA renames in place).
                ClientIdentity.customPlayerName =
                    playerName.trimmingCharacters(in: .whitespacesAndNewlines)
                Task { await model.updateServer(address) }
            } label: {
                Text("Save & Reconnect")
                    .font(.title3.weight(.semibold))
                    .padding(.horizontal, 12)
            }

            Button("Done") { dismiss() }
                .font(.title3)
        }
    }

    // MARK: - Helpers

    private func sectionLabel(_ text: String) -> some View {
        Text(text.uppercased())
            .font(.headline)
            .tracking(1.5)
            .foregroundStyle(.white.opacity(0.45))
    }

    private func row(_ label: String, _ value: String) -> some View {
        VStack(alignment: .leading, spacing: 4) {
            Text(label.uppercased())
                .font(.caption)
                .tracking(1.2)
                .foregroundStyle(.white.opacity(0.4))
            Text(value)
                .font(.title3.weight(.medium))
                .foregroundStyle(.white)
                .lineLimit(2)
                .truncationMode(.middle)
        }
    }

    private var statusColor: Color {
        switch model.status {
        case .idle: return .gray
        case .discovering, .connecting: return .yellow
        case .connected: return .green
        case .failed: return .red
        }
    }
}
// `cardBackground()` is defined once (internal) in SpeakersView.swift and shared here.
