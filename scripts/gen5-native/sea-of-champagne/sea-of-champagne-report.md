# Sea of Champagne — holiday / New Year native ambient scene — build report (v3 art pass)

**Status: DONE** (gate PASS, zero flags). Canonical shader:
`sea_of_champagne.glsl` (one file, byte-identical across Android assets,
`shader-candidates/`, tvOS `Shaders/`, and this source dir). Evidence frames:
`frames/` (1080p), raw gate dumps + stats: `gate/` (360p, 720p, 1080p, v1).

## What it is

A sea of champagne seen across a low horizon: a deep warm-amber sky with three
layers of bokeh lights (big soft • mid • small crisp) and a quiet festoon of
warm bulbs; a luminous golden wave surface with perspective relief, crest
foam, a sharp glitter path, and foreground caustic shimmer; three depth layers
of translucent champagne bubbles (dense far fizz, mid, a few large hero
bubbles). Calm in silence.

## Audio mapping

| uniform | drives |
|---|---|
| `u_bass` | rolling swell amplitude + liquid pressure; also drifts the glitter path's light azimuth |
| `u_mid` | bubble streams: opens more columns and raises stream brightness |
| `u_treble` | fine sparkle: bubble specular dots, crest glitter, sky-light twinkle |
| `u_beat` | expanding ripple ring on the surface (radius grows as the decay) |
| `u_energy` | weather: wave/bubble size, overall exposure |
| `u_slowEnergy` | body warmth (deep amber ↔ pale straw) and swell floor |
| `u_phrase` | sky warmth, horizon glow, saturation |
| `u_fft` | declared only — bubble density rides the band means; measured 8-bit FFT quantization zeroes every bin above ~400 Hz, so treble never uses raw high bins |
| `u_waveform` | subtle crest shimmer displacement (`v*2-1`) |
| `u_tempo` | declared only, never read |

`u_slowEnergy` / `u_phrase` = 0 (v1 engines) leaves a complete scene — verified
in the `--v1` run.

## Hero event

30 s generation clock (inside the 20–45 s house range): `g = floor(t/30)`,
`age = (local - 8.1)/4.0`. For ~4 s a column of hashed, dashed fizz rises out
of a hashed surface spot while an expanding ripple ring crosses the water and
the horizon glow lifts under it. Closed form, stateless, no accumulation.

## What changed in v3 (director art pass)

- **Bubbles** — now composited translucent spheres (premultiplied alpha, not
  additive): thin *directional* Fresnel rim (bright cream on the light side,
  dim amber on the dark side), inner refraction ring, faint cream transmitted
  body, hot specular dot + soft catchlight, per-bubble radius/offset/wobble.
  Three depth layers: 34-column tiny dense fizz, 19-column mid, 9-column
  sparse large hero bubbles. No uniform orange rings.
- **Sea** — 3 octaves of `gnoiseD` with analytic gradients (relief rises
  toward the camera), stronger crest/trough shading, troughs deepened to deep
  amber, broad crest sheen, crest foam (value-noise lace), secondary fine
  glint, tighter specular (`pow(ndh, 140..210)`), a hard cap on the over-unity
  add so hot glints still cross the bloom threshold without blowing wide
  patches, foreground caustic shimmer, fine capillary chop.
- **Atmosphere** — richer 3-stop sky gradient, horizon glow narrowed to the
  light azimuth (no broad wash), faint vertical shafts, bokeh rebuilt as
  `smoothstep` discs with rim (three layers, crisp parameter), and a quiet
  festoon of warm bulbs across the top of the sky.
- **Hero** — the smoke-like plume was replaced with hashed scattered fizz
  dots in a rising column + an expanding ripple ring (no repeated crescents).
- Fixed one reversed `smoothstep` in the new bokeh disc (checked mechanically;
  all remaining edges ascend).

## Validator + gate results (gpu-rig `~/rig-work/glsl_gate`, device 1)

| run | command | result |
|---|---|---|
| glslangValidator (ES 1.00, `#version 100` prepended) | `glslangValidator -S frag /tmp/soc.frag` | **0 errors** (exit 0) |
| Scored, 1800 f, 640×360, profile3.wav | `./glsl_gate --device 1 --fps 30 --frames 1800 --wav profile3.wav --stats soc-gate/stats.tsv --dump soc-gate --dump-every 300 sea_of_champagne.glsl` | **PASS lum=63.72** |
| Score | `python3 score_reactivity.py --tsv sea_of_champagne soc-gate/stats.tsv` | **57.9** — xcorr=0.436 lag=2 mo=1.19 ratio=3.57 dsil=0.33 rhy=0.528 edge=10.99 lr2=3.90 lum=80.1 decay=0.92 strobe=1.2 **flags=none** |
| v1 fallback, 900 f | `./glsl_gate --device 1 --v1 --fps 30 --frames 900 --wav profile3.wav …` | PASS lum=90.45, complete scene |
| 1280×720, 1800 f | `./glsl_gate --device 1 --width 1280 --height 720 …` | PASS lum=63.73 |
| 1920×1080, 1800 f | `./glsl_gate --device 1 --width 1920 --height 1080 …` | PASS lum=63.74 |

No black / blown / strobe / static / dim / fading flags.

`android-tv/shader-candidates/validate.sh` could not run here — no
`glslangValidator` on this machine; the same invocation with `#version 100`
prepended was run on gpu-rig: 0 errors.

## Frame-by-frame (1080p dumps in `frames/`, 30 fps; `gate/soc-1080/`)

- **f0299 (t≈10 s, hero window)**: deep amber sky, bokeh discs and festoon
  arc above; narrow horizon glow; golden waves with crest sheen; translucent
  bubble spheres mid/foreground; fizz dots rising at the hero spot.
- **f0599 (t≈20 s, music)**: glitter path left of the light; wave relief and
  crest foam read; three bubble depths visible; festoon twinkling.
- **f0899 (t≈30 s, music)**: brightest moment — broad crest speculars
  (clipped highlights capped at ~5% of pixels); no blown field.
- **f1199 (t≈40 s, second hero)**: fizz column and expanding ripple ring;
  densest foreground bubbles.
- **f1499 (t≈50 s, music)**: light azimuth mid-sweep; crisp glints on crests.
- **f1799 (t≈60 s, silence tail)**: calm, dim amber sea, sparse bubbles, no
  hero — reads intentional.
- **v1 fallback (`06-v1-fallback.jpg`)**: complete calm scene, no missing
  layers.

Clipping stats (1080p, frac of pixels >240 luma): 0.2–5.0% across the run,
concentrated in the foreground glitter path; <10 luma: 7% (sky top only).
Vision reads at 1080p: bubbles read as translucent spheres (not rings), glints
sharp, festoon legible; foam on crests still reads subtle, and the strongest
foreground speculars are heavily bloomed (capped from the earlier version).

## Budget / contract

- ~17–18 noise-equivalents worst case: 3 `gnoiseD` (4 `hash22` each = 12) +
  3 `vnoise` (haze, detail, lace) + 2 hero `vnoise` (hero window only) +
  3 bubble layers (2 `hash22` + 3 `hash12` each) + 3 bokeh layers + festoon.
  No loops, no marching. Fits Mali-G52 / 720p; the full 1800-frame 720p and
  1080p gate runs completed in seconds on the reference rig.
- GLSL ES 1.00: `precision highp float;` first line, no `#version`, no
  derivatives, no feedback, 2 texture units (`u_fft` unused, `u_waveform` one
  fetch), float literals everywhere, `mod(p, 256.0)` hash lattices, all phases
  TAU-wrapped or mod-256, `u_tempo` never read.
- All `smoothstep` edges ascending (checked mechanically).

## Registration (unchanged)

- Android `ShaderPresetManager.kt`: `ShaderPreset("Sea of Champagne",
  "sea_of_champagne.glsl", "holiday", 0.70f, 0.12f)` after Candle Choir, plus
  `amountsFor` row.
- tvOS `CinematicCatalog.swift`: matching row after Candle Choir,
  `bloomAmount: 0.70, feedbackAmount: 0.12`, shipped by default.
- Bundle copies: `android-tv/visualizer-core/src/main/assets/shaders/`,
  `android-tv/shader-candidates/`, `apple-tv/SpinVizTV/Shaders/` — all md5
  `6a9eb04fb52e59f0a7715b478a293572` (verified).
- Tests: Android `ShaderPresetManagerTest` (8 rows, 2 holiday natives, new
  amounts row); tvOS `CinematicLogicTests` and `FluidMaterialsTests` shipped
  lists.

## Caveats

- Android unit tests not run (no `ANDROID_HOME` on this machine); Kotlin
  deltas checked for balanced braces/parens and catalog row shape by hand.
- tvOS tests not run here (no Xcode in this environment).
- Gate is the gpu-rig reference rig (RTX 3090 ES 3.2 context); no device pass
  on Sony BRAVIA / Shield / Apple TV was possible here.
- Not committed (working tree left for review).
