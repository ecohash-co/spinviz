// ABOUTME: In-memory view of the bundled Milkdrop preset pack, organized by vibe
// ABOUTME: (category folder) — stable ids, cleaned display names, canonical vibe order.
//
// Mirrors the Android Vibe browser's taxonomy (MoodPresetManager categories). A preset's
// stable id is "category/stem" (e.g. "ambient/SpinViz - Desert Sunset"), the same id
// scheme the vibe-classifier and the Android app use — favorites persist on these ids,
// which survive reinstalls (bundle paths don't).

import Foundation

struct VibeLibrary {
    struct Preset: Identifiable, Equatable {
        let id: String          // "category/stem" — stable across installs
        let category: String    // folder name, e.g. "particles"
        let path: String        // absolute path to the .milk file (this install)
        let displayName: String // cleaned stem for 10-ft display
    }

    struct Vibe: Identifiable, Equatable {
        let id: String          // folder name
        let displayName: String
        let presets: [Preset]   // sorted by displayName
    }

    /// Vibes in canonical (Android Mood) order. Categories not in the canonical list
    /// sort after it alphabetically, so a new preset folder can never silently vanish
    /// from the browser.
    let vibes: [Vibe]

    /// Flat index of every preset across all vibes, sorted by display name — the
    /// "All" shuffle-mode playlist.
    let allPresets: [Preset]

    private let byId: [String: Preset]

    /// The category order the Android browser uses (MoodPresetManager.Mood, minus the
    /// Favorites pseudo-entry which the browser prepends itself).
    static let canonicalOrder = [
        "signature",
        "ambient", "particles", "sparkle", "waveform", "drawing", "geometric",
        "hypnotic", "supernova", "fractal", "dancer", "reaction", "ink",
    ]

    init(vibes: [Vibe]) {
        self.vibes = vibes
        let all = vibes.flatMap(\.presets)
        self.allPresets = all.sorted { $0.displayName.localizedCaseInsensitiveCompare($1.displayName) == .orderedAscending }
        self.byId = Dictionary(all.map { ($0.id, $0) }, uniquingKeysWith: { first, _ in first })
    }

    func vibe(id: String) -> Vibe? { vibes.first { $0.id == id } }
    func preset(id: String) -> Preset? { byId[id] }

    // MARK: - Construction

    /// Process-wide cache. `ContentView`'s `@State` default used to call
    /// `loadFromBundle()` on every SwiftUI reconstruction — a full `contentsOfDirectory`
    /// of the milk pack on the main thread (~140 ms). Loki 48: `getattrlistbulk` /
    /// `URL.pathExtension` / `ViewBodyAccessor` every 8.16 s.
    private static let cacheLock = NSLock()
    private nonisolated(unsafe) static var cached: VibeLibrary?

    static var bundled: VibeLibrary {
        cacheLock.lock()
        defer { cacheLock.unlock() }
        if let cached { return cached }
        let t0 = CFAbsoluteTimeGetCurrent()
        let lib = loadFromBundle()
        cached = lib
        let ms = Int(((CFAbsoluteTimeGetCurrent() - t0) * 1000).rounded())
        NSLog("[VibeLibrary] bundled scan %d presets in %dms", lib.allPresets.count, ms)
        RemoteLog.shared.log(
            "vibe library scanned \(lib.allPresets.count) presets in \(ms)ms",
            level: "info", category: "visuals"
        )
        return lib
    }

    /// Warm the cache off the main thread so the first HUD/body eval does not stall.
    static func preload() {
        Task.detached(priority: .utility) {
            _ = bundled
        }
    }

    /// The app-bundle library ("presets" folder reference). Empty library when the
    /// resource folder is missing (never crashes the visualizer).
    ///
    /// When [ServerConfig.preferredPresetPack] is `.starter` and
    /// `starter_presets.txt` is present, only the allow-listed ids are included
    /// (~200 curated across every vibe). Full pack uses every bundled .milk.
    /// Category directories with zero selected presets still appear as empty vibes
    /// so the browser never crashes on a sparse starter pack.
    static func loadFromBundle(pack: ServerConfig.PresetPack = ServerConfig.preferredPresetPack) -> VibeLibrary {
        guard let root = Bundle.main.resourceURL?.appendingPathComponent("presets", isDirectory: true) else {
            return VibeLibrary(vibes: [])
        }
        let allow = pack == .starter ? loadStarterAllowList() : nil
        return load(fromRoot: root, allowList: allow)
    }

    /// Scan presets root, optionally filtering to [allowList] of "category/stem" ids.
    static func load(fromRoot root: URL, allowList: Set<String>? = nil) -> VibeLibrary {
        let fm = FileManager.default
        let categories = (try? fm.contentsOfDirectory(at: root, includingPropertiesForKeys: [.isDirectoryKey]))?
            .filter { (try? $0.resourceValues(forKeys: [.isDirectoryKey]).isDirectory) == true } ?? []
        var paths: [String] = []
        var knownCategories: [String] = []
        for dir in categories {
            knownCategories.append(dir.lastPathComponent)
            let files = (try? fm.contentsOfDirectory(at: dir, includingPropertiesForKeys: nil)) ?? []
            for file in files where file.pathExtension.lowercased() == "milk" {
                if let allowList {
                    // Trim the stem before matching: parseStarterList trims each
                    // line, but a handful of bundled .milk stems end in a space
                    // ("… plumage .milk"), which would silently drop them here.
                    let stem = file.deletingPathExtension().lastPathComponent
                        .trimmingCharacters(in: .whitespaces)
                    let id = "\(dir.lastPathComponent)/\(stem)"
                    if !allowList.contains(id) { continue }
                }
                paths.append(file.path)
            }
        }
        return build(fromPaths: paths, ensureCategories: knownCategories)
    }

    /// Parse starter_presets.txt body into category/stem ids (mirrors Android
    /// PresetPackPolicy.parseStarterList).
    static func parseStarterList(_ text: String) -> Set<String> {
        var result = Set<String>()
        for line in text.split(whereSeparator: \.isNewline) {
            let trimmed = line.trimmingCharacters(in: .whitespaces)
            if trimmed.isEmpty || trimmed.hasPrefix("#") { continue }
            let id = trimmed.hasSuffix(".milk")
                ? String(trimmed.dropLast(5))
                : trimmed
            if id.contains("/") { result.insert(id) }
        }
        return result
    }

    private static func loadStarterAllowList() -> Set<String>? {
        // Prefer a top-level resource; fall back to nested path if needed.
        let url = Bundle.main.url(forResource: "starter_presets", withExtension: "txt")
            ?? Bundle.main.resourceURL?.appendingPathComponent("starter_presets.txt")
        guard let url, let text = try? String(contentsOf: url, encoding: .utf8) else {
            return nil // missing list → treat as full (safe fallback)
        }
        let set = parseStarterList(text)
        return set.isEmpty ? nil : set
    }

    /// Pure, testable core: build the library from absolute `.milk` paths whose parent
    /// directory names the category. Non-.milk paths and paths without a parent
    /// category folder are skipped.
    /// - Parameter ensureCategories: always create these vibe folders (even empty)
    ///   so a sparse starter pack still shows every category in the browser.
    static func build(fromPaths paths: [String], ensureCategories: [String] = []) -> VibeLibrary {
        var grouped: [String: [Preset]] = [:]
        for cat in ensureCategories {
            grouped[cat] = grouped[cat] ?? []
        }
        for path in paths {
            let url = URL(fileURLWithPath: path)
            guard url.pathExtension.lowercased() == "milk" else { continue }
            let category = url.deletingLastPathComponent().lastPathComponent
            guard !category.isEmpty, category != "/", category != "presets" else { continue }
            let stem = url.deletingPathExtension().lastPathComponent
            let preset = Preset(
                id: "\(category)/\(stem)",
                category: category,
                path: path,
                displayName: cleanName(stem)
            )
            grouped[category, default: []].append(preset)
        }
        let vibes = grouped
            .sorted { canonicalRank($0.key) < canonicalRank($1.key) }
            .map { category, presets in
                Vibe(
                    id: category,
                    displayName: category.prefix(1).uppercased() + category.dropFirst(),
                    presets: presets.sorted {
                        $0.displayName.localizedCaseInsensitiveCompare($1.displayName) == .orderedAscending
                    }
                )
            }
        return VibeLibrary(vibes: vibes)
    }

    /// Clean a preset filename stem for display, exactly like the Android renderer
    /// (`cleanPresetName`): underscores become spaces, " - " becomes an em-dash.
    static func cleanName(_ stem: String) -> String {
        stem.replacingOccurrences(of: "_", with: " ")
            .replacingOccurrences(of: " - ", with: " — ")
            .trimmingCharacters(in: .whitespaces)
    }

    /// Stable id ("category/stem") for an absolute preset path, or nil for non-.milk paths.
    static func presetID(forPath path: String) -> String? {
        let url = URL(fileURLWithPath: path)
        guard url.pathExtension.lowercased() == "milk" else { return nil }
        let category = url.deletingLastPathComponent().lastPathComponent
        guard !category.isEmpty, category != "/" else { return nil }
        return "\(category)/\(url.deletingPathExtension().lastPathComponent)"
    }

    /// Canonical-order rank: listed categories keep their Android order; extras sort
    /// after, alphabetically (encoded into the tuple-ish composite key).
    private static func canonicalRank(_ category: String) -> String {
        if let idx = canonicalOrder.firstIndex(of: category) {
            return String(format: "0%03d", idx)
        }
        return "1\(category.lowercased())"
    }
}
