package com.sendspin.visualizer

/**
 * Accessibility / comfort controls, applied at the engine level (no scene edits,
 * no uniform-contract change). Both flags default OFF and every derived scale is
 * an exact identity (1.0 / 200 ms / 1.0) when both are OFF, so today's look is
 * unchanged.
 *
 * Numeric policy (documented once; Settings captions summarise it):
 *  - reduceFlashes: delivered beat amplitude ×0.6; beat cooldown ≥400 ms
 *    (≤2.5 beat events/s); bloom ×0.6. Feedback unchanged.
 *  - reduceMotion: beat amplitude ×0.6; beat decay half-life ×1.5 (calmer, longer
 *    tail); bloom ×0.6; feedback ×0.5; fluid speed ×0.6 / intensity ×0.7;
 *    projectM intensity forced to the CALM mapping (beatSensitivity 0.35,
 *    pcmGain 0.6).
 *  - Both on: combine defensively — min() of scales, max() of cooldowns, OR of
 *    flags (so each property is the stronger of the two).
 *
 * Limitations (not reachable at engine level without a uniform-contract change):
 * no frame-to-frame luminance slew cap; scene camera drift (u_time) is not
 * reduced; Android P1 scenes without the post pass have no bloom knob (beat
 * amplitude/cooldown still apply).
 */
data class ComfortSettings(
    val reduceFlashes: Boolean = false,
    val reduceMotion: Boolean = false,
) {
    /** Scale applied to the delivered beat (u_beat in scenes). */
    val beatAmplitudeScale: Float = if (reduceFlashes || reduceMotion) 0.6f else 1f

    /** Minimum interval between beat events, milliseconds (default 200 ms). */
    val beatCooldownMs: Long = if (reduceFlashes) 400L else 200L

    /** Multiplier on the post bloom amount (0..1 preset value). */
    val bloomScale: Float = if (reduceFlashes || reduceMotion) 0.6f else 1f

    /** Multiplier on the post temporal-feedback amount. */
    val feedbackScale: Float = if (reduceMotion) 0.5f else 1f

    /** Multiplier on the beat decay half-life (1.5 = 142.2 ms → 213.3 ms). */
    val beatDecayScale: Float = if (reduceMotion) 1.5f else 1f

    /** Multiplier on the fluid sim speed (dt scale). */
    val fluidSpeedScale: Float = if (reduceMotion) 0.6f else 1f

    /** Multiplier on the fluid splat dye + bloom intensity. */
    val fluidIntensityScale: Float = if (reduceMotion) 0.7f else 1f

    /** True when projectM should ignore the user's intensity and use CALM values. */
    val projectmCalm: Boolean = reduceMotion

    /**
     * Effective projectM intensity pair (beatSensitivity, pcmGain). Identity
     * when [projectmCalm] is false; CALM values otherwise.
     */
    fun projectMIntensity(
        beatSensitivity: Float,
        pcmGain: Float,
        calmBeatSensitivity: Float,
        calmPcmGain: Float,
    ): Pair<Float, Float> =
        if (projectmCalm) calmBeatSensitivity to calmPcmGain else beatSensitivity to pcmGain
}
