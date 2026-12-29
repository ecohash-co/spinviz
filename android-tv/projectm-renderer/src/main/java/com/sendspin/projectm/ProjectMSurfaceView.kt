package com.sendspin.projectm

import android.content.Context
import android.opengl.GLSurfaceView
import android.util.Log

class ProjectMSurfaceView(
    context: Context,
    private val profile: HardwareProfile,
) : GLSurfaceView(context) {

    companion object {
        private const val TAG = "ProjectMSurfaceView"
    }

    val renderer: ProjectMRenderer

    init {
        setEGLContextClientVersion(3)
        preserveEGLContextOnPause = true
        // Overlay chrome owns the D-pad; a focusable GL view swallows CENTER/arrows.
        isFocusable = false
        isFocusableInTouchMode = false

        // Always pin the EGL buffer to the profile size. On a 4K BRAVIA,
        // skipping this for a 1080p profile lets GLSurfaceView allocate a
        // 3840×2160 surface — Mali-G52 cannot hold that. The compositor
        // upscales 1080p → panel; that is the intended path.
        holder.setFixedSize(profile.renderWidth, profile.renderHeight)
        Log.i(TAG, "Fixed size: ${profile.renderWidth}x${profile.renderHeight} " +
                "(tier=${profile.tier.displayName})")

        renderer = ProjectMRenderer(profile)
        setRenderer(renderer)
        renderMode = RENDERMODE_CONTINUOUSLY
    }
}
