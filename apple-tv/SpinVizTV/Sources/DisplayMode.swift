// ABOUTME: Main-screen display mode (projectM visualizer vs rustFrame photos).
// ABOUTME: projectM remains the default; Art & Photos is opt-in via Settings.

import Foundation

/// What fills the main screen while Sendspin audio plays.
enum DisplayMode: String, CaseIterable, Identifiable, Sendable {
    /// Live MilkDrop/projectM visualizer (historical default).
    case visualizer
    /// rustFrame ambient slideshow (`GET /frame/next`).
    case photos

    var id: String { rawValue }

    var label: String {
        switch self {
        case .visualizer: return "Live Visualizer"
        case .photos: return "Art & Photos"
        }
    }

    static func fromStored(_ raw: String?) -> DisplayMode {
        DisplayMode(rawValue: raw ?? "") ?? .visualizer
    }
}
