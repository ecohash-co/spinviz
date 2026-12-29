package co.ecohash.sendspin

/**
 * Minimal logging facade for the shared core.
 *
 * The core is pure JVM and must not depend on android.util.Log or any app
 * logging stack. Each consumer installs a sink at startup:
 *
 *   CoreLog.sink = { level, tag, msg -> SpinLog.log(level, tag, msg) }   // SpinViz
 *   CoreLog.sink = { level, tag, msg -> LokiLogger.log(...) }           // the companion app
 *
 * With no sink installed, logging is a no-op (tests, tooling).
 */
object CoreLog {
    enum class Level { DEBUG, INFO, WARN }

    @Volatile
    var sink: ((level: Level, tag: String, message: String) -> Unit)? = null

    fun d(tag: String, message: String) { sink?.invoke(Level.DEBUG, tag, message) }
    fun i(tag: String, message: String) { sink?.invoke(Level.INFO, tag, message) }
    fun w(tag: String, message: String) { sink?.invoke(Level.WARN, tag, message) }
}
