### Critique of Original "Glacier" Preset

*   **Fatal Static Warp:** The original preset defines `warp=0.006000` in config but the shader code (inferred from failure mode #1) likely lacks a functional feedback loop or the config is disconnected. Without a warp shader that displaces UVs and multiplies by decay, the image is a static snapshot repainted each frame, eliminating all "living" qualities.
*   **Zero State Persistence:** `per_frame` blocks merely oscillate config variables (`rot`, `zoom`) but do not maintain state across frames via `q` variables. There is no memory of previous audio events, resulting in jerky, non-smoothed motion.
*   **Crude Reactivity:** Audio reacts via direct addition to wave colors and rotations. This causes sudden flashes and jittery movement, violating the "ambient/dinner" requirement for slow, heavy evolution.
*   **Missing Shader Logic:** The provided text block ends abruptly. A functional preset requires `warp_1` and `comp_1` code. The original template likely used a dummy pass.
*   **No Dithering:** Large smooth gradients on Apple TV/Android TV panels will show banding. A noise dither pass is essential for high-quality output.
*   **Phase Wrapping:** Using raw `time` in texture coordinates for long-running sessions causes floating-point precision errors (UV drift). Phases must be wrapped or driven by accumulated state.

### Improvements Applied

1.  **Robust Feedback Loop:** Implemented a `warp_1` shader that displaces UVs using layered noise and slow sine drift, then scales/rotates slightly to create "tumbling ice" motion, finally attenuating by `fDecay` (handled by engine, but shader ensures sampling is correct).
2.  **Smoothed EEL State:** Added 4 `per_frame` equations to generate smoothed bass (`q1`), smoothed treble (`q2`), a slow "glacial" drift phase (`q3`), and a volume envelope (`q4`). These `q` variables drive the visual intensity, removing jitter.
3.  **Thematic Shader:** The `comp_1` shader uses "glacier" aesthetics: cool blues/cyans, subtle internal refraction (displacement based on noise), and a soft vignette. It reads from the feedback buffer (`sampler_main`) to build trails.
4.  **Dithering:** Added a noise fetch and dithering step at the end of the comp shader to eliminate TV banding.
5.  **Performance:** Kept texture fetches low (1 in warp, ~3-4 in comp) to ensure 60fps on Apple TV A15/Mali.

### Improved Preset
