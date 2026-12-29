package com.sendspin.visualizer

import android.opengl.GLES20
import android.util.Log

/**
 * Debug-only calibration marker overlay: scissored `glClear` quads drawn into the
 * just-rendered frame (default FBO), no shaders.
 *
 * Layout (spec §4.1 / plan §3.2):
 *  - right 5 % of width, full height — side marker bar (white for the 2-frame hold
 *    on a beat rising edge, dim black otherwise);
 *  - top-left 8 % square — toggles the same white/dim state;
 *  - top-centre stripe of 8 vertical bars — frame index mod 256, MSB left.
 *
 * Small area (≤ ~13 % of the screen), never a full-frame flash. Restores the GL
 * color mask, scissor box and scissor test so the engine's state is untouched.
 *
 * All three Android renderers call [drawIfActive] once at the end of their
 * `onDrawFrame`, so the state machine and overlay live in one place.
 */
object CalibrationOverlay {
    private const val TAG = "Calibration"

    private const val BAR_FRAC = 0.05f
    private const val CORNER_FRAC = 0.08f
    private const val STRIPE_H_FRAC = 0.06f
    private const val STRIPE_W_FRAC = 0.28f
    private const val STRIPE_GAP_FRAC = 0.012f

    /** Side-bar / corner dim level when the marker is off (readable as "off" on camera). */
    private const val DIM = 0.12f

    /**
     * Consume the audio-tap beat edge (if any) and draw the overlay when
     * [CalibrationConfig.active]. The edge is latched by [CalibrationConfig.observeBeat]
     * (Shaders/Fluid) or [CalibrationConfig.noteTap] (projectM) on the audio thread so
     * a beat that decays between two rendered frames is still seen.
     * [presentNowMs] is the monotonic timestamp (`System.nanoTime()`/1e6) taken at the
     * end of the frame — this is `t_present`: when the marker for this frame is submitted
     * to EGL (before the implicit `eglSwapBuffers` at frame end).
     */
    fun drawIfActive(
        state: CalibrationState,
        width: Int,
        height: Int,
        presentNowMs: Double,
    ) {
        if (!CalibrationConfig.active) return
        val frameIndex = ++frameCounter
        val beat = if (CalibrationConfig.consumeTrigger()) 1f else 0f
        val frame = state.update(
            beat = beat,
            frameIndex = frameIndex,
            nowMs = presentNowMs,
            tTapMs = CalibrationConfig.tTapMs,
            audioLatencyMs = Double.NaN,
        ) ?: return
        // Resolve audio-output latency only on an accepted edge (one binder call per click).
        if (frame.logLine != null) {
            val lat = CalibrationConfig.audioLatencyProvider?.invoke() ?: Double.NaN
            CalibrationConfig.audioLatencyMs = lat
            val line = CalibrationState.formatLogLine(
                tTapMs = CalibrationConfig.tTapMs,
                tPresentMs = presentNowMs,
                frame = frameIndex,
                audioLatencyMs = lat,
            )
            Log.i(TAG, line)
        }
        draw(width, height, frame.markerOn, frame.stripe)
    }

    /** Reset per-frame counter when calibration is toggled (called from MainActivity). */
    @Volatile
    private var frameCounter = 0

    fun resetCounter() {
        frameCounter = 0
    }

    /** GL thread only. Draws the marker bar, corner square and 8-bar frame stripe. */
    fun draw(width: Int, height: Int, markerOn: Boolean, stripe: IntArray) {
        if (width <= 0 || height <= 0) return

        val mask = IntArray(4)
        GLES20.glGetIntegerv(GLES20.GL_COLOR_WRITEMASK, mask, 0)
        val scissorBox = IntArray(4)
        GLES20.glGetIntegerv(GLES20.GL_SCISSOR_BOX, scissorBox, 0)
        val clearColor = FloatArray(4)
        GLES20.glGetFloatv(GLES20.GL_COLOR_CLEAR_VALUE, clearColor, 0)
        val scissorWasOn = GLES20.glIsEnabled(GLES20.GL_SCISSOR_TEST)

        GLES20.glColorMask(true, true, true, true)
        GLES20.glEnable(GLES20.GL_SCISSOR_TEST)

        val v = if (markerOn) 1f else DIM
        GLES20.glClearColor(v, v, v, 1f)

        // 1. Right 5 % side marker bar (full height). GL origin is bottom-left.
        val barW = (width * BAR_FRAC).toInt().coerceAtLeast(1)
        clearRect(width - barW, 0, barW, height)

        // 2. Top-left 8 % square.
        val corner = (minOf(width, height) * CORNER_FRAC).toInt().coerceAtLeast(1)
        clearRect(0, height - corner, corner, corner)

        // 3. Frame counter stripe, top-centre, 8 bars MSB left. Always white bars on a
        // black backing so the 8-bit index is unambiguous regardless of scene content.
        val stripeW = (width * STRIPE_W_FRAC).toInt().coerceAtLeast(8)
        val stripeH = (height * STRIPE_H_FRAC).toInt().coerceAtLeast(1)
        val x0 = (width - stripeW) / 2
        val y0 = height - stripeH
        GLES20.glClearColor(0f, 0f, 0f, 1f)
        clearRect(x0, y0, stripeW, stripeH)
        GLES20.glClearColor(1f, 1f, 1f, 1f)

        val gap = (width * STRIPE_GAP_FRAC).toInt().coerceAtLeast(1)
        // 8 bars + 7 gaps spread across stripeW; derive bar width from the slack.
        val inner = (stripeW - 2 * gap).coerceAtLeast(8)
        val barPitch = inner / 8
        val bitW = (barPitch - gap).coerceAtLeast(1)
        val startX = x0 + gap + ((inner - (barPitch * 8 - gap)) / 2)
        for (i in 0 until 8) {
            if (i < stripe.size && stripe[i] != 0) {
                clearRect(startX + i * barPitch, y0 + gap, bitW, (stripeH - 2 * gap).coerceAtLeast(1))
            }
        }

        // Restore state.
        GLES20.glClearColor(clearColor[0], clearColor[1], clearColor[2], clearColor[3])
        if (!scissorWasOn) GLES20.glDisable(GLES20.GL_SCISSOR_TEST)
        GLES20.glScissor(scissorBox[0], scissorBox[1], scissorBox[2], scissorBox[3])
        GLES20.glColorMask(mask[0] != 0, mask[1] != 0, mask[2] != 0, mask[3] != 0)
    }

    private fun clearRect(x: Int, y: Int, w: Int, h: Int) {
        GLES20.glScissor(x, y, w, h)
        GLES20.glClear(GLES20.GL_COLOR_BUFFER_BIT)
    }
}
