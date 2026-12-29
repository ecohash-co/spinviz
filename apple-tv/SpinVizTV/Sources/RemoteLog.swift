// ABOUTME: Non-blocking remote logger that ships batched lines to a Loki endpoint
// ABOUTME: (dev/TestFlight only). Mirrors the Android app's LokiSink approach so the
// physical Apple TV can be observed live without attaching a debugger.
//
// Design (see docs/tvos-remote-logging.md):
//  - `RemoteLog.shared.log(_:level:category:)` is a NON-BLOCKING singleton entry
//    point safe to call from any thread (UI, SendspinKit actor, GL render thread,
//    audio callback). It only appends to a lock-guarded buffer and mirrors to the
//    local console — it never does network I/O on the caller's thread.
//  - A background pump drains the buffer and POSTs to Loki every ~3s OR once ~50
//    lines are buffered, whichever comes first.
//  - The buffer is bounded (500 lines); on overflow the OLDEST lines are dropped
//    and a dropped-count notice is emitted so loss is visible, never silent.
//  - Exponential backoff (capped) when the push fails, so a dead endpoint never
//    spins or stalls the app.
//
// ENABLEMENT — critical for public release: remote logging is ENABLED only in
// DEBUG builds and on TestFlight devices that explicitly opted in (hidden 7-click
// toggle on the Version row). It is DISABLED in public App Store builds AND on App
// Review devices (which carry a sandbox receipt too), so we never ship end-users'
// or reviewers' logs to the homelab. See `isEnabled` below.

import Foundation
import os
#if canImport(UIKit)
import UIKit
#endif

final class RemoteLog: @unchecked Sendable {
    static let shared = RemoteLog()

    // MARK: - dev-only Loki endpoint
    //
    // Cleartext HTTP to a Loki push API on your LAN (the stock SpinViz setup
    // used a Grafana Loki instance on port 3100; point this at your own).
    // This is a DEV/DEBUG observability sink only — it is never reached from a
    // public App Store build or an App Review device (see `isEnabled`). Do not
    // point this at anything user-facing.
    private static let endpoint = URL(string: "http://localhost:3100/loki/api/v1/push")! // dev-only endpoint

    // MARK: - Tunables
    private let maxBuffer = 500          // hard cap on in-memory buffered lines
    private let batchSize = 50           // flush early once this many are queued
    private let flushInterval: TimeInterval = 3.0
    private let maxLinesPerPush = 200    // cap payload size per POST
    private let maxBackoff: TimeInterval = 60.0

    // MARK: - State (guarded by `lock`; only touched from synchronous helpers)
    private let lock = NSLock()
    private var buffer: [Line] = []
    private var dropped = 0
    private var lastFlush = Date()
    private var backoffUntil = Date.distantPast
    private var consecutiveFailures = 0

    // MARK: - Immutable config
    let isEnabled: Bool
    private let staticLabels: [String: String]     // app, build (available at init)
    private var resolvedLabels: [String: String]?  // full set incl. device/client (lazy, main-actor)
    private let session: URLSession
    private let console = Logger(subsystem: "co.ecohash.spinviz", category: "remote")

    private struct Line {
        let tsNanos: UInt64
        let level: String
        let category: String
        let message: String
    }

    private init() {
        // --- Enablement gating (FAIL-CLOSED) --------------------------------
        // Remote logging must never ship logs from a device we don't own — not an
        // end user's, and not an App Review device's. Decision lives in the pure
        // `RemoteLog.shouldEnable(debugBuild:receiptName:optIn:)` (RemoteLogGate.swift,
        // unit-tested). Enable ONLY on a POSITIVE dev signal:
        //   DEBUG build                                 -> ENABLE (Xcode/simulator;
        //                                                 some simulators report
        //                                                 "receipt" — DEBUG covers them)
        //   receipt == "sandboxReceipt" AND opt-in ON   -> ENABLE (TestFlight dev device)
        //   receipt == "sandboxReceipt", opt-in OFF     -> DISABLE
        //   anything else, INCLUDING nil                -> DISABLE
        //
        // Why the opt-in (build 56): App Review installs ALSO carry a sandbox
        // receipt, so the old receipt-only gate would have run the cleartext Loki
        // pump on reviewers' devices. TestFlight now additionally requires the
        // persisted, default-OFF `devLoggingOptInKey`, toggled only by clicking the
        // Version row 7 times (Settings → About & Open-Source Licenses). It is read
        // once here, so a toggle takes effect on the next launch.
        //
        // nil must disable: appStoreReceiptURL can legitimately be nil on a real
        // App Store install (receipt not yet materialized / StoreKit refresh
        // timing — Apple-documented), and the earlier `!= "receipt"` gate made
        // exactly that case pump customer device logs to the homelab Loki.
        // Cost of fail-closed: an Xcode *Release* deploy to a dev device loses
        // remote logging, and every TestFlight device must opt in once — use a
        // Debug run or the hidden toggle when you need the pump.
        let receiptName = Bundle.main.appStoreReceiptURL?.lastPathComponent
        #if DEBUG
        let debugBuild = true
        #else
        let debugBuild = false
        #endif
        let optIn = UserDefaults.standard.bool(forKey: Self.devLoggingOptInKey)
        self.isEnabled = Self.shouldEnable(debugBuild: debugBuild, receiptName: receiptName, optIn: optIn)

        // Labels available synchronously at init (Bundle is not actor-isolated).
        let info = Bundle.main.infoDictionary
        let short = (info?["CFBundleShortVersionString"] as? String) ?? "?"
        let build = (info?["CFBundleVersion"] as? String) ?? "?"
        self.staticLabels = [
            "app": "spinviz-tv",
            "build": "\(short)(\(build))",
        ]

        // Ephemeral session: no cookie/cache persistence for a fire-and-forget sink.
        let cfg = URLSessionConfiguration.ephemeral
        cfg.timeoutIntervalForRequest = 3
        cfg.timeoutIntervalForResource = 6
        cfg.waitsForConnectivity = false
        let queue = OperationQueue()
        queue.name = "spin.remote-log"
        queue.maxConcurrentOperationCount = 1
        queue.qualityOfService = .utility
        self.session = URLSession(configuration: cfg, delegate: nil, delegateQueue: queue)

        console.log("RemoteLog init: enabled=\(self.isEnabled, privacy: .public) receipt=\(receiptName ?? "nil", privacy: .public) optIn=\(optIn, privacy: .public)")

        if isEnabled {
            startPump()
            // First line so we can confirm the round trip immediately on launch.
            log("RemoteLog online (\(build))", level: "info", category: "app")
        }
    }

    // MARK: - Public API

    /// Enqueue a log line. NON-BLOCKING and thread-safe: appends to a bounded
    /// buffer and mirrors to the local console. Never performs network I/O on the
    /// caller's thread. Safe from the UI, SendspinKit actors, and the GL/audio
    /// render threads.
    func log(_ message: String, level: String = "info", category: String = "app") {
        // Always mirror to the local console (os_log) so nothing is lost even when
        // remote shipping is disabled or the endpoint is down.
        console.log("[\(level, privacy: .public)/\(category, privacy: .public)] \(message, privacy: .public)")

        guard isEnabled else { return }

        let line = Line(
            tsNanos: UInt64(Date().timeIntervalSince1970 * 1_000_000_000),
            level: level,
            category: category,
            message: message
        )
        enqueue(line)
    }

    // MARK: - Buffer helpers (synchronous — NSLock is only barred in async contexts)

    private func enqueue(_ line: Line) {
        lock.lock()
        if buffer.count >= maxBuffer {
            // Drop oldest to bound memory; record how many so loss is visible.
            let over = buffer.count - maxBuffer + 1
            buffer.removeFirst(over)
            dropped += over
        }
        buffer.append(line)
        lock.unlock()
    }

    /// Take up to `maxLinesPerPush` lines if a flush is due; else nil. Also folds
    /// any dropped-line notice into the batch so overflow is never silent.
    private func takeBatch() -> [Line]? {
        let now = Date()
        lock.lock()
        defer { lock.unlock() }

        if now < backoffUntil { return nil }

        if dropped > 0 {
            buffer.append(Line(
                tsNanos: UInt64(Date().timeIntervalSince1970 * 1_000_000_000),
                level: "warn",
                category: "app",
                message: "RemoteLog dropped \(dropped) buffered line(s) on overflow"
            ))
            dropped = 0
        }

        let due = buffer.count >= batchSize || now.timeIntervalSince(lastFlush) >= flushInterval
        guard due, !buffer.isEmpty else { return nil }
        return Array(buffer.prefix(min(buffer.count, maxLinesPerPush)))
    }

    /// Commit the result of a flush: on success drop the sent lines and reset
    /// backoff; on failure keep them and back off exponentially (capped).
    private func commit(sentCount: Int, ok: Bool) {
        lock.lock()
        defer { lock.unlock() }
        if ok {
            buffer.removeFirst(min(sentCount, buffer.count))
            lastFlush = Date()
            consecutiveFailures = 0
            backoffUntil = .distantPast
        } else {
            consecutiveFailures += 1
            let delay = min(pow(2.0, Double(consecutiveFailures)), maxBackoff)
            backoffUntil = Date().addingTimeInterval(delay)
            lastFlush = Date()
        }
    }

    // MARK: - Background pump

    private func startPump() {
        Task.detached(priority: .utility) { [weak self] in
            while !Task.isCancelled {
                try? await Task.sleep(nanoseconds: 500_000_000) // 0.5s poll granularity
                guard let self else { return }
                guard let batch = self.takeBatch() else { continue }
                let ok = await self.push(batch)
                self.commit(sentCount: batch.count, ok: ok)
            }
        }
    }

    /// Resolve device/client labels once, on the main actor (UIDevice is
    /// main-actor isolated in Swift 6). Cached after first resolution — except the `client`
    /// label, which is re-read until this launch's Sendspin device identity exists.
    private func labels() async -> [String: String] {
        let clientId = ConnectionModel.stableClientId()
        if var resolved = resolvedLabels {
            if resolved["client"] != clientId {
                resolved["client"] = clientId
                resolvedLabels = resolved
            }
            return resolved
        }
        let deviceName: String = await MainActor.run {
            #if canImport(UIKit)
            let n = UIDevice.current.name
            return n.isEmpty ? UIDevice.current.model : n
            #else
            return "tvos"
            #endif
        }
        var merged = staticLabels
        merged["device"] = deviceName
        merged["client"] = clientId
        resolvedLabels = merged
        return merged
    }

    // MARK: - Loki push

    /// POST one batch to Loki. Groups lines into streams keyed by (level, category)
    /// so both are queryable as labels: `{app="spinviz-tv", level="info", category="lifecycle"}`.
    /// Returns true on HTTP 2xx.
    private func push(_ lines: [Line]) async -> Bool {
        guard !lines.isEmpty else { return true }
        let base = await labels()

        // Group by (level, category); Loki requires values sorted ascending by ts
        // within a stream — buffer order is already ascending, so grouping preserves it.
        var groups: [String: (labels: [String: String], values: [[String]])] = [:]
        for line in lines {
            let key = line.level + "|" + line.category
            if groups[key] == nil {
                var labels = base
                labels["level"] = line.level
                labels["category"] = line.category
                groups[key] = (labels, [])
            }
            groups[key]!.values.append([String(line.tsNanos), line.message])
        }

        let streams: [[String: Any]] = groups.values.map { group in
            ["stream": group.labels, "values": group.values]
        }
        let payload: [String: Any] = ["streams": streams]

        guard let body = try? JSONSerialization.data(withJSONObject: payload) else {
            return false
        }

        var req = URLRequest(url: Self.endpoint)
        req.httpMethod = "POST"
        req.setValue("application/json", forHTTPHeaderField: "Content-Type")
        req.httpBody = body

        do {
            let (_, response) = try await session.data(for: req)
            guard let http = response as? HTTPURLResponse else { return false }
            if (200...299).contains(http.statusCode) { return true }
            console.error("Loki push HTTP \(http.statusCode, privacy: .public)")
            return false
        } catch {
            console.error("Loki push failed: \(error.localizedDescription, privacy: .public)")
            return false
        }
    }
}
