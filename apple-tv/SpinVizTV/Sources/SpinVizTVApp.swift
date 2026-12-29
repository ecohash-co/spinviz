// ABOUTME: SwiftUI @main entry point for the SpinViz tvOS app.
// ABOUTME: Owns the ConnectionModel and kicks off discovery/connect on launch.

import SwiftUI

@main
struct SpinVizTVApp: App {
    @State private var model = ConnectionModel()
    /// Owns AVAudioSession + system Now Playing + remote commands; a pure observer of
    /// `model`. Held here so it lives for the app's lifetime.
    @State private var nowPlaying = NowPlayingCoordinator()
    @Environment(\.scenePhase) private var scenePhase

    var body: some Scene {
        WindowGroup {
            ContentView(model: model)
                .task {
                    // Touch the shared logger early so it initializes (and emits its
                    // "online" line) at launch, before the first connection attempt.
                    _ = RemoteLog.shared.isEnabled
                    VibeLibrary.preload()
                    MainStallWatchdog.start()
                    RemoteLog.shared.log("app launch — starting discovery/connect", level: "info", category: "lifecycle")
                    // Configure system Now Playing / remote / audio session before the
                    // first stream so the Siri Remote + Control Center work immediately.
                    nowPlaying.attach(to: model)
                    await model.startAndConnect()
                }
        }
        // App lifecycle — THE PRIORITY for the background-drop investigation. Every
        // scenePhase transition is timestamped and shipped so we can correlate the
        // Music Assistant connection drop with tvOS suspending the app when the user
        // navigates away.
        .onChange(of: scenePhase) { oldPhase, newPhase in
            RemoteLog.shared.log(
                "scenePhase \(Self.phaseName(oldPhase)) -> \(Self.phaseName(newPhase))",
                level: "info",
                category: "lifecycle"
            )
            // Returning to the foreground: if tvOS suspended us long enough to tear
            // down the Music Assistant WebSocket, re-establish it. Idempotent — a
            // healthy connection is left untouched (see reconnectOnForegroundIfNeeded).
            model.setSceneActive(newPhase == .active)
            if newPhase == .active {
                Task { await model.reconnectOnForegroundIfNeeded() }
            }
        }
    }

    private static func phaseName(_ phase: ScenePhase) -> String {
        switch phase {
        case .active: return "active"
        case .inactive: return "inactive"
        case .background: return "background"
        @unknown default: return "unknown"
        }
    }
}
