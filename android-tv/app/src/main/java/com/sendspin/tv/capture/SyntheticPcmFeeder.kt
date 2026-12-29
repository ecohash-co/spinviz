package com.sendspin.tv.capture

import kotlin.math.PI
import kotlin.math.exp
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sin
import kotlin.random.Random

/**
 * Produces a deterministic synthetic PCM stream that drives beat-reactive
 * presets during thumbnail capture.
 *
 * V2 — tuned to actually excite beat detectors instead of reading as
 * ambient pad. Changes vs V1:
 *   - Kick at 128 BPM (2.133 Hz) instead of 1 Hz. Reactive presets aim for
 *     dance-tempo input and stay inert at slower pulse rates.
 *   - Kick is a short 60 Hz sine burst with a 150 ms exponential decay
 *     envelope — transient-rich rather than smooth-ramped so the FFT reads
 *     an actual onset.
 *   - Broadband noise burst on each kick (simulating cymbal / snare splash)
 *     so non-bass-reactive presets also respond.
 *   - Hi-hat-style filtered noise at 8th notes (64 Hz rate).
 *   - Steady ~440 Hz mid pad and 2.4 kHz sparkle kept for color.
 *
 * Output format: 16-bit signed little-endian, stereo interleaved.
 * Deterministic: seeded RNG ensures byte-for-byte repeatability across
 * captures, so classification results are reproducible.
 */
class SyntheticPcmFeeder(
    private val sampleRate: Int = 44_100,
    private val chunkSamples: Int = 2048,
    private val bpm: Double = 128.0,
) {
    private var phaseBass = 0.0
    private var phaseMid = 0.0
    private var phaseSparkle = 0.0
    private var globalSamples = 0L

    // Deterministic noise source — same sequence every capture run.
    private val rng = Random(0xB0551EED)

    private val bytesPerSample = 2 * 2 // 16-bit stereo
    val chunkBytes: Int get() = chunkSamples * bytesPerSample

    /** One beat period in seconds (for kick scheduling). */
    private val beatPeriodSec: Double = 60.0 / bpm
    /** Hi-hat at 8th notes = 2× beat rate. */
    private val hatPeriodSec: Double = beatPeriodSec / 2.0

    fun fillChunk(buffer: ByteArray): Int {
        require(buffer.size >= chunkBytes) { "buffer too small: ${buffer.size} < $chunkBytes" }

        val twoPi = 2.0 * PI
        val bassStep = twoPi * 60.0 / sampleRate
        val midStep = twoPi * 440.0 / sampleRate
        val sparkleStep = twoPi * 2400.0 / sampleRate

        // Envelope constants — converted to per-sample decay rates.
        val kickDecaySec = 0.15
        val hatDecaySec = 0.04
        val kickDecayK = -1.0 / kickDecaySec     // e^(kickDecayK * t_into_beat)
        val hatDecayK = -1.0 / hatDecaySec

        var w = 0
        for (i in 0 until chunkSamples) {
            val tSec = globalSamples.toDouble() / sampleRate

            // Kick envelope: exponential decay from full amp, triggered at each beat.
            val beatT = tSec % beatPeriodSec                // time since last kick
            val kickEnv = exp(kickDecayK * beatT)

            // Hat envelope: similar but on 8th-note grid.
            val hatT = tSec % hatPeriodSec
            val hatEnv = exp(hatDecayK * hatT)

            // --- Components ---
            val kickBass = sin(phaseBass) * 0.55 * kickEnv   // punchy 60 Hz thump
            val kickNoise = (rng.nextDouble() - 0.5) * 0.35 * kickEnv  // broadband splash
            val hat = (rng.nextDouble() - 0.5) * 0.20 * hatEnv          // filtered noise
            val midPad = sin(phaseMid) * 0.08                           // steady low mid
            val sparkle = (kotlin.math.asin(sin(phaseSparkle)) / (PI / 2.0)) * 0.04

            val mixed = kickBass + kickNoise + hat + midPad + sparkle
            val sample = min(0.98, max(-0.98, mixed))
            val s = (sample * 32_000).toInt().toShort().toInt()

            val lo = (s and 0xFF).toByte()
            val hi = ((s shr 8) and 0xFF).toByte()
            buffer[w] = lo;   buffer[w + 1] = hi
            buffer[w + 2] = lo; buffer[w + 3] = hi
            w += 4

            phaseBass += bassStep
            phaseMid += midStep
            phaseSparkle += sparkleStep
            globalSamples++
        }
        return w
    }
}
