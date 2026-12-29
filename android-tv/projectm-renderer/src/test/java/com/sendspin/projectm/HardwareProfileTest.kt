package com.sendspin.projectm

import com.sendspin.projectm.HardwareProfile.Tier
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class HardwareProfileTest {

    @Test
    fun `unknown SoC defaults LOW not MEDIUM`() {
        val (tier, source) = HardwareProfile.matchBuildTier("generic", "generic", "")
        assertEquals(Tier.LOW, tier)
        assertEquals("build:unknown", source)
    }

    @Test
    fun `LOW SoC patterns match before HIGH`() {
        assertEquals(Tier.LOW, HardwareProfile.matchBuildTier("mt5895", "mt5895", "mt5895").first)
        assertEquals(Tier.LOW, HardwareProfile.matchBuildTier("s905y4", "odroid", "").first)
        assertEquals(Tier.LOW, HardwareProfile.matchBuildTier("mt5895-darcy", "", "").first)
    }

    @Test
    fun `Shield HIGH match is first after LOW`() {
        assertEquals(Tier.HIGH, HardwareProfile.matchBuildTier("darcy", "darcy", "").first)
        assertEquals(Tier.HIGH, HardwareProfile.matchBuildTier("mdarcy", "mdarcy", "").first)
        assertEquals(Tier.HIGH, HardwareProfile.matchBuildTier("sif", "sif", "").first)
        assertEquals("build:darcy", HardwareProfile.matchBuildTier("darcy", "darcy", "").second)
    }

    @Test
    fun `LOW and MEDIUM match tvOS 1080p mesh`() {
        val low = HardwareProfile.forTier(Tier.LOW, "test")
        assertEquals(32, low.meshWidth)
        assertEquals(24, low.meshHeight)
        assertEquals(1920, low.renderWidth)
        assertEquals(1080, low.renderHeight)

        val med = HardwareProfile.forTier(Tier.MEDIUM, "test")
        assertEquals(32, med.meshWidth)
        assertEquals(24, med.meshHeight)
        assertEquals(1920, med.renderWidth)
        assertEquals(1080, med.renderHeight)
    }

    @Test
    fun `HIGH stays 1080p with denser mesh`() {
        val high = HardwareProfile.forTier(Tier.HIGH, "test")
        assertEquals(48, high.meshWidth)
        assertEquals(36, high.meshHeight)
        assertEquals(1920, high.renderWidth)
        assertEquals(1080, high.renderHeight)
    }

    @Test
    fun `GL mali-g52 or g31 downgrades MEDIUM and HIGH to LOW`() {
        assertEquals(Tier.LOW, HardwareProfile.downgradeFromGl(Tier.MEDIUM, "Mali-G52"))
        assertEquals(Tier.LOW, HardwareProfile.downgradeFromGl(Tier.HIGH, "Mali-G31 MP2"))
        assertEquals(Tier.LOW, HardwareProfile.downgradeFromGl(Tier.LOW, "Mali-G52"))
    }

    @Test
    fun `GL never upgrades via confirm path`() {
        assertEquals(Tier.LOW, HardwareProfile.downgradeFromGl(Tier.LOW, "Adreno (TM) 730"))
        assertEquals(Tier.MEDIUM, HardwareProfile.downgradeFromGl(Tier.MEDIUM, "NVIDIA Tegra"))
        assertEquals(Tier.MEDIUM, HardwareProfile.downgradeFromGl(Tier.MEDIUM, "Adreno (TM) 640"))
        assertEquals(Tier.HIGH, HardwareProfile.downgradeFromGl(Tier.HIGH, "NVIDIA Tegra"))
    }

    @Test
    fun `unknown GL renderer leaves build tier`() {
        assertEquals(Tier.MEDIUM, HardwareProfile.downgradeFromGl(Tier.MEDIUM, "unknown"))
        assertEquals(Tier.HIGH, HardwareProfile.downgradeFromGl(Tier.HIGH, ""))
        assertNull(HardwareProfile.glSuggestedTier("llvmpipe"))
        assertEquals(Tier.LOW, HardwareProfile.glSuggestedTier("Mali-G52 MP2"))
        assertEquals(Tier.HIGH, HardwareProfile.glSuggestedTier("NVIDIA Tegra"))
    }
}
