package com.sendspin.tv.doorbell

import androidx.annotation.VisibleForTesting
import com.sendspin.core.ha.HaClient
import com.sendspin.logging.SpinLog
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import java.util.concurrent.ThreadLocalRandom
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

/**
 * Home Assistant websocket event bus for doorbell overlay (Issue 7).
 *
 * - Opens `/api/websocket` only when [start] is called with a ready base+token
 * - Authenticates with the long-lived token (never logged)
 * - Subscribes to `state_changed` (+ optional Frigate event types)
 * - Filters via [DoorbellEventFilter] against the current watched-entity set
 * - Reconnects with exponential backoff + jitter
 * - [stop] tears everything down; safe to call repeatedly
 *
 * When HA is unpaired or the feature is off, callers simply never call [start]
 * — zero sockets, zero regression on playback.
 */
class HaEventBus(
    private val onDoorbell: (DoorbellEvent) -> Unit,
    private val watchedEntities: () -> Set<String>,
    private val http: OkHttpClient = defaultHttpClient(),
    private val scope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.IO),
    private val openSocket: ((Request, WebSocketListener) -> WebSocket)? = null,
    private val randomJitterMs: (maxInclusive: Long) -> Long = { max ->
        if (max <= 0L) 0L else ThreadLocalRandom.current().nextLong(max + 1)
    },
) {
    private val running = AtomicBoolean(false)
    private val wsRef = AtomicReference<WebSocket?>(null)
    private val msgId = AtomicInteger(1)
    private val reconnectArmed = AtomicBoolean(false)
    private val generation = AtomicInteger(0)
    private var reconnectJob: Job? = null
    private var baseUrl: String = ""
    // Token kept only in memory for the live connection — never logged.
    private var accessToken: String = ""
    private var attempt = 0

    val isRunning: Boolean get() = running.get()

    /**
     * Begin (or restart) the websocket using [baseUrlRaw] + [token].
     * No-ops if base/token blank.
     */
    fun start(baseUrlRaw: String, token: String) {
        val base = HaClient.normalizeBaseUrl(baseUrlRaw)
        if (base.isBlank() || token.isBlank()) {
            SpinLog.i(TAG, "start skipped: HA not configured")
            stop()
            return
        }
        // Restart if endpoint changed.
        if (running.get() && base == baseUrl && token == accessToken) {
            SpinLog.d(TAG, "start: already running for this HA")
            return
        }
        stopInternal(clearRunning = false)
        baseUrl = base
        accessToken = token
        running.set(true)
        attempt = 0
        reconnectArmed.set(false)
        SpinLog.i(TAG, "starting HA event bus → $base")
        connect()
    }

    fun stop() {
        if (!running.getAndSet(false) && wsRef.get() == null) return
        SpinLog.i(TAG, "stopping HA event bus")
        stopInternal(clearRunning = true)
    }

    private fun stopInternal(clearRunning: Boolean) {
        if (clearRunning) running.set(false)
        generation.incrementAndGet()
        reconnectArmed.set(true)
        reconnectJob?.cancel()
        reconnectJob = null
        wsRef.getAndSet(null)?.close(1000, "stop")
        accessToken = ""
        baseUrl = ""
        attempt = 0
    }

    private fun connect() {
        if (!running.get()) return
        val base = baseUrl
        val token = accessToken
        if (base.isBlank() || token.isBlank()) return
        reconnectArmed.set(false)
        val gen = generation.get()

        val wsUrl = base
            .replaceFirst("https://", "wss://")
            .replaceFirst("http://", "ws://")
            .trimEnd('/') + "/api/websocket"

        val request = Request.Builder().url(wsUrl).build()
        SpinLog.i(TAG, "connecting $wsUrl")
        val listener = object : WebSocketListener() {
            override fun onOpen(webSocket: WebSocket, response: Response) {
                if (generation.get() != gen) return
                SpinLog.i(TAG, "websocket open")
            }

            override fun onMessage(webSocket: WebSocket, text: String) {
                if (generation.get() != gen) return
                handleMessage(webSocket, text, token)
            }

            override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                if (generation.get() != gen) return
                SpinLog.w(TAG, "websocket failure: ${t.message}")
                onSocketGone(webSocket)
            }

            override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
                if (generation.get() != gen) return
                SpinLog.i(TAG, "websocket closed code=$code")
                onSocketGone(webSocket)
            }
        }
        val opener = openSocket ?: { req, l -> http.newWebSocket(req, l) }
        val ws = opener(request, listener)
        if (!running.get() || reconnectArmed.get()) {
            // Failed (or stopped) before we could attach — don't leak the socket.
            ws.cancel()
            return
        }
        wsRef.set(ws)
    }

    private fun onSocketGone(webSocket: WebSocket) {
        wsRef.compareAndSet(webSocket, null)
        if (!running.get()) return
        if (reconnectArmed.compareAndSet(false, true)) {
            scheduleReconnect()
        }
    }

    @VisibleForTesting
    internal fun handleMessage(webSocket: WebSocket, text: String, token: String) {
        when (val decision = HaWsProtocol.interpret(text, watchedEntities())) {
            HaWsProtocol.Decision.SendAuth -> {
                // Never log the token or the auth payload.
                webSocket.send(HaWsProtocol.authPayload(token))
                SpinLog.i(TAG, "auth sent")
            }
            HaWsProtocol.Decision.Subscribe -> {
                attempt = 0
                SpinLog.i(TAG, "auth ok — subscribing to events")
                subscribe(webSocket, "state_changed")
                subscribe(webSocket, "frigate/events")
                subscribe(webSocket, "frigate.review")
            }
            HaWsProtocol.Decision.AuthInvalid -> {
                SpinLog.e(TAG, "auth invalid — stopping (token rejected)")
                running.set(false)
                generation.incrementAndGet()
                reconnectArmed.set(true)
                reconnectJob?.cancel()
                reconnectJob = null
                webSocket.close(1008, "auth_invalid")
                wsRef.compareAndSet(webSocket, null)
                accessToken = ""
            }
            is HaWsProtocol.Decision.Event -> {
                val ding = decision.ding
                SpinLog.i(TAG, "doorbell event entity=${ding.entityId} state=${ding.newState} src=${ding.source}")
                try {
                    onDoorbell(ding)
                } catch (e: Exception) {
                    SpinLog.e(TAG, "onDoorbell error: ${e.message}", e)
                }
            }
            HaWsProtocol.Decision.Ignore -> Unit
        }
    }

    private fun subscribe(webSocket: WebSocket, eventType: String) {
        val id = msgId.getAndIncrement()
        webSocket.send(HaWsProtocol.subscribePayload(id, eventType))
        SpinLog.d(TAG, "subscribe id=$id event_type=$eventType")
    }

    private fun scheduleReconnect() {
        if (!running.get()) return
        reconnectJob?.cancel()
        reconnectJob = scope.launch {
            attempt++
            val jitter = randomJitterMs(HaWsProtocol.maxJitterMs(attempt))
            val delayMs = HaWsProtocol.reconnectDelayMs(attempt, jitter)
            SpinLog.i(TAG, "reconnect in ${delayMs}ms (attempt=$attempt)")
            delay(delayMs)
            if (!isActive || !running.get()) return@launch
            connect()
        }
    }

    /** Release coroutine scope (call from Activity onDestroy). */
    fun destroy() {
        stop()
        scope.cancel()
    }

    companion object {
        private const val TAG = "HaEventBus"

        fun defaultHttpClient(): OkHttpClient = OkHttpClient.Builder()
            .connectTimeout(10, TimeUnit.SECONDS)
            .readTimeout(0, TimeUnit.SECONDS) // long-lived WS
            .writeTimeout(10, TimeUnit.SECONDS)
            .pingInterval(30, TimeUnit.SECONDS)
            .build()
    }
}
