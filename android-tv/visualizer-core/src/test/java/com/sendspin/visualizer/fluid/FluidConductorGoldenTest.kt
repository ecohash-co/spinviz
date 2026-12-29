package com.sendspin.visualizer.fluid

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.abs
import kotlin.math.max

/**
 * Golden conductor gate (design §6.1/§7.1): the Kotlin conductor must
 * reproduce the CANONICAL C++ conductor (extracted from
 * scripts/gen5-fluid/harness/fluid_gate.cpp by tools/gen_vectors.sh) over
 * the shared traces in scripts/gen5-fluid/params/test_vectors.json:
 *
 *  - splat COUNTS and palette indices exactly (events: beat/burst/section
 *    refractories, silence calm profile, LOW-tier burst splitting);
 *  - all float outputs within tolerance (the RNG is bit-exact; the only
 *    divergence source is platform float transcendentals).
 */
class FluidConductorGoldenTest {

    @Test
    fun `kotlin conductor matches the canonical C++ conductor traces`() {
        val root = JSONObject(FluidTestRepo.testVectorsJson())
        assertEquals(
            "test_vectors.json was generated from different params — re-run gen_vectors.sh",
            FluidParams.PARAMS_HASH,
            root.getString("params_hash"),
        )
        val dt = root.getDouble("dt").toFloat()
        val aspect = root.getDouble("aspect").toFloat()
        val seed = root.getInt("seed")
        val fps = root.getInt("fps")

        val vectors = root.getJSONArray("vectors")
        assertTrue("expected several golden traces", vectors.length() >= 5)
        for (vi in 0 until vectors.length()) {
            val vec = vectors.getJSONObject(vi)
            val name = vec.getString("name")
            val conductor = FluidConductor(
                seed = seed,
                nWalkers = vec.getInt("walkers"),
                pulseArms = vec.getInt("arms"),
                lowTier = vec.getBoolean("low"),
                aspect = aspect,
                fps = fps,
            )
            val out = ArrayList<FluidConductor.SplatCmd>()
            val drives = FluidConductor.FrameDrives()
            val frames = vec.getJSONArray("frames")
            for (fi in 0 until frames.length()) {
                val fr = frames.getJSONObject(fi)
                val i = fr.getInt("i")
                val inp = fr.getJSONArray("in")
                val features = FluidConductor.Features(
                    nE = inp.getDouble(0).toFloat(),
                    nB = inp.getDouble(1).toFloat(),
                    nM = inp.getDouble(2).toFloat(),
                    nT = inp.getDouble(3).toFloat(),
                    nS = inp.getDouble(4).toFloat(),
                    nP = inp.getDouble(5).toFloat(),
                    cent = inp.getDouble(6).toFloat(),
                    nFlux = inp.getDouble(7).toFloat(),
                    beatEdge = inp.getInt(8) == 1,
                )
                conductor.frame(features, dt, i / fps.toDouble(), out, drives)

                val ctx = "$name frame $i"
                assertEquals("$ctx splat count", fr.getInt("n"), out.size)
                assertClose(ctx, "curl", fr.getDouble("curl"), drives.curl)
                assertClose(ctx, "velDiss", fr.getDouble("vd"), drives.velDiss)
                assertClose(ctx, "dyeDiss", fr.getDouble("dd"), drives.dyeDiss)
                assertEquals("$ctx palette index", fr.getInt("pi"), conductor.palIndex)
                assertClose(ctx, "palFade", fr.getDouble("pf"), conductor.palFade)

                val splats = fr.optJSONArray("s") ?: continue
                assertEquals("$ctx splat list size", splats.length(), out.size)
                for (k in 0 until splats.length()) {
                    val s = splats.getJSONArray(k)
                    val got = out[k]
                    assertClose(ctx, "splat[$k].x", s.getDouble(0), got.x)
                    assertClose(ctx, "splat[$k].y", s.getDouble(1), got.y)
                    assertClose(ctx, "splat[$k].dx", s.getDouble(2), got.dx)
                    assertClose(ctx, "splat[$k].dy", s.getDouble(3), got.dy)
                    assertClose(ctx, "splat[$k].r", s.getDouble(4), got.r)
                    assertClose(ctx, "splat[$k].g", s.getDouble(5), got.g)
                    assertClose(ctx, "splat[$k].b", s.getDouble(6), got.b)
                    assertClose(ctx, "splat[$k].radius", s.getDouble(7), got.radiusScale)
                }
            }
        }
    }

    private fun assertClose(ctx: String, field: String, expected: Double, actual: Float) {
        val tol = max(2e-3, abs(expected) * 1.5e-3)
        assertTrue(
            "$ctx $field: expected $expected got $actual (tol $tol)",
            abs(expected - actual) <= tol,
        )
    }
}
