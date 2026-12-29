# SpinViz - Ghost Fluid — authoring report (gen-5 hero, dossier #10)

**Final: 84.8, zero sanity flags** (target ≥75; gen-3/4 ambients ≤66.3; study-set masterpieces 66.9–95.6).
Gate v3, gpu-rig, `--fps 30 --frames 1800 --wav profile3.wav --device 1`, iterated at
`gpu-rig:~/rig-work/hero-iter/ghost-fluid/` (r1..r9 + final).

Final certification (the shipped file, re-run end-to-end):
```
stage1: PASS lum=80.10, zero dirty stderr, warp+comp "Successfully compiled"
SCORE 84.8  xcorr=0.243 lag=1 mo=4.50 ratio=65.22 dsil=0.07 rhy=0.812 edge=7.45 lr2=5.94 lum=62.3 decay=0.80 strobe=2.1 flags=-
```
Run-to-run check: the identical file scored 84.8 twice (r8: ratio 78.9 / edge 6.1; final: ratio 65.2 / edge 7.5)
— the composite is stable even where individual features wander with audio-ring alignment.

## Recipe

Dossier #10 (Pipeline 2, "the memory piece"), hand-authored: **the warp mesh IS a
semi-Lagrangian advector** (Stam 1999). Cookbook T7/T8a/T17/T19/T24/T25 + the Ember Swarm
presence-director and the Silk Ribbon dither/subtraction calibrations.

## Architecture (director → medium → instruments → cinematographer)

- **Header:** `MILKDROP_PRESET_VERSION=201`, `PSVERSION_WARP/COMP=2`, `fDecay=1.0`
  (0.9375-clamp trap avoided — ALL dissipation lives in the warp shader), `zoom=1, warp=0`,
  passthrough-plus warp always present (comp-requires-warp landmine).

- **Director (per_frame; all persistent state in `pv*`, q assigned last):** Ember-style
  two-timescale conditioning, framerate-normalized `pow(k,30/fps)`: `pmus` (q7) music
  presence (0.4 s EMA of `(bass+mid+treb)/3`, ≈0 silence / ≈1.07 music, capped 1.25 vs the
  engine loudness-AGC), `pve` (q5) transient excess capped 1.3, `pvck` (q1)
  audio-integrated clock, Aderrasi adaptive latch on `bass_att` → `pvpuff` (q9) decaying
  injection envelope (0.80^ per 30 fps frame), `pvray` (q3) slewed god-ray exposure,
  q6 bass-excess buoyancy (presence-gated), q8 quietness, q10–q13 two emitters wandering on
  detuned Geiss dual-sines of the clock, q14/q15 god-light position (very slow wall-time
  drift near the comp top), q16 hue phase (slow: 1–2 adjacent hues at a time).

- **Medium (per_pixel = the advector):** divergence-free curl flow from an analytic stream
  function — three plane-wave ψ terms (k = 2.3 gyre / 6.4 / 10.7), each contributing
  `dx += a·uy·cos(arg)`, `dy −= a·ux·cos(arg)` — exactly incompressible by construction
  (Bridson). Small-scale amplitudes ride presence + excitement (laminar↔turbulent onset
  rides the music); buoyancy `dy −= (0.0007 + 0.0030·q6)` lifts smoke on bass. Whole field
  × motion gate `0.06 + 0.94·q7` — the flow nearly freezes in silence.

- **Warp shader (the smoke solver):** half-texel-compensated feedback tap, displaced by a
  **three-octave texel-mapped noise_mq detail field** (0.05 billow / 0.16 curl / 0.42
  filament — the Perlin–Neyret small-scales idea; sampled at the *warped* uv so the detail
  field itself is advected by the large flow) + per-pixel sub-texel temporal jitter
  (noise_lq at rand_frame, music-gated — breaks resampling terracing and the 8-bit stall).
  Unsharp activator `+0.26·max(c − blur1 − 0.002, 0)·q7` (crisp filaments when loud),
  diffusion `lerp(c, GetBlur1, 0.06 + 0.16·q8)` (soft veils when quiet), soft highlight
  knee `−0.14·max(c − 0.82, 0)`, and the mass balance that made the piece work:
  **retention is exactly 1.0 at silence** (`×(1 − q7·(0.0045 + 0.016·sat((lum(blur1)−0.30)·1.7)))`
  − `(0.0001 + 0.0017·q7)`) — dense smoke dissipates faster than thin wisps, so the field
  self-limits during loud passages while ~15–20 s of thin-smoke history survives; in
  silence the ghost freezes almost exactly (dsil 0.04–0.07). Sub-LSB dither
  `0.0003 + 0.0009·q7` ≤ subtraction (§9.4 rectification rule). Soft border fade.

- **Instruments:** three additive 100-gon puff emitters (two orbiting on the clock, one
  mid-field) — radius `0.055..0.07 + 0.15..0.20·q9 + buoyancy`, alpha almost entirely
  beat-driven (`q7·(0.010..0.014 + 0.46..0.62·q9)`, tiny floors — per-frame injection
  floors were the r6 whiteout), hues from a 120° phasor on q16 (emitters offset ±2.1/2.6 —
  adjacent-hue plumes that fold into each other). Custom wave 0: raw PCM as thick additive
  dots pinned low (cascaded-smoothed `value1`), seeding a smoke floor the buoyancy lifts.

- **Cinematographer (comp):** unsharp crisping (+0.34, 0.003 dead-zone), then **Kenny
  Mitchell god rays** — 8 unrolled `sampler_main` taps marching toward (q14,q15) with 0.85^
  weights, warm-white tint, exposure `0.68·q3` (zero in silence); teal-shadow /
  amber-highlight grade split on luminance; filmic `1 − exp(−c·(1.05 + 0.75·q3 + 0.28·q5))`;
  quiet desaturation; music-gated triangular dither; vignette.

## Score history

| round | score | flags | ratio | dsil | edge | lum | what changed |
|---|---|---|---|---|---|---|---|
| r1 | 56.2 | — | 5.4 | 0.30 | 5.1 | 95 | v1: right bones, but unconditional comp dither 0.007 = silence-delta floor; over-bright |
| r2 | 79.1 | — | 39.0 | 0.08 | 7.2 | 83 | **decay polarity inverted** (freeze silence, dissipate in music), dither gated — the big jump |
| r3 | 76.7 | — | 51.0 | 0.05 | 3.9 | 41 | texel-mapped noise 0.05 — killed the crunch but went glossy-liquid, lost edge |
| r4 | 74.2 | — | 41.0 | 0.05 | 3.8 | 26 | two-octave detail — real curls, too sparse |
| r5 | 69.9 | — | 25.8 | 0.09 | 3.8 | 54 | more mass/memory — accumulation cost ratio; learned: edge (w=0.34) + arch (w=0.55) dominate, lr2 w=0 |
| r6 | 75.9 | — | 30.2 | 0.13 | 6.6 | 79 | third octave + retention 1.0-at-silence — edge back but beige whiteout (injection floors pumping) |
| r7 | 81.0 | — | 57.3 | 0.07 | 5.7 | 64 | beat-dominated injection, brightness-dependent dissipation, temporal jitter — the look lands |
| r8 | **84.8** | — | 78.9 | 0.04 | 6.1 | 54 | lower knee 0.82, n3 up, unsharp 0.26, exposure trim — **FINAL** |
| r9 | 81.5 | — | 58.4 | 0.07 | 5.9 | 60 | ✗ anti-comb attempt (faster n1 drift, +diffusion) regressed; reverted |

## Contact-sheet verdicts (final run, 640×360)

- **f0599 (music warmup):** magenta/teal/gold turbulent plume — crisp billowing filaments
  folding into each other, god-ray streaks raking lower-left, gray smoke wisps trailing
  off the plume, deep black negative space. The dossier shot.
- **f1199 (post-silence onset):** a dense gray-white smoke bank filling the lower frame
  with green/teal folded veins and a blown light shaft — the "room full of smoke" moment;
  the bright core is the god-light burning through, not a flat clip.
- **f1499 (steady music):** the 20-second integral on screen — pastel folded smoke history
  (teal/rose/amber marbling) with a dark fresh-smoke arm cutting across it and rays from
  the top corner. Genuine temporal memory: everything visible was painted by earlier beats.
- **f1799 (5 s into tail silence):** one dim violet-sage wisp frozen on black — the ghost.
  Settled, alive, zero runaway; silence keeps the last shape almost exactly (retention 1.0
  + 0.0001 subtraction ≈ minutes-long fade on device idle).

Known cosmetic limit: dim gray wisp regions carry a faint periodic "comb" ribbing
(bilinear feedback-resampling accordion on the PCM floor seed). r9's fix attempt cost 3.3
score points without removing it; at couch distance it reads as ribbed smoke texture.
First knob if it bugs on the 4K OLED: `wave_0_per_point5` alpha, second: warp diffusion
0.06 → 0.075 (costs ~edge).

## Verification / non-negotiables audit

- Stage 1: 90-frame PASS (lum 80.1), zero dirty stderr, `[Warp Shader] Successfully
  compiled` + `[Composite Shader] Successfully compiled` present.
- Stage 2: 1800-frame PASS, no static/black/blown/strobe flags (strobe 2.1 vs threshold 30).
- No EEL `frac`/`vol`/`saturate`/`clamp`/`lerp` (min/max/floor/if only); `(bass+mid+treb)/3`
  hand-rolled; all geometry drives from `*_att`-derived EMAs; persistent state in `pv*`
  user vars exported via q (q1–q32 reset every frame per projectM 4.1); shader audio ONLY
  via q (÷100 uniforms unused); half-texel compensation in the feedback tap; `fDecay=1.0`
  with in-shader decay; integrate-don't-drive throughout (clock/latch/EMAs — no raw band
  touches a position); silence survival with near-zero delta AND music/silence ratio 65–79.
- Clock wrap-guards `below(pv,30000)`; shader locals all `gf_`-prefixed (macro-shadowing
  landmine); no code after the final shader brace; contiguous code-line numbering.
- Cost: warp 4 tex2D + 1 GetBlur1; comp 10 tex2D + 1 GetBlur1; blur ladder level 1 only
  (2 passes). Shipped-ink-preset cost class → runs-full on BRAVIA per the dossier budget.
- Still required per gate protocol §10.3: on-device confirmation on the Garage Shield
  (192.168.1.23) before ship; author-eye pass on the tvOS 4K OLED.
