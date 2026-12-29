package com.sendspin.visualizer

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Test

class ShaderPresetManagerTest {

    @Test fun `catalog is the four fluids plus cafe and holly, then the holiday natives`() {
        val mgr = ShaderPresetManager()
        assertEquals(
            listOf(
                "Aurora Drift",
                "Ink Drift",
                "Smoke",
                "Paint Marble",
                "Café con Leche",
                "Holly Berry",
                "Candle Choir",
                "Sea of Champagne",
            ),
            mgr.getAllPresetNames(),
        )
        assertEquals(8, mgr.count)
        // 2026-11-27: removed for black screens on real TVs.
        assertFalse(mgr.getAllPresetNames().contains("Snow Globe"))
        assertFalse(mgr.getAllPresetNames().contains("Snow Globe (classic)"))
        assertFalse(mgr.getAllPresetNames().contains("Midnight Sleigh"))
        assertFalse(mgr.getAllPresetNames().contains("Suminagashi Flow"))
        assertFalse(mgr.getAllPresetNames().contains("Incense"))
        assertFalse(mgr.getAllPresetNames().contains("Molten Spectrum"))
    }

    @Test fun `fluid rows carry the engine discriminator, a material, and no shader file`() {
        val expected = mapOf(
            "Aurora Drift" to "aurora",
            "Ink Drift" to "ink",
            "Smoke" to "smoke",
            "Paint Marble" to "marble",
            "Café con Leche" to "cafe",
            "Holly Berry" to "holly",
        )
        val mgr = ShaderPresetManager()
        for ((name, material) in expected) {
            val row = mgr.jumpToPreset(mgr.getAllPresetNames().indexOf(name))
            assertEquals(name, row.name)
            assertEquals(ShaderPreset.ENGINE_FLUID, row.engine)
            assertEquals(material, row.material)
            assertEquals("", row.filename)
            // Fluid rows are ambient except Holly Berry, which is a holiday row.
            val wantCategory = if (material == "holly") "holiday" else "ambient"
            assertEquals(wantCategory, row.category)
        }
        // Every other row is a plain scene with no material.
        val mgr2 = ShaderPresetManager()
        val rows = (0 until mgr2.count).map { mgr2.jumpToPreset(it) }
        assertEquals(expected.size, rows.count { it.engine == ShaderPreset.ENGINE_FLUID })
        assertEquals(
            "scene rows must not name a material",
            0,
            rows.count { it.engine == ShaderPreset.ENGINE_SCENE && it.material.isNotEmpty() },
        )
    }

    @Test fun `removeEngine self-hides the fluid row and keeps a valid selection`() {
        val mgr = ShaderPresetManager()
        mgr.jumpToPreset(mgr.getAllPresetNames().indexOf("Aurora Drift"))
        assertEquals(ShaderPreset.ENGINE_FLUID, mgr.current.engine)
        mgr.removeEngine(ShaderPreset.ENGINE_FLUID)
        // The scene rows survive the fluid engine going away: the holiday
        // natives (Candle Choir + Sea of Champagne) are all that is left
        // after the 2026-11-27 holiday cut.
        assertEquals(2, mgr.count)
        assertEquals(ShaderPreset.ENGINE_SCENE, mgr.current.engine)
        assertEquals("Candle Choir", mgr.current.name)
    }

    @Test fun `bloom and feedback match the v2 spec table`() {
        val mgr = ShaderPresetManager()
        val expected = listOf(
            Triple("suminagashi_flow.glsl", 0.35f, 0.10f),
            Triple("candle_choir.glsl", 0.80f, 0.12f),
            Triple("sea_of_champagne.glsl", 0.70f, 0.12f),
        )
        expected.forEach { (file, bloom, feedback) ->
            val preset = mgr.findByFilename(file)!!
            assertEquals(file, bloom, preset.bloomAmount, 0.0001f)
            assertEquals(file, feedback, preset.feedbackAmount, 0.0001f)
            val (fbBloom, fbFeedback) = ShaderPresetManager.amountsFor(file)
            assertEquals(file, bloom, fbBloom, 0.0001f)
            assertEquals(file, feedback, fbFeedback, 0.0001f)
        }
    }

    @Test fun `unknown filename uses catalog defaults`() {
        val (bloom, feedback) = ShaderPresetManager.amountsFor("nope.glsl")
        assertEquals(0.5f, bloom, 0.0001f)
        assertEquals(0.1f, feedback, 0.0001f)
    }
}
