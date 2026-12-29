// ABOUTME: A ding (or equivalent) that should surface the doorbell overlay.

import Foundation

/// HA entity that fired plus optional Frigate camera/title hints.
struct DoorbellEvent: Equatable, Sendable {
    enum Source: String, Equatable, Sendable {
        case stateChanged
        case frigate
        case other
    }

    var entityId: String
    var newState: String
    var titleHint: String?
    var cameraEntityHint: String?
    var source: Source

    init(
        entityId: String,
        newState: String,
        titleHint: String? = nil,
        cameraEntityHint: String? = nil,
        source: Source = .stateChanged
    ) {
        self.entityId = entityId
        self.newState = newState
        self.titleHint = titleHint
        self.cameraEntityHint = cameraEntityHint
        self.source = source
    }
}
