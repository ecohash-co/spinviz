**Critique of "SpinViz - Kandinsky":**

- **No warp shader at all** — the preset has zero `warp_N=` lines, so the feedback pass is a bare engine passthrough; no trails, no smearing, no accumulated motion. The `fDecay=0.98` and `fWarpScale` config do nothing visible without shader code.
- **No comp shader** — the entire visual is just the engine's built-in waveform (disabled, `nWaveMode=0`) plus `per_pixel` angular zoom/rot tweaks. There is no geometric content, no color field, no painting. The "Kandinsky" name is pure fiction here.
- **Raw `time` and raw `bass`/`mid` everywhere** — `sin(0.12*time)`, `+ 0.08*bass`, etc. No smoothing, no `frac()` wrap, no q-envelope. After 2 hours the float `time` loses precision; the audio response is an un-smoothed bump.
- **No dithering** — large flat color regions (if any existed) would band on a 4K TV panel.
- **`per_pixel` lines modify engine `zoom`/`rot`** which is a 1-pixel-at-a-time re-compute of a scalar — wasteful and gives only a subtle lensing wobble, not Kandinsky geometry.
- **Template sameness** — the angular sin-modulation is the generic "spiral warp" skeleton; nothing reads as geometric abstraction, bold arcs, or compositional structure.
- **What I'm changing:** real warp feedback (rotation + zoom + noise drag, attenuated); a comp shader that paints concentric arcs, diagonal structure lines, and a 4-color Kandinsky palette onto the feedback trail; 7 EEL q-variables (smoothed bass/mid/treb, two slow phase drifts, a rare accent envelope, a noise offset); `frac()`-wrapped phases; dither; all audio reactivity routed through bounded q-vars.
