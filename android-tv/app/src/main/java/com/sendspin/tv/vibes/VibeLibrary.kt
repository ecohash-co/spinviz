package com.sendspin.tv.vibes

import android.content.Context
import com.sendspin.logging.SpinLog
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

/**
 * In-memory view of the curated vibe library produced by
 * `tools/vibe-classifier/classify.py`.
 *
 * JSON shape (matches classify.py's `emit_vibes_json`):
 * ```
 * {
 *   "version": 1,
 *   "generated_at": 1713000000,
 *   "vibes": [
 *     {
 *       "id": "chill", "display_name": "Chill",
 *       "description": "Slow, gentle motion, soft palette",
 *       "count": 182,
 *       "presets": [
 *         {
 *           "id": "ambient/SpinViz - Desert Sunset",
 *           "category": "ambient",
 *           "thumbnail": "thumbs/ambient/SpinViz_Desert_Sunset.webp",
 *           "tags": ["orb", "warm", "smooth"],
 *           "energy": 2, "calmness": 4,
 *           "palette": ["#ffaa00", "#ff5500", ...],
 *           "description": "A pulsating, glowing orb...",
 *           "role": "primary"
 *         },
 *         ...
 *       ]
 *     },
 *     ...
 *   ]
 * }
 * ```
 *
 * Preset entries can appear in multiple vibes (primary + secondaries) — that's
 * why each entry carries `role`. The [VibeLibrary] API exposes a flat index
 * so the browser can resolve presets by id regardless of which vibe they came
 * from.
 */
class VibeLibrary(
    val version: Int,
    val generatedAt: Long,
    val vibes: List<Vibe>,
) {
    /** Flat index of every unique preset across all vibes (primary role only). */
    val allPresets: List<VibePreset> by lazy {
        vibes.flatMap { it.presets }.filter { it.role == Role.Primary }
            .distinctBy { it.id }
    }

    /** O(1) lookup by preset id. */
    val byId: Map<String, VibePreset> by lazy {
        allPresets.associateBy { it.id }
    }

    fun vibe(id: String): Vibe? = vibes.firstOrNull { it.id == id }

    data class Vibe(
        val id: String,
        val displayName: String,
        val description: String,
        val presets: List<VibePreset>,
    ) {
        val primaryPresets: List<VibePreset> = presets.filter { it.role == Role.Primary }
    }

    data class VibePreset(
        val id: String,                    // "category/stem" — matches ProjectM playlist name
        val category: String,              // folder name, e.g. "particles"
        val thumbnailPath: String?,        // relative to the thumbs root, or null
        val tags: List<String>,
        val energy: Int,                   // 1..5
        val calmness: Int,                 // 1..5
        val palette: List<String>,         // hex colors, e.g. "#ffaa00"
        val description: String,
        val role: Role,
    )

    enum class Role { Primary, Secondary }

    companion object {
        private const val TAG = "VibeLibrary"

        /** Load from a raw JSON string. Returns null on parse failure. */
        fun parse(jsonText: String): VibeLibrary? {
            return try {
                val root = JSONObject(jsonText)
                val version = root.optInt("version", 1)
                val generatedAt = root.optLong("generated_at", 0L)
                val vibesJson = root.optJSONArray("vibes") ?: JSONArray()
                val vibes = (0 until vibesJson.length()).mapNotNull { i ->
                    parseVibe(vibesJson.optJSONObject(i) ?: return@mapNotNull null)
                }
                VibeLibrary(version, generatedAt, vibes)
            } catch (t: Throwable) {
                SpinLog.w(TAG, "Failed to parse vibes.json", t)
                null
            }
        }

        /**
         * Load from an asset path (relative to [Context.getAssets]). The
         * classifier output is expected to land at `assets/vibes/vibes.json`.
         */
        fun loadFromAssets(context: Context, assetPath: String = "vibes/vibes.json"): VibeLibrary? {
            return try {
                val text = context.assets.open(assetPath).bufferedReader().use { it.readText() }
                parse(text)
            } catch (t: Throwable) {
                SpinLog.i(TAG, "No vibes.json in assets ($assetPath) — library empty")
                null
            }
        }

        /**
         * Load from a file on disk (for dev-mode overrides — e.g. dropping a
         * fresh vibes.json on the TV via `adb push`).
         */
        fun loadFromFile(file: File): VibeLibrary? {
            if (!file.exists()) return null
            return try {
                parse(file.readText())
            } catch (t: Throwable) {
                SpinLog.w(TAG, "Failed to read ${file.absolutePath}", t)
                null
            }
        }

        private fun parseVibe(obj: JSONObject): Vibe? {
            val id = obj.optString("id").takeIf { it.isNotBlank() } ?: return null
            val name = obj.optString("display_name", id.replaceFirstChar { it.uppercase() })
            val desc = obj.optString("description", "")
            val presetsJson = obj.optJSONArray("presets") ?: JSONArray()
            val presets = (0 until presetsJson.length()).mapNotNull { i ->
                parsePreset(presetsJson.optJSONObject(i) ?: return@mapNotNull null)
            }
            return Vibe(id = id, displayName = name, description = desc, presets = presets)
        }

        private fun parsePreset(obj: JSONObject): VibePreset? {
            val id = obj.optString("id").takeIf { it.isNotBlank() } ?: return null
            val category = obj.optString("category", "")
            val thumbnail = obj.optString("thumbnail").takeIf { it.isNotBlank() }
            val tags = obj.optJSONArray("tags")?.let { arr ->
                (0 until arr.length()).mapNotNull { arr.optString(it).takeIf { s -> s.isNotBlank() } }
            } ?: emptyList()
            val palette = obj.optJSONArray("palette")?.let { arr ->
                (0 until arr.length()).mapNotNull { arr.optString(it).takeIf { s -> s.startsWith("#") } }
            } ?: emptyList()
            val role = when (obj.optString("role", "primary").lowercase()) {
                "secondary" -> Role.Secondary
                else -> Role.Primary
            }
            return VibePreset(
                id = id,
                category = category,
                thumbnailPath = thumbnail,
                tags = tags,
                energy = obj.optInt("energy", 3).coerceIn(1, 5),
                calmness = obj.optInt("calmness", 3).coerceIn(1, 5),
                palette = palette,
                description = obj.optString("description", ""),
                role = role,
            )
        }
    }
}
