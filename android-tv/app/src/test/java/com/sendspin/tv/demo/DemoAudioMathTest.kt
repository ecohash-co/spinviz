package com.sendspin.tv.demo

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class DemoAudioMathTest {

    // MARK: - interleave (the network-path sample layout)

    @Test
    fun testInterleaveStereo() {
        val left = floatArrayOf(1f, 2f, 3f)
        val right = floatArrayOf(10f, 20f, 30f)
        assertArrayEquals(
            "must produce the frame-interleaved L R L R … layout PCMFrame.samples uses",
            floatArrayOf(1f, 10f, 2f, 20f, 3f, 30f),
            DemoAudioMath.interleave(listOf(left, right), frameCount = 3),
            0f,
        )
    }

    @Test
    fun testInterleaveMonoIsPassthrough() {
        assertArrayEquals(
            floatArrayOf(1f, 2f, 3f),
            DemoAudioMath.interleave(listOf(floatArrayOf(1f, 2f, 3f)), frameCount = 3),
            0f,
        )
    }

    @Test
    fun testInterleaveTruncatesToShortestChannel() {
        val out = DemoAudioMath.interleave(
            listOf(floatArrayOf(1f, 2f, 3f), floatArrayOf(10f, 20f)),
            frameCount = 3,
        )
        assertArrayEquals(
            "must truncate to the shortest channel, never read past it",
            floatArrayOf(1f, 10f, 2f, 20f),
            out,
            0f,
        )
    }

    @Test
    fun testInterleaveRespectsFrameCount() {
        assertArrayEquals(
            floatArrayOf(1f, 10f, 2f, 20f),
            DemoAudioMath.interleave(
                listOf(floatArrayOf(1f, 2f, 3f), floatArrayOf(10f, 20f, 30f)),
                frameCount = 2,
            ),
            0f,
        )
    }

    @Test
    fun testInterleaveEmptyInputs() {
        assertArrayEquals(
            floatArrayOf(),
            DemoAudioMath.interleave(emptyList(), frameCount = 8),
            0f,
        )
        assertArrayEquals(
            floatArrayOf(),
            DemoAudioMath.interleave(listOf(floatArrayOf(), floatArrayOf()), frameCount = 8),
            0f,
        )
        assertArrayEquals(
            floatArrayOf(),
            DemoAudioMath.interleave(
                listOf(floatArrayOf(1f), floatArrayOf(2f)),
                frameCount = 0,
            ),
            0f,
        )
    }

    // MARK: - rms

    @Test
    fun testRMS() {
        assertEquals(0.5f, DemoAudioMath.rms(floatArrayOf(0.5f, -0.5f, 0.5f, -0.5f)), 1e-6f)
        assertEquals(0f, DemoAudioMath.rms(floatArrayOf()), 0f)
    }

    // MARK: - normalizationGain (loudness normalization at load)

    @Test
    fun testQuietSourceIsBoostedToTarget() {
        // RMS 0.05 → gain 3 lands exactly on the 0.15 target (peak leaves headroom).
        val gain = DemoAudioMath.normalizationGain(sourceRMS = 0.05f, sourcePeak = 0.2f)
        assertEquals(3.0f, gain, 1e-4f)
    }

    @Test
    fun testLoudSourceIsAttenuated() {
        val gain = DemoAudioMath.normalizationGain(sourceRMS = 0.3f, sourcePeak = 0.9f)
        assertEquals(0.5f, gain, 1e-4f)
    }

    @Test
    fun testPeakCapPreventsClipping() {
        // RMS says ×3, but the peak of 0.5 only allows ×1.96 before hitting 0.98.
        val gain = DemoAudioMath.normalizationGain(sourceRMS = 0.05f, sourcePeak = 0.5f)
        assertEquals(0.98f / 0.5f, gain, 1e-4f)
        assertTrue(gain * 0.5f <= 0.98f)
    }

    @Test
    fun testMaxGainClampForNearSilentSource() {
        val gain = DemoAudioMath.normalizationGain(sourceRMS = 0.001f, sourcePeak = 0.004f)
        assertTrue("a near-silent file must not be blasted by a huge gain", gain <= 8f)
    }

    @Test
    fun testPeak() {
        assertEquals(0.75f, DemoAudioMath.peak(floatArrayOf(0.1f, -0.75f, 0.2f)), 1e-6f)
        assertEquals(0f, DemoAudioMath.peak(floatArrayOf()), 0f)
    }

    @Test
    fun testScaleInPlace() {
        val samples = floatArrayOf(0.1f, -0.2f)
        DemoAudioMath.scaleInPlace(samples, 2f)
        assertArrayEquals(floatArrayOf(0.2f, -0.4f), samples, 1e-6f)
    }

    @Test
    fun testTrimEncoderPadding() {
        val stereo = floatArrayOf(1f, 10f, 2f, 20f, 3f, 30f, 4f, 40f)
        assertArrayEquals(
            floatArrayOf(2f, 20f, 3f, 30f),
            DemoAudioMath.trimEncoderPadding(
                stereo,
                channelCount = 2,
                delayFrames = 1,
                paddingFrames = 1,
            ),
            0f,
        )
        assertArrayEquals(
            floatArrayOf(),
            DemoAudioMath.trimEncoderPadding(
                floatArrayOf(1f, 2f),
                channelCount = 2,
                delayFrames = 4,
                paddingFrames = 0,
            ),
            0f,
        )
    }

    @Test
    fun testInt16LeRoundTrip() {
        val original = floatArrayOf(0f, 0.5f, -0.5f, 0.999f)
        val bytes = DemoAudioMath.floatToInt16Le(original)
        val back = DemoAudioMath.int16LeToFloat(bytes)
        assertEquals(original.size, back.size)
        for (i in original.indices) {
            assertEquals("sample $i", original[i], back[i], 1f / 32768f + 1e-4f)
        }
    }

    @Test
    fun testCopyWrappedLoopsSeamlessly() {
        val src = byteArrayOf(1, 2, 3, 4)
        val dst = ByteArray(6)
        val next = DemoAudioMath.copyWrapped(src, offset = 2, dst)
        assertArrayEquals(byteArrayOf(3, 4, 1, 2, 3, 4), dst)
        assertEquals(0, next)
        val empty = DemoAudioMath.copyWrapped(byteArrayOf(), 0, dst)
        assertEquals(0, empty)
    }

    @Test
    fun testDegenerateInputsReturnUnityGain() {
        assertEquals(1f, DemoAudioMath.normalizationGain(sourceRMS = 0f, sourcePeak = 0f), 0f)
        assertEquals(1f, DemoAudioMath.normalizationGain(sourceRMS = Float.NaN, sourcePeak = 1f), 0f)
        assertEquals(
            1f,
            DemoAudioMath.normalizationGain(sourceRMS = Float.POSITIVE_INFINITY, sourcePeak = 1f),
            0f,
        )
    }
}
