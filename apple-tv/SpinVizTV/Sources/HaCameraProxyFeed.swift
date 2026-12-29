// ABOUTME: Live HA camera_proxy feed for the doorbell overlay (Issue 7 phase 1b).
// ABOUTME: Try MJPEG multipart first; fall back to ~1 Hz snapshot poll. Token never logged.
// ABOUTME: Byte parse + stream read run off the main actor; only frames hop back.

import Foundation

/// Camera frames as raw JPEG bytes (decoded by the SwiftUI overlay).
@MainActor
final class HaCameraProxyFeed {
    enum Mode: Equatable, Sendable { case idle, mjpeg, snapshot }
    struct Status: Equatable, Sendable {
        var mode: Mode
        var detail: String = ""
    }

    static let snapshotIntervalMs: Int = 1_000

    private var runTask: Task<Void, Never>?
    private var streamSession: URLSession?
    private var running = false
    private let snapshotIntervalNs: UInt64
    private let onFrame: @MainActor @Sendable (Data) -> Void
    private let onStatus: @MainActor @Sendable (Status) -> Void
    private let onError: @MainActor @Sendable (String) -> Void

    var isRunning: Bool { running }

    init(
        snapshotIntervalMs: Int = HaCameraProxyFeed.snapshotIntervalMs,
        onFrame: @escaping @MainActor @Sendable (Data) -> Void,
        onStatus: @escaping @MainActor @Sendable (Status) -> Void = { _ in },
        onError: @escaping @MainActor @Sendable (String) -> Void = { _ in }
    ) {
        self.snapshotIntervalNs = UInt64(max(200, snapshotIntervalMs)) * 1_000_000
        self.onFrame = onFrame
        self.onStatus = onStatus
        self.onError = onError
    }

    func start(baseURL: URL, token: String, cameraEntity: String) {
        stop()
        let entity = cameraEntity.trimmingCharacters(in: .whitespacesAndNewlines)
        let trimmed = token.trimmingCharacters(in: .whitespacesAndNewlines)
        guard !trimmed.isEmpty, !entity.isEmpty else {
            onError("camera not configured")
            return
        }
        running = true
        onStatus(Status(mode: .idle, detail: "connecting"))
        let session = Self.makeStreamSession()
        streamSession = session
        let onFrame = self.onFrame
        let onStatus = self.onStatus
        let onError = self.onError
        let interval = snapshotIntervalNs
        runTask = Task.detached { [weak self] in
            do {
                let streamed = try await Self.tryMjpeg(
                    session: session,
                    baseURL: baseURL,
                    token: trimmed,
                    entity: entity,
                    onFrame: onFrame,
                    onStatus: onStatus
                )
                guard !Task.isCancelled else { return }
                if !streamed {
                    await Self.snapshotLoop(
                        session: session,
                        baseURL: baseURL,
                        token: trimmed,
                        entity: entity,
                        intervalNs: interval,
                        onFrame: onFrame,
                        onStatus: onStatus,
                        onError: onError
                    )
                }
            } catch is CancellationError {
                return
            } catch {
                if !Task.isCancelled {
                    RemoteLog.shared.log("camera feed error: \(error.localizedDescription)",
                                         level: "warn", category: "doorbell")
                    await onError(error.localizedDescription)
                    await Self.snapshotLoop(
                        session: session,
                        baseURL: baseURL,
                        token: trimmed,
                        entity: entity,
                        intervalNs: interval,
                        onFrame: onFrame,
                        onStatus: onStatus,
                        onError: onError
                    )
                }
            }
            await self?.markStopped()
        }
    }

    func stop() {
        running = false
        runTask?.cancel()
        runTask = nil
        streamSession?.invalidateAndCancel()
        streamSession = nil
    }

    private func markStopped() {
        running = false
        onStatus(Status(mode: .idle, detail: "stopped"))
    }

    /// - Returns: `true` if MJPEG ran until cancelled (caller should not also poll).
    nonisolated private static func tryMjpeg(
        session: URLSession,
        baseURL: URL,
        token: String,
        entity: String,
        onFrame: @MainActor @Sendable (Data) -> Void,
        onStatus: @MainActor @Sendable (Status) -> Void
    ) async throws -> Bool {
        guard let spec = HaCameraProxy.streamRequest(baseURL: baseURL, token: token, entityId: entity) else {
            return false
        }
        var req = spec.urlRequest()
        req.timeoutInterval = 15

        let bytes: URLSession.AsyncBytes
        let response: URLResponse
        do {
            (bytes, response) = try await session.bytes(for: req)
        } catch {
            RemoteLog.shared.log("mjpeg connect failed: \(error.localizedDescription)",
                                 level: "warn", category: "doorbell")
            return false
        }
        guard let http = response as? HTTPURLResponse, (200..<300).contains(http.statusCode) else {
            let code = (response as? HTTPURLResponse)?.statusCode ?? -1
            RemoteLog.shared.log("mjpeg HTTP \(code)", level: "warn", category: "doorbell")
            return false
        }
        let contentType = http.value(forHTTPHeaderField: "Content-Type")
        if MjpegStreamParser.isMultipart(contentType) {
            guard let boundary = MjpegStreamParser.parseBoundary(contentType) else {
                RemoteLog.shared.log("multipart without boundary",
                                     level: "warn", category: "doorbell")
                return false
            }
            await onStatus(Status(mode: .mjpeg, detail: "streaming"))
            RemoteLog.shared.log("camera_proxy MJPEG entity=\(entity)",
                                 level: "info", category: "doorbell")
            return await streamMjpeg(bytes: bytes, boundary: boundary, entity: entity, onFrame: onFrame)
        }
        if MjpegStreamParser.isJpeg(contentType) || contentType == nil {
            var collected = Data()
            for try await byte in bytes {
                collected.append(byte)
                if collected.count > MjpegStreamParser.maxFrameBytes { break }
            }
            if !collected.isEmpty { await onFrame(collected) }
            RemoteLog.shared.log("camera_proxy single JPEG → snapshot poll entity=\(entity)",
                                 level: "info", category: "doorbell")
            return false
        }
        RemoteLog.shared.log("unexpected Content-Type on camera_proxy",
                             level: "warn", category: "doorbell")
        return false
    }

    nonisolated private static func streamMjpeg(
        bytes: URLSession.AsyncBytes,
        boundary: String,
        entity: String,
        onFrame: @MainActor @Sendable (Data) -> Void
    ) async -> Bool {
        let parser = MjpegStreamParser.Incremental(boundary: boundary)
        var frames = 0
        var batch = Data()
        batch.reserveCapacity(8_192)
        do {
            for try await byte in bytes {
                if Task.isCancelled { break }
                batch.append(byte)
                if batch.count >= 4_096 {
                    let got = parser.append(batch)
                    batch.removeAll(keepingCapacity: true)
                    for frame in got {
                        await onFrame(frame.jpegBytes)
                        frames += 1
                    }
                }
            }
            if !batch.isEmpty {
                for frame in parser.append(batch) {
                    await onFrame(frame.jpegBytes)
                    frames += 1
                }
            }
            let clean = Task.isCancelled
            if !clean {
                RemoteLog.shared.log(
                    "MJPEG ended after \(frames) frames entity=\(entity) — fallback poll",
                    level: "warn", category: "doorbell"
                )
            }
            return clean
        } catch {
            RemoteLog.shared.log("MJPEG read error after \(frames) frames: \(error.localizedDescription)",
                                 level: "warn", category: "doorbell")
            return false
        }
    }

    nonisolated private static func snapshotLoop(
        session: URLSession,
        baseURL: URL,
        token: String,
        entity: String,
        intervalNs: UInt64,
        onFrame: @MainActor @Sendable (Data) -> Void,
        onStatus: @MainActor @Sendable (Status) -> Void,
        onError: @MainActor @Sendable (String) -> Void
    ) async {
        let intervalMs = intervalNs / 1_000_000
        await onStatus(Status(mode: .snapshot, detail: "poll \(intervalMs)ms"))
        RemoteLog.shared.log("camera_proxy snapshot ~\(intervalMs)ms entity=\(entity)",
                             level: "info", category: "doorbell")
        while !Task.isCancelled {
            let ok = await fetchOneSnapshot(
                session: session, baseURL: baseURL, token: token, entity: entity, onFrame: onFrame
            )
            if !ok { await onError("snapshot failed") }
            if Task.isCancelled { break }
            try? await Task.sleep(nanoseconds: intervalNs)
        }
    }

    nonisolated private static func fetchOneSnapshot(
        session: URLSession,
        baseURL: URL,
        token: String,
        entity: String,
        onFrame: @MainActor @Sendable (Data) -> Void
    ) async -> Bool {
        guard let spec = HaCameraProxy.snapshotRequest(baseURL: baseURL, token: token, entityId: entity) else {
            return false
        }
        var req = spec.urlRequest()
        req.timeoutInterval = 5
        do {
            let (data, response) = try await session.data(for: req)
            guard let http = response as? HTTPURLResponse, (200..<300).contains(http.statusCode) else {
                let code = (response as? HTTPURLResponse)?.statusCode ?? -1
                RemoteLog.shared.log("snapshot HTTP \(code)", level: "warn", category: "doorbell")
                return false
            }
            if !data.isEmpty { await onFrame(data) }
            return !data.isEmpty
        } catch {
            RemoteLog.shared.log("snapshot error: \(error.localizedDescription)",
                                 level: "warn", category: "doorbell")
            return false
        }
    }

    nonisolated private static func makeStreamSession() -> URLSession {
        let cfg = URLSessionConfiguration.ephemeral
        cfg.timeoutIntervalForRequest = 15
        cfg.timeoutIntervalForResource = 60 * 30
        cfg.waitsForConnectivity = false
        return URLSession(configuration: cfg)
    }
}
