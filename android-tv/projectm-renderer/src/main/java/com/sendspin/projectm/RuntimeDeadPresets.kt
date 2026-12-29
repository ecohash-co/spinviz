package com.sendspin.projectm

import android.content.Context
import android.util.Log
import com.sendspin.visualizer.PresetExcludeList
import java.io.File

/**
 * Persistent store for presets the runtime black-frame detector has confirmed
 * dead on THIS device (see [com.sendspin.visualizer.BlackFrameDetector] and
 * `ProjectMRenderer.maybeDetectDeadPreset`).
 *
 * Complements the bundled `assets/dead_presets.txt` exclude list (which ships
 * empty until a device capture run regenerates the authoritative list): every
 * TV converges on its own blacklist simply by shuffling — a dead preset is
 * skipped ~7 s after it appears and never loads again.
 *
 * Ids use the same `category/stem` format as the bundled list (see
 * [PresetExcludeList]). Consumers:
 *  - `ProjectMRenderer` filters freshly-loaded playlists against [ids].
 *  - `PresetExtractor` unions this file with the bundled list so re-extraction
 *    after a VERSION bump prunes runtime-discovered dead presets from disk.
 *
 * The file lives in [Context.getFilesDir] (NOT cacheDir — must survive cache
 * pressure, unlike the re-extractable preset files themselves).
 */
class RuntimeDeadPresets(context: Context) {

    companion object {
        private const val TAG = "RuntimeDeadPresets"
        const val FILE_NAME = "runtime_dead_presets.txt"

        /** The backing file, exposed so [PresetExtractor] can union it. */
        fun file(context: Context): File = File(context.filesDir, FILE_NAME)
    }

    private val file = file(context)
    private val writeLock = Any()

    /** Immutable snapshot of the normalized dead-preset ids. */
    @Volatile
    var ids: Set<String> = load()
        private set

    private fun load(): Set<String> {
        if (!file.exists()) return emptySet()
        return try {
            PresetExcludeList.parse(file.readText()).also {
                if (it.isNotEmpty()) Log.i(TAG, "Loaded ${it.size} runtime-blacklisted presets")
            }
        } catch (e: Exception) {
            Log.w(TAG, "Failed to read $FILE_NAME — starting empty", e)
            emptySet()
        }
    }

    /**
     * Record a newly-confirmed dead preset. Appends to the on-disk file and
     * updates [ids]. Returns the updated snapshot. Safe to call from any
     * thread; no-op if already recorded.
     */
    fun record(id: String): Set<String> {
        val normalized = PresetExcludeList.normalize(id)
        if (normalized.isEmpty()) return ids
        synchronized(writeLock) {
            if (normalized in ids) return ids
            ids = ids + normalized
            try {
                file.appendText(normalized + "\n")
            } catch (e: Exception) {
                Log.w(TAG, "Failed to persist dead preset '$normalized'", e)
            }
            Log.i(TAG, "Blacklisted dead preset: $normalized (${ids.size} total)")
            return ids
        }
    }
}
