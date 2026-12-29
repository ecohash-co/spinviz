package com.sendspin.tv.prefs

import android.content.Context
import android.content.SharedPreferences
import androidx.core.content.edit
import com.sendspin.tv.ha.HaBaseUrlPolicy

/**
 * Persisted Home Assistant connection config for the multiroom side-channel
 * (speaker grouping + queue view). Kept in its own private prefs bag, separate
 * from [VizPrefs] (visual tuning) and [com.sendspin.tv.logging.LogConfig]
 * (telemetry), so each concern stays small.
 *
 * Stored in the app's private SharedPreferences (MODE_PRIVATE) — the same
 * app-sandboxed store the rest of SpinViz uses. The long-lived token never
 * leaves the device.
 *
 * IMPORTANT: multiroom is OPT-IN. When [enabled] is false (the default) or the
 * URL/token are blank, the core Sendspin player runs exactly as before —
 * zero-config playback must never regress on this.
 */
class HaPrefs(context: Context) {

    private val prefs: SharedPreferences =
        context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    /** Master toggle. Multiroom features only light up when this is true. */
    var enabled: Boolean
        get() = prefs.getBoolean(KEY_ENABLED, false)
        set(value) = prefs.edit { putBoolean(KEY_ENABLED, value) }

    /** HA base URL or bare host ("homeassistant.local", "host:8123", full URL). */
    var baseUrl: String
        get() = prefs.getString(KEY_BASE_URL, DEFAULT_BASE_URL) ?: DEFAULT_BASE_URL
        set(value) {
            val trimmed = value.trim()
            if (trimmed.isNotBlank() && !HaBaseUrlPolicy.isAllowed(trimmed)) return
            prefs.edit { putString(KEY_BASE_URL, trimmed) }
        }

    /** Long-lived access token (HA profile → Long-Lived Access Tokens). */
    var token: String
        get() = prefs.getString(KEY_TOKEN, "") ?: ""
        set(value) = prefs.edit {
            putString(KEY_TOKEN, value.trim())
            if (value.trim().isNotEmpty()) {
                putLong(KEY_TOKEN_SET_AT, System.currentTimeMillis())
            }
        }

    /** Epoch ms when a token was last stored (pairing or manual). 0 = never. */
    val tokenSetAtMs: Long
        get() = prefs.getLong(KEY_TOKEN_SET_AT, 0L)

    val hasToken: Boolean
        get() = token.isNotBlank()

    /** Clear the stored token (revoke). */
    fun clearToken() = prefs.edit {
        putString(KEY_TOKEN, "")
        putLong(KEY_TOKEN_SET_AT, 0L)
    }

    /** True only when the user opted in AND supplied both URL and token. */
    val isReady: Boolean
        get() = enabled && baseUrl.isNotBlank() && token.isNotBlank() &&
            HaBaseUrlPolicy.isAllowed(baseUrl)

    fun registerListener(l: SharedPreferences.OnSharedPreferenceChangeListener) =
        prefs.registerOnSharedPreferenceChangeListener(l)

    fun unregisterListener(l: SharedPreferences.OnSharedPreferenceChangeListener) =
        prefs.unregisterOnSharedPreferenceChangeListener(l)

    companion object {
        private const val PREFS_NAME = "spinviz_ha_prefs"
        const val KEY_ENABLED = "ha_enabled"
        const val KEY_BASE_URL = "ha_base_url"
        const val KEY_TOKEN = "ha_token"
        const val KEY_TOKEN_SET_AT = "ha_token_set_at"

        // Empty until the user types a URL. Existing stored URLs still load.
        // Nothing connects until enabled=true AND URL+token are set ([isReady]).
        const val DEFAULT_BASE_URL = ""
    }
}
