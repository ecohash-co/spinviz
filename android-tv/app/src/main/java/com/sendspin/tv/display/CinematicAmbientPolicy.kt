package com.sendspin.tv.display

/**
 * Which engine fills the main screen: GLSL cinematic vs projectM vs rustFrame.
 *
 * Derived only — never persist [DisplayMode.AMBIENT] just because the vibe is
 * Ambient. Art & Photos always wins.
 *
 * Spec: docs/cinematic-ambient-engine.md
 */
object CinematicAmbientPolicy {

    /** [com.sendspin.projectm.MoodPresetManager.Mood.AMBIENT.dirName]. */
    const val AMBIENT_DIR = "ambient"

    fun showingCinematic(
        displayMode: DisplayMode,
        moodDirName: String,
        cinematicAmbient: Boolean,
    ): Boolean = when (displayMode) {
        DisplayMode.PHOTOS -> false
        DisplayMode.AMBIENT -> true
        DisplayMode.VISUALIZER -> cinematicAmbient && moodDirName == AMBIENT_DIR
    }
}
