package com.sendspin.visualizer.fluid

import android.opengl.GLES30
import android.util.Log

/**
 * Texture-format capability ladder for the fluid sim (design §2.3), probed
 * with a REAL 4x4 FBO-completeness check per internal format — the extension
 * string alone is never trusted (Mali drivers have shipped strings for
 * formats that then fail attachment).
 *
 * Must run on the GL thread with a current ES 3.0 context.
 */
object FluidCapabilities {

    private const val TAG = "FluidCapabilities"

    enum class Rung(val label: String, val packed: Boolean) {
        /** EXT_color_buffer_float verified: RG16F vel, R16F scalars, RGBA16F dye. */
        F16("f16", packed = false),

        /** Half-float renderable only: ALL buffers RGBA16F (G52 worst case). */
        HALF("half", packed = false),

        /** RGBA8 packed fallback (FLUID_FMT_RGBA8 shader define). */
        RGBA8("rgba8", packed = true),
    }

    /** Format triple per buffer role for a rung. */
    data class Formats(
        val velInternal: Int, val velFormat: Int,
        val sclInternal: Int, val sclFormat: Int,
        val dyeInternal: Int, val dyeFormat: Int,
        val type: Int,
    )

    fun formats(rung: Rung): Formats = when (rung) {
        Rung.F16 -> Formats(
            GLES30.GL_RG16F, GLES30.GL_RG,
            GLES30.GL_R16F, GLES30.GL_RED,
            GLES30.GL_RGBA16F, GLES30.GL_RGBA,
            GLES30.GL_HALF_FLOAT,
        )
        Rung.HALF -> Formats(
            GLES30.GL_RGBA16F, GLES30.GL_RGBA,
            GLES30.GL_RGBA16F, GLES30.GL_RGBA,
            GLES30.GL_RGBA16F, GLES30.GL_RGBA,
            GLES30.GL_HALF_FLOAT,
        )
        Rung.RGBA8 -> Formats(
            GLES30.GL_RGBA8, GLES30.GL_RGBA,
            GLES30.GL_RGBA8, GLES30.GL_RGBA,
            GLES30.GL_RGBA8, GLES30.GL_RGBA,
            GLES30.GL_UNSIGNED_BYTE,
        )
    }

    /**
     * Walk the ladder; null means no rung is renderable and the engine must
     * report unavailable (host falls back to the cinematic scenes — never a
     * crash, never a black screen).
     */
    fun probe(): Rung? {
        val rung = when {
            probeRenderable(GLES30.GL_RG16F, GLES30.GL_RG, GLES30.GL_HALF_FLOAT) &&
                probeRenderable(GLES30.GL_R16F, GLES30.GL_RED, GLES30.GL_HALF_FLOAT) &&
                probeRenderable(GLES30.GL_RGBA16F, GLES30.GL_RGBA, GLES30.GL_HALF_FLOAT) -> Rung.F16
            probeRenderable(GLES30.GL_RGBA16F, GLES30.GL_RGBA, GLES30.GL_HALF_FLOAT) -> Rung.HALF
            probeRenderable(GLES30.GL_RGBA8, GLES30.GL_RGBA, GLES30.GL_UNSIGNED_BYTE) -> Rung.RGBA8
            else -> null
        }
        Log.i(TAG, "format rung probe -> ${rung?.label ?: "UNAVAILABLE"}")
        return rung
    }

    /** 4x4 texture + FBO attach + completeness + error-flag check. */
    internal fun probeRenderable(internalFormat: Int, format: Int, type: Int): Boolean {
        @Suppress("ControlFlowWithEmptyBody")
        while (GLES30.glGetError() != GLES30.GL_NO_ERROR) {
        }
        val tex = IntArray(1)
        val fbo = IntArray(1)
        GLES30.glGenTextures(1, tex, 0)
        GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, tex[0])
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_MIN_FILTER, GLES30.GL_NEAREST)
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_MAG_FILTER, GLES30.GL_NEAREST)
        GLES30.glTexImage2D(GLES30.GL_TEXTURE_2D, 0, internalFormat, 4, 4, 0, format, type, null)
        GLES30.glGenFramebuffers(1, fbo, 0)
        GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, fbo[0])
        GLES30.glFramebufferTexture2D(
            GLES30.GL_FRAMEBUFFER, GLES30.GL_COLOR_ATTACHMENT0, GLES30.GL_TEXTURE_2D, tex[0], 0,
        )
        var ok = GLES30.glCheckFramebufferStatus(GLES30.GL_FRAMEBUFFER) == GLES30.GL_FRAMEBUFFER_COMPLETE
        if (GLES30.glGetError() != GLES30.GL_NO_ERROR) ok = false
        GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, 0)
        GLES30.glDeleteFramebuffers(1, fbo, 0)
        GLES30.glDeleteTextures(1, tex, 0)
        return ok
    }
}
