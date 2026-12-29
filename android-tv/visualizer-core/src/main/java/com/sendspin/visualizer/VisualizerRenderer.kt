package com.sendspin.visualizer

import android.view.View

interface VisualizerRenderer {
    val surfaceView: View
    fun feedPcm(pcmBytes: ByteArray, channels: Int)

    /** Negotiated stream sample rate (Hz) for analyzer timing/frequency bins. */
    fun setSampleRate(sampleRate: Int) {}

    /**
     * Advance to the next / previous preset. These return Unit: for GL-backed
     * renderers the actual switch is queued onto the GL thread and completes
     * asynchronously, so a synchronously-returned PresetInfo would be stale
     * (the *old* preset). Observe [onPresetChanged] for the authoritative
     * post-switch state instead.
     */
    fun nextPreset()
    fun previousPreset()

    /**
     * Invoked (on the main thread) whenever the active preset or playlist
     * changes — manual switch, auto-advance, mood/vibe change, or the deferred
     * initial load completing after asset extraction. Callers should drive their
     * UI from this rather than the return value of [nextPreset]/[previousPreset].
     */
    var onPresetChanged: ((PresetInfo) -> Unit)?

    val currentPreset: PresetInfo
    val presetCount: Int
    fun onResume()
    fun onPause()
    fun destroy()
}
