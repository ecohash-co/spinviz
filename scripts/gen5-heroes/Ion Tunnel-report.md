# SpinViz - Ion Tunnel — authoring report (gen-5 hero, R1)

Hand-authored 2026-08-31 against gate v3 (`gpu-rig:~/rig-work`, profile3.wav, 1800f @30fps,
device 1). Iteration artifacts: `gpu-rig:~/rig-work/hero-iter/iontunnel/r1..r6/`.

## Score history

| round | score | flags | lum | mo (d_mus) | ratio | xcorr | rhy | edge | strobe | change |
|---|---|---|---|---|---|---|---|---|---|---|
| r1 | 43.6 | bright | 243.2 | 2.72 | 1.8 | 0.06 | 0.23 | 1.8 | 4.1 | v1 — total white blowout: feedback over-driven |
| r2 | 100.0 | — | 30.6 | 14.04 | 152 | 0.24 | 0.40 | 20.8 | 1.8 | injection /4, drain 0.962−0.0035, comp gain /2 |
| r3 | 100.0 | — | 22.4 | 13.88 | 176 | 0.19 | 0.33 | 17.4 | 1.7 | tiny core, 4x travel, cooler palette, depth fade |
| r4 | 100.0 | — | 38.8 | 18.99 | 166 | 0.24 | 0.49 | 17.9 | 4.8 | **polar-unwrap comp** (kills "galaxy copy" mandala) |
| r5 | 98.7 | — | 41.1 | 20.10 | 118 | 0.24 | 0.50 | 19.0 | 5.2 | blue-lingering chromatic dispersion, sat 1.45, +pop |
| r6 | 99.2 | — | 40.9 | 20.47 | 120 | 0.26 | 0.50 | 19.1 | 5.7 | bass lunge (invr squeeze 0.22·punch) — **FINAL** |

Reference bands: 28 gen-3/4 ambients ≤ 66.3; study-set masterpieces 66.9–95.6. Target ≥75.
Final: **99.2, zero sanity flags** (no static/black/blown/strobe), silence delta 0.17 (alive
but nearly still), music/silence ratio 120, on-beat (lag 0, rhythm autocorr 0.50).

## Architecture (director → medium → instruments → cinematographer)

**Director (per_frame, all state in persistent `pv_*` vars, exported through q):**
- `pv_r` — Rovastar-style power expander (`pow(band mix,3)`, clamped) through a 0.9-EMA:
  the tunnel *rate*. `pv_e` — slow energy EMA (0.992): drives mono→color grading.
- `pv_th/pv_p` — Aderrasi adaptive bass latch firing a decaying punch envelope (0.87/f):
  the hyperspace lunge. `pv_t` — travel odometer integrating base+rate+punch, wrapped at
  100 (comp scroll coefficients 0.12/0.08 chosen so 100-wrap is frac-seamless).
- `pv_w` — spectral-tilt walker (T10): rotation direction follows bass-vs-treble character.
- Detuned dual-sine wander (`pv_a` music clock) for cx/cy and the fold roll q3.
- All decays `pow(k, 30/fps)`; every audio read is integrated or latched — geometry never
  sees a raw band (T7/T25).

**Medium (per_pixel + warp):** radial zoom `1.0015 + rad*0.10*q7` with differential
`rot = −0.055*rad*q9*(0.2+q7)` (Hyperspace-nossa T1). Warp shader: half-texel-compensated,
luminance-gated advection (bright matter flies, dark holds), per-channel chromatic zoom
(blue lingers inward, red disperses outward → ion fringing), in-shader drain
`*0.962 − 0.0035` with `fDecay=1.0`, and treble-gated sparse noise nucleation
(`step(0.995)`, q-routed audio — shader band uniforms are ÷100 and never used).

**Instruments:** spectrum ring (512 bins, beaded, cool 120°-phasor hues, alpha floor 0.02
so silence keeps an ember); 256 pseudo-random spark dots (streak seeds, punch/treble
alpha); amber shockwave ring that fires at radius 0.10 on the bass latch and expands as
the punch decays; 24-side additive core ember shape (radius breathes with energy).

**Cinematographer (comp):** continuous **polar-unwrap tunnel** — screen angle maps to
buffer angle, tunnel depth `0.10/(radd·(1−0.22·punch)+0.075)` maps through a triangle-fold
to buffer radius (two counter-scrolled parallax layers, ±0.12/0.08·travel, twist with
depth). Unlike the classic frac(ang/π, k/rad) remap, this mapping is 1:1-continuous, so
the buffer core becomes smeared horizon rings instead of discrete "galaxy copies"
(r2/r3 failure mode). Depth attenuation `pow(sat(radd*2.2),1.1)`, tight core ember +
energy-keyed cool fog, filmic `1−exp(−1.7x)`, then energy+punch-keyed saturation:
`lerp(steel-blue mono, color, sat(1.45))` — silence is near-mono, drops bloom.

## Contact-sheet verdicts (r6)

- f0299/f0599 (warmup music): aurora-green filament burst; sapphire twin-lobe chamber with
  gold beaded horizon ring — composition holds, core always reads.
- f1199 (drop): magenta plasma bloom around the bore — busiest frame, still coherent.
- f1499: deep red/blue bore, white-hot vortex throat, crisp ion speed-lines. The money shot.
- f1799 (10 s into silence): dim blue ember drift, near-mono, alive but calm. No blackout,
  no runaway.

## Known characteristics / device notes

- Blur ladder: Blur1 only (2 passes). 4 tex2D + 3 GetBlur1 in comp — cheap for tvOS/ATV.
- Per-frame zoom/rot velocities are per-frame (standard MilkDrop semantics): at 60 fps the
  tunnel flies ~2x the 30 fps gate speed (travel odometer itself is fps-normalized).
  Same property as the masterpiece corpus; looks correct on device per gen-4 experience.
- decay metric 0.66 (music-window luminance settles after the 30 s warmup charge) — by
  design; not the "fading" flag.
- Cold-start in silence: core ember + ring floor reach a dim equilibrium in ~5 s
  (retention 0.962 vs additive floors); verified visually via the profile tail window.
