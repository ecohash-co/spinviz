# Gen-5 Aurora Drift fluid engine — canonical shaders + params

This directory is the **single source of truth** for the gen-5 stateful
multipass fluid engine ("Aurora Drift", design doc:
`docs/gen5-fluid-engine-design.md`). Platform hosts (android-tv
`visualizer-core`, apple-tv `SpinVizTV`) and the gpu-rig reference rig all
consume THESE shaders and THIS param table — a tuning change edits
`params.json`, reruns `tools/gen_params.py`, and never touches host code.

## Provenance & licensing (read first)

Every line of shader and host code here was written fresh from the published
math:

- Jos Stam, *Stable Fluids*, SIGGRAPH 1999 (semi-Lagrangian advection,
  pressure projection).
- Mark Harris, *Fast Fluid Dynamics Simulation on the GPU*, GPU Gems ch. 38
  (Jacobi pressure solve, neighbor-UV vertex optimization, boundary
  handling).
- Fedkiw/Stam/Jensen, *Visual Simulation of Smoke*, SIGGRAPH 2001
  (vorticity confinement).
- Rastergrid, *Efficient Gaussian blur with linear sampling* (the 9-tap
  blur offsets/weights).
- The standard soft-knee bloom threshold curve (Jimenez SIGGRAPH 2014 /
  Unity documentation).
- Krzysztof Narkowicz's published ACES filmic approximation (display
  tonemap).

The MIT-licensed WebGL-Fluid-Simulation lineage (Pavel Dobryakov et al.)
documents the standard parameter ranges these constants live in. An
unlicensed third-party demo page was studied as a **design reference only**
(pass ordering, format probing strategy, interaction verbs, palette
aesthetics) per the design doc's provenance section; it was never committed
and no code was transcribed from it.

## Layout

```
shaders/            GLSL ES 3.0 passes, byte-identical on every platform.
                    Hosts load each file raw and prepend EXACTLY:
                      "#version 300 es\nprecision highp float;\n"
                      [+ "#define FLUID_FMT_RGBA8\n" on format rung 3]
                      + fluid_common.glsl
                    to both stages.
params.json         THE param table: sim constants, tiers, audio gains,
                    conductor constants, palettes, degrade ladder.
                    Golden conductor traces. TWO files, ONE conductor: they
                    carry the same traces in two schemas, because each
                    platform's golden test was written against its own. Both
                    are generated from harness/fluid_conductor.h and both
                    embed the params sha1, so they cannot drift apart or go
                    stale unnoticed. Regenerate BOTH with tools/gen_vectors.sh.
params/test_vectors.json
                    Kotlin-facing schema ({"vectors": ...}, per-frame splat
                    counts + palette indices). Replayed by Android's
                    FluidConductorGoldenTest; snapshotted into the module's
                    test resources so it runs in the builder container.
test_vectors.json   Swift-facing schema ({"traces": ...}, full recorded
                    inputs + drives + splat streams). Replayed by tvOS's
                    FluidConductorTests.testGoldenVectorReplay.
                    Ports must reproduce splat counts and palette indices
                    EXACTLY, floats within 2e-3 — the RNG is bit-exact, so
                    the only divergence source is float transcendentals.
tools/gen_params.py params.json -> harness/fluid_params.h AND the Android
                    host's FluidParams.kt AND the tvOS host's
                    FluidParams.swift (all embed a sha1 of the JSON; the rig
                    prints it in its RESULT line, an Android unit test and a
                    tvOS unit test recompute it — stale params are always
                    visible). Each platform emitter is skipped when its host
                    tree is absent from the checkout.
tools/gen_vectors.sh   Regenerates BOTH golden files, building each generator
                    against harness/fluid_conductor.h. Re-run after ANY
                    conductor or params change, then re-run both platform
                    suites.
tools/gen_vectors_kt.cpp / gen_vectors.cpp
                    The two generators — identical conductor, differing only
                    in output schema (params/test_vectors.json and
                    test_vectors.json respectively).
tools/sync_shaders.sh
                    Copies shaders/ + every material's display variant into
                    the platform asset dirs (android-tv visualizer-core
                    assets + its test-resource snapshot, and apple-tv
                    SpinVizTV/Shaders/fluid). Byte-equality unit-tested on
                    both platforms. A destination is skipped when its host
                    tree is absent from the checkout.
tools/validate.sh   glslangValidator gate: all passes x both format
                    variants (float / FLUID_FMT_RGBA8) with the exact host
                    prepend.
harness/            fluid_gate.cpp — the gpu-rig reference rig (multipass host),
                    sibling of ~/rig-work/glsl_gate.cpp — plus
                    fluid_conductor.h, the canonical C++ conductor, shared
                    by the rig and both vector generators.
report/             Tuning report + hero dump frames from the scored run.
```

## Pass graph (per frame)

conductor (CPU) → splat ×K (velocity+dye) → curl → vorticity confinement →
divergence → pressure Jacobi ×N (decay folded into iteration 0) → gradient
subtract → advect velocity → advect dye → bloom prefilter → separable blur
ladder → display (relief light + bloom + base glow + vignette + ACES +
dither).

## Rig usage (gpu-rig, ~/rig-work/fluid/)

```
python3 tools/gen_params.py            # after ANY params.json edit
g++ -O2 -o fluid_gate fluid_gate.cpp -lEGL -lGLESv2 -lm
./fluid_gate --device 1 --fps 30 --frames 1800 --wav ../profile3.wav \
             --tier rig --stats out/rig.tsv --dump out --dump-every 150
python3 ../score_reactivity.py out/rig.tsv
```

Flags: `--tier` (rig/android_low/…/tvos_4k), `--fmt auto|f16|half|rgba8`
(format-rung override), `--seed N` (conductor RNG), `--v1` (zeroes the v2
weather envelopes; conductor falls back to its own nEnergy EMA),
`--silence-tail N` (replaces the last N frames of audio with silence for
soak tests).

GPU etiquette: one render process, 640×360, `--device 1`.

## Materials (gen-5.1)

A **material** is a param overlay plus (usually) a display-pass variant,
layered over the canonical Aurora engine. The canonical `params.json` and
`shaders/display.frag` are never edited; a material lives entirely in
`materials/<id>/`:

```
materials/<id>/material_params.json   ONLY the overridden keys (deep-merged
                                      over params.json: dicts merge
                                      recursively, lists/scalars replace)
materials/<id>/fluid_params.h         generated — merged table, FLUID_MATERIAL
materials/<id>/display_<id>.frag      display-pass variant (optional)
materials/<id>/report/                tuning report + hero frames
```

Build and run a material on the rig (from THIS directory):

```
python3 tools/gen_params.py --material ink
g++ -O2 -I. -DFLUID_PARAMS_HEADER='"materials/ink/fluid_params.h"' \
    -o fluid_gate_ink harness/fluid_gate.cpp -lEGL -lGLESv2 -lm
./fluid_gate_ink --material ink --device 1 --fps 30 --frames 1800 \
    --wav ../profile3.wav --tier rig --stats out/ink.tsv
```

`--material` and the header's `FLUID_MATERIAL` must agree — that mismatch is
a hard error (stale-build guard). Only the display pass is ever swapped;
every other pass stays canonical.

### Shipped materials

| id | catalog name | rig score (profile3, seed 1) | params hash |
|----|--------------|------------------------------|-------------|
| `ink` | Ink Drift | 76.2 | `3cfb49ad+03b8c53e` |
| `smoke` | Smoke | 71.1 | `3cfb49ad+04eb72bc` |
| `marble` | Paint Marble | 77.7 | `3cfb49ad+0a6048d2` |

Aurora Drift itself is 75.4 on the same rig and remains the default.

### Engine hooks

Materials are supported by additive hooks in the canonical engine. **Every
hook's default is defined as existing Aurora behavior**, so the canonical
build is bit-for-bit unchanged (see the regression gate below). The hook
defaults live in `SIM_HOOK_DEFAULTS` / `CONDUCTOR_HOOK_DEFAULTS` in
`tools/gen_params.py`, so a param table that predates a hook still builds.

Two hooks add uniforms to canonical passes, which every host must set:

- `splat.frag` — `u_dye_clamp_hue` (float). 0 = per-channel `min()` (Aurora);
  1 = hue-preserving rescale (marble). **A host that forgets to set it still
  compiles** (`glUniform1f` on location -1 is a no-op) but marble will blow
  out to white.
- `vorticity.frag` — `u_dye` (sampler2D, bind the dye READ texture) and
  `u_buoyancy` (float). `u_buoyancy` 0 = Aurora, and must be 0 for every
  material that does not enable buoyancy.

### Two gotchas worth knowing

**The `calm` profile is unreachable on a 5 s silence.** The gate is
`nS < silence_slow_gate` sustained for `silence_delay`, but on profile3 `nS`
only decays to ~0.075 across a 5 s gap, so with the canonical gate (0.05)
`calm` stays 0.000 for the whole scored window — every `calm_*` knob is dead
code there. Measured on profile3: sustained music never drops below `nS`
0.38, and a silence crosses 0.28 about 2.5 s in. The smoke material
therefore overlays `silence_slow_gate` 0.28 / `silence_delay` 0.7, a 0.10
margin under the music floor. **Any material relying on its calm profile
within a scored gap needs the same overlay, or it is tuning nothing.**
Aurora's gate is untouched. (Ink and marble ship calm settings that arm only
on longer silences; both were validated with dedicated soaks instead.)

**A material's params hash does not cover the hook defaults.** The hash is
`sha1(params.json) + sha1(material_params.json)`. Adding a new hook default
to `gen_params.py` changes the generated header but NOT the hash, so a
checked-in `fluid_params.h` can go stale without the guard noticing. It
fails loudly at compile time (the .cpp references a constant the stale
header lacks) rather than rendering wrong — but **regenerate every material
header after touching the hook-default tables**.

### Regression gate

Any change to a shared engine file must reproduce Aurora exactly:

```
python3 tools/gen_params.py                    # hash must stay 3cfb49ad
g++ -O2 -I. -o fluid_gate harness/fluid_gate.cpp -lEGL -lGLESv2 -lm
./fluid_gate --device 1 --fps 30 --frames 1800 --wav ../profile3.wav \
             --tier rig --stats out/aurora_after.tsv
cmp out/aurora_before.tsv out/aurora_after.tsv   # must be byte-identical
```

plus `glslangValidator` over every shader in both prepend variants (float
and `FLUID_FMT_RGBA8`) — that covers the canonical passes, each material's
display variant, and the vertex stage (tools/validate.sh).
