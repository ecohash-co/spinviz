// ABOUTME: Fluid tier mapping (model string → params tier), grid sizing, and the
// ABOUTME: adaptive degrade ladder — pure logic, mirrors DeviceTierTests.

import XCTest

final class FluidTierTests: XCTestCase {
    func testAppleTVHDGetsHDTier() {
        XCTAssertEqual(FluidTier.tierName(forModel: "AppleTV5,3"), "tvos_hd")
        let spec = FluidTier.spec(forModel: "AppleTV5,3")
        XCTAssertEqual(spec.name, "tvos_hd")
        XCTAssertEqual(spec.fps, 30)
    }

    func testFourKModelsAndFutureAndSimulatorGet4KTier() {
        for model in ["AppleTV6,2", "AppleTV11,1", "AppleTV14,1", "AppleTV15,1", "arm64", "x86_64"] {
            XCTAssertEqual(FluidTier.tierName(forModel: model), "tvos_4k", "model \(model)")
            XCTAssertEqual(FluidTier.spec(forModel: model).fps, 60, "model \(model)")
        }
    }

    func testTierSpecsComeFromParamsTable() {
        let hd = FluidTier.spec(forModel: "AppleTV5,3")
        XCTAssertEqual(hd.sim, 112)
        XCTAssertEqual(hd.dye, 640)
        XCTAssertEqual(hd.bloom, 128)
        XCTAssertEqual(hd.jacobi, 14)
        XCTAssertEqual(hd.blurLadder, [1, 2])
        XCTAssertEqual(hd.walkers, 3)
        let fourK = FluidTier.spec(forModel: "AppleTV14,1")
        XCTAssertEqual(fourK.sim, 192)
        XCTAssertEqual(fourK.dye, 1200)
        XCTAssertEqual(fourK.bloom, 192)
        XCTAssertEqual(fourK.jacobi, 26)
        XCTAssertEqual(fourK.blurLadder, [1, 2, 3])
    }

    // MARK: - Grid sizing (short-dimension semantics, rig get_res port)

    func testGridSizeLandscape() {
        let sim = FluidTier.gridSize(short: 112, drawableWidth: 1920, drawableHeight: 1080)
        XCTAssertEqual(sim.height, 112)
        XCTAssertEqual(sim.width, 199) // round(112 × 16/9)
        let sim4k = FluidTier.gridSize(short: 192, drawableWidth: 3840, drawableHeight: 2160)
        XCTAssertEqual(sim4k.height, 192)
        XCTAssertEqual(sim4k.width, 341)
    }

    func testGridSizePortraitKeepsShortDimension() {
        let g = FluidTier.gridSize(short: 96, drawableWidth: 1080, drawableHeight: 1920)
        XCTAssertEqual(g.width, 96)
        XCTAssertEqual(g.height, 171)
    }

    func testGridSizeZeroDrawableIsSafe() {
        let g = FluidTier.gridSize(short: 96, drawableWidth: 0, drawableHeight: 0)
        XCTAssertEqual(g.width, 96)
        XCTAssertEqual(g.height, 96)
    }

    // MARK: - Degrade ladder

    private func spec4k() -> FluidTierSpec { FluidTier.spec(forModel: "AppleTV14,1") }

    func testLadderStaysAtZeroWhenHittingTarget() {
        var ladder = FluidDegradeLadder()
        let target: Float = 1.0 / 60.0
        for _ in 0..<3600 {
            XCTAssertNil(ladder.update(frameTime: target, target: target))
        }
        XCTAssertEqual(ladder.level, 0)
    }

    func testLadderStepsDownAfterSustainedMissAndRecovers() {
        var ladder = FluidDegradeLadder()
        let target: Float = 1.0 / 60.0
        let slow = target * 2 // 30 fps against a 60 fps target: a hard miss
        var changes: [Int] = []
        // ~6 s of sustained missing → one step (5 s hysteresis).
        for _ in 0..<Int(6.0 / slow) {
            if let l = ladder.update(frameTime: slow, target: target) { changes.append(l) }
        }
        XCTAssertEqual(changes, [1])
        XCTAssertEqual(ladder.jacobi(for: spec4k()), 8)
        XCTAssertEqual(ladder.blurLadder(for: spec4k()), spec4k().blurLadder)
        XCTAssertEqual(ladder.simScale(), 1.0)
        // 31 s of headroom → recovery back to full tier.
        for _ in 0..<Int(31.0 / target) {
            if let l = ladder.update(frameTime: target, target: target) { changes.append(l) }
        }
        XCTAssertEqual(changes, [1, 0])
        XCTAssertEqual(ladder.jacobi(for: spec4k()), spec4k().jacobi)
    }

    func testLadderIsMonotonicAndBottomsOutAtSimScale() {
        var ladder = FluidDegradeLadder()
        let target: Float = 1.0 / 60.0
        let slow = target * 3
        var seen: [Int] = []
        for _ in 0..<Int(60.0 / slow) {
            if let l = ladder.update(frameTime: slow, target: target) { seen.append(l) }
        }
        XCTAssertEqual(seen, [1, 2, 3], "steps must walk the ladder one notch at a time")
        XCTAssertEqual(ladder.level, FluidDegradeLadder.maxLevel)
        XCTAssertEqual(ladder.blurLadder(for: spec4k()), FP.degrade_step_blur_ladder)
        XCTAssertEqual(ladder.simScale(), FP.degrade_step_sim_scale)
    }
}
