// ABOUTME: Aurora Drift fluid engine host — GLES3 CAEAGLLayer running the canonical
// ABOUTME: multipass Stable-Fluids graph (scripts/gen5-fluid/shaders) at device tier.
//
// The tvOS "Pipeline 3" host (design doc §5.2): EAGLContext(.openGLES3) REQUIRED
// (no ES2 fallback — GLES3 FBO ping-pong through the existing EAGL path, the same
// API ProjectMView ships on every box). Per frame it runs the design §2.2 pass
// graph: conductor (CPU) → splat ×K → curl → vorticity → divergence → Jacobi ×N
// (pressure decay folded into iteration 0) → gradient subtract → advect velocity
// → advect dye → bloom prefilter → separable blur ladder → display.
//
// Shaders are the byte-identical canonical set (Shaders/fluid/, synced by
// scripts/gen5-fluid/tools/sync_shaders.sh), compiled with the exact host prepend
// contract: "#version 300 es\nprecision highp float;\n" [+ "#define
// FLUID_FMT_RGBA8\n" on format rung 3] + fluid_common.glsl, both stages.
//
// Provenance: written clean-room from the published math (Stam "Stable Fluids"
// 1999, Harris GPU Gems ch. 38, Fedkiw/Stam/Jensen vorticity confinement),
// mirroring the rig host (scripts/gen5-fluid/harness/fluid_gate.cpp).

import UIKit
import OpenGLES
import QuartzCore

final class FluidGLView: UIView {
    override class var layerClass: AnyClass { CAEAGLLayer.self }

    var onUnavailable: (() -> Void)?

    // MARK: - GL state

    private var context: EAGLContext?
    private var layerFramebuffer: GLuint = 0
    private var colorRenderbuffer: GLuint = 0
    private var drawableWidth: GLint = 0
    private var drawableHeight: GLint = 0
    private var displayLink: CADisplayLink?

    private struct Fbo {
        var tex: GLuint = 0
        var fbo: GLuint = 0
        var w: GLsizei = 0
        var h: GLsizei = 0
    }

    private struct DoubleFbo {
        var read = Fbo()
        var write = Fbo()
        mutating func swapBuffers() { Swift.swap(&read, &write) }
    }

    /// Texture-format rung (design §2.3), chosen by real FBO-completeness probes.
    private struct FmtSet {
        let name: String
        let velI: GLint
        let velF: GLenum
        let sclI: GLint
        let sclF: GLenum
        let dyeI: GLint
        let dyeF: GLenum
        let type: GLenum
        let packed: Bool
    }

    /// One pass program with cached uniform locations.
    private struct Prog {
        var id: GLuint = 0
        private var locs: [String: GLint] = [:]

        mutating func loc(_ name: String) -> GLint {
            if let l = locs[name] { return l }
            let l = ShaderGL.uniform(id, name)
            locs[name] = l
            return l
        }

        mutating func use() { glUseProgram(id) }
        mutating func f1(_ n: String, _ v: Float) { let l = loc(n); if l >= 0 { glUniform1f(l, v) } }
        mutating func f2(_ n: String, _ a: Float, _ b: Float) { let l = loc(n); if l >= 0 { glUniform2f(l, a, b) } }
        mutating func f3(_ n: String, _ a: Float, _ b: Float, _ c: Float) { let l = loc(n); if l >= 0 { glUniform3f(l, a, b, c) } }
        mutating func i1(_ n: String, _ v: GLint) { let l = loc(n); if l >= 0 { glUniform1i(l, v) } }
    }

    private var pSplat = Prog()
    private var pCurl = Prog()
    private var pVort = Prog()
    private var pDiv = Prog()
    private var pPress = Prog()
    private var pGrad = Prog()
    private var pAdvect = Prog()
    private var pBloomPre = Prog()
    private var pBlur = Prog()
    private var pDisplay = Prog()

    private var vel = DoubleFbo()
    private var dye = DoubleFbo()
    private var press = DoubleFbo()
    private var curlF = Fbo()
    private var divF = Fbo()
    private var bloomA = Fbo()
    private var bloomB = Fbo()
    private var quadVBO: GLuint = 0

    private var fmt: FmtSet?
    private var engineReady = false
    private var engineFailed = false
    private var buffersBuiltForWidth: GLint = 0
    private var buffersBuiltForHeight: GLint = 0
    private var lastHitchLog: CFTimeInterval = 0
    private var lastFrameCpu: Float = 0
    private var lastFrameAudio: Float = 0
    private var lastFrameSim: Float = 0
    private var lastFramePresent: Float = 0

    // MARK: - Sim state

    private let tier = FluidTier.spec(forModel: DeviceTier.currentModel)

    /// Which material this view renders. Every param the passes read comes
    /// from here and the display pass is swapped for the material's variant;
    /// all other passes stay canonical. Set BEFORE the GL context comes up
    /// (the initializer takes it), because the display program is compiled
    /// once during setUpContext.
    private let material: FluidMaterial

    /// True when only this material's display variant failed to build — the
    /// engine is healthy, so the host hides just this catalog row.
    private(set) var materialFailure = false
    private var conductor: FluidConductor?
    private var splats: [FluidSplat] = []
    private var prevBeat: Float = 0
    private var simTime: Double = 0
    private var lastTickTimestamp: CFTimeInterval = 0
    private var userFPSCap = 0 // 0 = tier rate

    private var ladder = FluidDegradeLadder()
    private var lastSimScale: Float = 1.0

    /// Cached comfort policy (pushed via applyComfort; identity when OFF).
    private var comfort = ComfortSettings.off

    /// Apply the comfort policy (identity when OFF) and push to the shared analyzer.
    func applyComfort(_ settings: ComfortSettings) {
        comfort = settings
        ShaderAudio.shared.setComfort(settings)
    }

    // FPS telemetry (same 5s cadence + RemoteLog category as ProjectMGLView).
    private var fpsWindowStart: CFTimeInterval = 0
    private var fpsFrameCount = 0
    private let fpsReportInterval: CFTimeInterval = 5
    private var perf = FrameStats(budgetMs: 1000.0 / 60.0)

    /// Debug-only latency calibration state machine (inactive in release).
    private let calibration = CalibrationState { CalibrationConfig.active }

    // MARK: - Lifecycle

    init(frame: CGRect = .zero, material: FluidMaterial = FluidMaterials.aurora) {
        self.material = material
        super.init(frame: frame)
        configureLayer()
        setUpContext()
        startDisplayLink()
    }

    required init?(coder: NSCoder) {
        self.material = FluidMaterials.aurora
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
        // ES3 REQUIRED: the multipass graph needs FBO ping-pong + (half-)float
        // render targets. No ES2 fallback — unavailable is reported instead.
        guard let ctx = EAGLContext(api: .openGLES3) else {
            NSLog("[FluidGLView] failed to create GLES3 context — engine unavailable")
            reportUnavailable("no ES3 context")
            return
        }
        context = ctx
    }

    private func startDisplayLink() {
        let link = CADisplayLink(target: self, selector: #selector(renderTick(_:)))
        link.isPaused = true
        // 0 = panel native (59.94 / 60 / 120). Pinning 60 on a 59.94 Hz
        // display produced a 10-frame skip every 8.16 s (Loki on 43–46).
        link.preferredFramesPerSecond = 0
        link.add(to: .main, forMode: .common)
        displayLink = link
    }

    func setPaused(_ paused: Bool) {
        guard displayLink?.isPaused != paused else { return }
        displayLink?.isPaused = paused
        fpsWindowStart = 0
        if paused {
            lastTickTimestamp = 0
            perf.reset()
        }
    }

    func setPreferredFramesPerSecond(_ fps: Int) {
        userFPSCap = max(0, fps)
        displayLink?.preferredFramesPerSecond = userFPSCap
        fpsWindowStart = 0
    }

    override func layoutSubviews() {
        super.layoutSubviews()
        guard bounds.width > 0, bounds.height > 0 else { return }
        let w = GLint((bounds.width * contentScaleFactor).rounded())
        let h = GLint((bounds.height * contentScaleFactor).rounded())
        if w == drawableWidth && h == drawableHeight && layerFramebuffer != 0 { return }
        ensureLayerFramebuffer()
    }

    // MARK: - Drawable

    private func ensureLayerFramebuffer() {
        guard let ctx = context, let eaglLayer = layer as? CAEAGLLayer else { return }
        EAGLContext.setCurrent(ctx)
        if layerFramebuffer == 0 {
            glGenFramebuffers(1, &layerFramebuffer)
            glGenRenderbuffers(1, &colorRenderbuffer)
        }
        glBindFramebuffer(GLenum(GL_FRAMEBUFFER), layerFramebuffer)
        glBindRenderbuffer(GLenum(GL_RENDERBUFFER), colorRenderbuffer)
        ctx.renderbufferStorage(Int(GL_RENDERBUFFER), from: eaglLayer)
        glFramebufferRenderbuffer(GLenum(GL_FRAMEBUFFER), GLenum(GL_COLOR_ATTACHMENT0),
                                  GLenum(GL_RENDERBUFFER), colorRenderbuffer)
        glGetRenderbufferParameteriv(GLenum(GL_RENDERBUFFER), GLenum(GL_RENDERBUFFER_WIDTH), &drawableWidth)
        glGetRenderbufferParameteriv(GLenum(GL_RENDERBUFFER), GLenum(GL_RENDERBUFFER_HEIGHT), &drawableHeight)
        let status = glCheckFramebufferStatus(GLenum(GL_FRAMEBUFFER))
        if status != GLenum(GL_FRAMEBUFFER_COMPLETE) {
            NSLog("[FluidGLView] incomplete layer framebuffer: 0x\(String(status, radix: 16))")
        }
    }

    // MARK: - Format ladder (design §2.3)

    private func makeFbo(_ f: inout Fbo, w: GLsizei, h: GLsizei,
                         ifmt: GLint, fmt: GLenum, type: GLenum, filter: GLint) -> Bool {
        f.w = w
        f.h = h
        glGenTextures(1, &f.tex)
        glBindTexture(GLenum(GL_TEXTURE_2D), f.tex)
        glTexParameteri(GLenum(GL_TEXTURE_2D), GLenum(GL_TEXTURE_MIN_FILTER), filter)
        glTexParameteri(GLenum(GL_TEXTURE_2D), GLenum(GL_TEXTURE_MAG_FILTER), filter)
        glTexParameteri(GLenum(GL_TEXTURE_2D), GLenum(GL_TEXTURE_WRAP_S), GLint(GL_CLAMP_TO_EDGE))
        glTexParameteri(GLenum(GL_TEXTURE_2D), GLenum(GL_TEXTURE_WRAP_T), GLint(GL_CLAMP_TO_EDGE))
        glTexImage2D(GLenum(GL_TEXTURE_2D), 0, ifmt, w, h, 0, fmt, type, nil)
        glGenFramebuffers(1, &f.fbo)
        glBindFramebuffer(GLenum(GL_FRAMEBUFFER), f.fbo)
        glFramebufferTexture2D(GLenum(GL_FRAMEBUFFER), GLenum(GL_COLOR_ATTACHMENT0),
                               GLenum(GL_TEXTURE_2D), f.tex, 0)
        let ok = glCheckFramebufferStatus(GLenum(GL_FRAMEBUFFER)) == GLenum(GL_FRAMEBUFFER_COMPLETE)
        if ok {
            glViewport(0, 0, w, h)
            glClearColor(0, 0, 0, 1)
            glClear(GLbitfield(GL_COLOR_BUFFER_BIT))
        }
        return ok
    }

    private func deleteFbo(_ f: inout Fbo) {
        if f.tex != 0 { glDeleteTextures(1, &f.tex) }
        if f.fbo != 0 { glDeleteFramebuffers(1, &f.fbo) }
        f.tex = 0
        f.fbo = 0
    }

    /// 4×4 FBO-completeness probe — never trust the extension string alone.
    private func probeRenderable(ifmt: GLint, fmt: GLenum, type: GLenum) -> Bool {
        var f = Fbo()
        while glGetError() != GLenum(GL_NO_ERROR) {}
        var ok = makeFbo(&f, w: 4, h: 4, ifmt: ifmt, fmt: fmt, type: type, filter: GLint(GL_NEAREST))
        if glGetError() != GLenum(GL_NO_ERROR) { ok = false }
        deleteFbo(&f)
        glBindFramebuffer(GLenum(GL_FRAMEBUFFER), 0)
        return ok
    }

    private func chooseFormat() -> FmtSet? {
        let rung1 = FmtSet(name: "f16", velI: GL_RG16F, velF: GLenum(GL_RG),
                           sclI: GL_R16F, sclF: GLenum(GL_RED),
                           dyeI: GL_RGBA16F, dyeF: GLenum(GL_RGBA),
                           type: GLenum(GL_HALF_FLOAT), packed: false)
        let rung2 = FmtSet(name: "half", velI: GL_RGBA16F, velF: GLenum(GL_RGBA),
                           sclI: GL_RGBA16F, sclF: GLenum(GL_RGBA),
                           dyeI: GL_RGBA16F, dyeF: GLenum(GL_RGBA),
                           type: GLenum(GL_HALF_FLOAT), packed: false)
        let rung3 = FmtSet(name: "rgba8", velI: GL_RGBA8, velF: GLenum(GL_RGBA),
                           sclI: GL_RGBA8, sclF: GLenum(GL_RGBA),
                           dyeI: GL_RGBA8, dyeF: GLenum(GL_RGBA),
                           type: GLenum(GL_UNSIGNED_BYTE), packed: true)
        if probeRenderable(ifmt: rung1.velI, fmt: rung1.velF, type: rung1.type),
           probeRenderable(ifmt: rung1.sclI, fmt: rung1.sclF, type: rung1.type),
           probeRenderable(ifmt: rung1.dyeI, fmt: rung1.dyeF, type: rung1.type) {
            return rung1
        }
        if probeRenderable(ifmt: rung2.dyeI, fmt: rung2.dyeF, type: rung2.type) {
            return rung2
        }
        if probeRenderable(ifmt: rung3.dyeI, fmt: rung3.dyeF, type: rung3.type) {
            return rung3
        }
        return nil
    }

    // MARK: - Engine bring-up

    private func loadShaderSource(_ filename: String) -> String? {
        CinematicCatalog.fragmentSource(filename: "fluid/\(filename)")
    }

    private func ensureEngine() -> Bool {
        if engineReady { return true }
        if engineFailed { return false }

        guard let fmt = fmt ?? chooseFormat() else {
            reportUnavailable("no renderable texture format rung")
            return false
        }
        self.fmt = fmt

        guard let common = loadShaderSource("fluid_common.glsl"),
              let vertSrc = loadShaderSource("fluid_quad.vert") else {
            reportUnavailable("missing Shaders/fluid sources")
            return false
        }
        // The exact host prepend contract — identical on Android and the rig.
        var prepend = "#version 300 es\nprecision highp float;\n"
        if fmt.packed { prepend += "#define FLUID_FMT_RGBA8\n" }
        prepend += common

        let vs = ShaderGL.compileShader(type: GLenum(GL_VERTEX_SHADER),
                                        source: prepend + vertSrc,
                                        label: "fluid_quad.vert", logPrefix: "FluidGLView")
        if vs == 0 {
            reportUnavailable("vertex compile failed")
            return false
        }

        func makeProg(_ file: String) -> Prog? {
            guard let src = loadShaderSource(file) else { return nil }
            let fs = ShaderGL.compileShader(type: GLenum(GL_FRAGMENT_SHADER),
                                            source: prepend + src,
                                            label: "fluid/\(file)", logPrefix: "FluidGLView")
            if fs == 0 { return nil }
            let prog = glCreateProgram()
            glAttachShader(prog, vs)
            glAttachShader(prog, fs)
            glLinkProgram(prog)
            glDeleteShader(fs)
            var status: GLint = 0
            glGetProgramiv(prog, GLenum(GL_LINK_STATUS), &status)
            if status == 0 {
                NSLog("[FluidGLView] link failed: \(file)")
                glDeleteProgram(prog)
                return nil
            }
            var p = Prog()
            p.id = prog
            return p
        }

        let files: [(String, ReferenceWritableKeyPath<FluidGLView, Prog>)] = [
            ("splat.frag", \.pSplat), ("curl.frag", \.pCurl),
            ("vorticity.frag", \.pVort), ("divergence.frag", \.pDiv),
            ("pressure.frag", \.pPress), ("gradient.frag", \.pGrad),
            ("advect.frag", \.pAdvect), ("bloom_prefilter.frag", \.pBloomPre),
            ("bloom_blur.frag", \.pBlur),
            // Only the display pass is ever material-specific.
            (material.displayShader, \.pDisplay)
        ]
        for (file, kp) in files {
            guard let prog = makeProg(file) else {
                glDeleteShader(vs)
                // A broken display VARIANT is a capability failure for this
                // material alone — flag it so only this catalog row hides,
                // rather than shipping the wrong picture under its name.
                if file == material.displayShader && file != "display.frag" {
                    materialFailure = true
                }
                reportUnavailable("compile/link failed: \(file)")
                return false
            }
            self[keyPath: kp] = prog
        }
        glDeleteShader(vs)

        // Fullscreen triangle-strip quad, attribute location 0 (layout-qualified).
        let quad: [Float] = [-1, -1, 1, -1, -1, 1, 1, 1]
        glGenBuffers(1, &quadVBO)
        glBindBuffer(GLenum(GL_ARRAY_BUFFER), quadVBO)
        quad.withUnsafeBytes { raw in
            glBufferData(GLenum(GL_ARRAY_BUFFER), raw.count, raw.baseAddress, GLenum(GL_STATIC_DRAW))
        }
        glVertexAttribPointer(0, 2, GLenum(GL_FLOAT), GLboolean(GL_FALSE), 0, nil)
        glEnableVertexAttribArray(0)
        glDisable(GLenum(GL_BLEND))
        glDisable(GLenum(GL_DEPTH_TEST))

        guard rebuildSimBuffers() else {
            reportUnavailable("FBO allocation failed")
            return false
        }

        conductor = FluidConductor(
            seed: UInt32(truncatingIfNeeded: Int(CACurrentMediaTime() * 1000.0)),
            walkers: tier.walkers,
            arms: tier.walkers <= 2 ? material.pulse_arms_low : material.pulse_arms,
            low: tier.walkers <= 2,
            aspect: Float(drawableWidth) / Float(max(1, drawableHeight)),
            fps: tier.fps,
            mat: material
        )

        engineReady = true
        let line = "fluid engine up tier=\(tier.name) material=\(material.id) rung=\(fmt.name) " +
            "drawable=\(drawableWidth)x\(drawableHeight) sim=\(vel.read.w)x\(vel.read.h) " +
            "dye=\(dye.read.w)x\(dye.read.h) jacobi=\(tier.jacobi)"
        NSLog("[FluidGLView] \(line)")
        RemoteLog.shared.log(line, level: "info", category: "visuals")
        return true
    }

    /// (Re)allocate every grid FBO for the current drawable size + degrade scale.
    private func rebuildSimBuffers() -> Bool {
        guard let fmt else { return false }
        deleteFbo(&vel.read); deleteFbo(&vel.write)
        deleteFbo(&dye.read); deleteFbo(&dye.write)
        deleteFbo(&press.read); deleteFbo(&press.write)
        deleteFbo(&curlF); deleteFbo(&divF)
        deleteFbo(&bloomA); deleteFbo(&bloomB)

        let dw = Int(drawableWidth), dh = Int(drawableHeight)
        let simShort = max(16, Int(Float(tier.sim) * ladder.simScale()))
        let (simW, simH) = FluidTier.gridSize(short: simShort, drawableWidth: dw, drawableHeight: dh)
        var (dyeW, dyeH) = FluidTier.gridSize(short: tier.dye, drawableWidth: dw, drawableHeight: dh)
        if dyeW > dw || dyeH > dh { dyeW = dw; dyeH = dh } // dye ≥ drawable is wasted
        let (bloomW, bloomH) = FluidTier.gridSize(short: tier.bloom, drawableWidth: dw, drawableHeight: dh)

        var ok = true
        let lin = GLint(GL_LINEAR), nea = GLint(GL_NEAREST)
        ok = ok && makeFbo(&vel.read, w: GLsizei(simW), h: GLsizei(simH), ifmt: fmt.velI, fmt: fmt.velF, type: fmt.type, filter: lin)
        ok = ok && makeFbo(&vel.write, w: GLsizei(simW), h: GLsizei(simH), ifmt: fmt.velI, fmt: fmt.velF, type: fmt.type, filter: lin)
        ok = ok && makeFbo(&dye.read, w: GLsizei(dyeW), h: GLsizei(dyeH), ifmt: fmt.dyeI, fmt: fmt.dyeF, type: fmt.type, filter: lin)
        ok = ok && makeFbo(&dye.write, w: GLsizei(dyeW), h: GLsizei(dyeH), ifmt: fmt.dyeI, fmt: fmt.dyeF, type: fmt.type, filter: lin)
        ok = ok && makeFbo(&press.read, w: GLsizei(simW), h: GLsizei(simH), ifmt: fmt.sclI, fmt: fmt.sclF, type: fmt.type, filter: nea)
        ok = ok && makeFbo(&press.write, w: GLsizei(simW), h: GLsizei(simH), ifmt: fmt.sclI, fmt: fmt.sclF, type: fmt.type, filter: nea)
        ok = ok && makeFbo(&curlF, w: GLsizei(simW), h: GLsizei(simH), ifmt: fmt.sclI, fmt: fmt.sclF, type: fmt.type, filter: nea)
        ok = ok && makeFbo(&divF, w: GLsizei(simW), h: GLsizei(simH), ifmt: fmt.sclI, fmt: fmt.sclF, type: fmt.type, filter: nea)
        ok = ok && makeFbo(&bloomA, w: GLsizei(bloomW), h: GLsizei(bloomH), ifmt: fmt.dyeI, fmt: fmt.dyeF, type: fmt.type, filter: lin)
        ok = ok && makeFbo(&bloomB, w: GLsizei(bloomW), h: GLsizei(bloomH), ifmt: fmt.dyeI, fmt: fmt.dyeF, type: fmt.type, filter: lin)
        guard ok else { return false }

        // Rung 3: "zero" velocity/pressure is the encoded 0.5 midpoint gray.
        if fmt.packed {
            glClearColor(0.5, 0.5, 0.5, 1.0)
            for f in [vel.read, vel.write, press.read, press.write, curlF, divF] {
                glBindFramebuffer(GLenum(GL_FRAMEBUFFER), f.fbo)
                glViewport(0, 0, f.w, f.h)
                glClear(GLbitfield(GL_COLOR_BUFFER_BIT))
            }
            glClearColor(0, 0, 0, 1)
        }

        buffersBuiltForWidth = drawableWidth
        buffersBuiltForHeight = drawableHeight
        return true
    }

    private func reportUnavailable(_ reason: String) {
        guard !engineFailed else { return }
        engineFailed = true
        displayLink?.isPaused = true
        NSLog("[FluidGLView] engine unavailable: \(reason)")
        RemoteLog.shared.log("fluid engine UNAVAILABLE — \(reason)", level: "error", category: "visuals")
        DispatchQueue.main.async { [weak self] in self?.onUnavailable?() }
    }

    // MARK: - Render loop

    private func bindTarget(_ f: Fbo?) {
        if let f {
            glBindFramebuffer(GLenum(GL_FRAMEBUFFER), f.fbo)
            glViewport(0, 0, f.w, f.h)
        } else {
            glBindFramebuffer(GLenum(GL_FRAMEBUFFER), layerFramebuffer)
            glViewport(0, 0, drawableWidth, drawableHeight)
        }
    }

    private func bindTex(_ unit: GLint, _ tex: GLuint) {
        glActiveTexture(GLenum(GL_TEXTURE0 + unit))
        glBindTexture(GLenum(GL_TEXTURE_2D), tex)
    }

    private func drawQuad() {
        glDrawArrays(GLenum(GL_TRIANGLE_STRIP), 0, 4)
    }

    @objc private func renderTick(_ link: CADisplayLink) {
        guard let ctx = context, !engineFailed else { return }
        EAGLContext.setCurrent(ctx)

        if drawableWidth == 0 || drawableHeight == 0 {
            ensureLayerFramebuffer()
            guard drawableWidth > 0, drawableHeight > 0 else { return }
        }
        guard ensureEngine() else { return }
        if drawableWidth != buffersBuiltForWidth || drawableHeight != buffersBuiltForHeight {
            guard rebuildSimBuffers() else {
                reportUnavailable("FBO rebuild failed")
                return
            }
        }

        // dt discipline (design §2.2): wall clock clamped to ≤1/30, sim stepped
        // at ≥1/120. Settings axis: animation speed scales the sim step.
        var wallDt: Float = 1.0 / Float(max(1, tier.fps))
        if lastTickTimestamp > 0 {
            wallDt = Float(link.timestamp - lastTickTimestamp)
        }
        lastTickTimestamp = link.timestamp
        if wallDt > 0.045 {
            hitchLog(wallDt)
        }
        let cpu0 = CACurrentMediaTime()
        let speedSetting = Float(ServerConfig.fluidAnimationSpeed) * comfort.fluidSpeedScale
        let intensitySetting = Float(ServerConfig.fluidIntensity) * comfort.fluidIntensityScale
        let dt = max(min(wallDt, 1.0 / 30.0), 1.0 / 120.0) * speedSetting
        simTime += Double(dt)

        // ---- audio → conditioned features → conductor --------------------
        ShaderAudio.shared.tick()
        let cpuAudio = CACurrentMediaTime()
        let au = ShaderAudio.shared.snapshot().fluid
        // Use the unscaled internal beat so comfort amplitude capping (0.6)
        // does not erase the rising-edge pulse.
        let beatEdge = au.rawBeat > 0.99 && prevBeat <= 0.99
        prevBeat = au.rawBeat
        let feat = FluidConditioner.condition(au, beatEdge: beatEdge)
        guard let conductor else { return }
        let drives = conductor.frame(feat, dt: dt, simTime: simTime, into: &splats)

        guard let fmt else { return }
        let drawAspect = Float(drawableWidth) / Float(drawableHeight)
        let simW = Float(vel.read.w), simH = Float(vel.read.h)
        let dyeW = Float(dye.read.w), dyeH = Float(dye.read.h)
        let bloomW = Float(bloomA.w), bloomH = Float(bloomA.h)
        glBindBuffer(GLenum(GL_ARRAY_BUFFER), quadVBO)
        glVertexAttribPointer(0, 2, GLenum(GL_FLOAT), GLboolean(GL_FALSE), 0, nil)
        glEnableVertexAttribArray(0)

        // ================= pass graph (design §2.2) =======================
        // 1. splats (velocity + dye per command)
        for c in splats {
            var radius = material.splat_radius * c.radiusScale
            if drawAspect > 1.0 { radius *= drawAspect }
            pSplat.use()
            pSplat.f2("u_texel", 1.0 / simW, 1.0 / simH)
            bindTex(0, vel.read.tex)
            pSplat.i1("u_base", 0)
            pSplat.f2("u_center", c.x, c.y)
            pSplat.f3("u_value", c.dx, c.dy, 0.0)
            pSplat.f1("u_radius", radius)
            pSplat.f1("u_aspect", simW / simH)
            pSplat.f1("u_dye_max", material.dye_max)
            // Material hook: 0 = per-channel min (Aurora, piled dye drifts to
            // white); 1 = hue-preserving rescale (marble, paint saturates to a
            // flat opaque color). Must be set or marble blows out to white.
            pSplat.f1("u_dye_clamp_hue", material.dye_clamp_hue)
            pSplat.f1("u_is_velocity", 1.0)
            bindTarget(vel.write)
            drawQuad()
            vel.swapBuffers()

            pSplat.f2("u_texel", 1.0 / dyeW, 1.0 / dyeH)
            bindTex(0, dye.read.tex)
            pSplat.f3("u_value", c.r * intensitySetting, c.g * intensitySetting, c.b * intensitySetting)
            pSplat.f1("u_aspect", dyeW / dyeH)
            pSplat.f1("u_is_velocity", 0.0)
            bindTarget(dye.write)
            drawQuad()
            dye.swapBuffers()
        }

        let simTexX = 1.0 / simW, simTexY = 1.0 / simH
        // 2. curl
        pCurl.use()
        pCurl.f2("u_texel", simTexX, simTexY)
        bindTex(0, vel.read.tex)
        pCurl.i1("u_velocity", 0)
        bindTarget(curlF)
        drawQuad()
        // 3. vorticity confinement
        pVort.use()
        pVort.f2("u_texel", simTexX, simTexY)
        bindTex(0, vel.read.tex)
        bindTex(1, curlF.tex)
        pVort.i1("u_velocity", 0)
        pVort.i1("u_curl", 1)
        // Buoyancy hook: dye luminance drives a vertical body force.
        // drives.buoy is 0 for every material that does not enable it, which
        // reduces the pass to confinement-only (Aurora).
        bindTex(2, dye.read.tex)
        pVort.i1("u_dye", 2)
        pVort.f1("u_buoyancy", drives.buoy)
        pVort.f1("u_curl_strength", drives.curl)
        pVort.f1("u_dt", dt)
        pVort.f1("u_vel_clamp", material.vel_clamp)
        bindTarget(vel.write)
        drawQuad()
        vel.swapBuffers()
        // 4. divergence
        pDiv.use()
        pDiv.f2("u_texel", simTexX, simTexY)
        bindTex(0, vel.read.tex)
        pDiv.i1("u_velocity", 0)
        bindTarget(divF)
        drawQuad()
        // 5+6. pressure decay clear (folded into iteration 0) + Jacobi ×N
        pPress.use()
        pPress.f2("u_texel", simTexX, simTexY)
        bindTex(0, divF.tex)
        pPress.i1("u_divergence", 0)
        let jacobi = ladder.jacobi(for: tier)
        for it in 0..<jacobi {
            pPress.f1("u_prev_scale", it == 0 ? material.pressure_decay : 1.0)
            bindTex(1, press.read.tex)
            pPress.i1("u_pressure", 1)
            bindTarget(press.write)
            drawQuad()
            press.swapBuffers()
        }
        // 7. gradient subtract
        pGrad.use()
        pGrad.f2("u_texel", simTexX, simTexY)
        bindTex(0, press.read.tex)
        bindTex(1, vel.read.tex)
        pGrad.i1("u_pressure", 0)
        pGrad.i1("u_velocity", 1)
        bindTarget(vel.write)
        drawQuad()
        vel.swapBuffers()
        // 8. advect velocity (self)
        pAdvect.use()
        pAdvect.f2("u_texel", simTexX, simTexY)
        pAdvect.f2("u_vel_texel", simTexX, simTexY)
        bindTex(0, vel.read.tex)
        pAdvect.i1("u_velocity", 0)
        pAdvect.i1("u_source", 0)
        pAdvect.f1("u_dt", dt)
        pAdvect.f1("u_dissipation", drives.velDiss)
        pAdvect.f1("u_is_velocity", 1.0)
        bindTarget(vel.write)
        drawQuad()
        vel.swapBuffers()
        // 9. advect dye
        pAdvect.f2("u_texel", 1.0 / dyeW, 1.0 / dyeH)
        bindTex(0, vel.read.tex)
        bindTex(1, dye.read.tex)
        pAdvect.i1("u_velocity", 0)
        pAdvect.i1("u_source", 1)
        pAdvect.f1("u_dissipation", drives.dyeDiss)
        pAdvect.f1("u_is_velocity", 0.0)
        bindTarget(dye.write)
        drawQuad()
        dye.swapBuffers()
        // 10. bloom prefilter (soft knee)
        pBloomPre.use()
        pBloomPre.f2("u_texel", 1.0 / bloomW, 1.0 / bloomH)
        bindTex(0, dye.read.tex)
        pBloomPre.i1("u_source", 0)
        pBloomPre.f1("u_threshold", fmt.packed ? material.bloom_threshold_rgba8 : material.bloom_threshold)
        pBloomPre.f1("u_knee", material.bloom_knee)
        bindTarget(bloomA)
        drawQuad()
        // 11. separable 9-tap blur, spread ladder
        pBlur.use()
        pBlur.f2("u_texel", 1.0 / bloomW, 1.0 / bloomH)
        for spread in ladder.blurLadder(for: tier) {
            let s = Float(spread)
            bindTex(0, bloomA.tex)
            pBlur.i1("u_source", 0)
            pBlur.f2("u_dir", s / bloomW, 0.0)
            bindTarget(bloomB)
            drawQuad()
            bindTex(0, bloomB.tex)
            pBlur.f2("u_dir", 0.0, s / bloomH)
            bindTarget(bloomA)
            drawQuad()
        }
        // 12. display → drawable
        pDisplay.use()
        pDisplay.f2("u_texel", 1.0 / dyeW, 1.0 / dyeH)
        bindTex(0, dye.read.tex)
        bindTex(1, bloomA.tex)
        pDisplay.i1("u_dye", 0)
        pDisplay.i1("u_bloom", 1)
        pDisplay.f1("u_bloom_intensity", material.bloom_intensity * intensitySetting)
        pDisplay.f1("u_base_glow", material.base_glow)
        pDisplay.f1("u_vignette", material.vignette)
        pDisplay.f1("u_exposure", material.exposure)
        pDisplay.f1("u_dither", material.dither)
        pDisplay.f1("u_time", Float(simTime))
        pDisplay.f3("u_glow_a", material.glow_a[0], material.glow_a[1], material.glow_a[2])
        pDisplay.f3("u_glow_b", material.glow_b[0], material.glow_b[1], material.glow_b[2])
        bindTarget(nil)
        drawQuad()
        let cpuSim = CACurrentMediaTime()

        // Debug-only latency calibration overlay, drawn into the layer FBO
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
        let cpu1 = CACurrentMediaTime()
        lastFrameAudio = Float(cpuAudio - cpu0)
        lastFrameSim = Float(cpuSim - cpuAudio)
        lastFramePresent = Float(cpu1 - cpuSim)
        lastFrameCpu = Float(cpu1 - cpu0)

        // ---- adaptive degrade ladder (design §2.4) -----------------------
        let effectiveTarget = 1.0 / Float(userFPSCap == 0 ? tier.fps : min(userFPSCap, tier.fps))
        perf.budgetMs = Double(effectiveTarget) * 1000.0
        if let newLevel = ladder.update(frameTime: wallDt, target: effectiveTarget) {
            let line = "fluid degrade level=\(newLevel) jacobi=\(ladder.jacobi(for: tier)) " +
                "blur=\(ladder.blurLadder(for: tier)) simScale=\(ladder.simScale())"
            NSLog("[FluidGLView] \(line)")
            RemoteLog.shared.log(line, level: "info", category: "visuals")
            if ladder.simScale() != lastSimScale {
                // Entering/leaving the sim-rescale step rebuilds the sim FBOs.
                lastSimScale = ladder.simScale()
                _ = rebuildSimBuffers()
            }
        }

        // ---- FPS telemetry (5 s cadence, ProjectM parity) ----------------
        fpsFrameCount += 1
        if fpsWindowStart == 0 {
            fpsWindowStart = link.timestamp
            fpsFrameCount = 0
        } else {
            let elapsed = link.timestamp - fpsWindowStart
            if elapsed >= fpsReportInterval {
                let fps = Double(fpsFrameCount) / elapsed
                let line = String(format: "fluid fps=%.1f drawable=%dx%d tier=%@ rung=%@ degrade=%d",
                                  fps, drawableWidth, drawableHeight, tier.name,
                                  fmt.name, ladder.level)
                NSLog("[FluidGLView] \(line)")
                RemoteLog.shared.log(line, level: "info", category: "visuals")
                fpsWindowStart = link.timestamp
                fpsFrameCount = 0
            }
        }

        // ---- 5 s frame-time histogram (docs/BLACK-SCREEN-TRIAGE-2026-12-28.md §5) ----
        // link.timestamp deltas = wallDt before the 1/30..1/120 clamp used for sim.
        // Fluid's built-in bloom passes are always on → post=1.
        if let snap = perf.onFrame(nowMs: link.timestamp * 1000.0) {
            let line = snap.line(
                engine: "fluid",
                scene: material.id,
                drawable: "\(drawableWidth)x\(drawableHeight)",
                post: true
            )
            NSLog("[FluidGLView] \(line)")
            RemoteLog.shared.log(line, level: "info", category: "visuals")
        }
    }

    private func hitchLog(_ wallDt: Float) {
        let now = CACurrentMediaTime()
        guard now - lastHitchLog >= 1 else { return }
        lastHitchLog = now
        let ms = Int((wallDt * 1000).rounded())
        let cpu = Int((lastFrameCpu * 1000).rounded())
        let audio = Int((lastFrameAudio * 1000).rounded())
        let sim = Int((lastFrameSim * 1000).rounded())
        let present = Int((lastFramePresent * 1000).rounded())
        let line = "fluid hitch dt=\(ms)ms prevCpu=\(cpu) audio=\(audio) sim=\(sim) present=\(present)"
        NSLog("[FluidGLView] \(line)")
        RemoteLog.shared.log(line, level: "warn", category: "visuals")
    }

    // MARK: - Teardown

    func teardown() {
        displayLink?.invalidate()
        displayLink = nil
        if let ctx = context { EAGLContext.setCurrent(ctx) }
        for kp: ReferenceWritableKeyPath<FluidGLView, Prog> in
            [\.pSplat, \.pCurl, \.pVort, \.pDiv, \.pPress, \.pGrad,
             \.pAdvect, \.pBloomPre, \.pBlur, \.pDisplay] {
            if self[keyPath: kp].id != 0 {
                glDeleteProgram(self[keyPath: kp].id)
                self[keyPath: kp].id = 0
            }
        }
        deleteFbo(&vel.read); deleteFbo(&vel.write)
        deleteFbo(&dye.read); deleteFbo(&dye.write)
        deleteFbo(&press.read); deleteFbo(&press.write)
        deleteFbo(&curlF); deleteFbo(&divF)
        deleteFbo(&bloomA); deleteFbo(&bloomB)
        if quadVBO != 0 { glDeleteBuffers(1, &quadVBO); quadVBO = 0 }
        if layerFramebuffer != 0 { glDeleteFramebuffers(1, &layerFramebuffer); layerFramebuffer = 0 }
        if colorRenderbuffer != 0 { glDeleteRenderbuffers(1, &colorRenderbuffer); colorRenderbuffer = 0 }
        engineReady = false
        context = nil
        EAGLContext.setCurrent(nil)
    }
}
