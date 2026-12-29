// ABOUTME: Pure exponential-backoff policy for automatic reconnect attempts.
// ABOUTME: Gates only automatic retries; manual retries reset it. Foundation-only, unit-tested.

import Foundation

/// Exponential backoff for *automatic* reconnect attempts after a failed
/// discovery/connect cycle.
///
/// Without this, every foreground flap re-ran the full discover+connect cycle
/// (~16 s of churn through the audio pipeline) forever while no server was
/// reachable. With it, automatic attempts space out 15s → 30s → 60s → 120s →
/// 240s → capped 300s. A user-initiated retry (Retry button, saving a server
/// address) resets the policy and connects immediately, as does any success.
struct ReconnectBackoff {
    /// Delay after the first failure; doubles per consecutive failure.
    let baseDelay: TimeInterval
    /// Ceiling for the doubling.
    let maxDelay: TimeInterval

    private(set) var consecutiveFailures = 0
    private(set) var nextAllowedAt: Date?

    init(baseDelay: TimeInterval = 15, maxDelay: TimeInterval = 300) {
        self.baseDelay = baseDelay
        self.maxDelay = maxDelay
    }

    /// The hold applied after the most recent failure (0 when none recorded).
    var currentDelay: TimeInterval {
        guard consecutiveFailures > 0 else { return 0 }
        let doublings = min(consecutiveFailures - 1, 62) // avoid FP overflow on pathological counts
        return min(maxDelay, baseDelay * pow(2, Double(doublings)))
    }

    /// Record a failed automatic connect cycle: the next automatic attempt is
    /// held off by the (doubled) delay.
    mutating func recordFailure(at now: Date = Date()) {
        consecutiveFailures += 1
        nextAllowedAt = now.addingTimeInterval(currentDelay)
    }

    /// Success or a manual retry clears all holds.
    mutating func reset() {
        consecutiveFailures = 0
        nextAllowedAt = nil
    }

    /// Whether an automatic attempt may run now.
    func allowsAttempt(at now: Date = Date()) -> Bool {
        guard let nextAllowedAt else { return true }
        return now >= nextAllowedAt
    }

    /// Seconds until the next automatic attempt is allowed (0 when allowed now).
    func remainingHold(at now: Date = Date()) -> TimeInterval {
        guard let nextAllowedAt else { return 0 }
        return max(0, nextAllowedAt.timeIntervalSince(now))
    }
}
