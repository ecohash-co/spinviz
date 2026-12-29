// ABOUTME: Doorbell overlay state machine (Issue 7). Idle → Announcing → Showing →
// ABOUTME: Dismissing. Coalesce resets the timer; duck is applied on show and restored
// ABOUTME: on every exit path. Foundation + Observation only — no SwiftUI / network.

import Foundation
import Observation

/// Overlay state machine. Timers are injectable so tests can drive virtual time.
@MainActor
@Observable
final class DoorbellOverlayCoordinator {
    enum Phase: Equatable, Sendable {
        case idle
        case announcing
        case showing
        case dismissing
    }

    struct UiState: Equatable, Sendable {
        var phase: Phase = .idle
        var title: String = ""
        var subtitle: String = ""
        var cameraEntity: String = ""
        /// True while Announcing / Showing / Dismissing (overlay mounted).
        var visible: Bool = false
    }

    static let announceMs = 250
    static let dismissMs = 300

    private(set) var state = UiState()

    var phase: Phase { state.phase }
    var isVisible: Bool { state.visible }

    @ObservationIgnored private let duck: @MainActor (Float) -> Void
    @ObservationIgnored private let unduck: @MainActor () -> Void
    @ObservationIgnored private let duckFactor: @MainActor () -> Float
    @ObservationIgnored private let showDurationMs: @MainActor () -> Int
    @ObservationIgnored private let announceMsValue: Int
    @ObservationIgnored private let dismissMsValue: Int
    @ObservationIgnored private let sleep: @MainActor (Int) async -> Void

    @ObservationIgnored private var phaseTask: Task<Void, Never>?
    @ObservationIgnored private var lastEvent: DoorbellEvent?
    @ObservationIgnored private var activeCamera: String = ""
    @ObservationIgnored private var activeTitle: String = ""

    init(
        duck: @escaping @MainActor (Float) -> Void,
        unduck: @escaping @MainActor () -> Void,
        duckFactor: @escaping @MainActor () -> Float,
        showDurationMs: @escaping @MainActor () -> Int,
        announceMs: Int = DoorbellOverlayCoordinator.announceMs,
        dismissMs: Int = DoorbellOverlayCoordinator.dismissMs,
        sleep: (@MainActor (Int) async -> Void)? = nil
    ) {
        self.duck = duck
        self.unduck = unduck
        self.duckFactor = duckFactor
        self.showDurationMs = showDurationMs
        self.announceMsValue = announceMs
        self.dismissMsValue = dismissMs
        self.sleep = sleep ?? { ms in
            try? await Task.sleep(for: .milliseconds(ms))
        }
    }

    /// Handle a ding. `title` / `cameraEntity` come from prefs (and optional event hints).
    func onDoorbellEvent(event: DoorbellEvent, title: String, cameraEntity: String) {
        lastEvent = event
        let resolvedTitle: String = {
            if let hint = event.titleHint?.trimmingCharacters(in: .whitespacesAndNewlines),
               !hint.isEmpty {
                return hint
            }
            return title
        }()
        let resolvedCamera: String = {
            if let hint = event.cameraEntityHint?.trimmingCharacters(in: .whitespacesAndNewlines),
               !hint.isEmpty {
                return hint
            }
            return cameraEntity
        }()
        let subtitle = event.entityId

        switch state.phase {
        case .idle, .dismissing:
            beginShow(title: resolvedTitle, subtitle: subtitle, camera: resolvedCamera)
        case .announcing, .showing:
            // Coalesce: update copy + reset show timer. Never stack overlays, never re-duck.
            activeTitle = resolvedTitle
            activeCamera = resolvedCamera
            emit(
                phase: state.phase,
                title: resolvedTitle,
                subtitle: subtitle,
                camera: resolvedCamera,
                visible: true
            )
            scheduleFromCurrentPhase()
        }
    }

    /// Menu / Back / early dismiss. Restores volume.
    func dismiss() {
        switch state.phase {
        case .idle, .dismissing:
            return
        case .announcing, .showing:
            startDismiss()
        }
    }

    func reset() {
        phaseTask?.cancel()
        phaseTask = nil
        if state.phase != .idle {
            unduck()
        }
        emit(phase: .idle, title: "", subtitle: "", camera: "", visible: false)
        lastEvent = nil
    }

    private func beginShow(title: String, subtitle: String, camera: String) {
        phaseTask?.cancel()
        activeTitle = title
        activeCamera = camera
        let factor = min(1, max(0.05, duckFactor()))
        duck(factor)
        emit(phase: .announcing, title: title, subtitle: subtitle, camera: camera, visible: true)
        phaseTask = Task { [weak self] in
            guard let self else { return }
            await self.sleep(self.announceMsValue)
            guard !Task.isCancelled, self.state.phase == .announcing else { return }
            self.emit(
                phase: .showing,
                title: self.activeTitle,
                subtitle: subtitle,
                camera: self.activeCamera,
                visible: true
            )
            let showMs = max(1_000, self.showDurationMs())
            await self.sleep(showMs)
            guard !Task.isCancelled, self.state.phase == .showing else { return }
            self.startDismiss()
        }
    }

    private func scheduleFromCurrentPhase() {
        let current = state
        phaseTask?.cancel()
        phaseTask = Task { [weak self] in
            guard let self else { return }
            if current.phase == .announcing {
                await self.sleep(self.announceMsValue)
                guard !Task.isCancelled, self.state.phase == .announcing else { return }
                self.emit(
                    phase: .showing,
                    title: self.activeTitle,
                    subtitle: current.subtitle,
                    camera: self.activeCamera,
                    visible: true
                )
            }
            let showMs = max(1_000, self.showDurationMs())
            await self.sleep(showMs)
            guard !Task.isCancelled else { return }
            if self.state.phase == .showing || self.state.phase == .announcing {
                self.startDismiss()
            }
        }
    }

    private func startDismiss() {
        phaseTask?.cancel()
        let s = state
        emit(phase: .dismissing, title: s.title, subtitle: s.subtitle, camera: s.cameraEntity, visible: true)
        unduck()
        phaseTask = Task { [weak self] in
            guard let self else { return }
            await self.sleep(self.dismissMsValue)
            guard !Task.isCancelled else { return }
            self.emit(phase: .idle, title: "", subtitle: "", camera: "", visible: false)
        }
    }

    private func emit(phase: Phase, title: String, subtitle: String, camera: String, visible: Bool) {
        state = UiState(
            phase: phase,
            title: title,
            subtitle: subtitle,
            cameraEntity: camera,
            visible: visible
        )
    }
}
