## Critique of "SpinViz - Oil Slick"

- **Warp is a bare passthrough** (`ret = tex2D(sampler_main, uv).xyz`) — zero feedback, no trails, no smearing. The oil slick has no viscosity.
- **No EEL layer at all** — raw `time`, `bass`, `mid` hit the shader directly; no smoothed envelopes, no slow phase drifts, no q-variables.
- **Brightness-pump reactivity** (`color *= 1.0 + audio`) — strobes the whole frame on bass hits instead of shifting structure/hue.
- **Raw `time` in noise coords and sines** — float precision degrades after ~2 h of runtime on a 4K TV.
- **No dithering** — the smooth sin-based color ramp will band badly on a panel at ambient brightness.
- **Single-scale noise + two sines** — the "interference" is a thin band of 3 phase-offset sines; lacks the layered, viscous quality of real oil.
- **No bloom, no parallax depth** — the comp repaints the entire scene from scratch each frame; nothing accumulates.
