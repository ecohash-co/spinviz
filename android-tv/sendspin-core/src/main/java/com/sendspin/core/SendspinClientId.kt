package com.sendspin.core

import android.content.Context
import java.util.UUID

/**
 * Stable Sendspin client_id resolver — Play-data-safety clean.
 *
 * Music Assistant keys players on client_id: every new id becomes a brand-new
 * player entity. History on this platform:
 *  - pre-2026-07-20: ANDROID_ID-derived pseudo-MAC (stable per signing key).
 *    Removed for the Play build: the companion app's data-safety review (vc 388) proved
 *    Google scans for hardware/OS device-ID APIs, and the listing declares
 *    "No data collected" — so no ANDROID_ID / Build.SERIAL may be touched.
 *  - now: the companion app-style resolver (companion-app SendspinClientId.kt), minus the
 *    name-derivation step. SpinViz must NOT derive from
 *    Settings.Global.DEVICE_NAME: TV factory defaults are model strings
 *    ("SONY XR-65A80CJ"), so two identical unnamed TVs would collide.
 *
 * Resolution order:
 *  1. ADOPT: a previously persisted client id always wins — a device that has
 *     an id NEVER changes it (the tvOS Keychain-fix pattern). Renames, app
 *     updates, and future scheme changes all keep the same MA player.
 *  2. MINT: true fresh install → random UUID rendered MAC-style, persisted
 *     before returning.
 *
 * Reinstall stability comes from Android Auto Backup instead of a hardware id:
 * the manifest enables allowBackup with rules that include the sendspin_core
 * prefs file, so a reinstall on the same Google account restores the persisted
 * id (step 1 adopts it). Note: the applicationId change (com.sendspin.tv →
 * co.ecohash.spinviz) makes every existing install a fresh install — there
 * is deliberately no legacy-adopt path for the old ANDROID_ID scheme.
 */
object SendspinClientId {

    /** Minimal persistence abstraction so resolution logic is JVM-testable. */
    interface Store {
        fun get(key: String): String?
        fun put(key: String, value: String)
    }

    internal const val KEY_CLIENT_ID = "client_id"

    /** Prefs file shared with SendspinClient's other persisted core state. */
    const val PREFS = "sendspin_core"

    /** Resolve against the shared [PREFS] SharedPreferences file. */
    fun resolve(context: Context): String {
        val prefs = context.applicationContext
            .getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        return resolve(object : Store {
            override fun get(key: String): String? = prefs.getString(key, null)
            override fun put(key: String, value: String) {
                prefs.edit().putString(key, value).apply()
            }
        })
    }

    /**
     * Core resolution — see object doc. The chosen id is persisted under
     * [KEY_CLIENT_ID] before returning, so every subsequent call (and every
     * future build) adopts it unchanged.
     */
    fun resolve(store: Store): String = synchronized(this) {
        store.get(KEY_CLIENT_ID)?.let { return it }
        val id = macFromHex(UUID.randomUUID().toString().replace("-", ""))
        store.put(KEY_CLIENT_ID, id)
        id
    }

    /**
     * MAC-style rendering of a hex string — same wire shape as the historical
     * ids, so MA's `device_info.mac_address` field stays format-compatible.
     */
    internal fun macFromHex(hex: String): String =
        hex.take(12).padStart(12, '0').chunked(2).joinToString(":").uppercase()
}
