## Critique of "SpinViz - Starfield"

- **Dead warp pass (failure #1):** `ret = tex2D(sampler_main, uv).xyz` is a pure passthrough — no displacement, no decay, no feedback. Stars repaint identically each frame; the `fDecay=0.85` setting is meaningless without a real feedback loop.
- **No EEL (failure #2):** Zero `per_frame` lines, no q-variables, no smoothed envelopes, no phase drift. The shader re-derives everything from raw `time` and `bass` every frame.
- **Brightness-pump audio (failure #3):** `color *= 1.0 + bass*0.15` is a global gain swing — the entire scene pulses. Ambient should shift structure (drift speed, nebula depth, star density), not strobe luminance.
- **Unbounded `time` (failure #6):** `time * 0.02` feeds twinkle and nebula drift; after 2–3 hours the float precision degrades and twinkle phases jitter.
- **No dithering (failure #5):** The nebula gradients and soft star glows will band visibly on an OLED/LCD TV panel.
- **8 texture fetches in comp with no feedback read:** Four loop-iterations of star noise + 2 nebula + 2 colored-star = 8 fetches, yet the result is repainted from scratch (no `sampler_main` read in comp). Wasteful and static.
