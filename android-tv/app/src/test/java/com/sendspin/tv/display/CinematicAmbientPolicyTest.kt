package com.sendspin.tv.display

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class CinematicAmbientPolicyTest {

    @Test
    fun `PHOTOS is always false regardless of mood or pref`() {
        for (mood in listOf("ambient", "dancer", "favorites", "all", "")) {
            assertFalse(
                CinematicAmbientPolicy.showingCinematic(DisplayMode.PHOTOS, mood, cinematicAmbient = true),
            )
            assertFalse(
                CinematicAmbientPolicy.showingCinematic(DisplayMode.PHOTOS, mood, cinematicAmbient = false),
            )
        }
    }

    @Test
    fun `DisplayMode AMBIENT is true regardless of mood or pref`() {
        for (mood in listOf("ambient", "dancer", "favorites", "all", "")) {
            assertTrue(
                CinematicAmbientPolicy.showingCinematic(DisplayMode.AMBIENT, mood, cinematicAmbient = true),
            )
            assertTrue(
                CinematicAmbientPolicy.showingCinematic(DisplayMode.AMBIENT, mood, cinematicAmbient = false),
            )
        }
    }

    @Test
    fun `VISUALIZER plus ambient plus pref is true`() {
        assertTrue(
            CinematicAmbientPolicy.showingCinematic(
                DisplayMode.VISUALIZER,
                "ambient",
                cinematicAmbient = true,
            ),
        )
    }

    @Test
    fun `VISUALIZER plus dancer plus pref is false`() {
        assertFalse(
            CinematicAmbientPolicy.showingCinematic(
                DisplayMode.VISUALIZER,
                "dancer",
                cinematicAmbient = true,
            ),
        )
    }

    @Test
    fun `VISUALIZER plus ambient plus pref off is false`() {
        assertFalse(
            CinematicAmbientPolicy.showingCinematic(
                DisplayMode.VISUALIZER,
                "ambient",
                cinematicAmbient = false,
            ),
        )
    }

    @Test
    fun `VISUALIZER plus favorites is not ambient unless dirName is ambient`() {
        assertFalse(
            CinematicAmbientPolicy.showingCinematic(
                DisplayMode.VISUALIZER,
                "favorites",
                cinematicAmbient = true,
            ),
        )
        assertFalse(
            CinematicAmbientPolicy.showingCinematic(
                DisplayMode.VISUALIZER,
                "Favorites",
                cinematicAmbient = true,
            ),
        )
        assertTrue(
            CinematicAmbientPolicy.showingCinematic(
                DisplayMode.VISUALIZER,
                "ambient",
                cinematicAmbient = true,
            ),
        )
    }
}
