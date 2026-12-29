// ABOUTME: Tests for discovery early-exit timing and foreground auto-reconnect policy.

import XCTest

final class ConnectionPoliciesTests: XCTestCase {
    // MARK: - DiscoveryEarlyExitPolicy

    func testDiscoveryDoesNotFinishBeforeFirstServer() {
        XCTAssertFalse(DiscoveryEarlyExitPolicy.shouldFinish(elapsed: 1.0, foundAt: nil))
        XCTAssertFalse(DiscoveryEarlyExitPolicy.shouldFinish(elapsed: 4.9, foundAt: nil))
    }

    func testDiscoveryFinishesAtCeilingWithNoServer() {
        XCTAssertTrue(DiscoveryEarlyExitPolicy.shouldFinish(elapsed: 5.0, foundAt: nil))
        XCTAssertTrue(DiscoveryEarlyExitPolicy.shouldFinish(elapsed: 6.0, foundAt: nil))
    }

    func testDiscoverySettlesAfterFirstServer() {
        // Found at 0.1s; settle is 0.5s → finishes at ~0.6s, well before ceiling.
        XCTAssertFalse(DiscoveryEarlyExitPolicy.shouldFinish(elapsed: 0.4, foundAt: 0.1))
        XCTAssertTrue(DiscoveryEarlyExitPolicy.shouldFinish(elapsed: 0.6, foundAt: 0.1))
    }

    func testDiscoverySettleIsClampedByCeiling() {
        // Found at 4.9s: ceiling wins immediately.
        XCTAssertTrue(DiscoveryEarlyExitPolicy.shouldFinish(elapsed: 5.0, foundAt: 4.9))
    }

    // MARK: - AutoReconnectPolicy

    func testAutoReconnectNotScheduledWhenBackgrounded() {
        var backoff = ReconnectBackoff()
        backoff.recordFailure()
        XCTAssertNil(AutoReconnectPolicy.delay(foreground: false, statusIsFailed: true, backoff: backoff))
    }

    func testAutoReconnectNotScheduledWhenHealthy() {
        var backoff = ReconnectBackoff()
        backoff.recordFailure()
        XCTAssertNil(AutoReconnectPolicy.delay(foreground: true, statusIsFailed: false, backoff: backoff))
    }

    func testAutoReconnectUsesBackoffCurrentDelay() {
        var backoff = ReconnectBackoff(baseDelay: 15, maxDelay: 300)
        backoff.recordFailure()
        XCTAssertEqual(AutoReconnectPolicy.delay(foreground: true, statusIsFailed: true, backoff: backoff), 15)
        backoff.recordFailure()
        XCTAssertEqual(AutoReconnectPolicy.delay(foreground: true, statusIsFailed: true, backoff: backoff), 30)
    }

    func testAutoReconnectNeverSpinsWithZeroDelay() {
        // A failed status with no recorded failure falls back to the base delay.
        let backoff = ReconnectBackoff(baseDelay: 15, maxDelay: 300)
        XCTAssertEqual(AutoReconnectPolicy.delay(foreground: true, statusIsFailed: true, backoff: backoff), 15)
    }
}
