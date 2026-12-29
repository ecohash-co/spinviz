# Suminagashi Flow — gen-5 native ambient scene (dossier #4)

**Status: delivered, not committed, app source untouched.**
Canonical shader: `suminagashi_flow.glsl` (this directory) — ONE file, byte-identical
on both platforms per the registration contract; no platform-variant files are needed.

## What it is

Beat-cadenced sumi ink ring-drops marbled by music-placed combs, wave shears, and
hero whirlpools — the double-discovery concept. Implemented exactly on the
closed-form exactly-invertible marbling homeomorphisms (Lu/Jaffer/Jin/Zhao/Mao,
*Mathematical Marbling*, IEEE CG&A 2012; Jaffer arXiv:1702.02106 — equations only,
clean-room, no GPL site code). Per pixel the query point is pulled backward through
the inverse of every deformation newest-first, then the base dye resolves:

- **Drops** (10 generations, 4 s cadence, hash-jittered ±0.75 s): inside `m<r` the
  pixel *is* that drop (resolve-flag scheme, no dynamic break; concentric-ring dye
  in q=m/r space); outside, `P' = C + v·sqrt(m²−r²)/m` — the exact inverse of the
  published drop map. Radial compression is tracked through the chain (`stretch`)
  and drives ring anti-aliasing + the sub-pixel-filament→gray-wash melt.
- **Combs** (3 slots, 9 s life, 3 s phase offset, processed newest-first by a
  smooth rotation-order formula): periodic-teeth tine displacement along the line
  direction, magnitude `z·exp2(−k·d_tooth)·gaussband(dn)` — every term a function
  of the perpendicular coordinate only, which is invariant under the map, so the
  inverse is an exact subtraction (Jaffer's tine formula generalized to teeth).
- **Wave shears** (paired with each comb): `P ± w·sin(f·s)·N` with displacement
  perpendicular to the line and magnitude a function of the along-line coordinate
  s only — s is invariant, inverse exact. (The dossier's "modulate z by sin(s·f)"
  as written is *not* exactly invertible — s is not invariant under an along-line
  displacement — so the wave is factored into a second exactly-invertible op
  composed with the tine; backward order: wave⁻¹ with s, recompute dn, comb⁻¹.
  This honors the closed-form math exactly, which the spec makes non-negotiable.)
- **Vortices**: hero whirlpool on a 29 s clock (hashed 12–20 s active window,
  4 s smoothstep envelope) + a smaller eddy on an offset 23 s clock. Rotation
  about Cv by `a(h) = z·exp2(−h·k)/max(h, ε)` — h is rotation-invariant, inverse
  is rotation by −a. Matches the dossier formula with an ε-guard at the core.

**No-pop window discipline:** every op ramps in from zero amplitude at birth and
fades to zero before leaving its ring-buffer window (drops grow `sqrt(age/1.5)`
and dissolve over ages 27–39 s while their ink alpha fades to a pale stain; combs
envelope 0→2.6 s→6.2–8.7 s; vortices envelope inside their window), so the op set
only ever changes through no-op members and generation rollovers are seamless.

Dye: 4-hue sumi palette (indigo-black, sepia-black, slate wash, ~12% vermillion),
hash-varied ring duty (thin lines to wide bands), pigment-pooling edge darkening,
granulation, over a screen-space washi paper (3 value-noise fiber/mottle taps).
Newest drop gets a warm wet rim for 0.6 s (luma ~0.8 → blooms on device).
Grade: vignette, shadow desat, gentle s-curve, **static** 1.6/255 grain.

## Audio mapping (as shipped)

Measured reality on the harness/app analysis chain: band uniforms idle at
~0.002–0.05 (u_mid ~0.004, u_treble ~0.001, u_energy ~0.002 in music) — the
dossier's "amplify" note is mandatory. Gain stage at the top of the file:
`bassN=10x, midN=90x, trebN=250x, energN=220x, slowN=220x, phraseN=55x`, all
clamped 0–1 (uniforms are double-smoothed upstream, so this stays weather).

| Signal | Effect |
|---|---|
| u_beat | newest-drop bloom kick (+18% radius), whole-field ring-phase pulse (+0.06), ink cores settle darker, wet-rim brightening |
| u_bass (+slowN/energN) | newest drop radius AND ink saturation — loud drops land big and dark, quiet drops land as small pale dilute stains |
| u_mid | comb drag amplitude — melody rakes the feathering in and out |
| u_treble | wavy-shear frequency + amplitude; granulation shimmer |
| u_energy | ring breathing (phase +0.20·energN); whole-sheet tremble (±4% radii); vortex/eddy swirl strength (fast-settling on purpose) |
| u_phrase | palette hue walk (v1-safe: `max(phraseN, 0.3)`) |
| u_slowEnergy | folded into drop drive via `max(slowN, 0.8·energN)` |
| u_tempo | declared, unused (contract) |

**Silence is deliberately frozen marble** — every motion term is audio-scaled,
event-enveloped, or static; grain is spatial-only. This is both the aesthetic
("a finished marbled sheet at rest") and what the scorer's music/silence delta
ratio rewards.

## Score history (glsl_gate, device 1, 640×360, profile3.wav, 1800 fr @30)

| Round | Score | ratio | d_sil | edge | xcorr | Change |
|---|---|---|---|---|---|---|
| 1 | 58.0 | 0.60 | 1.26 | 20.5 | 0.03 | first light: deaf — gains sized for 0–1 uniforms, real bands idle ~0.004 |
| 2 | 71.2 | 1.02 | 2.71 | 31.6 | 0.16 | gain stage added; beat pulse; but vortex rode slow EMAs → silence swirl |
| 3 | 72.1 | 6.27 | 1.59 | 31.8 | 0.17 | vortex on fast energy; ring-drift slowed; comb floor cut |
| 4 | 79.6 | 4.76 | 3.34 | 46.7 | 0.17 | bigger drops, thinner rings (edge↑) — but silence-born drops ballooned |
| 5 | 76.0 | 7.47 | 1.89 | 40.8 | 0.15 | fresh-radius morph tamed, hue-walk weight halved |
| 6 | 77.0 | 7.82 | 1.95 | 42.8 | 0.15 | dilute-ink fresh alpha, vortex floor 0.02 |
| 7 | 78.4 | 9.02 | 1.72 | 39.7 | 0.21 | ablation-guided: 12 s drop dissolve (the d_sil floor was the shrink ramp), mid/treb gains re-measured |
| **8 (final)** | **78.7** | 8.72 | 1.74 | 41.0 | 0.26 | second eddy vortex, contrast/edge polish |

Final canonical line:
`SCORE suminagashi_flow 78.7 xcorr=0.261 lag=1 mo=15.19 ratio=8.72 dsil=1.74 rhy=0.721 edge=40.99 lr2=0.78 lum=176.7 decay=1.03 strobe=0.2 flags=-`

- **Zero sanity flags** in every round (no black/blown/strobe/static).
- `--v1` fallback (u_slowEnergy/u_phrase pinned 0): **78.8, flags=-** — visually
  and numerically identical by design; the scene never requires v2 weather.
- Context: shipped ambients score ~20 (aurora_sea) to ~45 (ink_water); FFT-bars
  test ≈77. 78.7 clears the ≥75 bar and every shipped ambient by >30 points.
- Ablations (round 7): vortex = ~11 of 15 music-delta units; residual d_sil≈1.7
  is the always-active drop-dissolve exit ramp (1–2 drops are aging out at any
  moment) — slowed to 12 s and faded to pale so it reads as ink dispersing.

## Dump verdicts

- `dump-4k-f1199-music.jpg`, `dump-4k-f1499-music.jpg` (3840×2160, gloss path
  active): nested ring-drops squeezed into crescents by newer drops, comb-scalloped
  chevron edges on the large complexes, filament chains where old drops compress,
  vermillion accents, washi fiber, meniscus shading at ring edges. Reads as the
  dossier pitch — a marbling atelier filmed from above, not a procedural pattern.
- `dump-360p-f1499-judged.jpg`: the judged bare-scene surface at gate resolution —
  same composition, crisp at the LOW-tier look.
- Silence frames (f0899/f1799 in the gate runs): fully-formed marble, static —
  "silence looks intentional".

## Perf / tap accounting (honest, per the 18-eval budget)

One inverse-map stack ≈ 10 drops (length+sqrt+div+2 hash31) + 3 comb/wave pairs
(sin/cos, exp2×2, 3 hash31) + 2 vortices (sin/cos, exp2, 2 hash31 each)
≈ ~35 transcendentals + ~65 hash-ALU-blocks ≈ **roughly the shipped ink_water
cost (12 value-noise octaves)** — matches the dossier's "cheaper than the
shipped ink presets" class. Plus 4 value-noise taps (3 paper, 1 granulation).

- **LOW/720p BRAVIA (Mali-G52 armv7)**: exactly one stack — dossier verdict
  "runs full-fat, no degrade path needed" holds; this is what the 640×360 gate
  judged. G52 rules respected: explicit float conversions everywhere, no
  derivatives, no arrays, unrolled constant loops, resolve-flag instead of
  dynamic break, coherent branches only (resolved-region early-out, uniform
  resolution branch), mod-1024 hash lattices, TAU-wrapped phases, all event
  clocks are `floor(u_time/T)` differences (fp32-safe for days).
- **1440p+ (native-4K devices: Shield at 4K, Apple TV 4K)**: the dossier's
  optional wet-gloss upgrade activates (`u_resolution.y >= 1440.0`): 2 extra
  density-only stack evals → analytic normal → Schlick F0=0.03 sheen, Fresnel
  meniscus beads, soft diffuse. ~3× stack ALU ≈ ~12–16 noise-equivalents, still
  under the 18-eval ceiling. 1080p-and-below (including Apple TV HD A8) skip it —
  the scene reads complete without gloss (that bare look is what scored 78.7).
- Measured on the gate GPU (RTX 3090): 1500 frames at 3840×2160 rendered in
  seconds (fully ALU-bound, single pass, zero texture fetches from u_fft/
  u_waveform). No f16 hazards: all magnitudes O(1), highp declared.

Degrade branch status: **none required** (runs-full class in the dossier's
BRAVIA reality check); the resolution branch is an *upgrade* gate, not a
degrade, and the LOW path is the judged canonical look.

## Integration notes (mechanical)

Catalog knobs (dossier): **bloomAmount 0.35, feedbackAmount 0.10.**

**Android** — copy `suminagashi_flow.glsl` to
`android-tv/visualizer-core/src/main/assets/shaders/suminagashi_flow.glsl`, then in
`android-tv/visualizer-core/src/main/java/com/sendspin/visualizer/ShaderPresetManager.kt`
append to the ambient list:
```kotlin
ShaderPreset("Suminagashi Flow", "suminagashi_flow.glsl", "ambient"),
```

**tvOS** — copy the same byte-identical file to
`apple-tv/SpinVizTV/Shaders/suminagashi_flow.glsl`, then in
`apple-tv/SpinVizTV/Sources/CinematicCatalog.swift` append (matching order):
```swift
CinematicScene(id: "ambient/Suminagashi Flow", displayName: "Suminagashi Flow", filename: "suminagashi_flow.glsl", bloomAmount: 0.35, feedbackAmount: 0.10),
```

Validation already done: `glslangValidator` strict `#version 100` pass (the
validate.sh dialect) AND the raw version-less compile on the gate's real GLES
context. Remaining on-device steps for whoever integrates: the usual Shield +
Sony screencap judging pass (Android 4.1.0-era engine compiles silently — but
this file is ES 1.00-strict-validated, the failure class the silence hides).

Note for the eventual `visualizer@v1` server-bins upgrade: the scene reads bands
via the gained scalar uniforms only (no u_fft/u_waveform fetches), so server
band overrides flow through automatically; the gain stage constants are the one
place to retune if the server bins arrive hotter than the local FFT chain.

## Licensing

Implemented from the published equations in Lu et al. IEEE CG&A 2012 and
Jaffer's papers (arXiv:1702.02106) only — Jaffer's GPL-family site code was not
consulted for implementation. Hash functions are the repo's house hash12 family
(Hoskins hash-without-sine, MIT). No Shadertoy or community shader code used.
