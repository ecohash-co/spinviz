# Smoke — gen-5 fluid material tuning report

**Verdict: SHIP. 71.1, zero sanity flags** (rig tier, seed 1, profile3.wav).
Aurora Drift, the canonical material, scores 75.4 on the same rig.

Smoke is a monochrome-plus-ember density field rendered as lit volumetric
mass: a single key light, a 4-tap shadow march, Beer-Lambert opacity, and
true alpha compositing over a charcoal room. Buoyancy rides bass, dissipation
rides energy, and embers appear only where the conductor fresh-injects dye on
a beat.

## Score history

| Run | Score | ratio | dsil | mo | edge | lum | Change |
|-----|-------|-------|------|-----|------|-----|--------|
| r1  | 60.4 | 6.24  | 1.00 | 6.22 | 8.63 | 149.6 | inherited state from the killed wave |
| r2  | 66.9 | 13.35 | 0.42 | 5.62 | 7.62 | 73.2 | display rewrite: opacity normals, shadow march, alpha compositing, chroma-gated embers |
| r3  | 64.9 | 11.67 | 0.46 | 5.38 | 6.93 | 74.2 | two-scale gradient + visible room haze (edge regressed) |
| r4  | 64.8 | 11.10 | 0.50 | 5.58 | 7.30 | 75.5 | buoyancy density prefilter (aliasing fix) |
| r5  | 65.1 | 11.66 | 0.47 | 5.47 | 7.09 | 76.3 | confinement backed out of the calm profile |
| r6  | 65.3 | 11.87 | 0.47 | 5.61 | 7.27 | 76.9 | `walker_radius_calm` thread emitter |
| r7  | 67.3 | 14.56 | 0.38 | 5.52 | 7.14 | 75.6 | hard calm clear + bright thin thread |
| r8  | 63.1 | 11.60 | 0.38 | 4.42 | 5.88 | 75.7 | **silence gate retuned — calm profile finally reachable** |
| r9  | 66.6 | 14.32 | 0.36 | 5.15 | 6.55 | 78.7 | load turnover |
| r10 | 67.5 | 15.00 | 0.36 | 5.40 | 6.95 | 78.6 | log-density shading normals |
| r11 | 68.0 | 17.47 | 0.28 | 4.84 | 6.30 | 71.1 | less total mass |
| r12 | 66.4 | 14.94 | 0.30 | 4.55 | 6.38 | 75.4 | more vorticity, less bulk lift — **reverted** |
| r13 | 69.3 | 18.82 | 0.28 | 5.19 | 6.75 | 57.1 | deep key shadowing, contrast |
| r14 | 69.6 | 17.84 | 0.31 | 5.58 | 7.42 | 62.6 | calm thread lift + exposure |
| r15 | 69.7 | 17.42 | 0.33 | 5.72 | 7.48 | 74.0 | bloom + ember lift |
| r16 | 69.8 | 17.75 | 0.32 | 5.65 | 7.42 | 74.4 | trimmed silence motion |
| **r17 (final)** | **71.1** | **18.19** | **0.35** | **6.29** | **8.60** | **78.2** | sharper relief, less gradient smoothing |

## The finding that unblocked the material

Rounds r2–r7 tuned the calm profile and barely moved the silence frames. The
reason, found by instrumenting the conductor: **`calm` was 0.000 for the
entire silence window.** The gate is `nS < silence_slow_gate` sustained for
`silence_delay`, with the canonical gate at 0.05 — but `nS` only decays to
0.075 across a 5 s silence, so the timer never even started. Every calm knob
(`calm_walkers`, `walker_radius_calm`, `calm_intensity`, `calm_curl`,
`buoyancy_calm`) was dead code.

Measuring the real `nS` envelope showed a clean separation: sustained music
never drops below 0.38, while a silence crosses 0.28 about 2.5 s in. The
material overlay therefore sets `silence_slow_gate` 0.28 / `silence_delay`
0.7 / `silence_blend` 1.2 — a margin of 0.10 below the music floor, with the
delay as second protection against a transient dip. Aurora's own gate is
untouched.

This is a material-overlay change, not an engine change. Worth flagging to
the other materials: **the canonical calm profile is unreachable on a 5 s
silence**, so any material relying on it needs its own gate.

## Diagnostics that cost rounds (recorded so nobody repeats them)

- **The comb/feather teeth** in early silence frames were chased through
  three wrong hypotheses (shading aliasing r3, dye→sim sampling aliasing r4,
  vorticity confinement r5) before a raw-opacity debug render proved they
  were in the *density field*. They are genuine Kelvin-Helmholtz roll-up on
  the plume shear layer; they stopped reading as teeth once the calm profile
  became reachable and the emitter narrowed to a thread.
- **Flat gray slabs** in some music frames (r8–r9) were my own shader's
  fault: opacity-space normals saturate, so any region past `a ≈ 1` has zero
  gradient and renders featureless. Log-density normals (r10) fixed the
  shading half; the rest was too much total mass (r11).
- **Motion and edge are render-contrast limited, not sim-energy limited.**
  Raising curl and splat force (r12) *lowered* both. Deepening the key
  shadow and sharpening relief (r13, r17) raised both — and is the more
  realistic single-source-lighting read anyway.

## Robustness

| Condition | Score | Flags |
|-----------|-------|-------|
| rig, seed 1 | 71.1 | none |
| rig, seed 3 | 71.9 | none |
| rig, seed 7 | 70.1 | none |
| android_low tier | 78.5 | none |
| `--v1` (no weather envelopes) | 69.0 | none |
| `--fmt rgba8` (format rung 3) | 63.3 | none |

`--silence-tail 450` (15 s of continuous silence): luminance settles at 16.5
and never approaches the never-black floor of 3; mean frame delta 0.464, so
the scene stays alive without thrashing. See `hero4_soak_15s_silence.png` —
one laminar thread still rising after 15 s of nothing.

The rgba8 rung is the weakest at 63.3 (still zero flags). The packed rung
clamps dye differently, so the field runs brighter (lum 90.8) and flatter;
acceptable for a fallback rung, but it is the one to re-check if a host ships
on it as a primary path.

## Dump verdicts

- `hero1_ember_column.png` (f01499) — the signature frame. An ember-lit
  column rising through cool gray mass, warm chroma confined to the fresh
  injection channel and cooling to neutral as it advects. Reads as lit smoke,
  not tinted noise.
- `hero2_lit_billow.png` (f01199) — monochrome billow pair with self-shadowed
  cores and bright lit rims against dark air. This is the "mass with
  lighting" test the gen-3 noise-carpet failure could not pass.
- `hero3_silence_threads.png` (f01049) — the silence intent exactly: two
  laminar threads rising into mushroom caps on a clean charcoal room.
- `hero4_soak_15s_silence.png` — 15 s soak, one thread, still alive.

Honest weakness: under sustained high energy the plume can fill most of the
frame (e.g. f01349), losing negative space. It keeps its billow structure and
lighting there, so it never becomes a carpet, but it is the least composed
moment in the run. Cutting mass far enough to guarantee negative space cost
more in motion and edge than it bought (r11/r12), so the current balance is
deliberate.

## Reproduce

```
python3 tools/gen_params.py --material smoke
g++ -O2 -I. -DFLUID_PARAMS_HEADER='"materials/smoke/fluid_params.h"' \
    -o fluid_gate_smoke harness/fluid_gate.cpp -lEGL -lGLESv2 -lm
./fluid_gate_smoke --device 1 --fps 30 --frames 1800 --wav profile3.wav \
    --tier rig --material smoke --stats out/smoke.tsv --dump out --dump-every 150
python3 ../score_reactivity.py out/smoke.tsv
```
