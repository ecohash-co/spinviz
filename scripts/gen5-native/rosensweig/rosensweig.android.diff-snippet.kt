// Android integration (mechanical):
// 1. Copy rosensweig.glsl (byte-identical canonical file) to:
//      android-tv/visualizer-core/src/main/assets/shaders/rosensweig.glsl
// 2. Add this row to the ambient preset list in
//      android-tv/visualizer-core/src/main/java/com/sendspin/visualizer/ShaderPresetManager.kt
//    (keep list order matched with tvOS CinematicCatalog.swift):

                ShaderPreset("Rosensweig Spikes", "rosensweig.glsl", "ambient"),

// Note: the Android v1 engine has no per-scene bloom/feedback knobs; the
// scene is authored to look correct bare (judged bare by the gpu-rig gate).
// No degrade branch: cheapest scene in the gen-5 dossier, runs full on
// LOW tier (Sony BRAVIA Mali-G52 armv7 @ 1280x720).
