# Aurora Drift fluid engine — rig build + tuning report

2026-09-04, gpu-rig reference rig (`~/rig-work/fluid/`), branch
`grok/2026-08-23-ambient-gen4`. Design: `docs/gen5-fluid-engine-design.md`.

## Provenance statement (licensing discipline)

The scratchpad reference page (`synesthesia-aurora.html`, unlicensed
third-party demo) was used as a DESIGN REFERENCE ONLY: its pass ordering,
texture-format probing strategy, resolution/dissipation constant ranges,
bloom design, and the three interaction verbs + idle-painter mechanism were
studied. **Every line of shader and host code in `scripts/gen5-fluid/` was
written fresh** from the published math: Stam "Stable Fluids" (SIGGRAPH
1999), Harris GPU Gems ch. 38, Fedkiw/Stam/Jensen vorticity confinement,
Rastergrid linear-sampling Gaussian blur, the standard soft-knee bloom
curve, and Narkowicz's ACES approximation. The blur tap weights/offsets
(0.227/0.316/0.070, 1.3846/3.2308) and the ACES fit constants are the
published literature values — they appear in every implementation of those
techniques. No code was transcribed from the reference page; the page was
never copied into the repo. Palette values are our own (design doc §3.5).

## What was built

- **Canonical shader set** (`shaders/`): `fluid_quad.vert`,
  `fluid_common.glsl` (stage-neutral prelude with the rung-3 RGBA8 pack
  macros), and 10 fragment passes: splat, curl, vorticity, divergence,
  pressure, gradient, advect, bloom_prefilter, bloom_blur, display.
  All 21 host-prepend combinations (10 frags × float/rgba8 + vert) pass
  `glslangValidator` with the exact host prepend.
- **Param table** (`params.json`) + `tools/gen_params.py` →
  `harness/fluid_params.h` with embedded sha1 (printed in the rig RESULT
  line; final tuned hash `3cfb49ad`).
- **`harness/fluid_gate.cpp`** — multipass ES 3.0 host + C++ conductor,
  sibling of `glsl_gate.cpp` (same EGL device-platform bring-up, WAV
  parser, Android-faithful FFTAnalyzer/BeatDetector audio path, identical
  stats TSV and RESULT shape). Adds: format-rung ladder with 4×4
  FBO-completeness probes and `--fmt` override, `--tier`, `--seed`,
  `--v1`, `--silence-tail`.

## Gate results (final params, seed 1, unmodified score_reactivity.py)

| gate | requirement | result |
|---|---|---|
| rig score, 1800f profile3 | ≥ 75, zero flags | **75.4, flags=-** (xcorr 0.255, mo 6.74, ratio 24.8, dsil 0.27, edge 9.21, lum 86, strobe 2.4) |
| `--v1` | ≥ 70, zero flags | **75.5, flags=-** (conductor-side nEnergy EMA stands in for slowEnergy) |
| `--fmt rgba8` | PASS, non-black, no flag regressions | **PASS, 65.7, flags=-**, lum 78 (expected quality drop) |
| silence soak (600 silent frames appended) | lum ≥ 8, d_sil > 0.05, no NaN | **lum ≥ 40.9, d_sil ≈ 0.23, no NaN** — lingering luminous nebula + calm walkers |
| 2h steady-state soak (`--frames 216000`) | no NaN, no luminance runaway | **PASS** — no NaN over 216000 frames; luminance settles to a ~36 equilibrium (final-frame 44.6), delta steady ~0.17; only cold-start frames 0–1 ever dip below lum 8 (min after frame 100: 26.6) |
| seed robustness | informational | seed 2: 71.5, seed 3: 73.3 — both zero flags (walker-path luck moves the score a few points; default seed 1 is the gated config) |
| format ladder on gpu-rig | rung 1 | `EXT_color_buffer_float` verified → RG16F/R16F/RGBA16F |
| high-tier look | scales | `android_high` @1280×720: PASS, hero-grade frames (report/) |

Scoring context: raw FFT-bars shaders hit ~77 on this scorer; the 28
ambient heroes cap ~70. 75.4 with zero sanity flags puts the fluid at the
top of the ambient class, on choreography (ratio 24.8 = music owns the
frame 25:1 over silence) rather than flicker (strobe 2.4 vs the 30 limit).

## Tuning journey (57.4 → 75.4)

| pass | change | score |
|---|---|---|
| baseline | design-doc constants as written | 57.4 (ratio 3.1, dsil 1.62) |
| 1 | silence-settle: velocity dissipation follows smoothstepped nEnergy (calm end 2.5); dither 1.6→0.8 LSB; section refractory from t=0; brighter music dye | 67.1 |
| 2 | faster dye decay in music (rejected — killed brightness/edge) | 66.7 → reverted |
| 3-4 | **lingering-dye insight**: a fading field generates delta, so in quiet the dye dissipation drops to ~0.15 (color lingers frozen instead of fading); music dye_diss stays 0.9; exposure 1.1, bloom 0.75 | 70.9 |
| 5-6 | splat_force 10000, vel_diss loud 0.06, curl_max 50, dither 0.35, calmer walker floors | 74.2 |
| 7-8 | walker path amplitude 0.42/0.38, splat_radius 0.003, walker speed music 1.1, pulse arms 12 | **75.5** |
| final | dye_max 8→5 (tames the milky center blowout, score holds) | **75.4** |

## Deviations from the design doc (all justified, all in params.json)

1. **Dissipation drive mapping**: doc said `vel_diss = mix(0.35, 0.15,
   nSlow)`. nSlow lags ~1.4 s, so during the scorer's 5 s silence gaps the
   field never settled (dsil 1.6). Shipped mapping: velocity dissipation
   follows smoothstep(0.02→0.2) of **nEnergy** (fast), calm end raised to
   2.5 → the field glides to a halt within ~1 s of the music stopping.
   Dye dissipation follows smoothstep of max(nE, 0.5·nS) with the calm end
   *lowered* to 0.15 — in quiet, color lingers as a near-frozen luminous
   nebula rather than fading (prettier AND lower silence delta).
2. **Pressure clear pass folded into Jacobi iteration 0** via
   `u_prev_scale` (= pressure_decay on the first iteration, 1.0 after) —
   identical math, one fewer draw, keeps the doc's 10-file shader list.
3. **RGBA8 pack range**: doc sketched `v/8+0.5`; measured field velocities
   reach O(100–1000) cells/s, so the shipped encode uses ±800
   (`FLUID_PACK_RANGE 1600`). With /8 the fallback would be static.
4. **Section-change refractory starts at t=0** so the silence→music ramp at
   launch doesn't immediately rotate the palette off Aurora Drift.
5. **File layout**: canonical home is `scripts/gen5-fluid/` (per task) not
   top-level `fluid/`; move is mechanical when the platform work lands.
6. Various constants retuned within their documented standard ranges
   (splat_force 10000, curl 12–50, splat_radius 0.003, dye_max 5,
   base_glow 0.05, dither 0.35 LSB, exposure 1.2, bloom 0.85) — all live
   in params.json → audio-gains/sim/display/conductor sections.

## The look (report/ frames, LOOKED at per gate)

- `hero1_aurora_music.png` — rig 640×360, music window: luminous teal/cyan
  ribbons folding into violet over a deep blue field, vorticity curls
  visible at every scale, relief lighting giving the dye a liquid sheen.
- `hero2_high_tier_720p.png` — android_high tier at 1280×720: the same
  scene scales to fine-grained nebula detail (dye 1200-clamped-to-720p).
- `hero3_silence_drift.png` — deep-silence steady state: walkers keep
  painting slow comet trails at 0.06 intensity over the never-black glow
  floor; pulses/bursts off. Never black, never thrashing.

Beat pulses land at the lead walker (which the spectral centroid drags
across the frame), so taps visibly walk with the melody; flux bursts
reseed the frame on drops; bass drives vorticity tightening. In the 5 s
silences the field halts and holds its glow; music restart visibly
re-ignites it (ratio 24.8).

## Rig etiquette

All runs: single process, `--device 1`, 640×360 (720p only for the
high-tier look check, run after the scored runs finished). tmux gatesweep /
sweep-gen5 / allpresets untouched.

## Follow-ups for the platform pass (not in this delivery)

- `test_vectors.json` golden conductor traces + `--selftest` (the C++
  conductor is written to be ported line-for-line; vectors should be
  recorded once the Kotlin port exists to lock all three).
- Kotlin/Swift emitters in gen_params.py; sync_shaders.sh + byte-equality
  tests once the platform asset dirs exist.
- Shield was DOWN at design time (2026-09-04) — recheck before device work.
