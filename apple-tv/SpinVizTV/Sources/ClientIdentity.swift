// ABOUTME: Player naming for this Apple TV, plus the label used for this client's
// ABOUTME: Sendspin `client_id` in remote logs.
//
// The client id itself is no longer ours to mint: upstream SendspinKit derives `client_id`
// from a Curve25519 identity inside `SendspinDevice`, whose snapshot lives in the Keychain
// (see ConnectionModel.openDevice). That is strictly better than the old string id — the
// identity is durable across reinstalls, so Music Assistant keeps seeing the SAME player.
// aiosendspin re-applies the hello `name` on every handshake
// (server/client.py `_set_identity_from_hello`), so changing the player name in Settings
// renames the existing player instead of registering a duplicate.

import Foundation
#if canImport(UIKit)
import UIKit
#endif

enum ClientIdentity {
    /// UserDefaults key for the user-chosen player name ("" = use the default).
    static let playerNameKey = "spinviz.playerName"

    // MARK: - Client id label

    private static let idLock = NSLock()
    private nonisolated(unsafe) static var resolvedClientId = "—"

    /// Record the identity upstream opened for this launch. Called once the client is built.
    static func setResolvedClientId(_ id: String) {
        idLock.lock()
        resolvedClientId = id
        idLock.unlock()
    }

    /// The device identity's `client_id`, for log labels. "—" until the client exists.
    nonisolated static func clientIdLabel() -> String {
        idLock.lock()
        defer { idLock.unlock() }
        return resolvedClientId
    }

    // MARK: - Player name

    /// The user-chosen player name from Settings ("" = none; use the default).
    /// Changing the name never touches the client id, so MA renames this player
    /// in place rather than registering a new one.
    static var customPlayerName: String {
        get { UserDefaults.standard.string(forKey: playerNameKey) ?? "" }
        set { UserDefaults.standard.set(newValue, forKey: playerNameKey) }
    }

    /// The name to advertise in the Sendspin hello: the user's custom name when set,
    /// else a descriptive default derived from the device name.
    @MainActor
    static func effectivePlayerName() -> String {
        let custom = customPlayerName.trimmingCharacters(in: .whitespacesAndNewlines)
        if !custom.isEmpty { return custom }
        #if canImport(UIKit)
        return defaultPlayerName(deviceName: UIDevice.current.name)
        #else
        return defaultPlayerName(deviceName: nil)
        #endif
    }

    /// Derive a descriptive default from the device's user-assigned name, in Alex's
    /// preferred "Living Room SpinViz" shape:
    ///   "Living Room"       → "Living Room SpinViz"
    ///   "Alex's Apple TV" → "Alex's SpinViz"   (redundant "Apple TV" dropped)
    ///   "Apple TV" / "Apple TV 4K" / nil → "SpinViz Apple TV"
    /// NOTE: on tvOS 16+ `UIDevice.current.name` returns a GENERIC "Apple TV" unless the
    /// app holds the user-assigned-device-name entitlement — the generic fallback below
    /// is the expected path on real hardware until that entitlement is requested.
    static func defaultPlayerName(deviceName: String?) -> String {
        var name = (deviceName ?? "").trimmingCharacters(in: .whitespacesAndNewlines)
        // Drop a trailing "Apple TV[ 4K][ (3rd generation)]…" — it's redundant next to
        // "SpinViz" and it's the entire string for the privacy-generic name.
        if let range = name.range(of: "apple tv", options: [.caseInsensitive]) {
            name = String(name[..<range.lowerBound]).trimmingCharacters(in: .whitespacesAndNewlines)
        }
        guard !name.isEmpty else { return "SpinViz Apple TV" }
        return "\(name) SpinViz"
    }
}
