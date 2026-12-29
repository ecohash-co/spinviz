package com.sendspin.visualizer

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * Guards the ACTUAL bundled dead-preset list shipped in
 * projectm-renderer/src/main/assets/ — not just the parser.
 *
 * The historical pitfall this pins down: the on-device capture pipeline
 * records prettified DISPLAY names ('_' -> ' ', ' - ' -> ' — ' em dash) while
 * PresetExtractor and RuntimeDeadPresets match RAW filename ids. A bundled
 * list written in display-id space would silently exclude nothing. Every
 * entry must therefore resolve to a real bundled .milk file.
 *
 * Regenerate the list with tools/vibe-classifier/gen-dead-presets.py (and
 * bump PresetExtractor.VERSION) — see the header of dead_presets.txt.
 */
class BundledDeadPresetsTest {

    private val rendererAssets: File by lazy {
        // Gradle unit tests run with the module dir as working dir; walk up
        // until we find the projectm-renderer assets tree so the test is
        // stable regardless of which directory the runner starts in.
        var dir: File? = File(System.getProperty("user.dir")).absoluteFile
        while (dir != null) {
            val candidate = File(dir, "projectm-renderer/src/main/assets")
            if (candidate.isDirectory) return@lazy candidate
            dir = dir.parentFile
        }
        error("projectm-renderer/src/main/assets not found above ${System.getProperty("user.dir")}")
    }

    private fun parsedBundledList(): Set<String> =
        PresetExcludeList.parse(File(rendererAssets, "dead_presets.txt").readText())

    @Test
    fun `bundled list is non-empty`() {
        val ids = parsedBundledList()
        assertTrue("dead_presets.txt should carry the Shield-confirmed entries", ids.isNotEmpty())
    }

    @Test
    fun `entries are raw filename ids, not prettified display names`() {
        for (id in parsedBundledList()) {
            assertFalse("display-name em dash leaked into '$id'", id.contains('—'))
            assertEquals("id '$id' would never match after normalize()'s trim", id, id.trim())
        }
    }

    @Test
    fun `every entry resolves to a bundled milk file`() {
        val presetsRoot = File(rendererAssets, "presets")
        for (id in parsedBundledList()) {
            val slash = id.indexOf('/')
            assertTrue("id '$id' must be category/stem", slash > 0)
            val milk = File(presetsRoot, "${id.substring(0, slash)}/${id.substring(slash + 1)}.milk")
            assertTrue("no bundled preset for exclude entry '$id'", milk.isFile)
        }
    }

    @Test
    fun `ambient pack is never excluded — b214569 fixed it after the captures`() {
        assertTrue(parsedBundledList().none { it.startsWith("ambient/") })
    }
}
