// ABOUTME: Coordinator state-machine tests — coalesce, early dismiss, auto-dismiss,
// ABOUTME: duck applied/restored on every exit path. Virtual clock, no real sleeps.

import XCTest

/// Virtual clock: `sleep` parks until `advance` crosses the deadline.
///
/// Sleeps are cancellation-aware (Android `delay()` parity). `startDismiss`
/// cancels the announce/show job; without this, the leftover announce waiter
/// would make `waitUntilScheduled` return immediately and `advance` would
/// fire the *wrong* sleep — leaving the coordinator stuck in `.dismissing`.
actor TestDoorbellClock {
    private var now = 0
    private var waiters: [UUID: (deadline: Int, cont: CheckedContinuation<Void, Never>)] = [:]
    private var cancelled: Set<UUID> = []

    var pending: Int { waiters.count }

    func sleep(milliseconds: Int) async {
        if milliseconds <= 0 || Task.isCancelled { return }
        let id = UUID()
        await withTaskCancellationHandler {
            await self.park(id: id, milliseconds: milliseconds)
        } onCancel: {
            Task { await self.cancelWaiter(id) }
        }
    }

    private func park(id: UUID, milliseconds: Int) async {
        if cancelled.contains(id) || Task.isCancelled { return }
        await withCheckedContinuation { (cont: CheckedContinuation<Void, Never>) in
            if self.cancelled.contains(id) {
                cont.resume()
                return
            }
            self.waiters[id] = (self.now + milliseconds, cont)
        }
    }

    func cancelWaiter(_ id: UUID) {
        cancelled.insert(id)
        if let waiter = waiters.removeValue(forKey: id) {
            waiter.cont.resume()
        }
    }

    func advance(by ms: Int) {
        now += ms
        let due = waiters
            .filter { $0.value.deadline <= now }
            .sorted { $0.value.deadline < $1.value.deadline }
        for (id, waiter) in due {
            waiters.removeValue(forKey: id)
            waiter.cont.resume()
        }
    }

    /// Spin until the coordinator has parked a live (non-cancelled) sleep.
    func waitUntilScheduled(tries: Int = 64) async {
        for _ in 0..<tries {
            if !waiters.isEmpty { return }
            await Task.yield()
        }
    }
}

@MainActor
final class DuckProbe {
    var ducks: [Float] = []
    var unduckCount = 0
}

@MainActor
final class DoorbellOverlayCoordinatorTests: XCTestCase {
    private let ding = DoorbellEvent(
        entityId: "binary_sensor.front_door_ding",
        newState: "on"
    )

    /// Drain cancellation hops, wait for the *current* phase sleep, then advance.
    private func advance(_ clock: TestDoorbellClock, by ms: Int) async {
        // Let `phaseTask?.cancel()` drop the previous waiter before we look.
        for _ in 0..<16 { await Task.yield() }
        await clock.waitUntilScheduled()
        await clock.advance(by: ms)
        for _ in 0..<16 { await Task.yield() }
    }

    private func make(
        clock: TestDoorbellClock,
        probe: DuckProbe,
        showMs: Int = 2_000,
        factor: Float = 0.25
    ) -> DoorbellOverlayCoordinator {
        DoorbellOverlayCoordinator(
            duck: { probe.ducks.append($0) },
            unduck: { probe.unduckCount += 1 },
            duckFactor: { factor },
            showDurationMs: { showMs },
            announceMs: 250,
            dismissMs: 300,
            sleep: { ms in
                await clock.sleep(milliseconds: ms)
            }
        )
    }

    func testIdleEventDucksAndAnnouncesThenShowsThenDismisses() async {
        let clock = TestDoorbellClock()
        let probe = DuckProbe()
        let c = make(clock: clock, probe: probe)

        c.onDoorbellEvent(event: ding, title: "Someone at the door", cameraEntity: "camera.front_door")
        await Task.yield()

        XCTAssertEqual(c.phase, .announcing)
        XCTAssertTrue(c.isVisible)
        XCTAssertEqual(probe.ducks, [0.25])
        XCTAssertEqual(c.state.title, "Someone at the door")
        XCTAssertEqual(c.state.cameraEntity, "camera.front_door")

        await advance(clock, by: 250)
        XCTAssertEqual(c.phase, .showing)

        await advance(clock, by: 2_000)
        XCTAssertEqual(c.phase, .dismissing)
        XCTAssertEqual(probe.unduckCount, 1)

        await advance(clock, by: 300)
        XCTAssertEqual(c.phase, .idle)
        XCTAssertFalse(c.isVisible)
    }

    func testBackDismissesEarlyAndUnducks() async {
        let clock = TestDoorbellClock()
        let probe = DuckProbe()
        let c = make(clock: clock, probe: probe, showMs: 15_000)

        c.onDoorbellEvent(event: ding, title: "Door", cameraEntity: "camera.front_door")
        await advance(clock, by: 250)
        XCTAssertEqual(c.phase, .showing)

        c.dismiss()
        await Task.yield()
        XCTAssertEqual(c.phase, .dismissing)
        XCTAssertEqual(probe.unduckCount, 1)

        await advance(clock, by: 300)
        XCTAssertEqual(c.phase, .idle)
    }

    func testDismissDuringAnnouncingUnducks() async {
        let clock = TestDoorbellClock()
        let probe = DuckProbe()
        let c = make(clock: clock, probe: probe, showMs: 15_000)

        c.onDoorbellEvent(event: ding, title: "Door", cameraEntity: "camera.front_door")
        XCTAssertEqual(c.phase, .announcing)

        // Android: dismiss() during Announcing enters Dismissing and unducks
        // *immediately* on entry. Idle is only after the dismiss-animation delay.
        c.dismiss()
        XCTAssertEqual(c.phase, .dismissing, "dismiss during announce must enter Dismissing, not skip to Idle")
        XCTAssertEqual(probe.unduckCount, 1, "unduck fires on Dismissing entry — volume restored immediately")
        XCTAssertTrue(c.isVisible, "overlay stays mounted for the dismiss animation")

        await advance(clock, by: 300)
        XCTAssertEqual(c.phase, .idle, "Idle only after the dismiss-animation delay")
        XCTAssertFalse(c.isVisible)
        XCTAssertEqual(probe.unduckCount, 1, "unduck once on the dismiss path")
    }

    func testCoalesceWhileShowingResetsTimerWithoutDoubleDuck() async {
        let clock = TestDoorbellClock()
        let probe = DuckProbe()
        let c = make(clock: clock, probe: probe, showMs: 5_000)

        c.onDoorbellEvent(event: ding, title: "Door", cameraEntity: "camera.front_door")
        await advance(clock, by: 250)
        XCTAssertEqual(probe.ducks.count, 1)

        await advance(clock, by: 1_000)
        c.onDoorbellEvent(
            event: DoorbellEvent(entityId: "binary_sensor.side_door", newState: "on"),
            title: "Door",
            cameraEntity: "camera.front_door"
        )
        await Task.yield()
        XCTAssertEqual(probe.ducks.count, 1, "no second duck")
        XCTAssertEqual(c.phase, .showing)
        XCTAssertEqual(c.state.subtitle, "binary_sensor.side_door")

        // Original remaining time was 4s; coalesce restarts full 5s.
        await advance(clock, by: 4_500)
        XCTAssertEqual(c.phase, .showing)

        await advance(clock, by: 500)
        XCTAssertEqual(c.phase, .dismissing)
        XCTAssertEqual(probe.unduckCount, 1)
    }

    func testDismissWhileIdleIsNoOp() {
        let clock = TestDoorbellClock()
        let probe = DuckProbe()
        let c = make(clock: clock, probe: probe, showMs: 1_000)
        c.dismiss()
        XCTAssertEqual(probe.unduckCount, 0)
        XCTAssertEqual(c.phase, .idle)
    }

    func testDismissWhileDismissingDoesNotDoubleUnduck() async {
        let clock = TestDoorbellClock()
        let probe = DuckProbe()
        let c = make(clock: clock, probe: probe, showMs: 2_000)
        c.onDoorbellEvent(event: ding, title: "Door", cameraEntity: "cam")
        await advance(clock, by: 250)
        c.dismiss()
        XCTAssertEqual(probe.unduckCount, 1)
        c.dismiss()
        XCTAssertEqual(probe.unduckCount, 1)
    }

    func testResetUnducksWhenVisible() async {
        let clock = TestDoorbellClock()
        let probe = DuckProbe()
        let c = make(clock: clock, probe: probe, showMs: 15_000)
        c.onDoorbellEvent(event: ding, title: "Door", cameraEntity: "cam")
        await advance(clock, by: 250)
        c.reset()
        XCTAssertEqual(c.phase, .idle)
        XCTAssertFalse(c.isVisible)
        XCTAssertEqual(probe.unduckCount, 1)
    }

    func testResetWhileIdleDoesNotUnduck() {
        let clock = TestDoorbellClock()
        let probe = DuckProbe()
        let c = make(clock: clock, probe: probe)
        c.reset()
        XCTAssertEqual(probe.unduckCount, 0)
    }

    func testEventDuringDismissingStartsFreshShowAndDucksAgain() async {
        let clock = TestDoorbellClock()
        let probe = DuckProbe()
        let c = make(clock: clock, probe: probe, showMs: 2_000)
        c.onDoorbellEvent(event: ding, title: "Door", cameraEntity: "cam")
        await advance(clock, by: 250)
        c.dismiss()
        XCTAssertEqual(c.phase, .dismissing)
        XCTAssertEqual(probe.ducks.count, 1)
        c.onDoorbellEvent(event: ding, title: "Again", cameraEntity: "cam")
        XCTAssertEqual(c.phase, .announcing)
        XCTAssertEqual(probe.ducks.count, 2)
        XCTAssertEqual(c.state.title, "Again")
    }

    func testDuckFactorClampedToMinimum() {
        let clock = TestDoorbellClock()
        let probe = DuckProbe()
        let c = make(clock: clock, probe: probe, factor: 0)
        c.onDoorbellEvent(event: ding, title: "Door", cameraEntity: "cam")
        XCTAssertEqual(probe.ducks.count, 1)
        XCTAssertEqual(probe.ducks[0], 0.05, accuracy: 0.0001)
    }
}
