// ABOUTME: FluidConductor gates — golden-vector replay against the canonical C++
// ABOUTME: conductor (scripts/gen5-fluid/test_vectors.json) + behavioral invariants.

import XCTest

final class FluidConductorTests: XCTestCase {
    // MARK: - Golden vectors (the cross-platform contract)

    private struct Trace {
        let name: String
        let seed: UInt32
        let fps: Int
        let walkers: Int
        let arms: Int
        let low: Bool
        let aspect: Float
        let frames: [[String: Any]]
    }

    private func loadTraces() throws -> [Trace] {
        let bundle = Bundle(for: FluidConductorTests.self)
        guard let url = bundle.url(forResource: "test_vectors", withExtension: "json") else {
            XCTFail("test_vectors.json missing from test bundle — check project.yml resources")
            throw NSError(domain: "FluidConductorTests", code: 1)
        }
        let root = try XCTUnwrap(
            try JSONSerialization.jsonObject(with: Data(contentsOf: url)) as? [String: Any])
        // Vectors were generated for a specific tuned param table.
        XCTAssertEqual(root["params_hash"] as? String, FP.params_hash,
                       "test_vectors.json was generated for a different params.json — "
                       + "re-run scripts/gen5-fluid/tools/gen_vectors.cpp")
        let raw = try XCTUnwrap(root["traces"] as? [[String: Any]])
        return try raw.map { t in
            Trace(
                name: try XCTUnwrap(t["name"] as? String),
                seed: UInt32(try XCTUnwrap(t["seed"] as? Int)),
                fps: try XCTUnwrap(t["fps"] as? Int),
                walkers: try XCTUnwrap(t["walkers"] as? Int),
                arms: try XCTUnwrap(t["arms"] as? Int),
                low: try XCTUnwrap(t["low"] as? Bool),
                aspect: Float(try XCTUnwrap(t["aspect"] as? Double)),
                frames: try XCTUnwrap(t["frames"] as? [[String: Any]])
            )
        }
    }

    private func flt(_ v: Any?) -> Float {
        if let d = v as? Double { return Float(d) }
        if let i = v as? Int { return Float(i) }
        return .nan
    }

    private func assertClose(_ got: Float, _ want: Float, abs absTol: Float, rel relTol: Float,
                             _ message: @autoclosure () -> String,
                             file: StaticString = #filePath, line: UInt = #line) {
        let tol = absTol + relTol * abs(want)
        XCTAssertEqual(got, want, accuracy: tol, message(), file: file, line: line)
    }

    /// Replay every recorded trace through the Swift conductor: identical splat
    /// streams + drives (within float32 cross-libm tolerance) prove the port.
    func testGoldenVectorReplay() throws {
        for trace in try loadTraces() {
            let conductor = FluidConductor(seed: trace.seed, walkers: trace.walkers,
                                           arms: trace.arms, low: trace.low,
                                           aspect: trace.aspect, fps: trace.fps)
            let dt = 1.0 / Float(trace.fps)
            var splats: [FluidSplat] = []
            for (i, frame) in trace.frames.enumerated() {
                let input = try XCTUnwrap(frame["in"] as? [Any])
                let feat = FluidFrameFeatures(
                    nE: flt(input[0]), nB: flt(input[1]), nM: flt(input[2]), nT: flt(input[3]),
                    nS: flt(input[4]), nP: flt(input[5]), cent: flt(input[6]), nFlux: flt(input[7]),
                    beatEdge: (input[8] as? Int) == 1
                )
                let drives = conductor.frame(feat, dt: dt, simTime: Double(i) / Double(trace.fps),
                                             into: &splats)

                let wantDrives = try XCTUnwrap(frame["drives"] as? [Any])
                let ctx = "\(trace.name) frame \(i)"
                assertClose(drives.curl, flt(wantDrives[0]), abs: 1e-3, rel: 1e-3, "\(ctx) curl")
                assertClose(drives.velDiss, flt(wantDrives[1]), abs: 1e-4, rel: 1e-3, "\(ctx) velDiss")
                assertClose(drives.dyeDiss, flt(wantDrives[2]), abs: 1e-4, rel: 1e-3, "\(ctx) dyeDiss")

                let wantSplats = try XCTUnwrap(frame["splats"] as? [[Any]])
                XCTAssertEqual(splats.count, wantSplats.count, "\(ctx) splat count")
                guard splats.count == wantSplats.count else { return }
                for (k, want) in wantSplats.enumerated() {
                    let got = splats[k]
                    assertClose(got.x, flt(want[0]), abs: 2e-3, rel: 1e-3, "\(ctx) splat \(k) x")
                    assertClose(got.y, flt(want[1]), abs: 2e-3, rel: 1e-3, "\(ctx) splat \(k) y")
                    assertClose(got.dx, flt(want[2]), abs: 0.5, rel: 2e-3, "\(ctx) splat \(k) dx")
                    assertClose(got.dy, flt(want[3]), abs: 0.5, rel: 2e-3, "\(ctx) splat \(k) dy")
                    assertClose(got.r, flt(want[4]), abs: 2e-3, rel: 1e-3, "\(ctx) splat \(k) r")
                    assertClose(got.g, flt(want[5]), abs: 2e-3, rel: 1e-3, "\(ctx) splat \(k) g")
                    assertClose(got.b, flt(want[6]), abs: 2e-3, rel: 1e-3, "\(ctx) splat \(k) b")
                    assertClose(got.radiusScale, flt(want[7]), abs: 1e-3, rel: 1e-3,
                                "\(ctx) splat \(k) radius")
                }
            }
        }
    }

    // MARK: - Behavioral invariants (belt and braces over the vectors)

    private func makeConductor(low: Bool = false, seed: UInt32 = 1) -> FluidConductor {
        FluidConductor(seed: seed, walkers: low ? 2 : 3, arms: low ? 8 : 12,
                       low: low, aspect: 16.0 / 9.0, fps: 30)
    }

    private func musicFeatures(beat: Bool = false, flux: Float = 1.0) -> FluidFrameFeatures {
        FluidFrameFeatures(nE: 0.5, nB: 0.5, nM: 0.5, nT: 0.3, nS: 0.4, nP: 0.4,
                           cent: 0.5, nFlux: flux, beatEdge: beat)
    }

    func testDeterministicUnderSameSeed() {
        let a = makeConductor(), b = makeConductor()
        var sa: [FluidSplat] = [], sb: [FluidSplat] = []
        for i in 0..<120 {
            let t = Double(i) / 30.0
            let f = musicFeatures(beat: i % 15 == 0)
            _ = a.frame(f, dt: 1.0 / 30.0, simTime: t, into: &sa)
            _ = b.frame(f, dt: 1.0 / 30.0, simTime: t, into: &sb)
            XCTAssertEqual(sa.count, sb.count, "frame \(i)")
            for k in 0..<sa.count {
                XCTAssertEqual(sa[k].x, sb[k].x, "frame \(i) splat \(k)")
                XCTAssertEqual(sa[k].dx, sb[k].dx, "frame \(i) splat \(k)")
            }
        }
    }

    func testBeatRefractoryLimitsPulses() {
        let c = makeConductor()
        var splats: [FluidSplat] = []
        var pulseFrames = 0
        // A beat edge on EVERY frame at 30 fps — the 250 ms refractory must
        // hold pulses to at most one per 8 frames.
        for i in 0..<60 {
            _ = c.frame(musicFeatures(beat: true), dt: 1.0 / 30.0,
                        simTime: Double(i) / 30.0, into: &splats)
            if splats.count > 3 { pulseFrames += 1 }
        }
        XCTAssertGreaterThan(pulseFrames, 0, "beats must produce pulses at all")
        XCTAssertLessThanOrEqual(pulseFrames, 9, "250 ms refractory violated")
    }

    func testBurstRefractory() {
        let c = makeConductor()
        var splats: [FluidSplat] = []
        var burstFrames = 0
        // Continuous over-threshold flux + energy: the 4 s refractory allows at
        // most 2 bursts in 6 s. (Gates are strict >, so nE must exceed 0.5.)
        var loud = musicFeatures(flux: 3.0)
        loud.nE = 0.7
        for i in 0..<180 {
            _ = c.frame(loud, dt: 1.0 / 30.0,
                        simTime: Double(i) / 30.0, into: &splats)
            if splats.count > 3 { burstFrames += 1 }
        }
        XCTAssertGreaterThan(burstFrames, 0)
        XCTAssertLessThanOrEqual(burstFrames, 2, "4 s burst refractory violated")
    }

    func testSilenceCalmProfile() {
        let c = makeConductor()
        var splats: [FluidSplat] = []
        let silent = FluidFrameFeatures(nE: 0, nB: 0, nM: 0, nT: 0, nS: 0.0, nP: 0,
                                        cent: 0.3, nFlux: 0, beatEdge: false)
        var drives = FluidFrameDrives(curl: 0, velDiss: 0, dyeDiss: 0)
        for i in 0..<300 { // 10 s of silence at 30 fps
            drives = c.frame(silent, dt: 1.0 / 30.0, simTime: Double(i) / 30.0, into: &splats)
            // Walkers NEVER stop painting (never-black is structural).
            XCTAssertEqual(splats.count, 3, "frame \(i)")
        }
        // Calm profile fully blended: calm curl, calm dissipations.
        XCTAssertEqual(drives.curl, FP.calm_curl, accuracy: 0.5)
        XCTAssertEqual(drives.velDiss, FP.vel_dissipation_calm, accuracy: 0.05)
        XCTAssertEqual(drives.dyeDiss, FP.dye_dissipation_calm, accuracy: 0.05)
        // And beats/bursts stay off in calm mode.
        _ = c.frame(FluidFrameFeatures(nE: 0.9, nB: 0.9, nM: 0, nT: 0, nS: 0.0, nP: 0,
                                       cent: 0.3, nFlux: 9, beatEdge: true),
                    dt: 1.0 / 30.0, simTime: 10.1, into: &splats)
        XCTAssertEqual(splats.count, 3, "pulses/bursts must stay disabled while calm")
    }

    func testSplatCapPerFrame() {
        for low in [false, true] {
            let c = makeConductor(low: low)
            var splats: [FluidSplat] = []
            let walkers = low ? 2 : 3
            let arms = low ? 8 : 12
            let cap = walkers + arms + (low ? 8 : 16)
            var loud = musicFeatures(beat: true, flux: 3.0)
            loud.nE = 0.9
            for i in 0..<300 {
                _ = c.frame(loud, dt: 1.0 / 30.0,
                            simTime: Double(i) / 30.0, into: &splats)
                XCTAssertLessThanOrEqual(splats.count, cap, "low=\(low) frame \(i)")
            }
        }
    }

    func testConditionerUsesMeasuredGains() {
        // The gen-5 finding: raw analyzer outputs idle ~2 orders of magnitude
        // below nominal. The measured-magnitude table must land mid-range.
        var raw = FluidAudioFeatures()
        raw.energy = 0.0016
        raw.bass = 0.04
        raw.mid = 0.002
        raw.treble = 0.0008
        raw.slowEnergy = 0.0016
        raw.phrase = 0.012
        raw.centroid = 0.5
        raw.fluxRatio = 1.2
        let f = FluidConditioner.condition(raw, beatEdge: true)
        XCTAssertEqual(f.nE, powf(0.48, 0.8), accuracy: 1e-4)
        XCTAssertEqual(f.nB, powf(0.48, 0.8), accuracy: 1e-4)
        XCTAssertEqual(f.nM, powf(0.30, 0.8), accuracy: 1e-4)
        XCTAssertEqual(f.nT, powf(0.32, 0.8), accuracy: 1e-4)
        XCTAssertEqual(f.nS, powf(0.48, 0.8), accuracy: 1e-4)
        XCTAssertEqual(f.nP, powf(0.36, 0.8), accuracy: 1e-4)
        XCTAssertEqual(f.cent, 0.5) // passthrough
        XCTAssertEqual(f.nFlux, 1.2)
        XCTAssertTrue(f.beatEdge)
        // Clamp: loud input saturates at 1.
        XCTAssertEqual(FluidConditioner.shape(0.02, gain: 300), 1.0)
        XCTAssertEqual(FluidConditioner.shape(0, gain: 300), 0.0)
    }
}
