# SpinViz - Peak Crest — authoring report (gen-5 hero)

Hand-authored 2026-08-31 against gate v3 (`gpu-rig:~/rig-work`, profile3.wav, 1800f @30fps,
device 1). Iteration artifacts: `gpu-rig:~/rig-work/hero-iter/peakcrest/r1..r8/` (+ a detector
probe run, `Probe.milk` / `probe-stats.tsv`).

The maximum-reactivity statement: Krash/martin **peak-crest beat detection (T8c)** driving
martin's **beat-gated feedback simulation (T8d)** — when the tempo lock is confident, the
feedback medium advances ONLY on the learned beat grid (`ret = go*advected + (1-go)*frozen`),
so the image literally ratchets in rhythm. Studied verbatim from
`dancer/EoS - glowsticks v2 05 and proton lights (+Krash's beat code) (2).milk`,
`dancer/martin - elusive impressions mix2.milk` (the `go`-gate + tempo confidence + comp
max-composite), and `dancer/martin - another kind of groove.milk` (odometer, slewed detents).

## Score history

| round | score | flags | lum | mo | ratio | dsil | xcorr | rhy | edge | strobe | change |
|---|---|---|---|---|---|---|---|---|---|---|---|
| r1 | 86.7 | — | 208.9 | 29.9 | 3.4 | 8.86 | 0.08 | 0.09 | 28.3 | 3.1 | v1 — white blowout, unsharp divergence, rainbow confetti |
| probe | — | — | — | — | — | — | — | — | — | — | comp renders q2/q16/q6: beats fire (IOI≈29f, half-time 124BPM + jitter); **conf never engages at martin's 0.015** |
| r2 | 100.0 | — | 91.4 | 37.5 | 91 | 0.41 | 0.10 | 0.17 | 44.4 | 4.9 | conf→0.045, desat+clamp+drain, exposure /1.7, alphas down, trail clock gated by music energy |
| r3 | 100.0 | — | 79.4 | 37.7 | 425 | 0.09 | 0.10 | 0.23 | 45.1 | 5.7 | chromatic drain (blue lingers), cyan/gold nucleation split, per-tap warm/cool tints, harder tick commits |
| r4 | 100.0 | — | 80.6 | 39.6 | 444 | 0.09 | 0.10 | 0.22 | 45.8 | 5.8 | instruments deposit on the beat grid (tick-env alpha), cooler grade, deeper vignette |
| r5 | 58.6 | — | 187.1 | 4.4 | 9.4 | 0.46 | 0.06 | 0.17 | 4.7 | 1.8 | additive blur-fog feed = energy creation → bright haze, edges destroyed (reverted) |
| r6 | 100.0 | — | 70.0 | 27.7 | 553 | 0.03 | 0.16 | **0.44** | 32.1 | 11.2 | fog as **conservative tinted diffusion lerp** + unsharp 0.14; filled crystal-facet bursts |
| r7 | 100.0 | — | 70.1 | 27.5 | 551 | 0.01 | 0.16 | 0.44 | 31.8 | 11.3 | trail high-freq wiggle halved, sat floor 0.25, ember up |
| r8 | 100.0 | — | 70.3 | 27.7 | 554 | 0.05 | 0.16 | 0.44 | 31.7 | 11.3 | silence ember blooms into breathing rosette (rad/alpha scale with 1−energy) — **FINAL** |

Reference bands: 28 gen-3/4 ambients ≤ 66.3; study-set masterpieces 66.9–95.6. Target ≥ 75.
Final: **100.0, zero sanity flags**. Music/silence delta ratio 554 (largest of the hero set),
beat-period autocorr 0.444 — the freeze-and-ratchet is measurably ON the grid.

## Architecture (director → medium → instruments → cinematographer)

**Director (per_frame; all persistent state in `pv_*` vars, q's assigned last):**
- **Krash peak-crest detector (T8c)** verbatim-adapted: `volume=0.3*(bass+mid)`, fires when
  loud AND `bass_att` within 5% of its decaying peak AND past a tempo-scaled refractory;
  learned inter-onset interval `pv_br` (probe: locks ~0.97 s = half-time of the 124 BPM
  profile). NB the corpus original's `att` is a dead var (=0) — reproduced deliberately.
- **martin tempo layer (T8d)**: octave-tolerant deviation → confidence EMA `pv_sdev`
  (threshold loosened 0.015 → 0.045 — the probe showed martin's value never engages on this
  detector's jitter), and a gap-surviving 8th-of-learned-IOI tick (`pv_trel`, = the true
  124 BPM quarter grid). Beat + tick envelopes (`pow(.78/.72, 30/fps)` decays).
- **Commit gate**: `go = 1 − conf*(1−tick)` — confident music advances the medium only on
  tick frames; unconfident music drifts continuously at medium rate; silence drifts at a tiny
  floor rate. Zoom/rot step sizes composed the same way (bonus-not-gate, T24.3).
- Spectral-tilt walker (T10) sets spin direction+palette; martin base-4 beat odometer steps
  the kaleidoscope fold order and roll, always S-curve-slewed (cascaded one-poles);
  Krash beat-parity flip reverses the trail clock every 2nd beat. Energy gate `pv_en` is
  bass-weighted (mid/treb idle at ~1.0 — §9.3). No geometry ever reads a raw band.

**Medium (per_pixel + warp):** radial zoom `1 + stepz*(0.55+0.85*rad)` with counter-rotating
core `rot = stepr*(1 − 1.4*rad²)`. Warp shader, both branches half-texel-compensated
(`uv_orig` carries the same +texelOffset — verified in PresetWarpVertexShaderGlsl330.vert):
advected branch = conservative cool-tinted diffusion lerp toward Blur1 (fog with net loss),
unsharp activator ×0.14 (crisp crests), 2.5%/frame desaturation (anti-confetti, T17),
chromatic drain `*float3(.945,.948,.954)` (blue lingers → cold depths) minus an
energy-adaptive linear subtraction, clamp 1.4; beat/treble-gated sparse nucleation whose
color walks gold↔ice-cyan with the spectral tilt. Frozen branch = `*0.978 − 0.002`.
`fDecay=1.0`; all audio q-routed (shader band uniforms are ÷100, never used).

**Instruments (deposit ON the grid — alpha × tick envelope when confident):** spectrum crest
ridge (512-bin, cascaded per-point smoothing, gold, stamps a skyline snapshot each tick);
two retarded-time Lissajous trails (T12, 300 pts, cyan/warm parity interleave, clock flips
on alternate beats); 5 hexagonal crest facets — filled translucent + bright border — that
re-roll position via per-instance megabuf sample-and-hold on each beat and expand as the
beat envelope decays; a textured Droste tile (tex_zoom 1.28) stamping a rotated recursive
copy on each tick; a steel-blue center ember whose radius/alpha bloom as energy falls
(silence rosette). Motion vectors flash on beats (Hyperspace idiom).

**Cinematographer (comp):** 4-tap max-composite kaleidoscope (elusive impressions idiom) —
fold order = slewed odometer, roll = slewed beat accumulator, odd taps flash-zoom on the
beat envelope, copies breathe in antiphase with the tick, warm/cool per-tap tints (gold vs
blue-glass separation at fold overlaps); gentle barrel, filmic `1−exp`, per-channel gamma
(electrum highs / abyssal lows), energy-keyed saturation (floor 0.25 — silence is cold
steel mono), radial vignette.

## Contact-sheet verdicts (r8)

- f0299/f1499 (music): interlocking translucent hex crest-plates — blue glass and gold —
  with etched circuit detail inside the facets, violet-blue core glow. The money shots;
  reads as a crystalline cathedral that rebuilds itself every beat.
- f1199: fewer, larger glass hexagons drifting over black — the sparse scene between
  odometer detents; composition holds.
- f0899 (warmup end): dense warm filament nest with hex wireframes — busiest state, still
  coherent, no blowout.
- f1799 (10 s into silence): soft breathing blue quatrefoil rosette on black, faint petal
  arcs from the drift — alive, calm, near-mono. No blackout glyph, no runaway.

## Known characteristics / device notes

- Blur ladder: Blur1 only (2 passes). Warp = 2 main taps + 1 blur + 1 noise; comp = 4 main
  taps, no blur — cheap for tvOS/ATV.
- The freeze-ratchet is fps-quantized by design (ticks land on frames); at 60 fps the grid
  is finer so commits are ~2× as frequent per the same learned tempo — steps stay on-beat
  because the tick generator is fps-normalized (`pv_trel += 2/(fps*pv_br)`).
- Krash's detector tends to lock half-time on four-on-the-floor material (probe IOI ≈ 2
  beats); the ×2 tick restores the true beat grid. On loose material conf drops below 0.045
  and the preset gracefully degrades to continuous flow — no freeze artifacts.
- Silence delta is intentionally tiny (0.05); silence look is the ember rosette + slow
  drift. Cold-start in silence reaches the dim equilibrium in a few seconds.
- lr2 = 51 (strong per-beat brightness dynamics) with strobe metric 11.3 — well under the
  30 flag threshold; the pulse is the identity, not flicker.
