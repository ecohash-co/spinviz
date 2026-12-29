// ABOUTME: Fullscreen GLES2 quad that runs the cinematic Ambient fragment shaders.
// ABOUTME: v2 draws scene → bloom → composite into the CAEAGLLayer; v1 if post fails.

import SwiftUI
import UIKit
import OpenGLES
import QuartzCore

/// Bridges SwiftUI remote actions to the shader GL view (same shape as `ProjectMController`).
@MainActor
final class ShaderController {
    weak var view: ShaderGLView? {
        didSet { flushBuffered() }
    }

    var manualChangePending = false

    private var buffered: [ShaderGLView.SceneCommand] = []
    private var bufferedPaused: Bool?
    private var bufferedFPS: Int?
    private var autoInterval: TimeInterval?
    private var autoRandom = false
    nonisolated(unsafe) private var shuffleTimer: Timer?

    func nextPreset() {
        manualChangePending = true
        send(.next)
        rescheduleAutoAdvance()
    }

    func previousPreset() {
        manualChangePending = true
        send(.previous)
        rescheduleAutoAdvance()
    }

    func jumpToPreset(at index: Int, manual: Bool = true) {
        if manual { manualChangePending = true }
        send(.jump(index))
        rescheduleAutoAdvance()
    }

    func setAutoAdvance(_ interval: TimeInterval?, random: Bool) {
        autoInterval = interval
        autoRandom = random
        rescheduleAutoAdvance()
    }

    func setPaused(_ paused: Bool) {
        if let view {
            view.setPaused(paused)
        } else {
            bufferedPaused = paused
        }
    }

    func setPreferredFramesPerSecond(_ fps: Int) {
        if let view {
            view.setPreferredFramesPerSecond(fps)
        } else {
            bufferedFPS = fps
        }
    }

    private func send(_ command: ShaderGLView.SceneCommand) {
        if let view {
            view.enqueue(command)
            view.pumpCommands()
        } else {
            buffered.append(command)
        }
    }

    private func flushBuffered() {
        guard let view else { return }
        if !buffered.isEmpty {
            buffered.forEach { view.enqueue($0) }
            buffered.removeAll()
            view.pumpCommands()
        }
        if let bufferedPaused {
            view.setPaused(bufferedPaused)
            self.bufferedPaused = nil
        }
        if let bufferedFPS {
            view.setPreferredFramesPerSecond(bufferedFPS)
            self.bufferedFPS = nil
        }
    }

    private func rescheduleAutoAdvance() {
        shuffleTimer?.invalidate()
        shuffleTimer = nil
        guard let autoInterval, autoInterval > 0 else { return }
        let random = autoRandom
        let timer = Timer(timeInterval: autoInterval, repeats: true) { [weak self] _ in
            Task { @MainActor in
                guard let self else { return }
                self.send(random ? .randomOther : .next)
            }
        }
        RunLoop.main.add(timer, forMode: .common)
        shuffleTimer = timer
    }

    nonisolated deinit {
        shuffleTimer?.invalidate()
    }
}

struct ShaderView: UIViewRepresentable {
    var controller: ShaderController? = nil
    var onSceneChange: ((CinematicScene) -> Void)? = nil
    var comfort: ComfortSettings = .off

    func makeUIView(context: Context) -> ShaderGLView {
        let view = ShaderGLView()
        view.onSceneChange = onSceneChange
        view.applyComfort(comfort)
        controller?.view = view
        return view
    }

    func updateUIView(_ uiView: ShaderGLView, context: Context) {
        uiView.onSceneChange = onSceneChange
        uiView.applyComfort(comfort)
    }

    static func dismantleUIView(_ uiView: ShaderGLView, coordinator: ()) {
        uiView.teardown()
    }
}

final class ShaderGLView: UIView {
    enum SceneCommand {
        case next, previous, jump(Int), randomOther
    }

    override class var layerClass: AnyClass { CAEAGLLayer.self }

    var onSceneChange: ((CinematicScene) -> Void)?
    private(set) var currentIndex = 0

    private var context: EAGLContext?
    private var framebuffer: GLuint = 0
    private var colorRenderbuffer: GLuint = 0
    private var drawableWidth: GLint = 0
    private var drawableHeight: GLint = 0

    private var displayLink: CADisplayLink?
    private var program: GLuint = 0
    private var fftTexture: GLuint = 0
    private var waveformTexture: GLuint = 0
    private var vertexSource: String = ""
    private var startTime: CFTimeInterval = 0
    private var didAttemptInitialLoad = false

    private var aPositionLoc: GLint = -1
    private var aUvLoc: GLint = -1
    private var uTimeLoc: GLint = -1
    private var uBassLoc: GLint = -1
    private var uMidLoc: GLint = -1
    private var uTrebleLoc: GLint = -1
    private var uEnergyLoc: GLint = -1
    private var uBeatLoc: GLint = -1
    private var uTempoLoc: GLint = -1
    private var uSlowEnergyLoc: GLint = -1
    private var uPhraseLoc: GLint = -1
    private var uResolutionLoc: GLint = -1
    private var uFftLoc: GLint = -1
    private var uWaveformLoc: GLint = -1

    private var smoothBass: Float = 0
    private var smoothMid: Float = 0
    private var smoothTreble: Float = 0
    private var smoothEnergy: Float = 0
    private var smoothBeat: Float = 0
    private var lastBeatFrameAt: CFTimeInterval = 0
    private var smoothSlowEnergy: Float = 0
    private var smoothPhrase: Float = 0

    private let post = ShaderPost()
    private var pendingClearPrev = false
    private var loggedV1Fallback = false
    private var perf = FrameStats(budgetMs: 1000.0 / 60.0)

    /// Cached comfort policy (read from UserDefaults at create + on pref change).
    /// Defaults are identity so an untouched install renders as before.
    private var comfort = ComfortSettings.off

    /// Debug-only latency calibration state machine (inactive in release).
    private let calibration = CalibrationState { CalibrationConfig.active }

    func applyComfort(_ settings: ComfortSettings) {
        comfort = settings
        ShaderAudio.shared.setComfort(settings)
    }

    private var fftBytes = [UInt8](repeating: 0, count: ShaderAudio.magCount)
    private var waveBytes = [UInt8](repeating: 0, count: ShaderAudio.fftSize)

    private let cmdLock = NSLock()
    private var pendingCommands: [SceneCommand] = []
    private let maxPendingCommands = 8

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
        contentScaleFactor = UIScreen.main.scale
        isOpaque = true
        backgroundColor = .black
    }

    private func setUpContext() {
        // Prefer ES2 so the ES 2.0 shaders (`attribute`/`varying`, no #version) compile
        // as written. Fall back to ES3 compiling the same sources if ES2 is unavailable.
        guard let ctx = EAGLContext(api: .openGLES2) ?? EAGLContext(api: .openGLES3) else {
            NSLog("[ShaderGLView] failed to create GLES2/GLES3 context")
            return
        }
        context = ctx
        vertexSource = CinematicCatalog.vertexSource() ?? ""
        startTime = CACurrentMediaTime()
    }

    private func startDisplayLink() {
        let link = CADisplayLink(target: self, selector: #selector(renderTick(_:)))
        link.isPaused = true
        link.add(to: .main, forMode: .common)
        displayLink = link
    }

    func setPaused(_ paused: Bool) {
        displayLink?.isPaused = paused
        if paused { perf.reset() }
    }

    func setPreferredFramesPerSecond(_ fps: Int) {
        displayLink?.preferredFramesPerSecond = max(0, fps)
        // Budget follows the requested cadence (ambient card = 2 fps); 0 = panel rate.
        let rate = fps > 0 ? fps : Int(UIScreen.main.maximumFramesPerSecond)
        perf.budgetMs = 1000.0 / Double(max(1, rate))
    }

    func enqueue(_ command: SceneCommand) {
        cmdLock.lock()
        if pendingCommands.count >= maxPendingCommands { pendingCommands.removeFirst() }
        pendingCommands.append(command)
        cmdLock.unlock()
    }

    /// Run queued next/prev without a display-link tick. Used while fluid owns
    /// the GPU so this view can stay paused (no 5 fps EAGL steal).
    func pumpCommands() {
        drainCommands()
        if !didAttemptInitialLoad {
            didAttemptInitialLoad = true
            if program == 0 {
                loadScene(at: currentIndex)
            }
        }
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
        ctx.renderbufferStorage(Int(GL_RENDERBUFFER), from: eaglLayer)
        glFramebufferRenderbuffer(
            GLenum(GL_FRAMEBUFFER), GLenum(GL_COLOR_ATTACHMENT0),
            GLenum(GL_RENDERBUFFER), colorRenderbuffer
        )

        glGetRenderbufferParameteriv(GLenum(GL_RENDERBUFFER), GLenum(GL_RENDERBUFFER_WIDTH), &drawableWidth)
        glGetRenderbufferParameteriv(GLenum(GL_RENDERBUFFER), GLenum(GL_RENDERBUFFER_HEIGHT), &drawableHeight)

        let status = glCheckFramebufferStatus(GLenum(GL_FRAMEBUFFER))
        if status != GLenum(GL_FRAMEBUFFER_COMPLETE) {
            NSLog("[ShaderGLView] incomplete framebuffer: 0x\(String(status, radix: 16))")
        }
    }

    private func ensureTextures() {
        guard fftTexture == 0 else { return }
        var ids: [GLuint] = [0, 0]
        ids.withUnsafeMutableBufferPointer { buf in
            glGenTextures(2, buf.baseAddress)
        }
        fftTexture = ids[0]
        waveformTexture = ids[1]
        glPixelStorei(GLenum(GL_UNPACK_ALIGNMENT), 1)
        setupLuminanceTexture(fftTexture, width: ShaderAudio.magCount)
        setupLuminanceTexture(waveformTexture, width: ShaderAudio.fftSize)
    }

    private func setupLuminanceTexture(_ id: GLuint, width: Int) {
        glBindTexture(GLenum(GL_TEXTURE_2D), id)
        glTexParameteri(GLenum(GL_TEXTURE_2D), GLenum(GL_TEXTURE_MIN_FILTER), GLint(GL_LINEAR))
        glTexParameteri(GLenum(GL_TEXTURE_2D), GLenum(GL_TEXTURE_MAG_FILTER), GLint(GL_LINEAR))
        glTexParameteri(GLenum(GL_TEXTURE_2D), GLenum(GL_TEXTURE_WRAP_S), GLint(GL_CLAMP_TO_EDGE))
        glTexParameteri(GLenum(GL_TEXTURE_2D), GLenum(GL_TEXTURE_WRAP_T), GLint(GL_CLAMP_TO_EDGE))
        glTexImage2D(
            GLenum(GL_TEXTURE_2D), 0, GLint(GL_LUMINANCE),
            GLsizei(width), 1, 0,
            GLenum(GL_LUMINANCE), GLenum(GL_UNSIGNED_BYTE), nil
        )
    }

    override func layoutSubviews() {
        super.layoutSubviews()
        guard bounds.width > 0, bounds.height > 0 else { return }
        ensureFramebuffer()
        _ = post.prepare(vertexSource: vertexSource, width: drawableWidth, height: drawableHeight)
    }

    // MARK: - Render loop

    @objc private func renderTick(_ link: CADisplayLink) {
        drainCommands()
        if !didAttemptInitialLoad {
            didAttemptInitialLoad = true
            if program == 0 {
                loadScene(at: currentIndex)
            }
        }

        // Fluid owns the GPU. Do not steal EAGLContext — Loki on 42 showed a
        // 160 ms hitch every 8.0 s while this 5 fps trickle setCurrent'd.
        if CinematicCatalog.scene(at: currentIndex)?.engine == .fluid { return }

        guard let ctx = context else { return }
        EAGLContext.setCurrent(ctx)

        if drawableWidth == 0 || drawableHeight == 0 {
            ensureFramebuffer()
            guard drawableWidth > 0, drawableHeight > 0 else { return }
        }
        ensureTextures()

        ShaderAudio.shared.tick()

        glDisable(GLenum(GL_DEPTH_TEST))
        glDisable(GLenum(GL_BLEND))

        let postOK = post.prepare(vertexSource: vertexSource, width: drawableWidth, height: drawableHeight)
        if postOK, pendingClearPrev {
            post.clearPrev()
            pendingClearPrev = false
        }
        if !postOK, !loggedV1Fallback {
            loggedV1Fallback = true
            NSLog("[ShaderGLView] cinematic v2 post unavailable — v1 direct path")
        }

        if program != 0 {
            if postOK {
                post.bindSceneTarget()
                glClearColor(0, 0, 0, 1)
                glClear(GLbitfield(GL_COLOR_BUFFER_BIT))
                drawQuad()
                glActiveTexture(GLenum(GL_TEXTURE0))
                glBindTexture(GLenum(GL_TEXTURE_2D), 0)
                glActiveTexture(GLenum(GL_TEXTURE1))
                glBindTexture(GLenum(GL_TEXTURE_2D), 0)
                let scene = CinematicCatalog.scene(at: currentIndex)
                post.bloomAndComposite(
                    layerFBO: framebuffer,
                    width: drawableWidth,
                    height: drawableHeight,
                    bloomAmount: (scene?.bloomAmount ?? 0.5) * comfort.bloomScale,
                    feedback: (scene?.feedbackAmount ?? 0.1) * comfort.feedbackScale,
                    time: Float(CACurrentMediaTime() - startTime)
                )
            } else {
                glBindFramebuffer(GLenum(GL_FRAMEBUFFER), framebuffer)
                glViewport(0, 0, drawableWidth, drawableHeight)
                glClearColor(0, 0, 0, 1)
                glClear(GLbitfield(GL_COLOR_BUFFER_BIT))
                drawQuad()
            }
        } else {
            glBindFramebuffer(GLenum(GL_FRAMEBUFFER), framebuffer)
            glViewport(0, 0, drawableWidth, drawableHeight)
            glClearColor(0, 0, 0, 1)
            glClear(GLbitfield(GL_COLOR_BUFFER_BIT))
        }

        glBindFramebuffer(GLenum(GL_FRAMEBUFFER), framebuffer)
        // Debug-only latency calibration overlay, drawn into the bound layer FBO
        // immediately before present (release: active == false). t_present is taken
        // here, just before presentRenderbuffer.
        if CalibrationConfig.active {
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
        // link.timestamp deltas: vsync wait + submit, same clock as Fluid/ProjectM.
        if let snap = perf.onFrame(nowMs: link.timestamp * 1000.0) {
            let sceneName = CinematicCatalog.scene(at: currentIndex)?.filename ?? "none"
            let drawable = "\(drawableWidth)x\(drawableHeight)"
            let line = snap.line(engine: "glsl", scene: sceneName, drawable: drawable, post: postOK)
            NSLog("[ShaderGLView] \(line)")
            RemoteLog.shared.log(line, level: "info", category: "visuals")
        }
    }

    private func drawQuad() {
        glUseProgram(program)

        let elapsed = Float(CACurrentMediaTime() - startTime)
        if uTimeLoc >= 0 { glUniform1f(uTimeLoc, elapsed) }
        if uResolutionLoc >= 0 {
            glUniform2f(uResolutionLoc, Float(drawableWidth), Float(drawableHeight))
        }

        let au = ShaderAudio.shared.snapshot()
        // au.beat is already comfort-amplitude-scaled in ShaderAudio.
        smoothBass += (au.bass - smoothBass) * 0.12
        smoothMid += (au.mid - smoothMid) * 0.12
        smoothTreble += (au.treble - smoothTreble) * 0.12
        smoothEnergy += (au.energy - smoothEnergy) * 0.12
        // Time-based beat lerp (0.25 at the 30 fps anchor): tail length is
        // refresh-independent (30 vs 60 Hz panels match).
        let now = CACurrentMediaTime()
        let beatDt = lastBeatFrameAt == 0 ? ShaderAudioLogic.beatAnchorDt : Float(now - lastBeatFrameAt)
        lastBeatFrameAt = now
        smoothBeat += (au.beat - smoothBeat) * ShaderAudioLogic.beatSmoothAlpha(dt: beatDt)

        if uBassLoc >= 0 { glUniform1f(uBassLoc, smoothBass) }
        if uMidLoc >= 0 { glUniform1f(uMidLoc, smoothMid) }
        if uTrebleLoc >= 0 { glUniform1f(uTrebleLoc, smoothTreble) }
        if uEnergyLoc >= 0 { glUniform1f(uEnergyLoc, smoothEnergy) }
        if uBeatLoc >= 0 { glUniform1f(uBeatLoc, smoothBeat) }
        if uTempoLoc >= 0 { glUniform1f(uTempoLoc, au.tempo) }
        smoothSlowEnergy += (au.slowEnergy - smoothSlowEnergy) * 0.12
        smoothPhrase += (au.phrase - smoothPhrase) * 0.12
        if uSlowEnergyLoc >= 0 { glUniform1f(uSlowEnergyLoc, smoothSlowEnergy) }
        if uPhraseLoc >= 0 { glUniform1f(uPhraseLoc, smoothPhrase) }

        uploadLuminance(texture: fftTexture, unit: GLenum(GL_TEXTURE0), data: au.fftMagnitudes, width: ShaderAudio.magCount, bipolar: false)
        if uFftLoc >= 0 { glUniform1i(uFftLoc, 0) }
        uploadLuminance(texture: waveformTexture, unit: GLenum(GL_TEXTURE1), data: au.waveform, width: ShaderAudio.fftSize, bipolar: true)
        if uWaveformLoc >= 0 { glUniform1i(uWaveformLoc, 1) }

        ShaderQuad.draw(aPosition: aPositionLoc, aUv: aUvLoc)
    }

    private func uploadLuminance(texture: GLuint, unit: GLenum, data: [Float], width: Int, bipolar: Bool) {
        if bipolar {
            for i in 0..<width {
                let v = i < data.count ? data[i] : 0
                let mapped = max(0, min(1, (v + 1) * 0.5))
                waveBytes[i] = UInt8(mapped * 255)
            }
        } else {
            for i in 0..<width {
                let v = i < data.count ? max(0, min(1, data[i])) : 0
                fftBytes[i] = UInt8(v * 255)
            }
        }
        glActiveTexture(unit)
        glBindTexture(GLenum(GL_TEXTURE_2D), texture)
        if bipolar {
            waveBytes.withUnsafeBufferPointer { ptr in
                glTexSubImage2D(
                    GLenum(GL_TEXTURE_2D), 0, 0, 0,
                    GLsizei(width), 1,
                    GLenum(GL_LUMINANCE), GLenum(GL_UNSIGNED_BYTE), ptr.baseAddress
                )
            }
        } else {
            fftBytes.withUnsafeBufferPointer { ptr in
                glTexSubImage2D(
                    GLenum(GL_TEXTURE_2D), 0, 0, 0,
                    GLsizei(width), 1,
                    GLenum(GL_LUMINANCE), GLenum(GL_UNSIGNED_BYTE), ptr.baseAddress
                )
            }
        }
    }

    private func drainCommands() {
        cmdLock.lock()
        let cmds = pendingCommands
        pendingCommands.removeAll(keepingCapacity: true)
        cmdLock.unlock()
        guard !cmds.isEmpty else { return }

        let n = CinematicCatalog.scenes.count
        var target: Int?
        for cmd in cmds {
            guard n > 0 else { continue }
            switch cmd {
            // Every landing point goes through firstAvailable so a row that
            // self-hid at runtime (fluid capability failure) is skipped in the
            // direction of travel instead of being selected again.
            case .next:
                target = CinematicCatalog.firstAvailable(
                    from: ((target ?? currentIndex) + 1) % n, step: 1)
            case .previous:
                target = CinematicCatalog.firstAvailable(
                    from: ((target ?? currentIndex) - 1 + n) % n, step: -1)
            case .jump(let index):
                target = CinematicCatalog.firstAvailable(
                    from: min(max(0, index), n - 1), step: 1)
            case .randomOther:
                guard n > 1 else { continue }
                var idx = Int.random(in: 0..<(n - 1))
                let base = target ?? currentIndex
                if idx >= base { idx += 1 }
                target = CinematicCatalog.firstAvailable(from: idx, step: 1)
            }
        }
        if let target {
            loadScene(at: target)
        }
    }

    private func loadScene(at index: Int) {
        guard let scene = CinematicCatalog.scene(at: index) else { return }
        // Fluid-engine rows have no GLSL scene of their own: keep the previous
        // program (this view stops drawing while FluidGLView owns the screen),
        // adopt the index and report the change so ContentView can swap layers.
        if scene.engine == .fluid {
            currentIndex = index
            pendingClearPrev = true
            let reported = scene
            DispatchQueue.main.async { [weak self] in self?.onSceneChange?(reported) }
            return
        }
        guard !vertexSource.isEmpty else {
            NSLog("[ShaderGLView] missing vertex_quad.glsl")
            return
        }
        guard let frag = CinematicCatalog.fragmentSource(filename: scene.filename), !frag.isEmpty else {
            NSLog("[ShaderGLView] missing fragment \(scene.filename)")
            return
        }
        if compileAndLink(vertex: vertexSource, fragment: frag, filename: scene.filename) {
            currentIndex = index
            pendingClearPrev = true
            let reported = scene
            DispatchQueue.main.async { [weak self] in self?.onSceneChange?(reported) }
        }
    }

    /// Compile/link a new program. On failure log the info log and keep the previous program.
    @discardableResult
    private func compileAndLink(vertex: String, fragment: String, filename: String) -> Bool {
        let vs = ShaderGL.compileShader(type: GLenum(GL_VERTEX_SHADER), source: vertex, label: "vertex")
        if vs == 0 { return false }
        let fs = ShaderGL.compileShader(type: GLenum(GL_FRAGMENT_SHADER), source: fragment, label: filename)
        if fs == 0 {
            glDeleteShader(vs)
            return false
        }

        let newProgram = ShaderGL.linkProgram(vertex: vs, fragment: fs, label: filename, deleteShaders: true)
        if newProgram == 0 { return false }

        if program != 0 { glDeleteProgram(program) }
        program = newProgram
        cacheLocations()
        NSLog("[ShaderGLView] compiled \(filename)")
        return true
    }

    private func cacheLocations() {
        uTimeLoc = loc("u_time")
        uBassLoc = loc("u_bass")
        uMidLoc = loc("u_mid")
        uTrebleLoc = loc("u_treble")
        uEnergyLoc = loc("u_energy")
        uBeatLoc = loc("u_beat")
        uTempoLoc = loc("u_tempo")
        uSlowEnergyLoc = loc("u_slowEnergy")
        uPhraseLoc = loc("u_phrase")
        uResolutionLoc = loc("u_resolution")
        uFftLoc = loc("u_fft")
        uWaveformLoc = loc("u_waveform")
        aPositionLoc = attrib("a_position")
        aUvLoc = attrib("a_uv")
    }

    private func loc(_ name: String) -> GLint {
        ShaderGL.uniform(program, name)
    }

    private func attrib(_ name: String) -> GLint {
        ShaderGL.attrib(program, name)
    }

    func teardown() {
        displayLink?.invalidate()
        displayLink = nil
        if let ctx = context { EAGLContext.setCurrent(ctx) }
        post.teardown()
        if program != 0 { glDeleteProgram(program); program = 0 }
        if fftTexture != 0 { glDeleteTextures(1, &fftTexture); fftTexture = 0 }
        if waveformTexture != 0 { glDeleteTextures(1, &waveformTexture); waveformTexture = 0 }
        if framebuffer != 0 { glDeleteFramebuffers(1, &framebuffer); framebuffer = 0 }
        if colorRenderbuffer != 0 { glDeleteRenderbuffers(1, &colorRenderbuffer); colorRenderbuffer = 0 }
        EAGLContext.setCurrent(nil)
    }
}
