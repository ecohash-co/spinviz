package com.sendspin.visualizer.fluid

import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * Tier-mapping gates (design §7.1) — mirrors CinematicResolutionTest's blob
 * strings so the fluid tiers and cinematic resolutions can never disagree
 * about a SoC class.
 */
class FluidTierTest {

    @Test
    fun `bravia mt5895 blob maps to android_low`() {
        val blob = "mt5895 BRAVIA_ATV3_4K BRAVIA_ATV3_4K XR-65A80CJ Sony BRAVIA_ATV3_4K"
        assertEquals(FluidTier.ANDROID_LOW, FluidTier.chooseName(3840, blob))
        assertEquals(1280 to 720, FluidTier.drawableSize(FluidTier.ANDROID_LOW, 3840, 2160))
    }

    @Test
    fun `mali-g52 blob maps to android_low regardless of panel size`() {
        assertEquals(FluidTier.ANDROID_LOW, FluidTier.chooseName(3840, "generic Mali-G52 board"))
    }

    @Test
    fun `shield blobs map to android_high with native drawable capped at 4k`() {
        for (blob in listOf(
            "darcy darcy foster Sony SHIELD Android TV NVIDIA",
            "mdarcy mdarcy mdarcy SHIELD Android TV NVIDIA mdarcy",
            "sif tegra sif NVIDIA SHIELD",
        )) {
            assertEquals(blob, FluidTier.ANDROID_HIGH, FluidTier.chooseName(3840, blob))
        }
        assertEquals(3840 to 2160, FluidTier.drawableSize(FluidTier.ANDROID_HIGH, 3840, 2160))
        assertEquals(3840 to 2160, FluidTier.drawableSize(FluidTier.ANDROID_HIGH, 7680, 4320))
        assertEquals(1920 to 1080, FluidTier.drawableSize(FluidTier.ANDROID_HIGH, 0, 0))
    }

    @Test
    fun `unknown large panel maps to android_medium at 1080p`() {
        assertEquals(FluidTier.ANDROID_MEDIUM, FluidTier.chooseName(1920, "unknown newbox"))
        assertEquals(1920 to 1080, FluidTier.drawableSize(FluidTier.ANDROID_MEDIUM, 1920, 1080))
    }

    @Test
    fun `unknown small panel maps to android_low`() {
        assertEquals(FluidTier.ANDROID_LOW, FluidTier.chooseName(1280, "unknown oldbox"))
        assertEquals(FluidTier.ANDROID_LOW, FluidTier.chooseName(0, ""))
    }

    @Test
    fun `every android tier name resolves to a param-table spec`() {
        for (name in listOf(FluidTier.ANDROID_LOW, FluidTier.ANDROID_MEDIUM, FluidTier.ANDROID_HIGH)) {
            assertEquals(name, FluidTier.spec(name).name)
        }
        // Unknown names fall back to LOW, never crash.
        assertEquals(FluidTier.ANDROID_LOW, FluidTier.spec("nope").name)
    }
}
