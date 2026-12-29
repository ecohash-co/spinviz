package com.sendspin.visualizer.fluid

/**
 * Adaptive degrade ladder (design §2.4): if sustained frame time misses the
 * tier target by more than [FluidParams.degrade_miss_ratio], step down after
 * [FluidParams.degrade_hysteresis_s] of continuous missing; recover one step
 * after [FluidParams.degrade_recover_s] of continuous headroom.
 *
 * Levels: 0 = full tier · 1 = Jacobi -> [FluidParams.degrade_jacobi] ·
 * 2 = + blur ladder -> [FluidParams.degrade_blur_ladder] · 3 = + sim res
 * x[FluidParams.degrade_sim_scale] (FBO rebuild).
 *
 * Pure (no clocks, no GL): fed measured frame dt, unit-testable.
 */
class FluidDegrade(private val tier: FluidParams.Tier) {

    var level = 0
        private set

    private var missTimer = 0f
    private var okTimer = 0f

    private val targetDt = 1f / tier.fps
    private val missDt = targetDt * (1f + FluidParams.degrade_miss_ratio)

    /**
     * Feed one measured frame interval (seconds). Returns true when the
     * ladder position changed (caller logs + reapplies derived settings).
     */
    fun frame(frameDt: Float): Boolean {
        if (frameDt > missDt) {
            missTimer += frameDt
            okTimer = 0f
        } else {
            okTimer += frameDt
            missTimer = 0f
        }
        if (missTimer >= FluidParams.degrade_hysteresis_s && level < MAX_LEVEL) {
            level++
            missTimer = 0f
            okTimer = 0f
            return true
        }
        if (okTimer >= FluidParams.degrade_recover_s && level > 0) {
            level--
            missTimer = 0f
            okTimer = 0f
            return true
        }
        return false
    }

    val jacobi: Int get() = if (level >= 1) FluidParams.degrade_jacobi else tier.jacobi

    val blurLadder: List<Int> get() = if (level >= 2) FluidParams.degrade_blur_ladder else tier.blurLadder

    val simScale: Float get() = if (level >= 3) FluidParams.degrade_sim_scale else 1f

    companion object {
        const val MAX_LEVEL = 3
    }
}
