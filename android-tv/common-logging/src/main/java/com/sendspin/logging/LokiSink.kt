package com.sendspin.logging

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

/**
 * A [LogSink] that batches log entries and ships them to a Loki Push endpoint.
 *
 * Stream labels follow the fleet scheme SpinViz tvOS already uses in Loki
 * (`service_name`, `app`, `client`, `device`, `category`, `build`, `level`) so
 * one query spans both platforms — e.g. the Sync v6 acceptance query
 * `{service_name="spinviz-tv", category="audio"} |= "SYNC depth="`. The log
 * tag goes into the line (`[AudioPlayer] …`), not a label, to keep label
 * cardinality at the tvOS level.
 *
 * Pass `url = ""` or call [setEnabled]`(false)` to disable pushes without
 * tearing down the sink (logs still reach logcat via SpinLog).
 *
 * Contract for the audio thread (SpinLog is called from the play loop):
 * - [log] is O(1) and non-blocking: it appends to a lock-free queue and at
 *   most schedules an IO-dispatched flush. Network I/O never runs on the
 *   caller's thread.
 * - Memory is bounded: at most [maxQueueSize] entries, dropping oldest.
 * - Failures are silent: a dead/unreachable Loki costs a bounded retry on the
 *   IO dispatcher and a dropped batch — never an exception, never logcat spam.
 * - Per-tag repeat throttling ([RepeatThrottle]) keeps spammy loops from
 *   flooding, EXCEPT the periodic `SYNC depth=` telemetry line, which is the
 *   cross-fleet sync contract and is already rate-limited at the source (2 s).
 */
class LokiSink(
    url: String,
    /** Sendspin client_id (the MA player id) — the `client` label. */
    private val clientId: String,
    /** Device model — the `device` label. */
    private val device: String,
    /** `versionName(versionCode)` — the `build` label (tvOS: `1.0(52)`). */
    private val build: String,
    private val serviceName: String = DEFAULT_SERVICE_NAME,
    private val app: String = DEFAULT_APP,
    /** Lines below this level stay in logcat only (bounds LAN/Loki volume). */
    private val minLevel: SpinLog.Level = SpinLog.Level.INFO,
    private val batchSize: Int = DEFAULT_BATCH_SIZE,
    private val maxQueueSize: Int = DEFAULT_MAX_QUEUE,
    private val flushIntervalMs: Long = DEFAULT_FLUSH_INTERVAL_MS,
    private val maxRetries: Int = 2,
    private val throttle: RepeatThrottle = RepeatThrottle(),
    okHttpClient: OkHttpClient? = null,
) : LogSink {

    @Volatile private var lokiUrl: String = url
    @Volatile private var enabled: Boolean = url.isNotBlank()

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val queue = ConcurrentLinkedQueue<LogEntry>()
    // ConcurrentLinkedQueue.size() is O(n); keep an O(1) counter for the hot path.
    private val queued = AtomicInteger(0)
    private val mutex = Mutex()
    private val flushPending = AtomicBoolean(false)
    private val client: OkHttpClient = okHttpClient ?: OkHttpClient.Builder()
        .connectTimeout(5, TimeUnit.SECONDS)
        .writeTimeout(10, TimeUnit.SECONDS)
        .readTimeout(10, TimeUnit.SECONDS)
        .build()

    private val periodicFlush: Job = scope.launch {
        while (true) {
            delay(flushIntervalMs)
            flushAsync()
        }
    }

    override fun log(level: SpinLog.Level, tag: String, message: String) {
        if (!enabled || level.priority < minLevel.priority) return
        if (!isSyncTelemetry(message) && throttle.shouldSuppress(tag, message)) return

        while (queued.get() >= maxQueueSize) {
            if (queue.poll() == null) break // drop oldest
            queued.decrementAndGet()
        }
        queue.offer(LogEntry(System.currentTimeMillis() * 1_000_000L, level, tag, message))
        queued.incrementAndGet()

        if (queued.get() >= batchSize) flushAsync()
    }

    fun setUrl(url: String) {
        lokiUrl = url
        enabled = url.isNotBlank() && enabled
    }

    fun setEnabled(value: Boolean) {
        enabled = value && lokiUrl.isNotBlank()
    }

    fun stats(): Map<String, Any> = mapOf(
        "enabled" to enabled,
        "url" to lokiUrl,
        "queueSize" to queued.get(),
        "client" to clientId,
        "device" to device,
        "build" to build,
    )

    private fun flushAsync() {
        if (!enabled || queued.get() == 0) return
        if (!flushPending.compareAndSet(false, true)) return
        scope.launch {
            try { flushOnce() } catch (_: Throwable) { } finally { flushPending.set(false) }
        }
    }

    private suspend fun flushOnce() {
        if (!enabled) return
        mutex.withLock {
            val batch = ArrayList<LogEntry>(batchSize)
            while (batch.size < batchSize) {
                val e = queue.poll() ?: break
                queued.decrementAndGet()
                batch.add(e)
            }
            if (batch.isEmpty()) return

            var attempt = 0
            while (attempt < maxRetries) {
                try {
                    push(batch)
                    return
                } catch (_: Exception) {
                    attempt++
                    if (attempt < maxRetries) delay(BASE_RETRY_MS * attempt)
                }
            }
            // Persistent failure: drop the batch silently. Re-queueing would
            // let an unreachable Loki pin maxQueueSize entries forever and
            // re-push stale lines out of order; logcat still has everything.
        }
    }

    private fun push(entries: List<LogEntry>) {
        val url = lokiUrl
        if (url.isBlank()) return
        val body = buildPushPayload(entries).toRequestBody(JSON_MEDIA)
        val request = Request.Builder().url(url).post(body).build()
        client.newCall(request).execute().use { response ->
            if (!response.isSuccessful) {
                throw IllegalStateException("Loki returned ${response.code}")
            }
        }
    }

    /** Loki push JSON: one stream per (category, level), labels per the tvOS scheme. */
    internal fun buildPushPayload(entries: List<LogEntry>): String {
        val streams = JSONArray()
        val grouped = entries.groupBy { categoryFor(it.tag) to lokiLevel(it.level) }
        for ((key, group) in grouped) {
            val (category, level) = key
            val labels = JSONObject().apply {
                put("service_name", serviceName)
                put("app", app)
                put("client", clientId)
                put("device", device)
                put("category", category)
                put("build", build)
                put("level", level)
            }
            val values = JSONArray()
            for (entry in group) {
                values.put(JSONArray().apply {
                    put(entry.timestampNs.toString())
                    put("[${entry.tag}] ${entry.message}")
                })
            }
            streams.put(JSONObject().apply {
                put("stream", labels)
                put("values", values)
            })
        }
        return JSONObject().apply { put("streams", streams) }.toString()
    }

    override fun close() {
        periodicFlush.cancel()
        scope.launch { runCatching { flushOnce() } }
    }

    data class LogEntry(
        val timestampNs: Long,
        val level: SpinLog.Level,
        val tag: String,
        val message: String,
    )

    companion object {
        private const val DEFAULT_BATCH_SIZE = 100
        private const val DEFAULT_MAX_QUEUE = 1000
        private const val DEFAULT_FLUSH_INTERVAL_MS = 5_000L
        private const val BASE_RETRY_MS = 1_000L
        private val JSON_MEDIA = "application/json".toMediaType()

        /** Shared with SpinViz tvOS so both platforms land in one Loki service. */
        const val DEFAULT_SERVICE_NAME = "spinviz-tv"
        const val DEFAULT_APP = "spinviz-android"

        /** The Sync v6 telemetry line — never throttled (see class doc). */
        internal fun isSyncTelemetry(message: String): Boolean = message.startsWith("SYNC depth=")

        /** tvOS uses lowercase level names (`debug`, `info`, …). */
        internal fun lokiLevel(level: SpinLog.Level): String = when (level) {
            SpinLog.Level.VERBOSE -> "trace"
            SpinLog.Level.DEBUG -> "debug"
            SpinLog.Level.INFO -> "info"
            SpinLog.Level.WARN -> "warn"
            SpinLog.Level.ERROR, SpinLog.Level.ASSERT -> "error"
        }

        /**
         * Map a log tag onto the tvOS `category` vocabulary (audio, connection,
         * discovery, visuals, preset, artwork, lifecycle, app).
         */
        internal fun categoryFor(tag: String): String = when {
            tag == "AudioPlayer" || tag.endsWith("Decoder") || tag == "DemoAudioEngine" ||
                tag == "PlaybackService" || tag == "ClockSnapshotStore" -> "audio"
            tag.startsWith("Sendspin") || tag.contains("Socket") || tag == "LowLatencyWifiLock" -> "connection"
            tag.startsWith("Preset") || tag == "VibeLibrary" || tag == "RuntimeDeadPresets" -> "preset"
            tag.startsWith("ProjectM") || tag.startsWith("Fluid") || tag.startsWith("Shader") ||
                tag.contains("Visualizer") || tag == "PhotoMode" || tag == "SpinVizPerf" -> "visuals"
            tag == "MainActivity" || tag == "SpinVizApp" -> "lifecycle"
            else -> "app"
        }
    }
}

/**
 * Coalesces repeated identical log lines from the same tag.
 *
 * The "Dropped chunk (late by 1822ms)" warning fired 10,000+ times on the
 * kitchen TV bug — valuable once, noise after. This throttle keeps the first N
 * within a window, then drops until the window expires.
 */
class RepeatThrottle(
    private val windowMs: Long = 60_000L,
    private val allowedPerWindow: Int = 10,
    private val maxKeys: Int = 256,
) {
    private data class State(var windowStart: Long, var count: Int)

    private val states = object : LinkedHashMap<String, State>(64, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, State>?) =
            size > maxKeys
    }

    @Synchronized
    fun shouldSuppress(tag: String, message: String): Boolean {
        // Use only the first 80 chars of the message so "dropped N" variants collapse.
        val key = tag + "|" + message.take(80)
        val now = System.currentTimeMillis()
        val s = states.getOrPut(key) { State(now, 0) }
        if (now - s.windowStart > windowMs) {
            s.windowStart = now
            s.count = 0
        }
        s.count++
        return s.count > allowedPerWindow
    }
}
