package com.sendspin.visualizer

import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.ln
import kotlin.math.sqrt

/**
 * 1024-point Cooley-Tukey radix-2 FFT with Hann window.
 * Accumulates PCM samples from onPcmFrame callbacks and produces
 * frequency band energies (bass/mid/treble) with EMA smoothing,
 * time-domain RMS energy, and slower phrase-scale envelopes
 * ([AudioUniforms.slowEnergy] / [AudioUniforms.phrase]) to match tvOS ShaderAudio.
 *
 * Thread-safe: called from audio thread, results read via [currentUniforms].
 */
class FFTAnalyzer(sampleRate: Int = 48000) {

    /** Negotiated stream rate; updated from onStreamStart before PCM arrives. */
    @Volatile
    var sampleRate: Int = sampleRate
        private set

    /** Reconfigure for the negotiated stream sample rate (44.1/48/96 kHz, …). */
    fun setSampleRate(rate: Int) {
        if (rate > 0) sampleRate = rate
    }


    companion object {
        const val FFT_SIZE = 1024
        const val HALF_FFT = FFT_SIZE / 2
        private const val EMA_ALPHA = 0.3f
        /** ~1.5s envelope at ~47 Hz FFT cadence (48 kHz / 1024). */
        private const val SLOW_ENERGY_ALPHA = 0.015f
        /** ~12s envelope of 0.6*energy + 0.4*bass. */
        private const val PHRASE_ALPHA = 0.002f
        private const val MAGNITUDE_SCALE = 512f
    }

    // Ring buffer for accumulating PCM samples.
    //
    // Threading contract (SINGLE producer):
    //   - feedPcm() and the analyze() it drives run on ONE thread only — the
    //     audio/WebSocket callback thread. There is deliberately NO lock: a lock
    //     held by only one of two conceptual roles (as the old analysisLock was)
    //     buys nothing but false confidence. If a second producer thread is ever
    //     introduced, revisit this — do not just re-add a half-held lock.
    //   - currentUniforms is the ONLY field crossing to another thread (read from
    //     the main/UI thread). It is published via a @Volatile reference swap and
    //     the arrays inside are fresh copyOf() snapshots, so a reader always sees
    //     an internally-consistent AudioUniforms.
    //
    // [assertSingleProducer] cheaply verifies the contract at runtime (logs once
    // if violated) instead of relying on a comment nobody reads.
    private val ringBuffer = FloatArray(FFT_SIZE)
    private var writePos = 0
    private var samplesAccumulated = 0

    @Volatile private var producerThreadId = 0L
    @Volatile private var contractWarned = false

    // Precomputed Hann window
    private val hannWindow = FloatArray(FFT_SIZE) { i ->
        (0.5 * (1.0 - cos(2.0 * PI * i / (FFT_SIZE - 1)))).toFloat()
    }

    // Precomputed bit-reversal table
    private val bitReverse = IntArray(FFT_SIZE).also { table ->
        val bits = (ln(FFT_SIZE.toDouble()) / ln(2.0)).toInt()
        for (i in 0 until FFT_SIZE) {
            var reversed = 0
            var value = i
            for (j in 0 until bits) {
                reversed = (reversed shl 1) or (value and 1)
                value = value shr 1
            }
            table[i] = reversed
        }
    }

    // Smoothed band values (FFT-bin means, alpha 0.3)
    private var smoothBass = 0f
    private var smoothMid = 0f
    private var smoothTreble = 0f
    // Phrase-scale envelopes persist across analyze() calls.
    private var slowEnergy = 0f
    private var phrase = 0f

    // FFT output magnitudes (512 bins for texture)
    private val magnitudes = FloatArray(HALF_FFT)

    // Latest waveform snapshot
    private val waveformSnapshot = FloatArray(FFT_SIZE)

    // Pre-allocated FFT work buffers. Reused every analyze() so we stop churning
    // ~8KB of real+imag garbage per FFT frame (~660KB/s @ 48kHz). Single-producer
    // contract makes reuse safe. real[] is fully overwritten from the ring buffer
    // each pass; imag[] must be re-zeroed (fft() mutates it in place).
    private val fftReal = FloatArray(FFT_SIZE)
    private val fftImag = FloatArray(FFT_SIZE)

    // Thread-safe output
    @Volatile
    var currentUniforms = AudioUniforms()
        private set

    /**
     * Optional analysis-rate hook: invoked once per FFT hop (~46.9 Hz at
     * 48 kHz), on the audio thread, with the freshly published snapshot.
     * The fluid conductor consumes THIS cadence (design gen-5 fluid §3.1) —
     * per-hop, not per-feedPcm-chunk, so a multi-hop chunk can't skip an
     * analysis frame. Keep the callback cheap; it runs inline with PCM ingest.
     */
    @Volatile
    var onAnalysis: ((AudioUniforms) -> Unit)? = null

    /**
     * Feed raw PCM bytes (16-bit signed LE, mono or interleaved stereo).
     * Call from audio callback thread.
     */
    fun feedPcm(pcmBytes: ByteArray, channels: Int = 2) {
        assertSingleProducer()
        val ch = channels.coerceAtLeast(1)
        val frameBytes = 2 * ch
        val sampleCount = pcmBytes.size / frameBytes
        for (i in 0 until sampleCount) {
            val byteIdx = i * frameBytes
            val left = readS16le(pcmBytes, byteIdx)
            // Stereo (and more): average L+R so dual-mono energy matches mono,
            // and a right-only signal is not dropped. Mono: first (only) channel.
            val sample = if (ch >= 2) 0.5f * (left + readS16le(pcmBytes, byteIdx + 2)) else left
            ringBuffer[writePos] = sample
            writePos = (writePos + 1) % FFT_SIZE
            samplesAccumulated++
            // Hop every FFT_SIZE samples (~47 Hz at 48 kHz) so slowEnergy/phrase
            // EMAs match tvOS ShaderAudio. A batch of N frames must not collapse
            // to a single analyze() of only the tail window.
            if (samplesAccumulated >= FFT_SIZE) {
                samplesAccumulated = 0
                analyze()
            }
        }
    }

    /** 16-bit signed little-endian PCM → -1..1. */
    private fun readS16le(bytes: ByteArray, offset: Int): Float {
        val sample = (bytes[offset].toInt() and 0xFF) or (bytes[offset + 1].toInt() shl 8)
        return sample.toShort().toFloat() / 32768f
    }

    private fun analyze() {
        // Single-producer: no lock. Reuse the pre-allocated work buffers; real[]
        // is fully rewritten below, imag[] is cleared since fft() mutates it.
        val real = fftReal
        val imag = fftImag
        java.util.Arrays.fill(imag, 0f)
        val wp = writePos
        var sumSq = 0f
        for (i in 0 until FFT_SIZE) {
            val idx = (wp + i) % FFT_SIZE
            val sample = ringBuffer[idx]
            waveformSnapshot[i] = sample
            real[i] = sample * hannWindow[i]
            sumSq += sample * sample
        }
        // u_energy is time-domain RMS of the un-windowed window, not mean of FFT bins.
        val rawEnergy = sqrt(sumSq / FFT_SIZE).coerceIn(0f, 1f)

        fft(real, imag)

        // FFT magnitudes stay for the spectrum texture and bass/mid/treble bands.
        for (i in 0 until HALF_FFT) {
            val mag = sqrt(real[i] * real[i] + imag[i] * imag[i]) / MAGNITUDE_SCALE
            magnitudes[i] = mag.coerceIn(0f, 1f)
        }

        // Band mapping at 48kHz:
        // Each bin = sampleRate / FFT_SIZE = ~46.9 Hz
        // Bass: 20-250 Hz  -> bins 0-5
        // Mid:  250-4000 Hz -> bins 5-85
        // Treble: 4000-16000 Hz -> bins 85-341
        val binHz = sampleRate.toFloat() / FFT_SIZE
        val bassEnd = (250f / binHz).toInt().coerceIn(1, HALF_FFT)
        val midEnd = (4000f / binHz).toInt().coerceIn(bassEnd, HALF_FFT)
        val trebleEnd = (16000f / binHz).toInt().coerceIn(midEnd, HALF_FFT)

        val rawBass = bandEnergy(magnitudes, 0, bassEnd)
        val rawMid = bandEnergy(magnitudes, bassEnd, midEnd)
        val rawTreble = bandEnergy(magnitudes, midEnd, trebleEnd)

        // EMA smoothing (bands stay at 0.3; envelopes are slower, tvOS-matched).
        smoothBass = ema(smoothBass, rawBass)
        smoothMid = ema(smoothMid, rawMid)
        smoothTreble = ema(smoothTreble, rawTreble)
        val bass = smoothBass.coerceIn(0f, 1f)
        slowEnergy = ema(slowEnergy, rawEnergy, SLOW_ENERGY_ALPHA).coerceIn(0f, 1f)
        val phraseTarget = (0.6f * rawEnergy + 0.4f * bass).coerceIn(0f, 1f)
        phrase = ema(phrase, phraseTarget, PHRASE_ALPHA).coerceIn(0f, 1f)

        // Publish (atomic reference swap). magnitudes.copyOf() and
        // waveformSnapshot.copyOf() produce fresh arrays so readers never
        // see partially-mutated buffers. @Volatile on currentUniforms
        // guarantees visibility of the reference to the main (UI) thread.
        // The AudioUniforms data class is effectively immutable (all val,
        // copyOf arrays) so the reference swap carries full snapshot integrity.
        currentUniforms = currentUniforms.copy(
            bass = bass,
            mid = smoothMid.coerceIn(0f, 1f),
            treble = smoothTreble.coerceIn(0f, 1f),
            energy = rawEnergy,
            slowEnergy = slowEnergy,
            phrase = phrase,
            fftMagnitudes = magnitudes.copyOf(),
            waveform = waveformSnapshot.copyOf()
        )
        onAnalysis?.invoke(currentUniforms)
    }

    /**
     * Verify the single-producer contract: every feedPcm() must come from the
     * same thread. Logs once on violation rather than throwing (a mis-wired
     * caller shouldn't crash playback), which is enough to catch the regression
     * in testing/logcat.
     */
    private fun assertSingleProducer() {
        val tid = Thread.currentThread().id
        val owner = producerThreadId
        if (owner == 0L) {
            producerThreadId = tid
        } else if (owner != tid && !contractWarned) {
            contractWarned = true
            System.err.println(
                "FFTAnalyzer: feedPcm called from thread $tid but owner is $owner — " +
                    "single-producer contract violated (results may tear)"
            )
        }
    }

    private fun fft(real: FloatArray, imag: FloatArray) {
        // Bit-reversal permutation
        for (i in 0 until FFT_SIZE) {
            val j = bitReverse[i]
            if (i < j) {
                var tmp = real[i]; real[i] = real[j]; real[j] = tmp
                tmp = imag[i]; imag[i] = imag[j]; imag[j] = tmp
            }
        }

        // Butterfly stages
        var len = 2
        while (len <= FFT_SIZE) {
            val halfLen = len / 2
            val angle = -2.0 * PI / len
            val wReal = cos(angle).toFloat()
            val wImag = kotlin.math.sin(angle).toFloat()

            var i = 0
            while (i < FFT_SIZE) {
                var curReal = 1f
                var curImag = 0f
                for (j in 0 until halfLen) {
                    val u = i + j
                    val v = u + halfLen
                    val tReal = curReal * real[v] - curImag * imag[v]
                    val tImag = curReal * imag[v] + curImag * real[v]
                    real[v] = real[u] - tReal
                    imag[v] = imag[u] - tImag
                    real[u] = real[u] + tReal
                    imag[u] = imag[u] + tImag
                    val nextReal = curReal * wReal - curImag * wImag
                    val nextImag = curReal * wImag + curImag * wReal
                    curReal = nextReal
                    curImag = nextImag
                }
                i += len
            }
            len *= 2
        }
    }

    private fun bandEnergy(mags: FloatArray, from: Int, to: Int): Float {
        if (from >= to) return 0f
        var sum = 0f
        for (i in from until to) sum += mags[i]
        return sum / (to - from)
    }

    private fun ema(prev: Float, current: Float, alpha: Float = EMA_ALPHA): Float =
        prev + alpha * (current - prev)
}
