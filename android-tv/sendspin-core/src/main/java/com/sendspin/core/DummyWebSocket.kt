package com.sendspin.core

import okhttp3.Request
import okhttp3.WebSocket
import okio.ByteString

/**
 * Bridge WebSocket that delegates send() calls to a SimpleSocketWebSocket.
 * Used for inbound connections where the server connects to us.
 */
internal class BridgeWebSocket(
    private val simpleWs: SimpleSocketWebSocket
) : WebSocket {
    /**
     * Check if the underlying WebSocket is still open.
     */
    val isOpen: Boolean
        get() = simpleWs.isOpen

    override fun request(): Request = throw UnsupportedOperationException()
    override fun queueSize(): Long = 0
    override fun send(text: String): Boolean {
        return simpleWs.sendText(text)
    }
    override fun send(bytes: ByteString): Boolean = simpleWs.sendBinary(bytes.toByteArray())
    override fun close(code: Int, reason: String?): Boolean {
        // Actually close the socket. The old no-op left dead inbound sockets
        // wedging the client — activeWebSocket never cleared and every new
        // inbound connection got 503'd forever. Send the close frame so the
        // peer learns why (e.g. 4002 hello timeout), then close the Socket
        // without waiting for an echo so the reader loop always exits.
        simpleWs.closeWithCode(code, reason)
        return true
    }
    override fun cancel() {
        simpleWs.close()
    }
}
