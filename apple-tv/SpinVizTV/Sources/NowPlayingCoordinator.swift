// ABOUTME: Single owner of all system media state — the AVAudioSession, the
// ABOUTME: MPNowPlayingInfoCenter tile, and the MPRemoteCommandCenter handlers.
//
// Why a coordinator: to "become a now playable app" (Apple), an audio app needs
// (1) an active, non-mixable AVAudioSession with a long-form category, (2) at least
// one registered MPRemoteCommandCenter handler, and (3) MPNowPlayingInfoCenter info.
// Our audio output is SendspinKit's AudioQueue (NOT AVPlayer) — Apple's requirements
// are pipeline-agnostic, so we just configure/activate the shared session alongside
// it. See docs/tvos-playback-control-plan.md §3, §4.4, P0.3/P0.4.
//
// This is a PURE OBSERVER of ConnectionModel: it reads published state via
// @Observable tracking and routes remote commands back into ConnectionModel's
// debounced P0.1 transport methods. No Sendspin types leak in here.

import Foundation
import MediaPlayer
import Observation
#if canImport(AVFAudio)
import AVFAudio
#endif
#if canImport(UIKit)
import UIKit
#endif

@MainActor
final class NowPlayingCoordinator {
    private weak var model: ConnectionModel?

    /// De-dupe guards so we only touch the (surprisingly expensive) system centers on
    /// real change, per Apple's "update on change only" guidance.
    private var sessionActive = false
    private var lastArtworkURL: String?
    private var lastArtwork: MPMediaItemArtwork?
    /// Identity of the last binary cover we wrapped, so we only rebuild the (expensive)
    /// MPMediaItemArtwork when a genuinely new UIImage arrives.
    #if canImport(UIKit)
    private weak var lastArtworkImage: UIImage?
    #endif

    // MARK: - Setup

    /// Wire the coordinator to the connection model: configure the audio session,
    /// register remote-command handlers once, and begin observing model state.
    func attach(to model: ConnectionModel) {
        self.model = model
        configureAudioSession()
        registerRemoteCommands()
        registerInterruptionObserver()
        observeModel()
        refreshNowPlayingInfo()
    }

    // MARK: - AVAudioSession (P0.3)

    /// Set the long-form, non-mixable category up front. We do NOT activate here —
    /// activation is deferred to the first `streamStarted` (per Apple guidance:
    /// activate when playback begins). `.playback` with no `.mixWithOthers`.
    private func configureAudioSession() {
        #if canImport(AVFAudio)
        do {
            try AVAudioSession.sharedInstance().setCategory(.playback, mode: .default, options: [])
            RemoteLog.shared.log("AVAudioSession category=.playback set", level: "info", category: "audiosession")
        } catch {
            RemoteLog.shared.log(
                "AVAudioSession setCategory failed: \(error.localizedDescription)",
                level: "error", category: "audiosession"
            )
        }
        #endif
    }

    private func activateSession() {
        #if canImport(AVFAudio)
        guard !sessionActive else { return }
        do {
            try AVAudioSession.sharedInstance().setActive(true)
            sessionActive = true
            RemoteLog.shared.log("AVAudioSession activated (stream started)", level: "info", category: "audiosession")
        } catch {
            RemoteLog.shared.log(
                "AVAudioSession setActive(true) failed: \(error.localizedDescription)",
                level: "error", category: "audiosession"
            )
        }
        #endif
    }

    private func deactivateSession() {
        #if canImport(AVFAudio)
        guard sessionActive else { return }
        // Demo Mode owns the session while its engine renders — the coordinator only
        // observes ConnectionModel (e.g. a .failed connection while the user is happily
        // running the demo) and must never yank the session out from under it. The demo
        // deactivates the session itself on user exit.
        guard !DemoAudioEngine.isEngineRunning else {
            RemoteLog.shared.log(
                "AVAudioSession deactivate skipped — demo engine running",
                level: "debug", category: "audiosession"
            )
            return
        }
        do {
            try AVAudioSession.sharedInstance().setActive(false, options: [.notifyOthersOnDeactivation])
            sessionActive = false
            RemoteLog.shared.log("AVAudioSession deactivated (stream ended)", level: "info", category: "audiosession")
        } catch {
            RemoteLog.shared.log(
                "AVAudioSession setActive(false) failed: \(error.localizedDescription)",
                level: "warn", category: "audiosession"
            )
        }
        #endif
    }

    private func registerInterruptionObserver() {
        #if canImport(AVFAudio)
        NotificationCenter.default.addObserver(
            forName: AVAudioSession.interruptionNotification,
            object: nil,
            queue: .main
        ) { [weak self] note in
            // Extract Sendable primitives here (Notification isn't Sendable) before
            // hopping to the main actor.
            let info = note.userInfo
            let typeRaw = info?[AVAudioSessionInterruptionTypeKey] as? UInt
            let optionRaw = info?[AVAudioSessionInterruptionOptionKey] as? UInt
            MainActor.assumeIsolated { self?.handleInterruption(typeRaw: typeRaw, optionRaw: optionRaw) }
        }
        #endif
    }

    #if canImport(AVFAudio)
    private func handleInterruption(typeRaw: UInt?, optionRaw: UInt?) {
        guard let typeRaw, let type = AVAudioSession.InterruptionType(rawValue: typeRaw) else { return }

        switch type {
        case .began:
            // Another app took audio — pause our stream so we don't fight it.
            RemoteLog.shared.log("AVAudioSession interruption began → pausing", level: "info", category: "audiosession")
            Task { await model?.pause() }
        case .ended:
            let shouldResume = optionRaw
                .map { AVAudioSession.InterruptionOptions(rawValue: $0).contains(.shouldResume) } ?? false
            RemoteLog.shared.log(
                "AVAudioSession interruption ended (shouldResume=\(shouldResume))",
                level: "info", category: "audiosession"
            )
            if shouldResume { Task { await model?.play() } }
        @unknown default:
            break
        }
    }
    #endif

    // MARK: - Remote commands (P0.4)

    /// Register play/pause/toggle handlers once. They route into the SAME debounced
    /// P0.1 transport logic on ConnectionModel; the debounce de-dupes any double
    /// delivery vs the SwiftUI `.onPlayPauseCommand` fallback (plan §7 #7). Skip/seek
    /// are P1+ and stay disabled here.
    private func registerRemoteCommands() {
        let center = MPRemoteCommandCenter.shared()

        center.togglePlayPauseCommand.isEnabled = true
        center.togglePlayPauseCommand.addTarget { [weak self] _ in
            self?.route("toggle") { await $0.togglePlayPause() }
            return .success
        }

        center.playCommand.isEnabled = true
        center.playCommand.addTarget { [weak self] _ in
            self?.route("play") { await $0.play() }
            return .success
        }

        center.pauseCommand.isEnabled = true
        center.pauseCommand.addTarget { [weak self] _ in
            self?.route("pause") { await $0.pause() }
            return .success
        }

        // Skip: register the handlers once (they no-op safely when unsupported — the model
        // gates on supportedCommands) but leave them DISABLED until the server advertises
        // next/previous; `updateSkipCommandAvailability` flips `isEnabled` from model state.
        // This is what lights up the skip buttons on the Watch / iOS Remote app.
        center.nextTrackCommand.isEnabled = false
        center.nextTrackCommand.addTarget { [weak self] _ in
            self?.route("next") { await $0.nextTrack() }
            return .success
        }
        center.previousTrackCommand.isEnabled = false
        center.previousTrackCommand.addTarget { [weak self] _ in
            self?.route("previous") { await $0.previousTrack() }
            return .success
        }

        // Seek stays unregistered/disabled — 6.0.5 rejects seek and a stray seek bricks
        // the connection (plan §2.2 item 2). Lights up only in P3 behind support gating.
        center.changePlaybackPositionCommand.isEnabled = false
    }

    /// Enable the system skip commands only when MA advertises them, so the Remote/Watch
    /// hide buttons that would no-op. Driven from `handleModelChange` on capability change.
    private func updateSkipCommandAvailability() {
        guard let model else { return }
        let center = MPRemoteCommandCenter.shared()
        center.nextTrackCommand.isEnabled = model.canNext
        center.previousTrackCommand.isEnabled = model.canPrevious
    }

    private func route(_ name: String, _ action: @escaping (ConnectionModel) async -> Void) {
        RemoteLog.shared.log("remote command <- \(name)", level: "info", category: "controller")
        guard let model else { return }
        Task { await action(model) }
    }

    // MARK: - Model observation

    /// Re-arming @Observable tracking: read the fields we mirror, and on any change
    /// refresh the system state and re-arm. This keeps the coordinator a pure observer
    /// (ConnectionModel knows nothing about it).
    private func observeModel() {
        guard let model else { return }
        withObservationTracking {
            _ = model.title
            _ = model.artist
            _ = model.album
            _ = model.artworkURL
            #if canImport(UIKit)
            _ = model.artworkImage
            #endif
            _ = model.trackDurationMs
            _ = model.trackProgressMs
            _ = model.streamActive
            _ = model.playbackStatus
            _ = model.canNext // skip capability drives remote-command enablement
            _ = model.canPrevious
            _ = model.status // connection lifecycle drives session teardown
        } onChange: { [weak self] in
            Task { @MainActor in
                guard let self else { return }
                self.handleModelChange()
                self.observeModel() // re-arm for the next change
            }
        }
    }

    private func handleModelChange() {
        updateSessionLifecycle()
        updateSkipCommandAvailability()
        refreshNowPlayingInfo()
    }

    // MARK: - Session lifecycle rule (fixed)
    //
    // CRITICAL: a paused media app must STAY the system Now-Playing app, or the remote's
    // Play/Pause stops reaching us after a couple of cycles. Sendspin represents pause as
    // a `stream/end` (streamActive → false), so keying the session off `streamActive` tore
    // us down on every pause. Instead we drive the session off `playbackStatus` + the
    // connection status:
    //   • activate lazily on first `.playing`
    //   • STAY active while `.playing` OR `.paused` (do nothing on pause)
    //   • deactivate ONLY on `.stopped`, or when the connection is gone (.idle/.failed)
    private func updateSessionLifecycle() {
        guard let model else { return }
        guard isConnectionActive(model) else {
            deactivateSession()
            return
        }
        switch model.playbackStatus {
        case .playing:
            activateSession() // idempotent; the lazy first-activation
        case .stopped:
            deactivateSession()
        case .paused, .unknown:
            break // keep whatever we have — never tear down on pause
        }
    }

    /// The connection is "active" for now-playing purposes while discovering/connecting/
    /// connected; a real teardown (retry sets .idle) or failure means we are no longer
    /// the Now-Playing app.
    private func isConnectionActive(_ model: ConnectionModel) -> Bool {
        switch model.status {
        case .idle, .failed: return false
        case .discovering, .connecting, .connected: return true
        }
    }

    // MARK: - Now Playing info (P0.4)

    /// Publish the current track + playback rate to MPNowPlayingInfoCenter. The system
    /// extrapolates the progress bar from elapsed + rate, so we re-stamp both on every
    /// change (a stale rate is the #1 cause of a frozen system progress bar).
    private func refreshNowPlayingInfo() {
        guard let model else { return }
        let center = MPNowPlayingInfoCenter.default()

        // Clear the tile ONLY on stop or disconnect — never on pause. Staying populated
        // (with rate 0) while paused is what keeps us the Now-Playing app so the remote's
        // Play resumes us.
        if !isConnectionActive(model) || model.playbackStatus == .stopped {
            center.nowPlayingInfo = nil
            lastArtworkURL = nil
            lastArtwork = nil
            #if canImport(UIKit)
            lastArtworkImage = nil
            #endif
            return
        }

        // Nothing to publish yet (no metadata, never streamed): leave the tile untouched
        // rather than clobbering it.
        guard model.hasMetadata || model.streamActive else { return }

        var info: [String: Any] = [:]
        info[MPMediaItemPropertyTitle] = model.title ?? "SpinViz TV"
        if let artist = model.artist { info[MPMediaItemPropertyArtist] = artist }
        if let album = model.album { info[MPMediaItemPropertyAlbumTitle] = album }

        if let durMs = model.trackDurationMs, durMs > 0 {
            info[MPMediaItemPropertyPlaybackDuration] = Double(durMs) / 1000.0
        }
        if let progMs = model.trackProgressMs {
            info[MPNowPlayingInfoPropertyElapsedPlaybackTime] = Double(progMs) / 1000.0
        }
        info[MPNowPlayingInfoPropertyPlaybackRate] = (model.playbackStatus == .playing) ? 1.0 : 0.0

        // Artwork: the binary artwork@v1 cover is the real source (MA sends no URL), so
        // prefer it. Wrap it once per new UIImage and reuse. Fall back to the URL path
        // only when there's no binary cover (kept as a belt-and-braces fallback).
        #if canImport(UIKit)
        if let image = model.artworkImage {
            if image === lastArtworkImage, let art = lastArtwork {
                info[MPMediaItemPropertyArtwork] = art
            } else {
                let art = ArtworkStore.shared.mediaItemArtwork(from: image)
                lastArtworkImage = image
                lastArtwork = art
                lastArtworkURL = nil
                info[MPMediaItemPropertyArtwork] = art
            }
        } else if let artURL = model.artworkURL {
            if artURL == lastArtworkURL, let art = lastArtwork {
                info[MPMediaItemPropertyArtwork] = art
            } else {
                fetchArtwork(urlString: artURL)
            }
        } else {
            lastArtworkURL = nil
            lastArtwork = nil
            lastArtworkImage = nil
        }
        #else
        if let artURL = model.artworkURL {
            if artURL == lastArtworkURL, let art = lastArtwork {
                info[MPMediaItemPropertyArtwork] = art
            } else {
                fetchArtwork(urlString: artURL)
            }
        } else {
            lastArtworkURL = nil
            lastArtwork = nil
        }
        #endif

        center.nowPlayingInfo = info
    }

    private func fetchArtwork(urlString: String) {
        guard let url = URL(string: urlString) else { return }
        // Immediate hit path (already cached) keeps the tile from flashing.
        if let cached = ArtworkStore.shared.cachedImage(for: url) {
            applyArtwork(ArtworkStore.shared.mediaItemArtwork(from: cached), for: urlString)
            return
        }
        Task { [weak self] in
            guard let image = await ArtworkStore.shared.image(for: url) else { return }
            let artwork = ArtworkStore.shared.mediaItemArtwork(from: image)
            await MainActor.run { self?.applyArtwork(artwork, for: urlString) }
        }
    }

    private func applyArtwork(_ artwork: MPMediaItemArtwork, for urlString: String) {
        lastArtworkURL = urlString
        lastArtwork = artwork
        // Merge into the existing info so we don't clobber a newer track.
        guard model?.artworkURL == urlString else { return }
        let center = MPNowPlayingInfoCenter.default()
        var info = center.nowPlayingInfo ?? [:]
        info[MPMediaItemPropertyArtwork] = artwork
        center.nowPlayingInfo = info
    }
}
