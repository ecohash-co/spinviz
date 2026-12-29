package com.sendspin.tv.display

/**
 * What fills the main screen while Sendspin audio plays.
 *
 * projectM stays the default (2026-07-18 decision). Photo mode is opt-in via Settings.
 * Audio / Sendspin / now-playing overlays are mode-agnostic.
 */
enum class DisplayMode(val label: String) {
    /** Live MilkDrop/projectM visualizer (historical default). */
    VISUALIZER("Live Visualizer"),

    /** rustFrame-powered ambient slideshow (`GET /frame/next`). */
    PHOTOS("Art & Photos"),

    /** Curated GLSL shader scenes (visualizer-core) reacting gently to the music. */
    AMBIENT("Ambient");

    companion object {
        fun fromKey(key: String?): DisplayMode =
            entries.firstOrNull { it.name == key } ?: VISUALIZER
    }
}
