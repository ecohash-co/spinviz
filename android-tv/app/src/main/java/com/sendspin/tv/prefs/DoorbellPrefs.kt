package com.sendspin.tv.prefs

import android.content.Context
import android.content.SharedPreferences
import androidx.core.content.edit

/**
 * Opt-in doorbell / camera overlay prefs (Issue 7).
 *
 * Feature is **OFF by default**. Even when HA is paired, nothing listens for
 * ding events until [enabled] is true. Camera frames stay on-device; the
 * long-lived token is never stored here (uses [HaPrefs]).
 */
class DoorbellPrefs(context: Context) {

    private val prefs: SharedPreferences =
        context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    /** Master toggle. Default false — zero-config installs never open an HA event socket for this. */
    var enabled: Boolean
        get() = prefs.getBoolean(KEY_ENABLED, false)
        set(value) = prefs.edit { putBoolean(KEY_ENABLED, value) }

    /**
     * Comma- or newline-separated entity ids to watch (e.g.
     * `binary_sensor.front_door_ding`). Empty = no matches (safe no-op).
     */
    var doorbellEntities: String
        get() = prefs.getString(KEY_ENTITIES, DEFAULT_ENTITIES) ?: DEFAULT_ENTITIES
        set(value) = prefs.edit { putString(KEY_ENTITIES, value.trim()) }

    /** Parsed, lowercased entity set for filters. */
    fun watchedEntitySet(): Set<String> = parseWatchedEntities(doorbellEntities)

    /** HA camera entity for the overlay (e.g. `camera.front_door`). Blank = text-only. */
    var cameraEntity: String
        get() = prefs.getString(KEY_CAMERA, DEFAULT_CAMERA) ?: DEFAULT_CAMERA
        set(value) = prefs.edit { putString(KEY_CAMERA, value.trim()) }

    /** Overlay title shown on ding. */
    var announcementTitle: String
        get() = prefs.getString(KEY_TITLE, DEFAULT_TITLE) ?: DEFAULT_TITLE
        set(value) = prefs.edit {
            putString(KEY_TITLE, value.trim().ifEmpty { DEFAULT_TITLE })
        }

    var duration: Duration
        get() = Duration.fromKey(prefs.getString(KEY_DURATION, Duration.MEDIUM.name))
        set(value) = prefs.edit { putString(KEY_DURATION, value.name) }

    var duck: DuckLevel
        get() = DuckLevel.fromKey(prefs.getString(KEY_DUCK, DuckLevel.MEDIUM.name))
        set(value) = prefs.edit { putString(KEY_DUCK, value.name) }

    /**
     * Ready to run the feature: user opted in, has at least one entity, and HA
     * is configured. Callers still check [HaPrefs.isReady] before opening sockets.
     */
    fun isFeatureArmed(haReady: Boolean): Boolean =
        isFeatureArmed(enabled, haReady, doorbellEntities)

    fun registerListener(l: SharedPreferences.OnSharedPreferenceChangeListener) =
        prefs.registerOnSharedPreferenceChangeListener(l)

    fun unregisterListener(l: SharedPreferences.OnSharedPreferenceChangeListener) =
        prefs.unregisterOnSharedPreferenceChangeListener(l)

    enum class Duration(val label: String, val seconds: Int) {
        SHORT("10s", 10),
        MEDIUM("15s", 15),
        LONG("30s", 30);

        val millis: Long get() = seconds * 1000L

        companion object {
            fun fromKey(key: String?): Duration =
                entries.firstOrNull { it.name.equals(key, ignoreCase = true) } ?: MEDIUM
        }
    }

    /**
     * Local PCM duck fraction (0–1) applied via [com.sendspin.core.SendspinClient.setLocalDuckFactor].
     * Multiroom peers are not ducked.
     */
    enum class DuckLevel(val label: String, val factor: Float) {
        LIGHT("Light", 0.50f),
        MEDIUM("Medium", 0.25f),
        HEAVY("Heavy", 0.10f);

        companion object {
            fun fromKey(key: String?): DuckLevel =
                entries.firstOrNull { it.name.equals(key, ignoreCase = true) } ?: MEDIUM
        }
    }

    companion object {
        private const val PREFS_NAME = "spinviz_doorbell_prefs"
        const val KEY_ENABLED = "doorbell_enabled"
        const val KEY_ENTITIES = "doorbell_entities"
        const val KEY_CAMERA = "doorbell_camera"
        const val KEY_TITLE = "doorbell_title"
        const val KEY_DURATION = "doorbell_duration"
        const val KEY_DUCK = "doorbell_duck"

        // Homelab-friendly defaults (harmless while enabled=false).
        private const val DEFAULT_ENTITIES = "binary_sensor.front_door_ding"
        private const val DEFAULT_CAMERA = "camera.front_door"
        private const val DEFAULT_TITLE = "Someone at the front door"

        /**
         * Split a user-entered entity list: comma / newline / semicolon,
         * trim, lowercase, drop empties. Whitespace-only tokens vanish.
         */
        fun parseWatchedEntities(raw: String): Set<String> =
            raw.split(',', '\n', ';')
                .map { it.trim().lowercase() }
                .filter { it.isNotEmpty() }
                .toSet()

        fun isFeatureArmed(enabled: Boolean, haReady: Boolean, entitiesRaw: String): Boolean =
            enabled && haReady && parseWatchedEntities(entitiesRaw).isNotEmpty()
    }
}
