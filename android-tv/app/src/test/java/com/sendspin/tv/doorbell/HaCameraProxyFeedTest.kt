package com.sendspin.tv.doorbell

import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import okhttp3.Call
import okhttp3.Callback
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import okio.Timeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

@OptIn(ExperimentalCoroutinesApi::class)
class HaCameraProxyFeedTest {

    @Test
    fun `blank config does not open a connection`() = runTest {
        val factory = ScriptedFactory()
        val errors = mutableListOf<String>()
        val feed = HaCameraProxyFeed(
            scope = this,
            http = factory,
            onFrame = {},
            onError = { errors += it },
            ioDispatcher = UnconfinedTestDispatcher(testScheduler),
        )
        feed.start("  ", "token", "camera.front")
        feed.start("http://ha.local", "", "camera.front")
        feed.start("http://ha.local", "token", "  ")
        runCurrent()
        assertEquals(0, factory.created.size)
        assertEquals(3, errors.size)
        assertFalse(feed.isRunning)
    }

    @Test
    fun `stop cancels the in-flight okhttp call`() = runTest {
        val entered = CountDownLatch(1)
        val released = CountDownLatch(1)
        lateinit var blocking: ScriptedCall
        val factory = Call.Factory { req ->
            ScriptedCall(req) { call ->
                blocking = call
                entered.countDown()
                // Block the IO/unconfined execute until stop() cancels.
                while (!call.canceled) {
                    Thread.sleep(5)
                }
                released.countDown()
                throw IOException("Canceled")
            }
        }
        val feed = HaCameraProxyFeed(
            scope = this,
            http = factory,
            onFrame = {},
            ioDispatcher = UnconfinedTestDispatcher(testScheduler),
        )
        // start() launches then execute() blocks this thread if Unconfined runs
        // execute inline. Drive start from a side thread so we can call stop().
        val starter = Thread { feed.start("http://ha.local:8123", "tok", "camera.front") }
        starter.start()
        assertTrue("execute never started", entered.await(2, TimeUnit.SECONDS))
        feed.stop()
        assertTrue("execute did not observe cancel", released.await(2, TimeUnit.SECONDS))
        assertTrue(blocking.canceled)
        starter.join(2_000)
        assertFalse(feed.isRunning)
    }

    @Test
    fun `mjpeg end falls back to snapshot poll and stop ends polling`() = runTest {
        val calls = AtomicInteger(0)
        val statuses = CopyOnWriteArrayList<HaCameraProxyFeed.Status>()
        val jpeg = byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 0x01, 0xFF.toByte(), 0xD9.toByte())
        val mjpeg = buildString {
            append("--frame\r\n")
            append("Content-Type: image/jpeg\r\n")
            append("Content-Length: ${jpeg.size}\r\n")
            append("\r\n")
        }.toByteArray(Charsets.US_ASCII) + jpeg + "\r\n--frame--\r\n".toByteArray()

        val factory = Call.Factory { req ->
            val n = calls.incrementAndGet()
            ScriptedCall(req) {
                if (n == 1) {
                    okResponse(
                        req,
                        body = mjpeg,
                        contentType = "multipart/x-mixed-replace; boundary=frame",
                    )
                } else {
                    okResponse(req, body = jpeg, contentType = "image/jpeg")
                }
            }
        }
        val feed = HaCameraProxyFeed(
            scope = this,
            http = factory,
            snapshotIntervalMs = 1_000L,
            onFrame = {},
            onStatus = { statuses += it },
            ioDispatcher = UnconfinedTestDispatcher(testScheduler),
        )
        feed.start("http://ha.local:8123", "tok", "camera.front_door")
        runCurrent()
        assertTrue(statuses.any { it.mode == HaCameraProxyFeed.Mode.MJPEG })
        assertTrue(statuses.any { it.mode == HaCameraProxyFeed.Mode.SNAPSHOT })
        val afterFallback = calls.get()
        assertTrue("expected snapshot after MJPEG, calls=$afterFallback", afterFallback >= 2)

        advanceTimeBy(3_000)
        runCurrent()
        val whilePolling = calls.get()
        assertTrue(whilePolling > afterFallback)

        feed.stop()
        runCurrent()
        val afterStop = calls.get()
        advanceTimeBy(5_000)
        runCurrent()
        assertEquals("snapshot poll must stop on dismiss", afterStop, calls.get())
    }

    @Test
    fun `garbage jpeg body does not crash the feed`() = runTest {
        val factory = Call.Factory { req ->
            ScriptedCall(req) {
                okResponse(req, body = "definitely-not-a-jpeg".toByteArray(), contentType = "image/jpeg")
            }
        }
        val feed = HaCameraProxyFeed(
            scope = this,
            http = factory,
            snapshotIntervalMs = 10_000L,
            onFrame = { error("decode should not emit") },
            ioDispatcher = UnconfinedTestDispatcher(testScheduler),
        )
        feed.start("http://ha.local:8123", "tok", "camera.front")
        runCurrent()
        // Still in snapshot loop; no exception escaped.
        assertTrue(feed.isRunning)
        feed.stop()
    }

    @Test
    fun `camera request uses bearer header but token is not in the url`() = runTest {
        var seen: Request? = null
        val factory = Call.Factory { req ->
            seen = req
            ScriptedCall(req) { okResponse(req, body = ByteArray(0), contentType = "image/jpeg") }
        }
        val token = "super-secret-ha-token"
        val feed = HaCameraProxyFeed(
            scope = this,
            http = factory,
            snapshotIntervalMs = 10_000L,
            onFrame = {},
            ioDispatcher = UnconfinedTestDispatcher(testScheduler),
        )
        feed.start("http://ha.local:8123", token, "camera.front")
        runCurrent()
        feed.stop()
        val req = seen!!
        assertEquals("Bearer $token", req.header("Authorization"))
        assertFalse(req.url.toString().contains(token))
    }

    private fun okResponse(req: Request, body: ByteArray, contentType: String): Response =
        Response.Builder()
            .request(req)
            .protocol(Protocol.HTTP_1_1)
            .code(200)
            .message("OK")
            .header("Content-Type", contentType)
            .body(body.toResponseBody(contentType.toMediaType()))
            .build()

    private class ScriptedFactory : Call.Factory {
        val created = mutableListOf<ScriptedCall>()
        override fun newCall(request: Request): Call {
            val call = ScriptedCall(request) { error("no script") }
            created += call
            return call
        }
    }

    private class ScriptedCall(
        private val request: Request,
        private val exec: (ScriptedCall) -> Response,
    ) : Call {
        @Volatile var canceled = false
        override fun request(): Request = request
        override fun execute(): Response = exec(this)
        override fun enqueue(responseCallback: Callback) = error("enqueue unused")
        override fun cancel() { canceled = true }
        override fun isExecuted(): Boolean = false
        override fun isCanceled(): Boolean = canceled
        override fun timeout(): Timeout = Timeout.NONE
        override fun clone(): Call = ScriptedCall(request, exec)
    }
}
