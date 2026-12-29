package com.sendspin.logging

/**
 * No-op sink. [SpinLog] already forwards to android.util.Log on every call —
 * this class exists so callers can install an explicitly-named "local-only"
 * configuration for clarity in tests and dev builds.
 */
object AndroidLogSink : LogSink {
    override fun log(level: SpinLog.Level, tag: String, message: String) {
        // Intentionally empty — SpinLog already emits to Log.println(level, tag, message).
    }
}
