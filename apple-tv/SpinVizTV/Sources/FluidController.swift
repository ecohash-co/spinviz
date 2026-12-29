// ABOUTME: Bridges SwiftUI lifecycle to the fluid GL view — pause/fps intent
// ABOUTME: is sticky across material rebuilds (design doc §5.2).
//
// Catalog navigation (next/prev/jump, auto-advance) stays with ShaderController:
// the fluid engine is ONE catalog row; ShaderGLView owns the row index and simply
// doesn't draw while a fluid row is selected. This controller only carries the
// engine lifecycle: paused state and frame-rate cap (ambient-card throttle).

import SwiftUI

@MainActor
final class FluidController {
    weak var view: FluidGLView? {
        didSet { applyIntent() }
    }

    /// Last host intent. Re-applied whenever SwiftUI tears down and rebuilds
    /// the GL view (catalog `.id(material)`). The old consume-once buffer
    /// left the replacement view paused forever — black screen, no
    /// `fluid engine up` — which is what Ink / Smoke / Marble did on TF 38.
    private var wantPaused = true
    private var wantFPS = 0

    func setPaused(_ paused: Bool) {
        wantPaused = paused
        view?.setPaused(paused)
    }

    /// 0 = the tier's target rate (30 on Apple TV HD, 60 on 4K); >0 = explicit cap
    /// (the ambient now-playing card throttles to 2).
    func setPreferredFramesPerSecond(_ fps: Int) {
        wantFPS = max(0, fps)
        view?.setPreferredFramesPerSecond(wantFPS)
    }

    private func applyIntent() {
        guard let view else { return }
        view.setPaused(wantPaused)
        view.setPreferredFramesPerSecond(wantFPS)
    }
}

struct FluidView: UIViewRepresentable {
    var controller: FluidController? = nil
    /// Which material to render (id from scripts/gen5-fluid/materials/, or
    /// "aurora"). The view is keyed on this by the host, so a change builds a
    /// fresh FluidGLView rather than mutating a live GL context.
    var material: String = "aurora"
    /// Fired once if the engine cannot initialize (no ES3 context / no renderable
    /// format / shader compile failure). Host falls back to a cinematic scene —
    /// never a crash, never a black screen.
    var onUnavailable: (() -> Void)? = nil
    /// Cached comfort policy (identity when OFF).
    var comfort: ComfortSettings = .off

    func makeUIView(context: Context) -> FluidGLView {
        let resolved = FluidMaterials.byId(material) ?? FluidMaterials.aurora
        let view = FluidGLView(material: resolved)
        view.onUnavailable = onUnavailable
        view.applyComfort(comfort)
        controller?.view = view
        RemoteLog.shared.log(
            "fluid view created material=\(resolved.id) (asked=\(material))",
            level: "info", category: "visuals"
        )
        return view
    }

    func updateUIView(_ uiView: FluidGLView, context: Context) {
        uiView.onUnavailable = onUnavailable
        uiView.applyComfort(comfort)
    }

    static func dismantleUIView(_ uiView: FluidGLView, coordinator: ()) {
        uiView.teardown()
    }
}
