package com.sendspin.projectm

import java.io.File

class MoodPresetManager(private val presetsDir: File) {

    enum class Mood(val dirName: String, val displayName: String) {
        FAVORITES("favorites", "Favorites"),
        // Gen-5 curated rotation: 7 SpinViz heroes + best-of-pack. First in the
        // browsable list (after Favorites) and the first-run default vibe.
        SIGNATURE("signature", "Signature"),
        AMBIENT("ambient", "Ambient"),
        PARTICLES("particles", "Particles"),
        SPARKLE("sparkle", "Sparkle"),
        WAVEFORM("waveform", "Waveform"),
        DRAWING("drawing", "Drawing"),
        GEOMETRIC("geometric", "Geometric"),
        HYPNOTIC("hypnotic", "Hypnotic"),
        SUPERNOVA("supernova", "Supernova"),
        FRACTAL("fractal", "Fractal"),
        DANCER("dancer", "Dancer"),
        REACTION("reaction", "Reaction"),
        INK("ink", "Ink"),
    }

    private val moods = Mood.entries
    private var currentMoodIndex = moods.indexOf(Mood.SIGNATURE) // First-run default vibe

    val currentMood: Mood
        get() = moods[currentMoodIndex]

    val currentMoodPath: String
        get() = File(presetsDir, currentMood.dirName).absolutePath

    val allPresetsPath: String
        get() = presetsDir.absolutePath

    /**
     * Every category directory EXCEPT the favorites/ mirror. Shuffle:All loads
     * these individually — scanning [allPresetsPath] recursively also picked up
     * the favorites copies, so favorited presets appeared twice in the shuffle
     * pool and the browser list.
     */
    val allPresetDirPaths: List<String>
        get() = presetsDir.listFiles()
            ?.filter { it.isDirectory && it.name != Mood.FAVORITES.dirName }
            ?.sortedBy { it.name }
            ?.map { it.absolutePath }
            ?: emptyList()

    fun nextMood(): Mood {
        currentMoodIndex = (currentMoodIndex + 1) % moods.size
        if (currentMoodIndex == 0) currentMoodIndex = 1 // Skip FAVORITES
        return currentMood
    }

    fun previousMood(): Mood {
        currentMoodIndex = (currentMoodIndex - 1 + moods.size) % moods.size
        if (currentMoodIndex == 0) currentMoodIndex = moods.size - 1 // Skip FAVORITES
        return currentMood
    }

    fun setMood(mood: Mood) {
        currentMoodIndex = moods.indexOf(mood)
    }

    fun presetNamesForMood(mood: Mood): List<String> {
        return when (mood) {
            Mood.FAVORITES -> emptyList() // Favorites handled separately
            else -> {
                val dir = File(presetsDir, mood.dirName)
                if (!dir.isDirectory) return emptyList()
                dir.listFiles()
                    ?.filter { it.extension == "milk" }
                    ?.map { cleanPresetName(it.nameWithoutExtension) }
                    ?.sorted()
                    ?: emptyList()
            }
        }
    }

    fun allPresetNames(): List<String> {
        return moods.filter { it != Mood.FAVORITES }.flatMap { presetNamesForMood(it) }.sorted()
    }

    fun favoritePresetNames(favoritesManager: FavoritesManager): List<String> {
        return favoritesManager.getFavorites()
            .map { cleanPresetName(File(it).nameWithoutExtension) }
            .sorted()
    }

    private fun cleanPresetName(raw: String): String {
        return raw.replace("_", " ").replace(" - ", " — ").trim()
    }
}
