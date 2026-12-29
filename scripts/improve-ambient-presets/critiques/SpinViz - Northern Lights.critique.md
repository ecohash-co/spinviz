## Critique

- **Warp is a dead passthrough** (`ret = tex2D(sampler_main, uv).xyz`): zero displacement, zero decay, zero feedback — the single worst failure mode. No trails, no motion accumulation, the image is repainted from scratch every frame.
- **No EEL layer at all**: no `per_frame_*` lines, no q-variables, no smoothed envelopes, no slow phase evolution. The shaders read raw `bass`/`mid` directly.
- **Crude brightness-pumping**: `(bass + mid*0.5)*0.3` multiplied into the aurora colour is a volume-gate, not structural reactivity. Will strobe on bass-heavy tracks.
- **Raw `time` in texture coordinates** (`time*0.08`, `time*0.1`, etc.) — after 2–3 hours on a living-room TV the float precision collapses and the motion stutters/jumps.
- **No dithering**: the large smooth gradients (vertical fade, curtain) will band visibly on any modern TV panel.
- **Comp never reads the feedback buffer**: the scene has no memory; every pixel is computed independently each frame, so there is no accumulation, no smearing, no living quality.
- **Template skeleton**: two multiplied sine waves + a vertical pow-fade + a 3-colour lerp is the "domain-warp-noise" boilerplate. For a Northern Lights brief we can do better with layered parallax curtains, a proper auroral arc shape, and a slowly rotating hue palette.

## Changes

- Real warp feedback: slow rotation drift + noise displacement + bass-driven zoom breathing, sampled and decayed at 0.985.
- Five `per_frame` q-variables: smoothed bass/mid/treb envelopes plus two independent slow phases driving all motion and colour evolution.
- Comp reads `sampler_main` (accumulated trails) and `sampler_blur1` (soft glow) layered under the procedural aurora.
- Audio mapped structurally: bass → zoom + intensity, mid → hue rotation, treb → sparkle — all through smoothed q-vars, no raw multipliers.
- Dithering added; all `time` replaced with `frac()`-wrapped q-phases.
- Aurora shape upgraded: three-lobed curtain undulation, noise-broken texture, proper vertical falloff, 4-colour evolving palette.
