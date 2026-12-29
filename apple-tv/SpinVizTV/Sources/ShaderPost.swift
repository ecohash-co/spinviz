// ABOUTME: Cinematic v2 post graph — texture FBOs, bright / dual-Kawase / composite.
// ABOUTME: Shared GLES compile helpers + fullscreen quad; v1 fallback if compile/FBO fails.

import Foundation
import OpenGLES

enum ShaderGL {
    static func compileShader(type: GLenum, source: String, label: String, logPrefix: String = "ShaderGLView") -> GLuint {
        let shader = glCreateShader(type)
        source.withCString { cstr in
            var ptr: UnsafePointer<GLchar>? = UnsafePointer(cstr)
            var len = GLint(source.utf8.count)
            glShaderSource(shader, 1, &ptr, &len)
        }
        glCompileShader(shader)
        var status: GLint = 0
        glGetShaderiv(shader, GLenum(GL_COMPILE_STATUS), &status)
        if status == 0 {
            let log = shaderInfoLog(shader)
            NSLog("[\(logPrefix)] compile failed (\(label)): \(log)")
            RemoteLog.shared.log("shader compile FAILED \(label) — \(log)", level: "error", category: "visuals")
            glDeleteShader(shader)
            return 0
        }
        return shader
    }

    /// Links vs+fs. When `deleteShaders` is true the shaders are flagged for delete after attach.
    static func linkProgram(vertex vs: GLuint, fragment fs: GLuint, label: String, deleteShaders: Bool, logPrefix: String = "ShaderGLView") -> GLuint {
        let program = glCreateProgram()
        glAttachShader(program, vs)
        glAttachShader(program, fs)
        glLinkProgram(program)
        if deleteShaders {
            glDeleteShader(vs)
            glDeleteShader(fs)
        }
        var status: GLint = 0
        glGetProgramiv(program, GLenum(GL_LINK_STATUS), &status)
        if status == 0 {
            let log = programInfoLog(program)
            NSLog("[\(logPrefix)] link failed (\(label)): \(log)")
            RemoteLog.shared.log("shader link FAILED \(label) — \(log)", level: "error", category: "visuals")
            glDeleteProgram(program)
            return 0
        }
        return program
    }

    static func uniform(_ program: GLuint, _ name: String) -> GLint {
        name.withCString { glGetUniformLocation(program, $0) }
    }

    static func attrib(_ program: GLuint, _ name: String) -> GLint {
        name.withCString { glGetAttribLocation(program, $0) }
    }

    static func shaderInfoLog(_ shader: GLuint) -> String {
        var length: GLint = 0
        glGetShaderiv(shader, GLenum(GL_INFO_LOG_LENGTH), &length)
        guard length > 1 else { return "" }
        var chars = [GLchar](repeating: 0, count: Int(length))
        glGetShaderInfoLog(shader, length, nil, &chars)
        return String(cString: chars)
    }

    static func programInfoLog(_ prog: GLuint) -> String {
        var length: GLint = 0
        glGetProgramiv(prog, GLenum(GL_INFO_LOG_LENGTH), &length)
        guard length > 1 else { return "" }
        var chars = [GLchar](repeating: 0, count: Int(length))
        glGetProgramInfoLog(prog, length, nil, &chars)
        return String(cString: chars)
    }
}

enum ShaderQuad {
    static let positions: [GLfloat] = [-1, -1, 1, -1, -1, 1, 1, 1]
    static let uvs: [GLfloat] = [0, 0, 1, 0, 0, 1, 1, 1]

    static func draw(aPosition: GLint, aUv: GLint) {
        positions.withUnsafeBufferPointer { pos in
            uvs.withUnsafeBufferPointer { uv in
                if aPosition >= 0 {
                    glEnableVertexAttribArray(GLuint(aPosition))
                    glVertexAttribPointer(GLuint(aPosition), 2, GLenum(GL_FLOAT), GLboolean(GL_FALSE), 0, pos.baseAddress)
                }
                if aUv >= 0 {
                    glEnableVertexAttribArray(GLuint(aUv))
                    glVertexAttribPointer(GLuint(aUv), 2, GLenum(GL_FLOAT), GLboolean(GL_FALSE), 0, uv.baseAddress)
                }
                glDrawArrays(GLenum(GL_TRIANGLE_STRIP), 0, 4)
                if aPosition >= 0 { glDisableVertexAttribArray(GLuint(aPosition)) }
                if aUv >= 0 { glDisableVertexAttribArray(GLuint(aUv)) }
            }
        }
    }
}

/// RGBA8 texture + FBO. LINEAR / CLAMP_TO_EDGE, no mipmaps (NPOT-safe ES2).
struct GLTextureTarget {
    var fbo: GLuint = 0
    var tex: GLuint = 0
    var width: GLsizei = 0
    var height: GLsizei = 0

    var isValid: Bool { fbo != 0 && tex != 0 }

    static func make(width: GLsizei, height: GLsizei, label: String) -> GLTextureTarget? {
        var t = GLTextureTarget()
        t.width = width
        t.height = height
        while glGetError() != GLenum(GL_NO_ERROR) {}

        glGenTextures(1, &t.tex)
        glBindTexture(GLenum(GL_TEXTURE_2D), t.tex)
        glTexParameteri(GLenum(GL_TEXTURE_2D), GLenum(GL_TEXTURE_MIN_FILTER), GLint(GL_LINEAR))
        glTexParameteri(GLenum(GL_TEXTURE_2D), GLenum(GL_TEXTURE_MAG_FILTER), GLint(GL_LINEAR))
        glTexParameteri(GLenum(GL_TEXTURE_2D), GLenum(GL_TEXTURE_WRAP_S), GLint(GL_CLAMP_TO_EDGE))
        glTexParameteri(GLenum(GL_TEXTURE_2D), GLenum(GL_TEXTURE_WRAP_T), GLint(GL_CLAMP_TO_EDGE))
        glTexImage2D(
            GLenum(GL_TEXTURE_2D), 0, GLint(GL_RGBA),
            width, height, 0,
            GLenum(GL_RGBA), GLenum(GL_UNSIGNED_BYTE), nil
        )
        let texErr = glGetError()
        if texErr != GLenum(GL_NO_ERROR) {
            NSLog("[ShaderPost] glTexImage2D \(label) \(width)x\(height) failed: 0x\(String(texErr, radix: 16))")
            t.destroy()
            return nil
        }

        glGenFramebuffers(1, &t.fbo)
        glBindFramebuffer(GLenum(GL_FRAMEBUFFER), t.fbo)
        glFramebufferTexture2D(
            GLenum(GL_FRAMEBUFFER), GLenum(GL_COLOR_ATTACHMENT0),
            GLenum(GL_TEXTURE_2D), t.tex, 0
        )
        let status = glCheckFramebufferStatus(GLenum(GL_FRAMEBUFFER))
        if status != GLenum(GL_FRAMEBUFFER_COMPLETE) {
            NSLog("[ShaderPost] incomplete FBO \(label) \(width)x\(height): 0x\(String(status, radix: 16))")
            t.destroy()
            return nil
        }
        return t
    }

    mutating func destroy() {
        if fbo != 0 { glDeleteFramebuffers(1, &fbo); fbo = 0 }
        if tex != 0 { glDeleteTextures(1, &tex); tex = 0 }
        width = 0
        height = 0
    }
}

/// Bright / blur / composite programs. Unused uniform slots stay -1.
private struct PostProgram {
    var id: GLuint = 0
    var aPosition: GLint = -1
    var aUv: GLint = -1
    var uTex: GLint = -1
    var uThreshold: GLint = -1
    var uTexel: GLint = -1
    var uSpread: GLint = -1
    var uScene: GLint = -1
    var uBloom: GLint = -1
    var uPrev: GLint = -1
    var uBloomAmount: GLint = -1
    var uFeedback: GLint = -1
    var uResolution: GLint = -1
    var uTime: GLint = -1

    var isValid: Bool { id != 0 }

    mutating func cache() {
        aPosition = ShaderGL.attrib(id, "a_position")
        aUv = ShaderGL.attrib(id, "a_uv")
        uTex = ShaderGL.uniform(id, "u_tex")
        uThreshold = ShaderGL.uniform(id, "u_threshold")
        uTexel = ShaderGL.uniform(id, "u_texel")
        uSpread = ShaderGL.uniform(id, "u_spread")
        uScene = ShaderGL.uniform(id, "u_scene")
        uBloom = ShaderGL.uniform(id, "u_bloom")
        uPrev = ShaderGL.uniform(id, "u_prev")
        uBloomAmount = ShaderGL.uniform(id, "u_bloomAmount")
        uFeedback = ShaderGL.uniform(id, "u_feedback")
        uResolution = ShaderGL.uniform(id, "u_resolution")
        uTime = ShaderGL.uniform(id, "u_time")
    }

    mutating func destroy() {
        if id != 0 { glDeleteProgram(id); id = 0 }
        aPosition = -1
        aUv = -1
        uTex = -1
        uThreshold = -1
        uTexel = -1
        uSpread = -1
        uScene = -1
        uBloom = -1
        uPrev = -1
        uBloomAmount = -1
        uFeedback = -1
        uResolution = -1
        uTime = -1
    }
}

/// Offscreen bloom + feedback. If compile or FBO alloc fails, `prepare` returns false
/// and the caller draws the scene straight to the CAEAGLLayer (v1, never a black screen).
final class ShaderPost {
    private var texScene = GLTextureTarget()
    private var texBright = GLTextureTarget()
    private var texDown0 = GLTextureTarget()
    private var texDown1 = GLTextureTarget()
    private var texPrev = [GLTextureTarget(), GLTextureTarget()]
    /// Index of the prev texture sampled this frame; write goes to `1 - prevRead`.
    private var prevRead = 0

    private var bright = PostProgram()
    private var blur = PostProgram()
    private var composite = PostProgram()
    private var copy = PostProgram()

    private var allocW: GLint = 0
    private var allocH: GLint = 0
    private var failedW: GLint = 0
    private var failedH: GLint = 0
    private var compileFailed = false
    private var didCompile = false
    private var loggedReady = false

    private let brightThreshold: Float = 0.55
    private let downSpread: Float = 1.0
    private let upSpread: Float = 0.5

    /// Identity blit used to present the composite prev texture to the CAEAGLLayer.
    private static let copyFragment = """
    precision highp float;
    varying vec2 v_uv;
    uniform sampler2D u_tex;
    void main() {
        gl_FragColor = texture2D(u_tex, v_uv);
    }
    """

    func prepare(vertexSource: String, width: GLint, height: GLint) -> Bool {
        guard width > 0, height > 0, !vertexSource.isEmpty else { return false }
        guard compilePrograms(vertex: vertexSource) else { return false }
        return ensureTargets(width: width, height: height)
    }

    func bindSceneTarget() {
        glBindFramebuffer(GLenum(GL_FRAMEBUFFER), texScene.fbo)
        glViewport(0, 0, texScene.width, texScene.height)
    }

    /// Bright → dual-Kawase down×2 up×2 → composite into write-prev → blit to the layer.
    func bloomAndComposite(
        layerFBO: GLuint,
        width: GLint,
        height: GLint,
        bloomAmount: Float,
        feedback: Float,
        time: Float
    ) {
        // Bright-pass at half res, sampling full-res scene.
        bind(texBright)
        glUseProgram(bright.id)
        bindTexture(texScene.tex, unit: 0)
        if bright.uTex >= 0 { glUniform1i(bright.uTex, 0) }
        if bright.uThreshold >= 0 { glUniform1f(bright.uThreshold, brightThreshold) }
        ShaderQuad.draw(aPosition: bright.aPosition, aUv: bright.aUv)

        // Down ×2 (spread 1.0), up ×2 (spread 0.5). `u_texel` is 1 / source size.
        drawBlur(source: texBright, dest: texDown0, spread: downSpread)
        drawBlur(source: texDown0, dest: texDown1, spread: downSpread)
        drawBlur(source: texDown1, dest: texDown0, spread: upSpread)
        drawBlur(source: texDown0, dest: texBright, spread: upSpread)

        let prevTex = texPrev[prevRead].tex
        let write = 1 - prevRead

        // Composite into the write-prev FBO (becomes next frame's u_prev).
        bind(texPrev[write])
        drawComposite(
            bloomAmount: bloomAmount,
            feedback: feedback,
            time: time,
            width: width,
            height: height,
            prevTex: prevTex
        )

        // Present to the CAEAGLLayer. Copy is identity; if it failed to compile,
        // re-run composite into the layer FBO (same uniforms / same prev).
        glBindFramebuffer(GLenum(GL_FRAMEBUFFER), layerFBO)
        glViewport(0, 0, width, height)
        if copy.isValid {
            glUseProgram(copy.id)
            bindTexture(texPrev[write].tex, unit: 0)
            if copy.uTex >= 0 { glUniform1i(copy.uTex, 0) }
            ShaderQuad.draw(aPosition: copy.aPosition, aUv: copy.aUv)
        } else {
            drawComposite(
                bloomAmount: bloomAmount,
                feedback: feedback,
                time: time,
                width: width,
                height: height,
                prevTex: prevTex
            )
        }
        unbindTextures(3)
        prevRead = write
    }

    /// Black prev so a new scene does not inherit the last world's trails.
    @discardableResult
    func clearPrev() -> Bool {
        guard texPrev[0].isValid, texPrev[1].isValid else { return false }
        glClearColor(0, 0, 0, 1)
        for i in 0..<2 {
            bind(texPrev[i])
            glClear(GLbitfield(GL_COLOR_BUFFER_BIT))
        }
        prevRead = 0
        return true
    }

    func teardown() {
        destroyTargets()
        bright.destroy()
        blur.destroy()
        composite.destroy()
        copy.destroy()
        compileFailed = false
        didCompile = false
        loggedReady = false
        failedW = 0
        failedH = 0
        prevRead = 0
    }

    // MARK: - Programs

    private func compilePrograms(vertex: String) -> Bool {
        if didCompile { return bright.isValid && blur.isValid && composite.isValid }
        if compileFailed { return false }

        guard let brightSrc = CinematicCatalog.fragmentSource(filename: "post_bright.glsl"), !brightSrc.isEmpty,
              let blurSrc = CinematicCatalog.fragmentSource(filename: "post_blur.glsl"), !blurSrc.isEmpty,
              let compSrc = CinematicCatalog.fragmentSource(filename: "post_composite.glsl"), !compSrc.isEmpty
        else {
            NSLog("[ShaderPost] missing post_bright/blur/composite.glsl — v1 path")
            compileFailed = true
            return false
        }

        let vs = ShaderGL.compileShader(type: GLenum(GL_VERTEX_SHADER), source: vertex, label: "vertex", logPrefix: "ShaderPost")
        if vs == 0 {
            compileFailed = true
            return false
        }

        func makeFrag(_ source: String, label: String) -> GLuint {
            ShaderGL.compileShader(type: GLenum(GL_FRAGMENT_SHADER), source: source, label: label, logPrefix: "ShaderPost")
        }

        let brightFS = makeFrag(brightSrc, label: "post_bright.glsl")
        let blurFS = makeFrag(blurSrc, label: "post_blur.glsl")
        let compFS = makeFrag(compSrc, label: "post_composite.glsl")
        let copyFS = makeFrag(Self.copyFragment, label: "post_copy")
        if brightFS == 0 || blurFS == 0 || compFS == 0 {
            if brightFS != 0 { glDeleteShader(brightFS) }
            if blurFS != 0 { glDeleteShader(blurFS) }
            if compFS != 0 { glDeleteShader(compFS) }
            if copyFS != 0 { glDeleteShader(copyFS) }
            glDeleteShader(vs)
            compileFailed = true
            return false
        }

        func link(_ fs: GLuint, label: String) -> GLuint {
            ShaderGL.linkProgram(vertex: vs, fragment: fs, label: label, deleteShaders: false, logPrefix: "ShaderPost")
        }

        let brightID = link(brightFS, label: "post_bright.glsl")
        let blurID = link(blurFS, label: "post_blur.glsl")
        let compID = link(compFS, label: "post_composite.glsl")
        let copyID = copyFS != 0 ? link(copyFS, label: "post_copy") : 0
        glDeleteShader(vs)
        glDeleteShader(brightFS)
        glDeleteShader(blurFS)
        glDeleteShader(compFS)
        if copyFS != 0 { glDeleteShader(copyFS) }

        if brightID == 0 || blurID == 0 || compID == 0 {
            if brightID != 0 { glDeleteProgram(brightID) }
            if blurID != 0 { glDeleteProgram(blurID) }
            if compID != 0 { glDeleteProgram(compID) }
            if copyID != 0 { glDeleteProgram(copyID) }
            NSLog("[ShaderPost] post program link failed — v1 path")
            compileFailed = true
            return false
        }

        bright.id = brightID
        bright.cache()
        blur.id = blurID
        blur.cache()
        composite.id = compID
        composite.cache()
        if copyID != 0 {
            copy.id = copyID
            copy.cache()
        } else {
            NSLog("[ShaderPost] copy program missing; will draw composite twice")
        }
        didCompile = true
        NSLog("[ShaderPost] compiled post_bright / post_blur / post_composite")
        return true
    }

    // MARK: - FBOs

    private func ensureTargets(width: GLint, height: GLint) -> Bool {
        if width == allocW, height == allocH, texScene.isValid { return true }
        if width == failedW, height == failedH { return false }

        destroyTargets()

        let fullW = GLsizei(width)
        let fullH = GLsizei(height)
        let halfW = max(GLsizei(1), fullW / 2)
        let halfH = max(GLsizei(1), fullH / 2)
        let quarterW = max(GLsizei(1), fullW / 4)
        let quarterH = max(GLsizei(1), fullH / 4)
        let eighthW = max(GLsizei(1), fullW / 8)
        let eighthH = max(GLsizei(1), fullH / 8)

        func fail() -> Bool {
            destroyTargets()
            failedW = width
            failedH = height
            NSLog("[ShaderPost] FBO alloc failed at \(width)x\(height) — v1 path")
            return false
        }

        guard let scene = GLTextureTarget.make(width: fullW, height: fullH, label: "texScene") else { return fail() }
        texScene = scene
        guard let brightT = GLTextureTarget.make(width: halfW, height: halfH, label: "texBright") else { return fail() }
        texBright = brightT
        guard let down0 = GLTextureTarget.make(width: quarterW, height: quarterH, label: "texDown0") else { return fail() }
        texDown0 = down0
        guard let down1 = GLTextureTarget.make(width: eighthW, height: eighthH, label: "texDown1") else { return fail() }
        texDown1 = down1
        guard let prev0 = GLTextureTarget.make(width: fullW, height: fullH, label: "texPrev0") else { return fail() }
        texPrev[0] = prev0
        guard let prev1 = GLTextureTarget.make(width: fullW, height: fullH, label: "texPrev1") else { return fail() }
        texPrev[1] = prev1

        allocW = width
        allocH = height
        failedW = 0
        failedH = 0
        prevRead = 0
        clearPrev()
        if !loggedReady {
            loggedReady = true
            NSLog("[ShaderPost] FBO graph \(width)x\(height) (half \(halfW)x\(halfH))")
        }
        return true
    }

    private func destroyTargets() {
        texScene.destroy()
        texBright.destroy()
        texDown0.destroy()
        texDown1.destroy()
        for i in 0..<texPrev.count { texPrev[i].destroy() }
        allocW = 0
        allocH = 0
        prevRead = 0
    }

    // MARK: - Passes

    private func bind(_ target: GLTextureTarget) {
        glBindFramebuffer(GLenum(GL_FRAMEBUFFER), target.fbo)
        glViewport(0, 0, target.width, target.height)
    }

    private func bindTexture(_ tex: GLuint, unit: Int) {
        glActiveTexture(GLenum(Int(GL_TEXTURE0) + unit))
        glBindTexture(GLenum(GL_TEXTURE_2D), tex)
    }

    private func unbindTextures(_ count: Int) {
        for i in 0..<count {
            glActiveTexture(GLenum(Int(GL_TEXTURE0) + i))
            glBindTexture(GLenum(GL_TEXTURE_2D), 0)
        }
    }

    private func drawBlur(source: GLTextureTarget, dest: GLTextureTarget, spread: Float) {
        bind(dest)
        glUseProgram(blur.id)
        bindTexture(source.tex, unit: 0)
        if blur.uTex >= 0 { glUniform1i(blur.uTex, 0) }
        if blur.uTexel >= 0 {
            glUniform2f(blur.uTexel, 1.0 / Float(source.width), 1.0 / Float(source.height))
        }
        if blur.uSpread >= 0 { glUniform1f(blur.uSpread, spread) }
        ShaderQuad.draw(aPosition: blur.aPosition, aUv: blur.aUv)
    }

    private func drawComposite(
        bloomAmount: Float,
        feedback: Float,
        time: Float,
        width: GLint,
        height: GLint,
        prevTex: GLuint
    ) {
        glUseProgram(composite.id)
        bindTexture(texScene.tex, unit: 0)
        if composite.uScene >= 0 { glUniform1i(composite.uScene, 0) }
        bindTexture(texBright.tex, unit: 1)
        if composite.uBloom >= 0 { glUniform1i(composite.uBloom, 1) }
        bindTexture(prevTex, unit: 2)
        if composite.uPrev >= 0 { glUniform1i(composite.uPrev, 2) }
        if composite.uBloomAmount >= 0 { glUniform1f(composite.uBloomAmount, bloomAmount) }
        if composite.uFeedback >= 0 { glUniform1f(composite.uFeedback, feedback) }
        if composite.uResolution >= 0 { glUniform2f(composite.uResolution, Float(width), Float(height)) }
        if composite.uTime >= 0 { glUniform1f(composite.uTime, time) }
        ShaderQuad.draw(aPosition: composite.aPosition, aUv: composite.aUv)
    }
}
