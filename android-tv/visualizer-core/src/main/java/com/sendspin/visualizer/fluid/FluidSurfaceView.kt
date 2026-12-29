package com.sendspin.visualizer.fluid

import android.content.Context
import android.opengl.GLSurfaceView
import android.util.Log
import com.sendspin.visualizer.VisualizerSurfaceView

/**
 * GLSurfaceView host for the fluid engine — the ES 3.0 sibling of
 * [VisualizerSurfaceView] (design §5.1): RGBA8888 EGL config, EGL context
 * preserved on pause, not focusable (overlay chrome owns the D-pad), and
 * `holder.setFixedSize` from the fluid tier table (LOW = 1280x720 exactly
 * as the cinematic engine on those boxes).
 */
class FluidSurfaceView(
    context: Context,
    tierName: String,
    /** Material to render; Aurora is the canonical engine. */
    material: FluidMaterial = FluidMaterials.aurora,
) : GLSurfaceView(context) {

    val renderer: FluidRenderer

    init {
        setEGLContextClientVersion(3)
        // Must precede setRenderer — RGB888 (plus alpha), no depth/stencil.
        setEGLConfigChooser(8, 8, 8, 8, 0, 0)
        preserveEGLContextOnPause = true
        isFocusable = false
        isFocusableInTouchMode = false

        val real = VisualizerSurfaceView.realDisplaySize(context)
        val (w, h) = FluidTier.drawableSize(tierName, real.x, real.y)
        holder.setFixedSize(w, h)
        val tier = FluidTier.spec(tierName)
        Log.i(TAG, "tier=$tierName material=${material.id} drawable=${w}x$h (real=${real.x}x${real.y})")

        renderer = FluidRenderer(context, tier, material)
        setRenderer(renderer)
        renderMode = RENDERMODE_CONTINUOUSLY
    }

    companion object {
        private const val TAG = "FluidSurfaceView"
    }
}
