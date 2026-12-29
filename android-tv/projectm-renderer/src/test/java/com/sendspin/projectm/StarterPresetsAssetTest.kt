package com.sendspin.projectm

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * Guards the ACTUAL bundled starter_presets.txt (gen-5 curation v2) against
 * the bundled preset library — every entry must resolve to a real .milk file
 * the way PresetExtractor matches at extraction time (trimmed stems: a few
 * library filenames end in a space before ".milk", while parseStarterList
 * trims entries).
 *
 * Also pins the new signature/ category: 27 rotation entries (7 SpinViz
 * gen-5 heroes + 20 best-of-pack copies from their home vibes) — see
 * scripts/gen5-curation/signature_vibe.txt.
 */
class StarterPresetsAssetTest {

    private val rendererAssets: File by lazy {
        var dir: File? = File(System.getProperty("user.dir") ?: ".").absoluteFile
        while (dir != null) {
            val direct = File(dir, "src/main/assets")
            if (File(direct, "starter_presets.txt").isFile) return@lazy direct
            val sibling = File(dir, "projectm-renderer/src/main/assets")
            if (File(sibling, "starter_presets.txt").isFile) return@lazy sibling
            dir = dir.parentFile
        }
        error("projectm-renderer assets not found above ${System.getProperty("user.dir")}")
    }

    private fun starterList(): Set<String> =
        PresetPackPolicy.parseStarterList(File(rendererAssets, "starter_presets.txt").readText())

    /** All bundled ids in extractor match-space: "category/stem" with stem trimmed. */
    private fun bundledIds(): Set<String> {
        val presetsRoot = File(rendererAssets, "presets")
        val out = HashSet<String>()
        presetsRoot.listFiles()?.forEach { categoryDir ->
            if (!categoryDir.isDirectory) return@forEach
            categoryDir.listFiles()?.forEach { f ->
                if (f.extension == "milk") {
                    out.add("${categoryDir.name}/${f.nameWithoutExtension.trim()}")
                }
            }
        }
        return out
    }

    @Test
    fun `starter v2 carries the full curated pack`() {
        assertEquals(210, starterList().size)
    }

    @Test
    fun `every starter entry resolves to a bundled milk file`() {
        val bundled = bundledIds()
        val unresolved = starterList().filterNot { bundled.contains(it) }
        assertTrue("unresolved starter entries: $unresolved", unresolved.isEmpty())
    }

    @Test
    fun `signature rotation ships 27 entries with all 7 heroes`() {
        val signature = starterList().filter { it.startsWith("signature/") }
        assertEquals(27, signature.size)
        val heroes = listOf(
            "Ion Tunnel", "Ghost Fluid", "Ninefold Bloom", "Ember Swarm",
            "Silk Ribbon", "Peak Crest", "Bloom Reactor",
        )
        for (hero in heroes) {
            assertTrue(
                "hero '$hero' missing from signature rotation",
                signature.contains("signature/SpinViz - $hero"),
            )
        }
    }

    @Test
    fun `signature asset folder matches the starter list exactly`() {
        val dir = File(rendererAssets, "presets/signature")
        assertTrue("presets/signature missing", dir.isDirectory)
        val files = dir.listFiles { f -> f.extension == "milk" }!!
            .map { "signature/${it.nameWithoutExtension.trim()}" }
            .toSet()
        val listed = starterList().filter { it.startsWith("signature/") }.toSet()
        assertEquals(listed, files)
    }

    @Test
    fun `version 19 ships the gen-5 starter pack with the name-policy cleanup`() {
        // Ship-checklist pin (sessions/2026-08-23-ambient-gen4.md): the v2
        // starter pack + signature category require a one-time re-extraction.
        assertEquals(19, PresetExtractor.VERSION)
    }
}
