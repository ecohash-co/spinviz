package com.sendspin.tv.doorbell

import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import okhttp3.Request
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okio.ByteString
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException

@OptIn(ExperimentalCoroutinesApi::class)
class HaEventBusTest {

    private val token = "test-token-DO-NOT-LOG"

    @Test
    fun `blank base or token never opens a socket`() = runTest {
        var opens = 0
        val bus = newBus(open = { _, _ ->
            opens++
            FakeWebSocket()
        })
        bus.start("", token)
        bus.start("http://ha.local:8123", "")
        bus.start("   ", "   ")
        runCurrent()
        assertEquals(0, opens)
        assertFalse(bus.isRunning)
    }

    @Test
    fun `auth_invalid stops and does not reconnect`() = runTest {
        val sockets = mutableListOf<FakeWebSocket>()
        var listener: WebSocketListener? = null
        val bus = newBus(open = { _, l ->
            listener = l
            FakeWebSocket().also { sockets.add(it) }
        })
        bus.start("http://ha.local:8123", token)
        runCurrent()
        assertEquals(1, sockets.size)
        assertTrue(bus.isRunning)

        listener!!.onMessage(sockets[0], """{"type":"auth_required"}""")
        listener!!.onMessage(sockets[0], """{"type":"auth_invalid"}""")
        runCurrent()
        assertFalse(bus.isRunning)
        assertEquals(1008, sockets[0].closeCode)

        advanceTimeBy(60_000)
        runCurrent()
        assertEquals("auth_invalid must not hot-loop reconnect", 1, sockets.size)
    }

    @Test
    fun `failure reconnects with backoff then reset on auth_ok`() = runTest {
        val sockets = mutableListOf<FakeWebSocket>()
        var listener: WebSocketListener? = null
        val bus = newBus(
            jitter = { 0L },
            open = { _, l ->
                listener = l
                FakeWebSocket().also { sockets.add(it) }
            },
        )
        bus.start("http://ha.local:8123", token)
        runCurrent()
        listener!!.onFailure(sockets[0], IOException("boom"), null)
        runCurrent()
        assertEquals(1, sockets.size)

        advanceTimeBy(999)
        runCurrent()
        assertEquals("must wait full 1s backoff", 1, sockets.size)
        advanceTimeBy(1)
        runCurrent()
        assertEquals(2, sockets.size)

        listener!!.onFailure(sockets[1], IOException("boom2"), null)
        advanceTimeBy(1_999)
        runCurrent()
        assertEquals(2, sockets.size)
        advanceTimeBy(1)
        runCurrent()
        assertEquals(3, sockets.size)

        listener!!.onMessage(sockets[2], """{"type":"auth_ok"}""")
        listener!!.onFailure(sockets[2], IOException("later"), null)
        advanceTimeBy(1_000)
        runCurrent()
        assertEquals(4, sockets.size)
    }

    @Test
    fun `stop after open does not reconnect`() = runTest {
        val sockets = mutableListOf<FakeWebSocket>()
        var listener: WebSocketListener? = null
        val bus = newBus(open = { _, l ->
            listener = l
            FakeWebSocket().also { sockets.add(it) }
        })
        bus.start("http://ha.local:8123", token)
        runCurrent()
        bus.stop()
        listener!!.onClosed(sockets[0], 1000, "stop")
        advanceTimeBy(60_000)
        runCurrent()
        assertEquals(1, sockets.size)
        assertFalse(bus.isRunning)
        assertEquals(1000, sockets[0].closeCode)
    }

    @Test
    fun `malformed and unexpected messages do not crash or emit`() = runTest {
        val events = mutableListOf<DoorbellEvent>()
        val ws = FakeWebSocket()
        val bus = newBus(onEvent = { events.add(it) }, open = { _, _ -> ws })
        bus.start("http://ha.local:8123", token)
        runCurrent()
        bus.handleMessage(ws, "{not json", token)
        bus.handleMessage(ws, """{"type":"pong"}""", token)
        bus.handleMessage(ws, """{"type":"result","success":false,"id":3}""", token)
        assertTrue(events.isEmpty())
    }

    @Test
    fun `throwing listener does not kill the bus`() = runTest {
        val ws = FakeWebSocket()
        var calls = 0
        val bus = newBus(
            onEvent = {
                calls++
                error("listener boom")
            },
            open = { _, _ -> ws },
        )
        bus.start("http://ha.local:8123", token)
        runCurrent()
        bus.handleMessage(ws, DING_JSON, token)
        bus.handleMessage(ws, DING_JSON, token)
        assertEquals(2, calls)
        assertTrue(bus.isRunning)
    }

    @Test
    fun `auth payload is sent but never equal to a log-safe phrase`() = runTest {
        val ws = FakeWebSocket()
        val bus = newBus(open = { _, _ -> ws })
        bus.start("http://ha.local:8123", token)
        runCurrent()
        bus.handleMessage(ws, """{"type":"auth_required"}""", token)
        assertEquals(1, ws.sent.size)
        assertTrue(ws.sent[0].contains(token))
        assertTrue(HaWsProtocol.messageLooksLikeSecret(ws.sent[0], token))
        assertFalse(HaWsProtocol.messageLooksLikeSecret("auth sent", token))
    }

    @Test
    fun `auth_ok subscribes to state_changed and frigate types`() = runTest {
        val ws = FakeWebSocket()
        val bus = newBus(open = { _, _ -> ws })
        bus.start("http://ha.local:8123", token)
        runCurrent()
        bus.handleMessage(ws, """{"type":"auth_ok"}""", token)
        assertEquals(3, ws.sent.size)
        assertTrue(ws.sent.any { it.contains("state_changed") })
        assertTrue(ws.sent.any { it.contains("frigate/events") })
        assertTrue(ws.sent.any { it.contains("frigate.review") })
    }

    @Test
    fun `onFailure and onClosed together schedule only one reconnect`() = runTest {
        val sockets = mutableListOf<FakeWebSocket>()
        var listener: WebSocketListener? = null
        val bus = newBus(
            jitter = { 0L },
            open = { _, l ->
                listener = l
                FakeWebSocket().also { sockets.add(it) }
            },
        )
        bus.start("http://ha.local:8123", token)
        runCurrent()
        listener!!.onFailure(sockets[0], IOException("x"), null)
        listener!!.onClosed(sockets[0], 1006, "abnormal")
        advanceTimeBy(1_000)
        runCurrent()
        assertEquals(2, sockets.size)
    }

    private fun TestScope.newBus(
        onEvent: (DoorbellEvent) -> Unit = {},
        jitter: (Long) -> Long = { 0L },
        open: (Request, WebSocketListener) -> WebSocket,
    ): HaEventBus = HaEventBus(
        onDoorbell = onEvent,
        watchedEntities = { setOf("binary_sensor.front_door_ding") },
        scope = this,
        openSocket = open,
        randomJitterMs = jitter,
    )

    private class FakeWebSocket : WebSocket {
        val sent = mutableListOf<String>()
        var closeCode: Int? = null
        var canceled = false

        override fun request(): Request =
            Request.Builder().url("ws://ha.local/api/websocket").build()

        override fun queueSize(): Long = 0
        override fun send(text: String): Boolean {
            sent += text
            return true
        }
        override fun send(bytes: ByteString): Boolean = false
        override fun close(code: Int, reason: String?): Boolean {
            closeCode = code
            return true
        }
        override fun cancel() {
            canceled = true
        }
    }

    companion object {
        private val DING_JSON = """
            {
              "type":"event",
              "event":{
                "event_type":"state_changed",
                "data":{
                  "entity_id":"binary_sensor.front_door_ding",
                  "old_state":{"state":"off"},
                  "new_state":{"state":"on"}
                }
              }
            }
        """.trimIndent()
    }
}
