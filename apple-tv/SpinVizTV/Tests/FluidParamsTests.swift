// ABOUTME: Fluid param-table gates — generated FluidParams.swift freshness (sha1 vs
// ABOUTME: canonical params.json), tier-table completeness, palettes, degrade ladder.

import CryptoKit
import XCTest

final class FluidParamsTests: XCTestCase {
    private func canonicalParamsData() throws -> Data {
        let bundle = Bundle(for: FluidParamsTests.self)
        guard let url = bundle.url(forResource: "params", withExtension: "json") else {
            XCTFail("canonical params.json missing from test bundle — check project.yml resources")
            throw NSError(domain: "FluidParamsTests", code: 1)
        }
        return try Data(contentsOf: url)
    }

    /// THE freshness gate: FluidParams.swift must have been regenerated after the
    /// last params.json edit (gen_params.py embeds the sha1 of the JSON bytes).
    func testGeneratedParamsAreFresh() throws {
        let data = try canonicalParamsData()
        let digest = Insecure.SHA1.hash(data: data)
        let hex = digest.map { String(format: "%02x", $0) }.joined()
        XCTAssertEqual(String(hex.prefix(8)), FP.params_hash,
                       "params.json changed — re-run scripts/gen5-fluid/tools/gen_params.py")
    }

    /// Every generated constant must match the canonical JSON (spot-checking the
    /// values the tvOS host actually branches on, plus a full tier-table diff).
    func testTierTableMatchesCanonicalJSON() throws {
        let json = try JSONSerialization.jsonObject(with: canonicalParamsData()) as? [String: Any]
        let tiers = try XCTUnwrap(json?["tiers"] as? [String: [String: Any]])
        XCTAssertEqual(tiers.count, FP.tiers.count)
        for spec in FP.tiers {
            let t = try XCTUnwrap(tiers[spec.name], "tier \(spec.name) missing from JSON")
            XCTAssertEqual(spec.sim, t["sim"] as? Int, spec.name)
            XCTAssertEqual(spec.dye, t["dye"] as? Int, spec.name)
            XCTAssertEqual(spec.bloom, t["bloom"] as? Int, spec.name)
            XCTAssertEqual(spec.jacobi, t["jacobi"] as? Int, spec.name)
            XCTAssertEqual(spec.blurLadder, t["blur_ladder"] as? [Int], spec.name)
            XCTAssertEqual(spec.fps, t["fps"] as? Int, spec.name)
            XCTAssertEqual(spec.walkers, t["walkers"] as? Int, spec.name)
        }
        XCTAssertNotNil(FP.tier(named: "tvos_hd"))
        XCTAssertNotNil(FP.tier(named: "tvos_4k"))
    }

    func testPalettes() {
        XCTAssertEqual(FP.palette_count, FP.palettes.count)
        XCTAssertEqual(FP.palettes.map(\.name),
                       ["Aurora Drift", "Ember Drift", "Deep Sea", "Moon Milk"])
        for p in FP.palettes {
            XCTAssertGreaterThan(p.h1, p.h0, p.name) // a window, not a point
            XCTAssertGreaterThan(p.sat, 0, p.name)
        }
    }

    func testDegradeLadderConstantsAreActualDegrades() {
        // Step 1 must never RAISE Jacobi above any tier's own count ceiling logic.
        let minJacobi = FP.tiers.map(\.jacobi).min() ?? 0
        XCTAssertLessThanOrEqual(FP.degrade_step_jacobi, minJacobi)
        XCTAssertEqual(FP.degrade_step_blur_ladder, [1])
        XCTAssertLessThan(FP.degrade_step_sim_scale, 1.0)
        XCTAssertGreaterThan(FP.degrade_hysteresis_s, 0)
        XCTAssertGreaterThan(FP.degrade_recover_s, FP.degrade_hysteresis_s,
                             "recovery must be slower than degrade (no oscillation)")
    }

    func testAudioGainsMatchTheMeasuredTable() {
        // Design §3.1: these are MEASURED calibration values; a silent drift here
        // ships a dead scene. Pin them to the tuned table (params sha1 3cfb49ad).
        XCTAssertEqual(FP.gain_energy, 300)
        XCTAssertEqual(FP.gain_bass, 12)
        XCTAssertEqual(FP.gain_mid, 150)
        XCTAssertEqual(FP.gain_treble, 400)
        XCTAssertEqual(FP.gain_slow, 300)
        XCTAssertEqual(FP.gain_phrase, 30)
        XCTAssertEqual(FP.gain_shape_pow, 0.8, accuracy: 1e-6)
    }
}
