package com.sendspin.visualizer

import android.opengl.GLES20
import android.util.Log
import java.nio.FloatBuffer

/**
 * Cinematic Ambient v2 post graph: bright-pass → dual-Kawase ×2 → composite
 * with temporal feedback. GLES ES 2.0 / RGBA8888 FBOs.
 *
 * If compile or FBO allocation fails, [ready] is false and the caller must
 * draw the scene to the default framebuffer (v1).
 */
internal class ShaderPost {

    companion object {
        private const val TAG = "ShaderPost"
        private const val BRIGHT_THRESHOLD = 0.55f

        private const val COPY_FRAG = """
precision mediump float;
varying vec2 v_uv;
uniform sampler2D u_tex;
void main() {
    gl_FragColor = texture2D(u_tex, v_uv);
}
"""
    }

    private class ColorRt {
        var tex = 0
        var fbo = 0
        var w = 0
        var h = 0
        val valid: Boolean get() = tex != 0 && fbo != 0
    }

    private class Prog(
        val id: Int,
        val aPosition: Int,
        val aUv: Int,
        val uTex: Int = -1,
        val uThreshold: Int = -1,
        val uTexel: Int = -1,
        val uSpread: Int = -1,
        val uScene: Int = -1,
        val uBloom: Int = -1,
        val uPrev: Int = -1,
        val uBloomAmount: Int = -1,
        val uFeedback: Int = -1,
        val uResolution: Int = -1,
        val uTime: Int = -1,
    )

    private var bright: Prog? = null
    private var blur: Prog? = null
    private var composite: Prog? = null
    private var copy: Prog? = null
    private var programsOk = false

    private val scene = ColorRt()
    private val brightRt = ColorRt()
    private val down0 = ColorRt()
    private val down1 = ColorRt()
    private val prevA = ColorRt()
    private val prevB = ColorRt()
    private var targetsOk = false

    private var prevReadA = true

    val ready: Boolean get() = programsOk && targetsOk

    fun compile(vertexSrc: String, loadAsset: (String) -> String): Boolean {
        releasePrograms()
        if (vertexSrc.isEmpty()) {
            Log.e(TAG, "post compile skipped: empty vertex shader")
            programsOk = false
            return false
        }
        val brightSrc = loadAsset("shaders/post_bright.glsl")
        val blurSrc = loadAsset("shaders/post_blur.glsl")
        val compositeSrc = loadAsset("shaders/post_composite.glsl")
        if (brightSrc.isEmpty() || blurSrc.isEmpty() || compositeSrc.isEmpty()) {
            Log.e(TAG, "post compile failed: missing post_*.glsl")
            programsOk = false
            return false
        }

        bright = link("post_bright", vertexSrc, brightSrc)?.withBrightLocs()
        blur = link("post_blur", vertexSrc, blurSrc)?.withBlurLocs()
        composite = link("post_composite", vertexSrc, compositeSrc)?.withCompositeLocs()
        copy = link("post_copy", vertexSrc, COPY_FRAG)?.withCopyLocs()

        programsOk = bright != null && blur != null && composite != null
        if (!programsOk) {
            Log.e(TAG, "post pipeline disabled — drawing scene to default framebuffer")
            releasePrograms()
        } else {
            if (copy == null) {
                Log.w(TAG, "copy program missing; will draw composite twice")
            }
            Log.i(TAG, "post programs compiled")
        }
        return programsOk
    }

    /**
     * Context lost: GL names are invalid. Do not glDelete.
     */
    fun forgetAllIds() {
        bright = null
        blur = null
        composite = null
        copy = null
        programsOk = false
        zero(scene)
        zero(brightRt)
        zero(down0)
        zero(down1)
        zero(prevA)
        zero(prevB)
        targetsOk = false
        prevReadA = true
    }

    fun allocate(width: Int, height: Int): Boolean {
        if (!programsOk || width <= 0 || height <= 0) {
            targetsOk = false
            return false
        }
        if (targetsOk && scene.w == width && scene.h == height) return true

        val previousFbo = boundFbo()
        releaseTargets()

        val halfW = (width / 2).coerceAtLeast(1)
        val halfH = (height / 2).coerceAtLeast(1)
        val quarterW = (width / 4).coerceAtLeast(1)
        val quarterH = (height / 4).coerceAtLeast(1)
        val eighthW = (width / 8).coerceAtLeast(1)
        val eighthH = (height / 8).coerceAtLeast(1)

        val ok = alloc(scene, width, height, "texScene") &&
            alloc(brightRt, halfW, halfH, "texBright") &&
            alloc(down0, quarterW, quarterH, "texDown0") &&
            alloc(down1, eighthW, eighthH, "texDown1") &&
            alloc(prevA, width, height, "texPrevA") &&
            alloc(prevB, width, height, "texPrevB")

        if (!ok) {
            Log.e(TAG, "FBO allocate failed at ${width}x${height} — post disabled")
            releaseTargets()
            targetsOk = false
            GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, previousFbo)
            return false
        }

        targetsOk = true
        prevReadA = true
        clearPrevInternal()
        GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, previousFbo)
        Log.i(
            TAG,
            "FBOs ${width}x${height} scene, ${halfW}x${halfH} bright, " +
                "${quarterW}x${quarterH} down0, ${eighthW}x${eighthH} down1",
        )
        return true
    }

    fun bindSceneTarget(): Boolean {
        if (!ready) return false
        GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, scene.fbo)
        GLES20.glViewport(0, 0, scene.w, scene.h)
        return true
    }

    fun clearPrev() {
        if (!targetsOk) return
        val previousFbo = boundFbo()
        clearPrevInternal()
        GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, previousFbo)
    }

    private fun clearPrevInternal() {
        clearRt(prevA)
        clearRt(prevB)
        prevReadA = true
    }

    /**
     * Bright-pass, dual-Kawase 2-down 2-up, composite into the write-prev
     * texture, present that to [defaultFbo], then ping-pong.
     */
    fun compositeAndPresent(
        bloomAmount: Float,
        feedbackAmount: Float,
        time: Float,
        defaultFbo: Int,
        vertexBuffer: FloatBuffer,
        uvBuffer: FloatBuffer,
    ): Boolean {
        if (!ready) return false
        val brightProg = bright ?: return false
        val blurProg = blur ?: return false
        val compProg = composite ?: return false

        val read = if (prevReadA) prevA else prevB
        val write = if (prevReadA) prevB else prevA

        // 1. Bright-pass at half res.
        GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, brightRt.fbo)
        GLES20.glViewport(0, 0, brightRt.w, brightRt.h)
        GLES20.glUseProgram(brightProg.id)
        bind2D(0, scene.tex)
        if (brightProg.uTex >= 0) GLES20.glUniform1i(brightProg.uTex, 0)
        if (brightProg.uThreshold >= 0) {
            GLES20.glUniform1f(brightProg.uThreshold, BRIGHT_THRESHOLD)
        }
        drawQuad(brightProg, vertexBuffer, uvBuffer)

        // 2. Dual-Kawase: down ×2, up ×2. u_texel is the *source* texel size.
        blurPass(blurProg, brightRt.tex, down0, brightRt.w, brightRt.h, 1.0f, vertexBuffer, uvBuffer)
        blurPass(blurProg, down0.tex, down1, down0.w, down0.h, 1.0f, vertexBuffer, uvBuffer)
        blurPass(blurProg, down1.tex, down0, down1.w, down1.h, 0.5f, vertexBuffer, uvBuffer)
        blurPass(blurProg, down0.tex, brightRt, down0.w, down0.h, 0.5f, vertexBuffer, uvBuffer)

        // 3. Composite into the write-prev FBO (becomes next frame's u_prev).
        GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, write.fbo)
        GLES20.glViewport(0, 0, write.w, write.h)
        drawComposite(
            compProg, read.tex, bloomAmount, feedbackAmount, time,
            vertexBuffer, uvBuffer,
        )

        // 4. Present to the EGL surface. Copy program is identity; if it
        // failed to compile, re-run composite into the default FBO.
        GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, defaultFbo)
        GLES20.glViewport(0, 0, scene.w, scene.h)
        val copyProg = copy
        if (copyProg != null) {
            GLES20.glUseProgram(copyProg.id)
            bind2D(0, write.tex)
            if (copyProg.uTex >= 0) GLES20.glUniform1i(copyProg.uTex, 0)
            drawQuad(copyProg, vertexBuffer, uvBuffer)
        } else {
            drawComposite(
                compProg, read.tex, bloomAmount, feedbackAmount, time,
                vertexBuffer, uvBuffer,
            )
        }

        unbindTextures(3)
        prevReadA = !prevReadA
        return true
    }

    /** Last-resort: copy texScene to the default FBO if bloom blew up mid-frame. */
    fun presentScene(
        defaultFbo: Int,
        vertexBuffer: FloatBuffer,
        uvBuffer: FloatBuffer,
    ) {
        if (!scene.valid) return
        val copyProg = copy ?: return
        GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, defaultFbo)
        GLES20.glViewport(0, 0, scene.w, scene.h)
        GLES20.glUseProgram(copyProg.id)
        bind2D(0, scene.tex)
        if (copyProg.uTex >= 0) GLES20.glUniform1i(copyProg.uTex, 0)
        drawQuad(copyProg, vertexBuffer, uvBuffer)
        unbindTextures(1)
    }

    private fun drawComposite(
        prog: Prog,
        prevTex: Int,
        bloomAmount: Float,
        feedbackAmount: Float,
        time: Float,
        vertexBuffer: FloatBuffer,
        uvBuffer: FloatBuffer,
    ) {
        GLES20.glUseProgram(prog.id)
        bind2D(0, scene.tex)
        bind2D(1, brightRt.tex)
        bind2D(2, prevTex)
        if (prog.uScene >= 0) GLES20.glUniform1i(prog.uScene, 0)
        if (prog.uBloom >= 0) GLES20.glUniform1i(prog.uBloom, 1)
        if (prog.uPrev >= 0) GLES20.glUniform1i(prog.uPrev, 2)
        if (prog.uBloomAmount >= 0) GLES20.glUniform1f(prog.uBloomAmount, bloomAmount)
        if (prog.uFeedback >= 0) GLES20.glUniform1f(prog.uFeedback, feedbackAmount)
        if (prog.uResolution >= 0) {
            GLES20.glUniform2f(prog.uResolution, scene.w.toFloat(), scene.h.toFloat())
        }
        if (prog.uTime >= 0) GLES20.glUniform1f(prog.uTime, time)
        drawQuad(prog, vertexBuffer, uvBuffer)
    }

    private fun blurPass(
        prog: Prog,
        srcTex: Int,
        dst: ColorRt,
        srcW: Int,
        srcH: Int,
        spread: Float,
        vertexBuffer: FloatBuffer,
        uvBuffer: FloatBuffer,
    ) {
        GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, dst.fbo)
        GLES20.glViewport(0, 0, dst.w, dst.h)
        GLES20.glUseProgram(prog.id)
        bind2D(0, srcTex)
        if (prog.uTex >= 0) GLES20.glUniform1i(prog.uTex, 0)
        if (prog.uTexel >= 0) {
            GLES20.glUniform2f(prog.uTexel, 1f / srcW.toFloat(), 1f / srcH.toFloat())
        }
        if (prog.uSpread >= 0) GLES20.glUniform1f(prog.uSpread, spread)
        drawQuad(prog, vertexBuffer, uvBuffer)
    }

    private fun alloc(rt: ColorRt, w: Int, h: Int, label: String): Boolean {
        val texIds = IntArray(1)
        val fboIds = IntArray(1)
        GLES20.glGenTextures(1, texIds, 0)
        GLES20.glGenFramebuffers(1, fboIds, 0)
        if (texIds[0] == 0 || fboIds[0] == 0) {
            Log.e(TAG, "glGen failed for $label")
            if (texIds[0] != 0) GLES20.glDeleteTextures(1, texIds, 0)
            if (fboIds[0] != 0) GLES20.glDeleteFramebuffers(1, fboIds, 0)
            return false
        }

        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, texIds[0])
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_LINEAR)
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_LINEAR)
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_S, GLES20.GL_CLAMP_TO_EDGE)
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_T, GLES20.GL_CLAMP_TO_EDGE)
        GLES20.glTexImage2D(
            GLES20.GL_TEXTURE_2D, 0, GLES20.GL_RGBA,
            w, h, 0, GLES20.GL_RGBA, GLES20.GL_UNSIGNED_BYTE, null,
        )

        GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, fboIds[0])
        GLES20.glFramebufferTexture2D(
            GLES20.GL_FRAMEBUFFER, GLES20.GL_COLOR_ATTACHMENT0,
            GLES20.GL_TEXTURE_2D, texIds[0], 0,
        )
        val status = GLES20.glCheckFramebufferStatus(GLES20.GL_FRAMEBUFFER)
        if (status != GLES20.GL_FRAMEBUFFER_COMPLETE) {
            Log.e(
                TAG,
                "FBO incomplete for $label ${w}x${h}: 0x${Integer.toHexString(status)}",
            )
            GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, 0)
            GLES20.glDeleteFramebuffers(1, fboIds, 0)
            GLES20.glDeleteTextures(1, texIds, 0)
            return false
        }

        rt.tex = texIds[0]
        rt.fbo = fboIds[0]
        rt.w = w
        rt.h = h
        return true
    }

    private fun clearRt(rt: ColorRt) {
        if (!rt.valid) return
        GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, rt.fbo)
        GLES20.glViewport(0, 0, rt.w, rt.h)
        GLES20.glClearColor(0f, 0f, 0f, 1f)
        GLES20.glClear(GLES20.GL_COLOR_BUFFER_BIT)
    }

    private fun releaseTargets() {
        delete(scene)
        delete(brightRt)
        delete(down0)
        delete(down1)
        delete(prevA)
        delete(prevB)
        targetsOk = false
    }

    private fun releasePrograms() {
        deleteProg(bright); bright = null
        deleteProg(blur); blur = null
        deleteProg(composite); composite = null
        deleteProg(copy); copy = null
        programsOk = false
    }

    private fun delete(rt: ColorRt) {
        if (rt.fbo != 0) {
            GLES20.glDeleteFramebuffers(1, intArrayOf(rt.fbo), 0)
        }
        if (rt.tex != 0) {
            GLES20.glDeleteTextures(1, intArrayOf(rt.tex), 0)
        }
        zero(rt)
    }

    private fun zero(rt: ColorRt) {
        rt.tex = 0
        rt.fbo = 0
        rt.w = 0
        rt.h = 0
    }

    private fun deleteProg(prog: Prog?) {
        if (prog != null && prog.id != 0) GLES20.glDeleteProgram(prog.id)
    }

    private fun link(label: String, vertexSrc: String, fragmentSrc: String): Prog? {
        val vs = compileShader(GLES20.GL_VERTEX_SHADER, vertexSrc, "$label vs")
        if (vs == 0) return null
        val fs = compileShader(GLES20.GL_FRAGMENT_SHADER, fragmentSrc, "$label fs")
        if (fs == 0) {
            GLES20.glDeleteShader(vs)
            return null
        }
        val prog = GLES20.glCreateProgram()
        GLES20.glAttachShader(prog, vs)
        GLES20.glAttachShader(prog, fs)
        GLES20.glLinkProgram(prog)
        GLES20.glDeleteShader(vs)
        GLES20.glDeleteShader(fs)
        val status = IntArray(1)
        GLES20.glGetProgramiv(prog, GLES20.GL_LINK_STATUS, status, 0)
        if (status[0] == 0) {
            Log.e(TAG, "link failed ($label): ${GLES20.glGetProgramInfoLog(prog)}")
            GLES20.glDeleteProgram(prog)
            return null
        }
        return Prog(
            id = prog,
            aPosition = GLES20.glGetAttribLocation(prog, "a_position"),
            aUv = GLES20.glGetAttribLocation(prog, "a_uv"),
        )
    }

    private fun compileShader(type: Int, source: String, label: String): Int {
        val shader = GLES20.glCreateShader(type)
        GLES20.glShaderSource(shader, source)
        GLES20.glCompileShader(shader)
        val status = IntArray(1)
        GLES20.glGetShaderiv(shader, GLES20.GL_COMPILE_STATUS, status, 0)
        if (status[0] == 0) {
            Log.e(TAG, "compile failed ($label): ${GLES20.glGetShaderInfoLog(shader)}")
            GLES20.glDeleteShader(shader)
            return 0
        }
        return shader
    }

    private fun Prog.withBrightLocs() = Prog(
        id, aPosition, aUv,
        uTex = GLES20.glGetUniformLocation(id, "u_tex"),
        uThreshold = GLES20.glGetUniformLocation(id, "u_threshold"),
    )

    private fun Prog.withBlurLocs() = Prog(
        id, aPosition, aUv,
        uTex = GLES20.glGetUniformLocation(id, "u_tex"),
        uTexel = GLES20.glGetUniformLocation(id, "u_texel"),
        uSpread = GLES20.glGetUniformLocation(id, "u_spread"),
    )

    private fun Prog.withCompositeLocs() = Prog(
        id, aPosition, aUv,
        uScene = GLES20.glGetUniformLocation(id, "u_scene"),
        uBloom = GLES20.glGetUniformLocation(id, "u_bloom"),
        uPrev = GLES20.glGetUniformLocation(id, "u_prev"),
        uBloomAmount = GLES20.glGetUniformLocation(id, "u_bloomAmount"),
        uFeedback = GLES20.glGetUniformLocation(id, "u_feedback"),
        uResolution = GLES20.glGetUniformLocation(id, "u_resolution"),
        uTime = GLES20.glGetUniformLocation(id, "u_time"),
    )

    private fun Prog.withCopyLocs() = Prog(
        id, aPosition, aUv,
        uTex = GLES20.glGetUniformLocation(id, "u_tex"),
    )

    private fun drawQuad(prog: Prog, vertexBuffer: FloatBuffer, uvBuffer: FloatBuffer) {
        vertexBuffer.position(0)
        uvBuffer.position(0)
        if (prog.aPosition >= 0) {
            GLES20.glEnableVertexAttribArray(prog.aPosition)
            GLES20.glVertexAttribPointer(
                prog.aPosition, 2, GLES20.GL_FLOAT, false, 0, vertexBuffer,
            )
        }
        if (prog.aUv >= 0) {
            GLES20.glEnableVertexAttribArray(prog.aUv)
            GLES20.glVertexAttribPointer(
                prog.aUv, 2, GLES20.GL_FLOAT, false, 0, uvBuffer,
            )
        }
        GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4)
        if (prog.aPosition >= 0) GLES20.glDisableVertexAttribArray(prog.aPosition)
        if (prog.aUv >= 0) GLES20.glDisableVertexAttribArray(prog.aUv)
    }

    private fun bind2D(unit: Int, tex: Int) {
        GLES20.glActiveTexture(GLES20.GL_TEXTURE0 + unit)
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, tex)
    }

    private fun boundFbo(): Int {
        val buf = IntArray(1)
        GLES20.glGetIntegerv(GLES20.GL_FRAMEBUFFER_BINDING, buf, 0)
        return buf[0]
    }

    private fun unbindTextures(count: Int) {
        for (i in 0 until count) {
            GLES20.glActiveTexture(GLES20.GL_TEXTURE0 + i)
            GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, 0)
        }
    }
}
