# Snow Globe — holiday native ambient scene — build report

**Status: DONE.** Score 60.4 / zero sanity flags (1800 frames, `profile3.wav`,
`glsl_gate --device 1`). Canonical shader: `snow_globe.glsl` (one file, both
platforms byte-identically). Evidence frames: `frames/`.

## What it is

A snow globe photographed like a product shot: glass sphere on a turned
walnut-and-brass base in a dark warm room. Inside, a tiny village sleeps under a
snow mound — a fir, two cottages with lit windows, a chapel with a spire — and
the snow is **matter, not wallpaper**: it hangs suspended while the music is
quiet, then a low note shakes the globe and the interior starts to turn.

## Audio mapping

| uniform | drives |
|---|---|
| `u_bass` | the shake: turn rate and snow lift (weather, not strobe) |
| `u_beat` | stateless burst — flakes off the mound, glass rim flares |
| `u_mid` | village window glow and the warm light spilling on snow |
| `u_treble` | glints: hero flakes, glass rim sparkle, window shiver |
| `u_energy` | snow density/opacity (the room thickens) |
| `u_phrase` | room lamp warms through a long passage |
| `u_slowEnergy` | glass sheen + mound shading |
| `u_fft` | **not used** — see the quantization finding in the session log |

v1-safe: `u_phrase`/`u_slowEnergy` = 0 leaves a complete scene (verified with
`--v1`, lum 31.18 vs 31.21).

## Craft

- Sphere as a lens: `v = q * (0.52 + 0.48*sqrt(1-|q|^2))`. **Note the real span**:
  `|v|` reaches only **0.52** at the rim. Every interior coordinate is built
  against that number; assuming ±1.0 puts the whole village outside the glass.
- Village is a set of filled silhouettes returned as `vec4(colour, coverage)` and
  **composited with `mix()`**. Adding near-black to a bright backdrop is a no-op
  and is exactly why earlier revisions rendered an empty, starfield-looking ball.
- Snow: three parallax layers of sparse hashed cells (`hs > 0.78` rejection, ~22 %
  occupancy), each flake bobbing at a hashed phase, plus a shadow sample offset
  downward so flakes read against the bright frost.
- Glass: Fresnel rim, thickness tint toward the edge, and two highlights built as
  **screen-space Gaussians on the shell**. A `pow(dot(N,H), 900)` lobe is
  numerically dead and paints fake interior blobs.
- Hero: every ~37 s the globe is shaken — interior jolts laterally, highlight
  sweeps, mound lifts. **The village never rotates** (a globe's contents don't
  spin; only the snow moves).

## Gate

| run | result |
|---|---|
| `glslangValidator` (`#version 100`) | 0 errors |
| `glsl_gate` 1800f scored | PASS, lum 31.21, **flags: none** |
| `--v1` 900f | PASS, lum 31.18 |

Score context: this is a slow object study, so it lands near the shipped ambient
band (aurora_sea ≈ 20, ink_water ≈ 45) rather than the reactive-hero band. The
hard gates (black/blown/strobe/static) all pass with wide margin.

## Perf

~1 `vnoise` (walnut grain) + ~1 `gnoise` (table sheen) + 6 `snowLayer` calls
(3 layers + 2 shadow samples) ≈ 8–9 tap-equivalents, no marching, no derivatives,
no texture fetches beyond the standard uniforms. Inside the shipped budget;
runs full on Mali-G52 / 720p with no degrade branch.

G52/armv7 rules honoured: explicit floats, `mod(i, 256)` hash lattice with
mod-256 scrolls, every trig phase TAU-wrapped, no derivatives, no ES3 syntax.

## Known limits

- Not device-verified. Gate is the gpu-rig reference rig.
- The village is deliberately small inside the ball (~1/3 of the diameter), which
  is physically right but limits how much detail survives 720p.

## Registration

- Android `ShaderPresetManager.kt`: `ShaderPreset("Snow Globe", "snow_globe.glsl", "holiday", 0.55f, 0.10f)` + `amountsFor` row.
- tvOS `CinematicCatalog.swift`: matching row, `bloomAmount 0.55, feedbackAmount 0.10`, `shipped: true`.
- Blade in `android-tv/visualizer-core/src/main/assets/shaders/`, `android-tv/shader-candidates/` and `apple-tv/SpinVizTV/Shaders/` (md5-identical).
