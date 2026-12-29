// ABOUTME: Pure enablement gate for RemoteLog + the hidden 7-click developer-logging
// ABOUTME: opt-in counter. Foundation-only so SpinVizTVLogicTests can exercise it.
//
// Written as an `extension RemoteLog` so it compiles against BOTH the real
// Sources/RemoteLog.swift (app target) and Tests/RemoteLogTestStub.swift (logic-test
// target, which stands in for RemoteLog because the real one pulls SendspinKit).

import Foundation

extension RemoteLog {
    /// UserDefaults key for the persisted, default-OFF developer-logging opt-in.
    /// Toggled only by the hidden gesture on the Version row (Settings → About).
    static let devLoggingOptInKey = "spinviz.devRemoteLogging"

    /// FAIL-CLOSED enablement decision (see the comment block in RemoteLog.init).
    ///
    /// - DEBUG build                                  -> enable
    /// - sandbox receipt AND explicit persisted opt-in -> enable (TestFlight dev devices)
    /// - anything else, including a sandbox receipt
    ///   WITHOUT the opt-in, and a nil receipt         -> disable
    ///
    /// The sandbox receipt alone is NOT enough: App Review installs also carry a
    /// sandbox receipt, so a receipt-only gate would ship review-device logs to the
    /// homelab.
    static func shouldEnable(debugBuild: Bool, receiptName: String?, optIn: Bool) -> Bool {
        debugBuild || (receiptName == "sandboxReceipt" && optIn)
    }

    /// Flip the persisted opt-in and return the new value.
    @discardableResult
    static func toggleDevLoggingOptIn(defaults: UserDefaults = .standard) -> Bool {
        let next = !defaults.bool(forKey: devLoggingOptInKey)
        defaults.set(next, forKey: devLoggingOptInKey)
        return next
    }
}

/// Counts consecutive clicks on the Version row; fires once every `required` clicks
/// made with no gap longer than `maxGap` between them. A longer pause restarts the
/// count, so ordinary browsing of the About screen never toggles anything.
struct DevLoggingClickCounter {
    static let required = 7
    static let maxGap: TimeInterval = 2.0

    private(set) var count = 0
    private var last: Date?

    /// Register one click. Returns true when this click completes the sequence
    /// (and resets the count).
    mutating func registerClick(at now: Date = Date()) -> Bool {
        if let last, now.timeIntervalSince(last) > Self.maxGap {
            count = 0
        }
        last = now
        count += 1
        if count >= Self.required {
            count = 0
            last = nil
            return true
        }
        return false
    }
}
