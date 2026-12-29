package com.sendspin.tv.logging

import android.content.Context
import android.os.Build
import com.sendspin.core.SendspinClientId
import com.sendspin.logging.CrashReporter
import com.sendspin.logging.LokiSink
import com.sendspin.logging.SpinLog
import com.sendspin.tv.BuildConfig

/**
 * Centralized wiring between persisted [LogConfig] and the in-process [SpinLog]
 * facade. Called once from [com.sendspin.tv.SpinVizApp] at application start
 * and again whenever the user toggles Settings (so the change takes effect
 * without a process restart).
 */
object LogBootstrap {

    private const val TAG = "LogBootstrap"

    @Volatile
    private var lokiSink: LokiSink? = null

    fun initialize(context: Context, config: LogConfig) {
        rebuildSinks(context, config)
        rebuildCrashReporter(config)
        SpinLog.setCrashKey("android_release", Build.VERSION.RELEASE ?: "unknown")
        SpinLog.setCrashKey("device_model", Build.MODEL ?: "unknown")
        SpinLog.setUserId(config.deviceId)
        SpinLog.i(TAG, "Logging ready (loki=${lokiAllowed(config)}, crashlytics=${config.crashlyticsEnabled}, firebase_compiled=${BuildConfig.FIREBASE_ENABLED})")
    }

    /**
     * Swap sinks atomically. Old Loki sink (if any) is closed after the new one
     * is installed so there's never a gap where logs disappear.
     */
    fun rebuildSinks(context: Context, config: LogConfig) {
        // Release builds never ship logs off-device, whatever the prefs say:
        // the privacy policy promises store builds fail closed on remote
        // logging. Prefs can still hold an enabled Loki URL when a TV was
        // configured on a debug build and then upgraded in place to release
        // (same appId + key) — seen on the kitchen TV going vc331 → vc332.
        val url = config.lokiUrl.takeIf { lokiAllowed(config) } ?: ""

        SpinLog.clearSinks()
        if (url.isNotBlank()) {
            // Labels match SpinViz tvOS in Loki: service_name="spinviz-tv",
            // app="spinviz-android", client=<Sendspin client_id>, device=<model>,
            // build=<versionName(versionCode)>, plus per-line category/level.
            val sink = LokiSink(
                url = url,
                clientId = SendspinClientId.resolve(context),
                device = Build.MODEL ?: "android-tv",
                build = "${BuildConfig.VERSION_NAME}(${BuildConfig.VERSION_CODE})",
            )
            lokiSink = sink
            SpinLog.addSink(sink)
        } else {
            lokiSink = null
        }
    }

    private fun lokiAllowed(config: LogConfig): Boolean =
        BuildConfig.DEBUG && config.lokiEnabled && config.lokiUrl.isNotBlank()

    fun rebuildCrashReporter(config: LogConfig) {
        val reporter: CrashReporter = if (config.crashlyticsEnabled && BuildConfig.FIREBASE_ENABLED) {
            try {
                // Loaded reflectively so the class is optional at compile time
                // (it only exists when google-services.json is present).
                val clazz = Class.forName("com.sendspin.tv.logging.CrashlyticsReporter")
                clazz.getDeclaredConstructor().newInstance() as CrashReporter
            } catch (t: Throwable) {
                SpinLog.w(TAG, "Crashlytics requested but loader failed; using no-op", t)
                CrashReporter.NoOp
            }
        } else {
            CrashReporter.NoOp
        }
        SpinLog.setCrashReporter(reporter)
    }
}
