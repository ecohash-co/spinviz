// ABOUTME: SwiftUI wrapper + UIView that hosts a GLES3 CAEAGLLayer and drives
// ABOUTME: libprojectM each display tick (feed synthetic PCM, render, present).
// OpenGL ES / EAGL / CAEAGLLayer are deprecated on tvOS but present and work in
// the Simulator — this is the "Route 1" spike from docs/tvos-visualizer-scope.md.

import SwiftUI
import OpenGLES
import QuartzCore

/// Bridges SwiftUI remote actions (which run on the main actor) to the GL engine's
/// thread-safe command queue. Held by `ContentView`; wired to the live GL view in
/// `makeUIView`. Enqueued commands are applied on the render thread in `renderTick`.
@MainActor
final class ProjectMController {
    weak var view: ProjectMGLView? {
        didSet { flushBuffered() }
    }
    /// Commands issued before the GL view is wired (SwiftUI onAppear can run before
    /// makeUIView on some paths) are buffered here and flushed on attach, so the
    /// launch-time playlist/config push can never be lost.
    private var buffered: [ProjectMEngine.PresetCommand] = []

    /// Set when the user manually changes preset so the UI can toast the resulting
    /// preset name (which arrives asynchronously via onPresetChange) while staying
    /// silent for the auto-cycle.
    var manualChangePending = false

    func nextPreset() { manualChangePending = true; send(.next) }
    func previousPreset() { manualChangePending = true; send(.previous) }

    /// Jump to a row of the current playlist (Vibes browser selection).
    func jumpToPreset(at index: Int) { manualChangePending = true; send(.jump(index)) }

    /// Replace the engine playlist (see PresetCommand.setPlaylist for jumpTo semantics).
    func setPlaylist(_ paths: [String], jumpTo: Int? = nil) {
        send(.setPlaylist(paths, jumpTo: jumpTo))
    }

    /// Reconfigure the auto-cycle (nil interval = hold the current preset forever).
    func setAutoAdvance(_ interval: TimeInterval?, random: Bool) {
        send(.setAutoAdvance(interval, random: random))
    }

    private func send(_ command: ProjectMEngine.PresetCommand) {
        if let view {
            view.enqueuePreset(command)
        } else {
            buffered.append(command)
        }
    }

    private func flushBuffered() {
        guard let view else { return }
        if !buffered.isEmpty {
            buffered.forEach { view.enqueuePreset($0) }
            buffered.removeAll()
        }
        if let bufferedPaused {
            view.setPaused(bufferedPaused)
            self.bufferedPaused = nil
        }
    }

    /// Soft-cut / hard-cut policy for preset transitions (Issue 5).
    func setTransition(seconds: Double, hardCut: Bool) {
        view?.setTransition(seconds: seconds, hardCut: hardCut)
    }

    /// Throttle the render loop for the ambient/idle card: dropping to a few fps is a big
    /// energy win and removes full-brightness motion at 3 AM (research §3d). Pass a low value
    /// (e.g. 2) when ambient engages and the normal display rate (0 = system default) to resume.
    func setPreferredFramesPerSecond(_ fps: Int) { view?.setPreferredFramesPerSecond(fps) }

    /// Pause the display-link so cinematic GLES can own PCM + GPU. Buffered until the
    /// GL view is wired (same as playlist commands).
    func setPaused(_ paused: Bool) {
        if let view {
            view.setPaused(paused)
        } else {
            bufferedPaused = paused
        }
    }

    private var bufferedPaused: Bool?
}

struct ProjectMView: UIViewRepresentable {
    /// Optional bridge for manual preset control from the UI.
    var controller: ProjectMController? = nil
    /// Reports the currently-displayed preset PATH back to SwiftUI (the caller derives
    /// the display name / stable id from it — see VibeLibrary).
    var onPresetChange: ((String) -> Void)? = nil
    /// Cached comfort policy (identity when OFF).
    var comfort: ComfortSettings = .off

    func makeUIView(context: Context) -> ProjectMGLView {
        let view = ProjectMGLView()
        view.onPresetChange = onPresetChange
        view.applyComfort(comfort)
        controller?.view = view
        return view
    }

    func updateUIView(_ uiView: ProjectMGLView, context: Context) {
        uiView.applyComfort(comfort)
    }

    static func dismantleUIView(_ uiView: ProjectMGLView, coordinator: ()) {
        uiView.teardown()
    }
}

final class ProjectMGLView: UIView {
    override class var layerClass: AnyClass { CAEAGLLayer.self }

    var onPresetChange: ((String) -> Void)?

    private var context: EAGLContext?
    private let engine = ProjectMEngine()

    private var framebuffer: GLuint = 0
    private var colorRenderbuffer: GLuint = 0
    private var drawableWidth: GLint = 0
    private var drawableHeight: GLint = 0

    private var displayLink: CADisplayLink?
    private var lastPresetPath = ""

    // FPS telemetry (Android parity: the 5s "render fps=" logcat line). Frames are
    // counted against CADisplayLink timestamps and reported through RemoteLog so
    // Loki shows the real device render rate — every uplift decision needs this.
    private var fpsWindowStart: CFTimeInterval = 0
    private var fpsFrameCount = 0
    private let fpsReportInterval: CFTimeInterval = 5
    private var perf = FrameStats(budgetMs: 1000.0 / 60.0)

    /// Debug-only latency calibration state machine (inactive in release).
    private let calibration = CalibrationState { CalibrationConfig.active }

    override init(frame: CGRect) {
        super.init(frame: frame)
        configureLayer()
        setUpContext()
        startDisplayLink()
    }

    required init?(coder: NSCoder) {
        super.init(coder: coder)
        configureLayer()
        setUpContext()
        startDisplayLink()
    }

    private func configureLayer() {
        guard let eaglLayer = layer as? CAEAGLLayer else { return }
        eaglLayer.isOpaque = true
        eaglLayer.drawableProperties = [
            kEAGLDrawablePropertyRetainedBacking: false,
            kEAGLDrawablePropertyColorFormat: kEAGLColorFormatRGBA8
        ]
        // Render at native pixel density.
        contentScaleFactor = UIScreen.main.scale
    }

    private func setUpContext() {
        guard let ctx = EAGLContext(api: .openGLES3) else {
            NSLog("[ProjectMGLView] failed to create GLES3 context")
            return
        }
        context = ctx
    }

    private func startDisplayLink() {
        let link = CADisplayLink(target: self, selector: #selector(renderTick(_:)))
        link.add(to: .main, forMode: .common)
        displayLink = link
    }

    /// Apply the comfort policy (identity when OFF).
    func applyComfort(_ settings: ComfortSettings) {
        engine.setComfort(settings)
    }

    /// Cap the display-link rate (0 = system default / full rate). Used by the ambient card to
    /// hard-throttle the projectM loop while it owns the screen.
    func setPreferredFramesPerSecond(_ fps: Int) {
        displayLink?.preferredFramesPerSecond = max(0, fps)
        fpsWindowStart = 0 // restart the telemetry window at the new rate
        let rate = fps > 0 ? fps : Int(UIScreen.main.maximumFramesPerSecond)
        perf.budgetMs = 1000.0 / Double(max(1, rate))
    }

    func setPaused(_ paused: Bool) {
        displayLink?.isPaused = paused
        fpsWindowStart = 0 // don't count the paused gap as rendered time
        if paused { perf.reset() }
    }

    /// Soft-cut duration + hard-cut flag for preset transitions (Issue 5).
    func setTransition(seconds: Double, hardCut: Bool) {
        engine.softCutSeconds = max(0.05, seconds)
        engine.preferHardCut = hardCut
    }

    // MARK: - Framebuffer

    private func ensureFramebuffer() {
        guard let ctx = context, let eaglLayer = layer as? CAEAGLLayer else { return }
        EAGLContext.setCurrent(ctx)

        if framebuffer == 0 {
            glGenFramebuffers(1, &framebuffer)
            glGenRenderbuffers(1, &colorRenderbuffer)
        }

        glBindFramebuffer(GLenum(GL_FRAMEBUFFER), framebuffer)
        glBindRenderbuffer(GLenum(GL_RENDERBUFFER), colorRenderbuffer)
        // Bind the layer's storage to the color renderbuffer.
        ctx.renderbufferStorage(Int(GL_RENDERBUFFER), from: eaglLayer)
        glFramebufferRenderbuffer(GLenum(GL_FRAMEBUFFER), GLenum(GL_COLOR_ATTACHMENT0),
                                  GLenum(GL_RENDERBUFFER), colorRenderbuffer)

        glGetRenderbufferParameteriv(GLenum(GL_RENDERBUFFER), GLenum(GL_RENDERBUFFER_WIDTH), &drawableWidth)
        glGetRenderbufferParameteriv(GLenum(GL_RENDERBUFFER), GLenum(GL_RENDERBUFFER_HEIGHT), &drawableHeight)

        let status = glCheckFramebufferStatus(GLenum(GL_FRAMEBUFFER))
        if status != GLenum(GL_FRAMEBUFFER_COMPLETE) {
            NSLog("[ProjectMGLView] incomplete framebuffer: 0x\(String(status, radix: 16))")
        }
    }

    override func layoutSubviews() {
        super.layoutSubviews()
        guard bounds.width > 0, bounds.height > 0 else { return }
        // Re-create the drawable at the new size.
        ensureFramebuffer()
        if engine.isReady {
            engine.setWindowSize(width: Int(drawableWidth), height: Int(drawableHeight))
        }
    }

    // MARK: - Render loop

    @objc private func renderTick(_ link: CADisplayLink) {
        guard let ctx = context else { return }
        EAGLContext.setCurrent(ctx)

        if drawableWidth == 0 || drawableHeight == 0 {
            ensureFramebuffer()
            guard drawableWidth > 0, drawableHeight > 0 else { return }
        }

        if !engine.isReady {
            engine.start(width: Int(drawableWidth), height: Int(drawableHeight))
        }

        // Apply any manual preset changes first so a button press wins over an
        // auto-advance in the same tick; both run here with the GL context current.
        engine.drainCommands()
        engine.advancePresetIfDue()
        engine.feedAudio()

        glBindFramebuffer(GLenum(GL_FRAMEBUFFER), framebuffer)
        glViewport(0, 0, drawableWidth, drawableHeight)
        glClearColor(0, 0, 0, 1)
        glClear(GLbitfield(GL_COLOR_BUFFER_BIT))

        engine.renderFrame(intoFBO: framebuffer)

        // Debug-only latency calibration overlay (release: active == false).
        // projectM owns beat detection internally, so the marker is driven by the
        // PCM-tap clap/click arrival consumed from CalibrationConfig.
        if CalibrationConfig.active {
            if let tap = CalibrationConfig.consumeTapArrival() {
                CalibrationConfig.noteTap(tap, triggerForNextFrame: true)
            }
            CalibrationOverlay.drawIfActive(
                state: calibration,
                width: drawableWidth,
                height: drawableHeight,
                presentMs: CACurrentMediaTime() * 1000.0
            )
        }
        glBindRenderbuffer(GLenum(GL_RENDERBUFFER), colorRenderbuffer)
        ctx.presentRenderbuffer(Int(GL_RENDERBUFFER))

        // 5 s frame-time histogram (docs/BLACK-SCREEN-TRIAGE-2026-12-28.md §5).
        // projectM has no ShaderPost graph → post=0.
        if let snap = perf.onFrame(nowMs: link.timestamp * 1000.0) {
            let sceneName = FrameStats.sanitizeScene(engine.currentPresetName, stripExtension: false)
            let line = snap.line(
                engine: "projectm",
                scene: sceneName,
                drawable: "\(drawableWidth)x\(drawableHeight)",
                post: false
            )
            NSLog("[ProjectMView] \(line)")
            RemoteLog.shared.log(line, level: "info", category: "visuals")
        }

        let path = engine.currentPresetPath ?? ""
        if path != lastPresetPath, !path.isEmpty {
            lastPresetPath = path
            DispatchQueue.main.async { [weak self] in self?.onPresetChange?(path) }
        }

        // FPS telemetry: count presented frames against the display-link clock and
        // report every ~5s (mirrors Android's 5s "render fps=" logcat line).
        fpsFrameCount += 1
        if fpsWindowStart == 0 {
            fpsWindowStart = link.timestamp
            fpsFrameCount = 0
        } else {
            let elapsed = link.timestamp - fpsWindowStart
            if elapsed >= fpsReportInterval {
                let fps = Double(fpsFrameCount) / elapsed
                RemoteLog.shared.log(
                    String(format: "render fps=%.1f drawable=%dx%d", fps, drawableWidth, drawableHeight),
                    level: "info", category: "visuals"
                )
                fpsWindowStart = link.timestamp
                fpsFrameCount = 0
            }
        }
    }

    /// Forward a manual preset command to the engine (thread-safe; applied on the
    /// render thread in `renderTick`).
    func enqueuePreset(_ command: ProjectMEngine.PresetCommand) {
        engine.enqueue(command)
    }

    func teardown() {
        displayLink?.invalidate()
        displayLink = nil
        if let ctx = context { EAGLContext.setCurrent(ctx) }
        if framebuffer != 0 { glDeleteFramebuffers(1, &framebuffer); framebuffer = 0 }
        if colorRenderbuffer != 0 { glDeleteRenderbuffers(1, &colorRenderbuffer); colorRenderbuffer = 0 }
        EAGLContext.setCurrent(nil)
    }
}
