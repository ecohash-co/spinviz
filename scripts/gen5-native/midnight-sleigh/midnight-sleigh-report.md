# Midnight Sleigh — holiday native ambient scene — build report

**Status: DONE.** Score 69.6 / zero sanity flags (1800 frames, `profile3.wav`,
`glsl_gate --device 1`) — the highest score of the three holiday scenes and the
highest `edge` term (8.87) in the set. Canonical shader: `midnight_sleigh.glsl`
(one file, both platforms byte-identically). Evidence frames: `frames/`.

## What it is

Christmas Eve from a distance. Aurora curtains breathe over a ridge of black
spruce; three parallax snow fields fall away to the foreground; a horse-drawn
sleigh crosses the sky trailing a warm lantern ribbon; snow falls through
everything.

## Audio mapping

| uniform | drives |
|---|---|
| `u_bass` | aurora curtain brightness and vertical throw (the low end moves the sky) |
| `u_mid` | aurora colour walk: teal-green → violet-rose |
| `u_treble` | star twinkle + snow-sparkle glints |
| `u_beat` | one gust: curtain surges, snow jolts at the horizon, trail flares |
| `u_energy` | snowfall density and ridge haze |
| `u_phrase` | the aurora walks through a long passage |
| `u_slowEnergy` | aurora crown height, lantern warmth |
| `u_fft` | **not used** — see the quantization finding in the session log |

v1-safe: verified with `--v1` (lum 64.95 vs 73.9).

## Craft

- **Aurora = vertical filaments.** Real aurora structure is very high horizontal
  frequency (thin rays) and very low vertical frequency (rays run up the sky).
  Sampling at low frequency is what produces "blurry gradient bands"; the fix is
  `q.x * 15` on the body plus a `q.x * 46` ray octave, hard contrast via
  `smoothstep(0.30, 0.78, …)`, and a bright lower edge from `exp(-h * 3.2)`.
  This changed the look from 6/10 to 8/10 in review.
- **Terrain**: crest highlight, two-octave drift/grain relief, aerial perspective
  per layer, and aurora light pouring down the slope. Flat white is what makes a
  landscape read as a placeholder.
- **Spruce line**: three stacked cones plus a trunk per tree. A single cone reads
  as a bump. (An earlier version's width expression algebraically cancelled its
  own half-width parameter, drawing ~1 px trees; isolated rendering caught it.)
- **Sleigh**: built from **segment capsules**, not separate ellipse blobs — barrel,
  chest, haunch, neck, head, muzzle, ear, two legs, tail, driver, hull, backrest,
  runner, shafts. Separate blobs read as a helicopter (rotor + boom + skid) in
  review, which is the exact failure mode to avoid.
- **Lantern trail**: a *continuous ribbon* recovered from the pixel's own x
  (`u(x) = (0.66 - x)/1.36`) rather than a chain of discrete motes. A string of
  dots reads as noise; a ribbon reads as "something just flew through here".
  It lives **outside** the sleigh's proximity guard, or it gets clipped to a few
  percent of the frame around the body.

## Gate

| run | result |
|---|---|
| `glslangValidator` (`#version 100`) | 0 errors |
| `glsl_gate` 1800f scored | PASS, lum 50.43, **flags: none** (xcorr 0.425, edge 8.87) |
| `--v1` 900f | PASS, lum 64.95 |

## Perf

~7 `vnoise` taps (aurora warp + body + ray + crown, ridge relief, snow) + hash
sets for stars/snow/trees. Screen coverage is deliberately large so luminance
motion reads at 720p. No marching, no derivatives, no texture fetches beyond the
standard uniforms. Inside the shipped budget.

## Known limits

- Not device-verified; gate is the gpu-rig reference rig.
- The sleigh is a silhouette at TV distance: the horse's anatomy is readable in a
  crop but reads as "a horse-drawn thing" at normal viewing size. This is
  intentional (it is a distant sleigh against the sky), but it is the element most
  likely to be questioned in a living-room pass.
- During the ~7 % of the 48 s cycle when the sleigh has left the frame, the scene
  is aurora + hills + snow only.

## Registration

- Android: `ShaderPreset("Midnight Sleigh", "midnight_sleigh.glsl", "holiday", 0.70f, 0.14f)` + `amountsFor` row.
- tvOS: matching row, `bloomAmount 0.70, feedbackAmount 0.14`, `shipped: true`.
- Bundles: `visualizer-core/assets/shaders/`, `shader-candidates/`, `Shaders/` (md5-identical).
