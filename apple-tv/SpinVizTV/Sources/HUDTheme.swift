// ABOUTME: Shared chrome for the on-stage HUD — glass panel, compact 10-ft buttons
// ABOUTME: that do not scale out of the card, and a volume row that can never overflow.

import SwiftUI

enum HUDTheme {
    static let panelWidth: CGFloat = 920
    static let panelRadius: CGFloat = 28
    static let accent = Color.cyan.opacity(0.85)

    static var panelBackground: some View {
        RoundedRectangle(cornerRadius: panelRadius, style: .continuous)
            .fill(.ultraThinMaterial)
            .overlay(
                RoundedRectangle(cornerRadius: panelRadius, style: .continuous)
                    .fill(Color.black.opacity(0.38))
            )
            .overlay(
                RoundedRectangle(cornerRadius: panelRadius, style: .continuous)
                    .strokeBorder(
                        LinearGradient(
                            colors: [.white.opacity(0.28), .white.opacity(0.06)],
                            startPoint: .topLeading,
                            endPoint: .bottomTrailing
                        ),
                        lineWidth: 1
                    )
            )
            .shadow(color: .black.opacity(0.45), radius: 28, y: 16)
    }
}

/// tvOS default buttons inflate on focus and shove neighbors out of the HUD.
/// Plain chrome + a drawn ring keeps every control inside the panel.
struct HUDButtonStyle: ButtonStyle {
    func makeBody(configuration: Configuration) -> some View {
        HUDButtonChrome(configuration: configuration)
    }
}

private struct HUDButtonChrome: View {
    let configuration: ButtonStyleConfiguration
    @Environment(\.isFocused) private var focused

    var body: some View {
        configuration.label
            .padding(.horizontal, 16)
            .padding(.vertical, 10)
            .background(
                RoundedRectangle(cornerRadius: 14, style: .continuous)
                    .fill(.white.opacity(focused ? 0.20 : (configuration.isPressed ? 0.16 : 0.08)))
            )
            .overlay(
                RoundedRectangle(cornerRadius: 14, style: .continuous)
                    .strokeBorder(.white.opacity(focused ? 0.85 : 0.10), lineWidth: focused ? 2 : 1)
            )
            .scaleEffect(focused ? 1.05 : 1.0)
            .animation(.easeOut(duration: 0.12), value: focused)
            .focusEffectDisabled()
    }
}
