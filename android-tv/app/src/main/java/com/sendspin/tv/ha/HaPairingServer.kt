package com.sendspin.tv.ha

import android.content.Context
import android.net.wifi.WifiManager
import com.sendspin.logging.SpinLog
import java.io.InputStreamReader
import java.net.Inet4Address
import java.net.NetworkInterface
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketTimeoutException
import java.net.URLDecoder
import java.nio.charset.StandardCharsets
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

/**
 * Tiny on-demand HTTP server for HA long-lived-token pairing (Issue 6).
 *
 * Starts on a random free port, serves a one-page form, accepts a single POST
 * with the pairing code + token, then shuts down. Token is delivered via
 * [onTokenReceived] and stored only in [com.sendspin.tv.prefs.HaPrefs].
 *
 * Not a general web stack — intentionally minimal so it ships with zero new
 * dependencies (plain ServerSocket + HTTP/1.0).
 */
class HaPairingServer(
    private val onTokenReceived: (token: String) -> Unit,
    private val onSessionEnded: (reason: String) -> Unit = {},
) {
    companion object {
        private const val TAG = "HaPairingServer"
        private const val READ_TIMEOUT_MS = 15_000
        private const val ACCEPT_POLL_MS = 1_000
        private const val MAX_BODY_CHARS = 8_192
    }

    private val running = AtomicBoolean(false)
    private val sessionRef = AtomicReference<HaPairingSession?>(null)
    private val sessionLock = Any()
    @Volatile private var serverSocket: ServerSocket? = null
    @Volatile private var acceptThread: Thread? = null

    val session: HaPairingSession? get() = sessionRef.get()
    val isRunning: Boolean get() = running.get()

    /**
     * Start listening. Returns the active session (code + port) or null on failure.
     */
    fun start(ttlMs: Long = HaPairingSession.DEFAULT_TTL_MS): HaPairingSession? {
        if (!running.compareAndSet(false, true)) {
            return sessionRef.get()
        }
        return try {
            val ss = ServerSocket(0) // random free port
            ss.soTimeout = ACCEPT_POLL_MS
            serverSocket = ss
            val minted = HaPairingSession.mint(port = ss.localPort, ttlMs = ttlMs)
            sessionRef.set(minted)
            acceptThread = Thread({ acceptLoop(ss) }, "HaPairingServer").also {
                it.isDaemon = true
                it.start()
            }
            SpinLog.i(TAG, "Pairing server started on port ${minted.port}")
            minted
        } catch (e: Exception) {
            running.set(false)
            SpinLog.e(TAG, "Failed to start pairing server: ${e.message}")
            null
        }
    }

    fun stop(reason: String = "stopped") {
        if (!running.compareAndSet(true, false)) return
        try { serverSocket?.close() } catch (_: Exception) {}
        serverSocket = null
        acceptThread = null
        sessionRef.set(null)
        onSessionEnded(reason)
        SpinLog.i(TAG, "Pairing server stopped ($reason)")
    }

    private fun acceptLoop(ss: ServerSocket) {
        while (running.get()) {
            val s = sessionRef.get()
            if (s == null || s.used || s.isExpired() || s.isLockedOut) {
                val reason = when {
                    s?.used == true -> "paired"
                    s?.isLockedOut == true -> "lockout"
                    else -> "expired"
                }
                stop(reason)
                break
            }
            val socket = try {
                ss.accept()
            } catch (_: SocketTimeoutException) {
                continue
            } catch (_: Exception) {
                break
            }
            try {
                handleClient(socket)
            } catch (e: Exception) {
                SpinLog.w(TAG, "Client error: ${e.message}")
            } finally {
                try { socket.close() } catch (_: Exception) {}
            }
        }
    }

    private fun handleClient(socket: Socket) {
        socket.soTimeout = READ_TIMEOUT_MS
        val reader = InputStreamReader(socket.getInputStream(), StandardCharsets.UTF_8)
        val requestLine = when (val line = HaPairingHttp.readLine(reader)) {
            HaPairingHttp.ReadLine.Eof -> return
            HaPairingHttp.ReadLine.TooLong -> {
                writeResponse(socket, 400, "text/plain", "Bad request")
                return
            }
            is HaPairingHttp.ReadLine.Ok -> line.line
        }
        val parts = requestLine.split(" ")
        if (parts.size < 2) {
            writeResponse(socket, 400, "text/plain", "Bad request")
            return
        }
        val method = parts[0].uppercase()
        val pathAndQuery = parts[1]
        val path = pathAndQuery.substringBefore('?')
        val query = pathAndQuery.substringAfter('?', missingDelimiterValue = "")

        val headers = HaPairingHttp.drainHeaders(reader)
        if (headers.tooLarge) {
            writeResponse(socket, 400, "text/plain", "Bad request")
            return
        }
        val contentLength = headers.contentLength

        when {
            method == "GET" && (path == "/" || path == "/pair") -> {
                val prefill = parseQuery(query)["code"].orEmpty()
                val remain = sessionRef.get()?.remainingSeconds() ?: 0
                writeResponse(socket, 200, "text/html; charset=utf-8", HaPairingHttp.pairHtml(prefill, remain))
            }
            method == "POST" && path == "/pair" -> {
                val body = if (contentLength > 0) {
                    val buf = CharArray(contentLength.coerceAtMost(MAX_BODY_CHARS))
                    val n = reader.read(buf, 0, buf.size)
                    if (n > 0) String(buf, 0, n) else ""
                } else ""
                val form = parseQuery(body)
                val code = form["code"].orEmpty()
                val token = form["token"].orEmpty().trim()
                if (token.isBlank() || token.length < 20) {
                    writeResponse(socket, 400, "text/html; charset=utf-8", HaPairingHttp.resultHtml(false, "Token looks too short. Paste the full HA long-lived token."))
                    return
                }
                val outcome = synchronized(sessionLock) {
                    val current = sessionRef.get()
                    if (current == null) {
                        null
                    } else {
                        val next = current.accept(code)
                        sessionRef.set(next.session)
                        next
                    }
                }
                if (outcome == null) {
                    writeResponse(socket, 410, "text/html; charset=utf-8", HaPairingHttp.resultHtml(false, "Session gone. Start pairing again on the TV."))
                    return
                }
                when (outcome) {
                    is PairingAttempt.Accepted -> {
                        onTokenReceived(token)
                        writeResponse(socket, 200, "text/html; charset=utf-8", HaPairingHttp.resultHtml(true, "Token saved on the TV. You can close this page."))
                    }
                    is PairingAttempt.LockedOut -> {
                        writeResponse(socket, 403, "text/html; charset=utf-8", HaPairingHttp.resultHtml(false, "Too many attempts. Start pairing again on the TV."))
                    }
                    is PairingAttempt.Rejected -> {
                        writeResponse(socket, 403, "text/html; charset=utf-8", HaPairingHttp.resultHtml(false, "Wrong or expired pairing code."))
                    }
                }
            }
            else -> writeResponse(socket, 404, "text/plain", "Not found")
        }
    }

    private fun writeResponse(socket: Socket, code: Int, contentType: String, body: String) {
        val bytes = body.toByteArray(StandardCharsets.UTF_8)
        val status = when (code) {
            200 -> "200 OK"
            400 -> "400 Bad Request"
            403 -> "403 Forbidden"
            404 -> "404 Not Found"
            410 -> "410 Gone"
            else -> "$code"
        }
        val header = buildString {
            append("HTTP/1.0 $status\r\n")
            append("Content-Type: $contentType\r\n")
            append("Content-Length: ${bytes.size}\r\n")
            append("Connection: close\r\n")
            append("\r\n")
        }
        val out = socket.getOutputStream()
        out.write(header.toByteArray(StandardCharsets.US_ASCII))
        out.write(bytes)
        out.flush()
    }

    private fun parseQuery(raw: String): Map<String, String> {
        if (raw.isBlank()) return emptyMap()
        return raw.split('&').mapNotNull { part ->
            val i = part.indexOf('=')
            if (i < 0) return@mapNotNull null
            val k = URLDecoder.decode(part.substring(0, i), "UTF-8")
            val v = URLDecoder.decode(part.substring(i + 1), "UTF-8")
            k to v
        }.toMap()
    }
}

/**
 * Best-effort LAN IPv4 for the pairing QR. Prefers Wi-Fi, then any non-loopback IPv4.
 */
object HaLanAddress {
    fun resolve(context: Context): String? {
        // 1) WifiManager (common on Ethernet-less boxes; also works when Wi-Fi is up)
        try {
            val wm = context.applicationContext.getSystemService(Context.WIFI_SERVICE) as? WifiManager
            @Suppress("DEPRECATION")
            val ip = wm?.connectionInfo?.ipAddress ?: 0
            if (ip != 0) {
                return String.format(
                    "%d.%d.%d.%d",
                    ip and 0xff,
                    ip shr 8 and 0xff,
                    ip shr 16 and 0xff,
                    ip shr 24 and 0xff,
                )
            }
        } catch (_: Exception) {}

        // 2) NetworkInterface scan
        try {
            val ifaces = NetworkInterface.getNetworkInterfaces() ?: return null
            for (iface in ifaces) {
                if (!iface.isUp || iface.isLoopback) continue
                for (addr in iface.inetAddresses) {
                    if (addr is Inet4Address && !addr.isLoopbackAddress) {
                        return addr.hostAddress
                    }
                }
            }
        } catch (_: Exception) {}
        return null
    }
}
