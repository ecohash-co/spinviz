package com.sendspin.tv

import android.app.Application
import android.content.SharedPreferences
import com.sendspin.logging.SpinLog
import com.sendspin.tv.logging.LogBootstrap
import com.sendspin.tv.logging.LogConfig

class SpinVizApp : Application() {

    lateinit var logConfig: LogConfig
        private set

    private val configListener = SharedPreferences.OnSharedPreferenceChangeListener { _, _ ->
        LogBootstrap.rebuildSinks(this, logConfig)
        LogBootstrap.rebuildCrashReporter(logConfig)
    }

    override fun onCreate() {
        super.onCreate()

        // Release builds log at INFO and above. The facade defaults to DEBUG,
        // which on a store build would put every WebSocket text frame and the
        // current track's title/artist into logcat — readable by anything with
        // adb/bugreport access. Set before LogBootstrap so no sink sees DEBUG.
        if (!BuildConfig.DEBUG) {
            SpinLog.setMinLevel(SpinLog.Level.INFO)
        }

        logConfig = LogConfig(this)
        LogBootstrap.initialize(this, logConfig)
        logConfig.registerListener(configListener)

        val defaultHandler = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { thread, throwable ->
            SpinLog.e(TAG, "Uncaught exception on thread ${thread.name}", throwable)
            // Chain so the process still crashes and Crashlytics captures the stack.
            defaultHandler?.uncaughtException(thread, throwable)
        }
    }

    override fun onTerminate() {
        logConfig.unregisterListener(configListener)
        super.onTerminate()
    }

    companion object {
        private const val TAG = "SpinVizApp"
    }
}
