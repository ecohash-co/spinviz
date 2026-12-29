// ABOUTME: The on-screen now-playing card for the tvOS HUD — album art (from the
// ABOUTME: binary artwork@v1 channel), title/album/artist, and a locally-ticking
// ABOUTME: progress bar. Idle placeholder when there's no metadata yet.
//
// MA only pushes progress on a state change (play/pause/seek/track change), so the
// bar can't just read `trackProgressMs` — it would freeze between updates. Instead we
// extrapolate from the last server value plus the wall-clock elapsed since we received
// it (`progressAnchor`), advanced once a second by a TimelineView. Extrapolation is
// gated on `.playing`, so a paused card shows a fixed elapsed time (no drift).

import SwiftUI

struct NowPlayingCard: View {
    let model: ConnectionModel

    var body: some View {
        Group {
            if model.hasMetadata {
                populatedCard
            } else {
                idleCard
            }
        }
        .frame(maxWidth: .infinity, alignment: .leading)
    }

    // MARK: - Populated

    private var populatedCard: some View {
        HStack(alignment: .top, spacing: 24) {
            artwork
                .frame(width: 148, height: 148)
                .clipShape(RoundedRectangle(cornerRadius: 16, style: .continuous))
                .overlay(
                    RoundedRectangle(cornerRadius: 16, style: .continuous)
                        .stroke(.white.opacity(0.14), lineWidth: 1)
                )
                .shadow(color: .black.opacity(0.5), radius: 14, y: 6)

            VStack(alignment: .leading, spacing: 6) {
                HStack(spacing: 10) {
                    Text(model.title ?? "—")
                        .font(.system(size: 28, weight: .bold, design: .rounded))
                        .foregroundStyle(.white)
                        .lineLimit(1)
                        .truncationMode(.tail)
                    if model.playbackStatus == .paused {
                        pausedBadge
                    }
                    if model.shuffleEnabled {
                        modeBadge(systemImage: "shuffle", label: "Shuffle")
                    }
                    if model.repeatIsActive {
                        modeBadge(systemImage: model.repeatSystemImage, label: model.repeatLabel)
                    }
                }

                if let album = model.album {
                    Text(album)
                        .font(.title3.weight(.medium))
                        .foregroundStyle(.white.opacity(0.8))
                        .lineLimit(1)
                }
                Text(model.artist ?? "Unknown artist")
                    .font(.title3)
                    .foregroundStyle(.white.opacity(0.6))
                    .lineLimit(1)

                Spacer(minLength: 8)

                progressSection
            }
            .frame(maxWidth: .infinity, alignment: .leading)
        }
    }

    // MARK: - Artwork

    @ViewBuilder
    private var artwork: some View {
        #if canImport(UIKit)
        if let image = model.artworkImage {
            Image(uiImage: image)
                .resizable()
                .aspectRatio(contentMode: .fill)
        } else {
            artworkPlaceholder
        }
        #else
        artworkPlaceholder
        #endif
    }

    private var artworkPlaceholder: some View {
        ZStack {
            LinearGradient(
                colors: [.white.opacity(0.12), .white.opacity(0.04)],
                startPoint: .topLeading, endPoint: .bottomTrailing
            )
            Image(systemName: "music.note")
                .font(.system(size: 56, weight: .light))
                .foregroundStyle(.white.opacity(0.35))
        }
    }

    // MARK: - Progress

    private var progressSection: some View {
        // Tick once a second so the bar advances between the sparse server updates.
        TimelineView(.periodic(from: .now, by: 1)) { context in
            let elapsed = liveElapsedMs(at: context.date)
            let duration = model.trackDurationMs ?? 0
            VStack(alignment: .leading, spacing: 6) {
                if duration > 0, let elapsed {
                    progressBar(fraction: min(1, max(0, Double(elapsed) / Double(duration))))
                    HStack {
                        Text(formatMs(elapsed))
                        Spacer()
                        Text(formatMs(duration))
                    }
                    .font(.caption.monospacedDigit())
                    .foregroundStyle(.white.opacity(0.55))
                } else if let elapsed {
                    // Live / radio stream (no duration): just show elapsed time.
                    Text("LIVE · \(formatMs(elapsed))")
                        .font(.caption.monospacedDigit())
                        .foregroundStyle(.white.opacity(0.55))
                } else {
                    Text("LIVE")
                        .font(.caption.weight(.semibold))
                        .foregroundStyle(.white.opacity(0.55))
                }
            }
        }
    }

    private func progressBar(fraction: Double) -> some View {
        GeometryReader { geo in
            ZStack(alignment: .leading) {
                Capsule()
                    .fill(.white.opacity(0.18))
                Capsule()
                    .fill(.white.opacity(0.9))
                    .frame(width: max(6, geo.size.width * fraction))
            }
        }
        .frame(height: 8)
    }

    // MARK: - Idle

    private var idleCard: some View {
        HStack(alignment: .center, spacing: 24) {
            artworkPlaceholder
                .frame(width: 148, height: 148)
                .clipShape(RoundedRectangle(cornerRadius: 16, style: .continuous))
                .overlay(
                    RoundedRectangle(cornerRadius: 16, style: .continuous)
                        .stroke(.white.opacity(0.14), lineWidth: 1)
                )
            VStack(alignment: .leading, spacing: 8) {
                Text("Nothing playing")
                    .font(.system(size: 26, weight: .bold, design: .rounded))
                    .foregroundStyle(.white.opacity(0.85))
                Text("Waiting for Music Assistant…")
                    .font(.title3)
                    .foregroundStyle(.white.opacity(0.5))
            }
            Spacer(minLength: 0)
        }
    }

    // MARK: - Bits

    private var pausedBadge: some View {
        HStack(spacing: 6) {
            Image(systemName: "pause.fill")
            Text("Paused")
        }
        .font(.caption.weight(.semibold))
        .foregroundStyle(.white.opacity(0.85))
        .padding(.horizontal, 12)
        .padding(.vertical, 5)
        .background(Capsule().fill(.white.opacity(0.16)))
    }

    /// A compact icon+label pill for an active playback mode (shuffle / repeat), mirroring the
    /// authoritative controller state. Shown only when the mode is active.
    private func modeBadge(systemImage: String, label: String) -> some View {
        HStack(spacing: 6) {
            Image(systemName: systemImage)
            Text(label)
        }
        .font(.caption.weight(.semibold))
        .foregroundStyle(.white.opacity(0.85))
        .padding(.horizontal, 12)
        .padding(.vertical, 5)
        .background(Capsule().fill(.white.opacity(0.16)))
    }

    // MARK: - Progress math

    /// Elapsed ms for the given render instant: the last server-reported progress plus
    /// the local wall-clock time since we received it, but only while playing (paused →
    /// hold the value). Clamped to the track duration.
    private func liveElapsedMs(at date: Date) -> Int? {
        guard let base = model.trackProgressMs else { return nil }
        guard model.playbackStatus == .playing, let anchor = model.progressAnchor else {
            return base
        }
        let deltaMs = Int(date.timeIntervalSince(anchor) * 1000)
        let extrapolated = base + max(0, deltaMs)
        if let dur = model.trackDurationMs, dur > 0 { return min(extrapolated, dur) }
        return extrapolated
    }

    private func formatMs(_ ms: Int) -> String {
        let totalSeconds = max(0, ms / 1000)
        let minutes = totalSeconds / 60
        let seconds = totalSeconds % 60
        return String(format: "%d:%02d", minutes, seconds)
    }
}
