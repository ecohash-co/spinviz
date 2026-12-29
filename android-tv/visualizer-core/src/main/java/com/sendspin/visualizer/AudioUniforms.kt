package com.sendspin.visualizer

/**
 * Thread-safe transfer of audio analysis data from audio thread to GL thread.
 * Written by audio thread, read by GL thread via volatile reference swap.
 */
data class AudioUniforms(
    val bass: Float = 0f,       // 0-1, 20-250 Hz energy
    val mid: Float = 0f,        // 0-1, 250-4000 Hz energy
    val treble: Float = 0f,     // 0-1, 4000-16000 Hz energy
    val energy: Float = 0f,     // 0-1, time-domain RMS of the un-windowed analysis window
    val beat: Float = 0f,       // 0-1, decays after beat detection
    val tempo: Float = 0f,      // estimated BPM
    val slowEnergy: Float = 0f, // ~1.5s EMA of energy (alpha 0.015)
    val phrase: Float = 0f,     // ~12s EMA of 0.6*energy+0.4*bass (alpha 0.002)
    val fftMagnitudes: FloatArray = FloatArray(512),   // frequency magnitudes for texture
    val waveform: FloatArray = FloatArray(1024),       // PCM waveform for texture
) {
    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is AudioUniforms) return false
        return bass == other.bass && mid == other.mid && treble == other.treble &&
                energy == other.energy && beat == other.beat && tempo == other.tempo &&
                slowEnergy == other.slowEnergy && phrase == other.phrase &&
                fftMagnitudes.contentEquals(other.fftMagnitudes) &&
                waveform.contentEquals(other.waveform)
    }

    override fun hashCode(): Int {
        var result = bass.hashCode()
        result = 31 * result + mid.hashCode()
        result = 31 * result + treble.hashCode()
        result = 31 * result + energy.hashCode()
        result = 31 * result + beat.hashCode()
        result = 31 * result + tempo.hashCode()
        result = 31 * result + slowEnergy.hashCode()
        result = 31 * result + phrase.hashCode()
        result = 31 * result + fftMagnitudes.contentHashCode()
        result = 31 * result + waveform.contentHashCode()
        return result
    }

    /**
     * Overlay server-computed visualizer@v1 features (loudness/beat/spectrum
     * bands) onto this (local-FFT-derived) snapshot. Server data WINS where
     * present; any field the server didn't send falls back to the local FFT
     * value already in this snapshot. This is the visualizer@v1 "server beat/
     * spectrum with local FFT fallback" merge — kept module-local (visualizer-
     * core has no sendspin-core dependency); the app maps the wire frame into a
     * [ServerAudioFeatures] via [ServerVisualizerMapping].
     */
    fun mergeServer(server: ServerAudioFeatures?): AudioUniforms {
        if (server == null) return this
        return copy(
            bass = server.bass ?: bass,
            mid = server.mid ?: mid,
            treble = server.treble ?: treble,
            energy = server.loudness ?: energy,
            beat = server.beat ?: beat,
        )
    }
}

/**
 * Normalized (0-1) server visualizer features, mapped from a wire
 * visualizer@v1 frame. Any null field means "server didn't provide this — use
 * the local FFT fallback" (see [AudioUniforms.mergeServer]).
 */
data class ServerAudioFeatures(
    val loudness: Float? = null,
    val beat: Float? = null,
    val bass: Float? = null,
    val mid: Float? = null,
    val treble: Float? = null,
    val spectrum: FloatArray? = null,
) {
    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is ServerAudioFeatures) return false
        return loudness == other.loudness && beat == other.beat &&
                bass == other.bass && mid == other.mid && treble == other.treble &&
                (spectrum?.contentEquals(other.spectrum) ?: (other.spectrum == null))
    }

    override fun hashCode(): Int {
        var result = loudness?.hashCode() ?: 0
        result = 31 * result + (beat?.hashCode() ?: 0)
        result = 31 * result + (bass?.hashCode() ?: 0)
        result = 31 * result + (mid?.hashCode() ?: 0)
        result = 31 * result + (treble?.hashCode() ?: 0)
        result = 31 * result + (spectrum?.contentHashCode() ?: 0)
        return result
    }
}

/**
 * Maps raw server visualizer@v1 frame fields (u16/u8 wire values + the
 * negotiated spectrum config) into normalized [ServerAudioFeatures]. Kept as
 * pure functions of primitives so it's unit-testable without a sendspin-core
 * dependency; the app passes the decoded frame's fields straight through.
 */
object ServerVisualizerMapping {
    private const val U16_MAX = 65535f
    private const val U8_MAX = 255f

    /**
     * Build normalized features from the decoded wire fields. [scale]/[fMin]/
     * [fMax] are the negotiated spectrum binning (needed to split spectrum bins
     * into bass/mid/treble by centre frequency).
     */
    fun features(
        loudness: Int?,
        isDownbeat: Boolean?,
        peakStrength: Int?,
        spectrum: IntArray?,
        scale: String,
        fMin: Int,
        fMax: Int,
    ): ServerAudioFeatures {
        val normSpectrum = spectrum?.let { bins -> FloatArray(bins.size) { (bins[it] / U16_MAX).coerceIn(0f, 1f) } }
        val bands = normSpectrum?.let { bandsFromSpectrum(it, scale, fMin, fMax) }
        // Beat pulse: a downbeat is a full pulse; otherwise use onset strength.
        val beat = when {
            isDownbeat == true -> 1f
            peakStrength != null -> (peakStrength / U8_MAX).coerceIn(0f, 1f)
            else -> null
        }
        return ServerAudioFeatures(
            loudness = loudness?.let { (it / U16_MAX).coerceIn(0f, 1f) },
            beat = beat,
            bass = bands?.first,
            mid = bands?.second,
            treble = bands?.third,
            spectrum = normSpectrum,
        )
    }

    /**
     * Average normalized spectrum bins into (bass, mid, treble) by each bin's
     * centre frequency: bass < 250 Hz, mid 250-4000 Hz, treble 4000-[fMax] Hz.
     * Handles log / mel / lin bin spacing.
     */
    fun bandsFromSpectrum(normBins: FloatArray, scale: String, fMin: Int, fMax: Int): Triple<Float, Float, Float> {
        val n = normBins.size
        if (n == 0) return Triple(0f, 0f, 0f)
        var bassSum = 0f; var bassCount = 0
        var midSum = 0f; var midCount = 0
        var trebSum = 0f; var trebCount = 0
        for (i in 0 until n) {
            val f = binCenterHz(i, n, scale, fMin, fMax)
            when {
                f < 250f -> { bassSum += normBins[i]; bassCount++ }
                f < 4000f -> { midSum += normBins[i]; midCount++ }
                else -> { trebSum += normBins[i]; trebCount++ }
            }
        }
        fun avg(sum: Float, count: Int) = if (count > 0) sum / count else 0f
        return Triple(avg(bassSum, bassCount), avg(midSum, midCount), avg(trebSum, trebCount))
    }

    /** Centre frequency (Hz) of display bin [i] of [n] under the given scale. */
    private fun binCenterHz(i: Int, n: Int, scale: String, fMin: Int, fMax: Int): Float {
        if (n <= 1) return fMin.toFloat()
        val t = i.toFloat() / (n - 1)
        return when (scale) {
            "log" -> fMin * Math.pow((fMax.toDouble() / fMin), t.toDouble()).toFloat()
            "mel" -> {
                // Convert fMin/fMax to mel, interpolate, convert back.
                val melMin = hzToMel(fMin.toFloat())
                val melMax = hzToMel(fMax.toFloat())
                melToHz(melMin + t * (melMax - melMin))
            }
            else -> fMin + t * (fMax - fMin) // "lin"
        }
    }

    private fun hzToMel(hz: Float): Float = (2595.0 * Math.log10(1.0 + hz / 700.0)).toFloat()
    private fun melToHz(mel: Float): Float = (700.0 * (Math.pow(10.0, mel / 2595.0) - 1.0)).toFloat()
}
