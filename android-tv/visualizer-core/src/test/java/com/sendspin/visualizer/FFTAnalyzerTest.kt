package com.sendspin.visualizer

import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.sin

/**
 * FFT correctness smoke tests. We feed synthetic PCM at known frequencies
 * and assert the correct band (bass / mid / treble) lights up.
 *
 * Absolute magnitudes depend on Hann window + MAGNITUDE_SCALE and aren't
 * stable across constants changes, so we compare *relative* band energies.
 * [AudioUniforms.energy] is time-domain RMS and is asserted in absolute terms.
 */
class FFTAnalyzerTest {

    private val sampleRate = 48_000

    /**
     * Generate 16-bit signed LE PCM at [frequencyHz].
     * Stereo is interleaved L/R; [leftAmp]/[rightAmp] default to a loud dual-mono sine.
     */
    private fun sineWavePcm(
        frequencyHz: Double,
        durationMs: Int,
        channels: Int = 2,
        leftAmp: Int = 20_000,
        rightAmp: Int = 20_000,
    ): ByteArray {
        val samples = sampleRate * durationMs / 1000
        val ch = channels.coerceAtLeast(1)
        val bytes = ByteArray(samples * 2 * ch)
        for (i in 0 until samples) {
            val t = i.toDouble() / sampleRate
            val s = sin(2.0 * PI * frequencyHz * t)
            fun writeSample(offset: Int, amp: Int) {
                val v = (s * amp).toInt().toShort()
                bytes[offset] = (v.toInt() and 0xFF).toByte()
                bytes[offset + 1] = (v.toInt() shr 8 and 0xFF).toByte()
            }
            if (ch == 1) {
                writeSample(i * 2, leftAmp)
            } else {
                writeSample(i * 4, leftAmp)
                writeSample(i * 4 + 2, rightAmp)
            }
        }
        return bytes
    }

    private fun silencePcm(frames: Int, channels: Int = 2): ByteArray =
        ByteArray(frames * 2 * channels)

    @Test fun `bass tone lifts the bass band above mid and treble`() {
        val fft = FFTAnalyzer(sampleRate = sampleRate)
        // Feed ~500ms of 100Hz sine — firmly bass territory (<250Hz).
        fft.feedPcm(sineWavePcm(100.0, durationMs = 500), channels = 2)
        val u = fft.currentUniforms
        assertTrue("bass band should exceed mid for 100Hz tone (bass=${u.bass}, mid=${u.mid})",
            u.bass > u.mid)
        assertTrue("bass band should exceed treble for 100Hz tone (bass=${u.bass}, treble=${u.treble})",
            u.bass > u.treble)
    }

    @Test fun `treble tone lifts the treble band above bass`() {
        val fft = FFTAnalyzer(sampleRate = sampleRate)
        // 10kHz is solidly in the 4000-16000 Hz treble band.
        fft.feedPcm(sineWavePcm(10_000.0, durationMs = 500), channels = 2)
        val u = fft.currentUniforms
        assertTrue("treble band should exceed bass for 10kHz tone (bass=${u.bass}, treble=${u.treble})",
            u.treble > u.bass)
    }

    @Test fun `silence produces near-zero energy in all bands`() {
        val fft = FFTAnalyzer(sampleRate = sampleRate)
        fft.feedPcm(ByteArray(4 * 4096), channels = 2)
        val u = fft.currentUniforms
        assertTrue("silence => tiny bass (got ${u.bass})", u.bass < 0.05f)
        assertTrue("silence => tiny mid (got ${u.mid})", u.mid < 0.05f)
        assertTrue("silence => tiny treble (got ${u.treble})", u.treble < 0.05f)
    }

    @Test fun `fft output arrays match expected sizes`() {
        val fft = FFTAnalyzer(sampleRate = sampleRate)
        fft.feedPcm(sineWavePcm(1_000.0, durationMs = 200), channels = 2)
        val u = fft.currentUniforms
        assertTrue("fftMagnitudes length should be 512 (HALF_FFT)",
            u.fftMagnitudes.size == FFTAnalyzer.HALF_FFT)
        assertTrue("waveform length should be 1024 (FFT_SIZE)",
            u.waveform.size == FFTAnalyzer.FFT_SIZE)
    }

    @Test fun `stereo dual-mono sine energy matches mono equivalent`() {
        val stereo = FFTAnalyzer(sampleRate = sampleRate)
        stereo.feedPcm(sineWavePcm(1_000.0, durationMs = 500, channels = 2), channels = 2)
        val mono = FFTAnalyzer(sampleRate = sampleRate)
        mono.feedPcm(sineWavePcm(1_000.0, durationMs = 500, channels = 1), channels = 1)
        val se = stereo.currentUniforms.energy
        val me = mono.currentUniforms.energy
        assertTrue("stereo energy ($se) should match mono ($me), not ~half",
            abs(se - me) < 0.05f)
        assertTrue("stereo energy ($se) must not be half of mono ($me)",
            se > me * 0.6f)

        // Averaging L+R must not drop a right-only signal (the old L-only path did).
        val rightOnly = FFTAnalyzer(sampleRate = sampleRate)
        rightOnly.feedPcm(
            sineWavePcm(1_000.0, durationMs = 500, leftAmp = 0, rightAmp = 20_000),
            channels = 2,
        )
        val re = rightOnly.currentUniforms.energy
        assertTrue("right-channel-only energy ($re) should be well above silence", re > 0.05f)
        assertTrue(
            "right-only ($re) should be on the order of half of dual-mono ($se), not zero",
            re > se * 0.3f,
        )
    }

    @Test fun `loud 1kHz sine energy is RMS-scale and silence is near zero`() {
        val loud = FFTAnalyzer(sampleRate = sampleRate)
        loud.feedPcm(sineWavePcm(1_000.0, durationMs = 500), channels = 2)
        assertTrue(
            "loud 1kHz sine energy should be > 0.05 (got ${loud.currentUniforms.energy})",
            loud.currentUniforms.energy > 0.05f,
        )

        val silent = FFTAnalyzer(sampleRate = sampleRate)
        silent.feedPcm(silencePcm(frames = 4096), channels = 2)
        val u = silent.currentUniforms
        assertTrue("silence energy should be near 0 (got ${u.energy})", u.energy < 0.02f)
        assertTrue("silence slowEnergy should be near 0 (got ${u.slowEnergy})", u.slowEnergy < 0.02f)
        assertTrue("silence phrase should be near 0 (got ${u.phrase})", u.phrase < 0.02f)
    }

    @Test fun `setSampleRate reconfigures band mapping for 44_1 kHz streams`() {
        val fft = FFTAnalyzer(sampleRate = 48_000)
        fft.setSampleRate(44_100)
        // 100 Hz sine encoded at 44.1 kHz: still bass territory after the rate change.
        val rate = 44_100
        val frames = rate * 500 / 1000
        val bytes = ByteArray(frames * 4)
        for (i in 0 until frames) {
            val v = (sin(2.0 * PI * 100.0 * i / rate) * 20_000).toInt().toShort()
            bytes[i * 4] = (v.toInt() and 0xFF).toByte()
            bytes[i * 4 + 1] = (v.toInt() shr 8 and 0xFF).toByte()
            bytes[i * 4 + 2] = bytes[i * 4]
            bytes[i * 4 + 3] = bytes[i * 4 + 1]
        }
        fft.feedPcm(bytes, channels = 2)
        val u = fft.currentUniforms
        assertTrue("bass should dominate after rate change (bass=${u.bass}, mid=${u.mid})",
            u.bass > u.mid)
    }

    @Test fun `slowEnergy and phrase lag energy after a drop to silence`() {
        val fft = FFTAnalyzer(sampleRate = sampleRate)
        // Many hops (~2s at 48 kHz / 1024) so slowEnergy has time to rise.
        fft.feedPcm(sineWavePcm(1_000.0, durationMs = 2000), channels = 2)
        val hot = fft.currentUniforms
        assertTrue("pre-drop energy should be loud (got ${hot.energy})", hot.energy > 0.05f)
        assertTrue("slowEnergy should have risen off zero (got ${hot.slowEnergy})", hot.slowEnergy > 0.01f)

        // Several hops of silence: energy falls to ~0; envelopes lag.
        fft.feedPcm(silencePcm(frames = 8192), channels = 2)
        val cold = fft.currentUniforms

        assertTrue(
            "slowEnergy (${cold.slowEnergy}) should stay above energy (${cold.energy}) after a drop",
            cold.slowEnergy > cold.energy,
        )
        assertTrue(
            "slowEnergy should differ from energy after a step change",
            cold.slowEnergy != cold.energy,
        )

        val energyDrop = hot.energy - cold.energy
        val slowDrop = hot.slowEnergy - cold.slowEnergy
        val phraseDrop = hot.phrase - cold.phrase
        assertTrue(
            "slowEnergy should lag energy (slowDrop=$slowDrop energyDrop=$energyDrop)",
            slowDrop < energyDrop,
        )
        assertTrue(
            "phrase should lag at least as much as slowEnergy (phraseDrop=$phraseDrop slowDrop=$slowDrop)",
            phraseDrop <= slowDrop + 1e-6f,
        )
    }
}
