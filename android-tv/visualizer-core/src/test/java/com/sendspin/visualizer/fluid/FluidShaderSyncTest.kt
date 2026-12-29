package com.sendspin.visualizer.fluid

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Byte-equality gate (design §7.1): the platform shader copies in
 * assets/shaders/fluid/ must be identical to the canonical set in
 * scripts/gen5-fluid/shaders/. A mismatch means someone edited a platform
 * copy — re-run scripts/gen5-fluid/tools/sync_shaders.sh.
 */
class FluidShaderSyncTest {

    @Test
    fun `platform shader copies match canonical set byte for byte`() {
        val canonical = FluidTestRepo.shaderDir()
        val assets = FluidTestRepo.moduleDir.resolve("src/main/assets/shaders/fluid")
        assertTrue("canonical shader dir missing: $canonical", canonical.isDirectory)
        assertTrue("platform shader assets missing: $assets", assets.isDirectory)

        // Canonical passes plus every material's display variant — the assets
        // dir is flat, because a host loads a display pass by filename.
        val canonicalFiles = FluidTestRepo.canonicalShaderFiles()
        assertEquals(
            "shader file set drifted — re-run sync_shaders.sh",
            canonicalFiles.map { it.name },
            assets.listFiles()!!.map { it.name }.sorted(),
        )
        // The full pass graph must be present.
        val names = canonicalFiles.map { it.name }
        for (required in listOf(
            "fluid_quad.vert", "fluid_common.glsl", "splat.frag", "advect.frag",
            "divergence.frag", "curl.frag", "vorticity.frag", "pressure.frag",
            "gradient.frag", "bloom_prefilter.frag", "bloom_blur.frag", "display.frag",
        )) {
            assertTrue("missing canonical pass $required", required in names)
        }

        for (src in canonicalFiles) {
            val copy = assets.resolve(src.name)
            assertArrayEquals(
                "byte mismatch in ${src.name} — re-run sync_shaders.sh",
                src.readBytes(),
                copy.readBytes(),
            )
        }
    }
}
