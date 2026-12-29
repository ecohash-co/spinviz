// tvOS integration (mechanical):
// 1. Copy rosensweig.glsl (byte-identical canonical file) to:
//      apple-tv/SpinVizTV/Shaders/rosensweig.glsl
//    (add to the Shaders bundle in project.yml / Xcode target resources)
// 2. Add this row to the scene list in
//      apple-tv/SpinVizTV/Sources/CinematicCatalog.swift
//    (keep list order matched with Android ShaderPresetManager.kt):

        CinematicScene(id: "ambient/Rosensweig Spikes", displayName: "Rosensweig Spikes", filename: "rosensweig.glsl", bloomAmount: 0.75, feedbackAmount: 0.10),

// Catalog knobs are the dossier wave-1 values: bloomAmount 0.75 (rim +
// tip highlights sit above the 0.55 bright-pass threshold -> halos on
// every spike tip), feedbackAmount 0.10.
