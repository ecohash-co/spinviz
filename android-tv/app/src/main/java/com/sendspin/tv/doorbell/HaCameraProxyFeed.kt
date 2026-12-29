package com.sendspin.tv.doorbell

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import com.sendspin.core.ha.HaClient
import com.sendspin.logging.SpinLog
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import okhttp3.Call
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import kotlin.coroutines.coroutineContext

/**
 * Live HA camera_proxy feed for the doorbell overlay (Issue 7 phase 1b).
 *
 * Strategy (prefer HA camera proxy only):
 * 1. Open `GET /api/camera_proxy/{entity}` with `Accept: multipart/x-mixed-replace`
 * 2. If response is multipart MJPEG → stream frames as they arrive
 * 3. Else if single JPEG → show it, then **poll ~1 Hz** for fresh snapshots
 * 4. On stream failure mid-flight → fall back to snapshot poll for the rest of the session
 *
 * Token is used only as Bearer auth and never logged.
 */
class HaCameraProxyFeed(
    private val scope: CoroutineScope,
    private val http: Call.Factory = defaultHttpClient(),
    private val snapshotIntervalMs: Long = SNAPSHOT_INTERVAL_MS,
    private val onFrame: (Bitmap) -> Unit,
    private val onStatus: (Status) -> Unit = {},
    private val onError: (String) -> Unit = {},
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
) {
    enum class Mode { IDLE, MJPEG, SNAPSHOT }
    data class Status(val mode: Mode, val detail: String = "")

    private val running = AtomicBoolean(false)
    private var job: Job? = null
    private val activeCall = AtomicReference<Call?>(null)

    val isRunning: Boolean get() = running.get()

    fun start(baseUrlRaw: String, token: String, cameraEntity: String) {
        stop()
        val base = HaClient.normalizeBaseUrl(baseUrlRaw)
        val entity = cameraEntity.trim()
        if (base.isBlank() || token.isBlank() || entity.isBlank()) {
            onError("camera not configured")
            return
        }
        running.set(true)
        onStatus(Status(Mode.IDLE, "connecting"))
        job = scope.launch(ioDispatcher) {
            try {
                val streamed = tryMjpeg(base, token, entity)
                if (!isActive || !running.get()) return@launch
                if (!streamed) {
                    snapshotLoop(base, token, entity)
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                if (running.get() && isActive) {
                    SpinLog.w(TAG, "feed error: ${e.message}")
                    onError(e.message ?: "camera error")
                    // Last-ditch snapshot loop.
                    runCatching { snapshotLoop(base, token, entity) }
                }
            } finally {
                running.set(false)
                onStatus(Status(Mode.IDLE, "stopped"))
            }
        }
    }

    fun stop() {
        running.set(false)
        activeCall.getAndSet(null)?.cancel()
        job?.cancel()
        job = null
    }

    /**
     * @return true if MJPEG ran until cancelled (caller should not also poll);
     *         false if we should fall back to snapshot loop.
     */
    private suspend fun tryMjpeg(base: String, token: String, entity: String): Boolean {
        val req = HaClient.buildCameraProxyStreamRequest(base, token, entity)
        val resp = try {
            executeCall(req)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            SpinLog.w(TAG, "mjpeg connect failed: ${e.message}")
            return false
        }
        resp.use { response ->
            if (!response.isSuccessful) {
                SpinLog.w(TAG, "mjpeg HTTP ${response.code}")
                return false
            }
            val contentType = response.header("Content-Type")
            if (MjpegStreamParser.isMultipart(contentType)) {
                val boundary = MjpegStreamParser.parseBoundary(contentType)
                if (boundary == null) {
                    SpinLog.w(TAG, "multipart without boundary")
                    return false
                }
                onStatus(Status(Mode.MJPEG, "streaming"))
                SpinLog.i(TAG, "camera_proxy MJPEG entity=$entity")
                return streamMjpeg(response, boundary, entity)
            }
            // Single image response on the "stream" request — decode once then
            // tell caller to poll (connection already closed after body).
            if (MjpegStreamParser.isJpeg(contentType) || contentType.isNullOrBlank()) {
                val bytes = response.body?.bytes()
                if (bytes != null && bytes.isNotEmpty()) {
                    decodeAndEmit(bytes)
                    SpinLog.i(TAG, "camera_proxy single JPEG → snapshot poll entity=$entity")
                }
                return false
            }
            SpinLog.w(TAG, "unexpected Content-Type: $contentType")
            return false
        }
    }

    /**
     * @return true if exited because cancelled (clean); false if stream died early.
     */
    private suspend fun streamMjpeg(response: Response, boundary: String, entity: String): Boolean {
        val body = response.body ?: return false
        val input = body.byteStream()
        var frames = 0
        return try {
            while (running.get()) {
                coroutineContext.ensureActive()
                val frame = MjpegStreamParser.readNextFrame(input, boundary) ?: break
                decodeAndEmit(frame.jpegBytes)
                frames++
            }
            val clean = !running.get()
            if (!clean) {
                SpinLog.w(TAG, "MJPEG ended after $frames frames entity=$entity — fallback poll")
            }
            clean
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            SpinLog.w(TAG, "MJPEG read error after $frames frames: ${e.message}")
            false
        }
    }

    private fun executeCall(req: Request): Response {
        val call = http.newCall(req)
        activeCall.set(call)
        return try {
            call.execute()
        } catch (e: Exception) {
            if (e is CancellationException) throw e
            if (call.isCanceled() || !running.get()) {
                throw CancellationException("camera call cancelled").apply { initCause(e) }
            }
            throw e
        }
    }

    private suspend fun snapshotLoop(base: String, token: String, entity: String) {
        onStatus(Status(Mode.SNAPSHOT, "poll ${snapshotIntervalMs}ms"))
        SpinLog.i(TAG, "camera_proxy snapshot ~${snapshotIntervalMs}ms entity=$entity")
        while (running.get()) {
            coroutineContext.ensureActive()
            val ok = fetchOneSnapshot(base, token, entity)
            if (!ok) {
                onError("snapshot failed")
            }
            if (!running.get()) break
            delay(snapshotIntervalMs)
        }
    }

    private fun fetchOneSnapshot(base: String, token: String, entity: String): Boolean {
        return try {
            val req = HaClient.buildCameraProxyRequest(base, token, entity)
            executeCall(req).use { resp ->
                if (!resp.isSuccessful) {
                    SpinLog.w(TAG, "snapshot HTTP ${resp.code}")
                    return false
                }
                val bytes = resp.body?.bytes() ?: return false
                decodeAndEmit(bytes)
                true
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            SpinLog.w(TAG, "snapshot error: ${e.message}")
            false
        }
    }

    private fun decodeAndEmit(jpeg: ByteArray) {
        val bmp = runCatching {
            BitmapFactory.decodeByteArray(jpeg, 0, jpeg.size)
        }.getOrNull() ?: return
        runCatching { onFrame(bmp) }
    }

    companion object {
        private const val TAG = "HaCameraProxyFeed"
        const val SNAPSHOT_INTERVAL_MS = 1_000L

        fun defaultHttpClient(): OkHttpClient = OkHttpClient.Builder()
            .connectTimeout(5, TimeUnit.SECONDS)
            // Long-lived MJPEG: no read timeout; snapshot path uses short calls.
            .readTimeout(0, TimeUnit.SECONDS)
            .writeTimeout(5, TimeUnit.SECONDS)
            .build()
    }
}
