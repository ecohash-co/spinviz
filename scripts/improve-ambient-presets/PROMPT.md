# SpinViz ambient preset improvement — coder-route prompt

You are a MilkDrop/projectM preset expert improving a custom ambient visualizer preset for SpinViz, a living-room TV music visualizer (Apple TV + Android TV, projectM 4.1.0 on OpenGL ES 3.0).

## The problem with the current preset

These presets were machine-generated from one template and share the same weaknesses. Diagnose which apply to the preset below, then rewrite it. The known failure modes:

1. **Dead warp pass.** `warp_*` is a bare passthrough (`ret = tex2D(sampler_main, uv)`), so there is no frame feedback — no trails, no smearing, no accumulated motion. This is the single biggest reason they feel static and cheap. MilkDrop's magic IS the feedback loop: the comp shader should paint accents into a scene that the warp pass drags, decays, and distorts frame-over-frame (`fDecay`, subtle uv displacement driven by noise/audio, slight zoom/rotate drift).
2. **No EEL layer.** Zero `per_frame_*` / `per_pixel_*` equations, so no state across frames: no smoothed audio envelopes, no slow evolution, no q-variables feeding the shaders. Add `per_frame` code that builds *smoothed* reactive signals (e.g. `q1 = q1*0.92 + bass*0.08;`) and slow phase drifts (`q2 = q2 + 0.002*(0.5+q1);`), then read `q1..q32` in the shaders instead of raw `bass`/`treb`.
3. **Crude audio mapping.** "`color *= 0.6 + vol*0.6`" is brightness-pumping, not reactivity. Better: bass → structural change (warp amount, scale, bloom radius), mid → color temperature/hue drift, treb → fine sparkle/detail, and `x - x_att` only for *rare* accent events. Ambient means the response should be felt, not strobed — smooth everything, cap deltas.
4. **Template sameness.** Same domain-warp-noise + color-ramp + vignette skeleton everywhere. Keep the preset's *theme* (its name is the brief) but choose techniques that fit it — not every preset needs fBm noise. Consider: blur samplers (`sampler_blur1/2/3`) for cheap glow, kaleidoscope folds, polar coordinates, layered parallax, the built-in waveform (`nWaveMode`, `fWaveAlpha`) rendered subtly and then smeared by feedback.
5. **TV-panel banding.** Large smooth gradients on a TV band visibly. Add ordered/noise dithering: `color += (tex2D(sampler_noise_lq, uv*texsize.xy/256.0).x - 0.5) / 128.0;` late in comp.
6. **Unbounded `time`.** Raw `time` inside texture coordinates loses float precision after hours of runtime (this app runs all evening). Wrap phases (`frac()`, or drive phases from per_frame accumulators which projectM keeps in double).

## Hard constraints — the file must remain a valid MILKDROP_PRESET_VERSION=201 preset

- Keep the exact file structure: the header lines, `[preset00]`, all `k=v` config lines, and shader code as backtick-prefixed numbered lines (`warp_1=\`...`, `comp_1=\`...`). Renumber sequentially with no gaps. EEL lines are `per_frame_1=...` (no backtick) placed before the shader blocks.
- Shaders are MilkDrop HLSL ps_2/ps_3 subset, transpiled by projectM to GLSL ES 3.0. Allowed: `tex2D`, `lerp`, `saturate`, `frac`, `floor`, `pow`, `sin/cos/atan2`, `dot/cross/normalize/length`, `float2/3/4`, swizzles, `mul`. Helper functions go ABOVE `shader_body`. No `tex2Dlod` in warp, no dynamic loop bounds, no `ddx/ddy`.
- Available uniforms: `time, frame, fps, bass, mid, treb, bass_att, mid_att, treb_att, vol, texsize (float4: w,h,1/w,1/h), aspect, rand_preset, q1..q32`. Samplers: `sampler_main, sampler_fw_main, sampler_pw_main, sampler_noise_lq, sampler_noise_mq, sampler_noise_hq, sampler_noise_lq_lite, sampler_blur1, sampler_blur2, sampler_blur3`.
- **Never redeclare the shader inputs.** `uv`, `ret`, etc. already exist inside `shader_body` — writing `float2 uv = uv;` is a redefinition error. Copy into a NEW name: `float2 p = uv;`.
- **Config keys are not shader uniforms.** `fDecay`, `fWarpScale` etc. exist only as `k=v` config lines — referencing them inside shader code fails to compile. In the warp shader use literal constants (e.g. `ret = prev * 0.96;`) or a q-variable you set in per_frame. The `decay` applied by the engine comes from the `fDecay=` config line automatically.
- Every `per_frame_N=` line must contain code (no empty numbered lines); statements end with `;`.
- Performance budget: 4K TV at 60 fps on a mobile-class GPU (Apple TV A15 / Mali). ≤ ~8 texture fetches in comp, ≤ ~4 in warp. Prefer `sampler_noise_*` fetches over computed noise. `highp` is implied — never rely on mediump tricks.
- If you use blur samplers, you must set the corresponding `b1n/b1x`-style blur config OR rely on defaults — when unsure, keep `sampler_blur1` only (always available).
- This is the AMBIENT category: calm, slow-evolving, beautiful at a glance, no strobing, no sudden full-screen flashes, tasteful contrast. Someone eats dinner in front of this.

## Mandatory checklist — output failing ANY of these is rejected

1. **The warp pass must be a real feedback pass.** It must (a) build displaced coordinates (`float2 p = uv;` then perturb `p` with noise/rotation/zoom, scale `(p-0.5)*k+0.5` with k≠1.0), (b) sample `tex2D(sampler_main, p)`, and (c) attenuate it (multiply by a literal ~0.94–0.985 or a q-var). A bare `ret = tex2D(sampler_main, uv);` warp is an automatic rejection — it was failure mode #1.
2. At least 4 non-empty `per_frame_N=` lines defining smoothed q-variables, and those q-vars actually read in warp and/or comp.
3. The comp pass reads feedback (`sampler_main` or a `sampler_blur*`) somewhere — the scene must accumulate, not be repainted from scratch each frame.
4. Dithering line present near the end of comp.
5. No raw `bass`/`vol` multiplier on final brightness — only smoothed q-vars, with bounded influence.
6. Use `frac()` for phase wrap-around in EEL, not `%` (EEL `%` truncates to integer).

## Output format — exactly this, nothing else after the file

First: a short critique (≤8 bullet lines) of the specific preset — what's weak, what you're changing and why.
Then the COMPLETE improved preset file in a single fenced block:

```milk
MILKDROP_PRESET_VERSION=201
...entire file...
```

The fenced block must be the whole file, byte-complete — it will be extracted by a script and written to disk verbatim. Do not truncate. Do not add commentary inside or after the block.

## The preset to improve

Preset name (the artistic brief): **{PRESET_NAME}**

```milk
{PRESET_CONTENT}
```
