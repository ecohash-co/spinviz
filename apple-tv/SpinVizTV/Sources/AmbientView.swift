// ABOUTME: The idle "ambient" now-playing card — a dim album-art + title/artist/progress
// ABOUTME: display over black that engages after a long idle while playing (tvOS screensaver
// ABOUTME: parity for foreground SpinViz; see docs/tvos-screensaver-nowplaying-research.md §3d).
//
// Since tvOS has no screensaver-extension API and won't reliably show the system Now Playing
// screen over a foreground app, SpinViz owns the idle experience itself: suppress the system
// screensaver (idle timer, wired in ContentView) and, after N idle minutes, fade the visualizer
// into this card. Any Siri-Remote press exits back to the visualizer (via OverlayModel).
//
// Burn-in guard (mirrors the Android SendspinDreamService): the whole card drifts on a slow
// ~90 s Lissajous path, overall luminance is dimmed (art ≤ 80% opacity, text ≤ 90% white), no
// full-white static pixels, and a very slow Ken Burns zoom keeps the art from resting.

import SwiftUI

struct AmbientView: View {
    let model: ConnectionModel

    /// When the card engaged — drives the long-idle brightness step-down.
    @State private var engagedAt = Date()

    var body: some View {
        // A slow shared clock drives both the drift and the Ken Burns zoom.
        TimelineView(.animation(minimumInterval: 1.0 / 30.0, paused: false)) { context in
            let t = context.date.timeIntervalSinceReferenceDate
            ZStack {
                Color.black.ignoresSafeArea()
                card(at: t)
                    .offset(lissajous(at: t))
                    // Long-idle step-down: after 15 min, ease the whole card to 85%
                    // brightness — subtle extra burn-in margin, same look otherwise.
                    .opacity(context.date.timeIntervalSince(engagedAt) > 900 ? 0.85 : 1.0)
                    .animation(.easeInOut(duration: 4), value:
                        context.date.timeIntervalSince(engagedAt) > 900)
            }
        }
        .onAppear { engagedAt = Date() }
        .transition(.opacity)
    }

    // MARK: - Card

    @ViewBuilder
    private func card(at t: TimeInterval) -> some View {
        if model.hasMetadata {
            VStack(spacing: 28) {
                artwork(at: t)
                    .frame(width: 400, height: 400)
                    .clipShape(RoundedRectangle(cornerRadius: 24, style: .continuous))
                    .overlay(
                        RoundedRectangle(cornerRadius: 24, style: .continuous)
                            .stroke(.white.opacity(0.10), lineWidth: 1)
                    )
                    .shadow(color: .black.opacity(0.6), radius: 30, y: 12)
                    .opacity(0.80) // dim: no full-brightness art

                VStack(spacing: 10) {
                    Text(model.title ?? "—")
                        .font(.system(size: 42, weight: .bold, design: .rounded))
                        .foregroundStyle(.white.opacity(0.90))
                        .lineLimit(1)
                        .truncationMode(.tail)
                    Text(model.artist ?? "Unknown artist")
                        .font(.system(size: 30, weight: .medium, design: .rounded))
                        .foregroundStyle(.white.opacity(0.62))
                        .lineLimit(1)
                }

                progressBar
                    .frame(width: 400)

                hint
            }
            .frame(maxWidth: 700)
        } else {
            // No-metadata fallback: a dim wordmark (Android Dream parity).
            VStack(spacing: 24) {
                Text("SpinViz")
                    .font(.system(size: 64, weight: .bold, design: .rounded))
                    .foregroundStyle(.white.opacity(0.40))
                hint
            }
        }
    }

    /// Discoverability: ambient engages silently after idle, so say how to get back.
    /// Dim and inside the drifting card (no static full-bright pixels — burn-in guard).
    private var hint: some View {
        Text("Press any button for visuals")
            .font(.system(size: 22, weight: .medium, design: .rounded))
            .foregroundStyle(.white.opacity(0.30))
            .padding(.top, 8)
    }

    @ViewBuilder
    private func artwork(at t: TimeInterval) -> some View {
        #if canImport(UIKit)
        if let image = model.artworkImage {
            Image(uiImage: image)
                .resizable()
                .aspectRatio(contentMode: .fill)
                .scaleEffect(kenBurns(at: t))
        } else {
            placeholder
        }
        #else
        placeholder
        #endif
    }

    private var placeholder: some View {
        ZStack {
            LinearGradient(
                colors: [.white.opacity(0.10), .white.opacity(0.03)],
                startPoint: .topLeading, endPoint: .bottomTrailing
            )
            Image(systemName: "music.note")
                .font(.system(size: 90, weight: .light))
                .foregroundStyle(.white.opacity(0.30))
        }
    }

    // MARK: - Progress (dim, locally interpolated like NowPlayingCard)

    private var progressBar: some View {
        TimelineView(.periodic(from: .now, by: 1)) { context in
            let elapsed = liveElapsedMs(at: context.date)
            let duration = model.trackDurationMs ?? 0
            Group {
                if duration > 0, let elapsed {
                    GeometryReader { geo in
                        ZStack(alignment: .leading) {
                            Capsule().fill(.white.opacity(0.12))
                            Capsule().fill(.white.opacity(0.55))
                                .frame(width: max(4, geo.size.width * min(1, max(0, Double(elapsed) / Double(duration)))))
                        }
                    }
                    .frame(height: 6)
                } else {
                    Color.clear.frame(height: 6)
                }
            }
        }
    }

    // MARK: - Motion

    /// Slow Lissajous drift of the WHOLE card, ~90 s period. Amplitude ±64/±44 pt — big
    /// enough that every text glyph, the progress bar, and the art edges fully leave their
    /// previous pixels over a cycle, slow enough (< 1 pt/frame) to be imperceptible at a
    /// glance. The incommensurate 0.7 y-frequency keeps the path from retracing itself.
    private func lissajous(at t: TimeInterval) -> CGSize {
        let phi = t * (2 * .pi / 90.0)
        return CGSize(width: sin(phi) * 64, height: cos(0.7 * phi) * 44)
    }

    /// Very slow Ken Burns: 1.0 → 1.05 over ~30 s, ping-ponging, so the art never rests.
    private func kenBurns(at t: TimeInterval) -> CGFloat {
        let phase = (sin(t * (2 * .pi / 60.0)) + 1) / 2 // 0…1 over 60 s
        return 1.0 + 0.05 * phase
    }

    // MARK: - Progress math (mirrors NowPlayingCard)

    private func liveElapsedMs(at date: Date) -> Int? {
        guard let base = model.trackProgressMs else { return nil }
        guard model.playbackStatus == .playing, let anchor = model.progressAnchor else { return base }
        let deltaMs = Int(date.timeIntervalSince(anchor) * 1000)
        let extrapolated = base + max(0, deltaMs)
        if let dur = model.trackDurationMs, dur > 0 { return min(extrapolated, dur) }
        return extrapolated
    }
}
