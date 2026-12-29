package com.sendspin.visualizer.fluid

import com.sendspin.visualizer.AudioUniforms
import kotlin.math.ln
import kotlin.math.pow

/**
 * Conditions RAW analysis-rate audio features into the 0..1 drives the
 * conductor consumes — exactly as the gpu-rig rig does (design §3.1).
 *
 * Two rig-faithfulness notes (the gains are MEASURED against the rig path,
 * so the inputs must match the rig's definitions, not the app's):
 *
 *  - The rig's `energy` is the EMA (alpha 0.3) of the mean FFT-bin
 *    magnitude — NOT the app's time-domain RMS in [AudioUniforms.energy]
 *    (two orders of magnitude larger; feeding it through gain x300 would
 *    pin nEnergy at 1.0). We recompute the rig-style energy — and the
 *    slowEnergy / phrase envelopes derived from it — from
 *    [AudioUniforms.fftMagnitudes] here.
 *  - bass/mid/treble in [AudioUniforms] are already the rig-identical
 *    EMA'd band means, so they pass straight through the gain table.
 *
 * Call [update] once per FFT analysis frame (~46.9 Hz), on the audio
 * thread. [latest] is the @Volatile hand-off the GL thread reads; a beat
 * rising edge is sticky until consumed via [consumeBeatEdge] so a slower
 * render loop never drops one.
 */
class FluidConditioner(sampleRate: Int = 48000) {

    /** Negotiated stream rate for centroid Hz mapping. */
    @Volatile
    var sampleRate: Int = sampleRate
        private set

    fun setSampleRate(rate: Int) {
        if (rate > 0) sampleRate = rate
    }


    private var smoothEnergy = 0f
    private var slowEnergy = 0f
    private var phrase = 0f

    private var centEma = 0.3f
    private var fluxEma = 0f
    private var fluxMean = 0f
    private val prevMags = FloatArray(HALF_FFT)

    private var prevBeat = 0f

    @Volatile
    var latest: FluidConductor.Features = FluidConductor.Features()
        private set

    // Sticky beat edge: set on the audio thread, cleared by the GL thread.
    @Volatile
    private var pendingBeatEdge = false

    /** True exactly once per detected beat rising edge (GL-thread consumer). */
    fun consumeBeatEdge(): Boolean {
        if (!pendingBeatEdge) return false
        pendingBeatEdge = false
        return true
    }

    fun update(u: AudioUniforms, beatValue: Float): FluidConductor.Features {
        val mags = u.fftMagnitudes

        // Rig-style energy: EMA 0.3 of the mean bin magnitude.
        var total = 0f
        for (i in 0 until HALF_FFT.coerceAtMost(mags.size)) total += mags[i]
        val rawEnergy = total / HALF_FFT
        smoothEnergy += EMA_ALPHA * (rawEnergy - smoothEnergy)
        slowEnergy += SLOW_ALPHA * (smoothEnergy - slowEnergy)
        val phraseTarget = (0.6f * smoothEnergy + 0.4f * u.bass).coerceAtMost(1f)
        phrase += PHRASE_ALPHA * (phraseTarget - phrase)

        // Derived features (design §3.1): spectral centroid + flux.
        val nb = FluidParams.spectrum_bins.coerceAtMost(HALF_FFT - 1).coerceAtMost(mags.size - 1)
        var num = 0.0
        var den = 0.0
        var fluxNow = 0.0
        for (i in 1..nb) {
            val m = mags[i]
            num += i.toDouble() * m * m
            den += m.toDouble() * m
            val d = m - prevMags[i]
            if (d > 0) fluxNow += d
        }
        System.arraycopy(mags, 0, prevMags, 0, HALF_FFT.coerceAtMost(mags.size))
        val binHz = sampleRate.toFloat() / FFT_SIZE
        if (den > 1e-12) {
            var f = (num / den).toFloat() * binHz
            if (f < 1.0f) f = 1.0f
            val c = (ln(f / FluidParams.centroid_f_lo) /
                ln(FluidParams.centroid_f_hi / FluidParams.centroid_f_lo)).coerceIn(0f, 1f)
            centEma += FluidParams.centroid_ema * (c - centEma)
        }
        fluxEma += FluidParams.flux_ema * (fluxNow.toFloat() - fluxEma)
        fluxMean += FluidParams.flux_mean_alpha * (fluxEma - fluxMean)
        val nFlux = if (fluxMean > 1e-9f) fluxEma / fluxMean else 0f

        val beatEdge = beatValue > 0.99f && prevBeat <= 0.99f
        prevBeat = beatValue
        if (beatEdge) pendingBeatEdge = true

        val features = FluidConductor.Features(
            nE = shape(smoothEnergy, FluidParams.gain_energy),
            nB = shape(u.bass, FluidParams.gain_bass),
            nM = shape(u.mid, FluidParams.gain_mid),
            nT = shape(u.treble, FluidParams.gain_treble),
            nS = shape(slowEnergy, FluidParams.gain_slow),
            nP = shape(phrase, FluidParams.gain_phrase),
            cent = centEma,
            nFlux = nFlux,
            beatEdge = beatEdge,
        )
        latest = features
        return features
    }

    companion object {
        const val FFT_SIZE = 1024
        const val HALF_FFT = 512
        private const val EMA_ALPHA = 0.3f
        private const val SLOW_ALPHA = 0.015f
        private const val PHRASE_ALPHA = 0.002f

        /** clamp(v * gain, 0, 1) ^ shape_pow — the measured-gain conditioner. */
        fun shape(v: Float, gain: Float): Float =
            (v * gain).coerceIn(0f, 1f).pow(FluidParams.gain_shape_pow)
    }
}
