package com.sendspin.projectm

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Test
import java.io.File

class MoodPresetManagerTest {

    private fun manager() = MoodPresetManager(File("/tmp/presets-nonexistent"))

    @Test
    fun `first-run default vibe is signature`() {
        assertEquals(MoodPresetManager.Mood.SIGNATURE, manager().currentMood)
    }

    @Test
    fun `signature dir matches the bundled asset category`() {
        assertEquals("signature", MoodPresetManager.Mood.SIGNATURE.dirName)
    }

    @Test
    fun `favorites stays first for the browser but is never cycled into`() {
        assertEquals(MoodPresetManager.Mood.FAVORITES, MoodPresetManager.Mood.entries[0])
        val m = manager()
        repeat(MoodPresetManager.Mood.entries.size + 2) {
            assertNotEquals(MoodPresetManager.Mood.FAVORITES, m.nextMood())
        }
        repeat(MoodPresetManager.Mood.entries.size + 2) {
            assertNotEquals(MoodPresetManager.Mood.FAVORITES, m.previousMood())
        }
    }
}
