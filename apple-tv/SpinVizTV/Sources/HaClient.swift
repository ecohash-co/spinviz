// ABOUTME: Foundation-only Home Assistant REST client + pure JSON parsers + this-device
// ABOUTME: self-identification. No SwiftUI / UIKit / SendspinKit deps so it compiles into a
// ABOUTME: fast logic-test target (see SpinVizTVLogicTests) and stays trivially unit-testable.
//
// Group membership + the play queue are NOT expressible in Sendspin v1, so SpinViz reaches
// them through Home Assistant's REST API — the same contract the companion app's SendspinManager.kt
// uses (media_player.join / unjoin / volume_set + /api/states + music_assistant.get_queue).
// This file is the transport + parse layer only; HaMediatedBackend.swift wraps it in the
// SpeakerGroupBackend / QueueBackend protocols the UI consumes.

import Foundation

// MARK: - Errors

/// Typed failures from the HA side-channel. `.notConfigured` is the benign "no HA set up"
/// case the UI treats as "feature off", distinct from real transport/HTTP/decode failures.
enum HaError: Error, Equatable, CustomStringConvertible {
    case notConfigured
    case badURL
    case http(status: Int)
    case transport(String)
    case decode(String)

    var description: String {
        switch self {
        case .notConfigured: return "Home Assistant is not configured"
        case .badURL: return "Invalid Home Assistant URL"
        case let .http(status): return "Home Assistant returned HTTP \(status)"
        case let .transport(m): return "Network error talking to Home Assistant: \(m)"
        case let .decode(m): return "Could not read Home Assistant response: \(m)"
        }
    }
}

// MARK: - Domain models

/// One `media_player.*` entity as seen in HA `/api/states`. `volumeLevel` is HA's 0…1 scale.
struct HaPlayerState: Equatable, Identifiable {
    let entityId: String
    let slug: String          // entityId without the "media_player." prefix
    let friendlyName: String
    let state: String         // "playing" | "paused" | "idle" | "unavailable" | …
    let volumeLevel: Double   // 0…1 (HA scale)
    let groupMembers: [String] // other entity_ids grouped with this one
    let isMaManaged: Bool     // has the Music Assistant `mass_player_type` attribute
    let mediaTitle: String?
    let mediaArtist: String?
    let mediaAlbum: String?

    var id: String { entityId }
    var isAvailable: Bool { state != "unavailable" && state != "unknown" }
    /// Group volume as the 0…100 integer the rest of the app (and Sendspin) speaks.
    var volumePercent: Int { Int((volumeLevel * 100).rounded()) }
}

/// One entry in the Music Assistant play queue.
struct HaQueueItem: Equatable, Identifiable {
    let id: String
    let title: String
    let artist: String?
    let album: String?
    let isCurrent: Bool
}

// MARK: - Pure parsers (unit-tested)

enum HaParsing {
    /// Parse `/api/states` (a JSON array of entities) into media_player states.
    /// Tolerant: skips non-media_player entities and entities without a friendly name.
    static func players(fromStatesJSON data: Data) throws -> [HaPlayerState] {
        let root: Any
        do { root = try JSONSerialization.jsonObject(with: data) }
        catch { throw HaError.decode("states JSON: \(error.localizedDescription)") }
        guard let array = root as? [[String: Any]] else {
            throw HaError.decode("states root was not a JSON array")
        }
        var out: [HaPlayerState] = []
        for entity in array {
            guard let entityId = entity["entity_id"] as? String,
                  entityId.hasPrefix("media_player.") else { continue }
            let attrs = entity["attributes"] as? [String: Any] ?? [:]
            let friendly = (attrs["friendly_name"] as? String) ?? ""
            if friendly.isEmpty || friendly == "?" { continue }

            var members: [String] = []
            if let arr = attrs["group_members"] as? [Any] {
                members = arr.compactMap { $0 as? String }
            }
            // HA reports volume_level as a 0…1 Double; be defensive about Int/absent.
            let vol: Double
            if let d = attrs["volume_level"] as? Double { vol = d }
            else if let n = attrs["volume_level"] as? NSNumber { vol = n.doubleValue }
            else { vol = 1.0 }

            out.append(HaPlayerState(
                entityId: entityId,
                slug: String(entityId.dropFirst("media_player.".count)),
                friendlyName: friendly,
                state: (entity["state"] as? String) ?? "unknown",
                volumeLevel: min(1, max(0, vol)),
                groupMembers: members,
                isMaManaged: attrs["mass_player_type"] != nil,
                mediaTitle: attrs["media_title"] as? String,
                mediaArtist: attrs["media_artist"] as? String,
                mediaAlbum: attrs["media_album_name"] as? String
            ))
        }
        return out
    }

    /// Parse the `return_response` body of `music_assistant.get_queue` into queue items.
    ///
    /// The service response shape isn't pinned by a public schema, so this is deliberately
    /// tolerant. It looks for the queue payload under `service_response` (keyed by entity_id
    /// or a single value), then for the item list under any of `items` / `elements` /
    /// `queue_items`.
    ///
    /// The LIVE MA-over-HA-REST response does NOT return a full list: `items` is an INT
    /// count and the only renderable tracks are `current_item` + `next_item` (verified
    /// against MA 2.9.9). In that case we synthesize an "Up Next" view from those two,
    /// with `current_item` flagged current. When a real array IS present we use it and
    /// flag the current track by `current_index` / matching id.
    static func queue(fromServiceResponse data: Data, entityId: String) throws -> [HaQueueItem] {
        let root: Any
        do { root = try JSONSerialization.jsonObject(with: data) }
        catch { throw HaError.decode("queue JSON: \(error.localizedDescription)") }
        guard let obj = root as? [String: Any] else {
            throw HaError.decode("queue root was not a JSON object")
        }

        // Unwrap `service_response` (the return_response envelope), else use root.
        let responsePayload = (obj["service_response"] as? [String: Any]) ?? obj

        // The queue object may be keyed by entity_id, or be the payload itself.
        let queueObj: [String: Any]
        if let byEntity = responsePayload[entityId] as? [String: Any] {
            queueObj = byEntity
        } else if let single = responsePayload.values.first as? [String: Any],
                  responsePayload.count == 1 {
            queueObj = single
        } else {
            queueObj = responsePayload
        }

        let rawItems = (queueObj["items"] as? [[String: Any]])
            ?? (queueObj["elements"] as? [[String: Any]])
            ?? (queueObj["queue_items"] as? [[String: Any]])
            ?? []

        // No item array — the live shape (`items` is an Int count). Synthesize the
        // renderable view from current_item (marked current) + next_item.
        if rawItems.isEmpty {
            var out: [HaQueueItem] = []
            if let cur = queueObj["current_item"] as? [String: Any] {
                out.append(item(from: cur, position: out.count, isCurrent: true))
            }
            if let next = queueObj["next_item"] as? [String: Any] {
                out.append(item(from: next, position: out.count, isCurrent: false))
            }
            return out
        }

        // Determine the current item — by explicit index or a current_item id.
        let currentIndex = (queueObj["current_index"] as? Int)
            ?? (queueObj["index_in_buffer"] as? Int)
        let currentItemId = (queueObj["current_item"] as? [String: Any]).flatMap { $0["queue_item_id"] as? String }

        return rawItems.enumerated().map { i, raw in
            let itemId = (raw["queue_item_id"] as? String) ?? "idx-\(i)"
            let isCurrent: Bool = {
                if let cid = currentItemId { return cid == itemId }
                if let ci = currentIndex { return ci == i }
                return false
            }()
            return item(from: raw, position: i, isCurrent: isCurrent)
        }
    }

    /// Normalize one queue-item dict (track fields live under `media_item`, or inline).
    private static func item(from raw: [String: Any], position: Int, isCurrent: Bool) -> HaQueueItem {
        let media = (raw["media_item"] as? [String: Any]) ?? raw
        let title = (raw["name"] as? String)
            ?? (media["name"] as? String)
            ?? (media["title"] as? String)
            ?? "Unknown track"
        let artist = (media["artist"] as? String)
            ?? (media["artists"] as? [Any]).flatMap { firstArtistName($0) }
        // Album may be a nested `{ name: … }` (the live shape) or a plain string.
        let album = ((media["album"] as? [String: Any])?["name"] as? String)
            ?? (media["album"] as? String)
            ?? (media["album_name"] as? String)
        let itemId = (raw["queue_item_id"] as? String) ?? "idx-\(position)"
        return HaQueueItem(id: itemId, title: title, artist: artist, album: album, isCurrent: isCurrent)
    }

    private static func firstArtistName(_ artists: [Any]) -> String? {
        if let s = artists.first as? String { return s }
        if let d = artists.first as? [String: Any] { return d["name"] as? String }
        return nil
    }
}

// MARK: - This-device self-identification

enum HaSelfID {
    /// Resolve THIS Apple TV's Sendspin player to its HA `media_player` entity_id.
    ///
    /// MA registers each Sendspin client as a media_player named after the client
    /// (`SpinViz TV`). We match that name to an entity, mirroring the companion app's
    /// `matchMdnsToEntity`, but with two SpinViz-specific rules the research called out:
    ///   1. Prefer AVAILABLE entities — a stale `_2`/`_3` dupe left by a reconnect is
    ///      usually `unavailable`; never target it if a live one exists.
    ///   2. Among equally-available candidates, prefer the most canonical (shortest slug),
    ///      so `media_player.spinviz_tv` wins over `media_player.spinviz_tv_2`.
    ///
    /// Only MA-managed players are considered, to avoid colliding with a Chromecast/AppleTV
    /// media_player entity that happens to share the name.
    static func resolve(playerName: String, among players: [HaPlayerState]) -> String? {
        let slug = slugify(playerName)
        guard !slug.isEmpty else { return nil }
        let candidates = players.filter { $0.isMaManaged }

        // Exact + dupe-suffixed slug matches ("spinviz_tv", "spinviz_tv_2", …).
        let slugMatches = candidates.filter {
            $0.slug == slug || $0.slug.hasPrefix("\(slug)_")
        }
        // Friendly-name matches as a fallback (name may not slugify identically).
        let nameMatches = candidates.filter { slugify($0.friendlyName) == slug }

        let pool = slugMatches.isEmpty ? nameMatches : slugMatches
        guard !pool.isEmpty else { return nil }

        return best(of: pool)?.entityId
    }

    /// Rank: available before unavailable; then exact slug before suffixed; then shortest slug.
    private static func best(of pool: [HaPlayerState]) -> HaPlayerState? {
        pool.min { a, b in
            if a.isAvailable != b.isAvailable { return a.isAvailable && !b.isAvailable }
            if a.slug.count != b.slug.count { return a.slug.count < b.slug.count }
            return a.slug < b.slug
        }
    }

    /// "SpinViz TV" -> "spinviz_tv"  ·  "Living-Room" -> "living_room"
    static func slugify(_ name: String) -> String {
        name.trimmingCharacters(in: .whitespacesAndNewlines)
            .lowercased()
            .replacingOccurrences(of: "-", with: "_")
            .replacingOccurrences(of: " ", with: "_")
            .split(separator: "_", omittingEmptySubsequences: true)
            .joined(separator: "_")
    }
}

// MARK: - REST client

/// Thin async/await wrapper over HA's REST API. Token auth, bounded timeouts, typed errors.
/// One instance per (baseURL, token); rebuilt when Settings change.
struct HaClient {
    let baseURL: URL
    let token: String
    private let session: URLSession

    init(baseURL: URL, token: String, session: URLSession? = nil) {
        self.baseURL = baseURL
        self.token = token
        if let session {
            self.session = session
        } else {
            let cfg = URLSessionConfiguration.ephemeral
            cfg.timeoutIntervalForRequest = 10
            cfg.timeoutIntervalForResource = 15
            cfg.waitsForConnectivity = false
            self.session = URLSession(configuration: cfg)
        }
    }

    /// Build from ServerConfig, or nil if HA isn't fully configured.
    init?(fromConfig: Void = ()) {
        guard let url = ServerConfig.haNormalizedBaseURL else { return nil }
        let tok = ServerConfig.haToken.trimmingCharacters(in: .whitespacesAndNewlines)
        guard !tok.isEmpty else { return nil }
        self.init(baseURL: url, token: tok)
    }

    // MARK: Requests

    /// GET /api/states → all media_player entities.
    func fetchPlayers() async throws -> [HaPlayerState] {
        let data = try await get(path: "/api/states")
        return try HaParsing.players(fromStatesJSON: data)
    }

    /// POST /api/services/<domain>/<service> with a JSON body. Fire-and-forget (ignores body).
    func callService(domain: String, service: String, data: [String: Any]) async throws {
        _ = try await post(path: "/api/services/\(domain)/\(service)", json: data, returnResponse: false)
    }

    /// POST music_assistant.get_queue with return_response and parse the queue.
    func fetchQueue(entityId: String) async throws -> [HaQueueItem] {
        let data = try await post(
            path: "/api/services/music_assistant/get_queue",
            json: ["entity_id": entityId],
            returnResponse: true
        )
        return try HaParsing.queue(fromServiceResponse: data, entityId: entityId)
    }

    // MARK: Transport

    private func get(path: String) async throws -> Data {
        var req = URLRequest(url: baseURL.appendingPathComponent(String(path.dropFirst())))
        req.httpMethod = "GET"
        req.setValue("Bearer \(token)", forHTTPHeaderField: "Authorization")
        return try await perform(req)
    }

    private func post(path: String, json: [String: Any], returnResponse: Bool) async throws -> Data {
        var comps = URLComponents(url: baseURL.appendingPathComponent(String(path.dropFirst())),
                                  resolvingAgainstBaseURL: false)
        if returnResponse { comps?.queryItems = [URLQueryItem(name: "return_response", value: nil)] }
        guard let url = comps?.url else { throw HaError.badURL }
        var req = URLRequest(url: url)
        req.httpMethod = "POST"
        req.setValue("Bearer \(token)", forHTTPHeaderField: "Authorization")
        req.setValue("application/json", forHTTPHeaderField: "Content-Type")
        req.httpBody = try JSONSerialization.data(withJSONObject: json)
        return try await perform(req)
    }

    private func perform(_ req: URLRequest) async throws -> Data {
        let data: Data, response: URLResponse
        do {
            (data, response) = try await session.data(for: req)
        } catch {
            throw HaError.transport(error.localizedDescription)
        }
        guard let http = response as? HTTPURLResponse else {
            throw HaError.transport("non-HTTP response")
        }
        guard (200..<300).contains(http.statusCode) else {
            throw HaError.http(status: http.statusCode)
        }
        return data
    }
}

// MARK: - Camera proxy request building (Issue 7, Foundation-only)

/// Pure builders for HA `GET /api/camera_proxy/{entity}`.
///
/// The request's `description` / `debugDescription` **never** include the token —
/// only the URL and Accept header. Tests assert that.
enum HaCameraProxy {
    static let snapshotAccept = "image/jpeg"
    static let streamAccept = "multipart/x-mixed-replace, image/jpeg, */*"

    /// A GET request spec. `authorizationHeader` is the raw `Bearer …` value so
    /// callers can apply it; it is omitted from every description.
    struct RequestSpec: Equatable, CustomStringConvertible, CustomDebugStringConvertible, Sendable {
        let url: URL
        let accept: String
        let authorizationHeader: String

        var description: String {
            "GET \(url.absoluteString) Accept=\(accept)"
        }

        var debugDescription: String { description }

        func urlRequest() -> URLRequest {
            var req = URLRequest(url: url)
            req.httpMethod = "GET"
            req.setValue(authorizationHeader, forHTTPHeaderField: "Authorization")
            req.setValue(accept, forHTTPHeaderField: "Accept")
            return req
        }
    }

    /// `GET {base}/api/camera_proxy/{entity}` — single snapshot (~1 Hz poll fallback).
    static func snapshotRequest(baseURL: URL, token: String, entityId: String) -> RequestSpec? {
        guard let url = proxyURL(baseURL: baseURL, entityId: entityId) else { return nil }
        return RequestSpec(
            url: url,
            accept: snapshotAccept,
            authorizationHeader: "Bearer \(token)"
        )
    }

    /// Same path, `Accept` prefers MJPEG multipart (phase 1b). Servers that only
    /// support stills still return a single JPEG.
    static func streamRequest(baseURL: URL, token: String, entityId: String) -> RequestSpec? {
        guard let url = proxyURL(baseURL: baseURL, entityId: entityId) else { return nil }
        return RequestSpec(
            url: url,
            accept: streamAccept,
            authorizationHeader: "Bearer \(token)"
        )
    }

    /// Absolute camera_proxy URL (no auth).
    static func proxyURL(baseURL: URL, entityId: String) -> URL? {
        let entity = entityId.trimmingCharacters(in: .whitespacesAndNewlines)
        guard !entity.isEmpty else { return nil }
        var base = baseURL.absoluteString
        if base.hasSuffix("/") { base.removeLast() }
        return URL(string: "\(base)/api/camera_proxy/\(entity)")
    }
}
