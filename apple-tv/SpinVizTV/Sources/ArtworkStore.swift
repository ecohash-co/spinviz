// ABOUTME: NSCache-backed async loader that turns a Music Assistant `artwork_url`
// ABOUTME: into a UIImage (and an MPMediaItemArtwork) for the system Now Playing tile.
//
// tvOS's AsyncImage has no reliable caching (only the shared URLCache), and
// MPMediaItemArtwork wants a UIImage synchronously from its request handler, so we
// keep a small in-memory NSCache<NSURL, UIImage> and pre-fetch on the main actor.
// Android downsamples artwork to 512 px (PlaybackService.kt); we hand MediaPlayer the
// decoded image and let it size to the requested bounds.

import Foundation
import MediaPlayer
#if canImport(UIKit)
import UIKit
#endif

/// Loads + caches remote artwork. Shared singleton so the HUD card (P1) and the
/// NowPlayingCoordinator draw from one cache.
final class ArtworkStore: @unchecked Sendable {
    static let shared = ArtworkStore()

    private let cache = NSCache<NSURL, UIImage>()
    private let session: URLSession

    private init() {
        cache.countLimit = 8 // a handful of recent covers is plenty
        let cfg = URLSessionConfiguration.ephemeral
        cfg.timeoutIntervalForRequest = 10
        cfg.waitsForConnectivity = false
        session = URLSession(configuration: cfg)
    }

    /// Return a cached image immediately if present.
    func cachedImage(for url: URL) -> UIImage? {
        cache.object(forKey: url as NSURL)
    }

    /// Fetch (or return cached) artwork for `url`. Returns nil on any failure — callers
    /// fall back to a placeholder. Decoding happens off the main thread inside the
    /// URLSession completion; the cache write is thread-safe (NSCache).
    func image(for url: URL) async -> UIImage? {
        if let hit = cachedImage(for: url) { return hit }
        do {
            let (data, response) = try await session.data(from: url)
            if let http = response as? HTTPURLResponse, !(200...299).contains(http.statusCode) {
                RemoteLog.shared.log(
                    "artwork fetch HTTP \(http.statusCode) for \(url.absoluteString)",
                    level: "warn", category: "artwork"
                )
                return nil
            }
            guard let image = UIImage(data: data) else { return nil }
            cache.setObject(image, forKey: url as NSURL)
            return image
        } catch {
            RemoteLog.shared.log(
                "artwork fetch failed for \(url.absoluteString): \(error.localizedDescription)",
                level: "warn", category: "artwork"
            )
            return nil
        }
    }

    /// Build an `MPMediaItemArtwork` from an already-decoded image, sized on demand by
    /// MediaPlayer via the request handler.
    func mediaItemArtwork(from image: UIImage) -> MPMediaItemArtwork {
        MPMediaItemArtwork(boundsSize: image.size) { _ in image }
    }
}
