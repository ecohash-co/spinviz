package com.sendspin.visualizer.fluid

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.security.MessageDigest

/**
 * Param-table gates (design §7.1): the generated FluidParams.kt must be
 * FRESH against scripts/gen5-fluid/params.json (single source of truth),
 * every tier entry complete, the degrade ladder monotonic.
 */
class FluidParamsTest {

    @Test
    fun `generated params are fresh against params json`() {
        val json = FluidTestRepo.paramsJson()
        val sha1 = MessageDigest.getInstance("SHA-1").digest(json)
            .joinToString("") { "%02x".format(it) }
            .substring(0, 8)
        assertEquals(
            "FluidParams.kt is stale — re-run scripts/gen5-fluid/tools/gen_params.py",
            sha1,
            FluidParams.PARAMS_HASH,
        )
    }

    @Test
    fun `all android and rig tiers exist and are complete`() {
        val required = listOf(
            "android_low", "android_medium", "android_high",
            "tvos_hd", "tvos_4k", "rig",
        )
        for (name in required) {
            val t = FluidParams.tiers[name]
            assertTrue("missing tier $name", t != null)
            t!!
            assertTrue("$name sim", t.sim > 0)
            assertTrue("$name dye", t.dye >= t.sim)
            assertTrue("$name bloom", t.bloom > 0)
            assertTrue("$name jacobi", t.jacobi > 0)
            assertTrue("$name blur ladder", t.blurLadder.isNotEmpty())
            assertTrue("$name fps", t.fps == 30 || t.fps == 60)
            assertTrue("$name walkers", t.walkers in 2..3)
        }
    }

    @Test
    fun `low tier honesty - bravia budget`() {
        val low = FluidParams.tiers.getValue("android_low")
        assertEquals(96, low.sim)
        assertEquals(576, low.dye)
        assertEquals(12, low.jacobi)
        assertEquals(listOf(1, 2), low.blurLadder)
        assertEquals(30, low.fps)
        assertEquals(2, low.walkers)
    }

    @Test
    fun `degrade ladder is monotonic`() {
        for (t in FluidParams.tiers.values) {
            assertTrue("degrade jacobi must not exceed ${t.name}'s", FluidParams.degrade_jacobi <= t.jacobi)
            assertTrue(
                "degrade blur must not exceed ${t.name}'s",
                FluidParams.degrade_blur_ladder.size <= t.blurLadder.size,
            )
        }
        assertTrue(FluidParams.degrade_sim_scale < 1f)
        assertTrue(FluidParams.degrade_hysteresis_s > 0f)
        assertTrue(FluidParams.degrade_recover_s > FluidParams.degrade_hysteresis_s)
    }

    @Test
    fun `palette set matches design`() {
        assertEquals(
            listOf("Aurora Drift", "Ember Drift", "Deep Sea", "Moon Milk"),
            FluidParams.palettes.map { it.name },
        )
        for (p in FluidParams.palettes) {
            assertTrue("${p.name} window ordered", p.h1 > p.h0)
            assertTrue("${p.name} sat", p.sat in 0f..1f)
        }
    }

    @Test
    fun `tuned audio gains`() {
        assertEquals(300f, FluidParams.gain_energy)
        assertEquals(12f, FluidParams.gain_bass)
        assertEquals(150f, FluidParams.gain_mid)
        assertEquals(400f, FluidParams.gain_treble)
        assertEquals(300f, FluidParams.gain_slow)
        assertEquals(30f, FluidParams.gain_phrase)
        assertEquals(0.8f, FluidParams.gain_shape_pow)
    }
}
