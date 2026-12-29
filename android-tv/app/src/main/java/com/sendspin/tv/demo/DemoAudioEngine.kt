package com.sendspin.tv.demo

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioTrack
import android.media.MediaCodec
import android.media.MediaExtractor
import android.media.MediaFormat
import android.os.Process
import com.sendspin.logging.SpinLog
import java.io.ByteArrayOutputStream
import java.io.FileNotFoundException
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.abs

/**
 * Decode the bundled demo track once, loudness-normalize it, and loop it through
 * an [AudioTrack] (USAGE_MEDIA). Every write also taps 16-bit interleaved PCM
 * so visuals use the same [feedPcm] path as a live Music Assistant stream.
 *
 * MediaPlayer is intentionally unused — it has no PCM tap.
 */
class DemoAudioEngine(
    private val context: Context,
    private val onPcm: (pcm: ByteArray, channels: Int) -> Unit,
) {
    class ResourceMissing : Exception(
        "$ASSET_PATH is not in the app assets",
    )
    class DecodeFailed(reason: String, cause: Throwable? = null) : Exception(
        "could not decode the demo track: $reason",
        cause,
    )
    class TrackFailed(reason: String) : Exception(
        "could not start demo AudioTrack: $reason",
    )

    companion object {
        private const val TAG = "DemoAudioEngine"
        const val ASSET_PATH = "demo/DemoTrack.m4a"
        const val TRACK_TITLE = "Let's Get Live"
        const val TRACK_ARTIST = "Team Ecohash"
        private const val FRAMES_PER_WRITE = 1024
        private const val CODEC_TIMEOUT_US = 10_000L
    }

    @Volatile var sampleRate: Int = 48_000
        private set
    @Volatile var channelCount: Int = 2
        private set

    private val lock = Any()
    private val pauseLock = Object()
    private var track: AudioTrack? = null
    private var playThread: Thread? = null
    @Volatile private var running = false
    @Volatile private var paused = false
    private var startGeneration = 0
    private var pcm: ByteArray = ByteArray(0)
    @Volatile private var cached: DecodedTrack? = null

    val isRunning: Boolean get() = running

    /** Decode + normalize + start looping. Idempotent while already running. */
    fun start() {
        val gen = synchronized(lock) {
            if (running) return
            ++startGeneration
        }
        val decoded = try {
            cached ?: decodeAndNormalize().also { cached = it }
        } catch (e: ResourceMissing) {
            throw e
        } catch (e: DecodeFailed) {
            throw e
        } catch (t: Throwable) {
            throw DecodeFailed(t.message ?: t.javaClass.simpleName, t)
        }
        synchronized(lock) {
            if (gen != startGeneration) return
            if (running) return
            sampleRate = decoded.sampleRate
            channelCount = decoded.channels
            pcm = decoded.pcm
            val built = buildTrack(decoded.sampleRate, decoded.channels)
            try {
                built.play()
            } catch (t: Throwable) {
                built.release()
                throw TrackFailed(t.message ?: "play() failed")
            }
            track = built
            running = true
            paused = false
            playThread = Thread({ loop(gen) }, "demo-audio").apply {
                isDaemon = true
                start()
            }
        }
        val seconds = decoded.pcm.size / (2.0 * decoded.channels * decoded.sampleRate)
        SpinLog.i(
            TAG,
            String.format(
                "demo engine started — %.1fs loop · %dch @%dHz",
                seconds,
                decoded.channels,
                decoded.sampleRate,
            ),
        )
    }

    fun pause() {
        synchronized(lock) {
            if (!running || paused) return
            paused = true
            try {
                track?.pause()
            } catch (e: Exception) {
                SpinLog.w(TAG, "pause failed: ${e.message}")
            }
        }
    }

    fun resume() {
        synchronized(lock) {
            if (!running || !paused) return
            paused = false
            try {
                track?.play()
            } catch (e: Exception) {
                SpinLog.w(TAG, "resume failed: ${e.message}")
            }
            synchronized(pauseLock) { pauseLock.notifyAll() }
        }
    }

    /** Stop playback and release the AudioTrack. Idempotent. */
    fun stop() {
        val thread: Thread?
        val toRelease: AudioTrack?
        synchronized(lock) {
            startGeneration++
            running = false
            paused = false
            thread = playThread
            playThread = null
            toRelease = track
            track = null
            synchronized(pauseLock) { pauseLock.notifyAll() }
        }
        try {
            toRelease?.pause()
        } catch (_: Exception) {
        }
        try {
            toRelease?.stop()
        } catch (_: Exception) {
        }
        thread?.join(1_500)
        try {
            toRelease?.release()
        } catch (_: Exception) {
        }
    }

    private fun loop(generation: Int) {
        Process.setThreadPriority(Process.THREAD_PRIORITY_AUDIO)
        val localPcm: ByteArray
        val ch: Int
        val sr: Int
        synchronized(lock) {
            if (generation != startGeneration || !running) return
            localPcm = pcm
            ch = channelCount
            sr = sampleRate
        }
        if (localPcm.isEmpty() || ch <= 0) return
        val frameBytes = ch * 2
        val chunk = ByteArray(FRAMES_PER_WRITE * frameBytes)
        var offset = 0
        while (running && generation == startGeneration) {
            if (paused) {
                synchronized(pauseLock) {
                    while (paused && running) {
                        try {
                            pauseLock.wait()
                        } catch (_: InterruptedException) {
                            return
                        }
                    }
                }
                continue
            }
            val t = synchronized(lock) { if (generation != startGeneration) null else track }
                ?: break
            offset = DemoAudioMath.copyWrapped(localPcm, offset, chunk)
            val written = try {
                t.write(chunk, 0, chunk.size)
            } catch (e: Exception) {
                SpinLog.w(TAG, "AudioTrack write threw (${e.javaClass.simpleName}): ${e.message}")
                break
            }
            if (written > 0) {
                val tap = if (written == chunk.size) chunk.copyOf() else chunk.copyOf(written)
                try {
                    onPcm(tap, ch)
                } catch (e: Exception) {
                    SpinLog.w(TAG, "onPcm listener threw: ${e.message}")
                }
            } else if (written < 0) {
                SpinLog.w(TAG, "AudioTrack write error: $written")
                break
            }
        }
        SpinLog.d(TAG, "demo play loop ended ($sr Hz ${ch}ch)")
    }

    private fun buildTrack(sampleRate: Int, channels: Int): AudioTrack {
        val channelMask =
            if (channels == 1) AudioFormat.CHANNEL_OUT_MONO else AudioFormat.CHANNEL_OUT_STEREO
        val encoding = AudioFormat.ENCODING_PCM_16BIT
        val minBuf = AudioTrack.getMinBufferSize(sampleRate, channelMask, encoding)
        if (minBuf <= 0) {
            throw TrackFailed("getMinBufferSize returned $minBuf")
        }
        val bytesPerFrame = channels * 2
        val want = sampleRate * bytesPerFrame / 5 // ~200 ms
        val bufferSize = maxOf(minBuf, want)
        val built = AudioTrack.Builder()
            .setAudioAttributes(
                AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_MEDIA)
                    .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC)
                    .build(),
            )
            .setAudioFormat(
                AudioFormat.Builder()
                    .setSampleRate(sampleRate)
                    .setChannelMask(channelMask)
                    .setEncoding(encoding)
                    .build(),
            )
            .setTransferMode(AudioTrack.MODE_STREAM)
            .setBufferSizeInBytes(bufferSize)
            .build()
        if (built.state != AudioTrack.STATE_INITIALIZED) {
            built.release()
            throw TrackFailed("state=${built.state}")
        }
        return built
    }

    private class DecodedTrack(
        val pcm: ByteArray,
        val sampleRate: Int,
        val channels: Int,
    )

    private fun decodeAndNormalize(): DecodedTrack {
        val extractor = MediaExtractor()
        var codec: MediaCodec? = null
        try {
            val afd = try {
                context.assets.openFd(ASSET_PATH)
            } catch (e: FileNotFoundException) {
                throw ResourceMissing()
            } catch (e: IOException) {
                throw ResourceMissing()
            }
            afd.use { fd ->
                extractor.setDataSource(fd.fileDescriptor, fd.startOffset, fd.length)
                val trackIndex = findAudioTrack(extractor)
                    ?: throw DecodeFailed("no audio track in $ASSET_PATH")
                extractor.selectTrack(trackIndex)
                val inputFormat = extractor.getTrackFormat(trackIndex)
                val mime = inputFormat.getString(MediaFormat.KEY_MIME)
                    ?: throw DecodeFailed("audio track has no mime type")
                val decoder = MediaCodec.createDecoderByType(mime)
                codec = decoder
                decoder.configure(inputFormat, null, null, 0)
                decoder.start()
                val raw = drainDecoder(extractor, decoder)
                var outputFormat = decoder.outputFormat
                val sampleRate = outputFormat.intOr(MediaFormat.KEY_SAMPLE_RATE, 48_000)
                val channels = outputFormat.intOr(MediaFormat.KEY_CHANNEL_COUNT, 2).coerceAtLeast(1)
                val encoding = outputFormat.intOr(
                    MediaFormat.KEY_PCM_ENCODING,
                    AudioFormat.ENCODING_PCM_16BIT,
                )
                var floats = codecPcmToFloat(raw, encoding)
                // Keys added in API 30; look up by name so minSdk 28 still compiles.
                val delay = inputFormat.intOr("encoder-delay", 0)
                val padding = inputFormat.intOr("encoder-padding", 0)
                floats = DemoAudioMath.trimEncoderPadding(floats, channels, delay, padding)
                if (floats.isEmpty()) throw DecodeFailed("decoder produced no PCM")
                val rms = DemoAudioMath.rms(floats)
                val peak = DemoAudioMath.peak(floats)
                val gain = DemoAudioMath.normalizationGain(rms, peak)
                if (abs(gain - 1f) > 0.01f) {
                    DemoAudioMath.scaleInPlace(floats, gain)
                }
                SpinLog.i(
                    TAG,
                    String.format(
                        "demo track normalized — sourceRMS=%.4f peak=%.3f gain=%.2f",
                        rms,
                        peak,
                        gain,
                    ),
                )
                var pcm16 = DemoAudioMath.floatToInt16Le(floats)
                val frameBytes = channels * 2
                val usable = (pcm16.size / frameBytes) * frameBytes
                if (usable < pcm16.size) pcm16 = pcm16.copyOf(usable)
                if (usable <= 0) throw DecodeFailed("PCM was empty after frame-align")
                return DecodedTrack(pcm = pcm16, sampleRate = sampleRate, channels = channels)
            }
        } finally {
            try {
                codec?.stop()
            } catch (_: Exception) {
            }
            try {
                codec?.release()
            } catch (_: Exception) {
            }
            extractor.release()
        }
    }

    private fun findAudioTrack(extractor: MediaExtractor): Int? {
        for (i in 0 until extractor.trackCount) {
            val mime = extractor.getTrackFormat(i).getString(MediaFormat.KEY_MIME) ?: continue
            if (mime.startsWith("audio/")) return i
        }
        return null
    }

    private fun drainDecoder(extractor: MediaExtractor, codec: MediaCodec): ByteArray {
        val out = ByteArrayOutputStream()
        val info = MediaCodec.BufferInfo()
        var inputDone = false
        var outputDone = false
        var idle = 0
        while (!outputDone) {
            if (!inputDone) {
                val inIndex = codec.dequeueInputBuffer(CODEC_TIMEOUT_US)
                if (inIndex >= 0) {
                    val inBuf = codec.getInputBuffer(inIndex)
                    if (inBuf == null) {
                        codec.queueInputBuffer(inIndex, 0, 0, 0, 0)
                    } else {
                        inBuf.clear()
                        val sampleSize = extractor.readSampleData(inBuf, 0)
                        if (sampleSize < 0) {
                            codec.queueInputBuffer(
                                inIndex,
                                0,
                                0,
                                0L,
                                MediaCodec.BUFFER_FLAG_END_OF_STREAM,
                            )
                            inputDone = true
                        } else {
                            codec.queueInputBuffer(
                                inIndex,
                                0,
                                sampleSize,
                                extractor.sampleTime.coerceAtLeast(0L),
                                0,
                            )
                            extractor.advance()
                        }
                    }
                }
            }
            when (val outIndex = codec.dequeueOutputBuffer(info, CODEC_TIMEOUT_US)) {
                MediaCodec.INFO_TRY_AGAIN_LATER -> {
                    idle++
                    if (inputDone && idle > 200) {
                        throw DecodeFailed("decoder stalled waiting for EOS")
                    }
                }
                MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> idle = 0
                else -> if (outIndex >= 0) {
                    idle = 0
                    if (info.size > 0) {
                        val outBuf = codec.getOutputBuffer(outIndex)
                        if (outBuf != null) {
                            val chunk = ByteArray(info.size)
                            outBuf.position(info.offset)
                            outBuf.limit(info.offset + info.size)
                            outBuf.get(chunk)
                            out.write(chunk)
                        }
                    }
                    codec.releaseOutputBuffer(outIndex, false)
                    if (info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0) {
                        outputDone = true
                    }
                }
            }
        }
        return out.toByteArray()
    }

    private fun codecPcmToFloat(raw: ByteArray, encoding: Int): FloatArray {
        return when (encoding) {
            AudioFormat.ENCODING_PCM_FLOAT -> {
                val n = raw.size / 4
                if (n <= 0) return floatArrayOf()
                val out = FloatArray(n)
                ByteBuffer.wrap(raw).order(ByteOrder.nativeOrder()).asFloatBuffer().get(out)
                out
            }
            else -> {
                val n = raw.size / 2
                if (n <= 0) return floatArrayOf()
                val out = FloatArray(n)
                val buf = ByteBuffer.wrap(raw).order(ByteOrder.nativeOrder()).asShortBuffer()
                for (i in 0 until n) out[i] = buf.get() / 32768f
                out
            }
        }
    }

    private fun MediaFormat.intOr(key: String, default: Int): Int =
        if (containsKey(key)) getInteger(key) else default
}
