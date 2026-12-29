# SpinViz - Bloom Reactor — authoring report (gen-5 hero)

**Final: 100.0, zero sanity flags** (target ≥75; gen-3/4 ambients ≤66.3; study-set masterpieces
66.9–95.6). Gate v3, gpu-rig, `--fps 30 --frames 1800 --wav profile3.wav --device 1`, iterated at
`gpu-rig:~/rig-work/hero-iter/bloomreactor/r1..r8/`.

Final line (r8):
```
SCORE 100.0  xcorr=0.153 lag=1 mo=14.07 ratio=281.33 dsil=0.01 rhy=0.701 edge=24.10 lr2=7.12 lum=42.9 decay=0.98 strobe=4.1 flags=-
```

## Recipe

Cookbook T17 (audio-gated reaction-diffusion) as the medium, hand-authored. Studied verbatim:
`reaction/Stahlregen & bdrv + flexi + Geiss + shifter - Hypno Swirl (MashUp 38 - Coral Trance
RMX)` (the canonical unsharp-activator/blur-inhibitor loop — note its `saturate(treb_att-1)`
shader gate is DEAD in projectM because shader band uniforms are ÷100; everything here routes
through q), `fractal/Flexi + Geiss + Demon Lord - Tokamak mindblob 2-0` (channels-as-species,
quadrupole stir, comp palettization of simulation layers), plus T2/T7/T8a/T10/T24/T25 and the
gen-5 presence-director discovered in Ember Swarm.

## Architecture (director → medium → instruments → cinematographer)

- **Director (per_frame):** persistent `pv*` accumulators exported through q (q resets to the
  post-init snapshot every frame in projectM 4.1); all decays `pow(k, 30/fps)`.
  - `xpmus` (q7) *music presence* — 0.4 s EMA of `(bass+mid+treb)/3`, ≈0 silence / ≈1 music,
    capped 1.2 against the engine's post-silence loudness-AGC inflation. **The feed rate of the
    chemistry.**
  - `xpve` (q5) transient excitement above 1.02. `pvck` (q1) audio-integrated clock (T7):
    0.10 + 0.50·presence + 0.70·excitement per second — every wander path reads this clock.
  - Aderrasi adaptive latch (T8a) on `bass_att`, presence-gated → `pvpulse` (q6), a ~5-frame
    decaying beat envelope: fires nucleation storms, reaction rings, gold grading.
  - `pvtr` (q2) treb `_att` EMA × presence: the sustained nucleation drive (treb seeds
    chemistry, per the brief).
  - Spectral-tilt walker (T10, q8): rank-normalized bass-vs-treble character, slew-limited
    0.3 rad/s — steers the palette between emerald and violet phases. Loudness-invariant.
  - Two seed epicenters (q10–q13) + quadrupole stir core (q14/q15) wander on detuned
    Geiss dual-sines of the music clock — frozen drift in silence, travel with music.
- **Medium (per_pixel + warp):** per_pixel is a gentle Tokamak quadrupole stir around the
  wandering core (amplitude 0.002→0.018, presence-scaled) + presence/beat-scaled radial
  outward zoom (colonies *bloom outward* under sustained energy) + slow breathing rot.
  Warp shader (fDecay=1.0, all decay in-shader): half-texel-compensated tap; RD core
  `ec += (ec − blurmix)·(0.14 + 0.24·presence)` — the **activator itself slows in silence**;
  16% Blur1 diffusion (blobs merge, §9.6); retention `0.928 + 0.044·presence` (feed with
  music, starve back in silence) minus a Gray-Scott-style **overcrowding death**
  `−0.16·sat(lum(Blur3)·1.15 − 0.30)·presence` that hollows dense plateaus into labyrinths;
  per-channel chromatic aging `−(0.0052, 0.0016, 0.0030)` (fresh matter white → ages
  emerald/teal); **localized dither nucleation**: noise with a +0.06 growth bias injected
  only inside two Gaussian masks (σ≈0.12, aspect-corrected) around the wandering epicenters,
  amplitude `q2·(0.05 + 0.16·q6)` — colonies grow from moving seeds, NOT a uniform Turing
  carpet (the gen-3 crime); a faint global shimmer 0.0006→0.004 (music-gated, below the §9.4
  rectification threshold); 6% per-frame desaturation (channel-divergence guard); soft border
  fade; clamp 0→1.05.
- **Instruments:** two beat-fired expanding **reaction rings** (220-sample thick additive
  waves, radius 0.05→0.50 as the pulse envelope decays, organic 7/12-lobe wobble on the
  clock, white-gold and cyan) — the RD medium then digests them into concentric growth
  fronts; a 128-dot **nutrient dust** wave scattered around the epicenters (treb-driven
  alpha, 0.012 floor); two additive 32-gon **seed embers** riding the epicenters (alpha
  floors 0.055/0.048 → silence keeps two live nuclei; radius kicks on beats).
- **Cinematographer (comp):** palette discipline by construction — the colony **body is
  always pigment, never white**: density (lum) maps deep-ink → emerald `float3(.10,.72,.46)`
  / violet `float3(.44,.26,.74)` by the tilt phase, deepened 35% where the field's chemical
  age (1 − R/G, from the chromatic decay) is high; **white exists only in the thin unsharp
  fronts** `min(lum(main − Blur1), 0.6)`, which flash gold `float3(1,.76,.28)` on the beat
  envelope; Blur3 teal haze; a static deep-teal **idle reactor bed** (zero delta cost —
  silence reads as a dim living dish, not OLED blackout); filmic `1 − exp(−ec·(1.55 +
  0.50·presence + 0.35·excitement))`; quiet-passage 30% desaturation; vignette.

## Score history

| round | score | ratio | dsil | edge | change |
|---|---|---|---|---|---|
| r1 | 96.4 | 51 | 0.60 | 40.3 | initial build — striking but monochrome flow-line etching |
| r2 | 83.7 | 20 | 0.85 | 29.4 | +3-stop palette, dimmer rings, less shear, +diffusion — real Turing blobs appear but silence residual grew |
| r3 | 100.0 | 327 | 0.00 | 27.9 | **presence-scaled activator** (chemistry slows in silence), white reserved for fronts, field cap 1.05 |
| r4 | 100.0 | 350 | 0.03 | 29.6 | silence equilibrium up (retention 0.928, bigger embers), blur-keyed self-exposure |
| r5 | 100.0 | 346 | 0.03 | 29.2 | overcrowding death in warp, idle bed v1, reserved hi-stop |
| r6 | 100.0 | 321 | 0.01 | 27.5 | ✗ age-tint palette — clamped plateaus read "fresh", went ivory; kept warp desat 0.06 |
| r7 | 100.0 | 293 | 0.01 | 25.1 | **pigment-body comp** (body can never reach white) — the look lands |
| r8 | **100.0** | 281 | 0.01 | 24.1 | front-white capped (min 0.6, gain 0.70) — peak frames keep color. **FINAL** |

## Contact-sheet verdicts (r8, 640×360)

- **f0299 (warmup):** turquoise ameboid colonies with soft internal glow and crisp mint
  fronts over deep ink — living petri-dish chemistry, exactly the brief.
- **f0599:** dense colony cluster around the upper seed, thin white contour rosettes (ring
  fronts being digested), diagonal growth streamlines. Layered, asymmetric.
- **f1199 (drop, violet phase):** the tilt walker has swung the dish silver-lavender; palest
  frame of the set but coherent — reads as a hue phase of the same chemistry, and the beat
  rosette reads clearly.
- **f1499:** the hero shot — emerald circuitry: hot mint growth fronts branching through
  teal-dark medium, wave-front interference to the right, black negative space held.
- **f1799 (10 s into silence):** two dim breathing nuclei on a barely-lit deep-teal bed
  (lum 11.8). Starved back, alive, no blackout, no runaway.

## Verification

- Stage 1: 90-frame PASS, zero dirty stderr; `[Warp Shader] Successfully compiled` +
  `[Composite Shader] Successfully compiled` present every round.
- Stage 2: 1800-frame PASS; no static/black/blown/strobe flags in any round; strobe 4.1
  (threshold 30); decay 0.98 (no fading).
- Non-negotiables audited (final grep + review): no EEL `frac`/`vol`/`saturate`/`lerp`;
  `*_att` (or EMAs of it) for all geometry drivers; pv-prefixed accumulators + q export;
  shader audio via q only (band uniforms never read — they are ÷100 in projectM); half-texel
  compensation; in-shader decay with `fDecay=1.0`; integrate-don't-drive throughout
  (geometry reads only clocks, EMAs, and latched envelopes); survives silence at a dim live
  equilibrium AND lights up hard with music (music/silence delta ratio 281:1).

## Known characteristics / device notes

- Blur ladder: GetBlur1/2/3 in warp + comp → 6 blur passes/frame. Same cost class as the
  Tokamak/Hypno-Swirl masterpieces; heaviest of the gen-5 heroes so far — confirm fps on the
  armv7 Sonys (tvOS/Shield are fine per gen-4 experience).
- The long laminar "streamline highways" that build during sustained loud passages are ring
  fronts advected by the outward bloom — a signature of the piece, not an artifact.
- The 5 s digital-zero silence gap in profile3 causes the engine's loudness AGC to inflate
  bands for ~15 s after music resumes; all drives are capped (1.2) against it. On real
  program material this does not present.
- On-device confirmation on the Garage Shield still required per gate protocol §10.3.
