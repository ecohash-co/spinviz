## Critique of "Sumi-e"

*   **Fatal Warp:** The original warp pass (`warp_3`) is a bare `tex2D(sampler_main, uv)` passthrough. This prevents any frame feedback, meaning the image is repainted 100% fresh every frame. It looks like a static image or a flicker, lacking the "living" trail of ink.
*   **Missing EEL Logic:** Zero `per_frame` lines means `time` is raw hardware clock (precision loss) and no smoothed audio variables (`q1..q32`) exist. The shader relies on raw `bass`/`vol`, causing harsh, strobe-like reactions that ruin the ambient mood.
*   **Static Composition:** The "mountains" and "seal" are fixed textures mapped to coordinates. In an ambient living-room visualizer, these should breathe, drift, and fade slowly, not sit static while music plays.
*   **Jarring Reactivity:** The "beat splatter" (`comp_79`) and "speckle" (`comp_84`) use sharp step functions on raw audio, creating high-contrast noise that clashes with the intended Sumi-e (ink wash) aesthetic.
*   **Solution:** Implement a real feedback warp (drifting noise + subtle zoom), add EEL smoothing for audio envelopes, and make the scene elements (ink clouds, mountains) drift and fade based on smoothed energy levels.

## Improved Preset File
