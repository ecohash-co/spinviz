// Molten Spectrum — Android registration (mechanical integration)
//
// 1. Copy molten_spectrum.glsl (byte-identical canonical file) to:
//      android-tv/visualizer-core/src/main/assets/shaders/molten_spectrum.glsl
//    (and mirror into android-tv/shader-candidates/ so validate.sh covers it)
//
// 2. Add this row to the presets list in
//    android-tv/visualizer-core/src/main/java/com/sendspin/visualizer/ShaderPresetManager.kt
//    (keep order identical to tvOS CinematicCatalog per Appendix A):

ShaderPreset("Molten Spectrum", "molten_spectrum.glsl", "ambient"),

// Catalog knobs (dossier): bloomAmount = 0.65, feedbackAmount = 0.30.
// The current Android ShaderPreset data class carries no bloom/feedback
// fields (the v2 post graph lands with the engine work); when those fields
// exist, use the values above. The scene is explicitly designed to look
// right bare (v1 fallback verified with --v1 in the gate harness).
