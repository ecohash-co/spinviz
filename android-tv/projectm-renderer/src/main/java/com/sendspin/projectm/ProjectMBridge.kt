package com.sendspin.projectm

import android.util.Log

class ProjectMBridge {

    companion object {
        private const val TAG = "ProjectMBridge"

        init {
            try {
                System.loadLibrary("projectM-4")
                System.loadLibrary("projectM-4-playlist")
                System.loadLibrary("projectm-bridge")
                Log.i(TAG, "Native libraries loaded successfully")
            } catch (e: UnsatisfiedLinkError) {
                Log.e(TAG, "Failed to load native libraries", e)
                throw e
            }
        }
    }

    // --- Core lifecycle ---
    external fun nativeCreate(): Long
    external fun nativeDestroy(handle: Long)

    // --- Rendering ---
    external fun nativeSetWindowSize(handle: Long, width: Int, height: Int)
    external fun nativeRenderFrame(handle: Long)

    // --- Audio ---
    external fun nativeAddPcmInt16(handle: Long, samples: ShortArray, count: Int, channels: Int)

    // --- Parameters ---
    external fun nativeSetPresetDuration(handle: Long, seconds: Double)
    external fun nativeSetSoftCutDuration(handle: Long, seconds: Double)
    external fun nativeSetHardCutEnabled(handle: Long, enabled: Boolean)
    external fun nativeSetBeatSensitivity(handle: Long, sensitivity: Float)
    external fun nativeSetMeshSize(handle: Long, width: Int, height: Int)
    external fun nativeSetFps(handle: Long, fps: Int)
    external fun nativeSetPresetLocked(handle: Long, locked: Boolean)

    /**
     * Tell libprojectM where to look for referenced texture files (e.g. a
     * preset's `tex2D(sampler_worms, ...)` call). Must be called after
     * [nativeCreate]. Paths are searched in order; unresolved textures fall
     * back to a built-in noise sampler.
     */
    external fun nativeSetTextureSearchPaths(handle: Long, paths: Array<String>)

    // --- Library-wide log bridge (no handle; global to libprojectM) ---
    /**
     * Install a process-wide log callback so libprojectM warnings + errors
     * are surfaced to Android logcat under tag "ProjectMLib" AND buffered
     * in-process for per-preset retrieval via [nativeDrainLogs].
     *
     * [minLevel] uses libprojectM's scale: 1=TRACE, 2=DEBUG, 3=INFO, 4=WARN,
     * 5=ERROR, 6=FATAL. Use 4 (WARN) for capture runs — we want compile
     * failures but not routine info chatter.
     */
    external fun nativeInstallLogCallback(minLevel: Int)

    /**
     * Drain the in-process buffer of WARN+ messages emitted since the last
     * drain. Each entry formatted as "LEVEL: message". Empty array if none.
     */
    external fun nativeDrainLogs(): Array<String>

    /** libprojectM's compiled-in version string, e.g. "4.1.1". */
    external fun nativeGetProjectMVersion(): String

    // --- Playlist ---
    external fun nativePlaylistCreate(pmHandle: Long): Long
    external fun nativePlaylistDestroy(plHandle: Long)
    external fun nativePlaylistAddPath(plHandle: Long, path: String, recurse: Boolean, allowDupes: Boolean): Int
    external fun nativePlaylistClear(plHandle: Long)
    external fun nativePlaylistSetShuffle(plHandle: Long, shuffle: Boolean)
    external fun nativePlaylistNext(plHandle: Long, hardCut: Boolean): Int
    external fun nativePlaylistPrevious(plHandle: Long, hardCut: Boolean): Int
    external fun nativePlaylistSize(plHandle: Long): Int
    external fun nativePlaylistGetPosition(plHandle: Long): Int
    external fun nativePlaylistSetPosition(plHandle: Long, position: Int, hardCut: Boolean): Int
    external fun nativePlaylistGetItem(plHandle: Long, index: Int): String?

    /**
     * Remove the playlist item at [index] (projectm_playlist_remove_preset).
     * Returns false if the index was out of range. Used by the runtime
     * dead-preset filter to strip blacklisted entries after a directory load.
     */
    external fun nativePlaylistRemove(plHandle: Long, index: Int): Boolean
}
