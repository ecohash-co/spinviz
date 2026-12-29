// ABOUTME: Owns the doorbell coordinator + HA event bus for the tvOS app.
// ABOUTME: Attaches local audio duck to ConnectionModel. Not in logic tests.

import Foundation
import Observation

/// Session glue: prefs → event bus → coordinator → local PCM duck.
@MainActor
@Observable
final class DoorbellRuntime {
    let coordinator: DoorbellOverlayCoordinator

    private var bus: HaEventBus?
    private let duckBox: DuckBox

    init() {
        let box = DuckBox()
        self.duckBox = box
        self.coordinator = DoorbellOverlayCoordinator(
            duck: { factor in box.model?.setLocalDuckFactor(factor) },
            unduck: { box.model?.clearLocalDuck() },
            duckFactor: { DoorbellPrefs.duck.factor },
            showDurationMs: { DoorbellPrefs.duration.millis }
        )
    }

    func attach(model: ConnectionModel) {
        duckBox.model = model
    }

    /// Start or tear down the HA websocket from current prefs + token.
    /// HARD RULE: no socket when the feature is OFF or no token is stored.
    func sync() {
        guard StoreSurface.doorbellExposed else {
            let wasRunning = bus != nil
            bus?.stop()
            bus = nil
            if wasRunning { coordinator.reset() }
            return
        }
        let token = ServerConfig.haToken
        let enabled = DoorbellPrefs.enabled
        let gated = HaEventBusGate.shouldConnect(featureEnabled: enabled, token: token)
        let armed = DoorbellPrefs.isFeatureArmed(haReady: ServerConfig.haConfigured)
        guard gated, armed, let base = ServerConfig.haNormalizedBaseURL else {
            let wasRunning = bus != nil
            bus?.stop()
            bus = nil
            if wasRunning { coordinator.reset() }
            return
        }

        if bus == nil {
            bus = HaEventBus(
                onDoorbell: { [weak self] event in
                    guard let self else { return }
                    self.coordinator.onDoorbellEvent(
                        event: event,
                        title: DoorbellPrefs.announcementTitle,
                        cameraEntity: DoorbellPrefs.cameraEntity
                    )
                },
                watchedEntities: { DoorbellPrefs.watchedEntitySet() }
            )
        }
        bus?.start(baseURL: base, token: token, featureEnabled: enabled)
    }

    func stop() {
        bus?.stop()
        bus = nil
        coordinator.reset()
    }
}

@MainActor
private final class DuckBox {
    weak var model: ConnectionModel?
}
