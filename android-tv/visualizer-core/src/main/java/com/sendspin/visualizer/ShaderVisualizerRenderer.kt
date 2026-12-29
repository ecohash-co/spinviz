package com.sendspin.visualizer

import android.content.Context
import android.view.View

class ShaderVisualizerRenderer(context: Context) : VisualizerRenderer {

    private val glSurfaceView = VisualizerSurfaceView(context)
    private val fftAnalyzer = FFTAnalyzer(sampleRate = 48000)
    private val beatDetector = BeatDetector()
    private val presetManager = ShaderPresetManager()

    override val surfaceView: View get() = glSurfaceView

    override var onPresetChanged: ((PresetInfo) -> Unit)? = null

    /**
     * Fired whenever a preset change lands on a row with a different engine
     * discriminator ([ShaderPreset.ENGINE_SCENE] vs [ShaderPreset.ENGINE_FLUID]).
     * The host swaps the visible surface accordingly (gen-5 fluid design §5.1).
     */
    var onEngineChanged: ((String, String) -> Unit)? = null

    /** Engine discriminator of the currently selected catalog row. */
    val currentEngine: String get() = presetManager.current.engine

    /** Fluid material id of the currently selected row ("" on scene rows). */
    val currentMaterial: String get() = presetManager.current.material

    override fun setSampleRate(sampleRate: Int) {
        fftAnalyzer.setSampleRate(sampleRate)
    }

    override fun feedPcm(pcmBytes: ByteArray, channels: Int) {
        fftAnalyzer.feedPcm(pcmBytes, channels)
        val fft = fftAnalyzer.currentUniforms
        // Real duration of this PCM chunk: 16-bit samples at the analyzer's rate.
        val frames = pcmBytes.size / (2 * channels.coerceAtLeast(1))
        val chunkDt = frames / fftAnalyzer.sampleRate.toFloat()
        val beatValue = beatDetector.process(fft.bass, chunkDt)
        val bpmValue = beatDetector.bpm
        if (CalibrationConfig.active) {
            CalibrationConfig.observeBeat(beatDetector.rawBeat, System.nanoTime() / 1_000_000.0)
        }

        glSurfaceView.renderer.audioUniforms = AudioUniforms(
            bass = fft.bass,
            mid = fft.mid,
            treble = fft.treble,
            energy = fft.energy,
            beat = beatValue,
            tempo = bpmValue,
            slowEnergy = fft.slowEnergy,
            phrase = fft.phrase,
            fftMagnitudes = fft.fftMagnitudes,
            waveform = fft.waveform,
        )
    }

    override fun nextPreset() {
        applyPreset(presetManager.next())
        onPresetChanged?.invoke(toPresetInfo())
    }

    override fun previousPreset() {
        applyPreset(presetManager.previous())
        onPresetChanged?.invoke(toPresetInfo())
    }

    /**
     * Route a catalog row to its engine: scene rows compile on this GL
     * surface; fluid rows have no shader file — the host swaps in the fluid
     * surface on [onEngineChanged].
     */
    private fun applyPreset(preset: ShaderPreset) {
        if (preset.engine == ShaderPreset.ENGINE_SCENE) {
            glSurfaceView.renderer.loadPreset(preset.filename)
        }
        onEngineChanged?.invoke(preset.engine, preset.material)
    }

    /**
     * Runtime capability failure: hide the fluid row and land on a scene row
     * so the screen never goes black (dangling-default lesson, day one).
     */
    fun hideFluidRow() {
        val wasFluid = presetManager.current.engine == ShaderPreset.ENGINE_FLUID
        presetManager.removeEngine(ShaderPreset.ENGINE_FLUID)
        if (wasFluid) {
            applyPreset(presetManager.current)
            onPresetChanged?.invoke(toPresetInfo())
        }
    }

    /**
     * One fluid material failed to build (its display variant) while the
     * engine is otherwise healthy: hide just that row. If it was the selected
     * one, land on whatever the catalog now points at — which may still be
     * another fluid material.
     */
    fun hideFluidMaterial(material: String) {
        val wasCurrent = presetManager.current.engine == ShaderPreset.ENGINE_FLUID &&
            presetManager.current.material == material
        presetManager.removeMaterial(material)
        if (wasCurrent) {
            applyPreset(presetManager.current)
            onPresetChanged?.invoke(toPresetInfo())
        }
    }

    override val currentPreset: PresetInfo
        get() = toPresetInfo()

    override val presetCount: Int
        get() = presetManager.count

    override fun onResume() {
        glSurfaceView.onResume()
    }

    override fun onPause() {
        glSurfaceView.onPause()
    }

    override fun destroy() {
        // GLSurfaceView cleanup is handled by Activity lifecycle
    }

    /** Apply comfort controls to the beat analyzer + post scales (OFF = identity). */
    fun setComfort(comfort: ComfortSettings) {
        beatDetector.applyComfort(comfort)
        glSurfaceView.renderer.setComfort(comfort)
    }

    val fftUniforms: AudioUniforms
        get() = fftAnalyzer.currentUniforms

    val beatValue: Float
        get() = beatDetector.beat

    val bpmValue: Float
        get() = beatDetector.bpm

    // Vibe browser integration
    fun setCategory(category: String?) {
        presetManager.setCategory(category)
        applyPreset(presetManager.current)
    }

    fun getPresetNames(): List<String> = presetManager.getPresetNames()

    fun getAllPresetNames(): List<String> = presetManager.getAllPresetNames()

    fun getPresetIds(): List<String> = presetManager.getPresetIds()

    fun allPresetIds(): List<String> = presetManager.allPresetIds()

    fun jumpToPreset(index: Int) {
        applyPreset(presetManager.jumpToPreset(index))
        onPresetChanged?.invoke(toPresetInfo())
    }

    private fun toPresetInfo(): PresetInfo = PresetInfo(
        name = presetManager.current.name,
        index = presetManager.currentIndex(),
        total = presetManager.count,
        id = presetManager.currentId(),
    )
}
