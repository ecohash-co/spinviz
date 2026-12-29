// ABOUTME: Deterministic tests for the HUD auto-hide state machine — the build-19 "glitchy
// ABOUTME: nav" fix: focus movement restarts the fuse, focused focus uses the longer fuse,
// ABOUTME: panels dismiss back to the HUD, and pinning suspends auto-hide entirely.

import XCTest

@MainActor
final class OverlayModelTests: XCTestCase {
    // The core auto-hide still works: an untouched HUD goes away after the fuse.
    func testAutoHideFiresWhenIdle() async throws {
        let m = OverlayModel(startShown: true, autoHideSeconds: 0.2, focusedAutoHideSeconds: 0.2)
        XCTAssertEqual(m.overlay, .hud)
        try await Task.sleep(for: .seconds(0.7))
        XCTAssertEqual(m.overlay, .none, "idle HUD must auto-hide after the fuse")
    }

    // THE build-19 regression guard: every D-pad focus move calls noteInteraction()
    // (ContentView .onChange(of: focus)), and each call restarts the fuse — so the HUD
    // can never hide mid-navigation no matter how long the walk to Speakers/Queue takes.
    func testInteractionRestartsFuseSoHUDSurvivesNavigation() async throws {
        let m = OverlayModel(startShown: true, autoHideSeconds: 0.3, focusedAutoHideSeconds: 0.3)
        // 6 moves 0.15 s apart = 0.9 s total, 3× the fuse — stays up because each
        // move re-arms the timer.
        for _ in 0..<6 {
            try await Task.sleep(for: .seconds(0.15))
            m.noteInteraction()
            XCTAssertEqual(m.overlay, .hud, "HUD must never hide while focus is moving")
        }
        // Once the user stops, the normal fuse takes over again.
        try await Task.sleep(for: .seconds(0.8))
        XCTAssertEqual(m.overlay, .none)
    }

    // While focus is parked on a HUD control (hudFocusActive), the LONGER fuse applies.
    func testFocusedFuseIsLongerThanBaseFuse() async throws {
        let m = OverlayModel(startShown: true, autoHideSeconds: 0.2, focusedAutoHideSeconds: 1.2)
        m.hudFocusActive = true
        try await Task.sleep(for: .seconds(0.6)) // well past the 0.2 s base fuse
        XCTAssertEqual(m.overlay, .hud, "focused HUD must use the extended fuse")
        try await Task.sleep(for: .seconds(1.2))
        XCTAssertEqual(m.overlay, .none, "extended fuse still eventually hides")
    }

    // Pinned (failed connection) suspends auto-hide entirely.
    func testPinnedSuspendsAutoHide() async throws {
        let m = OverlayModel(startShown: true, autoHideSeconds: 0.2, focusedAutoHideSeconds: 0.2)
        m.setPinned(true)
        try await Task.sleep(for: .seconds(0.7))
        XCTAssertEqual(m.overlay, .hud, "pinned HUD must never auto-hide")
        m.setPinned(false)
        try await Task.sleep(for: .seconds(0.7))
        XCTAssertEqual(m.overlay, .none, "unpinning resumes the normal fuse")
    }

    // Dismissing a panel returns to the HUD (never straight to the clean stage), and the
    // auto-hide fuse re-arms so it doesn't stay up forever.
    func testDismissPanelReturnsToHUDThenAutoHides() async throws {
        let m = OverlayModel(startShown: false, autoHideSeconds: 0.3, focusedAutoHideSeconds: 0.3)
        m.showSpeakers()
        XCTAssertEqual(m.overlay, .speakers)
        m.dismissPanel()
        XCTAssertEqual(m.overlay, .hud, "panel dismissal must land on the HUD")
        try await Task.sleep(for: .seconds(0.8))
        XCTAssertEqual(m.overlay, .none)
    }

    // Even while pinned, dismissing a panel must WORK (overlay leaves .speakers) — if it
    // no-ops the sheet binding stays true and tvOS re-presents the sheet: a Menu trap.
    func testDismissPanelWorksWhilePinned() {
        let m = OverlayModel(startShown: true, autoHideSeconds: 60, focusedAutoHideSeconds: 60)
        m.setPinned(true)
        m.showSpeakers()
        XCTAssertEqual(m.overlay, .speakers)
        m.dismissPanel()
        XCTAssertEqual(m.overlay, .hud, "dismissPanel must exit the panel even when pinned")
    }

    // A failed connection pins the HUD, but must not clobber a panel the user (or a
    // launch hook like -spinviz.autoOpenVibes) deliberately opened on top of it.
    func testPinnedDoesNotClobberAnOpenPanel() {
        let m = OverlayModel(startShown: false, autoHideSeconds: 60, focusedAutoHideSeconds: 60)
        m.showVibes()
        m.setPinned(true)
        XCTAssertEqual(m.overlay, .vibes, "pinning on a failed connection keeps Vibes open")
        XCTAssertTrue(m.pinned)
        m.dismissPanel()
        XCTAssertEqual(m.overlay, .hud, "dismissing returns to the pinned HUD")
    }

    func testHoldForConnectDoesNotClobberAnOpenPanel() {
        let m = OverlayModel(startShown: false, autoHideSeconds: 60, focusedAutoHideSeconds: 60)
        m.showVibes()
        m.setHoldForConnect(true)
        XCTAssertEqual(m.overlay, .vibes, "connect hold keeps an explicitly-open panel")
    }

    // autoDemo on a server-less launch: the failure pin must not leave the HUD up over
    // the demo. enterDemoStage clears the pin+hold and lands on the clean stage.
    func testEnterDemoStageClearsFailurePinToCleanStage() {
        let m = OverlayModel(startShown: true, autoHideSeconds: 60, focusedAutoHideSeconds: 60)
        m.setPinned(true)
        m.setHoldForConnect(true)
        XCTAssertEqual(m.overlay, .hud)
        XCTAssertTrue(m.enterDemoStage())
        XCTAssertEqual(m.overlay, .none, "demo owns the clean stage")
        XCTAssertFalse(m.pinned)
    }

    // autoDemo while a launch hook opened a panel (e.g. autoOpenVibes): the demo must
    // not dismiss the panel, but it still clears the failure pin/hold underneath.
    func testEnterDemoStageKeepsAnOpenPanel() {
        let m = OverlayModel(startShown: true, autoHideSeconds: 60, focusedAutoHideSeconds: 60)
        m.setPinned(true)
        m.setHoldForConnect(true)
        m.showVibes()
        XCTAssertTrue(m.enterDemoStage())
        XCTAssertEqual(m.overlay, .vibes, "an open panel stays up over the demo")
        XCTAssertFalse(m.pinned)
    }

    // An explicit -spinviz.pinHUD YES (hook pin) must keep the HUD for the screenshot,
    // even when the demo starts on a server-less launch.
    func testEnterDemoStageKeepsExplicitHookPin() {
        let m = OverlayModel(startShown: true, autoHideSeconds: 60, focusedAutoHideSeconds: 60)
        m.setPinned(true, hook: true)
        XCTAssertFalse(m.enterDemoStage())
        XCTAssertEqual(m.overlay, .hud)
        XCTAssertTrue(m.pinned)
        // A later failed-connection pin is a no-op on top of the hook pin; reconnect
        // unpin still clears it.
        m.setPinned(true)
        XCTAssertTrue(m.pinnedByHook)
        m.setPinned(false)
        XCTAssertFalse(m.pinned)
    }

    func testHoldForConnectKeepsHUDButMenuCanHide() async throws {
        let m = OverlayModel(startShown: true, autoHideSeconds: 0.2, focusedAutoHideSeconds: 0.2)
        XCTAssertTrue(OverlayModel.shouldHoldForConnect(connected: false, demoActive: false))
        XCTAssertFalse(OverlayModel.shouldHoldForConnect(connected: true, demoActive: false))
        XCTAssertFalse(OverlayModel.shouldHoldForConnect(connected: false, demoActive: true))
        m.setHoldForConnect(true)
        try await Task.sleep(for: .seconds(0.7))
        XCTAssertEqual(m.overlay, .hud, "disconnected hold must keep the HUD (Demo reachable)")
        m.hideHUD()
        XCTAssertEqual(m.overlay, .none, "Menu must still dismiss the HUD during first-run hold")
    }

    func testShowPhotosPanel() {
        let m = OverlayModel(startShown: false, autoHideSeconds: 60, focusedAutoHideSeconds: 60)
        m.showPhotos()
        XCTAssertEqual(m.overlay, .photos)
        m.dismissPanel()
        XCTAssertEqual(m.overlay, .hud)
    }

    // showHUD while a panel is up is a no-op path we rely on after sheet dismissal.
    func testShowHUDFromPanelState() {
        let m = OverlayModel(startShown: false, autoHideSeconds: 60, focusedAutoHideSeconds: 60)
        m.showQueue()
        XCTAssertEqual(m.overlay, .queue)
        m.showHUD()
        XCTAssertEqual(m.overlay, .hud)
    }

    // MARK: - shouldPin (failed connection vs demo)

    func testShouldPinWhenFailedAndNoDemo() {
        XCTAssertTrue(OverlayModel.shouldPin(failed: true, demoActive: false))
    }

    func testShouldNotPinWhenFailedDuringDemo() {
        // The demo owns the screen; pinning here made startDemo()'s hideHUD() a no-op.
        XCTAssertFalse(OverlayModel.shouldPin(failed: true, demoActive: true))
    }

    func testShouldNotPinWhenHealthyAndNoDemo() {
        XCTAssertFalse(OverlayModel.shouldPin(failed: false, demoActive: false))
    }

    func testShouldNotPinWhenHealthyDuringDemo() {
        XCTAssertFalse(OverlayModel.shouldPin(failed: false, demoActive: true))
    }
}
