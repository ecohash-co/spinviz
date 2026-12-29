package com.sendspin.logging

import android.util.Log

/**
 * Unified logging facade for SpinViz.
 *
 * Forwards every call to [android.util.Log] so local `adb logcat` always works.
 * Additionally pushes to any registered [LogSink] (Loki, etc.) and reports
 * non-fatal exceptions via the registered [CrashReporter] (Firebase Crashlytics, etc.).
 *
 * This facade is in a dedicated library module so every other module can depend
 * on it without pulling in Firebase, Loki, or other app-layer concerns.
 *
 * Usage from any module:
 * ```
 * SpinLog.i(TAG, "connected to $serverId")
 * SpinLog.w(TAG, "decode failed", throwable)
 * ```
 *
 * Initialization happens once in the Application's onCreate:
 * ```
 * SpinLog.addSink(LokiSink(...))
 * SpinLog.setCrashReporter(CrashlyticsReporter())
 * ```
 */
object SpinLog {

    enum class Level(val priority: Int, val androidLevel: Int) {
        VERBOSE(2, Log.VERBOSE),
        DEBUG(3, Log.DEBUG),
        INFO(4, Log.INFO),
        WARN(5, Log.WARN),
        ERROR(6, Log.ERROR),
        ASSERT(7, Log.ASSERT);
    }

    @Volatile
    private var minLevel: Level = Level.DEBUG

    @Volatile
    private var crashReporter: CrashReporter = CrashReporter.NoOp

    // Registered log sinks (Loki, file, etc). List swap is cheap compared to
    // per-call synchronization on a hot path.
    @Volatile
    private var sinks: List<LogSink> = emptyList()

    fun setMinLevel(level: Level) {
        minLevel = level
    }

    fun addSink(sink: LogSink) {
        sinks = sinks + sink
    }

    fun clearSinks() {
        sinks.forEach { runCatching { it.close() } }
        sinks = emptyList()
    }

    fun setCrashReporter(reporter: CrashReporter) {
        crashReporter = reporter
    }

    fun v(tag: String, message: String) = log(Level.VERBOSE, tag, message, null)
    fun d(tag: String, message: String) = log(Level.DEBUG, tag, message, null)
    fun i(tag: String, message: String) = log(Level.INFO, tag, message, null)
    fun w(tag: String, message: String) = log(Level.WARN, tag, message, null)
    fun w(tag: String, message: String, t: Throwable) = log(Level.WARN, tag, message, t)
    fun e(tag: String, message: String) = log(Level.ERROR, tag, message, null)
    fun e(tag: String, message: String, t: Throwable) = log(Level.ERROR, tag, message, t)

    /**
     * Report a non-fatal exception. Goes to the crash reporter (e.g. Crashlytics)
     * AND to every sink + logcat at ERROR level, so the same event is visible
     * in all observability systems.
     */
    fun reportNonFatal(tag: String, message: String, t: Throwable) {
        log(Level.ERROR, tag, message, t)
        crashReporter.recordNonFatal(t, message)
    }

    /**
     * Record a breadcrumb for crash reports without emitting a log line.
     * Useful for dense state changes that are cheap but valuable on crash.
     */
    fun breadcrumb(message: String) {
        crashReporter.leaveBreadcrumb(message)
    }

    /**
     * Set a user/device identifier surfaced in crash reports.
     * Avoid PII — use device UUIDs or anonymized IDs only.
     */
    fun setUserId(id: String) {
        crashReporter.setUserId(id)
    }

    /**
     * Set a custom key surfaced on every crash report (e.g. codec, server_id).
     */
    fun setCrashKey(key: String, value: String) {
        crashReporter.setCustomKey(key, value)
    }

    private fun log(level: Level, tag: String, message: String, t: Throwable?) {
        if (level.priority < minLevel.priority) return

        // Local Android log — always on.
        if (t != null) {
            Log.println(level.androidLevel, tag, "$message\n${Log.getStackTraceString(t)}")
        } else {
            Log.println(level.androidLevel, tag, message)
        }

        // Breadcrumb for crash reports (cheap, bounded).
        crashReporter.leaveBreadcrumb("[${level.name.first()}/$tag] $message")

        // Fan out to sinks. Failures are swallowed here because a broken Loki
        // endpoint must never crash the app.
        val snapshot = sinks
        if (snapshot.isNotEmpty()) {
            val fullMessage = if (t != null) "$message\n${Log.getStackTraceString(t)}" else message
            for (sink in snapshot) {
                try {
                    sink.log(level, tag, fullMessage)
                } catch (_: Throwable) {
                    // Intentionally swallowed — sinks must not break the app.
                }
            }
        }
    }
}

/**
 * A log sink receives every log line whose level >= SpinLog.minLevel.
 * Must be thread-safe; SpinLog.log() can be called concurrently from any thread.
 */
interface LogSink {
    fun log(level: SpinLog.Level, tag: String, message: String)
    fun close() {}
}

/**
 * Hook for a crash reporting backend (Firebase Crashlytics, Sentry, etc).
 * The library modules only see this interface — no vendor SDK leaks into them.
 */
interface CrashReporter {
    fun recordNonFatal(t: Throwable, message: String? = null) {}
    fun leaveBreadcrumb(message: String) {}
    fun setUserId(id: String) {}
    fun setCustomKey(key: String, value: String) {}

    object NoOp : CrashReporter
}
