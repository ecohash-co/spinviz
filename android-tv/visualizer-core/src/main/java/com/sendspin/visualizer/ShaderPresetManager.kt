package com.sendspin.visualizer

/**
 * Manages shader presets loaded from assets/shaders/.
 * Provides next/previous cycling for D-pad navigation.
 */
class ShaderPresetManager {

    private val presets = mutableListOf<ShaderPreset>()
    private var currentIndex = 0

    init {
        // Curated v2 ambient set — generated via homelab dense/fast pipeline,
        // mechanically verified (compile + render + audio-reactivity).
        presets.addAll(
            listOf(
                // Shipped Ambient: the fluid family only. GLSL natives stay
                // unpublished as a last-resort fallback if the fluid engine dies.
                ShaderPreset(
                    "Aurora Drift", "", "ambient", 0.0f, 0.0f,
                    engine = ShaderPreset.ENGINE_FLUID, material = "aurora",
                ),
                ShaderPreset(
                    "Ink Drift", "", "ambient", 0.0f, 0.0f,
                    engine = ShaderPreset.ENGINE_FLUID, material = "ink",
                ),
                ShaderPreset(
                    "Smoke", "", "ambient", 0.0f, 0.0f,
                    engine = ShaderPreset.ENGINE_FLUID, material = "smoke",
                ),
                ShaderPreset(
                    "Paint Marble", "", "ambient", 0.0f, 0.0f,
                    engine = ShaderPreset.ENGINE_FLUID, material = "marble",
                ),
                ShaderPreset(
                    "Café con Leche", "", "ambient", 0.0f, 0.0f,
                    engine = ShaderPreset.ENGINE_FLUID, material = "cafe",
                ),
                ShaderPreset(
                    "Holly Berry", "", "holiday", 0.0f, 0.0f,
                    engine = ShaderPreset.ENGINE_FLUID, material = "holly",
                ),
                // --- Holiday (winter) natives ---------------------------------
                // Seasonal scenes; category `holiday` so a seasonal build can
                // filter to them and the winter set is one selector away.
                // Gate: 1800-frame scored runs, zero flags; v1 fallback verified.
                //
                // 2026-11-27: Snow Globe (particle engine) and Midnight Sleigh
                // are NOT shipped. Both rendered black on real TVs and the
                // failure was never resolved; a black screen is worse than a
                // missing row. They are removed from the catalog rather than
                // left unpublished so nothing can select them. The classic GLSL
                // snow globe went with them — it existed only as the particle
                // engine's GPU-capability fallback, and there is no longer an
                // engine to fall back from.
                ShaderPreset("Candle Choir", "candle_choir.glsl", "holiday", 0.80f, 0.12f),
                ShaderPreset("Sea of Champagne", "sea_of_champagne.glsl", "holiday", 0.70f, 0.12f),
                // Unpublished GLSL — engine fallbacks only.
                ShaderPreset("Suminagashi Flow", "suminagashi_flow.glsl", "ambient", 0.35f, 0.10f, published = false),
            )
        )
    }

    private var categoryFilter: String? = null
    private var filteredPresets: List<ShaderPreset> = presets.filter { it.published }.ifEmpty { presets.toList() }

    private fun visible(): List<ShaderPreset> {
        val pub = presets.filter { it.published }
        val base = pub.ifEmpty { presets.toList() }
        return if (categoryFilter != null) base.filter { it.category == categoryFilter } else base
    }

    val current: ShaderPreset
        get() = if (currentIndex in filteredPresets.indices) filteredPresets[currentIndex]
                else filteredPresets.firstOrNull() ?: presets[0]

    val count: Int
        get() = filteredPresets.size

    fun next(): ShaderPreset {
        if (filteredPresets.isEmpty()) return presets[0]
        currentIndex = (currentIndex + 1) % filteredPresets.size
        return current
    }

    fun previous(): ShaderPreset {
        if (filteredPresets.isEmpty()) return presets[0]
        currentIndex = (currentIndex - 1 + filteredPresets.size) % filteredPresets.size
        return current
    }

    fun currentIndex(): Int = currentIndex

    fun setCategory(category: String?) {
        categoryFilter = category
        filteredPresets = visible()
        currentIndex = 0
    }

    fun getPresetNames(): List<String> = filteredPresets.map { it.name }

    /** Stable catalog entry ids parallel to [getPresetNames]. */
    fun getPresetIds(): List<String> = filteredPresets.map { presetId(it) }

    fun allPresetIds(): List<String> = visible().map { presetId(it) }

    fun currentId(): String = presetId(current)

    private fun presetId(preset: ShaderPreset): String =
        if (preset.engine == ShaderPreset.ENGINE_FLUID) "fluid:${preset.material}" else "scene:${preset.name}"

    fun getAllPresetNames(): List<String> =
        presets.filter { it.published }.ifEmpty { presets }.map { it.name }

    fun jumpToPreset(index: Int): ShaderPreset {
        if (index in filteredPresets.indices) {
            currentIndex = index
        }
        return current
    }

    fun findByFilename(filename: String): ShaderPreset? {
        val name = filename.substringAfterLast('/')
        return presets.firstOrNull { it.filename == name || it.filename == filename }
    }

    /**
     * Self-hide rows of an engine whose runtime capability probe failed
     * (e.g. `fluid` with no renderable format rung). Keeps the current
     * selection pointing at the same preset when it survives, else clamps.
     */
    fun removeEngine(engine: String) {
        val current = current
        presets.removeAll { it.engine == engine }
        reindexAfterRemoval(current)
    }

    /**
     * Drop a single fluid material's row — its display variant failed to build
     * on this GPU while the engine itself is fine, so the other materials stay
     * selectable. Never removes the last row of an engine's worth of catalog:
     * that case is [removeEngine].
     */
    fun removeMaterial(material: String) {
        val current = current
        presets.removeAll { it.engine == ShaderPreset.ENGINE_FLUID && it.material == material }
        reindexAfterRemoval(current)
    }

    /**
     * Recompute the filtered view and keep the selection on [previous] if it
     * survived; otherwise clamp into range so the catalog can never point at a
     * removed row (the dangling-default black screen).
     */
    private fun reindexAfterRemoval(previous: ShaderPreset) {
        filteredPresets = visible()
        currentIndex = filteredPresets.indexOf(previous).coerceAtLeast(0)
    }

    val categories: List<String>
        get() = presets.map { it.category }.distinct()

    companion object {
        /** Spec-table fallback when no catalog instance is wired. */
        fun amountsFor(filename: String): Pair<Float, Float> {
            val name = filename.substringAfterLast('/')
            return when (name) {
                "moonlit_cloudsea.glsl" -> 0.40f to 0.08f
                "aurora_sea.glsl" -> 0.70f to 0.14f
                "nebula_drift.glsl" -> 0.65f to 0.16f
                "ember_sky.glsl" -> 0.55f to 0.10f
                "ink_water.glsl" -> 0.22f to 0.12f
                "abyss_glow.glsl" -> 0.80f to 0.15f
                "molten_spectrum.glsl" -> 0.65f to 0.30f
                "rosensweig.glsl" -> 0.75f to 0.10f
                "resonant_plate.glsl" -> 0.45f to 0.06f
                "suminagashi_flow.glsl" -> 0.35f to 0.10f
                "incense.glsl" -> 0.45f to 0.10f
                "candle_choir.glsl" -> 0.80f to 0.12f
                "sea_of_champagne.glsl" -> 0.70f to 0.12f
                else -> 0.5f to 0.1f
            }
        }
    }
}
