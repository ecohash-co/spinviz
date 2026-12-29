package com.sendspin.core

import java.util.concurrent.Executors
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.TimeUnit

/**
 * `artwork@v1` image reassembly for the spec 1.0.0-rc2 wire format
 * (`roles/artwork/v1.md`, "Server → Client: Artwork (binary)"):
 *
 *  - Announce: `type | flags=0x02 | timestamp_us:int64 BE | total_size:uint32 BE` (14 bytes)
 *  - Part:     `type | flags=0 | data...`, the next bytes of the image
 *  - Cancel:   `type | flags=0x01` (2 bytes)
 *
 * At most one transfer is in flight across all channels. `total_size == 0`
 * completes immediately and is the server's "clear this channel" signal.
 *
 * Per channel the client keeps a **current** image (what the channel shows)
 * and at most one **pending** image (most recently announced, shown once its
 * timestamp is reached on the local clock, never dropped for lateness). An
 * announce discards that channel's pending image; a cancel discards pending
 * (including a transfer in flight on that channel) and leaves current alone.
 * A `stream/start` that stops streaming a channel immediately clears its
 * current image (spec main `0295e89`); `stream/end` for artwork clears every
 * current image and discards pending.
 *
 * Malformed messages and malformed sequences throw [SendspinProtocol.ArtworkProtocolException]
 * — the caller must close the connection (spec: protocol error).
 *
 * [onArtwork] receives the channel index and the new current image bytes;
 * an empty array means "cleared". Callbacks run under this object's lock and
 * must not call back into the assembler.
 */
class ArtworkAssembler(
    private val onArtwork: (channel: Int, data: ByteArray) -> Unit,
    private val log: (String) -> Unit = {},
    private val scheduler: TimeoutScheduler = SharedTimerScheduler,
    private val maxImageBytes: Long = DEFAULT_MAX_IMAGE_BYTES,
    private val timeoutMs: Long = DEFAULT_TRANSFER_TIMEOUT_MS,
    private val nowLocalUs: () -> Long = { System.nanoTime() / 1000L },
    /** Maps a server-clock timestamp to local monotonic microseconds. Return a
     *  very small value (e.g. [Long.MIN_VALUE]) when no clock estimate exists. */
    private val serverToLocalUs: (Long) -> Long = { it },
) {
    fun interface TimeoutScheduler {
        fun schedule(delayUs: Long, action: () -> Unit): Cancellable
    }

    fun interface Cancellable {
        fun cancel()
    }

    private class Transfer(
        val token: Long,
        val channel: Int,
        val timestampUs: Long,
        val totalSize: Long,
        /** True when the bytes are wanted; false when discarded (oversize/unstreamed) but still counted. */
        val deliver: Boolean,
        val buffer: ByteArray?,
    ) {
        var received: Long = 0L
        var timeout: Cancellable? = null
    }

    private class Pending(val data: ByteArray, val localDisplayUs: Long) {
        var timer: Cancellable? = null
    }

    private var tokenSeq = 0L
    private var inFlight: Transfer? = null
    private val current = arrayOfNulls<ByteArray>(CHANNELS)
    private val pending = arrayOfNulls<Pending>(CHANNELS)
    private var channels: List<SendspinProtocol.ArtworkChannelConfig> = emptyList()
    private var streamActive = false

    /** Feed one strictly-parsed artwork message. */
    @Synchronized
    fun onMessage(message: SendspinProtocol.ArtworkMessage) {
        when (message) {
            is SendspinProtocol.ArtworkMessage.Announce -> onAnnounce(message)
            is SendspinProtocol.ArtworkMessage.Part -> onPart(message)
            is SendspinProtocol.ArtworkMessage.Cancel -> onCancel(message)
        }
    }

    private fun onAnnounce(msg: SendspinProtocol.ArtworkMessage.Announce) {
        val ch = msg.channel
        if (inFlight != null) {
            throw SendspinProtocol.ArtworkProtocolException(
                "artwork announce on channel $ch while a transfer is in flight on channel ${inFlight!!.channel}"
            )
        }
        // An announce discards the channel's pending image.
        discardPending(ch)

        val oversize = msg.totalSize > maxImageBytes
        val streamed = streamActive && isStreaming(ch)
        val deliver = streamed && !oversize
        if (oversize) {
            log("ch$ch: announce ${msg.totalSize} bytes (over ${maxImageBytes}-byte limit — discarding)")
        } else {
            log("ch$ch: announce ${msg.totalSize} bytes")
        }

        if (msg.totalSize == 0L) {
            // Empty image: same timestamp rules as any other image.
            if (deliver) {
                schedulePending(ch, msg.timestampUs, ByteArray(0), "clear")
            } else {
                log("ch$ch: cleared")
            }
            return
        }

        val buffer = if (deliver) ByteArray(msg.totalSize.toInt()) else null
        val transfer = Transfer(
            token = ++tokenSeq,
            channel = ch,
            timestampUs = msg.timestampUs,
            totalSize = msg.totalSize,
            deliver = deliver,
            buffer = buffer,
        )
        transfer.timeout = scheduler.schedule(timeoutMs * 1000L) { onTransferTimeout(transfer.token) }
        inFlight = transfer
    }

    private fun onPart(msg: SendspinProtocol.ArtworkMessage.Part) {
        val transfer = inFlight
            ?: throw SendspinProtocol.ArtworkProtocolException(
                "artwork part on channel ${msg.channel} with no transfer in flight"
            )
        if (transfer.channel != msg.channel) {
            throw SendspinProtocol.ArtworkProtocolException(
                "artwork part on channel ${msg.channel} while transfer is in flight on channel ${transfer.channel}"
            )
        }
        val len = msg.data.size.toLong()
        if (len > transfer.totalSize - transfer.received) {
            throw SendspinProtocol.ArtworkProtocolException(
                "artwork part of $len bytes extends past total_size ${transfer.totalSize} " +
                    "(received ${transfer.received})"
            )
        }
        val buffer = transfer.buffer
        if (buffer != null && msg.data.isNotEmpty()) {
            System.arraycopy(msg.data, 0, buffer, transfer.received.toInt(), msg.data.size)
        }
        transfer.received += len
        if (transfer.received == transfer.totalSize) {
            transfer.timeout?.cancel()
            transfer.timeout = null
            inFlight = null
            if (transfer.deliver && buffer != null) {
                log("ch${transfer.channel}: complete ${transfer.totalSize} bytes")
                schedulePending(transfer.channel, transfer.timestampUs, buffer, "image")
            } else if (transfer.totalSize > 0) {
                log("ch${transfer.channel}: discarded ${transfer.totalSize} bytes")
            }
        }
    }

    private fun onCancel(msg: SendspinProtocol.ArtworkMessage.Cancel) {
        val ch = msg.channel
        discardPending(ch)
        val transfer = inFlight
        if (transfer != null && transfer.channel == ch) {
            transfer.timeout?.cancel()
            transfer.timeout = null
            inFlight = null
            log("ch$ch: cancelled")
        } else {
            log("ch$ch: pending cancelled")
        }
        // Current image is unaffected.
    }

    private fun onTransferTimeout(token: Long) {
        synchronized(this) {
            val transfer = inFlight ?: return
            if (transfer.token != token) return
            transfer.timeout = null
            inFlight = null
            log("ch${transfer.channel}: transfer timed out at ${transfer.received}/${transfer.totalSize} bytes")
        }
    }

    /**
     * Apply an artwork `stream/start` (channels positional from 0; uncovered
     * channels count as `source: 'none'`). A configuration change discards
     * that channel's pending image and any in-flight transfer; a channel that
     * stops streaming has its current image cleared immediately.
     */
    @Synchronized
    fun onStreamStart(newChannels: List<SendspinProtocol.ArtworkChannelConfig>) {
        val previous = channels
        streamActive = true
        channels = newChannels
        for (ch in 0 until CHANNELS) {
            val old = previous.getOrNull(ch)
            val new = newChannels.getOrNull(ch)
            val oldStreaming = old?.isStreaming == true
            val newStreaming = new?.isStreaming == true
            if (old != new) {
                discardPending(ch)
                val transfer = inFlight
                if (transfer != null && transfer.channel == ch) {
                    transfer.timeout?.cancel()
                    transfer.timeout = null
                    inFlight = null
                }
            }
            if (oldStreaming && !newStreaming) {
                clearCurrent(ch, "stream/start stopped channel")
            }
        }
    }

    /**
     * `stream/end` for the artwork role: clear every current image and
     * discard pending images / any in-flight transfer.
     */
    @Synchronized
    fun onStreamEnd() {
        streamActive = false
        channels = emptyList()
        val transfer = inFlight
        if (transfer != null) {
            transfer.timeout?.cancel()
            transfer.timeout = null
            inFlight = null
        }
        for (ch in 0 until CHANNELS) {
            discardPending(ch)
            clearCurrent(ch, "stream/end")
        }
    }

    /** Connection teardown: drop all state without emitting callbacks. */
    @Synchronized
    fun reset() {
        streamActive = false
        channels = emptyList()
        val transfer = inFlight
        if (transfer != null) {
            transfer.timeout?.cancel()
            transfer.timeout = null
            inFlight = null
        }
        for (ch in 0 until CHANNELS) {
            pending[ch]?.timer?.cancel()
            pending[ch] = null
            current[ch] = null
        }
    }

    private fun schedulePending(
        channel: Int,
        timestampUs: Long,
        data: ByteArray,
        kind: String,
    ) {
        val localDisplayUs = serverToLocalUs(timestampUs)
        val now = nowLocalUs()
        if (localDisplayUs <= now) {
            discardPending(channel)
            applyCurrent(channel, data)
            return
        }
        discardPending(channel)
        val p = Pending(data, localDisplayUs)
        pending[channel] = p
        log("ch$channel: $kind scheduled in ${(localDisplayUs - now) / 1000}ms")
        p.timer = scheduler.schedule((localDisplayUs - now).coerceAtLeast(0L)) {
            applyPending(channel, p)
        }
    }

    private fun applyPending(channel: Int, p: Pending) {
        synchronized(this) {
            if (pending[channel] !== p) return
            pending[channel] = null
            p.timer = null
            applyCurrent(channel, p.data)
        }
    }

    private fun applyCurrent(channel: Int, data: ByteArray) {
        discardPending(channel)
        current[channel] = data
        if (data.isEmpty()) {
            log("ch$channel: cleared")
        } else {
            log("ch$channel: displayed ${data.size} bytes")
        }
        onArtwork(channel, data)
    }

    private fun clearCurrent(channel: Int, why: String) {
        val had = current[channel]
        if (had == null || had.isEmpty()) {
            current[channel] = ByteArray(0)
            return
        }
        current[channel] = ByteArray(0)
        log("ch$channel: cleared ($why)")
        onArtwork(channel, ByteArray(0))
    }

    private fun discardPending(channel: Int) {
        val p = pending[channel] ?: return
        p.timer?.cancel()
        p.timer = null
        pending[channel] = null
    }

    private fun isStreaming(channel: Int): Boolean =
        channels.getOrNull(channel)?.isStreaming == true

    companion object {
        const val CHANNELS = 4
        /** Encoded-image cap: music-service covers are well under this; protects against OOM. */
        const val DEFAULT_MAX_IMAGE_BYTES = 16L * 1024L * 1024L
        /** Abandon a transfer whose remaining parts never arrive. */
        const val DEFAULT_TRANSFER_TIMEOUT_MS = 15_000L
    }
}

/** Shared daemon scheduler for artwork timers (no thread leak in unit tests). */
internal object SharedTimerScheduler : ArtworkAssembler.TimeoutScheduler {
    private val executor: ScheduledExecutorService by lazy {
        Executors.newSingleThreadScheduledExecutor { r ->
            Thread(r, "sendspin-artwork-timer").apply { isDaemon = true }
        }
    }

    override fun schedule(delayUs: Long, action: () -> Unit): ArtworkAssembler.Cancellable {
        val future = executor.schedule(action, delayUs.coerceAtLeast(0L) * 1000L, TimeUnit.NANOSECONDS)
        return ArtworkAssembler.Cancellable { future.cancel(false) }
    }
}
