## Critique of "SpinViz – Liquid Crystal"

- **Warp is a dead passthrough** (`ret = tex2D(sampler_main, uv).xyz`) — no displacement, no feedback decay, zero motion memory. The "liquid" in the name is invisible.
- **No EEL layer at all** — raw `bass`, `mid`, `treb`, `vol` hit the shader unfiltered, causing brightness-pumping and hard transients (the beat-pulse line is a strobe waiting to happen).
- **`vol * 0.7` vibrancy** is a global gain knob, not reactivity; bass added flatly to thickness with no smoothing.
- **`time * 0.06`** unbounded — precision degrades after ~2 h on a 60 fps GL pipeline.
- **No dither** — the smooth iridescent cos-gradient will band visibly on a 4K TV panel.
- **No feedback read in comp** — every frame repaints from scratch; there is no accumulation, no "liquid" persistence.
- **Template noise stacking** (3× `sampler_noise_mq` at fixed scales) is generic; the LC-domain theme is better served by slow rotation + polar flow + a single blur glow.

---
