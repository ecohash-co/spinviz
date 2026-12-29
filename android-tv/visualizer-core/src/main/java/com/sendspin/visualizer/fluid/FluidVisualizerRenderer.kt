package com.sendspin.visualizer.fluid

import android.content.Context
import android.view.View
import com.sendspin.visualizer.BeatDetector
import com.sendspin.visualizer.CalibrationConfig
import com.sendspin.visualizer.CinematicResolution
import com.sendspin.visualizer.ComfortSettings
import com.sendspin.visualizer.FFTAnalyzer
import com.sendspin.visualizer.PresetInfo
import com.sendspin.visualizer.VisualizerRenderer
import com.sendspin.visualizer.VisualizerSurfaceView

/**
 * VisualizerRenderer host for the gen-5 fluid engine (design §5.1):
 * feedPcm -> FFTAnalyzer/BeatDetector -> FluidConditioner (analysis rate)
 * -> conductor drives on the GL thread. Presents as a single "preset"; the
 * catalog rows live in ShaderPresetManager with the `fluid` engine
 * discriminator (one per material), and MainActivity swaps this surface in
 * when such a row is selected.
 */
class FluidVisualizerRenderer(
    context: Context,
    /**
     * First material on this surface. Later LEFT/RIGHT swaps go through
     * [setMaterial] so the GLSurfaceView stays alive.
     */
    initialMaterial: FluidMaterial = FluidMaterials.aurora,
) : VisualizerRenderer {

    val tierName: String

    /** Currently showing material. Live swaps do not recreate the GL surface. */
    var material: FluidMaterial = initialMaterial
        private set

    private val surface: FluidSurfaceView
    private val fftAnalyzer = FFTAnalyzer(sampleRate = 48000)
    private val beatDetector = BeatDetector()
    private val conditioner = FluidConditioner(sampleRate = 48000)

    init {
        val real = VisualizerSurfaceView.realDisplaySize(context)
        tierName = FluidTier.chooseName(real.x, CinematicResolution.hardwareBlob())
        surface = FluidSurfaceView(context, tierName, initialMaterial)
        surface.renderer.featureSource = conditioner
        // Analysis-rate cadence (~46.9 Hz): condition once per FFT hop
        // exactly like the rig, never once per PCM chunk.
        fftAnalyzer.onAnalysis = { uniforms ->
            // One 1024-sample FFT hop per callback: exact hop duration (~21.3 ms @48 kHz).
            val hopDt = FFTAnalyzer.FFT_SIZE / fftAnalyzer.sampleRate.toFloat()
            val beat = beatDetector.process(uniforms.bass, hopDt)
            // Fluid's conductor keys on the raw beat >= 0.99 rising edge, so
            // comfort amplitude capping must not erase the pulse.
            conditioner.update(uniforms, beatDetector.rawBeat)
            if (CalibrationConfig.active) {
                CalibrationConfig.observeBeat(beatDetector.rawBeat, System.nanoTime() / 1_000_000.0)
            }
        }
    }

    override val surfaceView: View get() = surface

    override var onPresetChanged: ((PresetInfo) -> Unit)? = null

    /** Invoked (any thread) if the engine turns out unavailable on this GPU. */
    var onUnavailable: (() -> Unit)?
        get() = surface.renderer.onUnavailable
        set(value) {
            surface.renderer.onUnavailable = value
        }

    val unavailable: Boolean get() = surface.renderer.unavailable

    /**
     * True when only this material's display variant failed — the engine is
     * healthy, so the host hides this row alone (see [FluidRenderer.materialFailure]).
     */
    val materialFailure: Boolean get() = surface.renderer.materialFailure

    /** Catalog id to hide when [materialFailure] is set (may differ from [material]). */
    val failedMaterialId: String? get() = surface.renderer.failedMaterialId

    /**
     * Swap the display pass + conductor overlay on the live GL surface.
     * Tearing the surface down to change materials went black on BRAVIA.
     */
    fun setMaterial(next: FluidMaterial) {
        if (next.id == material.id) return
        material = next
        surface.renderer.requestMaterial(next)
    }

    override fun setSampleRate(sampleRate: Int) {
        fftAnalyzer.setSampleRate(sampleRate)
        conditioner.setSampleRate(sampleRate)
    }

    override fun feedPcm(pcmBytes: ByteArray, channels: Int) {
        fftAnalyzer.feedPcm(pcmBytes, channels)
    }

    // The fluid engine is one vibe — next/previous are no-ops (the host's
    // ambient preset cycling lives in ShaderVisualizerRenderer's catalog).
    override fun nextPreset() {
        onPresetChanged?.invoke(currentPreset)
    }

    override fun previousPreset() {
        onPresetChanged?.invoke(currentPreset)
    }

    override val currentPreset: PresetInfo
        get() = PresetInfo(name = material.label, index = 0, total = 1)

    override val presetCount: Int get() = 1

    override fun onResume() = surface.onResume()

    override fun onPause() = surface.onPause()

    override fun destroy() {
        // GLSurfaceView teardown rides the Activity/view lifecycle; drop the
        // audio hook so a stale renderer can't keep conditioning.
        fftAnalyzer.onAnalysis = null
    }

    /** Settings: animation speed (1.0 = real-time) -> dt + walker speed. */
    fun setSpeed(scale: Float) {
        surface.renderer.speedScale = scale
    }

    /** Settings: visual intensity -> splat dye + bloom intensity. */
    fun setIntensity(scale: Float) {
        surface.renderer.intensityScale = scale
    }

    /**
     * Apply comfort controls: beat detector cooldown/amplitude/decay and the
     * fluid speed/intensity multipliers (OFF = identity).
     */
    fun setComfort(comfort: ComfortSettings) {
        beatDetector.applyComfort(comfort)
        surface.renderer.comfortSpeedScale = comfort.fluidSpeedScale
        surface.renderer.comfortIntensityScale = comfort.fluidIntensityScale
    }

    companion object {
        /** Kept for callers that want the default row's name. */
        const val PRESET_NAME = "Aurora Drift"
    }
}
