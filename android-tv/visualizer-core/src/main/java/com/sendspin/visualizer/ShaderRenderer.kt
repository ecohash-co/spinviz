package com.sendspin.visualizer

import android.content.Context
import android.opengl.GLES20
import android.opengl.GLSurfaceView
import android.util.Log
import com.sendspin.logging.FrameStats
import com.sendspin.logging.SpinLog
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.FloatBuffer
import javax.microedition.khronos.egl.EGLConfig
import javax.microedition.khronos.opengles.GL10

/**
 * OpenGL ES 2.0 fullscreen quad renderer that compiles and runs GLSL fragment shaders
 * with audio-reactive uniforms. Uploads FFT and waveform data as 1D textures.
 *
 * When post programs + FBOs are ready, the scene is drawn offscreen and bloom /
 * temporal feedback run through [ShaderPost]. Compile or FBO failure falls back
 * to drawing the scene on the EGL surface (v1).
 */
class ShaderRenderer(private val context: Context) : GLSurfaceView.Renderer {

    companion object {
        private const val TAG = "ShaderRenderer"

        // Lerp rate per frame at 60fps: ~0.12 means ~90% settled in 18 frames (~300ms)
        private const val SMOOTH_RATE = 0.12f
        // Beat lerps faster so pulses are still crisp; time-based, 0.25 at the 30 fps
        // anchor (see BeatDetector.beatSmoothAlpha), so the tail length is refresh-independent.

        // Fullscreen quad (two triangles, CCW)
        private val QUAD_VERTICES = floatArrayOf(
            -1f, -1f,  // bottom-left
             1f, -1f,  // bottom-right
            -1f,  1f,  // top-left
             1f,  1f,  // top-right
        )

        private val QUAD_UVS = floatArrayOf(
            0f, 0f,
            1f, 0f,
            0f, 1f,
            1f, 1f,
        )
    }

    // GL state
    private var program = 0
    private var vertexBuffer: FloatBuffer? = null
    private var uvBuffer: FloatBuffer? = null
    private var fftTexture = 0
    private var waveformTexture = 0
    private var startTimeNanos = System.nanoTime()
    private var lastFrameNanos = startTimeNanos
    private val post = ShaderPost()
    private val perf = FrameStats(budgetMs = 1000.0 / 60.0)

    // Reused upload buffer for uploadFloatTexture — sized for the largest
    // texture (waveform, 1024). Preallocated so we stop allocating two direct
    // ByteBuffers per frame (~120/s). GL-thread only, so reuse is safe.
    private val texUploadBuffer =
        ByteBuffer.allocateDirect(1024).order(ByteOrder.nativeOrder())

    // Uniform locations
    private var uTimeLoc = -1
    private var uBassLoc = -1
    private var uMidLoc = -1
    private var uTrebleLoc = -1
    private var uEnergyLoc = -1
    private var uBeatLoc = -1
    private var uTempoLoc = -1
    private var uSlowEnergyLoc = -1
    private var uPhraseLoc = -1
    private var uResolutionLoc = -1
    private var uFftLoc = -1
    private var uWaveformLoc = -1

    // Attribute locations
    private var aPositionLoc = -1
    private var aUvLoc = -1

    // Viewport
    private var viewportWidth = 1920
    private var viewportHeight = 1080

    // Audio data (set from audio thread via volatile)
    @Volatile
    var audioUniforms: AudioUniforms = AudioUniforms()

    // Per-frame smoothed values — lerped toward audioUniforms each render frame
    // This eliminates the jittery/stepped look from FFT updates at ~48Hz
    private var smoothBass = 0f
    private var smoothMid = 0f
    private var smoothTreble = 0f
    private var smoothEnergy = 0f
    private var smoothBeat = 0f
    private var smoothTempo = 0f
    private var smoothSlowEnergy = 0f
    private var smoothPhrase = 0f
    // Shader source (swappable)
    @Volatile
    private var pendingFragmentSource: String? = null
    @Volatile
    private var pendingFilename: String? = null
    @Volatile
    private var pendingClearPrev = false
    private var currentFragmentSource: String = ""
    private var currentFilename: String = ""
    private var vertexSource: String = ""
    private var bloomAmount = 0.5f
    private var feedbackAmount = 0.1f

    /** Comfort post multipliers (defaults identity; set from the host on pref change). */
    @Volatile private var comfortBloomScale = 1f
    @Volatile private var comfortFeedbackScale = 1f

    /** Debug-only latency calibration: overlay state (no-op unless CalibrationConfig.active). */
    private val calibration = CalibrationState { CalibrationConfig.active }

    /** Apply comfort post scales; 1.0/1.0 reproduces the default look exactly. */
    fun setComfort(comfort: ComfortSettings) {
        comfortBloomScale = comfort.bloomScale
        comfortFeedbackScale = comfort.feedbackScale
    }

    // Preset manager reference for loading shaders from assets
    var presetManager: ShaderPresetManager? = null

    fun setShaderSource(vertexSrc: String, fragmentSrc: String) {
        vertexSource = vertexSrc
        pendingFragmentSource = fragmentSrc
    }

    override fun onSurfaceCreated(gl: GL10?, config: EGLConfig?) {
        // EGL context (re)created — previous names are invalid.
        program = 0
        fftTexture = 0
        waveformTexture = 0
        post.forgetAllIds()

        GLES20.glClearColor(0f, 0f, 0f, 1f)
        GLES20.glDisable(GLES20.GL_DEPTH_TEST)

        // Create vertex buffers
        vertexBuffer = ByteBuffer.allocateDirect(QUAD_VERTICES.size * 4)
            .order(ByteOrder.nativeOrder())
            .asFloatBuffer()
            .put(QUAD_VERTICES)
            .also { it.position(0) }

        uvBuffer = ByteBuffer.allocateDirect(QUAD_UVS.size * 4)
            .order(ByteOrder.nativeOrder())
            .asFloatBuffer()
            .put(QUAD_UVS)
            .also { it.position(0) }

        // Create textures for FFT and waveform
        val texIds = IntArray(2)
        GLES20.glGenTextures(2, texIds, 0)
        fftTexture = texIds[0]
        waveformTexture = texIds[1]

        setupTexture(fftTexture, 512)
        setupTexture(waveformTexture, 1024)

        // Load default shader if vertex source not yet set
        if (vertexSource.isEmpty()) {
            vertexSource = loadAsset("shaders/vertex_quad.glsl")
        }
        if (pendingFragmentSource == null && currentFragmentSource.isEmpty()) {
            // Default fallback must exist in the CURRENT shader set — this pointed
            // at gradient_flow.glsl after the v2 curation deleted it (dangling
            // default = black first frame). Keep in sync with ShaderPresetManager.
            pendingFragmentSource = loadAsset("shaders/aurora_sea.glsl")
            pendingFilename = "aurora_sea.glsl"
        } else if (pendingFragmentSource == null && currentFragmentSource.isNotEmpty()) {
            pendingFragmentSource = currentFragmentSource
            pendingFilename = currentFilename.ifEmpty { null }
        }

        post.compile(vertexSource, ::loadAsset)

        startTimeNanos = System.nanoTime()
        lastFrameNanos = startTimeNanos
        perf.reset()
    }

    override fun onSurfaceChanged(gl: GL10?, width: Int, height: Int) {
        viewportWidth = width
        viewportHeight = height
        if (!post.allocate(width, height)) {
            Log.e(TAG, "post FBO allocate failed ${width}x${height} — scene will draw direct")
        }
        GLES20.glViewport(0, 0, width, height)
    }

    override fun onDrawFrame(gl: GL10?) {
        // GLSurfaceView's FBO is not always 0 — capture before we rebind.
        val defaultFbo = IntArray(1)
        GLES20.glGetIntegerv(GLES20.GL_FRAMEBUFFER_BINDING, defaultFbo, 0)

        // Check for shader swap
        val newFrag = pendingFragmentSource
        if (newFrag != null) {
            pendingFragmentSource = null
            val filename = pendingFilename
            pendingFilename = null
            compileAndLink(vertexSource, newFrag)
            if (program != 0) {
                if (filename != null) {
                    currentFilename = filename
                    applyPostAmounts(filename)
                }
                pendingClearPrev = true
            }
        }

        if (pendingClearPrev) {
            pendingClearPrev = false
            post.clearPrev()
        }

        if (program == 0) {
            GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, defaultFbo[0])
            GLES20.glViewport(0, 0, viewportWidth, viewportHeight)
            GLES20.glClear(GLES20.GL_COLOR_BUFFER_BIT)
            return
        }

        val elapsed = (System.nanoTime() - startTimeNanos) / 1_000_000_000f
        val usePost = post.ready
        if (usePost) {
            post.bindSceneTarget()
        } else {
            GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, defaultFbo[0])
            GLES20.glViewport(0, 0, viewportWidth, viewportHeight)
        }

        GLES20.glClear(GLES20.GL_COLOR_BUFFER_BIT)
        drawScenePass(elapsed)

        if (usePost) {
            unbindAudioTextures()
            val vb = vertexBuffer
            val uv = uvBuffer
            if (vb == null || uv == null) {
                GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, defaultFbo[0])
                GLES20.glViewport(0, 0, viewportWidth, viewportHeight)
                return
            }
            val ok = post.compositeAndPresent(
                bloomAmount = bloomAmount * comfortBloomScale,
                feedbackAmount = feedbackAmount * comfortFeedbackScale,
                time = elapsed,
                defaultFbo = defaultFbo[0],
                vertexBuffer = vb,
                uvBuffer = uv,
            )
            if (!ok) {
                Log.e(TAG, "post present failed — copying scene to default FBO")
                post.presentScene(defaultFbo[0], vb, uv)
            }
        }

        // 5 s frame-time histogram (docs/BLACK-SCREEN-TRIAGE-2026-12-28.md §5).
        // Wall time between onDrawFrame entries: includes vsync wait + submit.
        val snap = perf.onFrame(System.nanoTime() / 1_000_000.0)
        if (snap != null) {
            SpinLog.i(
                FrameStats.TAG,
                snap.line(
                    engine = "glsl",
                    scene = FrameStats.sanitizeScene(currentFilename.ifEmpty { "none" }),
                    drawable = "${viewportWidth}x$viewportHeight",
                    post = usePost,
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

    private fun drawScenePass(elapsed: Float) {
        GLES20.glUseProgram(program)

        if (uTimeLoc >= 0) GLES20.glUniform1f(uTimeLoc, elapsed)

        // Lerp audio uniforms toward target values for butter-smooth rendering
        val au = audioUniforms
        smoothBass += (au.bass - smoothBass) * SMOOTH_RATE
        smoothMid += (au.mid - smoothMid) * SMOOTH_RATE
        smoothTreble += (au.treble - smoothTreble) * SMOOTH_RATE
        smoothEnergy += (au.energy - smoothEnergy) * SMOOTH_RATE
        val nowNanos = System.nanoTime()
        val frameDt = ((nowNanos - lastFrameNanos) / 1_000_000_000f)
            .coerceIn(0f, BeatDetector.MAX_DECAY_DT)
        lastFrameNanos = nowNanos
        // au.beat is already comfort-amplitude-scaled; the beat-amp scale is applied
        // in the analyzer so the lerp stays in the capped range.
        smoothBeat += (au.beat - smoothBeat) * BeatDetector.beatSmoothAlpha(frameDt)
        smoothTempo += (au.tempo - smoothTempo) * SMOOTH_RATE
        smoothSlowEnergy += (au.slowEnergy - smoothSlowEnergy) * SMOOTH_RATE
        smoothPhrase += (au.phrase - smoothPhrase) * SMOOTH_RATE

        if (uBassLoc >= 0) GLES20.glUniform1f(uBassLoc, smoothBass)
        if (uMidLoc >= 0) GLES20.glUniform1f(uMidLoc, smoothMid)
        if (uTrebleLoc >= 0) GLES20.glUniform1f(uTrebleLoc, smoothTreble)
        if (uEnergyLoc >= 0) GLES20.glUniform1f(uEnergyLoc, smoothEnergy)
        if (uBeatLoc >= 0) GLES20.glUniform1f(uBeatLoc, smoothBeat)
        if (uTempoLoc >= 0) GLES20.glUniform1f(uTempoLoc, smoothTempo)
        if (uSlowEnergyLoc >= 0) GLES20.glUniform1f(uSlowEnergyLoc, smoothSlowEnergy)
        if (uPhraseLoc >= 0) GLES20.glUniform1f(uPhraseLoc, smoothPhrase)

        if (uResolutionLoc >= 0) {
            GLES20.glUniform2f(uResolutionLoc, viewportWidth.toFloat(), viewportHeight.toFloat())
        }

        // Upload FFT texture — scene pass only
        if (uFftLoc >= 0) {
            GLES20.glActiveTexture(GLES20.GL_TEXTURE0)
            GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, fftTexture)
            uploadFloatTexture(au.fftMagnitudes, 512)
            GLES20.glUniform1i(uFftLoc, 0)
        }

        // Upload waveform texture (bipolar: PCM is -1..1, map to 0..1)
        if (uWaveformLoc >= 0) {
            GLES20.glActiveTexture(GLES20.GL_TEXTURE1)
            GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, waveformTexture)
            uploadFloatTexture(au.waveform, 1024, bipolar = true)
            GLES20.glUniform1i(uWaveformLoc, 1)
        }

        val vb = vertexBuffer
        val uv = uvBuffer
        if (aPositionLoc >= 0 && vb != null) {
            vb.position(0)
            GLES20.glEnableVertexAttribArray(aPositionLoc)
            GLES20.glVertexAttribPointer(aPositionLoc, 2, GLES20.GL_FLOAT, false, 0, vb)
        }
        if (aUvLoc >= 0 && uv != null) {
            uv.position(0)
            GLES20.glEnableVertexAttribArray(aUvLoc)
            GLES20.glVertexAttribPointer(aUvLoc, 2, GLES20.GL_FLOAT, false, 0, uv)
        }

        GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4)

        if (aPositionLoc >= 0) GLES20.glDisableVertexAttribArray(aPositionLoc)
        if (aUvLoc >= 0) GLES20.glDisableVertexAttribArray(aUvLoc)
    }

    private fun unbindAudioTextures() {
        GLES20.glActiveTexture(GLES20.GL_TEXTURE0)
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, 0)
        GLES20.glActiveTexture(GLES20.GL_TEXTURE1)
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, 0)
    }

    private fun applyPostAmounts(filename: String) {
        val fromManager = presetManager?.findByFilename(filename)
        if (fromManager != null) {
            bloomAmount = fromManager.bloomAmount
            feedbackAmount = fromManager.feedbackAmount
        } else {
            val (bloom, feedback) = ShaderPresetManager.amountsFor(filename)
            bloomAmount = bloom
            feedbackAmount = feedback
        }
    }

    private fun compileAndLink(vertexSrc: String, fragmentSrc: String) {
        // Delete old program
        if (program != 0) {
            GLES20.glDeleteProgram(program)
            program = 0
        }

        val vs = compileShader(GLES20.GL_VERTEX_SHADER, vertexSrc)
        if (vs == 0) return

        val fs = compileShader(GLES20.GL_FRAGMENT_SHADER, fragmentSrc)
        if (fs == 0) {
            GLES20.glDeleteShader(vs)
            return
        }

        val prog = GLES20.glCreateProgram()
        GLES20.glAttachShader(prog, vs)
        GLES20.glAttachShader(prog, fs)
        GLES20.glLinkProgram(prog)

        val linkStatus = IntArray(1)
        GLES20.glGetProgramiv(prog, GLES20.GL_LINK_STATUS, linkStatus, 0)
        if (linkStatus[0] == 0) {
            Log.e(TAG, "Shader link failed: ${GLES20.glGetProgramInfoLog(prog)}")
            GLES20.glDeleteProgram(prog)
            GLES20.glDeleteShader(vs)
            GLES20.glDeleteShader(fs)
            return
        }

        // Shaders attached to program, can flag for deletion
        GLES20.glDeleteShader(vs)
        GLES20.glDeleteShader(fs)

        program = prog
        currentFragmentSource = fragmentSrc

        // Cache uniform locations
        uTimeLoc = GLES20.glGetUniformLocation(prog, "u_time")
        uBassLoc = GLES20.glGetUniformLocation(prog, "u_bass")
        uMidLoc = GLES20.glGetUniformLocation(prog, "u_mid")
        uTrebleLoc = GLES20.glGetUniformLocation(prog, "u_treble")
        uEnergyLoc = GLES20.glGetUniformLocation(prog, "u_energy")
        uBeatLoc = GLES20.glGetUniformLocation(prog, "u_beat")
        uTempoLoc = GLES20.glGetUniformLocation(prog, "u_tempo")
        uSlowEnergyLoc = GLES20.glGetUniformLocation(prog, "u_slowEnergy")
        uPhraseLoc = GLES20.glGetUniformLocation(prog, "u_phrase")
        uResolutionLoc = GLES20.glGetUniformLocation(prog, "u_resolution")
        uFftLoc = GLES20.glGetUniformLocation(prog, "u_fft")
        uWaveformLoc = GLES20.glGetUniformLocation(prog, "u_waveform")

        // Cache attribute locations
        aPositionLoc = GLES20.glGetAttribLocation(prog, "a_position")
        aUvLoc = GLES20.glGetAttribLocation(prog, "a_uv")

        Log.i(TAG, "Shader compiled and linked successfully")
    }

    private fun compileShader(type: Int, source: String): Int {
        val shader = GLES20.glCreateShader(type)
        GLES20.glShaderSource(shader, source)
        GLES20.glCompileShader(shader)

        val status = IntArray(1)
        GLES20.glGetShaderiv(shader, GLES20.GL_COMPILE_STATUS, status, 0)
        if (status[0] == 0) {
            val typeName = if (type == GLES20.GL_VERTEX_SHADER) "vertex" else "fragment"
            Log.e(TAG, "Compile $typeName shader failed: ${GLES20.glGetShaderInfoLog(shader)}")
            GLES20.glDeleteShader(shader)
            return 0
        }
        return shader
    }

    private fun setupTexture(texId: Int, width: Int) {
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, texId)
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_LINEAR)
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_LINEAR)
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_S, GLES20.GL_CLAMP_TO_EDGE)
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_T, GLES20.GL_CLAMP_TO_EDGE)

        // Initialize with empty data
        // ES 2.0 doesn't support float textures directly, use LUMINANCE + UNSIGNED_BYTE
        val bytes = ByteBuffer.allocateDirect(width).order(ByteOrder.nativeOrder())
        GLES20.glTexImage2D(
            GLES20.GL_TEXTURE_2D, 0, GLES20.GL_LUMINANCE,
            width, 1, 0, GLES20.GL_LUMINANCE, GLES20.GL_UNSIGNED_BYTE, bytes
        )
    }

    private fun uploadFloatTexture(data: FloatArray, width: Int, bipolar: Boolean = false) {
        // Convert float to unsigned byte for ES 2.0 compatibility
        // bipolar=true maps -1..1 → 0..1 (for waveform data), false maps 0..1 directly (for FFT)
        val bytes = texUploadBuffer
        bytes.clear()
        for (i in 0 until width.coerceAtMost(data.size)) {
            val value = if (bipolar) {
                ((data[i] + 1f) * 0.5f).coerceIn(0f, 1f)
            } else {
                data[i].coerceIn(0f, 1f)
            }
            bytes.put((value * 255f).toInt().toByte())
        }
        // Pad remaining if data is shorter
        for (i in data.size until width) {
            bytes.put(0)
        }
        bytes.position(0)

        GLES20.glTexSubImage2D(
            GLES20.GL_TEXTURE_2D, 0, 0, 0,
            width, 1, GLES20.GL_LUMINANCE, GLES20.GL_UNSIGNED_BYTE, bytes
        )
    }

    private fun loadAsset(path: String): String {
        return try {
            context.assets.open(path).bufferedReader().readText()
        } catch (e: Exception) {
            Log.e(TAG, "Failed to load asset: $path", e)
            ""
        }
    }

    /**
     * Load a shader preset by filename from assets/shaders/.
     * Call from any thread - will compile on next GL frame.
     * Clears temporal-feedback textures so the previous world does not ghost.
     */
    fun loadPreset(filename: String) {
        val source = loadAsset("shaders/$filename")
        if (source.isNotEmpty()) {
            pendingFragmentSource = source
            pendingFilename = filename
            Log.i(TAG, "Queued shader: $filename")
        } else {
            Log.e(TAG, "Empty or missing shader: $filename")
        }
    }
}
