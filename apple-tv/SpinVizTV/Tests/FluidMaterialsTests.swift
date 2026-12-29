// ABOUTME: Fluid material gates — Aurora is exactly params.json with every engine hook
// ABOUTME: inert, each overlay matches its JSON and inherits the rest, hashes are fresh.

import CryptoKit
import XCTest

/// A material is the canonical Aurora param table with a handful of keys
/// overridden plus its own display pass, so the contract worth pinning is:
///
///  - Aurora is EXACTLY params.json, with every engine hook at its inert
///    default (the rig proves this renders byte-identically to the
///    pre-material baseline; this proves the Swift table agrees);
///  - each material overrides exactly the keys its JSON names and INHERITS
///    every other key — a codegen bug that dropped an override or leaked one
///    across materials would otherwise be invisible;
///  - the generated overlay hashes are fresh against the JSON;
///  - the catalog carries one row per material under its shipped label.
final class FluidMaterialsTests: XCTestCase {

    private var bundle: Bundle { Bundle(for: FluidMaterialsTests.self) }

    override func tearDown() {
        // Several tests mark rows unavailable; a later test must start clean.
        CinematicCatalog.resetUnavailable()
        super.tearDown()
    }

    private func materialsDir() throws -> URL {
        let url = try XCTUnwrap(bundle.resourceURL)
            .appendingPathComponent("materials", isDirectory: true)
        guard FileManager.default.fileExists(atPath: url.path) else {
            XCTFail("materials/ missing from test bundle — check project.yml resources")
            throw NSError(domain: "FluidMaterialsTests", code: 1)
        }
        return url
    }

    /// Ids that ship an overlay JSON.
    private func materialIDs() throws -> [String] {
        let dir = try materialsDir()
        let fm = FileManager.default
        return try fm.contentsOfDirectory(atPath: dir.path).filter { id in
            fm.fileExists(
                atPath: dir.appendingPathComponent(id)
                    .appendingPathComponent("material_params.json").path
            )
        }.sorted()
    }

    private func overlayData(_ id: String) throws -> Data {
        try Data(contentsOf: try materialsDir().appendingPathComponent(id)
            .appendingPathComponent("material_params.json"))
    }

    private func canonicalJSON() throws -> [String: Any] {
        let url = try XCTUnwrap(bundle.url(forResource: "params", withExtension: "json"))
        return try XCTUnwrap(
            JSONSerialization.jsonObject(with: Data(contentsOf: url)) as? [String: Any])
    }

    /// Every numeric field of a material, keyed by name (via Mirror, so the
    /// test does not have to restate the 60-odd generated field list).
    private func numericFields(_ mat: FluidMaterial) -> [String: Float] {
        var out: [String: Float] = [:]
        for child in Mirror(reflecting: mat).children {
            guard let label = child.label else { continue }
            if let f = child.value as? Float {
                out[label] = f
            } else if let i = child.value as? Int {
                out[label] = Float(i)
            }
        }
        return out
    }

    /// Scalar sim/display/conductor keys of a param table.
    private func scalarKeys(_ table: [String: Any]) -> [String: Float] {
        var out: [String: Float] = [:]
        for section in ["sim", "display", "conductor"] {
            guard let obj = table[section] as? [String: Any] else { continue }
            for (k, v) in obj {
                if let n = v as? NSNumber, !(v is [Any]) {
                    out[k] = n.floatValue
                }
            }
        }
        return out
    }

    // MARK: - Aurora is the canonical table

    func testAuroraIsExactlyTheCanonicalParamTable() throws {
        let canon = try canonicalJSON()
        let fields = numericFields(FluidMaterials.aurora)
        for (k, v) in scalarKeys(canon) {
            let got = try XCTUnwrap(fields[k], "FluidMaterial has no field \(k)")
            XCTAssertEqual(v, got, accuracy: 0, "aurora.\(k) must equal params.json")
        }
        let disp = try XCTUnwrap(canon["display"] as? [String: Any])
        XCTAssertEqual(FluidMaterials.aurora.glow_a, (disp["glow_a"] as? [Double])?.map(Float.init))
        XCTAssertEqual(FluidMaterials.aurora.glow_b, (disp["glow_b"] as? [Double])?.map(Float.init))
        let pals = try XCTUnwrap(canon["palettes"] as? [[String: Any]])
        XCTAssertEqual(pals.count, FluidMaterials.aurora.palettes.count)
        XCTAssertEqual(FluidMaterials.aurora.displayShader, "display.frag")
        XCTAssertEqual(FluidMaterials.aurora.overlayHash, "")
    }

    func testAuroraLeavesEveryEngineHookInert() {
        let a = FluidMaterials.aurora
        // At these values the C++ rig reproduces the pre-material Aurora stats
        // TSV byte-for-byte; the Swift conductor must start from the same place
        // or the two platforms diverge.
        XCTAssertEqual(a.dye_clamp_hue, 0, "splat ceiling stays per-channel min")
        XCTAssertEqual(a.hue_quantize, 0, "no hue quantization")
        XCTAssertEqual(a.hue_value_ramp, 0, "no value ramp")
        XCTAssertEqual(a.hue_sat_ramp, 0, "no saturation ramp")
        XCTAssertEqual(a.walker_speed_slow_weight, 0, "fold rate from nMid")
        XCTAssertEqual(a.dye_level_slow_weight, 0.5, "Aurora's nSlow dye weight")
        XCTAssertEqual(a.pulse_edge, 0, "beat is a radial splash")
        XCTAssertEqual(a.pulse_ember, 0, "no ember tint on pulses")
        XCTAssertEqual(a.burst_ember, 0, "no ember tint on bursts")
        XCTAssertEqual(a.walker_radius_calm, 1, "walkers keep full radius in calm")
        XCTAssertGreaterThanOrEqual(a.calm_walkers, 3, "all walkers paint in calm")
        XCTAssertFalse(a.usesBuoyancy)
        XCTAssertFalse(a.usesDyeClampHue)
        XCTAssertEqual(a.walker_x_center, 0.5)
        XCTAssertEqual(a.walker_x_amp, 0.42)
        XCTAssertEqual(a.walker_y_center, 0.5)
        XCTAssertEqual(a.walker_y_amp, 0.38)
    }

    // MARK: - Overlays

    func testEveryShippedMaterialHasAGeneratedEntry() throws {
        let ids = try materialIDs()
        XCTAssertFalse(ids.isEmpty, "expected the shipped materials on disk")
        for id in ids {
            XCTAssertNotNil(FluidMaterials.byId(id),
                            "FluidMaterials is missing '\(id)' — re-run gen_params.py")
        }
        XCTAssertEqual((["aurora"] + ids).sorted(),
                       FluidMaterials.all.map(\.id).sorted(),
                       "FluidMaterials.all must be Aurora plus every shipped overlay")
    }

    func testEachMaterialOverridesItsOverlayKeysAndInheritsTheRest() throws {
        let canonScalars = scalarKeys(try canonicalJSON())
        for id in try materialIDs() {
            let mat = try XCTUnwrap(FluidMaterials.byId(id))
            let fields = numericFields(mat)
            let over = try XCTUnwrap(
                JSONSerialization.jsonObject(with: try overlayData(id)) as? [String: Any])
            var overridden = Set<String>()
            for section in ["sim", "display", "conductor"] {
                guard let obj = over[section] as? [String: Any] else { continue }
                for (k, v) in obj {
                    if let arr = v as? [Double] {
                        let got: [Float]? = (k == "glow_a") ? mat.glow_a
                            : (k == "glow_b") ? mat.glow_b : nil
                        XCTAssertEqual(arr.map(Float.init), got, "\(id).\(k)")
                    } else if let n = v as? NSNumber {
                        let got = try XCTUnwrap(fields[k], "\(id): no field \(k)")
                        XCTAssertEqual(n.floatValue, got, accuracy: 0,
                                       "\(id).\(k) must match its overlay")
                    }
                    overridden.insert(k)
                }
            }
            XCTAssertFalse(overridden.isEmpty, "\(id) overrides nothing — is its JSON empty?")
            // Everything it did NOT name must still be canonical.
            for (k, v) in canonScalars where !overridden.contains(k) {
                let got = try XCTUnwrap(fields[k], "\(id): no field \(k)")
                XCTAssertEqual(v, got, accuracy: 0,
                               "\(id).\(k) is not in its overlay, so it must equal params.json")
            }
        }
    }

    func testOverlayHashesAreFresh() throws {
        for id in try materialIDs() {
            let mat = try XCTUnwrap(FluidMaterials.byId(id))
            let hex = Insecure.SHA1.hash(data: try overlayData(id))
                .map { String(format: "%02x", $0) }.joined()
            XCTAssertEqual(String(hex.prefix(8)), mat.overlayHash,
                           "FluidMaterials.swift is stale for '\(id)' — re-run gen_params.py")
        }
    }

    func testPaletteOverridesReplaceTheCanonicalListWholesale() throws {
        for id in try materialIDs() {
            let mat = try XCTUnwrap(FluidMaterials.byId(id))
            let over = try XCTUnwrap(
                JSONSerialization.jsonObject(with: try overlayData(id)) as? [String: Any])
            guard let pals = over["palettes"] as? [[String: Any]] else {
                XCTAssertEqual(mat.palettes.map(\.name), FP.palettes.map(\.name),
                               "\(id) keeps Aurora's palettes")
                continue
            }
            XCTAssertEqual(pals.count, mat.palettes.count, "\(id) palette count")
            for (i, want) in pals.enumerated() {
                XCTAssertEqual(want["name"] as? String, mat.palettes[i].name, "\(id) palette \(i)")
                XCTAssertEqual((want["h0"] as? NSNumber)?.floatValue, mat.palettes[i].h0)
                XCTAssertEqual((want["h1"] as? NSNumber)?.floatValue, mat.palettes[i].h1)
                XCTAssertEqual((want["sat"] as? NSNumber)?.floatValue, mat.palettes[i].sat)
            }
        }
    }

    /// The C++ hsv2rgb wraps with `h -= floor(h)`. Clamping instead of wrapping
    /// turns Molten Ochre's oxblood vein yellow, so the emitter must carry
    /// out-of-range endpoints through unmodified.
    func testMarblePalettesKeepHuesOutsideZeroToOne() throws {
        guard let marble = FluidMaterials.byId("marble") else { return }
        XCTAssertTrue(marble.palettes.contains { $0.h0 < 0 || $0.h1 > 1 },
                      "marble must keep at least one out-of-range hue endpoint")
        let wrapped = fluidHsvToRgb(h: -0.015, s: 0.9, v: 1.0)
        let same = fluidHsvToRgb(h: 0.985, s: 0.9, v: 1.0)
        XCTAssertEqual(wrapped.r, same.r, accuracy: 1e-5, "hue must wrap, not clamp")
        XCTAssertEqual(wrapped.g, same.g, accuracy: 1e-5)
        XCTAssertEqual(wrapped.b, same.b, accuracy: 1e-5)
    }

    // MARK: - The overlay must reach the conductor

    private func conductor(_ mat: FluidMaterial) -> FluidConductor {
        FluidConductor(seed: 1, walkers: 3, arms: mat.pulse_arms, low: false,
                       aspect: 16.0 / 9.0, fps: 30, mat: mat)
    }

    private func loudFrame(beat: Bool) -> FluidFrameFeatures {
        var f = FluidFrameFeatures()
        f.nE = 0.8; f.nB = 0.7; f.nM = 0.6; f.nT = 0.5; f.nS = 0.6; f.nP = 0.4
        f.cent = 0.4; f.nFlux = 0.5; f.beatEdge = beat
        return f
    }

    private func step(_ mat: FluidMaterial,
                      beat: Bool = false) -> (FluidFrameDrives, [FluidSplat]) {
        let c = conductor(mat)
        var out: [FluidSplat] = []
        let drives = c.frame(loudFrame(beat: beat), dt: 1.0 / 30.0, simTime: 1.0, into: &out)
        return (drives, out)
    }

    func testBuoyancyDriveIsSmokeOnly() throws {
        XCTAssertEqual(step(FluidMaterials.aurora).0.buoy, 0, "Aurora must never lift the field")
        if let smoke = FluidMaterials.byId("smoke") {
            XCTAssertGreaterThan(step(smoke).0.buoy, 0,
                                 "smoke must drive buoyancy on a loud frame")
        }
        for id in try materialIDs() {
            let mat = try XCTUnwrap(FluidMaterials.byId(id))
            guard !mat.usesBuoyancy else { continue }
            XCTAssertEqual(step(mat).0.buoy, 0,
                           "\(id) declares no buoyancy so its drive must be 0")
        }
    }

    func testMarbleTurnsTheBeatIntoAnEdgePour() throws {
        guard let marble = FluidMaterials.byId("marble") else { return }
        XCTAssertGreaterThan(marble.pulse_edge, 0.5, "marble enables the edge pour")
        let pour = step(marble, beat: true).1.filter { $0.y == 0.96 }
        XCTAssertEqual(pour.count, marble.pulse_arms,
                       "every pulse arm should pour from the top edge")
        XCTAssertTrue(pour.allSatisfy { $0.dy < 0 }, "the pour aims into the frame")
        XCTAssertTrue(step(FluidMaterials.aurora, beat: true).1.allSatisfy { $0.y != 0.96 },
                      "Aurora must not pour from the edge")
    }

    // MARK: - Catalog

    func testCatalogCarriesOneFluidRowPerMaterial() {
        let fluidRows = CinematicCatalog.scenes.filter { $0.engine == .fluid }
        XCTAssertEqual(fluidRows.count, FluidMaterials.all.count)
        for mat in FluidMaterials.all {
            let row = fluidRows.first { $0.material == mat.id }
            XCTAssertNotNil(row, "catalog is missing a row for \(mat.id)")
            XCTAssertEqual(row?.displayName, mat.label)
            XCTAssertEqual(row?.filename, "", "fluid rows have no GLSL file")
        }
        XCTAssertEqual(CinematicCatalog.scenes.filter(\.shipped).map(\.displayName),
                       ["Aurora Drift", "Ink Drift", "Smoke", "Paint Marble", "Café con Leche",
                        "Holly Berry", "Candle Choir", "Sea of Champagne"])
        XCTAssertEqual(fluidRows.map(\.displayName),
                       ["Aurora Drift", "Ink Drift", "Smoke", "Paint Marble", "Café con Leche",
                        "Holly Berry"])
        // Scene rows never name a material.
        XCTAssertTrue(CinematicCatalog.scenes
            .filter { $0.engine == .scene }
            .allSatisfy { $0.material.isEmpty })
    }

    func testHidingOneMaterialLeavesTheOtherFluidRowsSelectable() {
        CinematicCatalog.resetUnavailable()
        CinematicCatalog.markUnavailable(ids: CinematicCatalog.sceneIDs(material: "ink"))
        XCTAssertTrue(CinematicCatalog.isUnavailable("ambient/Ink Drift"))
        XCTAssertFalse(CinematicCatalog.isUnavailable("ambient/Aurora Drift"))
        XCTAssertFalse(CinematicCatalog.isUnavailable("ambient/Smoke"))
        XCTAssertFalse(CinematicCatalog.isUnavailable("ambient/Paint Marble"))
        // Navigation must step over the hidden row rather than land on it.
        let inkIndex = try? XCTUnwrap(
            CinematicCatalog.scenes.firstIndex { $0.id == "ambient/Ink Drift" })
        if let inkIndex {
            XCTAssertNotEqual(CinematicCatalog.firstAvailable(from: inkIndex, step: 1), inkIndex)
        }
        XCTAssertFalse(
            CinematicCatalog.browsePresets.contains { $0.displayName == "Ink Drift" },
            "the vibe browser must hide a self-hidden row")
    }

    func testHidingTheEngineRemovesEveryFluidRow() {
        CinematicCatalog.resetUnavailable()
        CinematicCatalog.markUnavailable(ids: CinematicCatalog.fluidSceneIDs)
        for row in CinematicCatalog.scenes where row.engine == .fluid {
            XCTAssertTrue(CinematicCatalog.isUnavailable(row.id), "\(row.displayName) must be gone")
        }
        // A scene row is still reachable, so the screen never goes black.
        let fallback = CinematicCatalog.firstAvailable(from: CinematicCatalog.fluidFallbackIndex,
                                                       step: 1)
        XCTAssertEqual(CinematicCatalog.scenes[fallback].engine, .scene)
    }
}
