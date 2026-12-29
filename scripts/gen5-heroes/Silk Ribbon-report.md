# SpinViz - Silk Ribbon — authoring report (gen-5 hero, R5)

Hand-authored 2026-08-31 against gate v3 (`gpu-rig:~/rig-work`, profile3.wav, 1800f @30fps,
device 1). Iteration artifacts: `gpu-rig:~/rig-work/hero-iter/silkribbon/r1..r8/`.

## Score history

| round | score | flags | lum | mo (d_mus) | ratio | dsil | xcorr | rhy | edge | strobe | change |
|---|---|---|---|---|---|---|---|---|---|---|---|
| r1 | 64.8 | — | 11.5 | 3.20 | 18.3 | 0.18 | 0.27 | 0.47 | 3.1 | 3.2 | v1 — right bones, too dim/sparse |
| r2 | 64.6 | — | 77.5 | 9.14 | 4.0 | 2.27 | 0.42 | 0.64 | 10.7 | 16.0 | over-retained → rainbow-soup wallpaper; unconditional swirl killed ratio |
| r3 | 85.9 | — | 22.0 | 4.73 | 94.6 | 0.05 | 0.25 | 0.49 | 5.6 | 4.8 | energy-gated medium, slow hue clock, retention back down — the look lands |
| r4 | 83.2 | — | 25.8 | 5.76 | 64.4 | 0.09 | 0.22 | 0.50 | 6.7 | 5.5 | +sequin orbit beads, +specular spine; silence floors raised (cost > gain) |
| r5 | 85.1 | — | 28.3 | 6.08 | 73.9 | 0.08 | 0.22 | 0.51 | 7.1 | 5.8 | silence floors mostly reverted, braid tightened, emboss up |
| r6 | 87.3 | — | 26.6 | 6.07 | 92.3 | 0.07 | 0.19 | 0.48 | 7.2 | 5.3 | clock floor 0.002, tighter splay/orbit, exposure up |
| r7 | 92.1 | — | 31.6 | 8.33 | 116.1 | 0.07 | 0.16 | 0.49 | 10.1 | 5.9 | comp unsharp 0.45 + faster travel — score peak, but look turned chrome-white; additive glint stamped white "pearl chains" |
| r8 | 90.1 | — | 21.7 | 6.21 | 124.3 | 0.05 | 0.13 | 0.48 | 7.5 | 4.0 | beauty rebalance: unsharp 0.28, emboss 3.0, tiny tinted glint, subtler lens, dither 0.0012 — **FINAL** |

Reference bands: 28 gen-3/4 ambients ≤ 66.3; study-set masterpieces 66.9–95.6. Target ≥ 75.
Final: **90.1, zero sanity flags** (no static/black/blown/strobe), music/silence delta ratio
124 (dsil 0.05 — silence nearly frozen), on-beat (lag 0, rhythm autocorr 0.48).
r7 scored 1.9 higher but was visually worse (chrome rims, gray pearl chains); r8 ships.

## Architecture (director → medium → instruments → cinematographer)

**Recipe R5 (cookbook Part V): retarded-time waveform trail (T12) + cascaded per-point
smoothing (T13) + lens riding the trail head (T15c).** One subject, deep feedback,
jewel palette.

**Director (per_frame; all persistent state in `pv_*` vars, exported through q, assigned
last):**
- Krash/martin peak-crest beat detector with learned tempo (T8c, corrected for projectM:
  no `vol`/`att` builtins — `volsum = 0.3*(bass+mid+treb)` computed by hand). Every other
  beat flips `pv_mode` → `flip = ±1` (q2): **the ribbon's time direction reverses every
  other beat**, and the head-bright alpha flips with it (glowsticks idiom) so the bright
  end is always the leading end.
- `pv_mt` — the master clock: `+= (0.002 + 0.095*drive2)*flip*(30/fps)`. `drive2` is a
  squared, bass-weighted, EMA'd energy *excess* (`bass_att*0.6+mid_att*0.25+treb_att*0.15`
  minus a 0.42 floor — mid/treb idle near 1.0 per authoring-ref §9.3, so the floor is what
  makes silence actually freeze). Music changes the *speed* of the phase, never a position
  (T7/T25); the 0.002 drift floor keeps a slow idle crawl.
- `pv_th/pv_p` — Aderrasi adaptive bass latch (T8a) → decaying punch envelope (q4): glint
  flash, lens swell, comp exposure/bloom.
- `pv_hu` — hue clock, deliberately slow (`0.03 + 0.16*drive2` per second) so the trail
  holds 1–2 adjacent jewel tones at a time instead of a rainbow (the r2 lesson).
- `pv_bm` — loudness-invariant spectral-tilt walker (T10): bass-heavy music swirls the
  medium one way, treble-heavy the other, read through `sin` (bounded), exported as q9.
- `q13 = min(drive2*1.4, 1)` — the **medium motion gate**: the entire per_pixel flow field
  (zoom breathing, differential rotation, drift) multiplies by it, so the feedback swirls
  with music and freezes in silence. This single gate is worth ~20 score points (r2 vs r3).

**Medium (per_pixel + warp):** per_pixel: radius-phased zoom breathing
`(0.003 + 0.006*sin(rad*3.2 − q10*0.9))*q13`, counter-rotating-core differential rotation
`(0.018 + 0.055*q9)*(1 − 1.8*rad²)*q13`, tiny wandering dx/dy; cx/cy wander on detuned
dual sines over the non-flipping walk clock. Warp shader: half-texel-compensated feedback
(§9.5), **per-channel chromatic zoom** (T18a — R samples at ×1.0022, B at ×0.9976, so
white silk strokes shed sapphire-outward / ruby-inward fringes as they age), retention
`crisp*0.9685 + GetBlur1*0.0185` with linear subtraction 0.0026 (decay strictly dominates,
`fDecay=1.0` per the 0.9375-clamp landmine), sub-LSB noise dither 0.0012 keeps the long
fade honest without speckle (§9.4/9.8).

**Instruments (3 waves + 2 shapes, all evaluating the SAME world-line):** the subject is
an FM Lissajous knot `f(tm)` (three incommensurate rates, each phase-modulated by a slower
sine — never repeats), evaluated at retarded time `tm = q1 − sample*1.10` and perspective-
projected (`zp+2`, divide). Wave0: main ribbon — parity-register (`fl`) interleaved
two-strand braid splaying toward the tail, strand colors from two 120°-phasor triads
offset 60°, PCM riding the ribbon through the alien-complex-00 cascaded smoother
(`tt3→tt2→tt1→dd`) as a scale breath. Wave1: second sheared layer at `tm+0.13`, mirrored,
phasor offset. Wave2: additive sequin dots orbiting the world-line
(`+0.022*sin(tm*7.3)`), dash-gated `above(sin(tm*30*t8),0)` with t8 ∈ {1..3} stepped by
the hue clock, treble-accented (q11). Wave3: crisp near-white specular spine on the exact
world-line, alpha³ head-weighted. Shape0: textured feedback lens riding the trail head
(crystal-palace idiom — per_frame duplicates the kinematics at `tm = q1`), tex_zoom 0.85,
breathes with energy and punch; its repeated stamps read as glass dew-drops strung along
the silk. Shape1: small phasor-tinted additive glint firing on the bass latch. All wave
alphas carry a 0.12 floor times `min(q3,1)` slow energy — silence keeps a faint frozen
thread (no blackout), music lights the full ribbon.

**Cinematographer (comp, display-only):** directional chromatic emboss (dark tides — warm
horizontal / cool vertical blur gradients ×3.0) gives the silk metallic relief;
display-path unsharp `+(col − GetBlur1)*0.28` (crisp threads, zero feedback risk);
punch-keyed cool bloom; aspect-corrected vignette; filmic `1 − exp(−col*(2.15+0.8*q4))`;
jewel grade `lerp(steel-blue mono, pow(col,(1.25,1.35,0.92))*1.12, sat(0.25+q3*1.1))` —
quiet passages are moonlit steel, drops bloom into gemstone.

## Contact-sheet verdicts (r8)

- f0599 (warmup music): swan-neck sapphire/cyan ribbon, red-fringed silk folds below,
  faint green history arcs right — one subject, deep black negative space. Keeper.
- f1199 (drop): emerald/gold double arc with a string of glass dew-drops along the upper
  silk; braid texture visible in the band. Busiest frame, still coherent.
- f1499: the money shot — indigo figure-8 vortex with a white-gold specular spine cutting
  the diagonal, violet fringes, beads glinting inside the loop.
- f1799 (5 s into silence): near-black with a single dim lavender thread and one dew-drop
  — calm, alive, zero runaway. Long-silence equilibrium is the frozen faint thread + lens.

## Known characteristics / device notes

- Blur ladder: Blur1 + Blur2 (4 passes). Comp: 1 tex2D + 6 GetBlur; warp: 3 tex2D +
  1 GetBlur1 + 1 noise — light for tvOS/ATV.
- Direction-flip behavior: on every other detected beat the trail clock reverses; the
  ribbon retraces itself with the bright head swapping ends — the signature move. In
  beatless ambient material the peak-crest detector fires rarely, so the ribbon just
  flows one way (correct fallback).
- Per-frame swirl velocities are per-frame (standard MilkDrop semantics) — at 60 fps the
  medium swirls ~2× the 30 fps gate rate; the clock/odometer itself is fps-normalized.
- decay metric 0.70 (luminance settles after the 30 s warmup charge) — by design.
- The white "pearl" stamps are the textured lens riding the head; alpha tuned (0.15+0.18e)
  so they read as dew on silk. If they annoy on the 4K OLED, first knob is
  `shape_0_per_frame12` alpha, second is `shapecode_0_tex_zoom` (0.85 → 1.0 = subtler).
- No raw band ever touches geometry; shader audio arrives only via q (uniforms are ÷100
  and unused). EEL is frac()/saturate()/vol()-free; all persistent accumulators pv_*.
