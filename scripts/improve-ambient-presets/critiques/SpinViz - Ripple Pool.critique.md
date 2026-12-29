## Critique of "Ripple Pool"

- **Dead warp pass**: `warp_3` is a bare `tex2D(sampler_main, uv)` passthrough — zero displacement, zero decay in the shader, zero feedback trail. The ripples are repainted from scratch every frame; nothing lingers.
- **No EEL / q-variables**: All audio is read raw (`bass`, `mid`, `treb`, `vol`) with hard multipliers. No smoothing, no state, no slow phase drift.
- **Strobing in an ambient preset**: `bass - bass_att` drives a center flash and caustic boost — a percussive pop every beat. Wrong for "someone eats dinner in front of this."
- **Raw `time` in UVs**: `time * 0.08`, `time * 0.05`, `time * 3.0` will lose float precision after 30+ minutes on a 60 fps display.
- **Brightness pumping**: `vol * 0.5`, `treb * 0.4` modulate overall intensity linearly — loud songs flash the whole pool, quiet passages go near-black.
- **No dithering**: The smooth deep-water→shallow-water gradient will band visibly on a 4K OLED/VA TV panel.
- **Ring loop hardcodes 4 iterations with `time`-dependent radii**: works, but the radii never drift independently of wall-clock time, so the pattern is identical every hour at the same second.

**Fixes**: real warp feedback (radial zoom + rotation + noise wobble, 0.995 attenuation), 6 smoothed q-variables driving all reactivity, ring/caustic phases from q4/q5 accumulators, bounded color influence, 3-ring loop (lighter), dither line, fDecay raised to 0.94 for lingering water trails.
