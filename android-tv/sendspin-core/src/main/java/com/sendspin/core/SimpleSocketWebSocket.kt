package com.sendspin.core

import com.sendspin.logging.SpinLog
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.io.OutputStream
import java.net.Socket
import java.util.concurrent.TimeUnit
import kotlin.concurrent.withLock

/**
 * Minimal WebSocket frame reader/writer for inbound sockets.
 *
 * The server (MA/aiosendspin) is the one that dials us on the primary path, so
 * inbound frames may be masked. All outbound writes go through [writeLock] so a
 * whole frame is emitted atomically — interleaving two frames on the wire makes
 * aiohttp raise WSMsgType.ERROR and drop the link (the "random drop after an
 * activity spike" signature, since stream/start IS an activity spike).
 */
class SimpleSocketWebSocket(
    private val socket: Socket,
    private val onMessage: (Message) -> Unit
) {
    sealed class Message {
        data class Text(val text: String) : Message()
        data class Binary(val bytes: ByteArray) : Message()
    }

    // Serializes whole-frame writes across all writer threads (timeSync thread,
    // reader-loop client/state, sendCommand coroutines, pong responder).
    private val writeLock = java.util.concurrent.locks.ReentrantLock()

    /**
     * Check if the WebSocket is still open (socket not closed).
     */
    val isOpen: Boolean
        get() = !socket.isClosed && socket.isConnected

    fun loop() {
        val input = socket.getInputStream()
        var binaryFrames = 0
        var textFrames = 0
        // Fragmentation reassembly state.
        var fragmentOpcode = -1
        val fragmentBuffer = ByteArrayOutputStream()
        try {
            while (!socket.isClosed) {
                val frame = readFrame(input)
                if (frame == null) {
                    SpinLog.i(TAG, "loop: readFrame returned null (EOF). text=$textFrames binary=$binaryFrames")
                    break
                }
                when (frame.opcode) {
                    0x0 -> {
                        // Continuation of a fragmented text/binary message.
                        if (fragmentOpcode == -1) {
                            SpinLog.w(TAG, "loop: continuation frame with no start — dropping")
                        } else {
                            fragmentBuffer.write(frame.payload)
                            if (frame.fin) {
                                dispatchAssembled(fragmentOpcode, fragmentBuffer.toByteArray()).let { kind ->
                                    if (kind == 0x1) textFrames++ else binaryFrames++
                                }
                                fragmentOpcode = -1
                                fragmentBuffer.reset()
                            }
                        }
                    }
                    0x1, 0x2 -> {
                        if (!frame.fin) {
                            // Start of a fragmented message — buffer and wait.
                            fragmentOpcode = frame.opcode
                            fragmentBuffer.reset()
                            fragmentBuffer.write(frame.payload)
                        } else {
                            if (frame.opcode == 0x1) {
                                textFrames++
                                onMessage(Message.Text(String(frame.payload)))
                            } else {
                                binaryFrames++
                                if (binaryFrames <= 3 || binaryFrames % 100 == 0) {
                                    SpinLog.d(TAG, "loop: binary frame #$binaryFrames size=${frame.payload.size}")
                                }
                                try {
                                    onMessage(Message.Binary(frame.payload))
                                } catch (e: Exception) {
                                    SpinLog.e(TAG, "loop: binary onMessage threw: ${e.javaClass.simpleName}: ${e.message}")
                                }
                            }
                        }
                    }
                    0x8 -> {
                        val reason = if (frame.payload.size >= 2) {
                            val code = ((frame.payload[0].toInt() and 0xFF) shl 8) or (frame.payload[1].toInt() and 0xFF)
                            val msg = if (frame.payload.size > 2) String(frame.payload, 2, frame.payload.size - 2) else ""
                            "code=$code msg=$msg"
                        } else "no payload"
                        SpinLog.i(TAG, "loop: close frame received ($reason). text=$textFrames binary=$binaryFrames")
                        // Echo the close so aiohttp completes its handshake
                        // rather than blocking on ws_close (10s) at shutdown.
                        echoClose(frame.payload)
                        break
                    }
                    0x9 -> sendPong(frame.payload)
                    0xA -> { /* pong — ignore */ }
                    else -> SpinLog.d(TAG, "loop: unknown opcode ${frame.opcode} size=${frame.payload.size}")
                }
            }
        } catch (e: Exception) {
            SpinLog.w(TAG, "Socket loop error: ${e.javaClass.simpleName}: ${e.message}. text=$textFrames binary=$binaryFrames")
        } finally {
            SpinLog.i(TAG, "loop: exiting finally. text=$textFrames binary=$binaryFrames")
            try { socket.close() } catch (_: Exception) {}
        }
    }

    /** Deliver a reassembled fragmented message; returns the effective opcode. */
    private fun dispatchAssembled(opcode: Int, payload: ByteArray): Int {
        if (opcode == 0x1) {
            onMessage(Message.Text(String(payload)))
        } else {
            try {
                onMessage(Message.Binary(payload))
            } catch (e: Exception) {
                SpinLog.e(TAG, "loop: assembled binary onMessage threw: ${e.message}")
            }
        }
        return opcode
    }

    private data class Frame(val opcode: Int, val fin: Boolean, val payload: ByteArray)

    /** Read a byte or throw EOFException so truncated frames don't silently corrupt. */
    private fun InputStream.readByteOrEof(): Int {
        val b = read()
        if (b == -1) throw java.io.EOFException("unexpected EOF in frame header")
        return b
    }

    private fun readFrame(input: InputStream): Frame? {
        val b1 = input.read()
        if (b1 == -1) return null
        val b2 = input.read()
        if (b2 == -1) return null

        val fin = (b1 and 0x80) != 0
        val opcode = b1 and 0x0F
        var length = b2 and 0x7F
        if (length == 126) {
            length = (input.readByteOrEof() shl 8) or input.readByteOrEof()
        } else if (length == 127) {
            var len = 0L
            repeat(8) { len = (len shl 8) or (input.readByteOrEof().toLong() and 0xFF) }
            length = len.toInt()
        }
        val maskPresent = (b2 and 0x80) != 0
        val mask = if (maskPresent) {
            ByteArray(4).also { m ->
                var read = 0
                while (read < 4) {
                    val r = input.read(m, read, 4 - read)
                    if (r == -1) throw java.io.EOFException("EOF reading mask")
                    read += r
                }
            }
        } else null
        val payload = ByteArray(length)
        var read = 0
        while (read < length) {
            val r = input.read(payload, read, length - read)
            if (r == -1) return null  // truncated payload — treat as EOF
            read += r
        }
        if (mask != null) {
            for (i in payload.indices) {
                payload[i] = (payload[i].toInt() xor mask[i % 4].toInt()).toByte()
            }
        }
        return Frame(opcode, fin, payload)
    }

    /**
     * Send a text frame over the WebSocket. Serialized so the whole frame lands
     * on the wire without interleaving with another writer's frame.
     */
    fun sendText(text: String): Boolean {
        val payload = text.toByteArray(Charsets.UTF_8)
        return try {
            writeLock.withLock {
                val output = socket.getOutputStream()
                output.write(0x81) // FIN + text opcode
                writePayloadLength(output, payload.size)
                output.write(payload)
                output.flush()
            }
            SpinLog.d(TAG, "sendText OK (${payload.size} bytes): ${text.take(120)}")
            true
        } catch (e: Exception) {
            SpinLog.w(TAG, "sendText error (${e.javaClass.simpleName}): ${e.message}")
            false
        }
    }

    /**
     * Send a binary frame (Noise ciphertext after the handshake). Same
     * whole-frame serialization as [sendText] — interleaved frames make the
     * aiohttp peer drop the link.
     */
    fun sendBinary(bytes: ByteArray): Boolean {
        return try {
            writeLock.withLock {
                val output = socket.getOutputStream()
                output.write(0x82) // FIN + binary opcode
                writePayloadLength(output, bytes.size)
                output.write(bytes)
                output.flush()
            }
            true
        } catch (e: Exception) {
            SpinLog.w(TAG, "sendBinary error (${e.javaClass.simpleName}): ${e.message}")
            false
        }
    }

    private fun writePayloadLength(output: OutputStream, size: Int) {
        when {
            size < 126 -> output.write(size)
            size < 65536 -> {
                output.write(126)
                output.write(size shr 8)
                output.write(size and 0xFF)
            }
            else -> {
                output.write(127)
                for (i in 7 downTo 0) {
                    output.write((size.toLong() shr (i * 8)).toInt() and 0xFF)
                }
            }
        }
    }

    private fun sendPong(payload: ByteArray) {
        try {
            writeLock.withLock {
                val output = socket.getOutputStream()
                output.write(0x8A) // FIN + pong
                writePayloadLength(output, payload.size)
                output.write(payload)
                output.flush()
            }
        } catch (_: Exception) {
        }
    }

    private fun echoClose(payload: ByteArray) {
        try {
            writeLock.withLock {
                val output = socket.getOutputStream()
                output.write(0x88) // FIN + close
                // Echo the status code (first 2 bytes) if present; empty otherwise.
                val body = if (payload.size >= 2) payload.copyOfRange(0, 2) else ByteArray(0)
                writePayloadLength(output, body.size)
                output.write(body)
                output.flush()
            }
        } catch (_: Exception) {
        }
    }

    /**
     * Best-effort close frame with [code]/[reason], then close the socket.
     * We do NOT wait for the peer's echo: the caller (hello deadline, stall
     * watchdog) is dropping a peer that has stopped cooperating, so closing
     * the Socket is what guarantees the read loop exits and the slot frees.
     */
    fun closeWithCode(code: Int, reason: String?) {
        try {
            val reasonBytes = (reason ?: "").toByteArray(Charsets.UTF_8).take(123).toByteArray()
            val body = ByteArray(2 + reasonBytes.size)
            body[0] = ((code shr 8) and 0xFF).toByte()
            body[1] = (code and 0xFF).toByte()
            reasonBytes.copyInto(body, 2)
            // tryLock: a writer wedged on a full send buffer must not stop
            // us from closing — skip the courtesy frame and close anyway.
            if (writeLock.tryLock(200, TimeUnit.MILLISECONDS)) {
                try {
                    val output = socket.getOutputStream()
                    output.write(0x88) // FIN + close
                    writePayloadLength(output, body.size)
                    output.write(body)
                    output.flush()
                } finally {
                    writeLock.unlock()
                }
            }
        } catch (_: Exception) {
        }
        close()
    }

    /** Close the underlying socket, unblocking the read loop. */
    fun close() {
        try { socket.close() } catch (_: Exception) {}
    }

    companion object {
        private const val TAG = "SimpleSocketWebSocket"
    }
}
