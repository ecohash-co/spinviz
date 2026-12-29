// ABOUTME: UserDefaults-backed favorites store for Milkdrop presets — an ordered list of
// ABOUTME: stable preset ids ("category/stem") with toggle + membership queries.
//
// Android keeps favorites in a files-dir favorites.json keyed on absolute paths and
// mirrors them into a favorites/ directory; on tvOS the bundle is read-only and paths
// change per install, so we persist stable ids instead and resolve them through
// VibeLibrary at display/playlist time. Injectable defaults so tests run hermetically.

import Foundation

final class VibeFavorites {
    static let defaultsKey = "spinviz.favoritePresets"

    private let defaults: UserDefaults
    /// Favorite preset ids in the order they were added (display sorts by name anyway).
    private(set) var ids: [String]

    init(defaults: UserDefaults = .standard) {
        self.defaults = defaults
        self.ids = defaults.stringArray(forKey: Self.defaultsKey) ?? []
    }

    var count: Int { ids.count }

    func isFavorite(_ id: String) -> Bool { ids.contains(id) }

    /// Toggle a preset in/out of favorites. Returns the NEW state (true = now a favorite).
    @discardableResult
    func toggle(_ id: String) -> Bool {
        if let idx = ids.firstIndex(of: id) {
            ids.remove(at: idx)
            save()
            return false
        }
        ids.append(id)
        save()
        return true
    }

    private func save() {
        defaults.set(ids, forKey: Self.defaultsKey)
    }
}
