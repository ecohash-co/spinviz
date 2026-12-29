package com.sendspin.tv.ha

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.net.Socket
import java.nio.charset.StandardCharsets
import java.util.concurrent.atomic.AtomicReference

class HaPairingServerTest {

    @Test
    fun `GET pair page does not contain the session code`() {
        val server = HaPairingServer(onTokenReceived = {})
        val session = server.start()
        assertNotNull(session)
        try {
            val root = rawExchange(session!!.port, "GET / HTTP/1.0\r\n\r\n")
            val pair = rawExchange(session.port, "GET /pair HTTP/1.0\r\n\r\n")
            assertTrue(root.contains("200 OK"))
            assertFalse(root.contains(session.code))
            assertFalse(root.contains("TV shows code"))
            assertFalse(pair.contains(session.code))
            assertFalse(pair.contains("TV shows code"))
        } finally {
            server.stop()
        }
    }

    @Test
    fun `GET with code query prefills without disclosing a TV hint`() {
        val server = HaPairingServer(onTokenReceived = {})
        val session = server.start()!!
        try {
            val html = rawExchange(session.port, "GET /pair?code=${session.code} HTTP/1.0\r\n\r\n")
            assertTrue(html.contains("value=\"${session.code}\""))
            assertFalse(html.contains("TV shows code"))
        } finally {
            server.stop()
        }
    }

    @Test
    fun `oversized request line is 400`() {
        val server = HaPairingServer(onTokenReceived = {})
        val session = server.start()!!
        try {
            val path = "/" + "A".repeat(HaPairingHttp.MAX_LINE_LENGTH)
            val resp = rawExchange(session.port, "GET $path HTTP/1.0\r\n\r\n")
            assertTrue(resp.contains("400"))
        } finally {
            server.stop()
        }
    }

    @Test
    fun `too many headers is 400`() {
        val server = HaPairingServer(onTokenReceived = {})
        val session = server.start()!!
        try {
            val headers = buildString {
                repeat(HaPairingHttp.MAX_HEADER_COUNT + 5) { append("X-H$it: 1\r\n") }
            }
            val resp = rawExchange(session.port, "GET / HTTP/1.0\r\n$headers\r\n")
            assertTrue(resp.contains("400"))
        } finally {
            server.stop()
        }
    }

    @Test
    fun `wrong codes lock out and tear the server down`() {
        val server = HaPairingServer(onTokenReceived = {})
        val session = server.start()!!
        try {
            val token = "t".repeat(24)
            repeat(HaPairingSession.DEFAULT_MAX_FAILED_ATTEMPTS - 1) {
                val resp = postPair(session.port, code = "000000", token = token)
                assertTrue(resp.contains("403"))
                assertTrue(server.isRunning)
            }
            val last = postPair(session.port, code = "000000", token = token)
            assertTrue(last.contains("403"))
            waitUntil({ !server.isRunning }, timeoutMs = 3_000)
            assertFalse(server.isRunning)
        } finally {
            server.stop()
        }
    }

    @Test
    fun `server stops after TTL without a client`() {
        val ended = AtomicReference<String?>(null)
        val server = HaPairingServer(onTokenReceived = {}, onSessionEnded = { ended.set(it) })
        assertNotNull(server.start(ttlMs = 200))
        waitUntil({ !server.isRunning }, timeoutMs = 3_000)
        assertFalse(server.isRunning)
        assertEquals("expired", ended.get())
    }

    @Test
    fun `POST with matching code delivers the token`() {
        val received = AtomicReference<String?>(null)
        val server = HaPairingServer(onTokenReceived = { received.set(it) })
        val session = server.start()!!
        try {
            val token = "a".repeat(24)
            val resp = postPair(session.port, code = session.code, token = token)
            assertTrue(resp.contains("200"))
            assertEquals(token, received.get())
            waitUntil({ !server.isRunning }, timeoutMs = 3_000)
        } finally {
            server.stop()
        }
    }

    private fun postPair(port: Int, code: String, token: String): String {
        val body = "code=$code&token=$token"
        return rawExchange(port, "POST /pair HTTP/1.0\r\nContent-Length: ${body.length}\r\n\r\n$body")
    }

    private fun rawExchange(port: Int, payload: String): String {
        Socket("127.0.0.1", port).use { sock ->
            sock.soTimeout = 3_000
            val out = sock.getOutputStream()
            out.write(payload.toByteArray(StandardCharsets.US_ASCII))
            out.flush()
            return sock.getInputStream().readBytes().toString(StandardCharsets.UTF_8)
        }
    }

    private fun waitUntil(condition: () -> Boolean, timeoutMs: Long) {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < deadline) {
            if (condition()) return
            Thread.sleep(50)
        }
        assertTrue("timed out waiting for condition", condition())
    }
}
