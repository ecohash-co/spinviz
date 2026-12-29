// ABOUTME: Device-tier projectM mesh sizing keyed on the hardware model identifier
// ABOUTME: (utsname.machine). Pure mapping so the tier choice is unit-testable.
//
// Rationale (2026-08-31 launch uplift): the App Store flagship (Apple TV 4K) was
// rendering the same 32x24 mesh as the 2015 Apple TV HD — smaller than Android's
// HIGH tier (48x36) on far weaker GPUs. Every A10X+ Apple TV comfortably clears
// 48x36; only the A8-era Apple TV HD (AppleTV5,3) keeps the conservative mesh.

import Foundation

enum DeviceTier {
    /// projectM mesh size for a hardware model identifier (`utsname.machine`).
    ///
    /// - "AppleTV5,x" (Apple TV HD, A8) -> 32x24 — the only tvOS-17-capable box
    ///   that needs the small mesh.
    /// - Everything else — AppleTV6,x (4K gen 1), AppleTV11,x (4K gen 2),
    ///   AppleTV14,x (4K gen 3), unknown FUTURE models, and the simulator
    ///   ("arm64"/"x86_64") — gets 48x36 (Android HIGH-tier parity).
    static func meshSize(forModel model: String) -> (width: Int, height: Int) {
        if model.hasPrefix("AppleTV5,") { return (32, 24) }
        return (48, 36)
    }

    /// Human-readable tier label for logs, derived from the same mapping.
    static func tierLabel(forModel model: String) -> String {
        let mesh = meshSize(forModel: model)
        return "\(mesh.width)x\(mesh.height)"
    }

    /// The running hardware's model identifier, e.g. "AppleTV14,1"
    /// (simulator reports the host arch, e.g. "arm64").
    static var currentModel: String {
        var sys = utsname()
        uname(&sys)
        return withUnsafeBytes(of: sys.machine) { raw in
            String(decoding: raw.prefix(while: { $0 != 0 }), as: UTF8.self)
        }
    }
}
