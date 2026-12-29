// ABOUTME: Pure socket-gating decision for the doorbell HA websocket (Issue 7).
// ABOUTME: No socket is ever opened when the feature is OFF or no token is stored.

import Foundation

/// Hard rule: the doorbell event bus may connect only when the user opted in
/// **and** a non-empty HA token is stored. Additional arming (URL, entities)
/// is layered on top by `DoorbellPrefs.isFeatureArmed`.
enum HaEventBusGate {
    /// `true` only when the feature is ON and `token` is non-blank after trim.
    static func shouldConnect(featureEnabled: Bool, token: String) -> Bool {
        featureEnabled && !token.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty
    }

    /// Decision `HaEventBus.start` takes *before* any socket is opened.
    enum StartDecision: Equatable, Sendable {
        /// Feature off or no token — must not open a socket; tear down if running.
        case refuse
        /// Already connected to this HA; leave the socket alone.
        case keep
        /// Open / restart the websocket.
        case connect
    }

    /// Pure start() prelude. `start` is wired exclusively through this so a
    /// disabled feature can never hard-code `featureEnabled: true`.
    static func decideStart(
        featureEnabled: Bool,
        token: String,
        running: Bool,
        sameEndpoint: Bool
    ) -> StartDecision {
        guard shouldConnect(featureEnabled: featureEnabled, token: token) else {
            return .refuse
        }
        if running && sameEndpoint { return .keep }
        return .connect
    }

    /// `http(s)://host` → `ws(s)://host/api/websocket`. Nil if the base cannot be mapped.
    static func websocketURL(from base: URL) -> URL? {
        var s = base.absoluteString
        if s.hasSuffix("/") { s.removeLast() }
        if s.hasPrefix("https://") {
            s = "wss://" + s.dropFirst("https://".count)
        } else if s.hasPrefix("http://") {
            s = "ws://" + s.dropFirst("http://".count)
        }
        return URL(string: s + "/api/websocket")
    }
}
