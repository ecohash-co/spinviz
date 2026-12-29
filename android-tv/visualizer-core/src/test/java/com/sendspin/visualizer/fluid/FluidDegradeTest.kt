package com.sendspin.visualizer.fluid

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Adaptive degrade ladder gates (design §2.4): 5 s hysteresis before a step
 * down, 30 s headroom before recovery, steps in order Jacobi -> blur -> sim
 * scale, never past the ends.
 */
class FluidDegradeTest {

    private val tier = FluidParams.tiers.getValue("android_low") // 30 fps target

    private fun feed(d: FluidDegrade, dt: Float, seconds: Float): Int {
        var changes = 0
        var t = 0f
        while (t < seconds) {
            if (d.frame(dt)) changes++
            t += dt
        }
        return changes
    }

    @Test
    fun `steady on-target frames never degrade`() {
        val d = FluidDegrade(tier)
        feed(d, 1f / 30f, 120f)
        assertEquals(0, d.level)
        assertEquals(tier.jacobi, d.jacobi)
        assertEquals(tier.blurLadder, d.blurLadder)
        assertEquals(1f, d.simScale)
    }

    @Test
    fun `brief misses inside hysteresis do not degrade`() {
        val d = FluidDegrade(tier)
        feed(d, 1f / 15f, 3f) // missing badly, but < 5 s
        assertEquals(0, d.level)
        feed(d, 1f / 30f, 1f) // recovers — timer resets
        feed(d, 1f / 15f, 3f)
        assertEquals(0, d.level)
    }

    @Test
    fun `sustained misses walk the ladder in order`() {
        val d = FluidDegrade(tier)
        feed(d, 1f / 15f, 6f)
        assertEquals(1, d.level)
        assertEquals(FluidParams.degrade_jacobi, d.jacobi)
        assertEquals(tier.blurLadder, d.blurLadder)

        feed(d, 1f / 15f, 6f)
        assertEquals(2, d.level)
        assertEquals(FluidParams.degrade_blur_ladder, d.blurLadder)
        assertEquals(1f, d.simScale)

        feed(d, 1f / 15f, 6f)
        assertEquals(3, d.level)
        assertEquals(FluidParams.degrade_sim_scale, d.simScale)

        // Never past the bottom.
        feed(d, 1f / 15f, 30f)
        assertEquals(3, d.level)
    }

    @Test
    fun `recovery needs 30s of headroom and steps back up`() {
        val d = FluidDegrade(tier)
        feed(d, 1f / 15f, 6f)
        assertEquals(1, d.level)
        feed(d, 1f / 30f, 20f) // not enough headroom yet
        assertEquals(1, d.level)
        feed(d, 1f / 30f, 15f) // crosses 30 s total
        assertEquals(0, d.level)
        // And never past the top.
        feed(d, 1f / 30f, 60f)
        assertEquals(0, d.level)
    }

    @Test
    fun `a miss during recovery resets the headroom timer`() {
        val d = FluidDegrade(tier)
        feed(d, 1f / 15f, 6f)
        assertEquals(1, d.level)
        feed(d, 1f / 30f, 25f)
        assertFalse(d.frame(1f / 10f)) // one bad frame resets recovery
        feed(d, 1f / 30f, 25f)
        assertEquals("headroom timer should have reset", 1, d.level)
        feed(d, 1f / 30f, 6f)
        assertEquals(0, d.level)
    }

    @Test
    fun `sixty fps tier uses its own target`() {
        val d = FluidDegrade(FluidParams.tiers.getValue("android_high"))
        feed(d, 1f / 60f, 60f)
        assertEquals(0, d.level)
        feed(d, 1f / 40f, 6f) // 25 ms vs 16.7 target -> miss
        assertTrue(d.level >= 1)
    }
}
