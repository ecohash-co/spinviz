package com.sendspin.visualizer.fluid

import android.content.Context
import android.opengl.GLES30
import android.opengl.GLSurfaceView
import android.util.Log
import com.sendspin.logging.FrameStats
import com.sendspin.logging.SpinLog
import com.sendspin.visualizer.CalibrationConfig
import com.sendspin.visualizer.CalibrationOverlay
import com.sendspin.visualizer.CalibrationState
import java.nio.ByteBuffer
import java.nio.ByteOrder
import javax.microedition.khronos.egl.EGLConfig
import javax.microedition.khronos.opengles.GL10
import kotlin.math.max
import kotlin.math.roundToInt

/**
 * Aurora Drift fluid engine — GLSL ES 3.0 multipass host (design §2.2/§5.1).
 *
 * Owns the whole per-frame pass graph:
 * conductor (CPU) -> splat xK -> curl -> vorticity -> divergence -> pressure
 * Jacobi xN (decay folded into iteration 0) -> gradient subtract -> advect
 * velocity -> advect dye -> bloom prefilter -> separable blur ladder ->
 * display.
 *
 * Mirrors ShaderRenderer's GL disciplines: capture GL_FRAMEBUFFER_BINDING
 * before rebinding (GLSurfaceView's default FBO is not always 0), forget all
 * GL names on surface recreate (context loss = names invalid, no glDelete),
 * compile/probe failure -> [unavailable] flag + [onUnavailable] callback,
 * never crash.
 *
 * Clean-room provenance: written from Stam "Stable Fluids" 1999 / GPU Gems
 * ch. 38 / vorticity-confinement literature via the canonical shaders in
 * scripts/gen5-fluid/ (see its README).
 */
class FluidRenderer(
    private val context: Context,
    private val tier: FluidParams.Tier,
    /**
     * Which material to render. Every param the passes read comes from here,
     * and the display pass is swapped for the material's variant; all other
     * passes stay canonical. Defaults to Aurora, whose values are exactly
     * params.json. Live swaps go through [requestMaterial] so LEFT/RIGHT
     * does not tear down the GLSurfaceView (that was a black screen).
     */
    initialMaterial: FluidMaterial = FluidMaterials.aurora,
) : GLSurfaceView.Renderer {

    companion object {
        private const val TAG = "FluidRenderer"
        private const val SHADER_DIR = "shaders/fluid"
        private val QUAD = floatArrayOf(-1f, -1f, 1f, -1f, -1f, 1f, 1f, 1f)
    }

    // ---- host plumbing types ---------------------------------------------

    private class Prog(val id: Int) {
        private val locs = HashMap<String, Int>()
        fun loc(name: String): Int = locs.getOrPut(name) { GLES30.glGetUniformLocation(id, name) }
        fun use() = GLES30.glUseProgram(id)
        fun f1(n: String, v: Float) { val l = loc(n); if (l >= 0) GLES30.glUniform1f(l, v) }
        fun f2(n: String, a: Float, b: Float) { val l = loc(n); if (l >= 0) GLES30.glUniform2f(l, a, b) }
        fun f3(n: String, a: Float, b: Float, c: Float) { val l = loc(n); if (l >= 0) GLES30.glUniform3f(l, a, b, c) }
        fun i1(n: String, v: Int) { val l = loc(n); if (l >= 0) GLES30.glUniform1i(l, v) }
    }

    private class Fbo {
        var tex = 0
        var fbo = 0
        var w = 0
        var h = 0
    }

    private class DoubleFbo {
        var a = Fbo()
        var b = Fbo()
        fun read() = a
        fun write() = b
        fun swap() { val t = a; a = b; b = t }
    }

    // ---- GL state ---------------------------------------------------------

    private var pSplat: Prog? = null
    private var pCurl: Prog? = null
    private var pVort: Prog? = null
    private var pDiv: Prog? = null
    private var pPress: Prog? = null
    private var pGrad: Prog? = null
    private var pAdvect: Prog? = null
    private var pBloomPre: Prog? = null
    private var pBlur: Prog? = null
    private var pDisplay: Prog? = null
    private var vertShader = 0
    private var shaderPrepend = ""
    private var vbo = 0
    /** Display-pass swap requested from the UI thread; applied on the GL thread. */
    @Volatile
    private var pendingMaterial: FluidMaterial? = null

    private val vel = DoubleFbo()
    private val dye = DoubleFbo()
    private val press = DoubleFbo()
    private val curlF = Fbo()
    private val divF = Fbo()
    private val bloomA = Fbo()
    private val bloomB = Fbo()

    private var rung: FluidCapabilities.Rung? = null
    private var viewportWidth = 0
    private var viewportHeight = 0
    private var simW = 0
    private var simH = 0
    private var dyeW = 0
    private var dyeH = 0
    private var bloomW = 0
    private var bloomH = 0
    private var buffersDirty = true
    private var allocatedSimScale = 1f

    // ---- engine state -----------------------------------------------------

    /** Set true on any unrecoverable failure — host hides the catalog row. */
    @Volatile
    var unavailable = false
        private set

    /**
     * True when the ONLY thing that failed was this material's display
     * variant — the engine itself is fine on this GPU, so the host hides just
     * this material's catalog row instead of all of them.
     */
    @Volatile
    var materialFailure = false
        private set

    /**
     * Id of the material whose display variant just failed, if any. The host
     * hides that catalog row. Distinct from [material], which stays on the
     * last good look so the screen does not go black during the swap.
     */
    @Volatile
    var failedMaterialId: String? = null
        private set

    /** Currently compiled material. UI thread reads this; GL thread writes. */
    @Volatile
    var material: FluidMaterial = initialMaterial
        private set

    /**
     * Switch display pass + conductor overlay without recreating the surface.
     * Safe from the UI thread — applied at the start of the next [onDrawFrame].
     */
    fun requestMaterial(next: FluidMaterial) {
        if (next.id == material.id) return
        pendingMaterial = next
    }

    /** Invoked once (on the GL thread) when the engine becomes unavailable. */
    @Volatile
    var onUnavailable: (() -> Unit)? = null
    private var unavailableReported = false

    /** Analysis-rate feature source (set by FluidVisualizerRenderer). */
    @Volatile
    var featureSource: FluidConditioner? = null

    /** Animation-speed scale (Settings): 1.0 = real-time. */
    @Volatile
    var speedScale = 1.0f

    /** Visual-intensity scale (Settings): multiplies splat dye + bloom. */
    @Volatile
    var intensityScale = 1.0f

    /** Comfort multiplier on [speedScale] (default 1.0 = no change). */
    @Volatile
    var comfortSpeedScale = 1.0f

    /** Comfort multiplier on [intensityScale] (default 1.0 = no change). */
    @Volatile
    var comfortIntensityScale = 1.0f

    /** Debug-only latency calibration: overlay state (no-op unless CalibrationConfig.active). */
    private val calibration = CalibrationState { CalibrationConfig.active }

    private var conductor: FluidConductor? = null
    private val degrade = FluidDegrade(tier)
    private val splats = ArrayList<FluidConductor.SplatCmd>(64)
    private val drives = FluidConductor.FrameDrives()
    private var simTime = 0.0
    private var lastFrameNanos = 0L
    private val perf = FrameStats(budgetMs = 1000.0 / tier.fps)

    // =======================================================================

    override fun onSurfaceCreated(gl: GL10?, config: EGLConfig?) {
        // EGL context (re)created — previous GL names are invalid. Forget, never delete.
        forgetAllIds()
        unavailableReported = false

        val probed = FluidCapabilities.probe()
        if (probed == null) {
            fail("no renderable texture-format rung")
            return
        }
        rung = probed
        Log.i(TAG, "tier=${tier.name} format rung=${probed.label} renderer=${GLES30.glGetString(GLES30.GL_RENDERER)}")

        if (!compilePrograms(probed)) return

        val vbos = IntArray(1)
        GLES30.glGenBuffers(1, vbos, 0)
        vbo = vbos[0]
        GLES30.glBindBuffer(GLES30.GL_ARRAY_BUFFER, vbo)
        val buf = ByteBuffer.allocateDirect(QUAD.size * 4).order(ByteOrder.nativeOrder())
            .asFloatBuffer().put(QUAD).also { it.position(0) }
        GLES30.glBufferData(GLES30.GL_ARRAY_BUFFER, QUAD.size * 4, buf, GLES30.GL_STATIC_DRAW)

        GLES30.glDisable(GLES30.GL_BLEND)
        GLES30.glDisable(GLES30.GL_DEPTH_TEST)
        buffersDirty = true
        lastFrameNanos = 0L
        perf.reset()
    }

    override fun onSurfaceChanged(gl: GL10?, width: Int, height: Int) {
        viewportWidth = width
        viewportHeight = height
        buffersDirty = true
    }

    override fun onDrawFrame(gl: GL10?) {
        // GLSurfaceView's FBO is not always 0 — capture before we rebind.
        val defaultFbo = IntArray(1)
        GLES30.glGetIntegerv(GLES30.GL_FRAMEBUFFER_BINDING, defaultFbo, 0)

        applyPendingMaterial()

        if (unavailable || viewportWidth <= 0 || viewportHeight <= 0) {
            reportUnavailableOnce()
            GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, defaultFbo[0])
            GLES30.glViewport(0, 0, max(viewportWidth, 1), max(viewportHeight, 1))
            GLES30.glClearColor(0f, 0f, 0f, 1f)
            GLES30.glClear(GLES30.GL_COLOR_BUFFER_BIT)
            return
        }

        if (buffersDirty) {
            if (!allocateBuffers()) {
                reportUnavailableOnce()
                return
            }
            buffersDirty = false
        }

        // ---- timing (design §2.2): dt = min(wall, 1/30), sim >= 1/120 -----
        val now = System.nanoTime()
        val wallDt = if (lastFrameNanos == 0L) {
            1f / tier.fps
        } else {
            ((now - lastFrameNanos) / 1e9).toFloat().coerceIn(0.0001f, 0.25f)
        }
        lastFrameNanos = now
        val baseDt = wallDt.coerceIn(1f / 120f, 1f / 30f)
        val dt = baseDt * (speedScale * comfortSpeedScale).coerceIn(0.1f, 2f)

        // ---- adaptive degrade ladder --------------------------------------
        val wasScale = degrade.simScale
        if (degrade.frame(wallDt)) {
            Log.i(
                TAG,
                "degrade ladder -> level ${degrade.level} " +
                    "(jacobi=${degrade.jacobi} blur=${degrade.blurLadder} simScale=${degrade.simScale})",
            )
            if (degrade.simScale != wasScale) buffersDirty = true
        }

        // ---- conductor -----------------------------------------------------
        val cond = conductor ?: FluidConductor(
            seed = 1,
            nWalkers = tier.walkers,
            pulseArms = if (tier.walkers <= 2) material.pulse_arms_low else material.pulse_arms,
            lowTier = tier.walkers <= 2,
            aspect = viewportWidth.toFloat() / viewportHeight,
            fps = tier.fps,
            mat = material,
        ).also { conductor = it }

        val src = featureSource
        val features = (src?.latest ?: FluidConductor.Features())
            .copy(beatEdge = src?.consumeBeatEdge() ?: false)
        cond.frame(features, dt, simTime, splats, drives)
        simTime += dt

        // ---- pass graph (design §2.2) --------------------------------------
        GLES30.glBindBuffer(GLES30.GL_ARRAY_BUFFER, vbo)
        GLES30.glEnableVertexAttribArray(0)
        GLES30.glVertexAttribPointer(0, 2, GLES30.GL_FLOAT, false, 0, 0)

        val drawAspect = viewportWidth.toFloat() / viewportHeight
        val simAspect = simW.toFloat() / simH
        val dyeAspect = dyeW.toFloat() / dyeH
        val simTexX = 1f / simW
        val simTexY = 1f / simH
        val packed = rung?.packed == true
        val intensity = (intensityScale * comfortIntensityScale).coerceIn(0.1f, 2f)

        // 1. splats (velocity add-splat then dye add-splat per command)
        val splatProg = pSplat ?: return
        for (c in splats) {
            var radius = material.splat_radius * c.radiusScale
            if (drawAspect > 1f) radius *= drawAspect
            splatProg.use()
            // velocity
            splatProg.f2("u_texel", simTexX, simTexY)
            bindTex(0, vel.read().tex)
            splatProg.i1("u_base", 0)
            splatProg.f2("u_center", c.x, c.y)
            splatProg.f3("u_value", c.dx, c.dy, 0f)
            splatProg.f1("u_radius", radius)
            splatProg.f1("u_aspect", simAspect)
            splatProg.f1("u_dye_max", material.dye_max)
            // Material hook: 0 = per-channel min (Aurora, piled dye drifts to
            // white); 1 = hue-preserving rescale (marble, paint saturates to a
            // flat opaque color). Must be set or marble blows out to white.
            splatProg.f1("u_dye_clamp_hue", material.dye_clamp_hue)
            splatProg.f1("u_is_velocity", 1f)
            bindTarget(vel.write())
            GLES30.glDrawArrays(GLES30.GL_TRIANGLE_STRIP, 0, 4)
            vel.swap()
            // dye
            splatProg.f2("u_texel", 1f / dyeW, 1f / dyeH)
            bindTex(0, dye.read().tex)
            splatProg.f3("u_value", c.r * intensity, c.g * intensity, c.b * intensity)
            splatProg.f1("u_aspect", dyeAspect)
            splatProg.f1("u_is_velocity", 0f)
            bindTarget(dye.write())
            GLES30.glDrawArrays(GLES30.GL_TRIANGLE_STRIP, 0, 4)
            dye.swap()
        }

        // 2. curl
        pCurl?.let { p ->
            p.use()
            p.f2("u_texel", simTexX, simTexY)
            bindTex(0, vel.read().tex)
            p.i1("u_velocity", 0)
            bindTarget(curlF)
            GLES30.glDrawArrays(GLES30.GL_TRIANGLE_STRIP, 0, 4)
        }
        // 3. vorticity confinement
        pVort?.let { p ->
            p.use()
            p.f2("u_texel", simTexX, simTexY)
            bindTex(0, vel.read().tex)
            bindTex(1, curlF.tex)
            p.i1("u_velocity", 0)
            p.i1("u_curl", 1)
            // Buoyancy hook: dye luminance drives a vertical body force.
            // drives.buoy is 0 for every material that does not enable it,
            // which reduces the pass to confinement-only (Aurora).
            bindTex(2, dye.read().tex)
            p.i1("u_dye", 2)
            p.f1("u_buoyancy", drives.buoy)
            p.f1("u_curl_strength", drives.curl)
            p.f1("u_dt", dt)
            p.f1("u_vel_clamp", material.vel_clamp)
            bindTarget(vel.write())
            GLES30.glDrawArrays(GLES30.GL_TRIANGLE_STRIP, 0, 4)
            vel.swap()
        }
        // 4. divergence
        pDiv?.let { p ->
            p.use()
            p.f2("u_texel", simTexX, simTexY)
            bindTex(0, vel.read().tex)
            p.i1("u_velocity", 0)
            bindTarget(divF)
            GLES30.glDrawArrays(GLES30.GL_TRIANGLE_STRIP, 0, 4)
        }
        // 5+6. pressure decay (folded into Jacobi iteration 0) + Jacobi xN
        pPress?.let { p ->
            p.use()
            p.f2("u_texel", simTexX, simTexY)
            bindTex(0, divF.tex)
            p.i1("u_divergence", 0)
            val jacobi = degrade.jacobi
            for (iter in 0 until jacobi) {
                p.f1("u_prev_scale", if (iter == 0) material.pressure_decay else 1f)
                bindTex(1, press.read().tex)
                p.i1("u_pressure", 1)
                bindTarget(press.write())
                GLES30.glDrawArrays(GLES30.GL_TRIANGLE_STRIP, 0, 4)
                press.swap()
            }
        }
        // 7. gradient subtract
        pGrad?.let { p ->
            p.use()
            p.f2("u_texel", simTexX, simTexY)
            bindTex(0, press.read().tex)
            bindTex(1, vel.read().tex)
            p.i1("u_pressure", 0)
            p.i1("u_velocity", 1)
            bindTarget(vel.write())
            GLES30.glDrawArrays(GLES30.GL_TRIANGLE_STRIP, 0, 4)
            vel.swap()
        }
        // 8. advect velocity (self)
        val advectProg = pAdvect ?: return
        advectProg.use()
        advectProg.f2("u_texel", simTexX, simTexY)
        advectProg.f2("u_vel_texel", simTexX, simTexY)
        bindTex(0, vel.read().tex)
        advectProg.i1("u_velocity", 0)
        advectProg.i1("u_source", 0)
        advectProg.f1("u_dt", dt)
        advectProg.f1("u_dissipation", drives.velDiss)
        advectProg.f1("u_is_velocity", 1f)
        bindTarget(vel.write())
        GLES30.glDrawArrays(GLES30.GL_TRIANGLE_STRIP, 0, 4)
        vel.swap()
        // 9. advect dye
        advectProg.f2("u_texel", 1f / dyeW, 1f / dyeH)
        bindTex(0, vel.read().tex)
        bindTex(1, dye.read().tex)
        advectProg.i1("u_velocity", 0)
        advectProg.i1("u_source", 1)
        advectProg.f1("u_dissipation", drives.dyeDiss)
        advectProg.f1("u_is_velocity", 0f)
        bindTarget(dye.write())
        GLES30.glDrawArrays(GLES30.GL_TRIANGLE_STRIP, 0, 4)
        dye.swap()
        // 10. bloom prefilter
        pBloomPre?.let { p ->
            p.use()
            p.f2("u_texel", 1f / bloomW, 1f / bloomH)
            bindTex(0, dye.read().tex)
            p.i1("u_source", 0)
            p.f1(
                "u_threshold",
                if (packed) material.bloom_threshold_rgba8 else material.bloom_threshold,
            )
            p.f1("u_knee", material.bloom_knee)
            bindTarget(bloomA)
            GLES30.glDrawArrays(GLES30.GL_TRIANGLE_STRIP, 0, 4)
        }
        // 11. separable blur, spread ladder
        pBlur?.let { p ->
            p.use()
            p.f2("u_texel", 1f / bloomW, 1f / bloomH)
            for (s in degrade.blurLadder) {
                bindTex(0, bloomA.tex)
                p.i1("u_source", 0)
                p.f2("u_dir", s.toFloat() / bloomW, 0f)
                bindTarget(bloomB)
                GLES30.glDrawArrays(GLES30.GL_TRIANGLE_STRIP, 0, 4)
                bindTex(0, bloomB.tex)
                p.f2("u_dir", 0f, s.toFloat() / bloomH)
                bindTarget(bloomA)
                GLES30.glDrawArrays(GLES30.GL_TRIANGLE_STRIP, 0, 4)
            }
        }
        // 12. display (to the captured default framebuffer)
        pDisplay?.let { p ->
            p.use()
            p.f2("u_texel", 1f / dyeW, 1f / dyeH)
            bindTex(0, dye.read().tex)
            bindTex(1, bloomA.tex)
            p.i1("u_dye", 0)
            p.i1("u_bloom", 1)
            p.f1("u_bloom_intensity", material.bloom_intensity * intensity)
            p.f1("u_base_glow", material.base_glow)
            p.f1("u_vignette", material.vignette)
            p.f1("u_exposure", material.exposure)
            p.f1("u_dither", material.dither)
            p.f1("u_time", simTime.toFloat())
            p.f3("u_glow_a", material.glow_a[0], material.glow_a[1], material.glow_a[2])
            p.f3("u_glow_b", material.glow_b[0], material.glow_b[1], material.glow_b[2])
            GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, defaultFbo[0])
            GLES30.glViewport(0, 0, viewportWidth, viewportHeight)
            GLES30.glDrawArrays(GLES30.GL_TRIANGLE_STRIP, 0, 4)
        }

        GLES30.glDisableVertexAttribArray(0)
        unbindTextures()

        // 5 s frame-time histogram (docs/BLACK-SCREEN-TRIAGE-2026-12-28.md §5).
        // Wall time between frames: vsync wait + submit, same as FluidGLView's wallDt.
        val perfSnap = perf.onFrame(now / 1_000_000.0)
        if (perfSnap != null) {
            SpinLog.i(
                FrameStats.TAG,
                perfSnap.line(
                    engine = "fluid",
                    scene = material.id,
                    drawable = "${viewportWidth}x$viewportHeight",
                    post = true,
                ),
            )
        }

        // Debug-only latency calibration overlay (no-op in release: active=false).
        if (CalibrationConfig.active) {
            CalibrationOverlay.drawIfActive(
                calibration, viewportWidth, viewportHeight,
                System.nanoTime() / 1_000_000.0,
            )
        }
    }

    // ---- helpers ----------------------------------------------------------

    private fun compilePrograms(rung: FluidCapabilities.Rung): Boolean {
        val common = loadAsset("$SHADER_DIR/fluid_common.glsl")
        val vertSrc = loadAsset("$SHADER_DIR/fluid_quad.vert")
        if (common.isEmpty() || vertSrc.isEmpty()) {
            fail("missing fluid shader assets")
            return false
        }
        // The one host-prepend contract shared with the rig and tvOS.
        // Kept on the instance so a live material swap can re-link display.
        var prepend = "#version 300 es\nprecision highp float;\n"
        if (rung.packed) prepend += "#define FLUID_FMT_RGBA8\n"
        prepend += common
        shaderPrepend = prepend

        val vs = compileShader(GLES30.GL_VERTEX_SHADER, prepend + vertSrc, "fluid_quad.vert")
        if (vs == 0) {
            fail("vertex shader compile failed")
            return false
        }
        vertShader = vs

        fun make(file: String): Prog? = linkPass(file)

        pSplat = make("splat.frag")
        pCurl = make("curl.frag")
        pVort = make("vorticity.frag")
        pDiv = make("divergence.frag")
        pPress = make("pressure.frag")
        pGrad = make("gradient.frag")
        pAdvect = make("advect.frag")
        pBloomPre = make("bloom_prefilter.frag")
        pBlur = make("bloom_blur.frag")
        // Only the display pass is ever material-specific. A material that
        // ships no variant renders through the canonical display.frag.
        if (!compileDisplayProgram()) {
            if (material.displayShader != "display.frag") {
                Log.e(TAG, "material '${material.id}': display variant " +
                    "${material.displayShader} failed to compile/link")
                materialFailure = listOf(
                    pSplat, pCurl, pVort, pDiv, pPress, pGrad, pAdvect, pBloomPre, pBlur,
                ).all { it != null }
                failedMaterialId = material.id
            }
        }

        val allOk = listOf(
            pSplat, pCurl, pVort, pDiv, pPress, pGrad, pAdvect, pBloomPre, pBlur, pDisplay,
        ).all { it != null }
        if (!allOk) fail("fluid pass compile/link failed")
        return allOk
    }

    /** Link one pass against the kept vertex shader. */
    private fun linkPass(file: String): Prog? {
        if (vertShader == 0) return null
        val src = loadAsset("$SHADER_DIR/$file")
        if (src.isEmpty()) return null
        val fs = compileShader(GLES30.GL_FRAGMENT_SHADER, shaderPrepend + src, file)
        if (fs == 0) return null
        val prog = GLES30.glCreateProgram()
        GLES30.glAttachShader(prog, vertShader)
        GLES30.glAttachShader(prog, fs)
        GLES30.glLinkProgram(prog)
        val ok = IntArray(1)
        GLES30.glGetProgramiv(prog, GLES30.GL_LINK_STATUS, ok, 0)
        GLES30.glDeleteShader(fs)
        if (ok[0] == 0) {
            Log.e(TAG, "link $file failed: ${GLES30.glGetProgramInfoLog(prog)}")
            GLES30.glDeleteProgram(prog)
            return null
        }
        return Prog(prog)
    }

    /** Compile/replace only the display pass. Returns false if the variant failed. */
    private fun compileDisplayProgram(): Boolean {
        val next = linkPass(material.displayShader) ?: return false
        pDisplay?.id?.let { GLES30.glDeleteProgram(it) }
        pDisplay = next
        return true
    }

    /**
     * Apply a UI-thread [requestMaterial] on the GL thread. Failed variants
     * keep the previous look and set [failedMaterialId] so the host can hide
     * just that catalog row.
     */
    private fun applyPendingMaterial() {
        val next = pendingMaterial ?: return
        if (unavailable || vertShader == 0) return
        pendingMaterial = null
        if (next.id == material.id) return
        val previous = material
        material = next
        if (compileDisplayProgram()) {
            conductor = null
            materialFailure = false
            failedMaterialId = null
            Log.i(TAG, "fluid material → ${next.id} display=${next.displayShader}")
            return
        }
        material = previous
        materialFailure = true
        failedMaterialId = next.id
        Log.e(TAG, "fluid material '${next.id}' display failed — keeping ${previous.id}")
        onUnavailable?.invoke()
    }

    private fun compileShader(type: Int, source: String, label: String): Int {
        val shader = GLES30.glCreateShader(type)
        GLES30.glShaderSource(shader, source)
        GLES30.glCompileShader(shader)
        val status = IntArray(1)
        GLES30.glGetShaderiv(shader, GLES30.GL_COMPILE_STATUS, status, 0)
        if (status[0] == 0) {
            Log.e(TAG, "compile $label failed: ${GLES30.glGetShaderInfoLog(shader)}")
            GLES30.glDeleteShader(shader)
            return 0
        }
        return shader
    }

    /** n = short dimension; long side scaled by aspect (rig get_res port). */
    private fun gridSize(n: Int): Pair<Int, Int> {
        var aspect = viewportWidth.toFloat() / viewportHeight
        if (aspect < 1f) aspect = 1f / aspect
        val mn = n
        val mx = (n * aspect).roundToInt()
        return if (viewportWidth > viewportHeight) mx to mn else mn to mx
    }

    private fun allocateBuffers(): Boolean {
        val r = rung ?: return false
        val fmts = FluidCapabilities.formats(r)
        allocatedSimScale = degrade.simScale

        deleteFbo(vel.a); deleteFbo(vel.b)
        deleteFbo(dye.a); deleteFbo(dye.b)
        deleteFbo(press.a); deleteFbo(press.b)
        deleteFbo(curlF); deleteFbo(divF)
        deleteFbo(bloomA); deleteFbo(bloomB)

        val simN = max(16, (tier.sim * allocatedSimScale).roundToInt())
        val (sw, sh) = gridSize(simN)
        simW = sw; simH = sh
        var (dw, dh) = gridSize(tier.dye)
        if (dw > viewportWidth || dh > viewportHeight) {
            dw = viewportWidth; dh = viewportHeight
        }
        dyeW = dw; dyeH = dh
        val (bw, bh) = gridSize(tier.bloom)
        bloomW = bw; bloomH = bh
        Log.i(
            TAG,
            "buffers: sim=${simW}x$simH dye=${dyeW}x$dyeH bloom=${bloomW}x$bloomH " +
                "jacobi=${degrade.jacobi} rung=${r.label} drawable=${viewportWidth}x$viewportHeight",
        )

        var ok = true
        ok = ok && makeFbo(vel.a, simW, simH, fmts.velInternal, fmts.velFormat, fmts.type, GLES30.GL_LINEAR)
        ok = ok && makeFbo(vel.b, simW, simH, fmts.velInternal, fmts.velFormat, fmts.type, GLES30.GL_LINEAR)
        ok = ok && makeFbo(dye.a, dyeW, dyeH, fmts.dyeInternal, fmts.dyeFormat, fmts.type, GLES30.GL_LINEAR)
        ok = ok && makeFbo(dye.b, dyeW, dyeH, fmts.dyeInternal, fmts.dyeFormat, fmts.type, GLES30.GL_LINEAR)
        ok = ok && makeFbo(press.a, simW, simH, fmts.sclInternal, fmts.sclFormat, fmts.type, GLES30.GL_NEAREST)
        ok = ok && makeFbo(press.b, simW, simH, fmts.sclInternal, fmts.sclFormat, fmts.type, GLES30.GL_NEAREST)
        ok = ok && makeFbo(curlF, simW, simH, fmts.sclInternal, fmts.sclFormat, fmts.type, GLES30.GL_NEAREST)
        ok = ok && makeFbo(divF, simW, simH, fmts.sclInternal, fmts.sclFormat, fmts.type, GLES30.GL_NEAREST)
        ok = ok && makeFbo(bloomA, bloomW, bloomH, fmts.dyeInternal, fmts.dyeFormat, fmts.type, GLES30.GL_LINEAR)
        ok = ok && makeFbo(bloomB, bloomW, bloomH, fmts.dyeInternal, fmts.dyeFormat, fmts.type, GLES30.GL_LINEAR)
        if (!ok) {
            fail("FBO allocation failed")
            return false
        }

        // In RGBA8 mode "zero" velocity/pressure/curl/div is the 0.5 midpoint.
        if (r.packed) {
            GLES30.glClearColor(0.5f, 0.5f, 0.5f, 1f)
            for (f in listOf(vel.a, vel.b, press.a, press.b, curlF, divF)) {
                GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, f.fbo)
                GLES30.glViewport(0, 0, f.w, f.h)
                GLES30.glClear(GLES30.GL_COLOR_BUFFER_BIT)
            }
            GLES30.glClearColor(0f, 0f, 0f, 1f)
        }
        return true
    }

    private fun makeFbo(f: Fbo, w: Int, h: Int, internalFmt: Int, fmt: Int, type: Int, filter: Int): Boolean {
        f.w = w
        f.h = h
        val ids = IntArray(1)
        GLES30.glGenTextures(1, ids, 0)
        f.tex = ids[0]
        GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, f.tex)
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_MIN_FILTER, filter)
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_MAG_FILTER, filter)
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_WRAP_S, GLES30.GL_CLAMP_TO_EDGE)
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_WRAP_T, GLES30.GL_CLAMP_TO_EDGE)
        GLES30.glTexImage2D(GLES30.GL_TEXTURE_2D, 0, internalFmt, w, h, 0, fmt, type, null)
        GLES30.glGenFramebuffers(1, ids, 0)
        f.fbo = ids[0]
        GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, f.fbo)
        GLES30.glFramebufferTexture2D(
            GLES30.GL_FRAMEBUFFER, GLES30.GL_COLOR_ATTACHMENT0, GLES30.GL_TEXTURE_2D, f.tex, 0,
        )
        val ok = GLES30.glCheckFramebufferStatus(GLES30.GL_FRAMEBUFFER) == GLES30.GL_FRAMEBUFFER_COMPLETE
        if (ok) {
            GLES30.glViewport(0, 0, w, h)
            GLES30.glClearColor(0f, 0f, 0f, 1f)
            GLES30.glClear(GLES30.GL_COLOR_BUFFER_BIT)
        }
        return ok
    }

    private fun deleteFbo(f: Fbo) {
        if (f.tex != 0) GLES30.glDeleteTextures(1, intArrayOf(f.tex), 0)
        if (f.fbo != 0) GLES30.glDeleteFramebuffers(1, intArrayOf(f.fbo), 0)
        f.tex = 0
        f.fbo = 0
    }

    private fun bindTarget(f: Fbo) {
        GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, f.fbo)
        GLES30.glViewport(0, 0, f.w, f.h)
    }

    private fun bindTex(unit: Int, tex: Int) {
        GLES30.glActiveTexture(GLES30.GL_TEXTURE0 + unit)
        GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, tex)
    }

    private fun unbindTextures() {
        bindTex(1, 0)
        bindTex(0, 0)
    }

    /** Context loss: GL names are invalid — drop them, never glDelete. */
    private fun forgetAllIds() {
        pSplat = null; pCurl = null; pVort = null; pDiv = null; pPress = null
        pGrad = null; pAdvect = null; pBloomPre = null; pBlur = null; pDisplay = null
        vertShader = 0
        shaderPrepend = ""
        vbo = 0
        for (f in listOf(vel.a, vel.b, dye.a, dye.b, press.a, press.b, curlF, divF, bloomA, bloomB)) {
            f.tex = 0
            f.fbo = 0
        }
        buffersDirty = true
    }

    private fun fail(reason: String) {
        Log.e(TAG, "fluid engine unavailable: $reason")
        unavailable = true
        reportUnavailableOnce()
    }

    private fun reportUnavailableOnce() {
        if (!unavailable || unavailableReported) return
        unavailableReported = true
        onUnavailable?.invoke()
    }

    private fun loadAsset(path: String): String = try {
        context.assets.open(path).bufferedReader().readText()
    } catch (e: Exception) {
        Log.e(TAG, "failed to load asset $path", e)
        ""
    }
}
