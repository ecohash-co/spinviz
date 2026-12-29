### Critique of "SpinViz - Nebula"

*   **Fatal Warp Failure:** The warp shader is a passthrough (`ret = tex2D(sampler_main, uv)`), meaning the preset lacks the essential feedback loop. The visualizer appears static and "crunchy" rather than organic and drifting.
*   **Zero State (EEL):** Without `per_frame` logic, there is no smoothed audio history. The visualizer reacts instantaneously to raw `bass`/`vol`, causing jarring, strobe-like flashes that are unsuitable for a relaxing ambient experience.
*   **Repetitive Structure:** It relies entirely on a `noise -> lerp -> lerp` color ramp, which creates a uniform "noise field" look rather than a structured "nebula." It lacks specific nebular shapes (clouds, pillars, dust lanes).
*   **Banding & Dithering:** Large smooth gradients in the background will show banding on a 1080p/4K TV panel. No dithering is applied.
*   **Unoptimized Texture Fetches:** The comp pass fetches `sampler_noise_mq` multiple times with heavy computation, but the warp pass does nothing to distort this, wasting performance potential.
*   **Phase Drift:** The `time` variable is used linearly. Over hours, float precision loss could theoretically cause issues, though minor here. Wrapping in EEL is safer.
*   **Lack of Evolution:** The preset doesn't change its "personality" over time. It feels like a looped GIF rather than a living visualizer.
*   **Fix Strategy:** Implement a true warp loop (displace UVs based on noise/audio, decay). Add EEL to smooth bass/mid/treb into `q1-q4`. Redesign the comp shader to use polar coordinates for nebula cloud density and add dithering.

### Improved Preset
