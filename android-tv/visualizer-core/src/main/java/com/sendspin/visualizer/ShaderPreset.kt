package com.sendspin.visualizer

data class ShaderPreset(
    val name: String,
    val filename: String,
    val category: String = "chill",
    val bloomAmount: Float = 0.5f,
    val feedbackAmount: Float = 0.1f,
    /**
     * Rendering engine discriminator: [ENGINE_SCENE] rows are single-pass
     * GLSL files run by ShaderRenderer; [ENGINE_FLUID] is the gen-5 Aurora
     * Drift multipass fluid sim (its own ES3 surface, no shader file).
     */
    val engine: String = ENGINE_SCENE,
    /**
     * For [ENGINE_FLUID] rows: which fluid material to render (the id in
     * `scripts/gen5-fluid/materials/`, or "aurora" for the canonical engine).
     * Empty on scene rows. All fluid materials share one engine and one
     * surface — only the param overlay and the display pass differ.
     */
    val material: String = "",
    /** When false, the row is a fluid-engine fallback only — not in Ambient. */
    val published: Boolean = true,
) {
    companion object {
        const val ENGINE_SCENE = "scene"
        const val ENGINE_FLUID = "fluid"
    }
}
