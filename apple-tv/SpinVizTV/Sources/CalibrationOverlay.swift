// ABOUTME: Debug-only latency calibration marker overlay — scissored glClear quads
// ABOUTME: into the just-rendered drawable, no shaders. Same layout as Android.
//
// Layout (spec §4.1 / plan §3.2):
//  - right 5 % of width, full height — side marker bar (white for the 2-frame hold
//    on a beat rising edge, dim otherwise);
//  - top-left 8 % square — toggles the same white/dim state;
//  - top-centre 8 vertical bars — frame index mod 256, MSB left (always white on a
//    black backing so the index is readable over any scene).
// Small area (≤ ~13 % of the screen), never a full-frame flash. Restores the GL
// color mask, scissor box and scissor test so the engine's state is untouched.
//
// Compiled into the app target only (GL/OpenGLES); the pure state machine lives in
// CalibrationState.swift (also in SpinVizTVLogicTests).

import Foundation
import OpenGLES
#if DEBUG
import AVFAudio
#endif

enum CalibrationOverlay {
    private static let tag = "Calibration"
    private static let barFrac: Float = 0.05
    private static let cornerFrac: Float = 0.08
    private static let stripeHFrac: Float = 0.06
    private static let stripeWFrac: Float = 0.28
    private static let stripeGapFrac: Float = 0.012
    /// Dim level when the marker is off (readable as "off" on camera).
    private static let dim: Float = 0.12

    nonisolated(unsafe) private static var frameCounter = 0

    static func resetCounter() { frameCounter = 0 }

    /// Consume the audio-tap beat edge (if any) and draw the overlay when
    /// `CalibrationConfig.active`. The edge is latched by `CalibrationConfig.noteTap`
    /// on the audio/analysis thread so a beat that decays between frames is seen.
    /// `presentMs` is `CACurrentMediaTime() * 1000` taken just before
    /// `presentRenderbuffer` — this is `t_present`.
    static func drawIfActive(
        state: CalibrationState,
        width: GLint,
        height: GLint,
        presentMs: Double
    ) {
        guard CalibrationConfig.active else { return }
        frameCounter += 1
        let beat: Float = CalibrationConfig.consumeTrigger() ? 1.0 : 0.0
        guard let frame = state.update(
            beat: beat,
            frameIndex: frameCounter,
            nowMs: presentMs,
            tTapMs: CalibrationConfig.tTapMs,
            audioLatencyMs: .nan
        ) else { return }
        if frame.logLine != nil {
            let lat: Double
            #if DEBUG
            lat = Double(AVAudioSession.sharedInstance().outputLatency) * 1000.0
            #else
            lat = .nan
            #endif
            let line = CalibrationState.formatLogLine(
                tTapMs: CalibrationConfig.tTapMs,
                tPresentMs: presentMs,
                frame: frameCounter,
                audioLatencyMs: lat
            )
            NSLog("[\(tag)] \(line)")
            #if DEBUG
            RemoteLog.shared.log(line, level: "info", category: "visuals")
            #endif
        }
        draw(width: width, height: height, markerOn: frame.markerOn, stripe: frame.stripe)
    }

    /// GL thread only. Draws the marker bar, corner square and 8-bar frame stripe.
    static func draw(width: GLint, height: GLint, markerOn: Bool, stripe: [Int]) {
        guard width > 0, height > 0 else { return }
        let w = Int(width)
        let h = Int(height)

        var mask: [GLboolean] = [0, 0, 0, 0]
        glGetBooleanv(GLenum(GL_COLOR_WRITEMASK), &mask)
        var box: [GLint] = [0, 0, 0, 0]
        glGetIntegerv(GLenum(GL_SCISSOR_BOX), &box)
        let scissorWasOn = glIsEnabled(GLenum(GL_SCISSOR_TEST)) != GLboolean(GL_FALSE)

        glColorMask(GLboolean(GL_TRUE), GLboolean(GL_TRUE), GLboolean(GL_TRUE), GLboolean(GL_TRUE))
        glEnable(GLenum(GL_SCISSOR_TEST))

        let v = markerOn ? 1.0 : dim
        glClearColor(GLfloat(v), GLfloat(v), GLfloat(v), 1.0)

        // 1. Right 5 % side marker bar (full height). GL origin is bottom-left.
        let barW = max(1, Int(Float(w) * barFrac))
        clearRect(w - barW, 0, barW, h)

        // 2. Top-left 8 % square.
        let corner = max(1, Int(Float(min(w, h)) * cornerFrac))
        clearRect(0, h - corner, corner, corner)

        // 3. Frame counter stripe, top-centre, 8 bars MSB left.
        let stripeW = max(8, Int(Float(w) * stripeWFrac))
        let stripeH = max(1, Int(Float(h) * stripeHFrac))
        let x0 = (w - stripeW) / 2
        let y0 = h - stripeH
        glClearColor(0, 0, 0, 1)
        clearRect(x0, y0, stripeW, stripeH)
        glClearColor(1, 1, 1, 1)

        let gap = max(1, Int(Float(w) * stripeGapFrac))
        let inner = max(8, stripeW - 2 * gap)
        let barPitch = inner / 8
        let bitW = max(1, barPitch - gap)
        let startX = x0 + gap + ((inner - (barPitch * 8 - gap)) / 2)
        for i in 0..<8 where i < stripe.count && stripe[i] != 0 {
            clearRect(startX + i * barPitch, y0 + gap, bitW, max(1, stripeH - 2 * gap))
        }

        // Restore state.
        if !scissorWasOn { glDisable(GLenum(GL_SCISSOR_TEST)) }
        glScissor(box[0], box[1], box[2], box[3])
        glColorMask(mask[0], mask[1], mask[2], mask[3])
    }

    private static func clearRect(_ x: Int, _ y: Int, _ w: Int, _ h: Int) {
        glScissor(GLint(x), GLint(y), GLsizei(w), GLsizei(h))
        glClear(GLbitfield(GL_COLOR_BUFFER_BIT))
    }
}
