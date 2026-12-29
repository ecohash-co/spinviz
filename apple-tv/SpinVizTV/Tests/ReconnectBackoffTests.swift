// ABOUTME: Tests for the automatic-reconnect exponential backoff policy —
// ABOUTME: doubling schedule, cap, gating, and reset semantics.

import XCTest

final class ReconnectBackoffTests: XCTestCase {
    private let t0 = Date(timeIntervalSinceReferenceDate: 1_000_000)

    func testAllowsFirstAttemptImmediately() {
        let backoff = ReconnectBackoff()
        XCTAssertTrue(backoff.allowsAttempt(at: t0))
        XCTAssertEqual(backoff.remainingHold(at: t0), 0)
        XCTAssertEqual(backoff.currentDelay, 0)
    }

    func testDoublingScheduleWithCap() {
        var backoff = ReconnectBackoff(baseDelay: 15, maxDelay: 300)
        let expected: [TimeInterval] = [15, 30, 60, 120, 240, 300, 300]
        for delay in expected {
            backoff.recordFailure(at: t0)
            XCTAssertEqual(backoff.currentDelay, delay)
        }
        XCTAssertEqual(backoff.consecutiveFailures, expected.count)
    }

    func testGatesUntilHoldExpires() {
        var backoff = ReconnectBackoff(baseDelay: 15, maxDelay: 300)
        backoff.recordFailure(at: t0)
        XCTAssertFalse(backoff.allowsAttempt(at: t0))
        XCTAssertFalse(backoff.allowsAttempt(at: t0.addingTimeInterval(14.9)))
        XCTAssertEqual(backoff.remainingHold(at: t0.addingTimeInterval(5)), 10, accuracy: 0.001)
        XCTAssertTrue(backoff.allowsAttempt(at: t0.addingTimeInterval(15)))
        XCTAssertEqual(backoff.remainingHold(at: t0.addingTimeInterval(20)), 0)
    }

    func testSecondFailureExtendsHold() {
        var backoff = ReconnectBackoff(baseDelay: 15, maxDelay: 300)
        backoff.recordFailure(at: t0)
        let t1 = t0.addingTimeInterval(16)
        backoff.recordFailure(at: t1)
        XCTAssertFalse(backoff.allowsAttempt(at: t1.addingTimeInterval(29)))
        XCTAssertTrue(backoff.allowsAttempt(at: t1.addingTimeInterval(30)))
    }

    func testResetClearsEverything() {
        var backoff = ReconnectBackoff(baseDelay: 15, maxDelay: 300)
        backoff.recordFailure(at: t0)
        backoff.recordFailure(at: t0)
        backoff.reset()
        XCTAssertEqual(backoff.consecutiveFailures, 0)
        XCTAssertTrue(backoff.allowsAttempt(at: t0))
        XCTAssertEqual(backoff.currentDelay, 0)
        // The schedule restarts from the base after a reset.
        backoff.recordFailure(at: t0)
        XCTAssertEqual(backoff.currentDelay, 15)
    }

    func testPathologicalFailureCountDoesNotOverflow() {
        var backoff = ReconnectBackoff(baseDelay: 15, maxDelay: 300)
        for _ in 0 ..< 10_000 { backoff.recordFailure(at: t0) }
        XCTAssertEqual(backoff.currentDelay, 300)
        XCTAssertFalse(backoff.allowsAttempt(at: t0))
        XCTAssertTrue(backoff.allowsAttempt(at: t0.addingTimeInterval(301)))
    }
}
