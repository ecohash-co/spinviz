// ABOUTME: UserDefaults-backed store for the manually-configured Music Assistant
// ABOUTME: server address, plus the normalizer that turns a loose user string
// ABOUTME: ("host:8927", "ws://host:8927/sendspin", …) into a ws:// URL.
//
// This is the #1 public-readiness fix: the app used to hard-code one server URL
// as a buried constant. That literal now lives here only as the DEFAULT VALUE of
// an editable, persisted setting, so the existing setup keeps working out of the
// box while any user can point the app at their own Music Assistant server.

import Foundation

enum ServerConfig {
    /// UserDefaults key holding the raw (as-typed) server address string.
    /// Overridable at launch via `-spinviz.serverAddress <value>` (NSArgumentDomain),
    /// which is how the simulator verify pass injects test targets.
    static let defaultsKey = "spinviz.serverAddress"

    /// Out-of-the-box Music Assistant address. Empty by default: store installs
    /// discover via mDNS, and users can enter their own address in Settings.
    /// (The Simulator is unreliable for Bonjour — enter the address or launch
    /// with `-spinviz.serverAddress host:8927`.)
    static var defaultAddress: String {
        ""
    }

    /// Assumed when the user omits them.
    static let defaultScheme = "ws"
    static let defaultPort = 8927
    static let defaultPath = "/sendspin"

    /// The raw, as-typed address string. This is what the Settings editor shows and
    /// what we persist verbatim; the normalized URL is derived from it on demand.
    static var rawAddress: String {
        get { UserDefaults.standard.string(forKey: defaultsKey) ?? defaultAddress }
        set { UserDefaults.standard.set(newValue, forKey: defaultsKey) }
    }

    /// The configured server as a ws:// URL, or nil if the raw string can't be
    /// parsed into a host. A non-nil URL may still be unreachable — that's handled
    /// at connect time (fails gracefully into `.failed`).
    static var url: URL? { normalizedURL(from: rawAddress) }

    // MARK: - Static playout delay (I-6)

    /// UserDefaults key for the persisted static playout delay (ms).
    static let staticDelayMsKey = "spinviz.staticDelayMs"

    /// Static playout delay in ms (spec range 0–5000), advertised in the initial
    /// client/state and honored from an inbound `server/command set_static_delay`. Persisted
    /// across launches so a server-set delay survives a restart (I-6). Default 0.
    static var staticDelayMs: Int {
        get {
            let v = UserDefaults.standard.integer(forKey: staticDelayMsKey) // absent → 0
            return min(5000, max(0, v))
        }
        set { UserDefaults.standard.set(min(5000, max(0, newValue)), forKey: staticDelayMsKey) }
    }

    // MARK: - Now-playing overlay

    /// UserDefaults key for the "show mini now-playing card over the visualizer" toggle.
    static let showNowPlayingOverlayKey = "spinviz.showNowPlayingOverlay"

    /// Whether the compact mini now-playing card is shown over the live visualizer while
    /// the HUD is hidden. Default ON — the card is comforting during playback; turn it off
    /// for a pure clean visualizer. Persisted like `rawAddress`; absence means default true.
    static var showNowPlayingOverlay: Bool {
        get {
            let defaults = UserDefaults.standard
            // No stored value → default ON (object(forKey:) is nil before first write).
            if defaults.object(forKey: showNowPlayingOverlayKey) == nil { return true }
            return defaults.bool(forKey: showNowPlayingOverlayKey)
        }
        set { UserDefaults.standard.set(newValue, forKey: showNowPlayingOverlayKey) }
    }

    // MARK: - Mini now-playing card placement

    /// Which screen corner the mini now-playing card anchors to. Raw-value persisted so it
    /// bridges cleanly through `@AppStorage` (String) — see SettingsView's corner picker.
    enum MiniCardCorner: String, CaseIterable, Identifiable {
        case topLeading
        case topTrailing
        case bottomLeading
        case bottomTrailing

        var id: String { rawValue }
    }

    /// UserDefaults key for the mini-card corner (stores `MiniCardCorner.rawValue`).
    static let miniCardCornerKey = "spinviz.miniCardCorner"

    /// The corner the mini card anchors to. Default `.bottomTrailing` (bottom-right) — the
    /// preferred resting spot, out of the way of the HUD's top-leading content. Persisted as
    /// a raw string; an absent/garbage value falls back to the default.
    static var miniCardCorner: MiniCardCorner {
        get {
            guard let raw = UserDefaults.standard.string(forKey: miniCardCornerKey),
                  let corner = MiniCardCorner(rawValue: raw) else { return .bottomTrailing }
            return corner
        }
        set { UserDefaults.standard.set(newValue.rawValue, forKey: miniCardCornerKey) }
    }

    /// Sane clamp for the fine-offset nudges, in points. Keeps the card from being pushed
    /// off-screen or clear across into another corner.
    static let miniCardOffsetRange: ClosedRange<Int> = -120...120

    /// UserDefaults keys for the fine horizontal/vertical offset nudges (points).
    static let miniCardOffsetXKey = "spinviz.miniCardOffsetX"
    static let miniCardOffsetYKey = "spinviz.miniCardOffsetY"

    /// Fine horizontal nudge from the anchored corner, in points, default 0. Positive moves
    /// the card AWAY from its anchored horizontal edge toward screen center (see ContentView
    /// for the per-corner sign convention). Clamped to `miniCardOffsetRange`.
    static var miniCardOffsetX: Int {
        get { clampOffset(UserDefaults.standard.integer(forKey: miniCardOffsetXKey)) }
        set { UserDefaults.standard.set(clampOffset(newValue), forKey: miniCardOffsetXKey) }
    }

    /// Fine vertical nudge from the anchored corner, in points, default 0. Positive moves the
    /// card AWAY from its anchored vertical edge toward screen center. Clamped.
    static var miniCardOffsetY: Int {
        get { clampOffset(UserDefaults.standard.integer(forKey: miniCardOffsetYKey)) }
        set { UserDefaults.standard.set(clampOffset(newValue), forKey: miniCardOffsetYKey) }
    }

    /// Clamp a raw offset into the allowed range.
    static func clampOffset(_ value: Int) -> Int {
        min(miniCardOffsetRange.upperBound, max(miniCardOffsetRange.lowerBound, value))
    }

    // MARK: - Cinematic Ambient (GLSL engine vs Classic MilkDrop)

    /// UserDefaults key for Ambient-vibe visuals: cinematic GLSL (true) vs projectM milks (false).
    static let cinematicAmbientKey = "spinviz.cinematicAmbient"

    /// Whether the Ambient vibe uses the six Fable GLSL scenes. Absent → true (first-run cinematic).
    static var cinematicAmbient: Bool {
        get { cinematicAmbientValue(in: .standard) }
        set { UserDefaults.standard.set(newValue, forKey: cinematicAmbientKey) }
    }

    /// Pure read so tests can use a suite without touching `.standard`.
    static func cinematicAmbientValue(in defaults: UserDefaults) -> Bool {
        if defaults.object(forKey: cinematicAmbientKey) == nil { return true }
        return defaults.bool(forKey: cinematicAmbientKey)
    }

    // MARK: - Comfort controls (Reduce flashes / Reduce motion)

    /// UserDefaults keys for the two comfort toggles. Both absent/false → OFF
    /// (today's look unchanged). tvOS system Reduce Motion is not auto-mirrored;
    /// the user opts in explicitly (Android-parity explicit toggle).
    static let reduceFlashesKey = "spinviz.reduceFlashes"
    static let reduceMotionKey = "spinviz.reduceMotion"

    // MARK: - Fluid engine tuning axes (Aurora Drift, design doc §5.2)

    /// UserDefaults keys for the fluid engine's two user axes: animation speed
    /// (scales the sim step + walker travel) and visual intensity (scales splat
    /// dye + bloom). 1.0 = the rig-tuned defaults; absent → 1.0.
    static let fluidAnimationSpeedKey = "spinviz.fluidAnimationSpeed"
    static let fluidIntensityKey = "spinviz.fluidIntensity"
    static let fluidSpeedRange = 0.4...2.0
    static let fluidIntensityRange = 0.4...1.6

    static var fluidAnimationSpeed: Double {
        get { clampedFluidAxis(forKey: fluidAnimationSpeedKey, range: fluidSpeedRange) }
        set { UserDefaults.standard.set(clamp(newValue, to: fluidSpeedRange), forKey: fluidAnimationSpeedKey) }
    }

    static var fluidIntensity: Double {
        get { clampedFluidAxis(forKey: fluidIntensityKey, range: fluidIntensityRange) }
        set { UserDefaults.standard.set(clamp(newValue, to: fluidIntensityRange), forKey: fluidIntensityKey) }
    }

    private static func clampedFluidAxis(forKey key: String, range: ClosedRange<Double>) -> Double {
        let d = UserDefaults.standard
        if d.object(forKey: key) == nil { return 1.0 }
        return clamp(d.double(forKey: key), to: range)
    }

    private static func clamp(_ v: Double, to range: ClosedRange<Double>) -> Double {
        min(range.upperBound, max(range.lowerBound, v))
    }

    // MARK: - Display mode (main screen: projectM vs rustFrame photos)

    /// UserDefaults key for the main-screen display mode (`visualizer` | `photos`).
    static let displayModeKey = "spinviz.displayMode"
    /// UserDefaults key for the rustFrame base URL (Art & Photos mode).
    static let rustFrameBaseURLKey = "spinviz.rustFrameBaseURL"
    /// UserDefaults key for the selected rustFrame channel id.
    static let rustFrameChannelIDKey = "spinviz.rustFrameChannelID"

    /// Main screen content. Default `.visualizer` (projectM). Photos is opt-in.
    static var displayMode: DisplayMode {
        get { DisplayMode.fromStored(UserDefaults.standard.string(forKey: displayModeKey)) }
        set { UserDefaults.standard.set(newValue.rawValue, forKey: displayModeKey) }
    }

    /// rustFrame host for Art & Photos. Empty until the user sets one — never a
    /// baked-in homelab URL.
    static var rustFrameBaseURL: String {
        get {
            let raw = UserDefaults.standard.string(forKey: rustFrameBaseURLKey) ?? ""
            return RustFrameClient.normalizeBase(raw)
        }
        set { UserDefaults.standard.set(RustFrameClient.normalizeBase(newValue), forKey: rustFrameBaseURLKey) }
    }

    /// Channel id from `/frame/channels` (default `all`).
    static var rustFrameChannelID: String {
        get {
            let raw = UserDefaults.standard.string(forKey: rustFrameChannelIDKey)?
                .trimmingCharacters(in: .whitespacesAndNewlines) ?? ""
            return raw.isEmpty ? RustFrameClient.defaultChannelID : raw
        }
        set {
            let v = newValue.trimmingCharacters(in: .whitespacesAndNewlines)
            UserDefaults.standard.set(v.isEmpty ? RustFrameClient.defaultChannelID : v, forKey: rustFrameChannelIDKey)
        }
    }

    // MARK: - Ambient / idle mode (Wave 3, tvos-screensaver-nowplaying-research §3)

    /// UserDefaults key for the "keep the visualizer on while playing" toggle. When ON,
    /// the system screensaver is suppressed (idle timer disabled) while connected + playing.
    static let keepAwakeWhilePlayingKey = "spinviz.keepAwakeWhilePlaying"
    /// UserDefaults key for the "fade to an ambient now-playing card after idle" toggle.
    static let ambientEnabledKey = "spinviz.ambientEnabled"
    /// UserDefaults key for the ambient idle delay, in SECONDS (0 = never).
    static let ambientAfterSecondsKey = "spinviz.ambientAfterSeconds"

    /// Suppress the system screensaver while connected + playing (default ON). Standalone
    /// value even without the ambient card — keeps the visualizer alive during a session.
    static var keepAwakeWhilePlaying: Bool {
        get {
            let d = UserDefaults.standard
            if d.object(forKey: keepAwakeWhilePlayingKey) == nil { return true }
            return d.bool(forKey: keepAwakeWhilePlayingKey)
        }
        set { UserDefaults.standard.set(newValue, forKey: keepAwakeWhilePlayingKey) }
    }

    /// Fade to the dim ambient now-playing card after `ambientAfterSeconds` of no remote
    /// interaction while playing. DEFAULT OFF (user decision 2026-07-18): SpinViz's
    /// identity is the projectM visuals — the moving visualizer is also the burn-in-safe
    /// screen. Ambient is opt-in via Settings → Ambient screen.
    static var ambientEnabled: Bool {
        get {
            let d = UserDefaults.standard
            if d.object(forKey: ambientEnabledKey) == nil { return false }
            return d.bool(forKey: ambientEnabledKey)
        }
        set { UserDefaults.standard.set(newValue, forKey: ambientEnabledKey) }
    }

    /// Idle seconds before the ambient card engages. Default 300 (5 min); 0 means never.
    /// Clamped to a sane range so a bad value can't wedge the state machine.
    static var ambientAfterSeconds: Int {
        get {
            let d = UserDefaults.standard
            if d.object(forKey: ambientAfterSecondsKey) == nil { return 300 }
            let v = d.integer(forKey: ambientAfterSecondsKey)
            return v == 0 ? 0 : min(3600, max(30, v))
        }
        set { UserDefaults.standard.set(newValue, forKey: ambientAfterSecondsKey) }
    }

    // MARK: - Transitions (Issue 5)

    static let transitionDurationKey = "spinviz.transitionDuration"

    enum TransitionDuration: String, CaseIterable, Identifiable {
        case off, short, medium, long
        var id: String { rawValue }
        var label: String {
            switch self {
            case .off: return "Off (hard cut)"
            case .short: return "Short"
            case .medium: return "Medium"
            case .long: return "Long"
            }
        }
        /// Soft-cut seconds for projectM / photo crossfade.
        var seconds: Double {
            switch self {
            case .off: return 0
            case .short: return 0.35
            case .medium: return 0.65
            case .long: return 1.0
            }
        }
        var hardCut: Bool { self == .off }
        static func fromStored(_ raw: String?) -> TransitionDuration {
            TransitionDuration(rawValue: raw ?? "") ?? .medium
        }
    }

    static var transitionDuration: TransitionDuration {
        get { TransitionDuration.fromStored(UserDefaults.standard.string(forKey: transitionDurationKey)) }
        set { UserDefaults.standard.set(newValue.rawValue, forKey: transitionDurationKey) }
    }

    // MARK: - Navigation hint

    static let navHintDismissedKey = "spinviz.navHintDismissed"
    /// First-run "Select play/pause · Hold Select for menu" dismissed after first menu open.
    static var navHintDismissed: Bool {
        get { UserDefaults.standard.bool(forKey: navHintDismissedKey) }
        set { UserDefaults.standard.set(newValue, forKey: navHintDismissedKey) }
    }

    // MARK: - Preset pack (starter vs full library)

    static let presetPackKey = "spinviz.presetPack"
    /// Starter (~200 curated) is default for disk-friendly installs; full is opt-in.
    enum PresetPack: String, CaseIterable, Identifiable {
        case starter
        case full
        var id: String { rawValue }
        var label: String {
            switch self {
            case .starter: return "Starter pack"
            case .full: return "Full library"
            }
        }
        static func fromStored(_ raw: String?) -> PresetPack {
            PresetPack(rawValue: raw ?? "") ?? .starter
        }
    }

    static var preferredPresetPack: PresetPack {
        get { PresetPack.fromStored(UserDefaults.standard.string(forKey: presetPackKey)) }
        set { UserDefaults.standard.set(newValue.rawValue, forKey: presetPackKey) }
    }

    // MARK: - Vibe browser (visualizer preset browsing)

    /// UserDefaults key for the selected vibe (category folder name, or "favorites").
    static let vibeIDKey = "spinviz.vibeId"
    /// UserDefaults key for the shuffle mode raw value ("off" / "vibe" / "all").
    static let vibeShuffleModeKey = "spinviz.vibeShuffleMode"
    /// UserDefaults key for the shuffle duration in seconds.
    static let vibeShuffleDurationKey = "spinviz.vibeShuffleDuration"

    /// The browsed/playing vibe. Default "signature" — the gen-5 hero rotation, the
    /// first-run showcase set. Sanitized against the live library in VibeState
    /// (a stale id falls back there, not here).
    static var vibeID: String {
        get { UserDefaults.standard.string(forKey: vibeIDKey) ?? "signature" }
        set { UserDefaults.standard.set(newValue, forKey: vibeIDKey) }
    }

    /// Raw shuffle mode. Default "vibe" (auto-advance within the current vibe) so the
    /// out-of-the-box experience keeps the pre-browser behavior of ever-changing visuals;
    /// Android defaults to "off" but its TVs are set up interactively. VibeState owns the
    /// enum; unknown raw values fall back there.
    static var vibeShuffleModeRaw: String {
        get { UserDefaults.standard.string(forKey: vibeShuffleModeKey) ?? "vibe" }
        set { UserDefaults.standard.set(newValue, forKey: vibeShuffleModeKey) }
    }

    /// Seconds between automatic preset switches while shuffling. Default 45 — the
    /// signature rotation is contrast-sequenced for a 45 s dwell. Clamped to a sane
    /// range so a bad value can't freeze or thrash the visualizer.
    static var vibeShuffleDuration: Int {
        get {
            let d = UserDefaults.standard
            if d.object(forKey: vibeShuffleDurationKey) == nil { return 45 }
            return min(600, max(10, d.integer(forKey: vibeShuffleDurationKey)))
        }
        set { UserDefaults.standard.set(min(600, max(10, newValue)), forKey: vibeShuffleDurationKey) }
    }

    // MARK: - Home Assistant (group/queue side-channel, Wave 3)
    //
    // Group membership + queue are NOT expressible in Sendspin v1, so SpinViz reaches
    // them through Home Assistant's REST API (media_player.join/unjoin/volume_set +
    // music_assistant.get_queue). This is a SEPARATE, OPTIONAL side-channel: core
    // Sendspin playback works with none of these set. All three persist in UserDefaults.

    /// UserDefaults key for the HA base URL (as-typed).
    static let haBaseURLKey = "spinviz.haBaseURL"
    /// UserDefaults key for the HA long-lived access token.
    static let haTokenKey = "spinviz.haToken"
    /// UserDefaults key for the "use Home Assistant for speaker groups/queue" toggle.
    static let haEnabledKey = "spinviz.haEnabled"

    /// Default HA port when the user gives only a host.
    static let haDefaultPort = 8123

    /// The raw, as-typed HA base URL string (e.g. "homeassistant.local", "192.168.1.7:8123",
    /// "http://ha.lan:8123"). Empty by default — HA is opt-in. Persisted verbatim.
    static var haRawBaseURL: String {
        get { UserDefaults.standard.string(forKey: haBaseURLKey) ?? "" }
        set { UserDefaults.standard.set(newValue, forKey: haBaseURLKey) }
    }

    /// The HA long-lived access token. Empty by default. Persisted verbatim.
    static var haToken: String {
        get { UserDefaults.standard.string(forKey: haTokenKey) ?? "" }
        set { UserDefaults.standard.set(newValue, forKey: haTokenKey) }
    }

    /// Whether the HA-mediated speaker-group / queue features are enabled. Default OFF, and
    /// additionally only *usable* when a base URL + token are present (see `haConfigured`).
    static var haEnabled: Bool {
        get { UserDefaults.standard.bool(forKey: haEnabledKey) } // absent → false
        set { UserDefaults.standard.set(newValue, forKey: haEnabledKey) }
    }

    /// True when HA is both enabled AND fully configured (non-empty URL + token that parses).
    /// The Speakers/Queue panels gate on this; core playback never does.
    static var haConfigured: Bool {
        haEnabled && haNormalizedBaseURL != nil && !haToken.trimmingCharacters(in: .whitespaces).isEmpty
    }

    /// The configured HA base as an `http(s)://host:port` URL, or nil if unparseable.
    static var haNormalizedBaseURL: URL? { normalizedHAURL(from: haRawBaseURL) }

    /// Turn a loose HA address into a canonical `http://host:port` base URL (no path).
    ///   "192.168.1.7"            -> http://192.168.1.7:8123
    ///   "192.168.1.7:8123"       -> http://192.168.1.7:8123
    ///   "https://ha.example.com" -> https://ha.example.com   (explicit scheme kept, no forced port)
    /// Returns nil for empty / unparseable input.
    static func normalizedHAURL(from input: String) -> URL? {
        var s = input.trimmingCharacters(in: .whitespacesAndNewlines)
        guard !s.isEmpty else { return nil }
        let hadScheme = s.contains("://")
        if !hadScheme { s = "http://\(s)" }
        guard var comps = URLComponents(string: s) else { return nil }
        if comps.scheme?.isEmpty ?? true { comps.scheme = "http" }
        guard let host = comps.host, !host.isEmpty else { return nil }
        _ = host
        // Only default the port when the user didn't type a scheme (bare host[:port]).
        // An explicit http(s):// URL keeps whatever port it has (or none → default 80/443).
        if comps.port == nil, !hadScheme { comps.port = haDefaultPort }
        comps.path = ""
        comps.query = nil
        comps.fragment = nil
        return comps.url
    }

    /// Turn a loose user string into a canonical `ws://host:port/path` URL.
    ///
    /// Accepts, and fills in the missing pieces of:
    ///   "192.168.1.10"                 -> ws://192.168.1.10:8927/sendspin
    ///   "192.168.1.10:8927"            -> ws://192.168.1.10:8927/sendspin
    ///   "ws://host:9000/sendspin"      -> unchanged
    ///   "wss://host/sendspin"          -> wss://host:8927/sendspin
    /// Returns nil for empty / unparseable input (e.g. embedded spaces, no host).
    static func normalizedURL(from input: String) -> URL? {
        var s = input.trimmingCharacters(in: .whitespacesAndNewlines)
        guard !s.isEmpty else { return nil }

        // Respect an explicit ws://‌/wss:// scheme; otherwise assume plain ws://.
        if !s.contains("://") { s = "\(defaultScheme)://\(s)" }

        guard var comps = URLComponents(string: s) else { return nil }
        if comps.scheme?.isEmpty ?? true { comps.scheme = defaultScheme }
        guard let host = comps.host, !host.isEmpty else { return nil }
        _ = host
        if comps.port == nil { comps.port = defaultPort }
        if comps.path.isEmpty || comps.path == "/" { comps.path = defaultPath }
        return comps.url
    }
}
