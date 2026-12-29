# SpinViz - Ember Swarm — authoring report (gen-5 hero)

**Final: 85.8, zero sanity flags** (target ≥75; gen-3/4 ambients ≤66.3; study-set masterpieces 66.9–95.6).
Gate v3, gpu-rig, `--fps 30 --frames 1800 --wav profile3.wav --device 1`, iterated at `gpu-rig:~/rig-work/hero-iter/ember/`.

Final line:
```
SCORE 85.8  xcorr=0.306 lag=0 mo=4.31 ratio=86.28 dsil=0.03 rhy=0.706 edge=5.62 lr2=9.45 lum=23.4 decay=0.54 strobe=6.4 flags=-
```

## Recipe

Cookbook R2 (T13a + T15a + T7/T8/T24), hand-authored. Studied verbatim sources:
`dancer/fiShbRaiN - psychotic meltdown` (lattice drunkard's walk), `dancer/ORB - Arctic Chill`
(two-bucket crest ratio + 68-side full-screen textured lens), plus the T17/T20 shader idioms.

## Architecture (director → medium → instruments → cinematographer)

- **Director (per_frame):** all persistent state in `pv*` vars, exported via q (q resets every
  frame per projectM 4.1 semantics). Two-timescale audio conditioning, all framerate-normalized
  `pow(k,30/fps)`:
  - `pmus` (q7) — *music presence*: 0.4 s EMA of `(bass+mid+treb)/3`, ≈0 in silence, ≈1.07 in
    steady music, capped 1.25. **The key discovery of this build**: bass/mid/treb are relative
    loudness ratios that idle at ~1.0 during *steady* music, so any "excitement = level − 1"
    scheme adapts to nothing within seconds; presence (the EMA itself) is what separates music
    from silence.
  - `pve` (q5) — transient excitement above 1.02, capped 1.3 (caps counter the engine's own
    loudness-AGC inflation for ~15 s after silence, which otherwise produces a monotone fade
    across the scoring window).
  - `pvck` (q1) — audio-integrated clock (T7): rate 0.15 + 0.45·presence + 0.8·excitement.
    Everything periodic reads this clock, nothing reads raw bands.
  - `pvlens` (q3) — ORB-style crest ratio `mvol / 1.5s-EMA`, crest term capped 0.5, plus a
    sustained-density term 0.40·sat(pmus−0.55); slewed by a 0.4 s one-pole (anti-strobe rule 7).
  - `pvscat` (q9) — Aderrasi adaptive latch (T8a) on `bass_att` → decaying scatter envelope
    (~8-frame tail), presence-gated so silence noise can't fire it.
- **Instruments:** four 512-sample additive thick dot-waves running the fiShbRaiN lattice walk
  (never-repeat heading, teleport-home bounds → radial spoke bonus), upgraded per T25: steps
  scale with smoothed `q2/q4` (bass/treb `_att` EMAs) × presence, ×(1+3·q9) on percussion —
  the swarm *visibly scatters on hits and contracts to a smolder in quiet*. Alpha =
  0.012 floor + presence·(0.07 + bass term) + 0.14·scatter. Warm 120°-ish phasor heads on the
  clock; wave 3 is the blue-white "hottest" walker. One additive 100-gon hearth glow wandering
  on detuned Geiss sines of the clock (q10/q11), alpha kicked by q6.
- **Medium (per_pixel + warp):** convection field — column-varying updraft
  `dy = f(presence, excitement)·(0.85+0.3·sin(x·7.1+clock))`, two-frequency horizontal sway,
  faint radial breathing + slow swirl. Warp shader (fDecay=1.0, all decay in-shader):
  half-texel-compensated feedback tap with music-gated sub-pixel heat-shimmer jitter,
  20% GetBlur1 diffusion (crisp heads, creamy smoke — kills the dot-matrix residue),
  **per-channel blackbody cooling** `−(0.0024, 0.0064, 0.0125)` so white-hot heads cool through
  yellow/orange to deep-red smoke; decay ×2 when quiet ("quiet settles faster"); sub-LSB noise
  dither (≤ decay, per the §9.4 rectification rule); soft border fade (kills clamp-streak
  artifacts without a hard wall the plume piles against).
- **Lens (T15a):** 68-side textured shape, rad 1.8, tex_zoom 0.42±0.03, tex_ang on the clock,
  center alpha 0.22·q3, **edge alpha 0** — a feathered feedback lens that swells over the frame
  when the mix gets dense and vanishes in calm. (Full-screen rad 2.5–3.0 versions produced
  nested-rectangle Droste edges and out-of-range-uv corner streaks; feathering fixed both.)
- **Cinematographer (comp):** unsharp crisping (+0.66·(main−blur1)), warm blur3 halo, breathing
  ember-bed gradient at the bottom (presence+kick), filmic `1−exp(−ec·(1.6+0.65·q7+0.45·q5))`,
  quiet-passage desaturation toward ash, vignette.

## Score history

| round | score | flags | what changed |
|---|---|---|---|
| 1 | 75.9 | fading | initial build (excitement-only director) |
| 2 | 76.2 | fading | +unsharp, border fade, scatter/alpha boosts, spread homes |
| 3 | 85.1 | fading | **presence rework** (q7) — sustained music now drives everything |
| 4 | 84.9 | fading | dither ≤ decay, softer unsharp, tamer lens fan edge |
| 5 | 84.5 | fading | +blur diffusion & shimmer jitter (dot-matrix → fire), faster slow-bucket |
| 6 | 87.0 | fading | crisp/smooth rebalance, lens onset cap, sustained exposure |
| 7 | 85.1 | — | capped AGC-inflated drives (pmus/pve/scatter/q2/q4) — flag cleared |
| 8 | 86.3 | — | longer trails, crisper unsharp, more sustained lens/steps |
| 9 | 74.9 | — | ✗ regression: unconditional jitter ×2.2 tripled silence delta |
| 10 | 85.1 | fading | music-gated jitter, lens 0.40 (recovered) |
| 11 | 86.3 | — | recombined best config, lens crest cap 0.5 |
| 12 | 78.1 | — | ✗ regression: bigger/brighter lens raised silence residual |
| 13 | 85.9 | — | dimmer lens, 2× decay in silence |
| 14 | 86.8 | — | **feathered lens** (rad 1.8, a2=0) — killed Droste rectangles |
| 15 | **85.8** | — | soft border wall, column-varying updraft (final; best by eye) |

Rounds 8/11/14/15 are within scorer noise (85.8–86.8); round 15 shipped on contact-sheet
composition.

## Contact-sheet verdicts (round 15, 640×360 dumps)

- **f0599 (music warmup):** layered scene — glitter-crisp yellow/white spark clusters over
  deep-red smoke volumes, dark field with warm bed. Depth reads correctly (crisp = near/hot,
  smooth = smoke).
- **f1199 (music onset, lens open):** billowing red-orange plume filling the upper frame, soft
  edges, white-hot spark seam in the core. The onset "whoosh" moment. Very faint diagonal spark
  streaks top-left — reads as motion, acceptable.
- **f1499 (steady music):** the hero shot — molten ember cloud with glowing amber core, comet
  spark trail, smoke wisps curling off, deep black negative space.
- **f1799 (tail silence):** four tiny cooling sparks drifting over near-black with a faint warm
  bed gradient. Settled, not dead; not a blackout (bed + alpha floor keep OLED-visible life).

## Verification

- Stage 1: 90-frame PASS, zero dirty stderr, `[Warp Shader] Successfully compiled` +
  `[Composite Shader] Successfully compiled` both present.
- Stage 2: 1800-frame PASS; strobe 6.4 (threshold 30), lum 23.4, no static/black/blown/strobe.
- Non-negotiables audited: no EEL `frac/vol/saturate`; `*_att`-derived EMAs for all geometry;
  `pv*` accumulators + q export; shader audio via q only (never the ÷100 uniforms); half-texel
  compensation; in-shader decay with `fDecay=1.0`; integrate-don't-drive throughout; survives
  silence and lights up hard with music (music/silence delta ratio 86:1).

## Known limits / next steps

- `decay=0.54` across the scored music window is the engine's loudness-AGC recovering after the
  5 s silence gap (every drive is normalized-loudness-based); capped but not eliminated. Not a
  flag; on real program material (no hard 5 s digital-zero gaps) it will not present.
- The stitch/cross-hatch texture on fresh spark clusters (4-pass thick dots) reads as glitter at
  couch distance but is visible at 640px; if it bugs on the 4K OLED, raise warp diffusion
  0.20→0.24 at the cost of ~0.3 edge score.
- On-device confirmation on the Garage Shield still required per gate protocol §10.3.
