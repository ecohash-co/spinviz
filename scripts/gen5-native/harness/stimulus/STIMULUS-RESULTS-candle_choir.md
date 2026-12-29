# Controlled-stimulus response — `candle_choir`

run: `glsl_gate --device 1 --fps 30 --frames 1800` on gpu-rig (2026-12-28); scene: `./scripts/gen5-native/candle-choir/candle_choir.glsl`

Stats: ./scripts/gen5-native/harness/stimulus/out/candle_choir/stim (30 fps). Windows derived from the stimulus schedule, not the scorer's fixed profile3 windows.

## Per-stimulus summary

| stimulus | lum mean/peak | delta mean/peak | delta event | delta rest | contrast | xcorr | lag (fr) | edge | finite |
|---|---|---|---|---|---|---|---|---|---|
| silence_digital | 19.9/20 | 0.055/0.07 | n/a | 0.055 | n/a | 0.00 | 0 | 4.26 | yes |
| silence_near | 20.0/20 | 0.056/0.07 | n/a | 0.056 | n/a | 0.05 | 15 | 4.27 | yes |
| bass_only_events | 21.3/29 | 0.208/2.79 | 0.526 | 0.149 | 3.54 | 0.58 | 13 | 4.33 | yes |
| mid_only_events | 21.8/30 | 0.250/1.64 | 0.746 | 0.156 | 4.77 | 0.58 | 1 | 4.32 | yes |
| treble_only_events | 20.2/22 | 0.093/1.05 | 0.346 | 0.069 | 5.00 | 0.88 | 1 | 4.28 | yes |
| onsets_sparse | 20.6/24 | 0.172/3.06 | 1.555 | 0.104 | 14.94 | 0.86 | 1 | 4.30 | yes |
| onsets_dense | 21.2/22 | 0.168/1.11 | 0.262 | 0.124 | 2.11 | 0.60 | 0 | 4.32 | yes |
| gain_3db | 25.4/32 | 0.636/3.49 | 0.959 | 0.458 | 2.09 | 0.64 | 1 | 4.49 | yes |
| gain_10db | 21.7/25 | 0.267/0.92 | 0.436 | 0.174 | 2.50 | 0.40 | 1 | 4.35 | yes |
| gain_20db | 20.5/22 | 0.135/0.50 | 0.218 | 0.090 | 2.43 | 0.45 | 1 | 4.30 | yes |
| crescendo_decrescendo | 25.0/47 | 0.117/0.48 | 0.238 | 0.056 | 4.25 | 0.67 | 15 | 4.36 | yes |
| same_energy_steady | 34.1/41 | 0.326/3.57 | 0.326 | n/a | n/a | 0.15 | 11 | 4.62 | yes |
| same_energy_gapped | 32.6/44 | 0.321/3.63 | 0.362 | 0.155 | 2.33 | 0.30 | 3 | 4.58 | yes |
| track_transition | 26.7/32 | 0.612/3.23 | 0.626 | 0.052 | 12.13 | 0.41 | 1 | 4.51 | yes |
| recovery_after_silence | 24.3/34 | 0.512/3.57 | 0.741 | 0.056 | 13.25 | 0.60 | 1 | 4.43 | yes |

`contrast` = mean delta in event windows / mean delta in non-event windows (silent windows per the stimulus schedule). `xcorr`/`lag`: Pearson r between per-frame `delta` and the smoothed positive RMS onset, best lag in frames over −3..15; positive lag = picture trails sound.

## Derived invariants

- **Gain sweep** (identical material, 20/10/3 dBFS peak): mean delta 20→3 dB: 0.135 → 0.267 → 0.636 (monotonic); mean lum: 20.5 → 21.7 → 25.4 (monotonic)
- **Recovery — recovery_after_silence**: delta pre-gap=0.781, in-gap=0.055, post-gap=0.391, post/pre=0.50
- **Recovery — track_transition**: delta pre-gap=0.522, in-gap=0.050, post-gap=0.719, post/pre=1.38
- **Digital silence** (rest state): delta mean=0.055, peak=0.07, lum mean=19.9 (delta→0 and lum steady is the intended rest state)
- **Near silence vs digital**: delta mean 0.056 vs 0.055 (analyser floor must not pump the scene)
- **Same mean energy, different structure**: steady delta mean=0.326, gapped delta mean=0.321, rest delta=0.155 (same average energy should not force identical visual trajectories)

## Scorer component metrics (diagnostic only)

The vendored scorer's windows are hard-coded to the profile3 60 s layout (music = frames 1050–1649). On stimulus WAVs those frames are arbitrary, so **do not read `mo`, `ratio`, `dsil`, `rhy`, `score`, or `flags` as stimulus contrast**; `xcorr`/`lag` (computed by this script over the whole file) and `strobe`/`lum` are the only meaningful columns. Recorded for reproducibility only.

| stimulus | score | xcorr(scorer) | mo | ratio | dsil | rhy | lum | strobe | flags |
|---|---|---|---|---|---|---|---|---|---|
| silence_digital | 0.0 | 0.000 | 0.05 | 1.00 | 0.05 | 0.354 | 19.9 | 0.0 | static |
| silence_near | 0.0 | 0.032 | 0.06 | 1.00 | 0.06 | 0.354 | 20.0 | 0.0 | static |
| bass_only_events | 16.7 | 0.412 | 0.23 | 1.25 | 0.18 | 0.029 | 21.5 | 0.6 | static |
| mid_only_events | 22.1 | 0.576 | 0.26 | 1.01 | 0.26 | 0.041 | 21.9 | 0.8 | static |
| treble_only_events | 8.8 | 0.903 | 0.10 | 0.98 | 0.10 | 0.003 | 20.2 | 0.2 | static |
| onsets_sparse | 16.0 | 0.866 | 0.18 | 1.19 | 0.15 | 0.004 | 20.7 | 0.3 | static |
| onsets_dense | 14.8 | 0.584 | 0.17 | 1.33 | 0.13 | 0.318 | 21.3 | 0.3 | static |
| gain_3db | 46.2 | 0.671 | 0.67 | 1.22 | 0.55 | 0.355 | 25.7 | 1.3 | - |
| gain_10db | 22.2 | 0.346 | 0.28 | 1.11 | 0.25 | 0.438 | 21.8 | 0.6 | static |
| gain_20db | 9.7 | 0.382 | 0.14 | 1.12 | 0.13 | 0.486 | 20.5 | 0.2 | static |
| crescendo_decrescendo | 0.0 | 0.000 | 0.05 | 0.99 | 0.06 | 0.355 | 19.9 | 0.0 | static |
| same_energy_steady | 24.4 | 0.079 | 0.33 | 1.11 | 0.30 | 0.072 | 34.3 | 0.4 | static |
| same_energy_gapped | 30.2 | 0.336 | 0.34 | 1.94 | 0.18 | 0.013 | 32.8 | 0.7 | static |
| track_transition | 42.4 | 0.181 | 0.63 | 1.10 | 0.57 | 0.352 | 28.6 | 0.8 | - |
| recovery_after_silence | 43.9 | 0.600 | 0.57 | 1.41 | 0.40 | 0.375 | 24.8 | 1.5 | - |

## Uniform timeline means/peaks (probe/uniform_timeline.glsl)

| stimulus | bass | mid | treble | energy | beat | slow | phrase |
|---|---|---|---|---|---|---|---|
| silence_digital | 0.0000/0.0000 | 0.0000/0.0000 | 0.0000/0.0000 | 0.0000/0.0000 | 0.0000/0.0000 | 0.0000/0.0000 | 0.0000/0.0000 |
| silence_near | 0.0000/0.0000 | 0.0000/0.0000 | 0.0000/0.0000 | 0.0000/0.0000 | 0.0000/0.0000 | 0.0000/0.0000 | 0.0000/0.0000 |
| bass_only_events | 0.0079/0.0500 | 0.0000/0.0000 | 0.0000/0.0000 | 0.0001/0.0006 | 0.0550/0.5150 | 0.0001/0.0001 | 0.0026/0.0035 |
| mid_only_events | 0.0004/0.0026 | 0.0007/0.0039 | 0.0000/0.0000 | 0.0001/0.0008 | 0.0000/0.0000 | 0.0001/0.0003 | 0.0002/0.0003 |
| treble_only_events | 0.0000/0.0000 | 0.0000/0.0000 | 0.0001/0.0006 | 0.0000/0.0003 | 0.0000/0.0000 | 0.0000/0.0001 | 0.0000/0.0000 |
| onsets_sparse | 0.0001/0.0006 | 0.0001/0.0008 | 0.0001/0.0006 | 0.0001/0.0004 | 0.0000/0.0000 | 0.0001/0.0001 | 0.0001/0.0001 |
| onsets_dense | 0.0002/0.0004 | 0.0002/0.0004 | 0.0001/0.0003 | 0.0001/0.0003 | 0.0000/0.0000 | 0.0001/0.0001 | 0.0001/0.0001 |
| gain_3db | 0.0121/0.0610 | 0.0009/0.0044 | 0.0000/0.0000 | 0.0003/0.0008 | 0.1735/0.6912 | 0.0003/0.0004 | 0.0041/0.0056 |
| gain_10db | 0.0054/0.0271 | 0.0004/0.0019 | 0.0000/0.0000 | 0.0001/0.0004 | 0.0000/0.0000 | 0.0001/0.0001 | 0.0018/0.0026 |
| gain_20db | 0.0017/0.0089 | 0.0001/0.0006 | 0.0000/0.0000 | 0.0000/0.0001 | 0.0000/0.0000 | 0.0000/0.0001 | 0.0006/0.0008 |
| crescendo_decrescendo | 0.0011/0.0074 | 0.0014/0.0081 | 0.0005/0.0026 | 0.0005/0.0030 | 0.0000/0.0000 | 0.0005/0.0026 | 0.0007/0.0022 |
| same_energy_steady | 0.0285/0.0369 | 0.0038/0.0044 | 0.0003/0.0004 | 0.0012/0.0015 | 0.0250/0.6275 | 0.0012/0.0013 | 0.0098/0.0121 |
| same_energy_gapped | 0.0254/0.0400 | 0.0034/0.0050 | 0.0003/0.0006 | 0.0011/0.0015 | 0.0343/0.7242 | 0.0010/0.0013 | 0.0091/0.0121 |
| track_transition | 0.0072/0.0432 | 0.0009/0.0039 | 0.0005/0.0026 | 0.0005/0.0015 | 0.1495/0.6977 | 0.0005/0.0010 | 0.0030/0.0062 |
| recovery_after_silence | 0.0115/0.0819 | 0.0008/0.0056 | 0.0000/0.0000 | 0.0003/0.0010 | 0.1160/0.6912 | 0.0002/0.0006 | 0.0036/0.0062 |

