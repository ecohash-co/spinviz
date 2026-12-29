# Obsidian Tide — Wave-3 skill-pack pilot report (dossier #5, moonlit black ocean)

**Date:** 2026-12-28 · **Branch:** `holiday/2026-11-christmas-scenes` @ `13731e10` (working tree, uncommitted)
**Status: PILOT — shader acceptable (no rubric 0, gate flags=none), NOT registered.**
Registration is gated on art sign-off + target-device certification (Pack 1); this pilot did
not touch Android/tvOS catalogs, bundles, or shipped flags.

**Product files**
- `scripts/gen5-native/obsidian-tide/obsidian_tide.glsl` — canonical, one file, ES 1.00 P1 scene, md5 `9c2b2f3ae7e63ba3129b2ef40162ab71` (348 lines).
- `scripts/gen5-native/obsidian-tide/frames/` — 1080p ship-size (12 timestamps, 150-frame dump cadence), 720p (6 timestamps), 640p bare (6), `--v1` (3). All **post-off** (bare gate).
- `scripts/gen5-native/obsidian-tide/gate/` — scored stats TSV (`stats.tsv`), 720p/1080p/v1 stats + result lines, stimulus summary, render-matrix summary. (gitignored dir per `.gitignore`; copied here for evidence.)

**Pilot goal.** First scene authored using the three new skill packs
(`spinviz-target-truth`, `spinviz-musical-mapping`, `spinviz-scene-craft`), following their
procedures literally; measure first-draft quality and rounds-to-acceptable against the
historical 13-round norm (rosensweig-report.md).

---

## 1. What it is

A moonlit black ocean seen from just above the surface. A low, tilted horizon (v = 0.44);
above it a dark night-sky gradient with a soft halo, a hot moon disc (crossing the 0.55
bright-pass after tonemap) and sparse stars; below it a perspective wave plane (depth
`s = 0.45/dn`) carrying two directional swell sines, two analytic-derivative gradient-noise
octaves, six FFT-driven directional wave trains, a beat rain-ring and the hashed hero surge.
Shading: Schlick Fresnel (F0 = 0.02) mixing the reflected night sky and the moon, an
anisotropic moon-glitter column that sits under the moon's flat-mirror column and widens with
treble (gloss 900→90), Beer-Lambert body transmittance σ = (3.5, 1.2, 0.9) with an underwater
teal glow and a two-term ridged caustic web refracted by the same normal, ACES-ish tonemap,
vignette, 2/255 spatial-static triangular dither. Catalog values when registered:
**bloomAmount 0.60, feedbackAmount 0.12** (dossier).

**Dossier technique compliance.** The dossier's "y-fold" (evaluate the wave field once, reuse
for sky reflection) is realised as the coherent sky/water screen split at `HORIZON = 0.44`:
the water branch evaluates the wave field once per pixel and reflects an **analytic** sky
(`skyColor(R, ...)`); the horizon-mist band reuses `skyColor` at the exact horizon row so
water dissolves into the sky colour with no seam (measured row-step at horizon 0.95 lum/row).
No per-pixel wave double-evaluation; the sky branch costs 2 hash12 + analytic `skyColor`.
That is a deliberate deviation from the literal reflection-of-wave-field fold (which would
cost a sky re-evaluation) and is the cheaper equivalent: the reflected field is the sky, not
the water.

---

## 2. Audio mapping design (written before the shader — Pack 2)

### 2.1 Feature ownership table

| Capability | Owner | This scene |
|---|---|---|
| Normalisation / gain stage | P1 scene (P1 contract: scene owns) | one measured `1−exp(−k·v)` block at top of `main()` |
| Band means, RMS, `slowEnergy`, `phrase` | analyzer | remapped only |
| Beat selection/decay | analyzer (`u_beat`) | remapped only; ring rides `1 − u_beat` (stateless follow-through) |
| Attack/release follower, accumulation | analyzer / engine | **not claimed** — memoryless curves only |
| Drift (wind advection, moon sway, caustic scroll, star phase) | scene, analytic `u_time` | never audio-rate; phases `mod(..., TAU)` / lattice `mod(..., 256.0)` |
| Amplitude, gloss, colour, ring, hero | scene | current-generation only |
| Bloom, feedback, grain | post graph | scene must be acceptable bare (v1) — judged bare |

### 2.2 Measured uniform ranges (gpu-rig `glsl_gate`, `profile3.wav`, 1800 f @ 30 fps, 640×360, 2026-12-28)

Measured with the Pack-1 meter (`uniform_timeline.glsl`, 7 channels, decoded
`v = (lum/255)²`) and single-bin FFT probes (decoded `(lum/255)/4`). Corpus sha256
`48da45ab…e37028`; gate `5383b66e…52222`; RTX 3090, driver 580.196.07.

| Uniform | min | p50 | p90 | max | music (f1050–1649) p50/max | silence floor (head/tail) | pinned-0 % |
|---|---|---|---|---|---|---|---|
| `u_bass` | 0.0000 | 0.0384 | 0.0432 | 0.0517 | 0.0400 / 0.0517 | 0.00000 / 0.00000 | 11.3 |
| `u_mid` | 0.0000 | 0.00186 | 0.00260 | 0.00301 | 0.00221 / 0.00301 | 0 / 0 | 14.1 |
| `u_treble` | 0.0000 | 0.00075 | 0.00154 | 0.00154 | 0.00098 / 0.00154 | 0 / 0 | 14.3 |
| `u_energy` | 0.0000 | 0.00154 | 0.00221 | 0.00221 | 0.00186 / 0.00221 | 0 / 0 | 14.1 |
| `u_slowEnergy` | 0.0000 | 0.00154 | 0.00186 | 0.00186 | 0.00164 / 0.00186 | 0.00025 / 0.00025 | 1.5 |
| `u_phrase` | 0.0000 | 0.0121 | 0.0148 | 0.0158 | 0.01364 / 0.0158 | 0.0114 / 0.0122 | 0.4 |
| `u_beat` | 0.0000 | 0.244 | 0.561 | 0.711 | mean 0.295 | 0 / 0 | 20.9 |
| `u_fft` bin 1 (47 Hz) | — | 0.0667 | 0.0902 | 0.1412 | (music) | 0 | 19.6 |
| `u_fft` bin 2 (94 Hz) | — | 0.0510 | 0.1216 | 0.2000 | (music) | 0 | 19.7 |
| `u_fft` bin 4 (188 Hz) | — | 0.0078 | 0.0549 | 0.1608 | zero 37.7 % | 0 | — |
| `u_fft` bin 8 (375 Hz) | — | 0.0000 | 0.0196 | 0.0824 | zero 61.8 % | 0 | — |
| `u_fft` bin 16 (750 Hz) | — | 0.0000 | 0.0078 | 0.0392 | zero 77.4 % | 0 | — |

Findings that changed the design before writing the shader:
- `u_phrase` sits at ~0.012 in **silence** (head 0.0114 / tail 0.0122): it is a slow arc, **never
  a music-presence gate**. Presence is computed from the bands only.
- `u_beat` reaches 0.71 under the 0.25 render lerp (mean 0.29 in music), so the ring envelope is
  scaled from 0.71 rather than assuming snap-1.0.
- `u_fft` above ~375 Hz is zero 62–77 % of the time and quantised to 8-bit steps; every tap
  uses 3-bin averaging × gain and `max(ownBin, bandScalar)` (bin 6–7 taps fall back to
  bass/mid/treble scalars; bins 21+/63+ are effectively always the band scalar).
- `u_slowEnergy` never reaches 0 in a 60 s profile (tail 0.00025); `--v1` pins it 0.

### 2.3 Measured gain block (top of `main()`)

`nrm(v,k) = 1 − exp(−k·v)` — fixed soft curve, no per-frame AGC.

| Uniform | k | music p50 → n | music max → n | rationale |
|---|---|---|---|---|
| `u_bass` | 24 | 0.040 → 0.62 | 0.052 → 0.71 | swell amplitude, headroom for loud passages |
| `u_mid` | 420 | 0.0022 → 0.60 | 0.0030 → 0.72 | glow/caustic contrast |
| `u_treble` | 850 | 0.0010 → 0.57 | 0.0015 → 0.72 | glitter gloss + star twinkle |
| `u_energy` | 520 | 0.0019 → 0.63 | 0.0022 → 0.68 | sea-state weather |
| `u_slowEnergy` | 450 | 0.00186 → 0.57 | 0.00186 → 0.57 | Beer-Lambert σ factor `1 − 0.55·n` |
| `u_phrase` | 110 | 0.0136 → 0.78 | 0.0158 → 0.82 | palette walk 0.55→1.0 (v1 = 0 → 0.55 neutral) |

`pres = smoothstep(0.10, 0.38, 0.70·bassN + 0.25·midN + 0.25·enerN)` — 0 in silence because the
bands are 0 there; used only to gate twinkle and the hero. `beat = clamp(u_beat,0,1)`.

### 2.4 Mapping table (uniform → role → timescale → coupling)

| Uniform | Visual role | Timescale | Coupling profile |
|---|---|---|---|
| `u_bass` | swell amplitude / sea state (2 swell sines + 2 gnoise octaves) | loose structure (~0.5–1 s) | broad structure, smoothed by engine |
| `u_energy` | swell + chop weather, band-scalar fallback for the FFT wave trains | loose structure | broad structure |
| `u_mid` | underwater teal glow + caustic-web contrast | loose structure / churn | broad structure |
| `u_treble` | glitter gloss inverse (rough surface = wider, sparklier moon path), star twinkle | tight accent on existing form | transient accent (sparse; no new geometry) |
| `u_beat` | expanding rain-ring packet `exp(−((r−r_b)/w)²)` bending the normal/glitter + ring crest | beat response (~300 ms; rides engine decay via `1−u_beat`) | tight event accent |
| `u_slowEnergy` | Beer-Lambert `σ` factor (loud = shallower, more luminous water) | drift/churn (~1.5 s EMA) | loose |
| `u_phrase` | moon azimuth drift (`±0.55 rad·pal`) + steel-blue → abyssal-green palette walk | drift (~12 s EMA) | intentionally slow |
| `u_fft` (6 log taps, bins 1–3 / 3–5 / 5–7 / 8–10 / 21–23 / 63–65, `max(ownBin, band)`) | six directional wave trains, k = 3.1…17.8 | churn ~0.2–0.6 Hz | loose; high-band taps are band scalars (8-bit dead zone) |
| `u_waveform` | declared, unused | — | — |
| `u_tempo` | declared, never read (contract) | — | — |

### 2.5 Three named timescales

- **Drift ≈ 0.05 Hz:** wind advection `mod(t·0.045, 256)` / `mod(t·0.028, 256)` on both gnoise
  octaves, moon azimuth sway `sin(t·0.07)`, caustic scroll `mod(t·0.11/0.07/0.05, 256)`, star
  twinkle phase `mod(t·2.1 + hash·40, TAU)`, swimmer origin `sin(t·0.11/0.073)`.
- **Churn ≈ 0.1–0.6 Hz:** swell sines (0.55 / 0.82 rad/s), six wave trains (1.25–3.80 rad/s),
  wave-field cross-fade via drifts.
- **Beat response ≈ 300 ms:** ring radius `r_b = 0.22 + 4.4·(1−u_beat)²`, width
  `0.60 + 1.15·(1−u_beat)`, envelope `exp(−d²)·u_beat·presence`, angular phase `5.5·(r−r_b)`.
  The engine's own `u_beat` decay gives follow-through with zero state.

### 2.6 Coupling profiles summary

- **Tight:** treble gloss/glitter, beat rain-ring (accent existing water form only; no geometry
  created per beat; sensitivity is flat under dense onsets — see §6).
- **Loose:** bass/energy sea state, mid caustics, FFT wave trains, slowEnergy σ.
- **Decoupled:** moon azimuth sway, star field, advection drift, spatial dither (still in
  silence).

### 2.7 Rest-state design — "resting object" (a glazed black sea under the moon)

- **Digital silence:** bands 0 → sea state static (`0.62`), FFT taps fall back to band scalars
  (0), ring 0, twinkle 0, hero gated off by `pres = 0`. Remaining motion: slow analytic swell
  drift + glitter shiver + caustic scroll — measured `delta` mean **0.094**, peak 0.14 (v3
  "alive at quiet" floor; scorer `dsil = 0.10`). Dither is spatial-static (2 hash12 of
  `gl_FragCoord`, no `u_time`), so 8-bit quantisation of ambient drift contributes ~0.
- **Near silence (−70 dBFS):** delta 0.095 vs 0.094 digital — the analyser floor does not pump.
- **Pause / idle:** Android scene path holds the last audio snapshot (documented engine
  caveat) — rest is reachable from the bands within the engine lerp (~300 ms); no state kept.
- **v1 (`slowEnergy = phrase = 0`):** `pal` pins to neutral 0.55 (steel blue–green midpoint),
  `slowN = 0` → full σ depth; bands still drive swell, caustics, glitter, ring, trains.
  `--v1` 900 f PASS `lum=28.81`; render-matrix v1 steady `lum 29.96 / delta 1.422` vs v2
  `29.89 / 1.431` — complete scene.
- **Track transition:** all phases `floor(u_time/T)` or `mod(..., TAU/256)`; audio never enters
  a rate. `track_transition`: in-gap delta 0.090, pre-gap 0.530, post-gap 1.001 (louder new
  material — no jump; bands recover through the engine lerp).

### 2.8 Hero event (one, staged, gated on music presence)

- Clock `hg = floor(u_time/31)`, `age = mod(u_time, 31)` (31 s inside the 20–45 s house range).
- **Wind-up** `age 3.2–6.4 s`: `windup = smoothstep(3.2,5,age)·(1−smoothstep(5,6.4,age))·pres`
  dips the sea state by up to 45 % (swell draw-back / calm before the surge).
- **Surge** `age 5–11.5 s`: `heroW = smoothstep(5,7)·(1−smoothstep(9.5,11.5))`; a hashed-direction
  travelling swell `sin(2.2·dot(hd,w) − (age−5)·2.2)` with amplitude 0.24·hero·far, moon azimuth
  offset `0.22·(hh−0.5)·hero` and a +1.8× halo lift (moonflare). Follow-through is the long
  in-shader amplitude tail + engine band recovery.
- **Gated:** `hero = heroW · pres` and `windup` carry `pres`; in the scored silence windows
  (30–35 s = age 24–29, 55–60 s = age 24–29) there is no hero; in digital silence `pres = 0`.
  The wind-up starts at age 3.2 (= t 34.2 s, end of head silence) but is multiplied by `pres`,
  which is 0 until music returns.
- Visible in gate dumps at f0899–f1049 (t 30–35: age 30→3, windup begins) and f1199–f1499
  (t 40–50: age 9–19, surge tail) — see `frames/1080p_f1049.jpg` (drawn-back sea) vs
  `1080p_f1349/1499.jpg` (surge, water mean 41–41 vs 38 at f1199).

---

## 3. Validation table (gpu-rig RTX 3090, driver 580.196.07, `~/rig-work/glsl_gate`, device 1)

| Check | Command | Result |
|---|---|---|
| glslangValidator ES 1.00 | gpu-rig: `{ printf '#version 100\n'; cat obsidian_tide.glsl; } > /tmp/ot.frag && glslangValidator -S frag /tmp/ot.frag` | **0 errors**, rc 0 |
| Scored run, 1800 f @ 30 fps, 640×360, `profile3.wav` | `glsl_gate --device 1 --fps 30 --frames 1800 --wav profile3.wav --stats gate/stats.tsv obsidian_tide.glsl` | **PASS lum=23.88** |
| Score (vendored scorer) | `python3 scripts/gen5-native/harness/score_reactivity.py --tsv obsidian_tide gate/stats.tsv` | **74.4** — xcorr=0.429 lag=1 mo=2.04 ratio=20.82 dsil=0.10 rhy=0.362 edge=9.06 lr2=2.82 lum=31.3 decay=0.94 strobe=0.8 **flags=none** (scorer prints `flags=-`; no black/blown/strobe/static/dim/fading) — `score_reactivity sha256=ae205b2690b392d5` (vendored; upstream `d04241cf98dd170b`) |
| v1 fallback, 900 f, 640×360 | `glsl_gate --device 1 --v1 --fps 30 --frames 900 --wav profile3.wav obsidian_tide.glsl` | **PASS lum=28.81** |
| 1280×720, 1800 f | `--width 1280 --height 720` | **PASS lum=23.88** |
| 1920×1080, 1800 f | `--width 1920 --height 1080` | **PASS lum=23.88** |
| Audio-mapping lint | `python3 skills/spinviz-visuals/spinviz-musical-mapping/scripts/lint_scene_audio.py scripts/gen5-native/obsidian-tide/obsidian_tide.glsl` | **OK** (exit 0, 0 warnings) |
| Mechanical check | `python3 skills/spinviz-visuals/spinviz-scene-craft/scripts/check_scene.py scripts/gen5-native/obsidian-tide/obsidian_tide.glsl` | smoothstep: **OK** (all edges ascending); braces/parens: **OK**; md5 4-tree parity: **FAIL — expected, not registered** (`missing copy: android-tv/visualizer-core/src/main/assets/shaders/obsidian_tide.glsl`, `android-tv/shader-candidates/obsidian_tide.glsl`, `apple-tv/SpinVizTV/Shaders/obsidian_tide.glsl`); catalog parity: n/a until registered |
| Stimulus suite | `bash scripts/gen5-native/harness/stimulus/run_stimulus_matrix.sh scripts/gen5-native/obsidian-tide/obsidian_tide.glsl obsidian_tide` | 15/15 stimulus runs PASS, 105 probe runs; summary in `gate/STIMULUS-RESULTS-obsidian_tide.md` (§6) |
| Render matrix | `bash scripts/gen5-native/harness/render_matrix.sh scripts/gen5-native/obsidian-tide/obsidian_tide.glsl obsidian_tide` | 64 s on gpu-rig; summary in `gate/RENDER-MATRIX-obsidian_tide.md` (§6) |

Note: gate runs are bare scene only (post-off). **Post-on look and device fidelity are not
measured** — the gate has no post path; post-on needs the app engine (see §7/§9).
Stats are bit-identical after a header-only comment edit (re-ran the scored gate and diffed
columns 3+, 2026-12-28).

**Round count.** 6 shader iterations on the gate total: 1 first draft + 5 revisions (rounds
2–6), plus 1 confirmation run after a comment-only header edit. **Rounds to acceptable = 6**
(cycle-0 first draft already `flags=none`, score 80.8). Historical norm for this dossier:
Rosensweig 13 rounds (12 revisions + 1 reverted experiment); Resonant Plate 11 + probe round.
Art-pass rounds: 5 (rounds 2–6); the rubric had no 0 after round 2 (horizon/glitter issues
were grade-1, not grade-0), stopped per Pack-3 stop rule (all six ≥ 1, no 0) at round 6.

---

## 4. Art pass (Pack 3)

### 4.1 Round history (what changed, why; measured outcome)

| Round | Hypothesis / change | Measured (640×360 dump, f1199 music / f1799 silence) | Score (flags) |
|---|---|---|---|
| 1 | First draft per mapping plan (§2). | lum 35.3 / 23.0; sky mean 16 / 12; water>0.35 near-moon-col 19 % (music) / 61 % (silence); dark <10 32–41 %; glitter/caustics spread horizontally; vision: "no clear glitter path; moon highlights too bright". | 80.8 (none) |
| 2 | Lift night sky (zen 0.012/0.022/0.050), widen halo, shrink moon disc, flatten far waves earlier, darken deep water, mask caustics by depth, tighten glitter (x0.15). | lum 39.8; sky 36–48; water 45–57; >0.35 water 17–19 %; **over-exposed teal, horizon banded**; seam row jump ~17 lum/row. | 77.8 (none) |
| 3 | Re-darken (`zen 0.006/0.011/0.026`, deep 0.005–0.017), far-fade waves (`far = (1−smoothstep(1.5,13,s))²`), clamp plane `s ≤ 16`, add horizon mist blend. | lum 14.5; <10 43–57 %; water 19–26; horizon seam still 11.8–17 lum/row; glitter scattered (near-col 21 % music); **too dark overall**. | 74.4 (none) |
| 4 | Glitter column locked to the moon's flat-mirror column (screen-space Gaussian `colMask` width 0.035+0.075·trebN), brighter sky/water lift 1. | lum 16.7; near-moon-col 57 % music; sky 20; **column reads, water still dim**. | 72.7 (none) |
| 5 | Lift sky (zen 0.011/0.019/0.042, hor 0.080/0.135/0.195), halo 0.45, glowCol ×1.3, water lift, column width 0.050+0.095, extra wide lobe. | lum 22.7; near-moon-col 50 % music / 97 % silence; dark <10 10–33 %; horizon row-step **21–30 lum/row** (seam persists despite mist); vision: "horizon seam is the worst flaw". | 75.3 (none) |
| 6 | **System change:** horizon-mist colour = `skyColor` evaluated at the exact horizon row (`dH = (…, 0.012, −1)`) blended over 0–0.085; wider/stronger column (0.060+0.100, wide lobe 0.34, rm threshold 0.34); caustic amp ×0.88. | lum **23.88**; water>0.35 near-col 56 % music / 98 % silence; **seam row jump 0.95–1.12 (was 21–30 in round 5, 12–17 in round 3)**; >0.55 0.66–0.82 %; clip 0.00 %; <10 10–32 %. | **74.4 (none)** |

### 4.2 Pixel measurements backing the visual claims (1080p ship-size frames, `frames/`)

| Frame (t) | mean lum | p50 | p90 | p99 | max | >0.55 Rec.709 | clip >240 | <10 | sat | water mean | sky mean |
|---|---|---|---|---|---|---|---|---|---|---|---|
| `1080p_f0299` (t=10, hero window) | 32.1 | 22.0 | 63.6 | 126.6 | 239 | 0.79 % | 0.00 % | 12.1 % | 0.108 | 38.1 | 27.3 |
| `1080p_f0599` (t=20, music) | 26.9 | 18.4 | 55.7 | 91.2 | 238 | 0.47 % | 0.00 % | 21.2 % | 0.098 | 35.2 | 20.5 |
| `1080p_f0899` (t=30, music end) | 28.3 | 19.2 | 57.1 | 122.4 | 242 | 0.77 % | 0.00 % | 19.6 % | 0.097 | 38.2 | 20.5 |
| `1080p_f1199` (t=40, hero surge + beat) | 33.6 | 25.9 | 64.1 | 120.9 | 236 | 0.66 % | 0.00 % | 11.3 % | 0.113 | 40.3 | 28.4 |
| `1080p_f1499` (t=50, music) | 29.3 | 22.2 | 57.7 | 102.8 | 226 | 0.56 % | 0.00 % | 19.4 % | 0.103 | 40.6 | 20.4 |
| `1080p_f1799` (t=60, tail silence) | 23.9 | 15.2 | 53.0 | 103.3 | 225 | 0.67 % | 0.00 % | 34.5 % | 0.083 | 28.1 | 20.6 |

- Bright-pixel centroid (lum > 0.4): row-fraction 0.63–0.71, column 0.54–0.58 — focal mass on
  the moon / glitter column (off-centre column ~0.55–0.58), not at a dead centre or the edges.
- Glitter-column alignment: water pixels > 0.35 within ±10 % width of the moon column:
  56 % at f1199 (vs 19–21 % rounds 1–3), 98 % at f1799 (vs 36–61 %).
- Dark-row distribution: 15–24 % of rows have mean lum < 0.05 (top sky only; rows 0–158 at
  f1199, 0–253 at f1799 — never the whole bottom). Sky strip (left 5–20 % width) 605 rows:
  51–53 unique 8-bit mean levels, 33–35 % zero-gradient rows → gradient compression near the
  horizon remains, but dither (2/255 spatial-static) keeps it below visible banding in the
  1080p frames; vision could not confirm banding on the 1080p stills (advisory).
- Clipping: max 226–242, **0.00 % > 240**; highlights never blown.
- Threshold crossing: moon disc + glitter crests 0.47–0.79 % of pixels > 0.55 (well under 15 %
  accent budget) → bloom has something to do on the real post graph without flooding.
- Colour: sky mean RGB `[12.9, 27.6, 36.0]`, water `[14.9, 46.6, 48.0]` at f1199 — steel-blue
  sky, abyssal-green/teal water (limited palette + warm-white moon accent).

### 4.3 Anchored rubric (0/1/2; no composite; a 0 blocks)

| # | Criterion | Grade | Evidence |
|---|---|---|---|
| 1 | Silhouette, focal hierarchy, negative space at ship size | **1** | Moon disc (luma max 236–239, ~0.5 % of pixels) + glitter column under it (column-alignment 56 % music / 98 % silence) + horizon give one clear read; 15–24 % near-empty dark sky rows. Weak spot: foreground teal caustic crests (bottom 10 % rows) compete with the path for attention (vision advisory called this "too loud / gelatinous" on f0299/f1199). |
| 2 | Lit form and material depth | **1** | Real normals from analytic gradients (2 noised + 8 sines + ring), Schlick Fresnel (F0 0.02) with sky reflection, Beer-Lambert body transmittance, glow, caustic web refracted by the same normal, moon-glitter gloss 900→90. Water reads as glossy dark liquid; caustic web reads as wet highlights rather than a clearly subsurface caustic lattice (vision advisory "resin-like"), and contact/overlap between waves is implicit in the normal only — one weak material term, hence 1 not 2. |
| 3 | Layer ordering | **2** | Sky → horizon haze (exact `skyColor` at the horizon row) → water plane → reflection (Fused over body via Fresnel) → body/glow → caustic web (attenuated by depth `dBeer` and masked `s > 2.5..10`) → glitter on top → ring/surge modify only the normal/h_amp. No emissive under occluder; horizon row-step 0.95 lum/row. |
| 4 | Palette, value, banding, luminance headroom | **1** | Deliberate value structure: most of the frame 0.07–0.25 luma, extremes at the moon/glitter; 3–5 colour palette + warm-white accent; emissives cross 0.55 after tonemap (0.47–0.79 % of pixels); base luma 23–34; clip 0.00 %; spatial-static 2/255 dither. Minor: sky strip has 33–35 % flat rows over 605 rows (52 levels over 8–59 range → up-to-1-level banding risk on a panel); no visible banding in the 1080p stills. |
| 5 | Motion readability / temporal aliasing at 30 fps / intentional coupling | **2** | Coupling profiles named per element (§2.4); no audio term in any rate; gate `strobe` 0.8 (p95 |Δlum|), `static` not flagged (`mo` 2.04); 30 fps vs 60 fps timestamp-aligned lum |Δ| mean 0.14 / p95 0.30; far waves faded so horizon row does not alias; dense onsets bounded (peak delta 3.23 vs sparse 4.19; contrast 2.40 vs 15.94); hero has 3.2 s wind-up and 6.5 s follow-through. |
| 6 | Bare-post acceptability and long-form identity | **2** | Bare (post-off) frames read complete (§4.2); v1 run PASS lum 28.81 with v1 matrix lum 29.96 / delta 1.422 vs v2 29.89 / 1.431; time jumps 1 h/1 d/7 d all finite, bounded delta (1.47/1.70/1.55), no precision blow-up; rest state designed (digital-silence delta 0.094, near-silence 0.095); identity is moon + column + teal water over all 12 frames. |

**Rubric verdict:** no 0 → art-acceptable for pilot; grade-1 weaknesses (foreground caustic
dominance, material stylisation, mild sky banding risk) are recorded, not hidden.

### 4.4 Blind before/after (self-advisory — same author, not independent)

A = round 3 (post-lift, pre glitter-column/horizon-mist); B = round 6 (final). Same
timestamps f0299/f1199/f1799 at 640×360, unlabeled A/B; the vision model saw one image per
request (could not compare side-by-side, so its verdict is qualitative only — recorded as
self-advisory).

- **Vision advisory (B, f1199):** "horizon reads mostly level and continuous… softened and
  partly blended by haze… no obvious hard break or staircase"; "sparse, broken highlights
  appear under the moon near the horizon" (vs A: "direct moon-reflective path is not clearly
  defined"; "waterline still perceptible as a dark horizontal transition").
- **Pixel evidence (unambiguous):** horizon row-step 16.4 / 17.1 / 11.9 lum/row (A) →
  0.95 / 0.93 / 1.12 (B) at f0299/f1199/f1799; near-moon-column fraction of bright water
  32 / 21 / 36 % (A) → 54 / 56 / 98 % (B); mean lum 19.7 / 18.4 / 14.5 → 32.1 / 33.6 / 23.9.
- **Verdict:** B preferred on criterion 3 (horizon seam) and criterion 1 (focal path); the
  change that produced it: horizon-mist reusing `skyColor(dH)` at the horizon row + screen-space
  moon-column mask on the glitter. Caveat: auto-blind (same author selected the change and the
  frames); no independent human review.

---

## 5. Coverage / tier note (Pack 1)

- Dossier ranks Obsidian Tide "runs-full on BRAVIA LOW" (~10–12 noise-equivalents).
  This implementation measures **~15–16 noise-equivalents worst case** on the water path
  (2× `noised` = 8 `hash22`, 2× `vnoise` = 8 `hash12`, 18 `u_fft` fetches, 2 dither hashes,
  ~14 sines), higher than the dossier estimate because 6 FFT wave trains and the 3-bin blur
  were kept per the mapping contract. The sky path is ~2 hashes + analytic `skyColor`.
- P1 has **no runtime degrade ladder** (Pack 1 tier-matrix §3). If the LOW tier (Mali-G52
  armv7 @ 1280×720, 30 fps) disappoints on device, the pre-designed degrade is a resolution
  branch `if (u_resolution.y < 800.0)`: drop the second gnoise octave (`g2`, 4 hash22) and the
  three highest FFT wave trains (cuts ~7–8 equivalents → ~8 equivalents) — compile-time edit
  or branch-gated; not applied in this pilot because no LOW-tier perf evidence exists yet.
- **Device fidelity: not device-verified — pilot.** Gate runs on RTX 3090 (ES 3.2 context, bare
  only). No Sony BRAVIA / Shield / Apple TV run, no perf percentiles, no post-on capture, no
  panel photo. Colour notes: scene writes display-referred values (no linearisation); the
  0.55 bright-pass is Rec.709 encoded luma — the moon and glitter crests cross it.

---

## 6. Stimulus suite + render matrix (final shader, gpu-rig, 640×360, 30 fps unless noted)

Full tables: `gate/STIMULUS-RESULTS-obsidian_tide.md` and `gate/RENDER-MATRIX-obsidian_tide.md`.

**Stimulus findings (invariants):**
- **Silence rest:** `silence_digital` delta mean **0.094**, peak 0.14, lum 23.5 (slow analytic
  swell drift; no bands, no ring, no hero); `silence_near` delta 0.095 — analyser floor does
  not pump. (Justified "alive at quiet" drift above the ≤0.05 dither-only expectation; no
  temporal dither.)
- **Band distinguishability:** bass-only contrast 5.19 (xcorr 0.56, lag 0); mid-only 7.31
  (xcorr 0.49, lag 1); treble-only 3.41 (xcorr 0.84, lag 1) — all respond, patterns differ
  (bass→sea state, mid→caustic/glow, treble→glitter/star, low contrast because treble is sparse).
- **Dense vs sparse onsets:** sparse contrast 15.94 / peak delta 4.19; dense contrast 2.40 /
  peak delta 3.23 — bounded, no runaway; strobe column 0.3.
- **Gain monotonicity (−20 / −10 / −3 dBFS):** delta 0.317 → 0.582 → 0.836; lum 23.7 → 24.4
  → 25.3 — monotonic non-decreasing, no flags.
- **Recovery after silence:** pre 0.801 / in-gap 0.090 / post 0.593 → post/pre 0.74 (returns
  through the engine's band lerp; stateless).
- **Track transition:** in-gap 0.090; pre 0.530 → post 1.001 (post/pre 1.89, new material is
  louder; no discontinuity at the boundary — no audio in any rate).
- **Same energy steady vs gapped:** steady delta 1.431; gapped 1.319 with rest 0.158 in the
  4 s gaps — structure visible.

**Render matrix findings:**
- **30 vs 60 fps (same WAV, timestamp-aligned lum):** steady mean |Δlum| 0.14 / p95 0.30
  (30 fps 29.89 vs 60 fps 29.88); onsets_dense mean 0.12 / p95 0.35. Per-frame delta is lower
  at 60 fps (0.155 vs 0.213) as expected; beat-ring life is inherently shorter at 60 fps
  (u_beat decay 71 ms vs 142 ms — engine caveat, not compensated in shader).
- **Fixed sections × silence:** silence delta 0.094; track_transition first-2 s delta 0.449
  (engine band recovery); v1 same_energy_steady 29.96 / 1.422 vs v2 29.89 / 1.431 ≈ identical.
- **Time jumps (u_time offset wrapper):** 0 s / 1 h / 1 day / 7 d mean lum 29.68 / 32.19 /
  32.63 / 29.78, delta 1.32–1.70, all finite, no blow-up (finite differences from moon
  azimuth / hero epoch position — a jump legitimately lands in a different generation/azimuth).
- **Long-form (15–30 min):** not run (`DO_LONG=0`); 7-day offset + mod-256/TAU phases + the
  SOAK-level checks in other reports are the evidence available. Open item.

---

## 7. What the loop caught vs the old workflow (honest)

- **Pack 2 (mapping-first) fired before any gate round.** Writing the mapping plan and the
  measured gain block from the probe table meant the first draft's gains (`1−exp(−k·v)` with
  k = 24/420/850/520/450/110) were in the right order of magnitude on run 1 — no dead-scene
  round (compare: Incense spent 5 rounds in permanent silence before its gain calibration;
  Resonant Plate's iconic look only appeared at round 6). The probe also caught two traps
  before they became rounds: `u_phrase ≈ 0.012` in silence (so presence gate = bands only,
  never phrase — the Incense hero-in-silence failure mode) and the 8-bit FFT dead zone above
  ~375 Hz with a `max(ownBin, band)` fallback built in from the start.
- **Pack 1 (probe first) fired before the shader** and supplied the exact numbers
  (`u_beat` settles ≤ 0.71; `u_slowEnergy` 0.00186; `u_fft` bin 8 zero 62 % of frames) used in
  the comments and ring/σ/power curves.
- **Pack 3 (mechanical first) fired before eyeballing:** `check_scene.py` confirmed ascending
  smoothstep edges and balanced braces/parens on the first draft (no mechanical failures —
  the old workflow's reversed-smoothstep and brace bugs never appeared). Lint was clean on
  first draft too.
- **Pack 3 (measure before trusting vision) fired at round 2–3:** the vision model reported a
  "broad bright blob" and a "horizon seam"; pixel measurement quantified both — near-moon-col
  19–21 % (a real, fixable defect → column mask in round 4) and seam row-step 16–17 lum/row
  (→ `skyColor` horizon mist in round 6). The vision model could not reliably judge banding;
  the sky-strip level count did.
- **What the loop did not fix:** the art ceiling (foreground caustic dominance, "resin"
  material read) remained at rubric 1/1; Pack 3's stop rule ("stop when all ≥ 1 and no 0")
  stopped the pass at round 6. A second independent reviewer (blind, human) would be the next
  step before sign-off.
- **Rounds:** 6 gate iterations (1 draft + 5 revisions) to rubric ≥ 1 / flags=none, vs the
  13-round Rosensweig norm. Honest caveat: the scorer's first draft was already 80.8 and the
  remaining 5 rounds were art/measurement iterations, not contract/gain rescues — the gain
  and rest-state work the packs front-loaded is what the old workflow spent early rounds on.

---

## 8. Pack / harness friction and bugs found

1. `skills/spinviz-visuals/AGENTS.md` does not exist (only `README.md`); routing table is in
   `README.md` §Three operational packs.
2. `glsl_gate` has **no post-on path** and **no `--time-offset`** (documented in
   `render_matrix.sh` header: post-on needs the app engine or a separate post-pass harness;
   time jumps use a text wrapper). Consequence: the rubric's post-on cells cannot be filled
   in this pilot — the report marks post-on "not captured (gate is bare only)".
3. `glsl_gate --dump` dumps at `(frame+1) % dump_every == 0`, so frames are f0299, f0599, …
   (t = 10, 20, 30…) not f0300; noted for report timestamps.
4. Scorer CLI prints `flags=-` when empty (report uses `flags=none` per the gate convention).
5. `check_scene.py` 4-tree md5 parity necessarily fails for an unregistered pilot scene
   (reports missing copies in the three bundle trees); catalog parity is n/a. Expected, but
   the script gives no "pilot/unregistered" distinction — its only signal is exit 1.
6. `run_stimulus_matrix.sh` has no lock on its remote working directory
   (`~/rig-work/stimulus-run/<tag>`): a first background invocation and a second foreground
   invocation with the same tag raced (`rm -rf ~/$REMOTE` from one deleted the other's `stim/`
   mid-run → `stim/same_energy_gapped.result: No such file or directory`). Re-running once,
   alone, succeeded (458 s render time, 15 scene runs + 105 probe runs). Script only; no data
   lost. The script also copies `STIMULUS-RESULTS-<tag>.md` into `harness/stimulus/`
   (untracked) — left in place as produced.
7. `check_scene.py` does not check the `precision highp float;` first line; `lint_scene_audio.py`
   does not either (Pack 1 `run_probes.sh` does for probes). Not a bug for this scene (checked
   by hand + `glslangValidator`), noted as a gap in the mechanical checker.
8. `uniform_timeline.glsl` decodes `(lum/255)²` → resolution ~0.004 near 0.004 for
   `u_mid`/`u_treble`/`u_energy`; reported percentiles for those are quantised to the 8-bit
   grid (e.g. treble max = p90 = 0.00154, exactly 5 LSB). Treat small-band p50/p90 as ±1 LSB.

---

## 9. Open items / deferred (not done by design of this pilot)

- **REGISTER step — gated on art sign-off + target-device certification.** Registration would
  touch: `android-tv/visualizer-core/src/main/assets/shaders/obsidian_tide.glsl`,
  `android-tv/shader-candidates/obsidian_tide.glsl`, `apple-tv/SpinVizTV/Shaders/obsidian_tide.glsl`
  (byte-identical to canonical), Android `ShaderPresetManager.kt` row
  (`ShaderPreset("Obsidian Tide", "obsidian_tide.glsl", "ambient", 0.60f, 0.12f)` + `amountsFor`)
  and tvOS `CinematicCatalog.swift` row (`bloomAmount: 0.60, feedbackAmount: 0.12`) in matching
  order, plus catalog tests / `shipped` flags. **None of these were edited.**
- **Post-on capture:** not possible on the bare gate; needs an app build or post-pass harness.
  Visual judgment here is post-off ship-size frames only.
- **Device certification:** BRAVIA LOW (720p, 30 fps) and Apple TV perf (p50/p95/p99,
  sustained thermal, post on/off) not measured; the tier note in §5 gives the degrade branch
  if needed.
- **Human blind review:** the before/after record is self-advisory; an independent reviewer
  and art sign-off remain.
- **Long-form 15–30 min run** not executed (`DO_LONG=0`); 7-day time-offset run is clean.
- Grade-1 art items left for sign-off: foreground caustic dominance; stylised water material;
  sky-gradient banding risk (52 levels over 605 rows).

---

## 10. Summary numbers

| Item | Result |
|---|---|
| Gate (scored, 1800 f, 640×360, profile3.wav) | PASS lum=23.88, score **74.4**, **flags=none** |
| Score line | `SCORE obsidian_tide 74.4 xcorr=0.429 lag=1 mo=2.04 ratio=20.82 dsil=0.10 rhy=0.362 edge=9.06 lr2=2.82 lum=31.3 decay=0.94 strobe=0.8 flags=none` · score_reactivity sha256=ae205b2690b392d5 |
| v1 (900 f) / 720p / 1080p | PASS lum 28.81 / 23.88 / 23.88 |
| glslangValidator (#version 100) | 0 errors |
| Audio lint / mechanical check | OK (0 warnings) / smoothstep OK, braces OK, parity pending registration |
| Stimulus | 15/15 PASS; silence delta 0.094; gain sweep monotonic; recovery post/pre 0.74; dense bounded |
| Render matrix | 30/60 fps aligned |Δlum| 0.14; time jumps finite to 7 d; v1 ≈ v2 |
| Rubric | 1 / 1 / 2 / 1 / 2 / 2 — no 0 (acceptable for pilot) |
| Rounds to acceptable | **6** (1 draft + 5 revisions; vs 13-round historical norm) |
| Device fidelity | **not device-verified — pilot** |
