// ABOUTME: Test-target stand-in for the app's RemoteLog (Sources/RemoteLog.swift is not
// ABOUTME: compiled into SpinVizTVLogicTests: it pulls ConnectionModel + SendspinKit).
//
// VibeLibrary.swift (compiled into this target) logs its bundle scan through
// `RemoteLog.shared.log` since 7733a33; without this stub the logic-test scheme
// fails to build ("cannot find 'RemoteLog' in scope"). Lines are recorded, never
// shipped anywhere.

import Foundation

final class RemoteLog: @unchecked Sendable {
    static let shared = RemoteLog()

    let isEnabled = false
    private let lock = NSLock()
    private(set) var lines: [String] = []

    func log(_ message: String, level: String = "info", category: String = "app") {
        lock.lock()
        lines.append("[\(level)/\(category)] \(message)")
        lock.unlock()
    }
}
