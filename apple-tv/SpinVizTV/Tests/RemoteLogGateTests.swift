// ABOUTME: RemoteLog enablement gate (fail-closed; TestFlight needs explicit opt-in so
// ABOUTME: App Review devices, which also carry a sandbox receipt, never ship logs).

import XCTest

final class RemoteLogGateTests: XCTestCase {
    // MARK: - shouldEnable

    func testDebugBuildAlwaysEnabled() {
        for receipt in [nil, "receipt", "sandboxReceipt"] as [String?] {
            for optIn in [false, true] {
                XCTAssertTrue(RemoteLog.shouldEnable(debugBuild: true, receiptName: receipt, optIn: optIn))
            }
        }
    }

    func testSandboxReceiptWithoutOptInIsDisabled() {
        // App Review installs carry a sandbox receipt and never opt in.
        XCTAssertFalse(RemoteLog.shouldEnable(debugBuild: false, receiptName: "sandboxReceipt", optIn: false))
    }

    func testSandboxReceiptWithOptInIsEnabled() {
        XCTAssertTrue(RemoteLog.shouldEnable(debugBuild: false, receiptName: "sandboxReceipt", optIn: true))
    }

    func testAppStoreReceiptNeverEnabledEvenWithOptIn() {
        XCTAssertFalse(RemoteLog.shouldEnable(debugBuild: false, receiptName: "receipt", optIn: false))
        XCTAssertFalse(RemoteLog.shouldEnable(debugBuild: false, receiptName: "receipt", optIn: true))
    }

    func testNilReceiptFailsClosed() {
        XCTAssertFalse(RemoteLog.shouldEnable(debugBuild: false, receiptName: nil, optIn: false))
        XCTAssertFalse(RemoteLog.shouldEnable(debugBuild: false, receiptName: nil, optIn: true))
    }

    func testUnknownReceiptFailsClosed() {
        XCTAssertFalse(RemoteLog.shouldEnable(debugBuild: false, receiptName: "SandboxReceipt", optIn: true))
        XCTAssertFalse(RemoteLog.shouldEnable(debugBuild: false, receiptName: "", optIn: true))
    }

    // MARK: - Opt-in persistence

    func testOptInDefaultsOffAndToggles() {
        let suite = "RemoteLogGateTests.\(UUID().uuidString)"
        let defaults = UserDefaults(suiteName: suite)!
        defer { defaults.removePersistentDomain(forName: suite) }

        XCTAssertFalse(defaults.bool(forKey: RemoteLog.devLoggingOptInKey), "opt-in must default OFF")
        XCTAssertTrue(RemoteLog.toggleDevLoggingOptIn(defaults: defaults))
        XCTAssertTrue(defaults.bool(forKey: RemoteLog.devLoggingOptInKey))
        XCTAssertFalse(RemoteLog.toggleDevLoggingOptIn(defaults: defaults))
        XCTAssertFalse(defaults.bool(forKey: RemoteLog.devLoggingOptInKey))
    }

    // MARK: - Hidden 7-click counter

    func testSevenQuickClicksFireOnce() {
        var counter = DevLoggingClickCounter()
        let t0 = Date(timeIntervalSince1970: 1_000)
        for i in 0..<6 {
            XCTAssertFalse(counter.registerClick(at: t0.addingTimeInterval(Double(i) * 0.5)))
        }
        XCTAssertTrue(counter.registerClick(at: t0.addingTimeInterval(3.0)))
        XCTAssertEqual(counter.count, 0, "count resets after firing")
        XCTAssertFalse(counter.registerClick(at: t0.addingTimeInterval(3.5)))
    }

    func testLongPauseRestartsCount() {
        var counter = DevLoggingClickCounter()
        let t0 = Date(timeIntervalSince1970: 1_000)
        for i in 0..<6 {
            XCTAssertFalse(counter.registerClick(at: t0.addingTimeInterval(Double(i) * 0.5)))
        }
        // Gap > maxGap: this click starts a fresh sequence instead of completing it.
        let t1 = t0.addingTimeInterval(2.5 + DevLoggingClickCounter.maxGap + 0.1)
        XCTAssertFalse(counter.registerClick(at: t1))
        XCTAssertEqual(counter.count, 1)
        for i in 1..<6 {
            XCTAssertFalse(counter.registerClick(at: t1.addingTimeInterval(Double(i) * 0.5)))
        }
        XCTAssertTrue(counter.registerClick(at: t1.addingTimeInterval(3.0)))
    }
}
