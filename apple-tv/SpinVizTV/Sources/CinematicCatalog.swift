// ABOUTME: The six Fable cinematic Ambient scenes — ids, filenames, and bundle URLs.
// ABOUTME: No GL; shared by the shader engine, vibe browser overlay, and logic tests.

import Foundation

/// Which renderer draws a catalog row: the single-pass cinematic GLSL engine
/// (ShaderGLView) or the gen-5 stateful multipass fluid engine (FluidGLView).
enum CinematicEngine: Sendable {
    case scene
    case fluid
}

/// One GLSL ambient scene. `id` matches the vibe-browser scheme (`ambient/<name>`).
struct CinematicScene: Identifiable, Equatable, Sendable {
    var id: String
    var displayName: String
    var filename: String
    var bloomAmount: Float
    var feedbackAmount: Float
    var engine: CinematicEngine = .scene
    /// For `.fluid` rows: which material to render (the id in
    /// `scripts/gen5-fluid/materials/`, or "aurora" for the canonical
    /// engine). Empty on scene rows. All fluid materials share one engine and
    /// one view — only the param overlay and the display pass differ.
    var material: String = ""
    /// Shipped Ambient rows. 1999-style virtual landscapes stay in the
    /// bundle but are hidden from the vibe browser and D-pad cycle.
    var shipped: Bool = true
}

enum CinematicCatalog {
    /// Shipped Ambient order: fluids first (the look we actually want), then
    /// particle/ink natives. Virtual-landscape GLSL stays in the bundle at
    /// the end with `shipped: false` so D-pad / vibe browser never land on it.
    /// Identical to Android `ShaderPresetManager`.
    static let scenes: [CinematicScene] = [
        CinematicScene(id: "ambient/Aurora Drift", displayName: "Aurora Drift", filename: "", bloomAmount: 0, feedbackAmount: 0, engine: .fluid, material: "aurora"),
        CinematicScene(id: "ambient/Ink Drift", displayName: "Ink Drift", filename: "", bloomAmount: 0, feedbackAmount: 0, engine: .fluid, material: "ink"),
        CinematicScene(id: "ambient/Smoke", displayName: "Smoke", filename: "", bloomAmount: 0, feedbackAmount: 0, engine: .fluid, material: "smoke"),
        CinematicScene(id: "ambient/Paint Marble", displayName: "Paint Marble", filename: "", bloomAmount: 0, feedbackAmount: 0, engine: .fluid, material: "marble"),
        CinematicScene(id: "ambient/Café con Leche", displayName: "Café con Leche", filename: "", bloomAmount: 0, feedbackAmount: 0, engine: .fluid, material: "cafe"),
        CinematicScene(id: "ambient/Holly Berry", displayName: "Holly Berry", filename: "", bloomAmount: 0, feedbackAmount: 0, engine: .fluid, material: "holly"),
        // --- Holiday (winter) natives ------------------------------------
        // Seasonal scenes, shipped: true so they appear in the vibe browser.
        // Gate: 1800-frame scored runs with zero flags on the gpu-rig rig; the
        // v1 fallback (slowEnergy/phrase = 0) was verified for each.
        //
        // 2026-11-27: Snow Globe and Midnight Sleigh are NOT shipped. Both
        // rendered black on real hardware and the failure was never resolved.
        // A black screen is worse than a missing row, so they are removed
        // rather than hidden, and kept out of the bundle entirely.
        CinematicScene(id: "ambient/Candle Choir", displayName: "Candle Choir", filename: "candle_choir.glsl", bloomAmount: 0.80, feedbackAmount: 0.12),
        CinematicScene(id: "ambient/Sea of Champagne", displayName: "Sea of Champagne", filename: "sea_of_champagne.glsl", bloomAmount: 0.70, feedbackAmount: 0.12),
        // GLSL natives — in the bundle as fluid-engine fallback only. Not in
        // the Ambient list (Suminagashi is flaky / not a fluid; the rest
        // aren't the look we ship).
        CinematicScene(id: "ambient/Suminagashi Flow", displayName: "Suminagashi Flow", filename: "suminagashi_flow.glsl", bloomAmount: 0.35, feedbackAmount: 0.10, shipped: false),
        CinematicScene(id: "ambient/Incense", displayName: "Incense", filename: "incense.glsl", bloomAmount: 0.45, feedbackAmount: 0.10, shipped: false),
        CinematicScene(id: "ambient/Rosensweig Spikes", displayName: "Rosensweig Spikes", filename: "rosensweig.glsl", bloomAmount: 0.75, feedbackAmount: 0.10, shipped: false),
        CinematicScene(id: "ambient/Resonant Plate", displayName: "Resonant Plate", filename: "resonant_plate.glsl", bloomAmount: 0.45, feedbackAmount: 0.06, shipped: false),
        CinematicScene(id: "ambient/Molten Spectrum", displayName: "Molten Spectrum", filename: "molten_spectrum.glsl", bloomAmount: 0.65, feedbackAmount: 0.30, shipped: false),
        // Unshipped landscapes — Sumi Ink's 30s drop cycle looked frozen.
        CinematicScene(id: "ambient/Moonlit Cloudsea", displayName: "Moonlit Cloudsea", filename: "moonlit_cloudsea.glsl", bloomAmount: 0.40, feedbackAmount: 0.08, shipped: false),
        CinematicScene(id: "ambient/Aurora Sea", displayName: "Aurora Sea", filename: "aurora_sea.glsl", bloomAmount: 0.70, feedbackAmount: 0.14, shipped: false),
        CinematicScene(id: "ambient/Nebula Drift", displayName: "Nebula Drift", filename: "nebula_drift.glsl", bloomAmount: 0.65, feedbackAmount: 0.16, shipped: false),
        CinematicScene(id: "ambient/Ember Sky", displayName: "Ember Sky", filename: "ember_sky.glsl", bloomAmount: 0.55, feedbackAmount: 0.10, shipped: false),
        CinematicScene(id: "ambient/Sumi Ink", displayName: "Sumi Ink", filename: "ink_water.glsl", bloomAmount: 0.22, feedbackAmount: 0.12, shipped: false),
        CinematicScene(id: "ambient/Abyss Glow", displayName: "Abyss Glow", filename: "abyss_glow.glsl", bloomAmount: 0.80, feedbackAmount: 0.15, shipped: false),
    ]

    /// Fallback when the fluid engine reports unavailable at runtime (design:
    /// never a crash, never a black screen — drop to a GLSL scene, even if unshipped).
    static var fluidFallbackIndex: Int {
        scenes.firstIndex { $0.engine == .scene } ?? 0
    }

    // MARK: - Runtime self-hide

    // Rows that failed at runtime this launch (a fluid capability failure:
    // no renderable format rung, or a material's display variant that would
    // not build on this GPU). Navigation skips them and the vibe browser
    // hides them, so a broken row can never be selected again — the tvOS
    // shape of Android's removeEngine/removeMaterial.
    //
    // Written from the main actor (the unavailable callback) and read from
    // the render thread (drainCommands), so it is lock-guarded rather than
    // actor-isolated.
    private nonisolated(unsafe) static var unavailableIDs: Set<String> = []
    private static let unavailableLock = NSLock()

    /// Hide specific rows (one material's row, or every fluid row).
    static func markUnavailable(ids: [String]) {
        unavailableLock.lock()
        defer { unavailableLock.unlock() }
        unavailableIDs.formUnion(ids)
    }

    static func isUnavailable(_ id: String) -> Bool {
        unavailableLock.lock()
        defer { unavailableLock.unlock() }
        return unavailableIDs.contains(id)
    }

    /// Test seam — a fresh launch starts with everything selectable.
    static func resetUnavailable() {
        unavailableLock.lock()
        defer { unavailableLock.unlock() }
        unavailableIDs.removeAll()
    }

    /// Ids of every fluid row (engine-wide capability failure hides them all).
    static var fluidSceneIDs: [String] { scenes.filter { $0.engine == .fluid }.map(\.id) }

    /// Ids of the fluid rows using one material (that material alone failed).
    static func sceneIDs(material: String) -> [String] {
        scenes.filter { $0.engine == .fluid && $0.material == material }.map(\.id)
    }

    /// The first selectable index at or after `index`, walking by `step`.
    /// Falls back to the caller's index if every row is hidden, so navigation
    /// can never return an invalid selection.
    static func firstAvailable(from index: Int, step: Int) -> Int {
        let n = scenes.count
        guard n > 0 else { return 0 }
        var i = ((index % n) + n) % n
        for preferShipped in [true, false] {
            var j = i
            for _ in 0..<n {
                let s = scenes[j]
                if !isUnavailable(s.id) && (s.shipped || !preferShipped) { return j }
                j = (((j + step) % n) + n) % n
            }
        }
        return index
    }

    /// Folder-reference name in the app bundle (`project.yml` `type: folder`).
    static let bundleFolder = "Shaders"
    static let vertexFilename = "vertex_quad.glsl"

    /// Absolute URL of a shader file in the app bundle, or nil if it's missing.
    static func bundleURL(filename: String, bundle: Bundle = .main) -> URL? {
        let nested = bundle.resourceURL?
            .appendingPathComponent(bundleFolder, isDirectory: true)
            .appendingPathComponent(filename)
        if let nested, FileManager.default.fileExists(atPath: nested.path) {
            return nested
        }
        let url = URL(fileURLWithPath: filename)
        let stem = url.deletingPathExtension().lastPathComponent
        let ext = url.pathExtension.isEmpty ? "glsl" : url.pathExtension
        if let found = bundle.url(forResource: stem, withExtension: ext, subdirectory: bundleFolder) {
            return found
        }
        return bundle.url(forResource: stem, withExtension: ext)
    }

    static func vertexSource(bundle: Bundle = .main) -> String? {
        source(filename: vertexFilename, bundle: bundle)
    }

    static func fragmentSource(filename: String, bundle: Bundle = .main) -> String? {
        source(filename: filename, bundle: bundle)
    }

    private static func source(filename: String, bundle: Bundle) -> String? {
        guard let url = bundleURL(filename: filename, bundle: bundle) else { return nil }
        return try? String(contentsOf: url, encoding: .utf8)
    }

    /// Vibe-browser rows for the cinematic Ambient list (index-aligned with `scenes`).
    static var browsePresets: [VibeLibrary.Preset] {
        scenes.filter { $0.shipped && !isUnavailable($0.id) }.map {
            VibeLibrary.Preset(
                id: $0.id,
                category: CinematicAmbientPolicy.ambientVibeID,
                path: $0.id,
                displayName: $0.displayName
            )
        }
    }

    static func scene(at index: Int) -> CinematicScene? {
        guard scenes.indices.contains(index) else { return nil }
        return scenes[index]
    }
}

/// Pure engine-selection policy. tvOS has no `DisplayMode.ambient` (that's Android);
/// photos always wins by virtue of `displayMode != .visualizer`.
enum CinematicAmbientPolicy {
    static let ambientVibeID = "ambient"

    static func showingCinematic(
        displayMode: DisplayMode,
        selectedVibeID: String,
        cinematicAmbient: Bool
    ) -> Bool {
        displayMode == .visualizer
            && cinematicAmbient
            && selectedVibeID == ambientVibeID
    }
}
