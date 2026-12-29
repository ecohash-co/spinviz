// ABOUTME: Full-screen dim + announcement + live camera overlay (Issue 7).
// ABOUTME: HA camera_proxy — MJPEG first, else ~1 Hz snapshot. Menu/Back dismisses.

import SwiftUI
#if canImport(UIKit)
import UIKit
#endif

/// Full-screen dim + title + camera feed over either display mode.
struct DoorbellOverlay: View {
    let state: DoorbellOverlayCoordinator.UiState
    let haBaseURL: URL?
    let haToken: String
    var liveRefresh: Bool = true
    var onDismiss: () -> Void

    var body: some View {
        ZStack {
            Color.black.opacity(0.80)
                .ignoresSafeArea()

            VStack(spacing: 20) {
                Text(state.title.isEmpty ? "Doorbell" : state.title)
                    .font(.system(size: 42, weight: .bold, design: .rounded))
                    .foregroundStyle(.white)
                    .multilineTextAlignment(.center)

                if !state.subtitle.isEmpty {
                    Text(state.subtitle)
                        .font(.title3)
                        .foregroundStyle(.white.opacity(0.65))
                }

                cameraSurface
                    .frame(maxWidth: 960)
                    .aspectRatio(16 / 9, contentMode: .fit)
                    .clipShape(RoundedRectangle(cornerRadius: 16, style: .continuous))
                    .shadow(color: .black.opacity(0.5), radius: 18, y: 8)

                Text("Menu to dismiss")
                    .font(.callout)
                    .foregroundStyle(.white.opacity(0.5))
                    .padding(.top, 4)
            }
            .padding(80)
        }
        .opacity(state.phase == .dismissing ? 0.0 : 1.0)
        .animation(
            .easeInOut(duration: fadeSeconds),
            value: state.phase
        )
        .onExitCommand(perform: onDismiss)
    }

    private var fadeSeconds: Double {
        switch state.phase {
        case .announcing:
            return Double(DoorbellOverlayCoordinator.announceMs) / 1000.0
        case .dismissing:
            return Double(DoorbellOverlayCoordinator.dismissMs) / 1000.0
        default:
            return 0.2
        }
    }

    @ViewBuilder
    private var cameraSurface: some View {
        let camera = state.cameraEntity
        if !camera.isEmpty, let base = haBaseURL, !haToken.isEmpty {
            CameraProxyVideo(
                baseURL: base,
                token: haToken,
                cameraEntity: camera,
                active: liveRefresh && state.phase != .dismissing
            )
        } else {
            ZStack {
                Color.white.opacity(0.08)
                Text("No camera configured")
                    .font(.title2)
                    .foregroundStyle(.white.opacity(0.6))
            }
        }
    }
}

/// HA camera_proxy video surface: MJPEG when the server streams multipart,
/// otherwise ~1 Hz JPEG poll (short clip of the ring window).
private struct CameraProxyVideo: View {
    let baseURL: URL
    let token: String
    let cameraEntity: String
    let active: Bool

    @State private var jpeg: Data?
    @State private var modeLabel: String?
    @State private var error: String?
    @State private var feed: HaCameraProxyFeed?

    var body: some View {
        ZStack {
            Color.white.opacity(0.08)
            if let jpeg, let image = decoded(jpeg) {
                Image(uiImage: image)
                    .resizable()
                    .scaledToFill()
                    .clipped()
                if let modeLabel {
                    Text(modeLabel)
                        .font(.caption.weight(.semibold))
                        .foregroundStyle(.white)
                        .padding(.horizontal, 10)
                        .padding(.vertical, 5)
                        .background(Capsule().fill(.black.opacity(0.6)))
                        .frame(maxWidth: .infinity, maxHeight: .infinity, alignment: .topTrailing)
                        .padding(12)
                }
            } else {
                Text(error != nil ? "Camera unavailable" : "Loading camera…")
                    .font(.title2)
                    .foregroundStyle(.white.opacity(0.6))
            }
        }
        .onChange(of: active) { _, nowActive in
            if nowActive { startFeed() } else { stopFeed() }
        }
        .onChange(of: cameraEntity) { _, _ in
            if active { startFeed() }
        }
        .onAppear { if active { startFeed() } }
        .onDisappear { stopFeed() }
    }

    private func startFeed() {
        stopFeed()
        let next = HaCameraProxyFeed(
            onFrame: { data in
                jpeg = data
                error = nil
            },
            onStatus: { status in
                switch status.mode {
                case .mjpeg: modeLabel = "Live"
                case .snapshot: modeLabel = "Live · 1 fps"
                case .idle: modeLabel = nil
                }
            },
            onError: { msg in
                if jpeg == nil { error = msg }
            }
        )
        feed = next
        next.start(baseURL: baseURL, token: token, cameraEntity: cameraEntity)
    }

    private func stopFeed() {
        feed?.stop()
        feed = nil
    }

    #if canImport(UIKit)
    private func decoded(_ data: Data) -> UIImage? { UIImage(data: data) }
    #else
    private func decoded(_ data: Data) -> UIImage? { nil }
    #endif
}
