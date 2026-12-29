package com.sendspin.projectm

import android.content.Context

enum class ShuffleMode(val displayName: String, val prefsKey: String) {
    OFF("Off", "off"),
    VIBE("Vibe", "vibe"),
    ALL("All", "all");

    companion object {
        /** Unknown-key fallback matches the VIBE default — never a frozen preset. */
        fun fromPrefsKey(key: String): ShuffleMode =
            entries.find { it.prefsKey == key } ?: VIBE
    }
}

data class VibeSettings(
    // VIBE by default: first run must never sit on one frozen preset.
    val shuffleMode: ShuffleMode = ShuffleMode.VIBE,
    // 45s: the signature rotation (first-run default vibe) is contrast-
    // sequenced for a 45s dwell. Global — dwell is not per-vibe.
    val shuffleDuration: Int = 45,
) {
    companion object {
        private const val PREFS_NAME = "spinviz_prefs"
        private const val KEY_SHUFFLE_MODE = "shuffle_mode"
        private const val KEY_SHUFFLE_DURATION = "shuffle_duration"

        fun load(context: Context): VibeSettings {
            val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            return VibeSettings(
                shuffleMode = ShuffleMode.fromPrefsKey(
                    prefs.getString(KEY_SHUFFLE_MODE, ShuffleMode.VIBE.prefsKey) ?: ShuffleMode.VIBE.prefsKey
                ),
                shuffleDuration = prefs.getInt(KEY_SHUFFLE_DURATION, 45),
            )
        }

        fun save(context: Context, settings: VibeSettings) {
            context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
                .edit()
                .putString(KEY_SHUFFLE_MODE, settings.shuffleMode.prefsKey)
                .putInt(KEY_SHUFFLE_DURATION, settings.shuffleDuration)
                .apply()
        }
    }
}
