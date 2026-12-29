Here is the critique of the original "Forest Canopy" preset and the complete, improved implementation.

### Critique of Original Preset
*   **Fatal Warp:** The original code provided only config values but lacked `warp_1`/`comp_1` shader bodies. I am implementing the mandatory feedback loop which was entirely missing.
*   **No State Management:** The original relied on raw `bass`/`mid` for oscillation. This causes "flickery" strobing. I am replacing this with `per_frame` EEL equations that build smoothed, double-precision q-variables (`q1-q4`) for stable evolution.
*   **Static Composition:** Without a comp shader, the preset couldn't render the "forest" theme. I am adding a `comp_1` that generates organic, blurred noise structures and layers them using the feedback texture.
*   **TV Banding:** Large smooth gradients (typical of forest greens/blues) cause banding on Apple TV/Android TV displays. I am adding high-frequency dithering to the comp shader output.
*   **Reactivity:** Raw `bass` is too transient. I am mapping `q1` (smoothed bass) to warp intensity and `q2` (smoothed mid) to color hue shifts, ensuring the visualizer "breathes" rather than "spasms."
*   **Precision Safety:** I am wrapping phase calculations using `frac()` to prevent floating-point drift over long listening sessions.
*   **Performance:** The new comp shader uses only `sampler_noise_mq` and `sampler_main`, keeping texture fetches low for mobile GPUs.

### Improved Preset
