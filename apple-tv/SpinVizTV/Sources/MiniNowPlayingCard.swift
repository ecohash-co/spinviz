// ABOUTME: The compact "mini now-playing" card that sits over the live visualizer during
// ABOUTME: playback — a small rounded scrim with album art + title/artist and a thin,
// ABOUTME: locally-ticking progress line. The collapsed form of the full HUD's now-playing
// ABOUTME: card, shown when the HUD is hidden so track info stays visible on a clean stage.
//
// Passive info only: never focusable and never hit-testing, so it can't steal the remote
// from the stage or the HUD. Mirrors the Android NowPlayingOverlay's feel (rounded ~0.6
// black scrim so text stays legible over bright preset frames; art + title + artist + a
// 3pt progress bar that extrapolates locally between the sparse server progress updates —
// see NowPlayingCard for the same anchoring math).

import SwiftUI

struct MiniNowPlayingCard: View {
    let model: ConnectionModel

    // Album art edge — small and unobtrusive, this rides over live visuals.
    private let artSize: CGFloat = 90
    // Fixed, compact width so the card reads as a small pane, not a panel.
    private let cardWidth: CGFloat = 380

    var body: some View {
        HStack(alignment: .center, spacing: 14) {
            artwork
                .frame(width: artSize, height: artSize)
                .clipShape(RoundedRectangle(cornerRadius: 12, style: .continuous))
                .overlay(
                    RoundedRectangle(cornerRadius: 12, style: .continuous)
                        .stroke(.white.opacity(0.14), lineWidth: 1)
                )
                .shadow(color: .black.opacity(0.5), radius: 10, y: 4)

            VStack(alignment: .leading, spacing: 6) {
                Text(model.title ?? "—")
                    .font(.system(size: 22, weight: .bold, design: .rounded))
                    .foregroundStyle(.white)
                    .lineLimit(1)
                    .truncationMode(.tail)

                Text(model.artist ?? "Unknown artist")
                    .font(.system(size: 16, weight: .medium))
                    .foregroundStyle(.white.opacity(0.6))
                    .lineLimit(1)
                    .truncationMode(.tail)

                progressLine
                    .padding(.top, 2)
            }
            .frame(maxWidth: .infinity, alignment: .leading)
        }
        .padding(14)
        .frame(width: cardWidth, alignment: .leading)
        // Take the natural (content) height — the parent proposes an unbounded height
        // (frame(maxHeight: .infinity) in ContentView); without this the card stretches
        // into a tall rectangle. (The old Spacer made it worse by filling that height.)
        .fixedSize(horizontal: false, vertical: true)
        .background(
            RoundedRectangle(cornerRadius: 16, style: .continuous)
                .fill(.black.opacity(0.6))
                .overlay(
                    RoundedRectangle(cornerRadius: 16, style: .continuous)
                        .stroke(.white.opacity(0.10), lineWidth: 1)
                )
        )
        // Passive info: don't let the card take focus or absorb remote taps.
        .allowsHitTesting(false)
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
                .font(.system(size: 30, weight: .light))
                .foregroundStyle(.white.opacity(0.35))
        }
    }

    // MARK: - Progress

    /// A 3pt capsule that ticks locally between the sparse server progress updates.
    /// Omitted entirely for live/radio (no duration) so the card stays clean.
    @ViewBuilder
    private var progressLine: some View {
        if (model.trackDurationMs ?? 0) > 0 {
            TimelineView(.periodic(from: .now, by: 1)) { context in
                let duration = model.trackDurationMs ?? 0
                let elapsed = liveElapsedMs(at: context.date) ?? 0
                let fraction = duration > 0
                    ? min(1, max(0, Double(elapsed) / Double(duration)))
                    : 0
                GeometryReader { geo in
                    ZStack(alignment: .leading) {
                        Capsule()
                            .fill(.white.opacity(0.18))
                        Capsule()
                            .fill(.white.opacity(0.9))
                            .frame(width: max(3, geo.size.width * fraction))
                    }
                }
                .frame(height: 3)
            }
            .frame(height: 3)
        }
    }

    // MARK: - Progress math

    /// Elapsed ms for the given render instant: the last server-reported progress plus the
    /// local wall-clock time since we received it, but only while playing (paused → hold the
    /// value). Clamped to the track duration. Same anchoring as NowPlayingCard.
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
}
