// ABOUTME: Pure timing/decision policies for connection discovery and automatic reconnect.
// ABOUTME: Foundation-only, unit-tested (compiled into SpinVizTVLogicTests).

import Foundation

/// Early-exit policy for one-shot mDNS server discovery.
///
/// Discovery used to drain for the full timeout (~9 s) even when MA answered
/// in ~100 ms. Return as soon as at least one server has been found, after a
/// short settle window so a second server on the same LAN can still appear,
/// with a hard ceiling so the no-server path does not hang longer than needed.
enum DiscoveryEarlyExitPolicy {
    /// How long to keep browsing after the first server appears.
    static let settle: TimeInterval = 0.5
    /// Maximum time to spend browsing even if nothing is found.
    static let ceiling: TimeInterval = 5.0

    /// Whether discovery should stop now.
    /// - Parameters:
    ///   - elapsed: Seconds since discovery started.
    ///   - foundAt: Seconds-since-start when the first server was seen, or nil.
    static func shouldFinish(
        elapsed: TimeInterval,
        foundAt: TimeInterval?,
        settle: TimeInterval = DiscoveryEarlyExitPolicy.settle,
        ceiling: TimeInterval = DiscoveryEarlyExitPolicy.ceiling
    ) -> Bool {
        if elapsed >= ceiling { return true }
        guard let foundAt else { return false }
        return elapsed - foundAt >= settle
    }
}

/// Decision policy for the foreground automatic reconnect loop.
struct AutoReconnectPolicy {
    /// Delay before the next automatic reconnect attempt, or nil when no
    /// automatic attempt should be scheduled (backgrounded or not failed).
    ///
    /// Uses the exponential backoff's current delay; a failure recorded with
    /// no backoff delay falls back to the base delay so the loop cannot spin.
    static func delay(
        foreground: Bool,
        statusIsFailed: Bool,
        backoff: ReconnectBackoff
    ) -> TimeInterval? {
        guard foreground, statusIsFailed else { return nil }
        return max(backoff.currentDelay, backoff.baseDelay)
    }
}
