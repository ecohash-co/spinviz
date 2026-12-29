Here is the diagnosis of the original "Calligraphy" preset and the improved version.

### Critique of Original Preset

*   **Warp is inert:** The original warp pass was a bare copy (`ret = prev`). Without displacement, there is no motion blur or trail accumulation, making it feel "static" and "cheap."
*   **EEL variables are unused:** `per_frame` code modified config keys (`rot`, `zoom`) but the shaders likely read raw uniforms or didn't reference the computed `q` variables. This decouples the "logic" from the "visuals."
*   **Raw Audio Reactivity:** The shader (if it existed) or config relied on raw `bass`/`vol` for brightness, causing strobing. Ambient visualizers need smoothed envelopes (q-variables) to create "felt" reactivity rather than "seen" strobing.
*   **Missing Feedback Integration:** The `fDecay` config existed, but without the warp loop sampling the previous frame with displacement, the decay had no visual effect on motion trails.
*   **Lack of Dithering:** Large smooth gradients on a TV panel would show visible banding. Noise dithering is required for a clean finish.
*   **Phase Precision:** Using raw `time` in texture coordinates can lose precision over long sessions. Wrapping phases using `frac()` or q-accumulators is safer.
*   **No Per-Pixel State:** The original had `per_pixel` equations but they modified `zoom`/`rot` which are global, not per-pixel variables in the standard shader context (which uses `uv`, `rad`, `ang`, etc.). This code was effectively dead weight.

### Improved Preset: SpinViz - Calligraphy

This version implements a "smear" technique. The warp pass calculates a displacement based on noise and slow audio-driven drift, samples the previous frame at that displaced coordinate, and attenuates it. This creates long, elegant trails ("calligraphy strokes") that follow the beat. The `per_frame` section builds smoothed bass and treble envelopes to drive the warp intensity and color hue.
