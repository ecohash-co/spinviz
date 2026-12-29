# SCORER-CHARACTERIZATION — controlled-input behaviour (2026-12-28)

What `score_reactivity.py` says on synthetic inputs where the "right" answer is
known by construction. Reproducible with:

    python3 scripts/gen5-native/harness/characterize_scorer.py

Script: `characterize_scorer.py` writes 1800-row TSVs in the `glsl_gate`
schema (`frame rms lum delta sat edge`) with a pulsed realistic RMS profile
(music in 0–900 and 1050–1650, silence elsewhere — same protocol as
`profile3.wav`), runs the vendored scorer, prints one `SCORE` line per case.
Scorer: vendored copy, sha256 `ae205b26…`, upstream `d04241cf…`.

## Results

| case | what the metric *should* say | score | flags | notable metrics | verdict |
|---|---|---|---|---|---|
| `static_constant` (constant lum, delta=0) | zero motion, dead | **0.0** | `static` | mo=0, ratio=0, lr2=0 | correct: static flagged and zeroed |
| `noise_random` (i.i.d. per-frame white noise) | non-audio motion, no coupling | **64.6** | `strobe` | mo=6.01, dsil=5.93, ratio=1.01, xcorr=0.06, rhy=0.00, strobe=39.5 | **TEAR:** pure noise scores *above* Sea of Champagne (57.9). Only the strobe flag and the low xcorr/ratio distinguish it — the number alone does not. |
| `flashes_6hz` (5-frame on/off square wave) | strobe hazard | **59.9** | `strobe` | strobe=60, lr2=57.9, mo=8, ratio=1.0 | strobe flag fires; penalty only −25, score still ~60 |
| `pulse_1hz` (mild ±8 lum sine) | rhythmic pulse, no audio coupling | **52.0** | — | rhy=0.756 (luminance-agnostic; from delta), strobe=1.7 | rhy fires on *any* periodic delta, even 1 Hz, not just 124 BPM — it's weak (weight 0.025) but not musically specific |
| `camera_drift` (slow smooth pan in & out of music) | constant camera motion, no event response | **57.1** | — | mo=2.56, dsil=2.04, ratio=1.25, xcorr=0, lr2=0.09 | **TEAR:** steady motion in silence raises `dsil`; arch's choreographic branch (`log1p(dsil)/log1p(6)`) rewards it → score comparable to a real scene despite xcorr=0 |
| `palette_only_delta0` (sat channel varies, delta=0 — hypothetical) | colour-only change invisible to pixel-delta | **0.0** | `static` | sat never read | scorer ignores `sat` entirely; RGB delta is the only motion signal |
| `palette_only_with_delta` (RGB shift, lum constant, delta tracks music) | colour-only change that gate records as RGB delta | **61.8** | — | xcorr=1.00, lr2=0, lum=80 | **TEAR:** hue/sat-only motion *can* score 61.8 via xcorr+arch+edge; lr2=0 does not hurt (weight 0). Chroma-only response is indistinguishable from luminance motion to the score (only `lr2` would see it, and it is unweighted) |
| `genuine_events` (onset-locked bursts with 0.94 decay, lum gently varying) | audio-driven, decaying response | **52.6** | — | xcorr=0.548 lag=1, ratio=1.57, dsil=0.80, mo=1.26, lr2=2.48 | **TEAR (inverse):** the "correct" case scores *below* noise (64.6) and palette-only (61.8); xcorr is the strongest among the realistic cases. The score does not reliably reward causality. |
| `beat_124bpm` (14.5-frame pulsed delta, no audio) | beat-like visual rhythm, no audio | **53.1** | — | rhy=0.938, xcorr=0.037, ratio=0.98 | rhy saturates on visual beat cadence; xcorr~0 says uncoupled |
| `constant_motion` (delta=2 in and out of music, flat music RMS) | motion with zero audio contrast | **56.7** | — | mo=2.00, dsil=2.00, ratio=1.00, xcorr=0 | **TEAR:** constant un-modulated motion gets ~57 — same band as real ambients — via choreographic arch term |
| `flag_black` (lum=1) | black | **20.0** | `black` | — | flag correct (−30; score still 20, do not read number) |
| `flag_dim` (lum=5) | dim | **50.0** | `dim` | — | flag-only; no penalty |
| `flag_blown_static` (lum=235, delta=0.3) | blown + static | **0.0** | `static,blown` | — | flags correct; −70 + static penalty, clamped at 0 |
| `flag_fading` (lum 120→30 at frame 1200) | fade-out | **50.0** | `fading` | decay=0.40 | flag-only; no penalty |
| `ideal_reactive` (delta = 2 + 8·onset + beat pulse; lum sine; music-only silence delta 0.2) | best-case coupled signal | **72.2** | — | xcorr=0.727, ratio=12.43, mo=2.49, rhy=0.618, lr2=18.85 | realistic ceiling for controlled input ~72; raw FFT-bars test shader on real gate ≈77 |

## Thresholds where behaviour changes

- `d_mus < 0.5` → `static` flag + penalty (−40 max). Below 0.5 the flag
  dominates; a scene with a slow drift (`mo` ~0.5–1) is not static-flagged
  even when it is a still image with tiny dither.
- `lum < 3` → `black` (−30); `lum < 8` → `dim` (flag); `lum > 220` →
  `bright`, and additionally `blown` (−30) only if `d_mus < 1.0`.
- `strobe > 30` → `strobe` flag and up to −25 penalty (saturates at
  strobe = 80). Note the metric is p95 of frame-to-frame *mean-luminance*
  jumps, so whole-frame flashes trip it; a small high-contrast object
  changing does not.
- `decay < 0.5` → `fading` (flag only).
- `ratio` is clamped at a 0.05 denominator, so `dsil` of 0 (perfect silence)
  yields ratio = 20·d_mus (large); a scene that keeps drifting in silence
  compresses `ratio` toward 1.
- `arch` is bounded? **No** — `log(ratio)/log(19)` exceeds 1 when ratio > 19;
  feasible only if silence delta is near 0, typical scene ratios 1.5–4 →
  reactive term 0.14–0.47.

## Interpretation caveats for authors

1. **Score is not a causality measure.** Noise (64.6), palette-only RGB
   motion (61.8), constant camera drift (56.7) all score at or above the
   controlled onset-coupled case (52.6) and Sea of Champagne (57.9).
   The weighted terms are dominated by `arch` (0.547) and `edge` (0.338),
   which measure motion contrast and static sharpness, not audio response.
2. **Use the flags as the gate, the components as diagnostics.** Useful
   diagnostics for a report: `xcorr`/`lag` (does pixel delta follow audio
   onsets), `ratio` (music vs rest), `rhy` (beat-period autocorrelation),
   `strobe`/`lum` (comfort and exposure). These are reported individually
   and are far more informative than the composite.
3. **`lr2` is printed but has weight 0** — luminance dynamics never affect
   the score (verify from `W[3] = 0.0` in the script).
4. **`sat` (column 4) is never read** — pure hue/sat changes register only
   through RGB `delta`.
5. **Realistic score bands** (from these synthetic probes + existing
   reports): dead/static 0; flagged black/blown 0–20; dim/flags-only ~50;
   typical ambient 45–65 (Sea of Champagne 57.9; shipped ambients ≈20–45);
   controlled ideal ≈72; raw FFT-bars ceiling ≈77. Do not tune toward the
   top of the band — a strobe-flagged noise image outranks a coupled scene.
6. **Regression use only.** Compare the same scene's score/features across
   rounds; never rank scenes by the composite alone (proposal §3.3).

## Verification against a recorded report

The committed `scripts/gen5-native/sea-of-champagne/gate/stats.tsv`
(different render, lum≈146) scores **51.2** (`xcorr=0.412 … lum=146.1`),
while gpu-rig `~/rig-work/soc-gate/stats.tsv` — the file referenced by the
report — scores exactly **57.9** with byte-identical component metrics to the
report line (`xcorr=0.436 lag=2 mo=1.19 ratio=3.57 dsil=0.33 rhy=0.528
edge=10.99 lr2=3.90 lum=80.1 decay=0.92 strobe=1.2 flags=none`). The vendored
script reproduces the report exactly on the report's own input, and differs
on the older local TSV only because that is a different render (RMS column
identical, luminance/edge/delta differ).
