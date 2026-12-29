package com.sendspin.visualizer.fluid

import com.sendspin.visualizer.CinematicResolution
import kotlin.math.min

/**
 * Fluid-engine tier selection (design §2.4). Pure function of display size +
 * SoC blob — reuses the [CinematicResolution] LOW/HIGH token lists so the
 * fluid tiers and the cinematic resolution tiers can never disagree about
 * which SoC class a box is. Unit-tested against the param table.
 */
object FluidTier {

    const val ANDROID_LOW = "android_low"
    const val ANDROID_MEDIUM = "android_medium"
    const val ANDROID_HIGH = "android_high"

    /** SoC blob + real display width -> fluid tier name. */
    fun chooseName(realWidth: Int, hardwareBlob: String): String {
        val blob = hardwareBlob.lowercase()
        return when {
            CinematicResolution.LOW.any { blob.contains(it) } -> ANDROID_LOW
            CinematicResolution.HIGH.any { blob.contains(it) } -> ANDROID_HIGH
            realWidth >= 1800 -> ANDROID_MEDIUM
            else -> ANDROID_LOW
        }
    }

    /** The param-table spec for a tier name (all tiers exist by unit test). */
    fun spec(name: String): FluidParams.Tier =
        FluidParams.tiers[name] ?: FluidParams.tiers.getValue(ANDROID_LOW)

    /**
     * Drawable (surface fixed-size) per tier: LOW renders at 720p exactly as
     * the cinematic engine does on those boxes; MEDIUM at 1080p; HIGH native
     * capped at 4K (design §2.4 table).
     */
    fun drawableSize(name: String, realWidth: Int, realHeight: Int): Pair<Int, Int> = when (name) {
        ANDROID_HIGH -> {
            val w = if (realWidth > 0) min(realWidth, 3840) else 1920
            val h = if (realHeight > 0) min(realHeight, 2160) else 1080
            w to h
        }
        ANDROID_MEDIUM -> 1920 to 1080
        else -> 1280 to 720
    }
}
