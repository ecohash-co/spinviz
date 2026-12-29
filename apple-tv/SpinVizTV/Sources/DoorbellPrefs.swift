// ABOUTME: Opt-in doorbell / camera overlay prefs (Issue 7). Feature is OFF by default;
// ABOUTME: even with an HA token stored, nothing listens until `enabled` is true.

import Foundation

/// Persisted doorbell overlay settings. Mirrors Android `DoorbellPrefs` (UserDefaults
/// instead of SharedPreferences). The HA long-lived token is **never** stored here —
/// it lives on `ServerConfig.haToken`.
enum DoorbellPrefs {
    static let enabledKey = "spinviz.doorbell.enabled"
    static let entitiesKey = "spinviz.doorbell.entities"
    static let cameraKey = "spinviz.doorbell.camera"
    static let titleKey = "spinviz.doorbell.title"
    static let durationKey = "spinviz.doorbell.duration"
    static let duckKey = "spinviz.doorbell.duck"

    /// Homelab-friendly defaults (harmless while `enabled` is false).
    static let defaultEntities = "binary_sensor.front_door_ding"
    static let defaultCamera = "camera.front_door"
    static let defaultTitle = "Someone at the front door"

    /// Overlay duration options (Android: 10 / 15 / 30 s).
    enum Duration: String, CaseIterable, Identifiable, Sendable {
        case short
        case medium
        case long

        var id: String { rawValue }

        var label: String {
            switch self {
            case .short: return "10s"
            case .medium: return "15s"
            case .long: return "30s"
            }
        }

        var seconds: Int {
            switch self {
            case .short: return 10
            case .medium: return 15
            case .long: return 30
            }
        }

        var millis: Int { seconds * 1000 }

        static func fromKey(_ key: String?) -> Duration {
            Duration(rawValue: key ?? "") ?? .medium
        }
    }

    /// Local PCM duck fraction (0–1). Multiroom peers are not ducked.
    enum DuckLevel: String, CaseIterable, Identifiable, Sendable {
        case light
        case medium
        case heavy

        var id: String { rawValue }

        var label: String {
            switch self {
            case .light: return "Light"
            case .medium: return "Medium"
            case .heavy: return "Heavy"
            }
        }

        var factor: Float {
            switch self {
            case .light: return 0.50
            case .medium: return 0.25
            case .heavy: return 0.10
            }
        }

        static func fromKey(_ key: String?) -> DuckLevel {
            DuckLevel(rawValue: key ?? "") ?? .medium
        }
    }

    /// Snapshot of every persisted field. Used for explicit UserDefaults round-trips
    /// (production writes `UserDefaults.standard`; tests inject a suite).
    struct Snapshot: Equatable, Sendable {
        var enabled: Bool
        var doorbellEntities: String
        var cameraEntity: String
        var announcementTitle: String
        var duration: Duration
        var duck: DuckLevel

        static let `default` = Snapshot(
            enabled: false,
            doorbellEntities: DoorbellPrefs.defaultEntities,
            cameraEntity: DoorbellPrefs.defaultCamera,
            announcementTitle: DoorbellPrefs.defaultTitle,
            duration: .medium,
            duck: .medium
        )
    }

    // MARK: - Parse helpers (pure)

    /// Split a comma / newline / semicolon list, trim, lowercase, drop empties.
    static func watchedEntitySet(from raw: String) -> Set<String> {
        Set(
            raw.split { $0 == "," || $0 == "\n" || $0 == ";" }
                .map { $0.trimmingCharacters(in: .whitespacesAndNewlines).lowercased() }
                .filter { !$0.isEmpty }
        )
    }

    /// Ready to run: user opted in, HA is configured, and at least one entity is listed.
    static func isFeatureArmed(enabled: Bool, haReady: Bool, entities: String) -> Bool {
        enabled && haReady && !watchedEntitySet(from: entities).isEmpty
    }

    // MARK: - Persistence

    static func load(from defaults: UserDefaults = .standard) -> Snapshot {
        let enabled: Bool
        if defaults.object(forKey: enabledKey) == nil {
            enabled = false
        } else {
            enabled = defaults.bool(forKey: enabledKey)
        }
        let entities = defaults.string(forKey: entitiesKey) ?? defaultEntities
        let camera = defaults.string(forKey: cameraKey) ?? defaultCamera
        let titleRaw = defaults.string(forKey: titleKey) ?? defaultTitle
        let title = titleRaw.trimmingCharacters(in: .whitespacesAndNewlines)
        return Snapshot(
            enabled: enabled,
            doorbellEntities: entities,
            cameraEntity: camera,
            announcementTitle: title.isEmpty ? defaultTitle : title,
            duration: Duration.fromKey(defaults.string(forKey: durationKey)),
            duck: DuckLevel.fromKey(defaults.string(forKey: duckKey))
        )
    }

    static func save(_ snapshot: Snapshot, to defaults: UserDefaults = .standard) {
        defaults.set(snapshot.enabled, forKey: enabledKey)
        defaults.set(snapshot.doorbellEntities.trimmingCharacters(in: .whitespacesAndNewlines),
                     forKey: entitiesKey)
        defaults.set(snapshot.cameraEntity.trimmingCharacters(in: .whitespacesAndNewlines),
                     forKey: cameraKey)
        let title = snapshot.announcementTitle.trimmingCharacters(in: .whitespacesAndNewlines)
        defaults.set(title.isEmpty ? defaultTitle : title, forKey: titleKey)
        defaults.set(snapshot.duration.rawValue, forKey: durationKey)
        defaults.set(snapshot.duck.rawValue, forKey: duckKey)
    }

    // MARK: - Convenience accessors (UserDefaults.standard)

    static var enabled: Bool {
        get { load().enabled }
        set {
            var s = load()
            s.enabled = newValue
            save(s)
        }
    }

    static var doorbellEntities: String {
        get { load().doorbellEntities }
        set {
            var s = load()
            s.doorbellEntities = newValue
            save(s)
        }
    }

    static var cameraEntity: String {
        get { load().cameraEntity }
        set {
            var s = load()
            s.cameraEntity = newValue
            save(s)
        }
    }

    static var announcementTitle: String {
        get { load().announcementTitle }
        set {
            var s = load()
            s.announcementTitle = newValue
            save(s)
        }
    }

    static var duration: Duration {
        get { load().duration }
        set {
            var s = load()
            s.duration = newValue
            save(s)
        }
    }

    static var duck: DuckLevel {
        get { load().duck }
        set {
            var s = load()
            s.duck = newValue
            save(s)
        }
    }

    static func watchedEntitySet() -> Set<String> {
        watchedEntitySet(from: doorbellEntities)
    }

    static func isFeatureArmed(haReady: Bool) -> Bool {
        guard StoreSurface.doorbellExposed else { return false }
        let s = load()
        return isFeatureArmed(enabled: s.enabled, haReady: haReady, entities: s.doorbellEntities)
    }
}
