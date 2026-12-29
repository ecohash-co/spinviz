package com.sendspin.tv.logging

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import com.sendspin.logging.SpinLog

/**
 * adb-only Loki configuration for fleet TVs (Sync v6 telemetry).
 *
 * The store build keeps homelab URLs blank ([LogConfig.DEFAULT_LOKI_URL] = "",
 * Loki opt-in) and the Settings → Developer Loki fields only exist on debug
 * builds, so a release install has no UI path to Loki. This receiver is the
 * operator path for DEBUG builds only: it is declared in
 * `src/debug/AndroidManifest.xml`, so the Play release manifest does not
 * contain it (the privacy policy promises store builds fail closed on remote
 * logging). It is guarded by `android.permission.DUMP` in the manifest:
 * the adb shell holds it, third-party apps cannot, so nothing on the device
 * other than an adb session can reconfigure logging.
 *
 * ```
 * adb shell am broadcast -a co.ecohash.spinviz.action.CONFIGURE_LOKI \
 *     -n co.ecohash.spinviz/com.sendspin.tv.logging.LokiConfigReceiver \
 *     --es url http://<loki-host>:3100/loki/api/v1/push --ez enabled true
 * ```
 * `--ez enabled false` turns shipping off; omitting `url` keeps the stored one.
 * Writing the prefs fires SpinVizApp's listener, which rebuilds the sinks
 * in-process — no restart needed. Persisted, so it survives reboots/updates.
 */
class LokiConfigReceiver : BroadcastReceiver() {

    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != ACTION_CONFIGURE_LOKI) return
        val config = LogConfig(context)
        intent.getStringExtra(EXTRA_URL)?.let { config.lokiUrl = it }
        if (intent.hasExtra(EXTRA_ENABLED)) {
            config.lokiEnabled = intent.getBooleanExtra(EXTRA_ENABLED, false)
        }
        SpinLog.i(TAG, "Loki configured via adb: enabled=${config.lokiEnabled} url=${config.lokiUrl}")
        resultCode = 0
        resultData = "loki enabled=${config.lokiEnabled} url=${config.lokiUrl}"
    }

    companion object {
        private const val TAG = "LokiConfigReceiver"
        const val ACTION_CONFIGURE_LOKI = "co.ecohash.spinviz.action.CONFIGURE_LOKI"
        const val EXTRA_URL = "url"
        const val EXTRA_ENABLED = "enabled"
    }
}
