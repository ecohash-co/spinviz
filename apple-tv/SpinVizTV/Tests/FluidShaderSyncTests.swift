// ABOUTME: Byte-equality gate — the app-bundle fluid shaders (Shaders/fluid/) must be
// ABOUTME: identical to the canonical set (scripts/gen5-fluid/shaders/). Never fork them.

import XCTest

final class FluidShaderSyncTests: XCTestCase {
    private func dir(_ name: String) throws -> URL {
        let bundle = Bundle(for: FluidShaderSyncTests.self)
        let url = try XCTUnwrap(bundle.resourceURL).appendingPathComponent(name, isDirectory: true)
        guard FileManager.default.fileExists(atPath: url.path) else {
            XCTFail("\(name)/ missing from test bundle — check project.yml resources")
            throw NSError(domain: "FluidShaderSyncTests", code: 1)
        }
        return url
    }

    /// Every canonical source file, keyed by the flat name it must carry in
    /// the platform dir: the passes from scripts/gen5-fluid/shaders plus each
    /// material's display variant from materials/<id>/.
    private func canonicalSources() throws -> [String: URL] {
        let fm = FileManager.default
        var out: [String: URL] = [:]
        let shaders = try dir("shaders")
        for f in try fm.contentsOfDirectory(atPath: shaders.path) {
            out[f] = shaders.appendingPathComponent(f)
        }
        let materials = try dir("materials")
        for id in try fm.contentsOfDirectory(atPath: materials.path) {
            let mdir = materials.appendingPathComponent(id, isDirectory: true)
            var isDir: ObjCBool = false
            guard fm.fileExists(atPath: mdir.path, isDirectory: &isDir), isDir.boolValue else { continue }
            for f in try fm.contentsOfDirectory(atPath: mdir.path)
            where f.hasPrefix("display_") && f.hasSuffix(".frag") {
                out[f] = mdir.appendingPathComponent(f)
            }
        }
        return out
    }

    /// Canonical (scripts/gen5-fluid/shaders + materials/*/display_*.frag) vs
    /// the platform copy (Shaders/fluid → "fluid"): same flat file set,
    /// byte-identical content. Material variants live in per-material dirs
    /// canonically but land flat in the bundle — a host loads a display pass
    /// by filename.
    func testPlatformShadersAreByteIdenticalToCanonical() throws {
        let canonical = try canonicalSources()
        let platform = try dir("fluid")
        let fm = FileManager.default
        let platformFiles = try fm.contentsOfDirectory(atPath: platform.path).sorted()
        XCTAssertEqual(canonical.keys.sorted(), platformFiles,
                       "run scripts/gen5-fluid/tools/sync_shaders.sh")
        // Canonical passes from shaders/ plus one display variant per shipped
        // material (Aurora renders the canonical display.frag, not a variant).
        let passes = try fm.contentsOfDirectory(atPath: (try dir("shaders")).path).count
        let variants = FluidMaterials.all.filter { $0.displayShader != "display.frag" }.count
        XCTAssertEqual(canonical.count, passes + variants,
                       "\(passes) canonical passes + \(variants) material display variants")
        for (file, src) in canonical {
            let a = try Data(contentsOf: src)
            let b = try Data(contentsOf: platform.appendingPathComponent(file))
            XCTAssertEqual(a, b, "\(file) drifted — run scripts/gen5-fluid/tools/sync_shaders.sh")
        }
    }

    /// Every material names a display variant that actually shipped.
    func testEveryMaterialShipsItsDisplayVariant() throws {
        let platform = try dir("fluid")
        for mat in FluidMaterials.all {
            let url = platform.appendingPathComponent(mat.displayShader)
            XCTAssertTrue(
                FileManager.default.fileExists(atPath: url.path),
                "\(mat.id) names \(mat.displayShader) but it is not in the bundle"
            )
        }
        XCTAssertEqual(FluidMaterials.aurora.displayShader, "display.frag")
    }

    /// Host prepend contract: the files must NOT carry their own #version /
    /// precision header (the host prepends "#version 300 es\nprecision highp
    /// float;\n" + fluid_common.glsl to both stages).
    func testShadersRelyOnTheHostPrepend() throws {
        let canonical = try dir("shaders")
        for (file, url) in try canonicalSources() {
            let src = try String(contentsOf: url, encoding: .utf8)
            // No source LINE may declare #version (comments may mention it).
            let declares = src.split(separator: "\n").contains {
                $0.trimmingCharacters(in: .whitespaces).hasPrefix("#version")
            }
            XCTAssertFalse(declares, "\(file) must not declare #version")
            XCTAssertFalse(src.isEmpty, file)
        }
        // fluid_common must define the format macros the passes rely on.
        let common = try String(contentsOf: canonical.appendingPathComponent("fluid_common.glsl"),
                                encoding: .utf8)
        for macro in ["VEL_LOAD", "VEL_STORE", "SCL_LOAD", "SCL_STORE", "FLUID_FMT_RGBA8"] {
            XCTAssertTrue(common.contains(macro), "fluid_common.glsl missing \(macro)")
        }
    }
}
