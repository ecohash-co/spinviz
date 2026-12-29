// ABOUTME: Pure HA event → DoorbellEvent filter (Issue 7). Rising-edge on/detected
// ABOUTME: plus Frigate payload matching. No sockets, no SwiftUI.

import Foundation

/// HA websocket event → ding filter. Unit-tested with fixture JSON.
enum DoorbellEventFilter {
    /// States that count as "someone rang / motion at door".
    static let activeStates: Set<String> = ["on", "detected", "active", "ringing", "occupied"]

    /// Parse a full HA websocket envelope (`type=event`) or just the inner `event`
    /// object. Returns nil when the message is not a ding for `watched`.
    static func match(messageJSON: String, watchedEntities: Set<String>) -> DoorbellEvent? {
        if watchedEntities.isEmpty { return nil }
        guard let data = messageJSON.data(using: .utf8),
              let root = try? JSONSerialization.jsonObject(with: data) as? [String: Any] else {
            return nil
        }
        return matchObject(root, watchedEntities: watchedEntities)
    }

    static func matchObject(_ root: [String: Any], watchedEntities: Set<String>) -> DoorbellEvent? {
        let eventObj: [String: Any]
        if let inner = root["event"] as? [String: Any] {
            eventObj = inner
        } else if root["event_type"] != nil || root["data"] != nil {
            eventObj = root
        } else {
            return nil
        }

        let eventType = (eventObj["event_type"] as? String) ?? ""
        guard let data = eventObj["data"] as? [String: Any] else { return nil }

        if eventType == "state_changed" || data["new_state"] != nil {
            return matchStateChanged(data, watched: watchedEntities)
        }
        if eventType.hasPrefix("frigate") || eventType.contains("frigate") {
            return matchFrigate(data, watched: watchedEntities, eventType: eventType)
        }
        return nil
    }

    private static func matchStateChanged(
        _ data: [String: Any],
        watched: Set<String>
    ) -> DoorbellEvent? {
        var entityId = (data["entity_id"] as? String) ?? ""
        if entityId.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty {
            entityId = ((data["new_state"] as? [String: Any])?["entity_id"] as? String) ?? ""
        }
        entityId = entityId.lowercased()
        if entityId.isEmpty || !watched.contains(entityId) { return nil }

        guard let newStateObj = data["new_state"] as? [String: Any] else { return nil }
        let oldStateObj = data["old_state"] as? [String: Any]
        let newState = ((newStateObj["state"] as? String) ?? "").lowercased()
        let oldState = ((oldStateObj?["state"] as? String) ?? "").lowercased()

        if !activeStates.contains(newState) { return nil }
        // Ignore sticky "still on" refreshes — only rising edge (or missing old).
        if !oldState.isEmpty && activeStates.contains(oldState) { return nil }

        return DoorbellEvent(
            entityId: entityId,
            newState: newState,
            source: .stateChanged
        )
    }

    private static func matchFrigate(
        _ data: [String: Any],
        watched: Set<String>,
        eventType: String
    ) -> DoorbellEvent? {
        var candidates: [String] = []
        if let entity = data["entity_id"] as? String, !entity.isEmpty { candidates.append(entity) }
        if let camera = data["camera"] as? String, !camera.isEmpty {
            candidates.append("camera.\(camera)")
            candidates.append(camera)
        }
        if let after = data["after"] as? [String: Any],
           let camera = after["camera"] as? String, !camera.isEmpty {
            candidates.append("camera.\(camera)")
            candidates.append(camera)
        }
        if let type = data["type"] as? String, !type.isEmpty { candidates.append(type) }
        let lowered = candidates.map { $0.lowercased() }

        let hit = lowered.first(where: { watched.contains($0) })
            ?? watched.first(where: { w in
                lowered.contains(where: { $0.contains(w) || w.contains($0) })
            })
        guard let hit else { return nil }

        let afterType = (data["after"] as? [String: Any])?["type"] as? String
        let frigateType = ((data["type"] as? String) ?? afterType ?? "").lowercased()
        if frigateType == "end" { return nil }

        return DoorbellEvent(
            entityId: hit,
            newState: frigateType.isEmpty ? eventType : frigateType,
            cameraEntityHint: lowered.first(where: { $0.hasPrefix("camera.") }),
            source: .frigate
        )
    }
}
