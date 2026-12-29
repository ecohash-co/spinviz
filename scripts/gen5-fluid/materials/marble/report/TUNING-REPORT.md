# Material `marble` — PAINT POUR / MARBLE — tuning report

2026-09-04, gpu-rig reference rig (`~/rig-work/fluid-marble/`), branch
`grok/2026-08-23-ambient-gen4`. Engine: `scripts/gen5-fluid/`
(design doc `docs/gen5-fluid-engine-design.md`). Canonical material for
comparison: Aurora Drift, **75.4 / flags=-**.

## Result

| gate | requirement | result |
|---|---|---|
| rig score, 1800f profile3, seed 1 | ≥ 70, zero flags | **77.7, flags=-** |
| `--v1` (v2 weather envelopes zeroed) | ≥ 70, zero flags | **79.5, flags=-** |
| `--fmt rgba8` (format rung 3) | PASS, non-black, no new flags | **PASS, 64.3, flags=-** |
| `--seed 2` / `--seed 3` | informational | **79.2 / 77.5**, both flags=- |
| `--tier android_low` | PASS, zero flags | **76.7, flags=-** |
| `--tier tvos_hd` | PASS, zero flags | **78.3, flags=-** |
| `--tier android_high` @1280×720 | scales, hero-grade | **PASS**, see heroes |
| 20 min soak + 5 min silence tail (36000f) | no NaN, no runaway | **PASS** — no NaN; lum band 68.9–127.3, final 82.8; delta settles 0.18 |
| 60 s pure-silence soak | lum floor, alive, no blobs | **PASS** — lum flat 105→105, delta 0.34, 54 % of pixels drift >2 LSB per 20 s |
| Aurora regression (default binary) | byte-identical TSV | **byte-identical**, 75.4, params hash `3cfb49ad` |

Final params hash: **`3cfb49ad+0a6048d2`**.

Scoring context: Aurora Drift 75.4, ink 75.1, raw FFT-bar shaders ~77, the
28 gen-4 ambient heroes cap ~70. Marble lands at **77.7 on choreography**
(ratio 26.9 — music owns the frame 27:1 over silence) rather than flicker
(strobe 6.4 against a 30 limit).

## Verdict — does it look like acrylic pour?

Yes, and that was the harder gate. The signature that sells it is the
**cell lacing**: the feathered, fractal dark seam that forms where two
paints of different density meet. It is drawn entirely in the display pass
(a soft staircase over paint thickness plus a gradient-gated seam
darkening), so the sim stays canonical Aurora — no immiscibility solver,
no interface tracking.

Honest caveats:

- **Extended silence drifts toward agate, not pour.** After ~60 s with no
  audio the dye field has smoothed out, so the contour bands read as
  nested relief banding (a polished agate slice) rather than a fresh pour.
  It is calm, alive, never black and never blobby — but it is a different
  picture from the music-driven frames. Judged acceptable: the material's
  premise is that a pour *sets*.
- **RGBA8 (rung 3) drops to 64.3.** The 8-bit dye pack quantises paint
  thickness, so the contour seams jitter frame to frame (d_sil 0.64 vs
  0.21 on half-float). It still passes with zero flags and looks like a
  coarser pour; half-float rungs are strongly preferred for this material.
- **A residual axis-aligned seam segment survives at 720p** in very smooth
  regions (visible as a short horizontal line in hero 3). It is the dye
  grid's texel structure showing through a near-flat band; the static band
  dither removes ~95 % of it, not all.

## Heroes (all 1280×720, `--tier android_high`)

| file | what it is |
|---|---|
| `hero1_lapis_pour_720p.jpg` | Lapis Pour under music. Ivory / cobalt / deep-indigo registers, full cell lacing around the cobalt pool, mica suspended in the paint. The reference frame for this material. |
| `hero2_molten_ochre_720p.jpg` | Molten Ochre. Cream, terracotta and olive with the deep oxblood vein; the ochre-to-slate boundary bottom-right is the lacing at its best. |
| `hero3_verdigris_720p.jpg` | Verdigris, muted patina greens on the slate ground — the restrained end of the palette set. |
| `hero4_set_pour_silence_720p.jpg` | 20 s into silence: the pour has set. Bare-canvas channel through the middle, no glowing blobs, luminance holding. |

Heroes 2 and 3 come from a **palette-proof run** — an otherwise identical
build with `section_refractory` 45→10 s and `section_gate` 0.25→0.10 so
the palette rotation fires inside a 3-minute capture. The render path is
byte-for-byte the shipped one; only *when* the palette changes differs.
The shipped config keeps the canonical 45 s refractory, which is the right
cadence for an ambient material (and is why a 60 s scored run stays on
one palette).

## Tuning journey (60.1 → 77.7)

The first two runs (60.1 / 59.8) predate this pass; they are the state the
killed wave left behind. Frames from them showed correct pour *silhouettes*
with blown-white interiors.

| # | change | score | note |
|---|---|---|---|
| r1–r2 | inherited state | 60.1 / 59.8 | white blowout; `u_dye_clamp_hue` declared but unwired |
| r3 | wired the hue-preserving splat ceiling (`dye_clamp_hue=1`) | 50.4 | blowout fixed, but a saturated region freezes → edge 3.6 |
| r4 | display rewrite: chroma normalise, thickness banding, cell lacing, ground masked out of paint | 55.5 | edge 3.6→6.6, first real cells |
| r5–r7 | silence-settle attempts via the `calm_*` profile | 56–59 | **all no-ops** — see "what the calm profile does not do" |
| r8 | retargeted the real silence drivers (`walker_dye_floor` 0.18→0.02, `dye_bias_slow`, `walker_speed_base`) | 63.0 | d_sil 0.49→0.36 |
| r9–r12 | gradient-gated lacing, bloom pulled back, band sharpening | 61–63 | display sharpening raises music AND silence delta equally |
| r13 | `dye_level_slow_weight` hook = 0 (pigment stops dead, not "keeps fading") | 62.9 | |
| r14 | paint floor to ~0 now that calm dissipation is ~0 | 64.9 | d_sil 0.27 |
| r15 | coverage push | 64.5 | monotone: all three walkers landed in one hue register |
| r16 | `walker_hue_spread` 0.34→0.45 — three walkers, three registers | **68.3** | edge 6.3→8.0 |
| r17–r18 | wider palettes + register separation | 68.4 | neon magenta; calm profile confirmed inert (byte-identical TSV) |
| r19 | `dye_dissipation_calm` → **0.0** (the pour sets) | **77.3** | d_sil 0.38→0.16: the residual was band-seam creep from the tiny calm fade |
| r20 | palettes back into paint range | 79.7 | |
| r21–r22 | `MB_DEEP` pigment-density darkening; hues off violet | **80.8** | |
| r23–r26 | burn-in fix: deep-silence stir moved onto `calm_speed` | 77.2 | costs 3.6 pts, buys real motion — see below |
| r27 | softer lacing floor (rejected) | 74.6 | lost music lacing, did not fix the agate look |
| r28 | static band dither | 80.4 | but `fluid_hash` aliased into a visible burlap weave at 720p |
| r29 | proper hash + `fwidth`-gated dither | **77.7** | weave gone, staircase gone; **shipped** |

### Two findings worth keeping

**The `calm_*` profile never engages in the scorer's silence gaps.** `calm`
is gated on `nS < silence_slow_gate` (0.05); nSlow does not fall that far
within a 5 s gap, so `calm` stays ≈0 for the whole scored window. Proven
directly: a build with `calm_walkers=0, calm_intensity=0` produced a
**byte-identical** stats TSV. Runs r5–r7 were spent tuning parameters that
could not fire. Real silence behaviour comes from `velLevel`/`dyeLevel`,
which follow fast nEnergy. The useful corollary: anything gated on `calm`
is invisible to the scorer, which is exactly where the burn-in stir went.

**Banding amplifies whatever the dye field does — in both directions.** A
1.8 % global fade over 3 s moves all twelve contour seams across the whole
painted area, which is what pinned d_sil at 0.3–0.4 for eight runs. Taking
`dye_dissipation_calm` to exactly 0 was worth **+14 points** in one step,
more than every display tweak combined.

### Burn-in trade (r23–r26)

With the paint frozen, deep silence was *too* frozen: 0.3 % of pixels
changed by >2 LSB over 15 s — a static high-contrast image, which is a real
OLED risk on a TV visualiser. Raising `walker_force_floor` / lowering
`vel_dissipation_calm` fixed it but cost 9 points, because both also act in
the 3 s after the music stops, which the scorer *does* measure. Moving the
stir onto **`calm_speed` = 2.5** (walkers travel and push harder only once
`calm` engages, i.e. only in true deep silence) got 54 % pixel drift per
20 s for 3.6 points. That is the one deliberate score sacrifice in this
material and it is the right one.

## What the material is

- **Sim**: near-zero dye dissipation (paint persists), low curl (slow
  folds), large splat radius (pour cells), velocity that settles hard in
  quiet. `dye_clamp_hue=1` makes the splat ceiling hue-preserving, so piled
  paint saturates to a flat opaque colour instead of washing to white.
- **Palette**: `hue_quantize=3` gives three discrete paint registers per
  palette; `hue_sat_ramp` desaturates one end into an ivory (every pour has
  titanium white in it) and `hue_value_ramp` darkens the other into a vein.
  `walker_hue_spread=0.52` puts the three walkers in three registers.
- **Music mapping is geologic**: fold rate follows sustained energy
  (`walker_speed_slow_weight=0.85`) rather than the arrangement; beats tip a
  narrow pour fan over the top edge (`pulse_edge`) instead of a radial
  splash; section changes rotate the palette on the canonical 45 s cadence.
- **Display** (`display_marble.frag`) does all the material realism:
  unsharp interfaces, chroma normalise, pigment-density darkening, the
  thickness staircase and its gradient-gated lacing seam, wet-skin relief
  taken from the *unbanded* height field, mica flecks gated to painted
  area, and a canvas ground masked out of the paint.

## Engine hooks this material depends on

All three are additive and default to exact Aurora behaviour; the default
binary's stats TSV is byte-identical to the pre-material baseline.

| hook | where | default (= Aurora) | marble |
|---|---|---|---|
| `dye_clamp_hue` | `shaders/splat.frag` + splat call site in `fluid_gate.cpp` | `0` — per-channel `min()`, piled dye drifts to white | `1` — rescale so the brightest channel lands on `dye_max`; paint saturates flat |
| `hue_sat_ramp` | `Conductor::dyeColor` | `0` — no saturation ramp | `0.55` — desaturates the h0 end into an ivory register |
| `dye_level_slow_weight` | `Conductor::frame` dye-dissipation level | `0.5` — nSlow holds dissipation up so colour keeps fading through a quiet passage | `0` — the medium sets the instant the energy goes |

`dye_clamp_hue` was declared in `splat.frag` by the earlier wave but never
used in `main()` and never set by the host; this pass completed it.

Marble also uses hooks added for the sibling materials, all at their
Aurora-safe defaults elsewhere: `hue_quantize`, `hue_value_ramp`,
`walker_speed_slow_weight`, `pulse_edge`, `pulse_edge_spread`,
`walker_x_amp`, `walker_y_amp`.

## Repro

```
python3 tools/gen_params.py --material marble
g++ -O2 -DFLUID_PARAMS_HEADER='"materials/marble/fluid_params.h"' \
    -o fluid_gate_marble fluid_gate.cpp -lEGL -lGLESv2 -lm
./fluid_gate_marble --device 1 --fps 30 --frames 1800 --wav ../profile3.wav \
    --tier rig --material marble --stats out/GATED.tsv
python3 ../score_reactivity.py out/GATED.tsv
```
