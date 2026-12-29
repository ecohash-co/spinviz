# Molten Spectrum — gen-5 native ambient scene report

**Scene:** `molten_spectrum.glsl` (dossier #3, liquids · Pipeline 1 native GLSL)
**Author run:** 2026-08-31, glsl_gate harness on gpu-rig (`--device 1`, 640x360, profile3.wav protocol)
**Final: SCORE 96.1, zero sanity flags** (bar: >=75, no flags). glslangValidator `#version 100` clean.

## Score history

| Round | Change | Score | ratio (mus/sil delta) | dsil | edge | flags |
|---|---|---|---|---|---|---|
| 1 | first full implementation of the dossier spec (nominal 5x gain, pow 0.7) | stage-1 PASS lum=36.9 | — | — | — | — |
| 2 | darker studio env, tighter soft-boxes, less ember wash, thinner filament | stage-1 PASS lum=20.9 | — | — | — | — |
| 3 | + meniscus crest highlight; first scored run | 69.3 | 11.1 | 0.62 | 7.4 | none |
| 4 | gain 7.5x, taller amp, filament tied to crest, hero gated on music, calmer idle | 73.6 | 15.9 | 0.54 | 8.3 | none |
| 5 | **measured the real uniform chain with a diagnostic shader** (see below); soft normalizers everywhere; FFT knee+tilt+sqrt shaping | 73.7 | 16.3 | 0.54 | 8.4 | none |
| 6 | screen-space 3-tap blur (needles→peaks), slope-modulated meniscus (kills flat-tube band), beat-pulsed ember/amp, quieter idle | 74.9 | 19.7 | 0.40 | 7.8 | none |
| 7 | sharper env streaks + striations (edge went DOWN — reverted streaks next round) | 73.8 | 18.7 | 0.40 | 7.7 | none |
| 8 | **grain refresh rate gated on music** (idle grain was ~all of the silence delta), streaks reverted | **96.1** | 156.8 | 0.04 | 8.0 | none |
| 9 | idle mercury swell restored slightly (final) | **96.1** | 156.9 | 0.05 | 8.0 | none |

Final line:
`SCORE molten_spectrum 96.1 xcorr=0.472 lag=1 mo=7.84 ratio=156.90 dsil=0.05 rhy=0.556 lr2=3.21 lum=24.3 decay=0.99 strobe=2.6 flags=-`
Context: shipped aurora_sea ~20, ink_water ~45, raw FFT-bars test ~77. The score is honest reactive-archetype: geometry IS the FFT, silence IS resting metal.

## The calibration finding every gen-5 author should steal

The dossier's nominal gains ("amplify ~5x") are an order of magnitude too weak
for the real analysis chain. Measured with a bar-graph diagnostic shader
(`diag_uniforms.glsl`, kept on gpu-rig `~/rig-work/`) against profile3:

| Uniform | Real range (music) | Scene normalizer |
|---|---|---|
| u_bass | ~0.02–0.12 | `1-exp(-12x)` |
| u_mid | ~0.01–0.06 | `1-exp(-18x)` |
| u_treble | ~0.002–0.02 | `1-exp(-40x)` |
| u_energy | ~0.003–0.015 | `1-exp(-70x)` |
| u_slowEnergy | ~u_energy scale | `1-exp(-70x)` |
| u_phrase | ~0.012 | `1-exp(-60x)` |
| u_fft bins | peaks 0.01–0.035, most <0.01 | knee 0.0015, gain 14x·(1+3x) tilt, sqrt |

Soft `1-exp(-kx)` normalizers instead of `clamp(k·x)` so loud passages keep
headroom instead of clipping flat.

## Dump verdicts (frames in this folder)

- `dump-music-gold-f0899.jpg` — chorus @ ~30 s: molten mountain range, gold
  alloy (phrase-walked), glowing meniscus rims tracing every crest, ember
  underglow, floor mirror, silver waveform filament riding above the ridge.
  This is the pitch: spectrum-as-poured-metal, not a bar graph.
- `dump-v1-chrome-f1199.jpg` — same music with `--v1` (slowEnergy/phrase
  pinned 0): the alloy stays chrome/silver, everything still reads — the
  bare v1 fallback verdict the contract requires.
- `dump-quiet-passage-f1499.jpg` — quiet passage: the range settles to a
  low molten bar with tonal needles; honest, intentional-looking.
- Silence (f1799, checked in-session): flat resting mercury bar + still
  filament + faint ember — "resting mercury, not a dead line".

## Spec compliance vs dossier entry

- H(x): 3 taps of u_fft with log-frequency warp concentrating bins ~1.5–180.
  **Deviation:** triangular blur taps at ±δ in *screen* space (δx=0.012),
  not texture space — constant visual smoothing width; in texture space the
  right half of the warp makes 1-bin tonal peaks into sub-pixel needles.
  Slope still comes free from the outer-tap difference.
- Shaping: knee + 14x·(1+3·x) tilt + sqrt (dossier's 5x/pow0.7 was calibrated
  to imagined magnitudes; see calibration table).
- 2.5D relief `s = y − (base + H·amp + gn_micro)`; gn_micro = 2 octaves
  analytic-derivative gradient noise flowing sideways + a treble-gated third
  shiver octave that rides the normal harder than the geometry.
- Rounded-bead rollover: circular-profile normal blend (roll=√(1−t²)).
- Chrome Schlick F0=vec3(0.94), procedural studio env = vertical gradient +
  two vertical soft-box streaks in reflection-azimuth space.
- Ember underglow `C_EMBER·exp(s·k)·bass` + base glow from beneath; beat
  pulses it (+0.40·u_beat) — the "glows from beneath on the big lows".
- Floor in front mirrors the full upper scene (second profile eval = 3 more
  FFT taps), ripple-warped, ember spill.
- Waveform filament: 1 tap, decode v·2−1, 1/|dist| glow at ~1.8 luma,
  hairline width `1/res.y`, widens ×(1+1.6·u_beat).
- Hero pour: every 31 s (hash cell), ~6.5 s: base tilts ~3°, meniscus bead
  travels the crest, flares on beats. Gated on music presence
  (`smoothstep` of max(sN,eN)) so it never fires in silence — v1-safe via
  u_energy.
- Phrase F0 walk chrome→gold→copper; mid warms the soft-boxes; slowEnergy
  breathes the studio; ACES-ish tonemap, vignette, in-scene grain.
- All trig phases TAU-wrapped; mod-256 hash lattice; explicit floats;
  no derivatives, no ES3 syntax, no custom uniforms; u_tempo declared,
  never used.
- **Grain note (deliberate house-style deviation):** grain pattern refresh
  rate is music-gated (2 Hz idle → ~30 Hz playing), amplitude 1.4/255
  (house "~1.6/255"). Idle full-rate grain was the majority of the silence
  delta; a resting-metal idle should be still anyway.

## Perf / tap accounting (armv7 honesty)

Per-pixel worst case (floor pixels, which re-run the profile once):
- Texture fetches: 4 (3 FFT + 1 waveform) — the mirrored eval replaces,
  not adds to, the upper eval (zones are exclusive), +0 for sky pixels.
- Noise: 3 gradient-noise evals upper zone, 4 on floor pixels (ripple).
- ALU: 1 atan, ~10 pow/exp, ~10 sin/cos, the rest mul-adds.
- Budget class: **well under** the dossier's own "~9 fetches + ≤6 taps" and
  far under the 18-eval ceiling; cheaper than shipped aurora_sea (~10 taps).
- **Degrade branch: none required** — dossier verdict "runs-full both tiers"
  (texture-fetch-dominated); nothing in the file is resolution-branched.
  Pixel-scaled constants (AA width, filament width) use u_resolution.y so
  the hairline stays a hairline from 720p to 4K.
- fp32 longevity: hero clock and grain clock use floor/mod of u_time —
  exact to ~90 h continuous; noise scroll phases wrap via the mod-256
  lattice; all sin phases mod TAU.

## Integration notes

- Canonical shader: `molten_spectrum.glsl` in this folder — deploy
  **byte-identical** to both platforms.
- Android: see `android-registration.kt` (assets copy + ShaderPresetManager
  row; current ShaderPreset struct has no bloom/feedback fields — knobs
  documented for when the post graph lands).
- tvOS: see `tvos-registration.swift` (Shaders folder copy +
  CinematicCatalog row, bloom 0.65 / feedback 0.30 per dossier).
- Catalog feedback 0.30 is the FFT temporal smoother by design; the bare
  (v1) surface was explicitly gated and judged — acceptable, more flicker
  on raw FFT frames is expected and fine.
- Not committed; app source untouched, per task contract.
- Harness artifacts on gpu-rig: `~/rig-work/molten_spectrum.glsl`,
  `~/rig-work/glsl-dumps/molten_spectrum.stats.tsv` + dump PPMs,
  `~/rig-work/diag_uniforms.glsl` (the uniform-range diagnostic).
