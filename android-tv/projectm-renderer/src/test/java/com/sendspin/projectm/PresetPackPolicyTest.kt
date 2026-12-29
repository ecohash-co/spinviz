package com.sendspin.projectm

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class PresetPackPolicyTest {

    @Test
    fun `new installs default to starter`() {
        val pack = PresetPackPolicy.resolve(
            preferred = PresetPack.STARTER,
            freeBytes = 2L * 1024 * 1024 * 1024,
        )
        assertEquals(PresetPack.STARTER, pack)
    }

    @Test
    fun `full requires free space when re-extracting`() {
        assertEquals(
            PresetPack.STARTER,
            PresetPackPolicy.resolve(
                preferred = PresetPack.FULL,
                freeBytes = 50L * 1024 * 1024,
                reExtracting = true,
            ),
        )
        assertEquals(
            PresetPack.FULL,
            PresetPackPolicy.resolve(
                preferred = PresetPack.FULL,
                freeBytes = 250L * 1024 * 1024,
                reExtracting = true,
            ),
        )
    }

    @Test
    fun `existing full library is kept without free-space gate`() {
        assertEquals(
            PresetPack.FULL,
            PresetPackPolicy.resolve(
                preferred = PresetPack.FULL,
                freeBytes = 10L * 1024 * 1024,
                alreadyHasFull = true,
                reExtracting = false,
            ),
        )
    }

    @Test
    fun `low free space forces starter over full preference`() {
        assertEquals(
            PresetPack.STARTER,
            PresetPackPolicy.resolve(
                preferred = PresetPack.FULL,
                freeBytes = 30L * 1024 * 1024,
                alreadyHasFull = false,
                reExtracting = true,
            ),
        )
    }

    @Test
    fun `parseStarterList ignores comments and blank lines`() {
        val text = """
            # comment
            ambient/SpinViz - Desert Sunset
            dancer/foo.milk

            particles/bar
        """.trimIndent()
        val set = PresetPackPolicy.parseStarterList(text)
        assertEquals(
            setOf(
                "ambient/SpinViz - Desert Sunset",
                "dancer/foo",
                "particles/bar",
            ),
            set,
        )
    }

    @Test
    fun `parseStarterList trims trailing whitespace so trailing-space filenames can match`() {
        // A few bundled filenames end in a space before ".milk" (e.g.
        // "dancer/Hexcollie - one more Lotus plumage .milk"). The extractor
        // trims stems before matching, so parsed entries must be trimmed too.
        val set = PresetPackPolicy.parseStarterList("dancer/Hexcollie - one more Lotus plumage \n")
        assertEquals(setOf("dancer/Hexcollie - one more Lotus plumage"), set)
    }

    @Test
    fun `full library count threshold`() {
        assertFalse(PresetPackPolicy.isFullLibraryCount(200))
        assertTrue(PresetPackPolicy.isFullLibraryCount(500))
        assertTrue(PresetPackPolicy.isFullLibraryCount(9826))
    }

    @Test
    fun `fromKey defaults to starter`() {
        assertEquals(PresetPack.STARTER, PresetPack.fromKey(null))
        assertEquals(PresetPack.STARTER, PresetPack.fromKey(""))
        assertEquals(PresetPack.FULL, PresetPack.fromKey("FULL"))
        assertEquals(PresetPack.STARTER, PresetPack.fromKey("starter"))
    }
}
