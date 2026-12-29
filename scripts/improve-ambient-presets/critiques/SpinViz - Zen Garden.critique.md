### Critique of "SpinViz - Zen Garden"

1.  **Dead Warp Pass (Critical):** The provided preset relies entirely on config-driven distortion (`fWarpScale`, `zoom`, `rot`) with no frame-feedback loop. It creates a "floating geometric pattern" rather than a living, evolving fluid simulation. It feels static and lacks the "smear" essential to MilkDrop's aesthetic.
2.  **No Per-Pixel State (EEL Layer):** The `per_pixel` section attempts to modulate `zoom`/`rot` using `ang` and `rad`. These variables are **not** automatically defined in projectM shaders and will cause compilation errors or silent failures, leaving the pixel shader doing nothing but passing through the base image.
3.  **Crude Audio Reactivity:** Using raw `bass` and `mid` to jump parameters (`wave_r = ... + 0.1*bass`) creates harsh, strobing jumps. Ambient visualizers require smoothed envelopes (e.g., `q1 = q1*0.9 + new*0.1`) to translate beat energy into slow morphing of the scene.
4.  **Lack of Accumulation:** The `fDecay` is set, but since the warp pass isn't reading from `sampler_main` (the feedback buffer), the decay is effectively disabled. The image clears every frame.
5.  **Missing Dithering:** Smooth color gradients (often used in ambient presets to create "Zen" atmospheres) will show visible color banding on modern high-resolution 4K TVs. Noise-based dithering is required for smoothness.
6.  **Template Sameness:** The original code is a generic trig-based "flower" pattern. To fit the "Zen Garden" brief, we need to shift to organic, slow-varying flows (like water ripples or drifting mist) using polar coordinates and soft noise, driven by the smoothed audio data.

### Implementation Plan

1.  **Rewrite `per_frame`:** Implement EEL code to build 4 smoothed q-variables (`q1`: bass energy, `q2`: mid texture, `q3`: high sparkle, `q4`: slow phase/drift). Use `frac()` for phase wrapping to prevent precision loss.
2.  **Rewrite Warp Pass:** Implement a real feedback loop. Sample `sampler_main` using displaced coordinates based on noise and the smoothed audio q-variables. Decay the result to create trails.
3.  **Rewrite Comp Pass:** Use a "Zen" color palette (deep blues, soft purples, warm golds) mapped to the smoothed audio. Add a subtle vignette and ordered dithering. Use `sampler_blur1` to soften the sharp edges of the feedback loop.
4.  **Constraints Check:** Ensure no raw `bass` multipliers on final brightness. Ensure all shaders are valid PS2.0/PS3.0 subset. Ensure `uv`/`ret` are not redeclared.
