// ABOUTME: Observable view-model bridging SendspinKit's SendspinClient to SwiftUI.
// ABOUTME: Runs discovery, connects (mDNS first, else the user-configured server),
// ABOUTME: and folds the async ClientEvent stream into plain UI state.

import Foundation
import Observation
import SendspinKit
#if canImport(UIKit)
import UIKit
#endif

@MainActor
@Observable
final class ConnectionModel {
    // MARK: - Configurable connection target

    /// The server to connect to when mDNS discovery finds nothing: the user-editable
    /// setting in `ServerConfig`. Nil when no address is configured (store default)
    /// — connect then stays on the connect/demo screen instead of dialing a
    /// baked-in homelab IP.
    var configuredURL: URL? { ServerConfig.url }

    /// The raw, as-typed configured address (what the Settings editor shows).
    var configuredAddress: String { ServerConfig.rawAddress }

    /// Stable client id — the `client_id` of this TV's durable Sendspin device identity.
    /// Upstream derives it from the Keychain-persisted device snapshot, so it survives an
    /// app reinstall. "—" until the first connection has resolved the identity.
    nonisolated static func stableClientId() -> String { ClientIdentity.clientIdLabel() }

    // MARK: - High-level status

    enum Status: Equatable {
        case idle
        case discovering
        case connecting
        case connected
        case failed(String)

        var label: String {
            switch self {
            case .idle: return "Idle"
            case .discovering: return "Discovering"
            case .connecting: return "Connecting"
            case .connected: return "Connected"
            case .failed: return "Failed"
            }
        }

        var isFailed: Bool { if case .failed = self { return true } else { return false } }
    }

    var status: Status = .idle
    var statusDetail: String = "Starting up…"

    // MARK: - Connection facts

    var discoveredCount: Int = 0
    var targetURL: URL?
    var serverName: String?
    var serverId: String?

    // MARK: - Now playing

    var title: String?
    var artist: String?
    var album: String?
    var artworkURL: String?
    var streamFormat: String?
    var hasMetadata: Bool { title != nil || artist != nil || album != nil }

    /// Decoded cover art from the binary `artwork@v1` channel (channel 0 = album).
    /// This is the REAL source of album art — MA sends no `artwork_url`, only text
    /// metadata + these JPEG frames. Nil until a frame arrives; cleared on track
    /// change / stop so a stale cover never lingers over the next song.
    #if canImport(UIKit)
    var artworkImage: UIImage?
    #endif

    /// Track progress within the current track, in milliseconds, from the latest
    /// `server/state` metadata (`progress.track_progress`). Nil until reported.
    var trackProgressMs: Int?
    /// Track duration in milliseconds (`progress.track_duration`); 0/nil = live/radio.
    var trackDurationMs: Int?
    /// Server clock time (µs) the latest progress was anchored to, so the UI/now-playing
    /// coordinator can extrapolate elapsed time locally between server updates.
    var progressTimestampUs: Int64?
    /// Local wall-clock instant the latest `trackProgressMs` was received. MA only pushes
    /// progress on a state change, so the now-playing card ticks forward from this local
    /// anchor (server µs would need clock-skew correction; the local anchor is exact for
    /// "how long since we heard this"). Reset alongside `trackProgressMs`.
    var progressAnchor: Date?

    // MARK: - Diagnostics

    /// The most recent protocol event seen, for the on-screen event log.
    var lastEvent: String = "—"
    /// Most recent measured sync error in µs, from the audio engine. Exposed so
    /// a diagnostics surface can show drift without parsing the log.
    var lastSyncErrorUs: Int64 = 0
    var eventCount: Int = 0

    // MARK: - Internals

    private var client: SendspinClient?
    private var eventTask: Task<Void, Never>?
    private var artworkTask: Task<Void, Never>?
    private var visualizerTask: Task<Void, Never>?
    private var telemetryTask: Task<Void, Never>?
    private var visualizerSubscription: VisualizerFrameSubscription?
    private var audioStatsTask: Task<Void, Never>?
    private var connectionWatchTask: Task<Void, Never>?
    /// Mirrors the final PCM buffers handed to AudioQueue into `RealPCMBus` and the
    /// frames/RMS counters (upstream exposes no decoded-PCM async stream).
    private let audioTap = AudioTap()

    /// Backoff for *automatic* reconnects after failed connect cycles (foreground
    /// flaps must not churn discovery every ~16 s forever). Success and manual
    /// retry reset it; see ReconnectBackoff.
    private var reconnectBackoff = ReconnectBackoff()
    /// Foreground automatic-reconnect timer while status is .failed. Cancelled on
    /// success, teardown, background, or explicit Retry/Save.
    private var autoReconnectTask: Task<Void, Never>?
    /// Whether the scene is currently foreground/active. Scheduling is gated on this.
    private var sceneIsActive = true

    // MARK: - Diagnostics: frame counting + stall watchdog (P0.2)

    /// Monotonic count of decoded audio frames since connect. Feeds both the
    /// frames/s Loki line and the stall watchdog's "did any audio arrive?" check.
    private var totalAudioFrames = 0
    /// Watchdog: armed on `streamStarted`; if no frames arrive within 5 s it emits a
    /// loud Loki line with recent command history and triggers auto-recovery (retry).
    private var stallWatchdogTask: Task<Void, Never>?
    /// Recent controller sends (ring buffer) for the watchdog's post-mortem line.
    private var commandHistory: [String] = []

    /// Most recent 1-second RMS of the real decoded audio (0 when idle/silent),
    /// surfaced for diagnostics.
    var pcmRMS: Float = 0
    /// True while real decoded audio is flowing (as opposed to the synthetic fallback).
    var audioIsLive: Bool = false

    // MARK: - Playback control (controller@v1 role)

    /// A truthful, three-signal view of what MA is doing with playback.
    ///
    /// The Sendspin spec's `group/update.playback_state` vocabulary is ONLY
    /// `playing | stopped` — **pause is `playing` + `progress.playback_speed == 0`**,
    /// not a distinct state. Deriving play/pause from `group/update` alone (the old
    /// `isPlaying`) made the app send `pause` while paused and `play` to an
    /// already-playing queue; the latter is the sole client-side trigger for MA's
    /// unrecoverable server-side audio stall (docs/tvos-playback-control-plan.md §1.1).
    /// So we mirror Android / upstream SendspinKit's `PlaybackStatus` derivation.
    enum PlaybackStatus: Equatable {
        case playing, paused, stopped, unknown

        var label: String {
            switch self {
            case .playing: return "playing"
            case .paused: return "paused"
            case .stopped: return "stopped"
            case .unknown: return "unknown"
            }
        }
    }

    /// Latest server playback state ("playing" / "stopped") from `group/update`. Nil
    /// until the server reports it. Spec vocab is `playing | stopped` only — pause is
    /// carried by `playbackSpeed`, below.
    var playbackState: String?
    /// Playback speed × 1000 from `server/state` `progress.playback_speed`
    /// (1000 = normal, 0 = paused). Nil until reported. This is the field Android reads
    /// for its play/pause truth, and the field the old tvOS model ignored entirely.
    var playbackSpeed: Int?
    /// True while the player-role stream is active (between `stream/start` and
    /// `stream/end`). One of the three PlaybackStatus inputs.
    var streamActive: Bool = false
    /// Media commands the server advertises it supports; empty until a controller state
    /// arrives. Used to hide play/pause when the server doesn't offer it.
    var supportedCommands: Set<ControllerCommandType> = []

    /// Authoritative shuffle state from the latest controller state (`ControllerState.shuffle`).
    /// Mirrored so the toggle sends the *opposite* command and the UI badge reflects truth.
    var shuffleEnabled: Bool = false
    /// Authoritative repeat mode from the latest controller state (`ControllerState.repeat`).
    /// SendspinKit's `RepeatMode` (off/one/all); the UI reads the derived helpers below so
    /// it never needs to name the type.
    private(set) var repeatMode: RepeatMode = .off

    /// True when repeat is anything other than off (drives the badge/active tint).
    var repeatIsActive: Bool { repeatMode != .off }
    /// SF Symbol for the current repeat mode: `repeat.1` for repeat-one, `repeat` otherwise.
    var repeatSystemImage: String { repeatMode == .one ? "repeat.1" : "repeat" }
    /// Human label for the current repeat mode, so views don't need to name `RepeatMode`.
    var repeatLabel: String { repeatMode == .one ? "Repeat One" : "Repeat" }

    /// Whether the server advertises shuffle control. MA 6.0.5 advertises
    /// `shuffle`/`unshuffle` (verified live); gate the control strictly on their presence.
    var canShuffle: Bool { supportedCommands.contains(.shuffle) || supportedCommands.contains(.unshuffle) }
    /// Whether the server advertises repeat control (any of the three repeat commands).
    /// MA 6.0.5 advertises `repeat_off`/`repeat_one`/`repeat_all` (verified live).
    var canRepeat: Bool {
        supportedCommands.contains(.repeatOff)
            || supportedCommands.contains(.repeatOne)
            || supportedCommands.contains(.repeatAll)
    }
    /// Whether the server advertises `seek`. MA 6.0.5 does NOT (a stray seek disconnects),
    /// so this is false there and the seek affordance stays hidden. Lights up on a
    /// seek-capable server (aiosendspin ≥ 6.1); the send is additionally gated at the socket.
    var canSeek: Bool { supportedCommands.contains(.seek) }

    /// The validated `visualizer@v1_support` object this client advertises. Single source of
    /// truth: fed to `SendspinClient` for the hello AND used (its `spectrum`) to map decoded
    /// spectrum bins back to centre frequencies. NEVER an empty `{}` — the fully-populated
    /// object (buffer_capacity, rate_max, non-empty types, spectrum) is what aiosendspin 6.x
    /// requires; an empty one hard-rejects the whole hello (the original MA outage). Upstream
    /// `VisualizerConfiguration` throws on an incomplete object, so that shape cannot be built.
    /// rate_max is 30 (not 60), byte-parity with android-tv (Wave 5): aiosendspin paces
    /// visualizer frames against its audio write-ahead in a 4096-slot per-role queue;
    /// 5 types × 60 Hz = 300/s overflows it once the audio lead exceeds ~13.6 s — exactly
    /// the lead a 2 MB player buffer_capacity reaches on well-compressed FLAC — and the
    /// server then kicks the client every ~90 s ("Role queue full for visualizer, client
    /// too slow"). 30 Hz was validated live against MA 2.9.9 from android-tv.
    /// player@v1 `buffer_capacity` advertised in client/hello (Sync v6 "Buffer depth"
    /// amendment): a FIXED 4 MB (~10 s of worst-case FLAC 96k), independent of the DAC
    /// depth. aiosendspin 9.1.1 treats it as a per-client send-ahead byte cap (MA
    /// produces up to 30 s ahead); it does NOT move the group start — that is
    /// min_buffer_ms / required_lead_time_ms, left unchanged. SendspinKit's software
    /// queue holds it: the scheduler queue is chunk-count capped at
    /// `AudioScheduler.maxQueueSize(forBufferCapacity:)` (4 MB / 64 B = 62 500 chunks)
    /// and the player FIFO at 180 s of decoded PCM (bytes) — both ≫ 12 s decoded.
    /// Under Sync v6 no timing decision reads queue depth, so the deeper queue is
    /// jitter reserve only.
    static let advertisedPlayerBufferCapacity = 4_000_000

    /// Spectrum binning we ask for, and the fallback mapping when the server's
    /// `stream/start.visualizer` omits its own spectrum object.
    static let advertisedSpectrum = SpectrumConfiguration(
        nDispBins: 48, scale: .log, fMin: 40, fMax: 16_000
    )

    /// Fully-populated visualizer@v1 support object (I-3): non-empty types + a spectrum.
    /// Upstream's throwing initializer rejects the incomplete `{}` shape that broke the MA hello.
    static let advertisedVisualizer: VisualizerConfiguration = {
        do {
            return try VisualizerConfiguration(
                types: [.loudness, .spectrum, .beat, .peak, .fPeak],
                rateMax: 30,
                spectrum: advertisedSpectrum,
                bufferCapacity: 1_000_000
            )
        } catch {
            preconditionFailure("invalid advertised visualizer configuration: \(error)")
        }
    }()

    /// Negotiated spectrum binning (scale + range), needed to map decoded bins to centre
    /// frequencies for the projectM resynthesis. Seeded from what we advertise; overwritten
    /// if the server's `stream/start.visualizer` reports its own spectrum config.
    private var negotiatedSpectrum: SpectrumConfiguration = ConnectionModel.advertisedSpectrum

    /// Local PCM duck (Issue 7). `1` = unducked. Multiplies last-known player
    /// volume so a server volume change during the overlay cannot clobber the duck.
    private var localDuckFactor: Float = 1
    /// Last unducked player volume (0…1) from a server `volume` command. Default full.
    private var playerVolumeLinear: Float = 1
    /// Last value we applied via `setVolume` — used to ignore client/state echoes.
    private var lastAppliedEffective: Float = 1
    /// Serializes duck/unduck so a late `setVolume(0.25)` cannot overtake restore.
    private let duckSerial = LocalAudioDuckSerial()

    /// Temporary local PCM duck (0.0–1.0). This TV only — does not change Music
    /// Assistant group volume. Call with `1` to restore.
    ///
    /// TODO(SendspinKit): `client.setVolume` echoes player volume to the server via
    /// `sendClientState()` (SendspinKit `SendspinClient.setVolume` → `sendClientState`).
    /// Android applies a render-only gain with `setLocalDuckFactor` and never
    /// echoes. The correct fix is a SendspinKit API that sets AudioPlayer
    /// effectiveVolume without `sendClientState`. See
    /// `docs/ISSUE-7-DOORBELL-OVERLAY.md` § "tvOS local-duck follow-up (SendspinKit API)".
    /// Until that lands, apply is idempotent (skip unchanged) and restore uses
    /// exactly `playerVolumeLinear`.
    func setLocalDuckFactor(_ factor: Float) {
        localDuckFactor = min(1, max(0, factor))
        enqueueLocalDuckApply()
    }

    func clearLocalDuck() { setLocalDuckFactor(1) }

    private func enqueueLocalDuckApply() {
        Task { [weak self] in
            guard let self else { return }
            // Read the *latest* factor at hop time so a restore that landed
            // after this Task was enqueued cannot be overwritten by a stale capture.
            let factor = self.localDuckFactor
            let server = self.playerVolumeLinear
            await self.duckSerial.request(factor: factor, serverVolume: server) { [weak self] volume in
                await self?.pushClientVolume(volume)
            }
        }
    }

    /// Idempotent hop onto SendspinKit. Skipped by `LocalAudioDuckSerial` when
    /// the effective value is unchanged. Restore path applies `playerVolumeLinear`
    /// exactly (factor ≥ 0.999).
    private func pushClientVolume(_ volume: Float) async {
        guard let client else { return }
        lastAppliedEffective = volume
        // Upstream's player volume is an integer 0–100 (SendspinKit applies the perceptual
        // gain internally), so the 0…1 linear duck value rounds onto that scale.
        let level = Int((min(1, max(0, volume)) * 100).rounded())
        do {
            try await client.setVolume(level)
        } catch {
            RemoteLog.shared.log(
                "setVolume(\(level)) failed: \(error.localizedDescription)",
                level: "warn", category: "controller"
            )
        }
    }

    /// Group (whole-speaker-group) volume, 0–100, mirrored from the latest controller
    /// state (`ControllerState.volume`). This is MA's *group* volume via the controller
    /// role — the same knob Android's `VolumeProviderCompat` drives — not a per-client
    /// level. Optimistically bumped by `adjustGroupVolume` and reconciled on the next
    /// controller-state event.
    var groupVolume: Int = 0
    /// Whether the group is muted (`ControllerState.muted`). Mirrored for parity; not yet
    /// surfaced with a dedicated control (P3), but published so the UI can dim the volume
    /// readout when muted.
    var groupMuted: Bool = false

    /// Optimistic transport command in flight — the anti-wedge debounce. After we send
    /// `play`/`pause` we record it here and reflect it in `playbackStatus`; further
    /// toggles are ignored until the next real state event reconciles it (or 2 s
    /// elapses). This is what stops a double-press from emitting a redundant command.
    var pendingTransportCommand: ControllerCommandType?
    private var pendingClearTask: Task<Void, Never>?

    /// The RAW derived status from the three server signals (no optimistic overlay).
    /// Rule (mirrors upstream `PlaybackStatus(group:metadata:isPlayerStreamActive:)`):
    /// stopped if the group says stopped; else paused if `playback_speed == 0`;
    /// else playing if the group says playing or the player stream is active; else
    /// unknown (we genuinely don't know yet — do NOT send a command on unknown).
    var rawPlaybackStatus: PlaybackStatus {
        if playbackState == "stopped" { return .stopped }
        if let speed = playbackSpeed, speed == 0 { return .paused }
        if playbackState == "playing" { return .playing }
        if streamActive { return .playing }
        if playbackSpeed != nil { return .playing } // speed present & non-zero
        return .unknown
    }

    /// The status the UI should show and the toggle should act on: the optimistic
    /// pending target while a command is in flight, otherwise the raw derived status.
    var playbackStatus: PlaybackStatus {
        if let pending = pendingTransportCommand {
            switch pending {
            case .play: return .playing
            case .pause: return .paused
            default: break
            }
        }
        return rawPlaybackStatus
    }

    /// Back-compat convenience for existing UI call sites. Now derived from the proper
    /// status rather than `group/update` + `audioIsLive`.
    var isPlaying: Bool { playbackStatus == .playing }

    /// True while a transport command is optimistically pending (debounce active).
    var isTransportPending: Bool { pendingTransportCommand != nil }

    var canPlayPause: Bool {
        // Only offer MA play/pause while actually connected. Disconnected Select
        // used to flash "▶ Play" and no-op (empty supportedCommands is "optimistic").
        guard status == .connected else { return false }
        return supportedCommands.isEmpty
            || supportedCommands.contains(.play)
            || supportedCommands.contains(.pause)
    }

    /// True when the server advertises the `next` track-skip command. Unlike
    /// `canPlayPause`, skip/volume are gated strictly (hide the button unless advertised):
    /// they have no optimistic-safe fallback the way play/pause does.
    var canNext: Bool { supportedCommands.contains(.next) }
    /// True when the server advertises the `previous` track-skip command.
    var canPrevious: Bool { supportedCommands.contains(.previous) }
    /// True when the server advertises the `volume` command (group volume control).
    var canVolume: Bool { supportedCommands.contains(.volume) }

    /// I-4: single command gate mirroring SendspinKit's authoritative send-site check.
    /// play/pause are optimistic *only* until the server first enumerates its commands
    /// (empty set); every other command — next/previous/volume, and dangerous ones like
    /// seek — must be explicitly advertised. Every controller send funnels through this.
    private func isCommandAllowed(_ command: ControllerCommandType) -> Bool {
        if supportedCommands.contains(command) { return true }
        switch command {
        case .play, .pause: return supportedCommands.isEmpty
        default: return false
        }
    }

    // MARK: - Lifecycle

    /// Keychain namespace holding SendspinKit's durable device snapshot. Upstream derives
    /// `client_id` from a Curve25519 identity inside this snapshot (there is no longer a
    /// caller-supplied id string), so this replaces ClientIdentity's string id for the hello.
    private static let deviceStorageService = "co.ecohash.spinviz.SpinVizTV"
    private static let deviceStorageAccount = "sendspin-device"

    /// Open (or create) this TV's durable Sendspin device state. Keychain-backed so the
    /// identity survives a reinstall — the same reason the old id lived in the Keychain.
    private static func openDevice() async throws -> SendspinDevice {
        let storage = try KeychainSendspinDeviceStorage(
            service: deviceStorageService,
            account: deviceStorageAccount
        )
        return try await SendspinDevice.open(storage: storage)
    }

    /// Create the client, wire up its streams, then discover + connect.
    func startAndConnect() async {
        guard client == nil else { return }

        // Descriptive, user-editable player name (Settings → Player name). The name may
        // change between connects; the device identity must not — aiosendspin re-applies the
        // hello name to the SAME player on every handshake (rename, not duplicate).
        let playerName = ClientIdentity.effectivePlayerName()

        let device: SendspinDevice
        do {
            device = try await Self.openDevice()
        } catch {
            status = .failed(String(describing: error))
            statusDetail = "Could not open this TV's Sendspin identity: \(error.localizedDescription)"
            RemoteLog.shared.log(
                "status -> failed — could not open Sendspin device: \(error.localizedDescription)",
                level: "error", category: "connection"
            )
            return
        }
        // Remote logs carry the real `client_id` from here on. The client owns the device
        // lease, so no separate strong reference is kept here.
        ClientIdentity.setResolvedClientId(device.clientId)

        // One album channel; MA encodes the cover as 600×600 JPEG on channel 0.
        let artworkConfig: ArtworkConfiguration
        let playerConfig: PlayerConfiguration
        do {
            artworkConfig = try ArtworkConfiguration(channels: [
                try ArtworkChannel(source: .album, format: .jpeg, width: 600, height: 600),
            ])
            playerConfig = try PlayerConfiguration(
                bufferCapacity: Self.advertisedPlayerBufferCapacity,
                // 16-bit only, by decision (B1): FLAC/PCM 24-bit is NOT advertised until the
                // correct 24-bit output path is proven by ear — the decoder handles 24-bit,
                // but we cap negotiation at 16-bit so we never ship a wrong-level hi-res path.
                supportedFormats: [
                    AudioFormatSpec(codec: .opus, channels: 2, sampleRate: 48_000, bitDepth: 16),
                    AudioFormatSpec(codec: .flac, channels: 2, sampleRate: 48_000, bitDepth: 16),
                    AudioFormatSpec(codec: .pcm, channels: 2, sampleRate: 48_000, bitDepth: 16),
                ],
                // Seed from the persisted value so a server-set output delay survives a
                // restart (I-6). Reported in the initial client/state; updated live below.
                initialOutputDelayMs: ServerConfig.staticDelayMs,
                // Visualizer tap: upstream has no decoded-PCM stream, so the final PCM buffer
                // handed to AudioQueue is where we mirror audio for projectM/the fluid shader
                // and derive the per-second frames/RMS diagnostics.
                processCallback: audioTap.process,
                requiredLeadTimeMs: 2000
            )
        } catch {
            status = .failed(String(describing: error))
            statusDetail = "Invalid Sendspin audio configuration: \(error.localizedDescription)"
            RemoteLog.shared.log(
                "status -> failed — invalid client configuration: \(error.localizedDescription)",
                level: "error", category: "connection"
            )
            return
        }

        let client: SendspinClient
        do {
            client = try SendspinClient(
                device: device,
                name: playerName,
                // player@v1 = audio path; metadata@v1 = now-playing; controller@v1 = the
                // play/pause command channel; artwork@v1 = binary cover-art channel (MA sends
                // no artwork_url, so this is the ONLY album-art source); visualizer@v1 =
                // server-computed beat/downbeat/spectrum (group-synchronized visuals — MA runs
                // the analysis once for the whole group). controller@v1 and artwork@v1 were
                // verified accepted by MA's strict hello validation before shipping — see
                // docs/tvos-ui-nav-plan.md P1.4 + the P1 artwork spike; visualizer@v1 is
                // advertised with the fully-populated, validated object above (I-3).
                roles: [.playerV1, .metadataV1, .controllerV1, .artworkV1, .visualizerV1],
                playerConfig: playerConfig,
                artworkConfig: artworkConfig,
                visualizerConfig: Self.advertisedVisualizer,
                // MA admits this TV without Noise pairing, exactly as before the port.
                access: .allowUnpaired
            )
        } catch {
            status = .failed(String(describing: error))
            statusDetail = "Could not create the Sendspin client: \(error.localizedDescription)"
            RemoteLog.shared.log(
                "status -> failed — could not create Sendspin client: \(error.localizedDescription)",
                level: "error", category: "connection"
            )
            return
        }
        self.client = client
        // Fresh session: seed the negotiated spectrum from what we advertise; drop any
        // features left in the bus from a prior connection.
        negotiatedSpectrum = Self.advertisedSpectrum
        VisualizerFeatureBus.shared.reset()

        RemoteLog.shared.log(
            "startAndConnect — clientId=\(device.clientId) name=\"\(playerName)\" roles=[player@v1, metadata@v1, controller@v1, artwork@v1, visualizer@v1]",
            level: "info", category: "connection"
        )

        eventTask = Task { [weak self] in
            for await event in client.events() {
                self?.handle(event)
            }
            // The events stream ending means SendspinKit closed the connection.
            // On tvOS this is the key signal for the background-drop bug: when the
            // OS suspends the app, the WebSocket dies and this loop terminates.
            RemoteLog.shared.log(
                "event stream ended — SendspinKit connection closed",
                level: "warn", category: "connection"
            )
        }

        // Artwork is a data-plane AsyncStream upstream (not a ClientEvent case).
        artworkTask = Task { [weak self] in
            for await artwork in client.artwork {
                guard let self else { return }
                self.handle(artwork)
            }
        }

        // Audio telemetry is data-plane: sync error, buffer depth, correction
        // state. The Android player has logged the equivalent line for months;
        // without this the tvOS side of a cross-device sync comparison is blind.
        telemetryTask = Task { [weak self] in
            for await sample in client.audioTelemetry() {
                guard let self else { return }
                RemoteLog.shared.log(sample.logLine, level: "info", category: "audio")
                self.lastSyncErrorUs = sample.syncErrorUs
            }
        }

        // Visualizer frames are data-plane too: one mailbox subscription per client.
        do {
            let subscription = try client.acquireVisualizerFrames()
            visualizerSubscription = subscription
            visualizerTask = Task { [weak self] in
                for await frame in subscription {
                    guard let self else { return }
                    // A late frame can stay valid; only frames from a retired stream are skipped.
                    guard frame.isValid else { continue }
                    let spectrum = self.negotiatedSpectrum
                    VisualizerFeatureBus.shared.ingest(
                        frame.type,
                        data: frame.data,
                        scale: spectrum.scale,
                        fMin: spectrum.fMin,
                        fMax: spectrum.fMax
                    )
                    self.lastEvent = "visualizerFrame(\(frame.type.rawValue), \(frame.data.count)B)"
                }
            }
        } catch {
            RemoteLog.shared.log(
                "visualizer frame subscription unavailable: \(error)",
                level: "warn", category: "visuals"
            )
        }

        // 1 Hz audio telemetry (frames/s + RMS + live flag) off the real audio buffers.
        audioStatsTask = Task { [weak self] in
            while !Task.isCancelled {
                try? await Task.sleep(for: .seconds(1))
                guard !Task.isCancelled, let self else { return }
                self.publishAudioStats()
            }
        }

        // Connection-state watcher: upstream reports decode/underrun trouble as
        // `ConnectionState.error(_:)` (the fork's `.bufferUnderrun` event does not exist).
        // Surface the transitions with the same diagnostics shape the fork emitted.
        connectionWatchTask = Task { [weak self] in
            var previous: ConnectionState = .disconnected
            while !Task.isCancelled {
                try? await Task.sleep(for: .milliseconds(500))
                guard !Task.isCancelled, let self, let client = self.client else { return }
                let state = client.connectionState
                if state != previous {
                    self.logConnectionState(state, previous: previous)
                    previous = state
                }
            }
        }

        await connect(using: client)
    }

    /// Emit the fork's rebuffer/recover diagnostics from upstream's connection state.
    private func logConnectionState(_ state: ConnectionState, previous: ConnectionState) {
        switch state {
        case let .error(error):
            lastEvent = "connectionError(\(error))"
            RemoteLog.shared.log(
                "buffer underrun — client reported state:error (\(error)); rebuffering",
                level: "warn", category: "audio"
            )
        case .connected:
            if case .error = previous {
                lastEvent = "bufferRecovered"
                RemoteLog.shared.log(
                    "buffer recovered — client back to state:connected",
                    level: "info", category: "audio"
                )
            }
        case .disconnected, .connecting:
            break
        }
    }

    /// Fold the drained audio-tap counters into the observable RMS/live flags and log the
    /// per-second line. Also reconciles a server-side player-volume change made while the
    /// doorbell duck was active (the fork saw that as `.playerCommandApplied`).
    private func publishAudioStats() {
        let stats = RealPCMBus.shared.consumeStats()

        // Server-driven player volume change while ducked: re-derive the unducked level and
        // re-apply the duck so a server volume command cannot clobber the overlay. An echo
        // of our own ducked setVolume is not a new baseline — recording it would make the
        // restore target the ducked value.
        if let client {
            let serverLevel = Float(client.currentVolume) / 100
            let isOwnEcho = localDuckFactor < 0.999
                && LocalAudioDuck.isEcho(inbound: serverLevel, lastAppliedEffective: lastAppliedEffective)
            if !isOwnEcho {
                playerVolumeLinear = min(1, max(0, serverLevel))
                if localDuckFactor < 0.999 {
                    enqueueLocalDuckApply()
                }
            }
        }

        guard stats.samples > 0 else {
            // Nothing reached the tap this second (paused, stopped, or the tap dropped
            // silence). Report the drop once so the HUD stops claiming live audio.
            if audioIsLive {
                audioIsLive = false
                pcmRMS = 0
                RemoteLog.shared.log(
                    "audioIsLive -> false (no audio buffers this second)",
                    level: "info", category: "audio"
                )
            }
            return
        }

        totalAudioFrames += stats.buffers
        // Audio is flowing — the stream is not wedged.
        stallWatchdogTask?.cancel()
        stallWatchdogTask = nil

        let rms = Double(stats.rms)
        NSLog("[SpinViz] real PCM: %d buffers/s · %d samples/s · %dch @%dHz · RMS=%.4f",
              stats.buffers, stats.samples, stats.channels, stats.sampleRate, rms)
        RemoteLog.shared.log(
            String(format: "PCM %d buffers/s · %d samp/s · %dch @%dHz · RMS=%.4f",
                   stats.buffers, stats.samples, stats.channels, stats.sampleRate, rms),
            level: "debug", category: "audio"
        )
        let nowLive = rms > 0.0001
        if nowLive != audioIsLive {
            RemoteLog.shared.log(
                "audioIsLive -> \(nowLive) (RMS=\(String(format: "%.4f", rms)))",
                level: "info", category: "audio"
            )
        }
        pcmRMS = Float(rms)
        audioIsLive = nowLive
    }

    /// Re-establish the Music Assistant connection when the app returns to the
    /// foreground, but ONLY if it is not currently alive.
    ///
    /// Why: tvOS keeps the WebSocket alive across a short background, but on a longer
    /// background it hard-suspends the app and the socket dies. On return the app has
    /// no live connection and (before this) never re-dialed. This is called on every
    /// `scenePhase -> .active` transition and must be **idempotent** — foregrounding a
    /// healthy connection is a no-op (no duplicate connect).
    ///
    /// Liveness is read from the client's own `connectionState` (the source of truth),
    /// not the possibly-stale UI `status`. A graceful/forced `disconnect()` sets it to
    /// `.disconnected`; SendspinKit now also flips it to `.disconnected` when the
    /// transport dies (socket closed while suspended), so a real drop is detectable.
    func reconnectOnForegroundIfNeeded() async {
        // A connect attempt is already in flight — let it finish rather than stacking
        // another teardown/rebuild on top of it.
        if status == .discovering || status == .connecting {
            RemoteLog.shared.log(
                "foreground — connect already in progress (status=\(status.label)); no-op",
                level: "debug", category: "lifecycle"
            )
            return
        }

        // Never started, or fully torn down — bring the connection up fresh.
        guard let client else {
            RemoteLog.shared.log(
                "foreground — no client yet; starting connection",
                level: "info", category: "lifecycle"
            )
            await startAndConnect()
            return
        }

        // Still connected — nothing to do (the common, healthy case).
        let clientState = client.connectionState
        if clientState == .connected {
            RemoteLog.shared.log(
                "foreground — connection still alive; no reconnect needed",
                level: "debug", category: "lifecycle"
            )
            return
        }

        // A failed cycle already ran recently — don't churn the whole
        // discover+connect pipeline on every foreground flap. Automatic retries
        // back off exponentially (15s → … → 300s); the user's Retry button and
        // a saved server address bypass this via retry()'s reset.
        if status.isFailed, !reconnectBackoff.allowsAttempt() {
            RemoteLog.shared.log(
                "foreground reconnect suppressed — backoff \(Int(reconnectBackoff.remainingHold()))s left after \(reconnectBackoff.consecutiveFailures) failure(s)",
                level: "info", category: "lifecycle"
            )
            scheduleAutoReconnectIfNeeded()
            return
        }

        // Connection is down — rebuild it (keeping the backoff history: only a
        // success or a manual retry resets it).
        RemoteLog.shared.log(
            "foreground reconnect — connection not alive (clientState=\(clientState), status=\(status.label)); reconnecting",
            level: "info", category: "lifecycle"
        )
        await rebuildConnection()
    }

    /// Track app foreground state and arm/cancel the automatic reconnect loop.
    /// Called from `scenePhase` changes in SpinVizTVApp.
    func setSceneActive(_ active: Bool) {
        sceneIsActive = active
        if active {
            scheduleAutoReconnectIfNeeded()
        } else {
            cancelAutoReconnect()
        }
    }

    /// Cancel any pending automatic reconnect timer.
    private func cancelAutoReconnect() {
        autoReconnectTask?.cancel()
        autoReconnectTask = nil
    }

    /// While foregrounded and in a failed state, schedule `rebuildConnection()`
    /// after the current exponential-backoff delay. Reuses `ReconnectBackoff`;
    /// `retry()`/success reset the backoff (and cancel this timer).
    private func scheduleAutoReconnectIfNeeded() {
        guard let delay = AutoReconnectPolicy.delay(
            foreground: sceneIsActive,
            statusIsFailed: status.isFailed,
            backoff: reconnectBackoff
        ) else {
            cancelAutoReconnect()
            return
        }
        cancelAutoReconnect()
        RemoteLog.shared.log(
            "auto-reconnect scheduled in \(Int(delay))s (failures=\(reconnectBackoff.consecutiveFailures))",
            level: "info", category: "connection"
        )
        autoReconnectTask = Task { [weak self] in
            try? await Task.sleep(for: .seconds(delay))
            guard !Task.isCancelled, let self else { return }
            guard self.sceneIsActive, self.status.isFailed else { return }
            self.autoReconnectTask = nil
            await self.rebuildConnection()
        }
    }

    /// Persist a new Music Assistant server address (from the Settings screen) and
    /// reconnect to it. A malformed address that can't be parsed into a host is
    /// rejected up front with a `.failed` status so the app stays usable and the
    /// user can re-edit; a well-formed but unreachable address is accepted here and
    /// then fails gracefully at connect time (also `.failed`).
    func updateServer(_ rawAddress: String) async {
        let trimmed = rawAddress.trimmingCharacters(in: .whitespacesAndNewlines)
        guard let normalized = ServerConfig.normalizedURL(from: trimmed) else {
            status = .failed("Invalid server address")
            statusDetail = "“\(trimmed)” isn't a valid server address. Use host or host:port, e.g. 192.168.1.10:8927."
            RemoteLog.shared.log(
                "server address rejected — unparseable input=\"\(trimmed)\"",
                level: "warn", category: "connection"
            )
            return
        }

        ServerConfig.rawAddress = trimmed
        RemoteLog.shared.log(
            "server address saved — input=\"\(trimmed)\" normalized=\(normalized.absoluteString); reconnecting",
            level: "info", category: "connection"
        )
        await retry()
    }

    /// Retry after a failure — tears down and rebuilds from scratch. This is the
    /// *user-intent* entry point (Retry button, saved server address, stall
    /// watchdog recovery): it clears the automatic-reconnect backoff so the
    /// attempt runs immediately.
    func retry() async {
        reconnectBackoff.reset()
        cancelAutoReconnect()
        await rebuildConnection()
    }

    /// Tear down and rebuild the connection without touching the backoff
    /// history — the automatic paths (foreground reconnect) use this.
    private func rebuildConnection() async {
        cancelAutoReconnect()
        eventTask?.cancel()
        eventTask = nil
        artworkTask?.cancel()
        artworkTask = nil
        visualizerTask?.cancel()
        visualizerTask = nil
        telemetryTask?.cancel()
        telemetryTask = nil
        visualizerSubscription?.cancel()
        visualizerSubscription = nil
        audioStatsTask?.cancel()
        audioStatsTask = nil
        connectionWatchTask?.cancel()
        connectionWatchTask = nil
        stallWatchdogTask?.cancel()
        stallWatchdogTask = nil
        pendingClearTask?.cancel()
        pendingClearTask = nil
        if let client {
            // `close()` is terminal and releases the device lease; a new client cannot be
            // created over a device another live client still owns.
            await client.close()
        }
        client = nil
        status = .idle
        statusDetail = "Restarting…"
        serverName = nil
        serverId = nil
        streamFormat = nil
        playbackState = nil
        playbackSpeed = nil
        streamActive = false
        pendingTransportCommand = nil
        trackProgressMs = nil
        trackDurationMs = nil
        progressTimestampUs = nil
        progressAnchor = nil
        #if canImport(UIKit)
        artworkImage = nil
        #endif
        supportedCommands = []
        groupVolume = 0
        groupMuted = false
        shuffleEnabled = false
        repeatMode = .off
        negotiatedSpectrum = Self.advertisedSpectrum
        VisualizerFeatureBus.shared.reset()
        await startAndConnect()
    }

    // MARK: - Transport (controller@v1 role)
    //
    // The load-bearing invariant: NEVER send a redundant `play`/`pause`. Redundant
    // `play` is the only client-side trigger for MA's unrecoverable server-side audio
    // stall (docs/tvos-playback-control-plan.md §1.1b). Every send therefore goes
    // through `performTransport`, which (a) refuses while a command is optimistically
    // pending (the 2 s debounce) and (b) is only reached from status-gated callers.

    /// Toggle: `pause` only when playing, `play` only when paused/stopped, nothing on
    /// unknown. Used by the Siri-Remote play/pause and the HUD button.
    func togglePlayPause() async {
        switch playbackStatus {
        case .playing:
            await performTransport(.pause)
        case .paused, .stopped:
            await performTransport(.play)
        case .unknown:
            RemoteLog.shared.log(
                "transport toggle ignored — status unknown (no server state yet)",
                level: "info", category: "controller"
            )
        }
    }

    /// Explicit play (e.g. MPRemoteCommandCenter `playCommand`): sends `play` only when
    /// not already playing, so an explicit play while playing is a safe no-op.
    func play() async {
        switch playbackStatus {
        case .paused, .stopped:
            await performTransport(.play)
        case .playing, .unknown:
            break
        }
    }

    /// Explicit pause (e.g. MPRemoteCommandCenter `pauseCommand`): sends `pause` only
    /// when actually playing.
    func pause() async {
        if playbackStatus == .playing {
            await performTransport(.pause)
        }
    }

    /// Skip to the next track. Unlike play/pause this does NOT go through the anti-wedge
    /// debounce: `next`/`previous` don't cause the redundant-`play` restart storm (§1.1b),
    /// and MA handles rapid skips fine. Capability-gated — a no-op + log if the server
    /// hasn't advertised `next`.
    func nextTrack() async {
        guard isCommandAllowed(.next) else {
            RemoteLog.shared.log(
                "controller command -> next ignored — server does not advertise .next",
                level: "info", category: "controller"
            )
            return
        }
        guard let client else { return }
        recordCommand(.next)
        RemoteLog.shared.log(
            "controller command -> next (status=\(rawPlaybackStatus.label))",
            level: "info", category: "controller"
        )
        do { try await client.next() } catch { logSendFailure("next", error) }
    }

    /// Skip to the previous track. Same non-debounced, capability-gated contract as
    /// `nextTrack`.
    func previousTrack() async {
        guard isCommandAllowed(.previous) else {
            RemoteLog.shared.log(
                "controller command -> previous ignored — server does not advertise .previous",
                level: "info", category: "controller"
            )
            return
        }
        guard let client else { return }
        recordCommand(.previous)
        RemoteLog.shared.log(
            "controller command -> previous (status=\(rawPlaybackStatus.label))",
            level: "info", category: "controller"
        )
        do { try await client.previous() } catch { logSendFailure("previous", error) }
    }

    /// Nudge the group volume by `delta` (use ±5, Android's step). Clamps to 0…100,
    /// optimistically publishes the new `groupVolume` so the on-screen bar moves
    /// immediately, then sends `.volume`. Reconciled on the next controller-state event.
    /// Capability-gated on `.volume`.
    func adjustGroupVolume(_ delta: Int) async {
        guard isCommandAllowed(.volume) else {
            RemoteLog.shared.log(
                "controller command -> volume ignored — server does not advertise .volume",
                level: "info", category: "controller"
            )
            return
        }
        guard let client else { return }
        let clamped = min(100, max(0, groupVolume + delta))
        groupVolume = clamped // optimistic; reconciled by the next controllerState
        RemoteLog.shared.log(
            "controller command -> volume \(clamped) (delta=\(delta))",
            level: "info", category: "controller"
        )
        do { try await client.setGroupVolume(clamped) } catch { logSendFailure("volume", error) }
    }

    /// Toggle shuffle: send `unshuffle` when shuffle is on, `shuffle` when off. Reflects the
    /// authoritative `ControllerState.shuffle`, reconciled on the next controller-state event.
    /// Non-debounced (idempotent on the server) but strictly capability-gated.
    func toggleShuffle() async {
        let target: ControllerCommandType = shuffleEnabled ? .unshuffle : .shuffle
        guard isCommandAllowed(target) else {
            RemoteLog.shared.log(
                "controller command -> \(target.rawValue) ignored — server does not advertise it",
                level: "info", category: "controller"
            )
            return
        }
        guard let client else { return }
        let enable = !shuffleEnabled
        shuffleEnabled = enable // optimistic; reconciled by the next controllerState
        recordCommand(target)
        RemoteLog.shared.log(
            "controller command -> \(target.rawValue) (optimistic shuffle=\(shuffleEnabled))",
            level: "info", category: "controller"
        )
        do { try await client.setShuffle(enable) } catch { logSendFailure(target.rawValue, error) }
    }

    /// Cycle repeat mode off → all → one → off (the common media cycle), sending the matching
    /// command. Strictly gated: each target command must be advertised, so a server missing
    /// one mode simply skips it. Reconciled on the next controller-state event.
    func cycleRepeat() async {
        let next: (mode: RepeatMode, command: ControllerCommandType)
        switch repeatMode {
        case .off: next = (.all, .repeatAll)
        case .all: next = (.one, .repeatOne)
        case .one: next = (.off, .repeatOff)
        }
        guard isCommandAllowed(next.command) else {
            RemoteLog.shared.log(
                "controller command -> \(next.command.rawValue) ignored — server does not advertise it",
                level: "info", category: "controller"
            )
            return
        }
        guard let client else { return }
        repeatMode = next.mode // optimistic; reconciled by the next controllerState
        recordCommand(next.command)
        RemoteLog.shared.log(
            "controller command -> \(next.command.rawValue) (optimistic repeat=\(next.mode.rawValue))",
            level: "info", category: "controller"
        )
        do {
            try await client.setRepeatMode(next.mode)
        } catch {
            logSendFailure(next.command.rawValue, error)
        }
    }

    /// Seek by a relative offset (use ±15). DORMANT on MA 6.0.5 (never advertises `seek`, so
    /// `canSeek`/this guard keep it a no-op and the UI hidden); wired for a seek-capable
    /// server. Computes an absolute target from the last known progress, clamps to the track,
    /// and sends `.seek` with the position. Gated at both this UX layer and the socket.
    func seekBy(_ seconds: Int) async {
        guard isCommandAllowed(.seek) else {
            RemoteLog.shared.log(
                "controller command -> seek ignored — server does not advertise .seek",
                level: "info", category: "controller"
            )
            return
        }
        guard let client, let base = trackProgressMs else { return }
        var targetMs = base + seconds * 1000
        targetMs = max(0, targetMs)
        if let dur = trackDurationMs, dur > 0 { targetMs = min(targetMs, dur) }
        recordCommand(.seek)
        RemoteLog.shared.log(
            "controller command -> seek \(targetMs)ms (delta=\(seconds)s)",
            level: "info", category: "controller"
        )
        do { try await client.seek(to: targetMs) } catch { logSendFailure("seek", error) }
    }

    /// Single choke point for controller sends. Enforces the debounce and records the
    /// command + triggering PlaybackStatus to Loki (P0.2 diagnostics) and to the
    /// watchdog's history ring.
    private func performTransport(_ command: ControllerCommandType) async {
        guard let client else { return }
        // I-4: gate on the advertised commands before sending. play/pause stay optimistic
        // until the server enumerates commands; if it has and omits them, don't send.
        // SendspinKit re-checks this authoritatively at the socket, so this is the UX layer
        // (log + no-op) over a hard guarantee no unsupported command can ever go out.
        guard isCommandAllowed(command) else {
            RemoteLog.shared.log(
                "transport \(command.rawValue) ignored — server does not advertise it (supported=[\(supportedCommands.map(\.rawValue).sorted().joined(separator: ","))])",
                level: "info", category: "controller"
            )
            return
        }
        if isTransportPending {
            RemoteLog.shared.log(
                "transport \(command.rawValue) ignored — \(pendingTransportCommand?.rawValue ?? "?") still pending (debounce)",
                level: "info", category: "controller"
            )
            return
        }
        recordCommand(command)
        RemoteLog.shared.log(
            "controller command -> \(command.rawValue) (status=\(rawPlaybackStatus.label))",
            level: "info", category: "controller"
        )
        setPending(command)
        do {
            switch command {
            case .play: try await client.play()
            case .pause: try await client.pause()
            case .stop: try await client.stopPlayback()
            case .next: try await client.next()
            case .previous: try await client.previous()
            default: break
            }
        } catch {
            logSendFailure(command.rawValue, error)
        }
    }

    /// Log a failed controller send. The optimistic pending marker is cleared so the UI
    /// falls back to the last real server state instead of sticking.
    private func logSendFailure(_ name: String, _ error: Error) {
        RemoteLog.shared.log(
            "controller command -> \(name) FAILED: \(error.localizedDescription)",
            level: "warn", category: "controller"
        )
        reconcilePending()
    }

    /// Optimistically mark a command in flight and schedule a 2 s expiry so the UI never
    /// sticks even if the server sends no reconciling event.
    private func setPending(_ command: ControllerCommandType) {
        pendingTransportCommand = command
        pendingClearTask?.cancel()
        pendingClearTask = Task { [weak self] in
            try? await Task.sleep(for: .seconds(2))
            guard !Task.isCancelled else { return }
            self?.pendingTransportCommand = nil
        }
    }

    /// Reconcile the optimistic pending command against a fresh real state event —
    /// the server has now spoken, so the debounce can lift.
    private func reconcilePending() {
        guard pendingTransportCommand != nil else { return }
        pendingTransportCommand = nil
        pendingClearTask?.cancel()
        pendingClearTask = nil
    }

    private func recordCommand(_ command: ControllerCommandType) {
        let stamp = String(format: "%.1f", Date().timeIntervalSince1970)
        commandHistory.append("\(stamp):\(command.rawValue)@\(rawPlaybackStatus.label)")
        if commandHistory.count > 12 {
            commandHistory.removeFirst(commandHistory.count - 12)
        }
    }

    /// Arm the stall watchdog: `stream/start` fired, so audio frames must follow. If
    /// none arrive within 5 s the stream is wedged (see §1.1b) — emit a loud Loki line
    /// with recent command history and auto-recover via the reconnect path.
    private func startStallWatchdog() {
        stallWatchdogTask?.cancel()
        let baseline = totalAudioFrames
        stallWatchdogTask = Task { [weak self] in
            try? await Task.sleep(for: .seconds(5))
            guard !Task.isCancelled, let self else { return }
            guard self.totalAudioFrames == baseline else { return } // frames flowed — healthy
            let history = self.commandHistory.isEmpty ? "none" : self.commandHistory.joined(separator: " | ")
            RemoteLog.shared.log(
                "STALL WATCHDOG — streamStarted but 0 audio frames in 5s (status=\(self.rawPlaybackStatus.label)); recent commands=[\(history)]; auto-reconnecting",
                level: "error", category: "watchdog"
            )
            await self.retry()
        }
    }

    /// Run mDNS discovery but never block longer than `deadline`; returns [] if the
    /// discovery call hasn't produced by then (the common simulator case).
    ///
    /// Every NWBrowser state transition and result change is forwarded to Loki under
    /// `category="discovery"` so we can see, from a real device, *why* discovery finds
    /// nothing: browser `.waiting`/`.failed` reasons, `results=N`, resolve failures.
    private func discoverWithDeadline(_ deadline: Duration) async -> [DiscoveredServer] {
        await withTaskGroup(of: [DiscoveredServer]?.self) { group in
            group.addTask {
                // Early-exit continuous discovery: return on the first server after
                // a short settle window (~0.5 s) so a second server can still appear,
                // with a ~5 s ceiling instead of draining the full timeout. The outer
                // deadline task below remains the hard backstop (no-server path).
                return await Self.runDiscoverySession()
            }
            group.addTask {
                try? await Task.sleep(for: deadline)
                return nil // deadline hit first
            }
            let first = await group.next() ?? nil
            group.cancelAll()
            if let servers = first {
                RemoteLog.shared.log(
                    "discovery finished with \(servers.count) server(s) before the \(deadline) deadline",
                    level: "info", category: "discovery"
                )
                return servers
            } else {
                RemoteLog.shared.log(
                    "discovery \(deadline) deadline hit with no results — falling back",
                    level: "warn", category: "discovery"
                )
                return []
            }
        }
    }

    /// Continuous mDNS browse with early exit. Stops itself after the settle
    /// window once a server appears (or at the ceiling), and on task cancellation.
    private nonisolated static func runDiscoverySession() async -> [DiscoveredServer] {
        let discovery: ServerDiscovery
        do {
            discovery = try await SendspinClient.discoverServers()
        } catch {
            RemoteLog.shared.log(
                "discovery failed: \(error.localizedDescription)",
                level: "warn", category: "discovery"
            )
            return []
        }

        let clock = ContinuousClock()
        let started = clock.now
        var latest: [DiscoveredServer] = []
        var firstSeenAt: ContinuousClock.Instant?
        var settleTask: Task<Void, Never>?
        let ceilingTask = Task {
            try? await Task.sleep(for: .seconds(DiscoveryEarlyExitPolicy.ceiling))
            await discovery.stopDiscovery()
        }

        // `servers` is actor-isolated on ServerDiscovery; an async read is a
        // one-time snapshot of the immutable stream value.
        let serversStream = await discovery.servers
        await withTaskCancellationHandler {
            for await servers in serversStream {
                latest = servers
                let now = clock.now
                if firstSeenAt == nil, !servers.isEmpty {
                    firstSeenAt = now
                    settleTask = Task {
                        try? await Task.sleep(for: .seconds(DiscoveryEarlyExitPolicy.settle))
                        guard !Task.isCancelled else { return }
                        await discovery.stopDiscovery()
                    }
                }
                let elapsed = secondsBetween(started, now)
                let foundAt = firstSeenAt.map { secondsBetween(started, $0) }
                if DiscoveryEarlyExitPolicy.shouldFinish(elapsed: elapsed, foundAt: foundAt) {
                    break
                }
            }
        } onCancel: {
            // Break the stream so the `for await` exits promptly on outer deadline.
            Task { await discovery.stopDiscovery() }
        }

        settleTask?.cancel()
        ceilingTask.cancel()
        await discovery.stopDiscovery()
        return latest
    }

    private nonisolated static func secondsBetween(
        _ start: ContinuousClock.Instant,
        _ end: ContinuousClock.Instant
    ) -> TimeInterval {
        let d = start.duration(to: end).components
        return TimeInterval(d.seconds) + TimeInterval(d.attoseconds) / 1e18
    }

    private func connect(using client: SendspinClient) async {
        status = .discovering
        statusDetail = "Searching the local network for Music Assistant…"
        RemoteLog.shared.log("status -> discovering (mDNS)", level: "info", category: "connection")

        // Bound discovery ourselves: mDNS/Bonjour is frequently blocked in the tvOS
        // Simulator (no local-network callback ever fires), which can leave
        // discoverServers() hanging past its own timeout. Race it against a hard
        // deadline so we always fall through to the direct-URL connect.
        //
        // Widened 4s -> 10s: on a real device a slow local-network prompt or slow
        // mDNS could be getting cut off before any advertisement arrived. The browser
        // diagnostics (category="discovery") stream to Loki throughout this window.
        let servers = await discoverWithDeadline(.seconds(10))
        discoveredCount = servers.count

        // Connection priority: (1) mDNS-discovered server if any, else (2) the
        // user-configured address. No baked-in homelab fallback on device.
        let target: URL
        let path: String
        if let discovered = servers.first?.url {
            target = discovered
            path = "discovered"
        } else if let configured = configuredURL {
            target = configured
            path = "configured"
        } else {
            status = .failed("No Music Assistant server found")
            statusDetail = "Nothing advertised on the local network, and no server address is set in Settings. Try the Visuals (Demo), or enter your server under Settings."
            reconnectBackoff.recordFailure()
            RemoteLog.shared.log(
                "status -> failed — no mDNS result and no configured address (next auto-retry in \(Int(reconnectBackoff.currentDelay))s)",
                level: "warn", category: "connection"
            )
            scheduleAutoReconnectIfNeeded()
            return
        }
        targetURL = target

        status = .connecting
        if path == "discovered" {
            statusDetail = "Discovered \(servers.count) server(s) — connecting to \(target.absoluteString)…"
        } else {
            statusDetail = "No server discovered via mDNS — using configured server \(target.absoluteString)…"
        }
        RemoteLog.shared.log(
            "status -> connecting — path=\(path), discovered=\(servers.count), target=\(target.absoluteString)",
            level: "info", category: "connection"
        )

        do {
            // Returns once client/hello is sent; the connection flips to .connected
            // when the server's server/hello arrives (see the .serverConnected event).
            try await client.connect(to: target)
        } catch {
            status = .failed(String(describing: error))
            statusDetail = "Could not reach \(target.absoluteString): \(error.localizedDescription)"
            reconnectBackoff.recordFailure()
            RemoteLog.shared.log(
                "status -> failed — could not reach \(target.absoluteString): \(error.localizedDescription) (next auto-retry in \(Int(reconnectBackoff.currentDelay))s)",
                level: "error", category: "connection"
            )
            scheduleAutoReconnectIfNeeded()
        }
    }

    // MARK: - Event handling

    private func handle(_ event: ClientEvent) {
        eventCount += 1

        switch event {
        case let .serverConnected(info):
            status = .connected
            reconnectBackoff.reset()
            cancelAutoReconnect()
            serverName = info.name
            serverId = info.serverId
            statusDetail = "Connected to \(info.name)"
            lastEvent = "serverConnected(\(info.name))"
            RemoteLog.shared.log(
                "status -> connected — server=\(info.name) id=\(info.serverId) trust=\(info.trustLevel.rawValue) roles=[\(info.activeRoles.map(\.identifier).sorted().joined(separator: ","))]",
                level: "info", category: "connection"
            )

        case let .metadataReceived(md):
            let trackChanged = (md.title != title || md.album != album)
            title = md.title
            artist = md.artist
            album = md.album
            artworkURL = md.artworkURL
            // Do NOT clear artworkImage here. The album cover arrives on the binary
            // artwork channel at ~the same time as the naming metadata and often lands
            // FIRST — clearing on metadata nuked the just-decoded cover so it never
            // showed. Art is cleared on stop (groupUpdated) / disconnect (retry); on a
            // track skip the new album frame replaces the old within ~1 s.
            // playback_speed is the pause truth (0 = paused, 1000 = normal); progress
            // fields feed the now-playing bar + MPNowPlayingInfoCenter.
            playbackSpeed = md.progress?.playbackSpeedX1000
            trackDurationMs = md.progress?.trackDurationMs
            if trackChanged {
                // A new track starts at position 0 (verified against MA: media_position=0
                // on track start). A merged metadata update can carry a STALE progress from
                // the previous track when the new track's first server/state omits the
                // progress delta — which showed as a frozen "duration/duration" bar.
                // Reset to 0 and let a later real progress update correct it.
                trackProgressMs = 0
                progressAnchor = Date()
            } else if let progress = md.progress {
                trackProgressMs = progress.trackProgressMs
                progressAnchor = Date()
            }
            progressTimestampUs = md.progress?.timestamp
            // A real state event has arrived — lift the transport debounce.
            reconcilePending()
            lastEvent = "metadataReceived(\(md.title ?? "—"))"
            RemoteLog.shared.log(
                "metadata — title=\(md.title ?? "—") artist=\(md.artist ?? "—") speed=\(md.progress.map { String($0.playbackSpeedX1000) } ?? "nil") prog=\(trackProgressMs.map(String.init) ?? "nil")/\(trackDurationMs.map(String.init) ?? "nil") status=\(rawPlaybackStatus.label)",
                level: "info", category: "stream"
            )

        case let .streamStarted(format):
            streamFormat = "\(format.codec.rawValue) · \(format.sampleRate) Hz · \(format.channels)ch · \(format.bitDepth)-bit"
            streamActive = true
            reconcilePending()
            startStallWatchdog()
            lastEvent = "streamStarted(\(format.codec.rawValue))"
            RemoteLog.shared.log(
                "streamStarted — codec=\(format.codec.rawValue) sampleRate=\(format.sampleRate) channels=\(format.channels) bitDepth=\(format.bitDepth)",
                level: "info", category: "stream"
            )
            // Re-apply a live duck after the player (re)starts so the overlay
            // cannot be unducked by a stream restart.
            if localDuckFactor < 0.999 {
                enqueueLocalDuckApply()
            }

        case let .streamFormatChanged(format):
            streamFormat = "\(format.codec.rawValue) · \(format.sampleRate) Hz · \(format.channels)ch · \(format.bitDepth)-bit"
            streamActive = true
            reconcilePending()
            lastEvent = "streamFormatChanged(\(format.codec.rawValue))"
            RemoteLog.shared.log(
                "streamFormatChanged — codec=\(format.codec.rawValue) sampleRate=\(format.sampleRate) channels=\(format.channels) bitDepth=\(format.bitDepth)",
                level: "info", category: "stream"
            )

        case let .streamEnded(roles):
            // `roles` nil means every active stream ended; otherwise only the listed roles.
            if roles == nil || roles?.contains("player") == true {
                streamFormat = nil
                streamActive = false
                stallWatchdogTask?.cancel()
                stallWatchdogTask = nil
            }
            reconcilePending()
            lastEvent = "streamEnded(\(roles?.joined(separator: ",") ?? "all"))"
            // Note: pause is carried as a stream/end, so we do NOT drop the cover here —
            // it stays for the paused card. A real stop clears it via groupUpdated below.

        case let .streamCleared(roles):
            // A seek/flush, not an end — do not disarm streamActive, but the pending
            // watchdog for the prior stream-start is moot.
            let clearsPlayer = roles == nil || roles?.contains("player") == true
            if clearsPlayer {
                stallWatchdogTask?.cancel()
                stallWatchdogTask = nil
            }
            lastEvent = "streamCleared(player: \(clearsPlayer))"

        case let .groupUpdated(group):
            playbackState = group.playbackState?.rawValue
            // A real stop (not a pause) ends the session — drop the cover so a stale
            // album never shows on the idle card.
            #if canImport(UIKit)
            if group.playbackState == .stopped { artworkImage = nil }
            #endif
            reconcilePending()
            lastEvent = "groupUpdated(\(group.groupName), \(group.playbackState?.rawValue ?? "—"))"
            RemoteLog.shared.log(
                "groupUpdated — playbackState=\(group.playbackState?.rawValue ?? "nil") status=\(rawPlaybackStatus.label)",
                level: "debug", category: "connection"
            )

        case let .controllerStateUpdated(state):
            supportedCommands = state.supportedCommands
            // Mirror the authoritative group volume/mute — this reconciles any optimistic
            // bump from adjustGroupVolume back to the server's truth.
            groupVolume = state.volume
            groupMuted = state.muted
            // Authoritative shuffle/repeat — reconciles any optimistic toggle above.
            shuffleEnabled = state.shuffle ?? false
            repeatMode = state.repeatMode ?? .off
            lastEvent = "controllerStateUpdated(\(state.supportedCommands.count) cmds)"
            RemoteLog.shared.log(
                "controllerState — supportedCommands=[\(state.supportedCommands.map(\.rawValue).sorted().joined(separator: ","))] volume=\(state.volume) muted=\(state.muted) shuffle=\(state.shuffle.map(String.init) ?? "nil") repeat=\(state.repeatMode?.rawValue ?? "nil")",
                level: "debug", category: "connection"
            )

        case .controllerStateCleared:
            supportedCommands = []
            shuffleEnabled = false
            repeatMode = .off
            lastEvent = "controllerStateCleared"

        case .artworkStreamStarted, .colorStateUpdated, .colorStateCleared,
             .pairingCodeChanged, .pairingAttemptEnded, .pairingAttemptSuperseded,
             .pairingWindowChanged, .paired, .audioOutputChanged, .outputFormatStatusChanged,
             .lastPlayedServerChanged:
            // Not consumed by this app; the artwork/visualizer data planes carry the real
            // payloads and the connection state is watched separately.
            break

        case let .outputDelayChanged(milliseconds):
            // I-6: persist a server-set output delay so it survives a restart. SendspinKit
            // has already applied it to the scheduler; we just remember it for next launch.
            ServerConfig.staticDelayMs = milliseconds
            lastEvent = "outputDelayChanged(\(milliseconds)ms)"
            RemoteLog.shared.log(
                "set_output_delay applied + persisted — \(milliseconds)ms",
                level: "info", category: "controller"
            )

        case let .visualizerStreamStarted(vis):
            // Capture the server's negotiated spectrum config so the resynthesis maps bins to
            // the right centre frequencies. MA may echo our advertised config or narrow it;
            // fall back to what we advertised if it omits the spectrum object.
            if let spectrum = vis.spectrum { negotiatedSpectrum = spectrum }
            lastEvent = "visualizerStreamStarted"
            RemoteLog.shared.log(
                "visualizerStreamStarted — types=[\(vis.types.map(\.rawValue).joined(separator: ","))] rateMax=\(vis.rateMax) bins=\(negotiatedSpectrum.nDispBins) scale=\(negotiatedSpectrum.scale.rawValue)",
                level: "info", category: "visuals"
            )

        case let .streamingFailed(error):
            lastEvent = "streamingFailed(\(error))"
            RemoteLog.shared.log(
                "streamingFailed — \(error.localizedDescription)",
                level: "error", category: "stream"
            )

        case let .disconnected(reason):
            streamActive = false
            streamFormat = nil
            stallWatchdogTask?.cancel()
            stallWatchdogTask = nil
            reconcilePending()
            lastEvent = "disconnected(\(reason))"
            RemoteLog.shared.log(
                "disconnected — reason=\(reason)",
                level: "warn", category: "connection"
            )
            if case .explicit = reason {
                // Our own teardown: the rebuild path owns the status transition.
            } else {
                status = .failed(String(describing: reason))
                statusDetail = "Connection lost — reconnecting…"
                reconnectBackoff.recordFailure()
                scheduleAutoReconnectIfNeeded()
            }
        }
    }

    /// One artwork payload from the artwork@v1 data stream.
    private func handle(_ artwork: ArtworkData) {
        lastEvent = "artworkReceived(ch\(artwork.channel), \(artwork.data.count)B)"
        // We advertise a single album channel (0). If a server ever sends more, only
        // channel 0 (album) drives the on-screen cover; other channels (e.g. artist)
        // are ignored here. Decode on the main actor — 600×600 JPEG is cheap and
        // UIImage isn't Sendable, so keeping it here avoids a hop.
        #if canImport(UIKit)
        guard artwork.channel == 0 else {
            RemoteLog.shared.log(
                "artwork — ignoring non-album channel \(artwork.channel) (\(artwork.data.count)B)",
                level: "debug", category: "artwork"
            )
            return
        }
        // Per spec an empty payload is an explicit clear for the channel.
        guard !artwork.clearsArtwork else {
            artworkImage = nil
            RemoteLog.shared.log(
                "artwork — cleared album channel",
                level: "debug", category: "artwork"
            )
            return
        }
        if let image = UIImage(data: artwork.data) {
            artworkImage = image
            RemoteLog.shared.log(
                "artwork — decoded album cover \(Int(image.size.width))×\(Int(image.size.height)) from \(artwork.data.count)B",
                level: "info", category: "artwork"
            )
        } else {
            RemoteLog.shared.log(
                "artwork — failed to decode \(artwork.data.count)B on channel \(artwork.channel)",
                level: "warn", category: "artwork"
            )
        }
        #endif
    }
}
