# SCORER — `score_reactivity.py` reference (vendored 2026-12-28)

`scripts/gen5-native/harness/score_reactivity.py` is a verbatim vendored copy
of gpu-rig `~/rig-work/score_reactivity.py` (the scorer used by every preset /
scene report and by `GLSL-GATE.md`). Provenance:

| | |
|---|---|
| Source | gpu-rig `~/rig-work/score_reactivity.py` (mtime 2026-08-31 18:59:41 UTC) |
| Original sha256 | `d04241cf98dd170bc2533ba7c3b875901cb40ebf11cd7aea705d29c6ae101e5d` |
| Vendored sha256 | `ae205b2690b392d59273b29a61fef0886e84347c03683fbb37196856f27d063e` (see `scorer_version.txt`) |
| License | none declared in the original; internal tool, authored for this project |
| Dependencies | Python 3 + numpy only; no relative paths, no file writes |

Local changes vs upstream (scoring/output logic identical):

- provenance header comment at top;
- `--version` flag printing vendored/upstream sha256 (`+ import hashlib, os`).

Run from the repo root (identical invocation to gpu-rig):

    python3 scripts/gen5-native/harness/score_reactivity.py --tsv <name> <stats.tsv>
    python3 scripts/gen5-native/harness/score_reactivity.py --version

## Input schema

The per-frame TSV written by `glsl_gate --stats` (and `preset_gate v3` /
`fluid_gate`), one row per rendered frame, 1800 rows required:

| col | name | defined by `glsl_gate.cpp` (L666–701) | used by scorer? |
|---|---|---|---|
| 0 | `frame` | frame index 0..N-1 | no |
| 1 | `rms` | WAV RMS of the frame's samples (0..~0.4 on profile3.wav) | **yes** — onset envelope |
| 2 | `lum` | mean Rec.709 luma, 0..255 (`0.2126 R + 0.7152 G + 0.0722 B`) | **yes** |
| 3 | `delta` | mean per-pixel \|RGB change\| vs previous frame, 0..255 (0 on frame 0) | **yes** |
| 4 | `sat` | mean (max−min) channel spread, 0..255 | **no** (ignored) |
| 5 | `edge` | mean 2px-step central-difference luma gradient (sampled every 2px, border 2) | **yes** |

The scorer hard-codes the 60 s `profile3.wav` protocol (30 fps, 30 s warmup
excluded, 5 s silence head, 20 s music, 5 s silence tail):

| frames | seconds | role |
|---|---|---|
| 0–899 | 0–30 | warmup — excluded |
| 900–1049 | 30–35 | `HEAD` silence (scored from frame 960) |
| 1050–1649 | 35–55 | `MUS` music window (scored) |
| 1650–1799 | 55–60 | `TAIL` silence (scored from frame 1710) |

Anything not rendered with this protocol scores meaningless values.

## Features (all computed over the MUS window unless noted)

Let `delta`, `lum`, `edge`, `rms` be the columns; `dm = delta[1080:1650]`
(30-frame onset-buffer margin); `ker` = boxcar of length `round(2*BEAT)`
(`BEAT = 30*60/124 = 14.516`, so `w = 29`).

| metric | definition |
|---|---|
| **mo** (`d_mus`) | mean `delta` over frames 1050–1649. Motion presence. |
| **dsil** (`d_sil`) | mean `delta` over head silence (960–1049) + tail silence (1710–1799). Motion during rest. |
| **ratio** | `d_mus / max(d_sil, 0.05)`. Music/silence motion contrast (clamped denominator). |
| **xcorr** | for `lag` 0..5, Pearson r between `delta[1080+lag : 1650]` and `onset[1080 : 1650-lag]`, where `onset = smooth(max(0, Δrms))` with kernel `[0.25, 0.5, 0.25]`; report the max r and its `lag`. Pixel-motion vs audio-onset correlation. |
| **rhy** | max of normalized autocorrelation of detrended `dm` (subtract 29-frame boxcar mean) at lags `BEAT`, `BEAT/2`, `BEAT` (2×) = 14.5 / 7.25 / 29 frames (≈124 BPM beat period and harmonics), floored at 0. |
| **lr2** | `p90 − p10` of detrended `lum` over MUS (same 29-frame boxcar removed). Musical brightness dynamics. |
| **edge** | mean `edge` over MUS. Structural detail. |
| **lum** | mean `lum` over MUS. |
| **strobe** | `p95(|diff(lum)|)` over MUS — 95th-percentile frame-to-frame luminance jump. |
| **decay** | `mean(lum[1350:1650]) / max(mean(lum[1050:1350]), 1e-3)` — late-music vs early-music brightness ratio. |

## Score

Feature vector (in this order):

    f = [ log1p(d_mus),
          xcorr,
          max( log(max(ratio, 0.1)) / log(19) ,  log1p(d_sil) / log1p(6) ),   # "arch"
          log1p(lr2),
          log1p(edge),
          rhy ]

Fixed calibration constants (from 38 presets; mean/SD standardize, weights):

    MU = [0.884871, 0.150760, 0.402799, 0.648565, 1.977446, 0.311987]
    SD = [0.870637, 0.125498, 0.360179, 0.757879, 0.793240, 0.219892]
    W  = [0.040033, 0.050041, 0.546656, 0.0,      0.338249, 0.025021]

    z = ((f - MU) / SD) · W
    score = clamp(50 + 20*z + penalties, 0, 100)

Weights show what the score actually is: **arch (0.547, 0.0–1.0 bounded)
and edge (0.338) carry 88%**; `mo` (0.040), `xcorr` (0.050), `rhy` (0.025)
are minor, and `log1p(lr2)` has weight **0** (feature computed, printed, unused).
"arch" is `max(reactive, choreographic)` where reactive =
`log(ratio)/log(19)` and choreographic = `log1p(d_sil)/log1p(6)` — i.e. the
score rewards either strong music/silence contrast or high absolute motion
(including constant motion that also moves in silence). `edge` is absolute
gradient energy, so a sharper/busier image raises the score regardless of
audio coupling.

Because each standardized weighted term is unbounded, scores can exceed 100
before clamping; sensible realistic range for scenes is ~40–80 (see
characterization).

## Flags and penalties (hard sanity gates)

| flag | condition (on MUS metrics) | penalty |
|---|---|---|
| `static` | `d_mus < 0.5` | −40 × (0.5 − d_mus)/0.5 (up to −40) |
| `black` | `lum < 3` | −30 |
| `dim` | `3 ≤ lum < 8` | none (flag only) |
| `blown` | `lum > 220` and `d_mus < 1.0` | −30 |
| `bright` | `lum > 220` and `d_mus ≥ 1.0` | none (flag only) |
| `strobe` | `strobe > 30` | −25 × min((strobe−30)/50, 1) (up to −25) |
| `fading` | `decay < 0.5` | none (flag only) |

The report / workflow uses **flags = none** as the hard gate (specifically
black/blown/strobe/static); the number itself is a regression / ranking
signal, never a pass/fail target. See `SCORER-CHARACTERIZATION.md` for what
each stimulus does and `GLSL-GATE.md` for how to run it.

## Version convention

Every scene report's Score line records the scorer short sha256 (16 hex chars)
of the vendored file, e.g.:

    Score | `python3 score_reactivity.py --tsv sea_of_champagne soc-gate/stats.tsv` | **57.9** …
    score_reactivity sha256=ae205b2690b392d5 (vendored copy; upstream d04241cf98dd170b)

`scripts/gen5-native/harness/scorer_version.txt` records the full hashes.
`python3 scripts/gen5-native/harness/score_reactivity.py --version` prints
both. Update `scorer_version.txt` / the report lines if the scorer is ever
replaced or re-vendored.
