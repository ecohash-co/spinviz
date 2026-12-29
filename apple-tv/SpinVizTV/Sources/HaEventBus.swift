// ABOUTME: Home Assistant websocket event bus for the doorbell overlay (Issue 7).
// ABOUTME: Opens /api/websocket only when start() is called with a ready base+token;
// ABOUTME: the token is never logged. Not compiled into SpinVizTVLogicTests.

import Foundation

/// HA `/api/websocket` client. Auth (`auth_required` → `auth` → `auth_ok`),
/// subscribe to `state_changed` + Frigate events, reconnect with backoff.
///
/// When HA is unpaired or the feature is off, callers simply never call `start`
/// — zero sockets, zero regression on playback.
@MainActor
final class HaEventBus {
    private let onDoorbell: @MainActor (DoorbellEvent) -> Void
    private let watchedEntities: @MainActor () -> Set<String>

    private var session: URLSession?
    private var socket: URLSessionWebSocketTask?
    private var receiveTask: Task<Void, Never>?
    private var reconnectTask: Task<Void, Never>?
    private var running = false
    private var baseURL: URL?
    // Token kept only in memory for the live connection — never logged.
    private var accessToken: String = ""
    private var attempt = 0
    private var msgId = 1

    var isRunning: Bool { running }

    init(
        onDoorbell: @escaping @MainActor (DoorbellEvent) -> Void,
        watchedEntities: @escaping @MainActor () -> Set<String>
    ) {
        self.onDoorbell = onDoorbell
        self.watchedEntities = watchedEntities
    }

    /// Begin (or restart) the websocket. No-ops if the feature is off or token is blank.
    func start(baseURL: URL, token: String, featureEnabled: Bool) {
        let trimmed = token.trimmingCharacters(in: .whitespacesAndNewlines)
        let sameEndpoint = running && self.baseURL == baseURL && accessToken == trimmed
        switch HaEventBusGate.decideStart(
            featureEnabled: featureEnabled,
            token: trimmed,
            running: running,
            sameEndpoint: sameEndpoint
        ) {
        case .refuse:
            RemoteLog.shared.log("doorbell bus start skipped: feature off or no token",
                                 level: "info", category: "doorbell")
            stop()
            return
        case .keep:
            return
        case .connect:
            break
        }
        stopInternal(clearRunning: false)
        self.baseURL = baseURL
        self.accessToken = trimmed
        running = true
        attempt = 0
        RemoteLog.shared.log("doorbell bus starting → \(baseURL.host ?? "ha")",
                             level: "info", category: "doorbell")
        connect()
    }

    func stop() {
        if !running && socket == nil { return }
        RemoteLog.shared.log("doorbell bus stopping", level: "info", category: "doorbell")
        stopInternal(clearRunning: true)
    }

    private func stopInternal(clearRunning: Bool) {
        if clearRunning { running = false }
        reconnectTask?.cancel()
        reconnectTask = nil
        receiveTask?.cancel()
        receiveTask = nil
        socket?.cancel(with: .goingAway, reason: nil)
        socket = nil
        session?.invalidateAndCancel()
        session = nil
        accessToken = ""
        baseURL = nil
        attempt = 0
    }

    private func connect() {
        guard running, let base = baseURL, !accessToken.isEmpty else { return }
        guard let wsURL = HaEventBusGate.websocketURL(from: base) else { return }

        // Tear down any previous session/task before opening a new one (reconnect).
        receiveTask?.cancel()
        receiveTask = nil
        socket?.cancel(with: .goingAway, reason: nil)
        socket = nil
        session?.invalidateAndCancel()
        session = nil

        let cfg = URLSessionConfiguration.ephemeral
        cfg.timeoutIntervalForRequest = 10
        cfg.timeoutIntervalForResource = 60 * 60 * 24
        cfg.waitsForConnectivity = false
        let session = URLSession(configuration: cfg)
        self.session = session
        let task = session.webSocketTask(with: wsURL)
        socket = task
        RemoteLog.shared.log("doorbell bus connecting \(wsURL.host ?? "")\(wsURL.path)",
                             level: "info", category: "doorbell")
        task.resume()
        receiveLoop(task: task, token: accessToken)
    }

    private func receiveLoop(task: URLSessionWebSocketTask, token: String) {
        receiveTask?.cancel()
        receiveTask = Task { [weak self] in
            while !Task.isCancelled {
                do {
                    let message = try await task.receive()
                    guard let self, self.running, self.socket === task else { return }
                    switch message {
                    case .string(let text):
                        self.handleMessage(text, task: task, token: token)
                    case .data(let data):
                        if let text = String(data: data, encoding: .utf8) {
                            self.handleMessage(text, task: task, token: token)
                        }
                    @unknown default:
                        break
                    }
                } catch {
                    guard let self else { return }
                    if self.running, self.socket === task {
                        RemoteLog.shared.log("doorbell websocket failure: \(error.localizedDescription)",
                                             level: "warn", category: "doorbell")
                        self.socket = nil
                        self.scheduleReconnect()
                    }
                    return
                }
            }
        }
    }

    private func handleMessage(_ text: String, task: URLSessionWebSocketTask, token: String) {
        guard let data = text.data(using: .utf8),
              let obj = try? JSONSerialization.jsonObject(with: data) as? [String: Any] else {
            return
        }
        let type = obj["type"] as? String ?? ""
        switch type {
        case "auth_required":
            // Never log the token or the outbound auth payload.
            let auth: [String: Any] = ["type": "auth", "access_token": token]
            if let payload = try? JSONSerialization.data(withJSONObject: auth),
               let str = String(data: payload, encoding: .utf8) {
                task.send(.string(str)) { _ in }
            }
            RemoteLog.shared.log("doorbell bus auth sent", level: "info", category: "doorbell")
        case "auth_ok":
            attempt = 0
            RemoteLog.shared.log("doorbell bus auth ok — subscribing",
                                 level: "info", category: "doorbell")
            subscribe(task, eventType: "state_changed")
            subscribe(task, eventType: "frigate/events")
            subscribe(task, eventType: "frigate.review")
        case "auth_invalid":
            RemoteLog.shared.log("doorbell bus auth invalid — full teardown",
                                 level: "error", category: "doorbell")
            // Close socket, cancel reconnect, drop the in-memory token so the
            // next sync() with the same dead token cannot silently retry.
            stopInternal(clearRunning: true)
        case "result":
            if obj["success"] as? Bool == false {
                RemoteLog.shared.log("doorbell command failed id=\(obj["id"] ?? "?")",
                                     level: "warn", category: "doorbell")
            }
        case "event":
            let watched = watchedEntities()
            guard let ding = DoorbellEventFilter.match(messageJSON: text, watchedEntities: watched) else {
                return
            }
            RemoteLog.shared.log(
                "doorbell event entity=\(ding.entityId) state=\(ding.newState) src=\(ding.source.rawValue)",
                level: "info", category: "doorbell"
            )
            onDoorbell(ding)
        default:
            break
        }
    }

    private func subscribe(_ task: URLSessionWebSocketTask, eventType: String) {
        let id = msgId
        msgId += 1
        let msg: [String: Any] = [
            "id": id,
            "type": "subscribe_events",
            "event_type": eventType,
        ]
        if let payload = try? JSONSerialization.data(withJSONObject: msg),
           let str = String(data: payload, encoding: .utf8) {
            task.send(.string(str)) { _ in }
        }
    }

    private func scheduleReconnect() {
        guard running else { return }
        reconnectTask?.cancel()
        reconnectTask = Task { [weak self] in
            guard let self else { return }
            self.attempt += 1
            let shift = min(self.attempt - 1, 5)
            let delayMs = min(1_000 * (1 << shift), 30_000)
            RemoteLog.shared.log("doorbell reconnect in \(delayMs)ms (attempt=\(self.attempt))",
                                 level: "info", category: "doorbell")
            try? await Task.sleep(for: .milliseconds(delayMs))
            guard !Task.isCancelled, self.running else { return }
            self.connect()
        }
    }
}
