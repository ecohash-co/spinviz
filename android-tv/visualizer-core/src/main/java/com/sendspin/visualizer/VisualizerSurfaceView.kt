package com.sendspin.visualizer

import android.content.Context
import android.graphics.Point
import android.opengl.GLSurfaceView
import android.os.Build
import android.util.AttributeSet
import android.util.Log
import android.view.WindowManager
import kotlin.math.min

/**
 * Picks cinematic internal resolution from display size + SoC blob.
 * LOW / HIGH tokens match docs/cinematic-ambient-v2.md.
 */
internal object CinematicResolution {
    // Shared with FluidTier (gen-5 fluid engine) — one SoC token list, two tier maps.
    internal val LOW = arrayOf("mt5895", "mt5893", "mt5891", "s905", "mali-g52")
    internal val HIGH = arrayOf("darcy", "mdarcy", "sif", "tegra", "nvidia shield")

    fun choose(realWidth: Int, realHeight: Int, hardwareBlob: String): Pair<Int, Int> {
        val blob = hardwareBlob.lowercase()
        when {
            LOW.any { blob.contains(it) } -> return 1280 to 720
            HIGH.any { blob.contains(it) } -> {
                val w = if (realWidth > 0) min(realWidth, 3840) else 1920
                val h = if (realHeight > 0) min(realHeight, 2160) else 1080
                return w to h
            }
            realWidth >= 1800 -> return 1920 to 1080
            else -> return 1280 to 720
        }
    }

    fun hardwareBlob(): String {
        val parts = mutableListOf(
            Build.HARDWARE,
            Build.BOARD,
            Build.DEVICE,
            Build.MODEL,
            Build.MANUFACTURER,
            Build.PRODUCT,
        )
        if (Build.VERSION.SDK_INT >= 31) {
            parts += Build.SOC_MODEL
            parts += Build.SOC_MANUFACTURER
        }
        return parts.joinToString(" ")
    }
}

/**
 * GLSurfaceView configured for OpenGL ES 2.0 continuous rendering.
 * Hosts the ShaderRenderer for fullscreen visualization.
 *
 * Internal resolution is SoC-tiered (native pixels on Shield-class, 720p on
 * mt589x / Amlogic / Mali-G52). EGL is RGBA8888 with no depth/stencil.
 */
class VisualizerSurfaceView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null
) : GLSurfaceView(context, attrs) {

    val renderer: ShaderRenderer = ShaderRenderer(context)

    init {
        setEGLContextClientVersion(2)
        // Must precede setRenderer — RGB888 (plus alpha) so bloom has headroom.
        setEGLConfigChooser(8, 8, 8, 8, 0, 0)
        preserveEGLContextOnPause = true
        // Overlay chrome owns the D-pad; a focusable GL view swallows CENTER/arrows.
        isFocusable = false
        isFocusableInTouchMode = false

        val real = realDisplaySize(context)
        val blob = CinematicResolution.hardwareBlob()
        val (w, h) = CinematicResolution.choose(real.x, real.y, blob)
        Log.i(
            TAG,
            "Display realSize=${real.x}x${real.y} blob='$blob' -> internal ${w}x${h}",
        )
        setResolution(w, h)

        setRenderer(renderer)
        renderMode = RENDERMODE_CONTINUOUSLY
    }

    fun setResolution(width: Int, height: Int) {
        holder.setFixedSize(width, height)
        Log.i(TAG, "Render resolution set to ${width}x${height}")
    }

    companion object {
        private const val TAG = "VisualizerSurfaceView"

        @Suppress("DEPRECATION")
        internal fun realDisplaySize(context: Context): Point {
            val size = Point(0, 0)
            try {
                if (Build.VERSION.SDK_INT >= 30) {
                    context.display.getRealSize(size)
                    if (size.x > 0 && size.y > 0) return size
                }
                val wm = context.getSystemService(Context.WINDOW_SERVICE) as? WindowManager
                wm?.defaultDisplay?.getRealSize(size)
            } catch (e: Exception) {
                Log.w(TAG, "Could not read display real size", e)
            }
            return size
        }
    }
}
