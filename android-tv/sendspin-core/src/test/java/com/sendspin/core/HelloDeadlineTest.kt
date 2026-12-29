package com.sendspin.core

import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * server/hello deadline (2026-10-18 kitchen incident: a socket that opened but
 * never got server/hello held the active slot forever and every MA dial-in
 * got 503). Timing runs on virtual time via TestScope.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class HelloDeadlineTest {

    @Test
    fun firesAfterTimeoutWhenHandshakeStillPending() = runTest {
        var fired = 0
        HelloDeadline.arm(this, stillPending = { true }) { fired++ }
        advanceTimeBy(HelloDeadline.HELLO_TIMEOUT_MS - 1)
        runCurrent()
        assertEquals("must not fire before the deadline", 0, fired)
        advanceTimeBy(2)
        runCurrent()
        assertEquals(1, fired)
    }

    @Test
    fun doesNotFireWhenServerHelloArrived() = runTest {
        var helloReceived = false
        var fired = false
        HelloDeadline.arm(this, stillPending = { !helloReceived }) { fired = true }
        advanceTimeBy(3_000)
        helloReceived = true
        advanceTimeBy(HelloDeadline.HELLO_TIMEOUT_MS)
        runCurrent()
        assertFalse(fired)
    }

    @Test
    fun cancelledJobNeverFires() = runTest {
        var fired = false
        val job = HelloDeadline.arm(this, stillPending = { true }) { fired = true }
        advanceTimeBy(5_000)
        job.cancel() // ServerHello / clearConnection path
        advanceTimeBy(HelloDeadline.HELLO_TIMEOUT_MS * 2)
        runCurrent()
        assertFalse(fired)
    }

    @Test
    fun guardEvaluatedAtExpiryNotAtArmTime() = runTest {
        // Armed for socket A; by expiry socket B owns the slot. Must not fire.
        val a = Any()
        val b = Any()
        var active: Any? = a
        var fired = false
        HelloDeadline.arm(this, stillPending = {
            HelloDeadline.shouldDrop(a, active, helloReceived = false)
        }) { fired = true }
        advanceTimeBy(4_000)
        active = b
        advanceTimeBy(HelloDeadline.HELLO_TIMEOUT_MS)
        runCurrent()
        assertFalse(fired)
    }

    @Test
    fun shouldDropDecisionTable() {
        val armed = Any()
        assertTrue(HelloDeadline.shouldDrop(armed, armed, helloReceived = false))
        assertFalse("handshake completed", HelloDeadline.shouldDrop(armed, armed, helloReceived = true))
        assertFalse("slot already freed", HelloDeadline.shouldDrop(armed, null, helloReceived = false))
        assertFalse("newer connection owns slot", HelloDeadline.shouldDrop(armed, Any(), helloReceived = false))
    }

    @Test
    fun describeHolderIsReadable() {
        assertEquals(
            "outbound, held 12345ms, server/hello received=false",
            HelloDeadline.describeHolder("outbound", 12_345, false)
        )
        assertEquals(
            "unknown holder (handshake not yet open)",
            HelloDeadline.describeHolder(null, null, null)
        )
        assertEquals(
            "outbound (not yet open), held ?, server/hello received=false",
            HelloDeadline.describeHolder("outbound (not yet open)", null, false)
        )
    }

    /**
     * The inbound drop must end the reader loop even if the peer never answers
     * the close frame: closeWithCode sends 0x88 + code and closes the Socket.
     */
    @Test
    fun inboundCloseWithCodeEndsLoopWithoutPeerEcho() {
        ServerSocket(0, 1, InetAddress.getLoopbackAddress()).use { server ->
            // The "peer" (MA stand-in) connects and then stays silent.
            val peer = Socket(InetAddress.getLoopbackAddress(), server.localPort)
            val accepted = server.accept()
            val ws = SimpleSocketWebSocket(accepted) { }
            val loopEnded = CountDownLatch(1)
            Thread { ws.loop(); loopEnded.countDown() }.start()

            ws.closeWithCode(HelloDeadline.CLOSE_CODE, HelloDeadline.CLOSE_REASON)

            assertTrue("reader loop must exit without a close echo",
                loopEnded.await(2, TimeUnit.SECONDS))
            assertFalse(ws.isOpen)

            // Peer sees a close frame carrying 4002 "hello timeout".
            peer.soTimeout = 2_000
            val input = peer.getInputStream()
            assertEquals(0x88, input.read())
            val len = input.read()
            val body = ByteArray(len).also { var r = 0; while (r < len) r += input.read(it, r, len - r) }
            val code = ((body[0].toInt() and 0xFF) shl 8) or (body[1].toInt() and 0xFF)
            assertEquals(HelloDeadline.CLOSE_CODE, code)
            assertEquals(HelloDeadline.CLOSE_REASON, String(body, 2, len - 2))
            peer.close()
        }
    }
}
