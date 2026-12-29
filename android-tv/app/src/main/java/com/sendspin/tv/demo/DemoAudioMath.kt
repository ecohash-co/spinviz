package com.sendspin.tv.demo

import kotlin.math.abs
import kotlin.math.sqrt

/**
 * Sample-format math for the demo engine, kept pure for tests.
 *
 * Interleave produces the frame-interleaved layout `PCMFrame.samples` uses, so
 * downstream handling is byte-identical to the network path. int16 LE helpers
 * match the ByteArray the live MA [onPcmPlayback] tap delivers.
 */
object DemoAudioMath {

    /**
     * Interleave planar (per-channel) float PCM into the frame-interleaved
     * layout projectM expects. Truncates to the shortest channel; empty input
     * yields an empty array.
     */
    fun interleave(channels: List<FloatArray>, frameCount: Int): FloatArray {
        if (channels.isEmpty() || frameCount <= 0) return floatArrayOf()
        val frames = minOf(frameCount, channels.minOf { it.size })
        if (frames <= 0) return floatArrayOf()
        if (channels.size == 1) return channels[0].copyOf(frames)
        val out = FloatArray(frames * channels.size)
        for (f in 0 until frames) {
            val base = f * channels.size
            for (c in channels.indices) {
                out[base + c] = channels[c][f]
            }
        }
        return out
    }

    /** RMS of a sample block (0 for empty input). */
    fun rms(samples: FloatArray): Float {
        if (samples.isEmpty()) return 0f
        var sum = 0.0
        for (s in samples) sum += s.toDouble() * s.toDouble()
        return sqrt(sum / samples.size).toFloat()
    }

    /**
     * One-shot loudness-normalization gain applied to the decoded demo buffer
     * at load. Targets the RMS real MA music lands at through this pipeline
     * (~0.09–0.17), capped so the peak never clips and a near-silent or
     * broken file can't be blasted by a huge gain. A zero/invalid RMS returns 1.
     */
    fun normalizationGain(
        sourceRMS: Float,
        sourcePeak: Float,
        targetRMS: Float = 0.15f,
        maxGain: Float = 8f,
    ): Float {
        if (sourceRMS <= 0f || !sourceRMS.isFinite()) return 1f
        var gain = targetRMS / sourceRMS
        if (sourcePeak > 0f && sourcePeak.isFinite()) {
            gain = minOf(gain, 0.98f / sourcePeak) // never push the peak into clipping
        }
        return maxOf(0f, minOf(gain, maxGain))
    }

    /** Absolute peak of a sample block (0 for empty input). */
    fun peak(samples: FloatArray): Float {
        var p = 0f
        for (s in samples) {
            val a = abs(s)
            if (a > p) p = a
        }
        return p
    }

    fun scaleInPlace(samples: FloatArray, gain: Float) {
        if (gain == 1f) return
        for (i in samples.indices) samples[i] *= gain
    }

    /**
     * Drop encoder delay / padding, counted in sample-frames. Truncates to an
     * empty array if the pad eats the whole buffer.
     */
    fun trimEncoderPadding(
        samples: FloatArray,
        channelCount: Int,
        delayFrames: Int,
        paddingFrames: Int,
    ): FloatArray {
        val ch = channelCount.coerceAtLeast(1)
        val delay = delayFrames.coerceAtLeast(0) * ch
        val pad = paddingFrames.coerceAtLeast(0) * ch
        val end = (samples.size - pad).coerceAtLeast(0)
        if (delay == 0 && pad == 0) return samples
        if (delay >= end) return floatArrayOf()
        return samples.copyOfRange(delay, end)
    }

    /** 16-bit little-endian interleaved PCM → float in [-1, 1). Odd trailing byte dropped. */
    fun int16LeToFloat(bytes: ByteArray): FloatArray {
        val n = bytes.size / 2
        if (n <= 0) return floatArrayOf()
        val out = FloatArray(n)
        var bi = 0
        for (i in 0 until n) {
            val sample = (bytes[bi].toInt() and 0xFF) or (bytes[bi + 1].toInt() shl 8)
            out[i] = sample.toShort() / 32768f
            bi += 2
        }
        return out
    }

    /** Float samples → 16-bit little-endian interleaved PCM. Values are clipped. */
    fun floatToInt16Le(samples: FloatArray): ByteArray {
        val out = ByteArray(samples.size * 2)
        var i = 0
        for (s in samples) {
            val v = (s * 32767f).toInt().coerceIn(-32768, 32767)
            out[i++] = (v and 0xFF).toByte()
            out[i++] = ((v shr 8) and 0xFF).toByte()
        }
        return out
    }

    /**
     * Fill [dst] from [src] starting at [offset], wrapping at the end so a
     * looped buffer is a contiguous stream. Returns the next offset into [src].
     */
    fun copyWrapped(src: ByteArray, offset: Int, dst: ByteArray): Int {
        if (src.isEmpty() || dst.isEmpty()) return 0
        var pos = offset % src.size
        if (pos < 0) pos += src.size
        var i = 0
        while (i < dst.size) {
            val n = minOf(dst.size - i, src.size - pos)
            System.arraycopy(src, pos, dst, i, n)
            i += n
            pos += n
            if (pos >= src.size) pos = 0
        }
        return pos
    }
}
