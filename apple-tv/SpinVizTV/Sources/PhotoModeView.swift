// ABOUTME: Aspect-fit (letterboxed) rustFrame photo slideshow for Art & Photos display mode.
// ABOUTME: Keeps burn-in Lissajous drift + long-idle dim from AmbientView.

import SwiftUI

/// Polls rustFrame `/frame/next`, crossfades images, and drifts slowly for burn-in safety.
struct PhotoModeView: View {
    let baseURL: String
    let channelID: String
    /// Crossfade seconds (Issue 5). 0 = hard cut.
    var transitionSeconds: Double = ServerConfig.transitionDuration.seconds
    /// Only poll while Art & Photos is the on-screen mode (the view stays
    /// mounted at opacity 0 for crossfade, but must not hit the network).
    var isActive: Bool = true

    @State private var currentURL: URL?
    @State private var nextURL: URL?
    @State private var showNext = false
    @State private var attribution = ""
    @State private var title = ""
    @State private var errorText: String?
    @State private var engagedAt = Date()
    @State private var pollTask: Task<Void, Never>?

    private var crossfadeAnimation: Animation {
        let s = max(0, transitionSeconds)
        return s <= 0 ? .linear(duration: 0) : .easeInOut(duration: s)
    }

    var body: some View {
        TimelineView(.animation(minimumInterval: 1.0 / 30.0, paused: !isActive)) { context in
            let t = context.date.timeIntervalSinceReferenceDate
            ZStack {
                Color.black.ignoresSafeArea()

                // Overlapping dual-layer fade — never drops to black between photos.
                ZStack {
                    photoLayer(url: currentURL)
                        .opacity(showNext ? 0 : 1)
                    photoLayer(url: nextURL)
                        .opacity(showNext ? 1 : 0)
                }
                .animation(crossfadeAnimation, value: showNext)
                .offset(lissajous(at: t))
                .opacity(context.date.timeIntervalSince(engagedAt) > 900 ? 0.85 : 1.0)
                .animation(.easeInOut(duration: 4), value:
                    context.date.timeIntervalSince(engagedAt) > 900)

                if !RustFrameClient.isConfigured(baseURL) {
                    Text("Set a photo server URL\nin Settings → Display mode")
                        .font(.system(size: 28, weight: .medium, design: .rounded))
                        .foregroundStyle(.white.opacity(0.7))
                        .multilineTextAlignment(.center)
                        .padding(40)
                } else if let err = errorText, currentURL == nil {
                    Text("Photos unavailable\n\(err)")
                        .font(.system(size: 28, weight: .medium, design: .rounded))
                        .foregroundStyle(.white.opacity(0.7))
                        .multilineTextAlignment(.center)
                        .padding(40)
                }

                let caption = [title, attribution]
                    .map { $0.trimmingCharacters(in: .whitespacesAndNewlines) }
                    .filter { !$0.isEmpty }
                    .joined(separator: " · ")
                if !caption.isEmpty {
                    Text(caption)
                        .font(.system(size: 22, weight: .medium, design: .rounded))
                        .foregroundStyle(.white.opacity(0.55))
                        .lineLimit(1)
                        .padding(.horizontal, 16)
                        .padding(.vertical, 10)
                        .background(.black.opacity(0.35), in: RoundedRectangle(cornerRadius: 10))
                        .frame(maxWidth: .infinity, maxHeight: .infinity, alignment: .bottomLeading)
                        .padding(48)
                        .offset(lissajous(at: t))
                }
            }
        }
        .onAppear {
            engagedAt = Date()
            if isActive { startPolling() }
        }
        .onChange(of: isActive) { _, on in
            if on { restart() } else {
                pollTask?.cancel()
                pollTask = nil
            }
        }
        .onChange(of: baseURL) { _, _ in if isActive { restart() } }
        .onChange(of: channelID) { _, _ in if isActive { restart() } }
        .onDisappear {
            pollTask?.cancel()
            pollTask = nil
        }
    }

    @ViewBuilder
    private func photoLayer(url: URL?) -> some View {
        if let url {
            AsyncImage(url: url) { phase in
                switch phase {
                case .success(let image):
                    // .fit, not .fill: rustFrame serves photos at native aspect
                    // (portrait, square, and landscape all come through unmodified —
                    // see RustFrameClient). .fill on a 16:9 canvas center-crops a
                    // portrait photo down to a sliver at ~2.5x zoom, which reads as
                    // "super zoomed in." Letterbox/pillarbox on the black background
                    // instead of cropping.
                    image
                        .resizable()
                        .aspectRatio(contentMode: .fit)
                        .frame(maxWidth: .infinity, maxHeight: .infinity)
                case .failure:
                    Color.black
                case .empty:
                    Color.black
                @unknown default:
                    Color.black
                }
            }
        } else {
            Color.black
        }
    }

    private func restart() {
        pollTask?.cancel()
        currentURL = nil
        nextURL = nil
        showNext = false
        errorText = nil
        startPolling()
    }

    private func startPolling() {
        guard RustFrameClient.isConfigured(baseURL) else {
            pollTask = nil
            errorText = nil
            return
        }
        pollTask = Task {
            while !Task.isCancelled {
                do {
                    let frame = try await RustFrameClient.fetchNext(
                        baseURL: baseURL,
                        channelID: channelID
                    )
                    guard let abs = frame.absoluteImageURL(base: baseURL) else {
                        throw RustFrameClient.ClientError.badURL
                    }
                    await MainActor.run {
                        errorText = nil
                        title = frame.title
                        attribution = frame.attribution
                        if currentURL == nil {
                            currentURL = abs
                            showNext = false
                        } else {
                            nextURL = abs
                            let fade = max(0, transitionSeconds)
                            withAnimation(fade <= 0 ? .linear(duration: 0) : .easeInOut(duration: fade)) {
                                showNext = true
                            }
                            // After crossfade, promote next → current (no black frame).
                            Task { @MainActor in
                                let ns = UInt64(max(0.05, fade) * 1_000_000_000)
                                try? await Task.sleep(nanoseconds: ns)
                                currentURL = abs
                                nextURL = nil
                                showNext = false
                            }
                        }
                    }
                    try await Task.sleep(nanoseconds: UInt64(frame.dwellSeconds) * 1_000_000_000)
                } catch {
                    if Task.isCancelled { break }
                    await MainActor.run {
                        errorText = error.localizedDescription
                    }
                    try? await Task.sleep(nanoseconds: 5_000_000_000)
                }
            }
        }
    }

    /// Slow Lissajous path (mirrors AmbientView / Android DreamService).
    private func lissajous(at t: TimeInterval) -> CGSize {
        let period: Double = 90
        let amp: Double = 18
        let x = amp * sin(2 * .pi * t / period)
        let y = amp * sin(2 * .pi * t / (period * 1.3))
        return CGSize(width: x, height: y)
    }
}
