package com.sendspin.visualizer.fluid

import com.sendspin.visualizer.ShaderPreset
import com.sendspin.visualizer.ShaderPresetManager
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.security.MessageDigest

/**
 * Material gates (gen-5.1). A material is the canonical Aurora param table
 * with a handful of keys overridden plus its own display pass, so the
 * contract worth pinning is:
 *
 *  - Aurora is EXACTLY params.json, with every engine hook at its inert
 *    default (the rig proves this renders byte-identically; this proves the
 *    Kotlin table agrees);
 *  - each material overrides exactly the keys its JSON names and INHERITS
 *    every other key — a generated-code bug that dropped an override or
 *    leaked one across materials would otherwise be invisible;
 *  - the generated overlay hashes are fresh against the JSON;
 *  - every material ships the display variant it names;
 *  - the catalog has one row per material under its shipped label.
 */
class FluidMaterialsTest {

    // Keys that are Int on FluidMaterial; everything else in the merged
    // sim/display/conductor tables is Float.
    private val intKeys = setOf(
        "walker_count", "walker_count_low", "pulse_arms",
        "pulse_arms_low", "burst_splats_min", "burst_splats_max",
    )

    private fun field(m: FluidMaterial, name: String): Any {
        val f = FluidMaterial::class.java.getDeclaredField(name)
        f.isAccessible = true
        return f.get(m)
    }

    private fun floatField(m: FluidMaterial, name: String): Float =
        when (val v = field(m, name)) {
            is Float -> v
            is Int -> v.toFloat()
            else -> error("field $name is ${v.javaClass}")
        }

    private fun canonicalJson(): JSONObject =
        JSONObject(String(FluidTestRepo.paramsJson(), Charsets.UTF_8))

    /** Every scalar key of the sim/display/conductor sections. */
    private fun scalarKeys(root: JSONObject): List<Pair<String, Float>> {
        val out = ArrayList<Pair<String, Float>>()
        for (section in listOf("sim", "display", "conductor")) {
            val obj = root.getJSONObject(section)
            for (k in obj.keys()) {
                if (obj.optJSONArray(k) != null) continue // glow_a / glow_b
                out.add(k to obj.getDouble(k).toFloat())
            }
        }
        return out
    }

    @Test
    fun `aurora is exactly the canonical param table`() {
        val root = canonicalJson()
        val aurora = FluidMaterials.aurora
        for ((k, v) in scalarKeys(root)) {
            assertEquals("aurora.$k must equal params.json", v, floatField(aurora, k), 0f)
        }
        // Display float3s.
        val disp = root.getJSONObject("display")
        for (k in listOf("glow_a", "glow_b")) {
            val arr = disp.getJSONArray(k)
            val got = field(aurora, k) as FloatArray
            for (i in 0 until arr.length()) {
                assertEquals("aurora.$k[$i]", arr.getDouble(i).toFloat(), got[i], 0f)
            }
        }
        val pals = root.getJSONArray("palettes")
        assertEquals("aurora palette count", pals.length(), aurora.palettes.size)
        for (i in 0 until pals.length()) {
            assertEquals(pals.getJSONObject(i).getString("name"), aurora.palettes[i].name)
        }
        assertEquals("aurora renders the canonical display pass", "display.frag", aurora.displayShader)
        assertEquals("aurora has no overlay", "", aurora.overlayHash)
    }

    @Test
    fun `aurora leaves every engine hook inert`() {
        val a = FluidMaterials.aurora
        // These are the hooks the materials added to the shared engine. At
        // these values the C++ rig reproduces the pre-material Aurora stats
        // TSV byte-for-byte; the Kotlin conductor must start from the same
        // place or the two platforms diverge.
        assertEquals("splat ceiling stays per-channel min", 0f, a.dye_clamp_hue, 0f)
        assertEquals("no hue quantization", 0f, a.hue_quantize, 0f)
        assertEquals("no value ramp", 0f, a.hue_value_ramp, 0f)
        assertEquals("no saturation ramp", 0f, a.hue_sat_ramp, 0f)
        assertEquals("fold rate from nMid", 0f, a.walker_speed_slow_weight, 0f)
        assertEquals("dye level keeps Aurora's nSlow weight", 0.5f, a.dye_level_slow_weight, 0f)
        assertEquals("beat is a radial splash", 0f, a.pulse_edge, 0f)
        assertEquals("no ember tint on pulses", 0f, a.pulse_ember, 0f)
        assertEquals("no ember tint on bursts", 0f, a.burst_ember, 0f)
        assertEquals("walkers keep full radius in calm", 1f, a.walker_radius_calm, 0f)
        assertTrue("all walkers paint in calm", a.calm_walkers >= 3f)
        assertFalse("buoyancy off", a.usesBuoyancy)
        assertFalse("hue-preserving clamp off", a.usesDyeClampHue)
        // Full-frame walker window.
        assertEquals(0.5f, a.walker_x_center, 0f)
        assertEquals(0.42f, a.walker_x_amp, 0f)
        assertEquals(0.5f, a.walker_y_center, 0f)
        assertEquals(0.38f, a.walker_y_amp, 0f)
    }

    @Test
    fun `every shipped material has a generated entry`() {
        val ids = FluidTestRepo.materialIds()
        assertTrue("expected the shipped materials on disk", ids.isNotEmpty())
        for (id in ids) {
            assertNotNull("FluidMaterials is missing '$id' — re-run gen_params.py",
                FluidMaterials.byId(id))
        }
        assertEquals(
            "FluidMaterials.all must be Aurora plus every shipped overlay",
            (listOf("aurora") + ids).sorted(),
            FluidMaterials.all.map { it.id }.sorted(),
        )
    }

    @Test
    fun `each material overrides exactly its overlay keys and inherits the rest`() {
        val canon = canonicalJson()
        val canonScalars = scalarKeys(canon).toMap()
        for (id in FluidTestRepo.materialIds()) {
            val mat = FluidMaterials.byId(id)!!
            val over = JSONObject(String(FluidTestRepo.materialParamsJson(id), Charsets.UTF_8))
            val overridden = HashSet<String>()
            for (section in listOf("sim", "display", "conductor")) {
                val obj = over.optJSONObject(section) ?: continue
                for (k in obj.keys()) {
                    if (obj.optJSONArray(k) != null) {
                        val arr = obj.getJSONArray(k)
                        val got = field(mat, k) as FloatArray
                        for (i in 0 until arr.length()) {
                            assertEquals("$id.$k[$i]", arr.getDouble(i).toFloat(), got[i], 0f)
                        }
                    } else {
                        val want = obj.getDouble(k).toFloat()
                        assertEquals("$id.$k must match its overlay", want, floatField(mat, k), 0f)
                        if (k in intKeys) {
                            assertTrue("$id.$k is an Int field", field(mat, k) is Int)
                        }
                    }
                    overridden.add(k)
                }
            }
            assertTrue("$id overrides nothing — is its JSON empty?", overridden.isNotEmpty())
            // Everything it did NOT name must still be canonical.
            for ((k, v) in canonScalars) {
                if (k in overridden) continue
                assertEquals(
                    "$id.$k is not in its overlay, so it must equal params.json",
                    v, floatField(mat, k), 0f,
                )
            }
        }
    }

    @Test
    fun `overlay hashes are fresh against the material json`() {
        for (id in FluidTestRepo.materialIds()) {
            val mat = FluidMaterials.byId(id)!!
            val sha1 = MessageDigest.getInstance("SHA-1")
                .digest(FluidTestRepo.materialParamsJson(id))
                .joinToString("") { "%02x".format(it) }
                .substring(0, 8)
            assertEquals(
                "FluidMaterials.kt is stale for '$id' — re-run gen_params.py",
                sha1, mat.overlayHash,
            )
        }
    }

    @Test
    fun `palette overrides replace the canonical list wholesale`() {
        // Lists replace, they do not merge — a material that names palettes
        // gets exactly its own, and one that does not keeps Aurora's.
        for (id in FluidTestRepo.materialIds()) {
            val mat = FluidMaterials.byId(id)!!
            val over = JSONObject(String(FluidTestRepo.materialParamsJson(id), Charsets.UTF_8))
            val pals = over.optJSONArray("palettes")
            if (pals == null) {
                assertEquals("$id keeps Aurora's palettes", FluidParams.palettes, mat.palettes)
                continue
            }
            assertEquals("$id palette count", pals.length(), mat.palettes.size)
            for (i in 0 until pals.length()) {
                val want = pals.getJSONObject(i)
                assertEquals("$id palette $i name", want.getString("name"), mat.palettes[i].name)
                assertEquals("$id palette $i h0", want.getDouble("h0").toFloat(), mat.palettes[i].h0, 1e-6f)
                assertEquals("$id palette $i h1", want.getDouble("h1").toFloat(), mat.palettes[i].h1, 1e-6f)
                assertEquals("$id palette $i sat", want.getDouble("sat").toFloat(), mat.palettes[i].sat, 1e-6f)
            }
        }
    }

    @Test
    fun `marble palettes keep hues outside 0-1 for the hue wrap`() {
        // The C++ hsv2rgb wraps with h -= floor(h). Clamping instead of
        // wrapping turns Molten Ochre's oxblood vein yellow, so the emitter
        // must carry these through unmodified.
        val marble = FluidMaterials.byId("marble") ?: return
        assertTrue(
            "marble must keep at least one out-of-range hue endpoint",
            marble.palettes.any { it.h0 < 0f || it.h1 > 1f },
        )
        // And the shared hsv2rgb must actually wrap them.
        val wrapped = FluidConductor.hsv2rgb(-0.015f, 0.9f, 1f)
        val same = FluidConductor.hsv2rgb(0.985f, 0.9f, 1f)
        for (i in 0..2) assertEquals("hue must wrap, not clamp", same[i], wrapped[i], 1e-5f)
    }

    @Test
    fun `every material ships the display variant it names`() {
        val assets = FluidTestRepo.moduleDir.resolve("src/main/assets/shaders/fluid")
        for (mat in FluidMaterials.all) {
            val f = assets.resolve(mat.displayShader)
            assertTrue(
                "${mat.id} names ${mat.displayShader} but it is not in the assets " +
                    "— re-run sync_shaders.sh",
                f.isFile,
            )
            assertTrue("${mat.displayShader} is empty", f.length() > 0)
        }
        // Aurora alone uses the canonical pass; every overlay brings its own.
        assertEquals("display.frag", FluidMaterials.aurora.displayShader)
        for (id in FluidTestRepo.materialIds()) {
            assertEquals("display_$id.frag", FluidMaterials.byId(id)!!.displayShader)
        }
    }

    @Test
    fun `catalog carries one fluid row per material with its shipped label`() {
        val names = ShaderPresetManager().getAllPresetNames()
        for (mat in FluidMaterials.all) {
            assertTrue("catalog is missing a row for ${mat.id} (${mat.label})", mat.label in names)
        }
        assertTrue("Aurora Drift row", "Aurora Drift" in names)
        assertTrue("Ink Drift row", "Ink Drift" in names)
        assertTrue("Smoke row", "Smoke" in names)
        assertTrue("Paint Marble row", "Paint Marble" in names)
    }

    @Test
    fun `hiding one material leaves the other fluid rows selectable`() {
        val mgr = ShaderPresetManager()
        val before = mgr.getAllPresetNames()
        assertTrue("Ink Drift" in before)
        mgr.removeMaterial("ink")
        val after = mgr.getAllPresetNames()
        assertFalse("the failed material's row is gone", "Ink Drift" in after)
        assertTrue("Aurora Drift survives", "Aurora Drift" in after)
        assertTrue("Smoke survives", "Smoke" in after)
        assertTrue("Paint Marble survives", "Paint Marble" in after)
        assertEquals("exactly one row removed", before.size - 1, after.size)
    }

    // ---- the overlay must actually reach the conductor --------------------

    private fun conductor(mat: FluidMaterial) = FluidConductor(
        seed = 1, nWalkers = 3, pulseArms = mat.pulse_arms, lowTier = false,
        aspect = 16f / 9f, fps = 30, mat = mat,
    )

    private fun loudFrame(beat: Boolean) = FluidConductor.Features(
        nE = 0.8f, nB = 0.7f, nM = 0.6f, nT = 0.5f, nS = 0.6f, nP = 0.4f,
        cent = 0.4f, nFlux = 0.5f, beatEdge = beat,
    )

    /** Step a conductor once and hand back its drives + splats. */
    private fun step(
        mat: FluidMaterial,
        beat: Boolean = false,
    ): Pair<FluidConductor.FrameDrives, List<FluidConductor.SplatCmd>> {
        val c = conductor(mat)
        val out = ArrayList<FluidConductor.SplatCmd>()
        val drives = FluidConductor.FrameDrives()
        c.frame(loudFrame(beat), 1f / 30f, 1.0, out, drives)
        return drives to out
    }

    @Test
    fun `buoyancy drive is smoke-only`() {
        val (aurora, _) = step(FluidMaterials.aurora)
        assertEquals("Aurora must never lift the field", 0f, aurora.buoy, 0f)
        val smoke = FluidMaterials.byId("smoke")
        if (smoke != null) {
            val (d, _) = step(smoke)
            assertTrue("smoke must drive buoyancy on a loud frame (got ${d.buoy})", d.buoy > 0f)
        }
        for (id in FluidTestRepo.materialIds()) {
            val mat = FluidMaterials.byId(id)!!
            if (mat.usesBuoyancy) continue
            assertEquals("$id declares no buoyancy so its drive must be 0", 0f, step(mat).first.buoy, 0f)
        }
    }

    @Test
    fun `marble turns the beat into an edge pour`() {
        val marble = FluidMaterials.byId("marble") ?: return
        assertTrue("marble enables the edge pour", marble.pulse_edge > 0.5f)
        val (_, splats) = step(marble, beat = true)
        val pour = splats.filter { it.y == 0.96f }
        assertEquals(
            "every pulse arm should pour from the top edge",
            marble.pulse_arms, pour.size,
        )
        assertTrue("the pour aims into the frame", pour.all { it.dy < 0f })
        // Aurora's beat stays a radial splash at the lead walker.
        val (_, auroraSplats) = step(FluidMaterials.aurora, beat = true)
        assertTrue(
            "Aurora must not pour from the edge",
            auroraSplats.none { it.y == 0.96f },
        )
    }

    @Test
    fun `ink quantizes the palette into a few registers`() {
        val ink = FluidMaterials.byId("ink") ?: return
        assertTrue("ink quantizes hue", ink.hue_quantize >= 2f)
        // Sweep the hue input across the window; a quantized palette can only
        // produce hue_quantize distinct colors, an unquantized one many more.
        fun registers(mat: FluidMaterial): Int {
            val c = conductor(mat)
            val seen = HashSet<String>()
            val out = ArrayList<FluidConductor.SplatCmd>()
            val drives = FluidConductor.FrameDrives()
            for (i in 0..40) {
                val f = loudFrame(false).copy(cent = i / 40f)
                c.frame(f, 1f / 30f, 1.0 + i, out, drives)
                for (s in out) seen.add("%.3f,%.3f,%.3f".format(s.r, s.g, s.b))
            }
            return seen.size
        }
        val inkRegisters = registers(ink)
        val auroraRegisters = registers(FluidMaterials.aurora)
        assertTrue(
            "ink ($inkRegisters) must show far fewer color registers than " +
                "Aurora ($auroraRegisters)",
            inkRegisters < auroraRegisters,
        )
    }

    @Test
    fun `hiding the engine removes every fluid row`() {
        val mgr = ShaderPresetManager()
        mgr.removeEngine(ShaderPreset.ENGINE_FLUID)
        val after = mgr.getAllPresetNames()
        for (mat in FluidMaterials.all) {
            assertFalse("${mat.label} must be gone", mat.label in after)
        }
        assertTrue("scene rows survive", after.isNotEmpty())
    }
}
