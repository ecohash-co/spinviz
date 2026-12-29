package com.sendspin.tv.logging

import android.content.Context
import android.content.SharedPreferences
import androidx.core.content.edit

/**
 * Persistent logging/telemetry configuration surfaced in Settings.
 *
 * Defaults are intentionally private-first:
 * - Loki: disabled until the user enters a URL.
 * - Crashlytics: disabled until the user opts in (Play Store policy + privacy).
 *
 * Debug builds still expose Loki in Settings → Advanced; nothing ships until
 * the user types a URL and flips the toggle.
 */
class LogConfig(context: Context) {

    private val prefs: SharedPreferences =
        context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    var lokiUrl: String
        get() = prefs.getString(KEY_LOKI_URL, DEFAULT_LOKI_URL) ?: DEFAULT_LOKI_URL
        set(value) = prefs.edit { putString(KEY_LOKI_URL, value.trim()) }

    var lokiEnabled: Boolean
        get() = prefs.getBoolean(KEY_LOKI_ENABLED, false)
        set(value) = prefs.edit { putBoolean(KEY_LOKI_ENABLED, value) }

    var crashlyticsEnabled: Boolean
        get() = prefs.getBoolean(KEY_CRASH_ENABLED, false)
        set(value) = prefs.edit { putBoolean(KEY_CRASH_ENABLED, value) }

    /** Stable per-install identifier (not per-device). Generated on first read. */
    val deviceId: String
        get() = prefs.getString(KEY_DEVICE_ID, null) ?: run {
            val id = "spinviz-" + java.util.UUID.randomUUID().toString().take(8)
            prefs.edit { putString(KEY_DEVICE_ID, id) }
            id
        }

    fun registerListener(listener: SharedPreferences.OnSharedPreferenceChangeListener) {
        prefs.registerOnSharedPreferenceChangeListener(listener)
    }

    fun unregisterListener(listener: SharedPreferences.OnSharedPreferenceChangeListener) {
        prefs.unregisterOnSharedPreferenceChangeListener(listener)
    }

    companion object {
        private const val PREFS_NAME = "spinviz_log_prefs"
        private const val KEY_LOKI_URL = "loki_url"
        private const val KEY_LOKI_ENABLED = "loki_enabled"
        private const val KEY_CRASH_ENABLED = "crashlytics_enabled"
        private const val KEY_DEVICE_ID = "device_id"

        // Empty until the user types a push URL. Loki stays opt-in (lokiEnabled=false).
        const val DEFAULT_LOKI_URL = ""
    }
}
