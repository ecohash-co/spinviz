// Molten Spectrum — tvOS registration (mechanical integration)
//
// 1. Copy molten_spectrum.glsl (byte-identical canonical file) to:
//      apple-tv/SpinVizTV/Shaders/molten_spectrum.glsl
//    (folder-reference bundle — no project.yml change needed beyond the
//    folder already being of type: folder)
//
// 2. Add this row to CinematicCatalog.scenes in
//    apple-tv/SpinVizTV/Sources/CinematicCatalog.swift
//    (same position as the Android ShaderPresetManager row):

CinematicScene(id: "ambient/Molten Spectrum", displayName: "Molten Spectrum", filename: "molten_spectrum.glsl", bloomAmount: 0.65, feedbackAmount: 0.30),

// bloom 0.65 / feedback 0.30 per the gen-5 dossier catalog-knobs table.
// feedback 0.30 is deliberate: the compositor's prev-frame mix is the
// temporal smoother for raw FFT flicker (~3-frame persistence, under the
// 0.4 cap). The scene is verified acceptable with feedback/bloom off
// (silent v1 fallback), so no guard is needed.
