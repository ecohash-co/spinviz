# SpinViz - Ninefold Bloom — authoring report

Gen-5 hero, recipe **R3** (angular-lobe kaleidoscope). Hand-authored, 6 gate rounds on
`gpu-rig:~/rig-work/hero-iter/ninefold/` (gate v3, profile3.wav, 1800f @30fps, device 1).

## Final: **94.9, zero sanity flags** (target ≥75; study-set ceiling: blame gravity 95.6, Hyperspace nossa 89.7)

| round | score | flags | ratio | dsil | edge | strobe | lum | what changed |
|---|---|---|---|---|---|---|---|---|
| r1 | 82.0 | — | 8.6 | 4.71 | 37.4 | 27.9 | 152 | first cut — washed-out pastel doily, strobe near limit |
| r2 | 81.6 | — | 8.6 | 4.59 | 39.8 | 13.2 | 74 | darker medium, palette discipline, local (not global) beat flash |
| r3 | 78.2 | — | 8.7 | 3.93 | 33.6 | 14.8 | 88 | silence floors slashed — didn't help dsil, dimming cost edge/motion |
| r4 | 90.9 | — | 33.0 | 1.22 | 40.0 | 14.2 | 98 | **the unlock**: music-gated chromatic channel crawl + restored brightness |
| r5 | 94.9 | — | 44.6 | 0.95 | 43.5 | 13.1 | 82 | brightness-proportional decay (`-0.045*q12*lum(blur1)`) — hot regions self-limit, filigree survives |
| r6 | 94.9 | — | 44.4 | 0.96 | 43.4 | 13.1 | 82 | bDarkenCenter=1 + mild outer attenuation (cosmetic, kept) |

Steady state (r6): silence lum 18–23 / delta ~1.0 (graceful coast, never black); music lum 82
(p5–p95: 55–113) / delta 42 — a ~44× reactivity swing with strobe at 13 (limit 30).

## Architecture (director → medium → instruments → cinematographer)

**Director (per_frame).** Clamped-dt integrators (T6). Music-excess driver
`ex = min(max(loud−0.4, 0), 2.5)` — empirically probed on this rig: in profile3's digital
silence the *_att bands read **0.0** (not the ~1.0 idle documented from device mic noise), so
`ex` is exactly zero in silence and everything gated on it freezes. Aderrasi adaptive latch
(T8a) on `bass_att`, gated `above(loud, 0.5)`; beat odometer steps a 4-state fold-order
sequence **{9, 6, 12, 5} every 8 beats, committed on the fired frame** (symmetry changes land
exactly on beats); a 32-beat scene counter flips spin direction. Beat envelope
`pvenv = max(pvenv*dec_fast, fired)`. Spin/hue/wobble are audio-integrated clocks (T7) with
tiny drift floors (0.012–0.025 rad/s) so silence coasts instead of stopping dead. All state in
persistent `pv*` vars, exported through q1–q12 (q-vars reset per frame in projectM).

**Medium (per_pixel + warp).** Shifter-yak angular-lobe field (T4): `zoom = 1.002 +
0.09*(0.5+0.5*sin((ang+q1)*N))*q2` with `q2 = pow(1+min(ex,1.2),2)−1` (zero at silence →
neutral field), counter-rotating core via `rot = −0.012*sin((ang+q1)*N+0.7)*(1−3*rad²)*(0.12+q2)`.
Warp shader owns decay (fDecay=1.0, the <0.9999→0.9375 clamp landmine): half-texel-compensated
sample, **music-gated per-channel chromatic zoom** (T18a — green/blue sampled at 0.9975/0.9945
zoom ×q12; ungated this was a permanent 4.6-delta silence churn, the single biggest score
leak), unsharp crispening `+(col−GetBlur1)*(0.10+0.16*q12)`, 7% desat guard, and
`ret = col*(0.960 − 0.045*q12*lum(blur1)) − 0.007` — brightness-proportional retention so loud
passages can't wash the frame to white.

**Instruments (waves/shapes).** Wave 0: 512-sample spectrum ring whose radius carries a
`sin((ang+q1)*N)` petal envelope locked to the fold order — the FFT literally shapes the
petals; alpha = 0.06 pilot floor + smoothed/instant excess. Waves 1/2: counter-rotating
retarded-time comets (T12, `tm = ±q1·k − sample·0.8`) tracing N-petal rose curves, squared
head-bright fade. Shape 0: additive 32-gon center bloom, `a = 0.55*env²` (beats bloom the
core). Shape 1: textured hexagon (T15), tex_zoom 0.72, counter-rotating — recursive
self-similar depth. All colors are 120°-phasor triads on the hue clock with *small* phase
spreads (the r1→r2 lesson: full-rainbow spreads read as mush; one dominant slowly-cycling hue
reads as a palette).

**Cinematographer (comp).** True polar mirror-fold kaleidoscope at order N=q3 (snaps on
beats), spinning at `q1*0.6`, plus a second half-wedge tap at 1.12× radius max-composited for
depth; Eo.S. seamless mirror fold (T21) as the outer wrap; beat barrel-breathing
`u0 /= 1+0.18*env*rr`; a ring-shaped pilot glow at rr≈0.24 (display-only — keeps silence from
ever reading black without feeding back); filmic `1−exp(−ret*(1.5+0.5*env))`; moonlit-blue
tint anchor; energy-driven saturation (quiet ≈ mono, T20); vignette.

## Contact-sheet verdicts (r5/r6, eyes)

- f0299 — violet heart-lace mandala on charcoal, 9-fold: **keep**
- f0599 — teal spirograph star, wireframe over dark green core: **keep**
- f0899 — dense amethyst dahlia, gold lace accents; outer third bright but structured: **keep**
- f1199 — lavender iris around a seafoam core: **keep**
- f1499 — green chrysanthemum wireframe, completely different character from f0299: **keep** (scene machine works)
- f1799 (tail silence) — dim ink-on-black snowflake, elegant idle state: **keep**

Every dump frame is a different composition — the 8-beat fold-order steps + 32-beat scene
flips genuinely reinvent the picture.

## Gotchas hit (for the next author)

1. **Duplicate preset keys**: inserting a comp line without renumbering created two `comp_25=`
   lines — first-occurrence-wins would have silently dropped the shader's closing brace.
   Also `comp_19a` is not a numbered key; the parser ignores it. Renumber contiguously, always.
2. **Silence bands are 0.0, not ~1.0**, under real digital silence (diag preset
   `hero-iter/ninefold/diag-loud.milk`); the §9.3 "idle ≈1.0" note is device mic noise.
3. **Anything unconditional inside the warp shader is a silence-delta floor** — the ungated
   chromatic zoom cost ~13 score points (r3→r4). Gate every physics term on a music q-var.
4. Score plateaus mean the *wrong knob*: r3 slashed EEL drift floors for −0.7 dsil, r4 gated
   one shader term for −2.7 dsil and +12.7 score.

## Files / rig

- Preset: `scripts/gen5-heroes/SpinViz - Ninefold Bloom.milk` (this dir)
- Gate artifacts: `gpu-rig:~/rig-work/hero-iter/ninefold/{r1..r6,diag}/` (stats.tsv, stage
  logs, contact JPGs); final = `nb6.milk` = the repo file, byte-identical
- Every round: stage-1 90f PASS, **zero dirty stderr**, warp + comp "Successfully compiled"
