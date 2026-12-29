// ABOUTME: App-layer local PCM duck math + serial apply (Issue 7). Last requested
// ABOUTME: factor always wins so restore cannot be overtaken by a stale duck Task.

import Foundation

/// Compose a local-only volume duck so a server volume change during the overlay
/// does not clobber the duck, and dismiss restores exactly.
enum LocalAudioDuck {
    static let unchangedEpsilon: Float = 0.0001

    /// Linear gain in 0…1. `serverVolume` is the last unducked player volume
    /// (also 0…1). `duckFactor` is Light/Medium/Heavy (or 1 to restore).
    static func effectiveVolume(serverVolume: Float, duckFactor: Float) -> Float {
        let server = min(1, max(0, serverVolume))
        let duck = min(1, max(0, duckFactor))
        return server * duck
    }

    /// Restore uses the unducked player volume *exactly* (not a recomputed product).
    static func volumeToApply(serverVolume: Float, duckFactor: Float) -> Float {
        let server = min(1, max(0, serverVolume))
        let duck = min(1, max(0, duckFactor))
        if duck >= 0.999 { return server }
        return server * duck
    }

    /// Skip `setVolume` when the effective gain has not changed.
    static func shouldApply(effective: Float, lastApplied: Float?, epsilon: Float = unchangedEpsilon) -> Bool {
        guard let lastApplied else { return true }
        return abs(effective - lastApplied) >= epsilon
    }

    /// `true` when an inbound server volume matches the last value we applied —
    /// typically the echo of our own `setVolume` via client/state.
    static func isEcho(inbound: Float, lastAppliedEffective: Float, epsilon: Float = 0.005) -> Bool {
        abs(inbound - lastAppliedEffective) < epsilon
    }
}

/// Serializes duck/unduck applies. Rapid `set(0.25)` then `clear()` always ends
/// at factor 1 and `setVolume(playerVolumeLinear)` — never a leftover ducked apply.
actor LocalAudioDuckSerial {
    private(set) var requestedFactor: Float = 1
    private(set) var lastAppliedEffective: Float?
    private var serverVolume: Float = 1
    private var draining = false

    /// Record the latest factor and drain applies on this actor so the last
    /// request wins. `apply` is the client `setVolume` hop (may echo to HA —
    /// see ISSUE-7 follow-up); we skip it when the effective value is unchanged.
    func request(
        factor: Float,
        serverVolume: Float,
        apply: @Sendable (Float) async -> Void
    ) async {
        requestedFactor = min(1, max(0, factor))
        self.serverVolume = min(1, max(0, serverVolume))
        guard !draining else { return }
        draining = true
        defer { draining = false }
        while true {
            let factor = requestedFactor
            let server = self.serverVolume
            let target = LocalAudioDuck.volumeToApply(serverVolume: server, duckFactor: factor)
            if LocalAudioDuck.shouldApply(effective: target, lastApplied: lastAppliedEffective) {
                await apply(target)
                lastAppliedEffective = target
            }
            if requestedFactor == factor, self.serverVolume == server { break }
        }
    }
}
