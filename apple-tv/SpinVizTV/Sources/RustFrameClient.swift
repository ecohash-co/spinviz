// ABOUTME: Dumb HTTP client for rustFrame's SpinViz provider contract.
// ABOUTME: Server owns curation; client only fetches /frame/next and /frame/channels.

import Foundation

/// SpinViz-side rustFrame client. No curation intelligence.
enum RustFrameClient {
    /// Empty on purpose: a public build must not phone the publisher's homelab.
    /// Art & Photos works only after the user sets a host in Settings.
    static let defaultBaseURL = ""
    static let defaultChannelID = "all"
    static let defaultDwellSeconds = 30

    /// True when `raw` has a host we can actually fetch from.
    static func isConfigured(_ raw: String) -> Bool {
        !normalizeBase(raw).isEmpty
    }

    struct Channel: Identifiable, Sendable, Equatable {
        let id: String
        let name: String
    }

    struct Frame: Sendable, Equatable {
        let imageURL: String
        let title: String
        let attribution: String
        let dwellSeconds: Int

        func absoluteImageURL(base: String) -> URL? {
            RustFrameClient.resolveURL(base: base, pathOrURL: imageURL)
        }
    }

    enum ClientError: Error, LocalizedError {
        case badURL
        case http(Int)
        case missingImageURL
        case decode

        var errorDescription: String? {
            switch self {
            case .badURL: return "Invalid rustFrame URL"
            case .http(let c): return "HTTP \(c)"
            case .missingImageURL: return "frame/next missing image_url"
            case .decode: return "Could not decode response"
            }
        }
    }

    static func normalizeBase(_ raw: String) -> String {
        var s = raw.trimmingCharacters(in: .whitespacesAndNewlines)
        if s.isEmpty { return "" }
        if !(s.hasPrefix("http://") || s.hasPrefix("https://")) {
            s = "http://" + s
        }
        while s.hasSuffix("/") { s.removeLast() }
        return s
    }

    static func resolveURL(base: String, pathOrURL: String) -> URL? {
        let p = pathOrURL.trimmingCharacters(in: .whitespacesAndNewlines)
        if p.hasPrefix("http://") || p.hasPrefix("https://") {
            return URL(string: p)
        }
        let b = normalizeBase(base)
        if p.hasPrefix("/") {
            return URL(string: b + p)
        }
        return URL(string: b + "/" + p)
    }

    static func fetchChannels(baseURL: String) async throws -> [Channel] {
        let base = normalizeBase(baseURL)
        guard isConfigured(base) else { throw ClientError.badURL }
        guard let url = URL(string: base + "/frame/channels") else { throw ClientError.badURL }
        let (data, response) = try await URLSession.shared.data(from: url)
        let code = (response as? HTTPURLResponse)?.statusCode ?? -1
        guard (200 ... 299).contains(code) else { throw ClientError.http(code) }
        guard let arr = try JSONSerialization.jsonObject(with: data) as? [[String: Any]] else {
            throw ClientError.decode
        }
        return arr.compactMap { o in
            guard let id = o["id"] as? String, !id.isEmpty else { return nil }
            let name = (o["name"] as? String)?.trimmingCharacters(in: .whitespacesAndNewlines)
            return Channel(id: id, name: (name?.isEmpty == false ? name! : id))
        }
    }

    static func fetchNext(baseURL: String, channelID: String?) async throws -> Frame {
        let base = normalizeBase(baseURL)
        guard isConfigured(base) else { throw ClientError.badURL }
        let path: String
        if let ch = channelID?.trimmingCharacters(in: .whitespacesAndNewlines),
           !ch.isEmpty, ch != "all"
        {
            let encoded = ch.addingPercentEncoding(withAllowedCharacters: .urlQueryAllowed) ?? ch
            path = "/frame/next?channel=\(encoded)"
        } else {
            path = "/frame/next"
        }
        guard let url = URL(string: base + path) else { throw ClientError.badURL }
        let (data, response) = try await URLSession.shared.data(from: url)
        let code = (response as? HTTPURLResponse)?.statusCode ?? -1
        guard (200 ... 299).contains(code) else { throw ClientError.http(code) }
        guard let o = try JSONSerialization.jsonObject(with: data) as? [String: Any] else {
            throw ClientError.decode
        }
        guard let imageURL = o["image_url"] as? String, !imageURL.isEmpty else {
            throw ClientError.missingImageURL
        }
        let dwellRaw = o["dwell_seconds"] as? Int ?? defaultDwellSeconds
        let dwell = min(600, max(5, dwellRaw))
        return Frame(
            imageURL: imageURL,
            title: o["title"] as? String ?? "",
            attribution: o["attribution"] as? String ?? "",
            dwellSeconds: dwell
        )
    }
}
