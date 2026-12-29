package com.sendspin.core.decoder

import android.media.MediaCodec
import android.media.MediaFormat
import com.sendspin.logging.SpinLog
import java.nio.ByteBuffer
import java.nio.ByteOrder

interface AudioDecoder {
    fun configure(format: MediaFormat): Boolean
    fun decode(data: ByteArray): ByteArray?
    fun release()

    /**
     * Discard any buffered/in-flight codec state. Called on stream/clear (seek)
     * so stale audio from before the seek doesn't leak into the new stream.
     * No-op for passthrough codecs.
     */
    fun flush() {}
}

class PcmDecoder : AudioDecoder {
    override fun configure(format: MediaFormat): Boolean = true
    override fun decode(data: ByteArray): ByteArray? = data
    override fun release() {}
    override fun flush() {}
}

/**
 * Opus decoder using Android MediaCodec.
 *
 * Recovery pattern: tracks consecutive failures and flushes the codec to recover
 * from stuck states during track transitions. Uses incrementing timestamps to
 * prevent MediaCodec from treating frames as duplicates.
 */
class OpusDecoder : AudioDecoder {
    companion object {
        private const val TAG = "OpusDecoder"
        private const val TIMEOUT_US = 10_000L
        private const val FLUSH_AFTER_FAILURES = 5
    }

    private var codec: MediaCodec? = null
    private var consecutiveFailures = 0
    private var inputTimestampUs = 0L

    override fun configure(format: MediaFormat): Boolean {
        return try {
            inputTimestampUs = 0L
            consecutiveFailures = 0
            codec = MediaCodec.createDecoderByType(MediaFormat.MIMETYPE_AUDIO_OPUS)

            // Build Opus CSD headers if not provided by server
            if (format.getByteBuffer("csd-0") == null) {
                val channels = format.getInteger(MediaFormat.KEY_CHANNEL_COUNT)
                val sampleRate = format.getInteger(MediaFormat.KEY_SAMPLE_RATE)
                format.setByteBuffer("csd-0", ByteBuffer.wrap(buildOpusHeader(channels, sampleRate)))
            }

            // CSD-1: codec delay (pre-skip) in nanoseconds
            if (format.getByteBuffer("csd-1") == null) {
                val sampleRate = format.getInteger(MediaFormat.KEY_SAMPLE_RATE)
                val preSkipNs = 3840L * 1_000_000_000L / sampleRate
                val csd1 = ByteBuffer.allocate(8)
                csd1.order(ByteOrder.LITTLE_ENDIAN)
                csd1.putLong(preSkipNs)
                csd1.flip()
                format.setByteBuffer("csd-1", csd1)
            }

            // CSD-2: seek pre-roll in nanoseconds (80ms)
            if (format.getByteBuffer("csd-2") == null) {
                val csd2 = ByteBuffer.allocate(8)
                csd2.order(ByteOrder.LITTLE_ENDIAN)
                csd2.putLong(80_000_000L)
                csd2.flip()
                format.setByteBuffer("csd-2", csd2)
            }

            codec?.configure(format, null, null, 0)
            codec?.start()
            SpinLog.i(TAG, "Opus decoder configured: ${format.getInteger(MediaFormat.KEY_SAMPLE_RATE)}Hz " +
                    "${format.getInteger(MediaFormat.KEY_CHANNEL_COUNT)}ch")
            true
        } catch (e: Exception) {
            SpinLog.e(TAG, "Configure failed: ${e.message}")
            release()
            false
        }
    }

    override fun decode(data: ByteArray): ByteArray? {
        val codec = codec ?: return null
        return try {
            val inIndex = codec.dequeueInputBuffer(TIMEOUT_US)
            if (inIndex < 0) {
                drainOutputBuffers(codec)
                val retryIndex = codec.dequeueInputBuffer(TIMEOUT_US)
                if (retryIndex < 0) {
                    handleFailure(codec)
                    return null
                }
                return submitAndDecode(codec, retryIndex, data)
            }
            submitAndDecode(codec, inIndex, data)
        } catch (e: IllegalStateException) {
            handleFailure(codec)
            SpinLog.e(TAG, "Opus codec error (failures=$consecutiveFailures): ${e.message}")
            null
        } catch (e: Exception) {
            consecutiveFailures++
            SpinLog.e(TAG, "Opus decode error: ${e.message}")
            null
        }
    }

    private fun submitAndDecode(codec: MediaCodec, inputIndex: Int, data: ByteArray): ByteArray? {
        val buf = codec.getInputBuffer(inputIndex) ?: return null
        buf.clear()
        buf.put(data)
        // Use incrementing timestamps so MediaCodec doesn't think it's the same frame
        codec.queueInputBuffer(inputIndex, 0, data.size, inputTimestampUs, 0)
        inputTimestampUs += 20_000L // 20ms per Opus frame

        var attempts = 0
        while (attempts < 3) {
            val info = MediaCodec.BufferInfo()
            val outIndex = codec.dequeueOutputBuffer(info, TIMEOUT_US)
            when {
                outIndex >= 0 -> {
                    val out = codec.getOutputBuffer(outIndex) ?: return null
                    val pcm = ByteArray(info.size)
                    out.get(pcm)
                    codec.releaseOutputBuffer(outIndex, false)
                    if (pcm.isNotEmpty()) {
                        consecutiveFailures = 0
                        return pcm
                    }
                }
                outIndex == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                    SpinLog.d(TAG, "Output format changed: ${codec.outputFormat}")
                }
                outIndex == MediaCodec.INFO_TRY_AGAIN_LATER -> break
            }
            attempts++
        }
        return null
    }

    private fun handleFailure(codec: MediaCodec) {
        consecutiveFailures++
        if (consecutiveFailures >= FLUSH_AFTER_FAILURES) {
            try {
                SpinLog.w(TAG, "Flushing Opus codec after $consecutiveFailures consecutive failures")
                codec.flush()
            } catch (e: Exception) {
                SpinLog.e(TAG, "Flush failed: ${e.message}")
            }
            consecutiveFailures = 0
        }
    }

    private fun drainOutputBuffers(codec: MediaCodec) {
        var drained = 0
        while (true) {
            val info = MediaCodec.BufferInfo()
            val outIndex = codec.dequeueOutputBuffer(info, 1000L)
            if (outIndex >= 0) {
                codec.releaseOutputBuffer(outIndex, false)
                drained++
            } else break
        }
        if (drained > 0) SpinLog.d(TAG, "Drained $drained stuck output buffers")
    }

    override fun release() {
        try { codec?.stop() } catch (_: Exception) {}
        try { codec?.release() } catch (_: Exception) {}
        codec = null
        consecutiveFailures = 0
    }

    override fun flush() {
        try {
            codec?.flush()
            codec?.start()  // MediaCodec requires start() after flush() to resume
        } catch (e: Exception) {
            SpinLog.w(TAG, "Opus flush failed: ${e.message}")
        }
        consecutiveFailures = 0
    }

    private fun buildOpusHeader(channels: Int, sampleRate: Int): ByteArray {
        val header = ByteBuffer.allocate(19)
        header.order(ByteOrder.LITTLE_ENDIAN)
        header.put("OpusHead".toByteArray())
        header.put(1) // version
        header.put(channels.toByte())
        header.putShort(3840) // pre-skip (80ms at 48kHz)
        header.putInt(sampleRate)
        header.putShort(0) // output gain
        header.put(0) // channel mapping family
        return header.array()
    }
}

/**
 * FLAC decoder using Android MediaCodec.
 *
 * Handles track transitions where the server may send frames from a new track
 * without a fresh stream/start. When consecutive decode failures are detected,
 * the codec is flushed to clear stuck buffers and allow recovery.
 */
class FlacDecoder : AudioDecoder {
    companion object {
        private const val TAG = "FlacDecoder"
        private const val TIMEOUT_US = 10_000L
        private const val FLUSH_AFTER_FAILURES = 5
    }

    private var codec: MediaCodec? = null
    private var consecutiveFailures = 0

    override fun configure(format: MediaFormat): Boolean {
        return try {
            consecutiveFailures = 0
            codec = MediaCodec.createDecoderByType(MediaFormat.MIMETYPE_AUDIO_FLAC)
            codec?.configure(format, null, null, 0)
            codec?.start()
            SpinLog.i(TAG, "FLAC decoder configured: ${format.getInteger(MediaFormat.KEY_SAMPLE_RATE)}Hz " +
                    "${format.getInteger(MediaFormat.KEY_CHANNEL_COUNT)}ch")
            true
        } catch (e: Exception) {
            SpinLog.e(TAG, "Configure failed: ${e.message}")
            release()
            false
        }
    }

    override fun decode(data: ByteArray): ByteArray? {
        val codec = codec ?: return null
        return try {
            val inIndex = codec.dequeueInputBuffer(TIMEOUT_US)
            if (inIndex < 0) {
                drainOutputBuffers(codec)
                val retryIndex = codec.dequeueInputBuffer(TIMEOUT_US)
                if (retryIndex < 0) {
                    handleFailure(codec)
                    return null
                }
                return submitAndDecode(codec, retryIndex, data)
            }
            submitAndDecode(codec, inIndex, data)
        } catch (e: IllegalStateException) {
            handleFailure(codec)
            SpinLog.e(TAG, "FLAC codec error (failures=$consecutiveFailures): ${e.message}")
            null
        } catch (e: Exception) {
            consecutiveFailures++
            SpinLog.e(TAG, "FLAC decode error: ${e.message}")
            null
        }
    }

    private fun submitAndDecode(codec: MediaCodec, inputIndex: Int, data: ByteArray): ByteArray? {
        val buf = codec.getInputBuffer(inputIndex) ?: return null
        buf.clear()
        buf.put(data)
        codec.queueInputBuffer(inputIndex, 0, data.size, 0, 0)

        var attempts = 0
        while (attempts < 3) {
            val info = MediaCodec.BufferInfo()
            val outIndex = codec.dequeueOutputBuffer(info, TIMEOUT_US)
            when {
                outIndex >= 0 -> {
                    val out = codec.getOutputBuffer(outIndex) ?: return null
                    val pcm = ByteArray(info.size)
                    out.get(pcm)
                    codec.releaseOutputBuffer(outIndex, false)
                    if (pcm.isNotEmpty()) {
                        consecutiveFailures = 0
                        return pcm
                    }
                }
                outIndex == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                    SpinLog.d(TAG, "Output format changed: ${codec.outputFormat}")
                }
                outIndex == MediaCodec.INFO_TRY_AGAIN_LATER -> break
            }
            attempts++
        }
        return null
    }

    private fun handleFailure(codec: MediaCodec) {
        consecutiveFailures++
        if (consecutiveFailures >= FLUSH_AFTER_FAILURES) {
            try {
                SpinLog.w(TAG, "Flushing FLAC codec after $consecutiveFailures consecutive failures")
                codec.flush()
            } catch (e: Exception) {
                SpinLog.e(TAG, "Flush failed: ${e.message}")
            }
            consecutiveFailures = 0
        }
    }

    private fun drainOutputBuffers(codec: MediaCodec) {
        var drained = 0
        while (true) {
            val info = MediaCodec.BufferInfo()
            val outIndex = codec.dequeueOutputBuffer(info, 1000L)
            if (outIndex >= 0) {
                codec.releaseOutputBuffer(outIndex, false)
                drained++
            } else break
        }
        if (drained > 0) SpinLog.d(TAG, "Drained $drained stuck output buffers")
    }

    override fun release() {
        try { codec?.stop() } catch (_: Exception) {}
        try { codec?.release() } catch (_: Exception) {}
        codec = null
        consecutiveFailures = 0
    }

    override fun flush() {
        try {
            codec?.flush()
            codec?.start()  // MediaCodec requires start() after flush() to resume
        } catch (e: Exception) {
            SpinLog.w(TAG, "FLAC flush failed: ${e.message}")
        }
        consecutiveFailures = 0
    }
}

object DecoderFactory {
    fun create(codec: String): AudioDecoder? {
        return when (codec.lowercase()) {
            "pcm" -> PcmDecoder()
            "opus" -> OpusDecoder()
            "flac" -> FlacDecoder()
            else -> null
        }
    }

    fun mediaFormatFromStreamStart(start: com.sendspin.core.SendspinProtocol.Message.StreamStart): MediaFormat {
        val mime = when (start.codec.lowercase()) {
            "opus" -> MediaFormat.MIMETYPE_AUDIO_OPUS
            "flac" -> MediaFormat.MIMETYPE_AUDIO_FLAC
            else -> "audio/raw"
        }
        return MediaFormat.createAudioFormat(mime, start.sampleRate, start.channels).apply {
            if (start.codecHeader != null) {
                setByteBuffer("csd-0", ByteBuffer.wrap(android.util.Base64.decode(start.codecHeader, android.util.Base64.DEFAULT)))
            }
        }
    }
}
