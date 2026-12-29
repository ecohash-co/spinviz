# Controlled-stimulus response — `obsidian_tide`

run: `glsl_gate --device 1 --fps 30 --frames 1800` on gpu-rig (2026-12-28); scene: `./scripts/gen5-native/obsidian-tide/obsidian_tide.glsl`

Stats: ./scripts/gen5-native/harness/stimulus/out/obsidian_tide/stim (30 fps). Windows derived from the stimulus schedule, not the scorer's fixed profile3 windows.

## Per-stimulus summary

| stimulus | lum mean/peak | delta mean/peak | delta event | delta rest | contrast | xcorr | lag (fr) | edge | finite |
|---|---|---|---|---|---|---|---|---|---|
| silence_digital | 23.5/25 | 0.094/0.14 | n/a | 0.094 | n/a | 0.00 | 0 | 6.74 | yes |
| silence_near | 23.5/25 | 0.095/0.14 | n/a | 0.095 | n/a | 0.03 | 15 | 6.76 | yes |
| bass_only_events | 23.7/30 | 0.319/3.33 | 0.995 | 0.192 | 5.19 | 0.56 | 0 | 6.56 | yes |
| mid_only_events | 24.7/33 | 0.358/3.81 | 1.308 | 0.179 | 7.31 | 0.49 | 1 | 6.85 | yes |
| treble_only_events | 23.7/27 | 0.129/0.96 | 0.365 | 0.107 | 3.41 | 0.84 | 1 | 6.88 | yes |
| onsets_sparse | 24.0/28 | 0.223/4.19 | 2.090 | 0.131 | 15.94 | 0.87 | 1 | 6.95 | yes |
| onsets_dense | 24.4/27 | 0.213/3.23 | 0.353 | 0.147 | 2.40 | 0.36 | 0 | 7.11 | yes |
| gain_3db | 25.3/33 | 0.836/5.37 | 1.444 | 0.501 | 2.88 | 0.42 | 0 | 6.68 | yes |
| gain_10db | 24.4/29 | 0.582/4.42 | 1.263 | 0.209 | 6.05 | 0.38 | 0 | 6.74 | yes |
| gain_20db | 23.7/26 | 0.317/3.40 | 0.688 | 0.114 | 6.06 | 0.22 | 1 | 6.74 | yes |
| crescendo_decrescendo | 26.4/37 | 0.532/3.97 | 1.398 | 0.099 | 14.10 | 0.70 | 4 | 8.06 | yes |
| same_energy_steady | 29.9/36 | 1.431/4.42 | 1.431 | n/a | n/a | 0.22 | 9 | 7.87 | yes |
| same_energy_gapped | 28.7/36 | 1.319/4.71 | 1.609 | 0.158 | 10.16 | 0.39 | 3 | 7.67 | yes |
| track_transition | 27.1/36 | 1.001/5.87 | 1.024 | 0.090 | 11.37 | 0.32 | 1 | 8.02 | yes |
| recovery_after_silence | 24.9/32 | 0.617/6.21 | 0.881 | 0.090 | 9.74 | 0.51 | 0 | 6.71 | yes |

`contrast` = mean delta in event windows / mean delta in non-event windows (silent windows per the stimulus schedule). `xcorr`/`lag`: Pearson r between per-frame `delta` and the smoothed positive RMS onset, best lag in frames over −3..15; positive lag = picture trails sound.

## Derived invariants

- **Gain sweep** (identical material, 20/10/3 dBFS peak): mean delta 20→3 dB: 0.317 → 0.582 → 0.836 (monotonic); mean lum: 23.7 → 24.4 → 25.3 (monotonic)
- **Recovery — recovery_after_silence**: delta pre-gap=0.801, in-gap=0.090, post-gap=0.593, post/pre=0.74
- **Recovery — track_transition**: delta pre-gap=0.530, in-gap=0.090, post-gap=1.001, post/pre=1.89
- **Digital silence** (rest state): delta mean=0.094, peak=0.14, lum mean=23.5 (delta→0 and lum steady is the intended rest state)
- **Near silence vs digital**: delta mean 0.095 vs 0.094 (analyser floor must not pump the scene)
- **Same mean energy, different structure**: steady delta mean=1.431, gapped delta mean=1.319, rest delta=0.158 (same average energy should not force identical visual trajectories)

## Scorer component metrics (diagnostic only)

The vendored scorer's windows are hard-coded to the profile3 60 s layout (music = frames 1050–1649). On stimulus WAVs those frames are arbitrary, so **do not read `mo`, `ratio`, `dsil`, `rhy`, `score`, or `flags` as stimulus contrast**; `xcorr`/`lag` (computed by this script over the whole file) and `strobe`/`lum` are the only meaningful columns. Recorded for reproducibility only.

| stimulus | score | xcorr(scorer) | mo | ratio | dsil | rhy | lum | strobe | flags |
|---|---|---|---|---|---|---|---|---|---|
| silence_digital | 6.0 | 0.000 | 0.10 | 0.93 | 0.11 | 0.329 | 23.9 | 0.0 | static |
| silence_near | 6.6 | 0.060 | 0.10 | 0.93 | 0.11 | 0.329 | 23.9 | 0.0 | static |
| bass_only_events | 34.5 | 0.627 | 0.37 | 1.14 | 0.32 | 0.000 | 24.1 | 0.3 | static |
| mid_only_events | 37.2 | 0.494 | 0.40 | 1.01 | 0.39 | 0.012 | 25.1 | 0.5 | static |
| treble_only_events | 16.4 | 0.863 | 0.14 | 0.88 | 0.16 | 0.007 | 24.1 | 0.2 | static |
| onsets_sparse | 25.6 | 0.879 | 0.24 | 1.06 | 0.23 | 0.005 | 24.4 | 0.3 | static |
| onsets_dense | 21.6 | 0.352 | 0.24 | 1.30 | 0.19 | 0.164 | 24.9 | 0.3 | static |
| gain_3db | 47.9 | 0.396 | 0.91 | 1.39 | 0.66 | 0.172 | 26.1 | 0.8 | - |
| gain_10db | 46.3 | 0.324 | 0.64 | 1.16 | 0.55 | 0.255 | 25.0 | 0.5 | - |
| gain_20db | 31.0 | 0.196 | 0.35 | 0.96 | 0.36 | 0.179 | 24.2 | 0.2 | static |
| crescendo_decrescendo | 6.0 | 0.000 | 0.10 | 0.94 | 0.10 | 0.328 | 23.9 | 0.0 | static |
| same_energy_steady | 54.0 | 0.225 | 1.52 | 1.01 | 1.51 | 0.005 | 30.8 | 0.3 | - |
| same_energy_gapped | 50.1 | 0.445 | 1.51 | 2.05 | 0.74 | 0.019 | 29.2 | 0.3 | - |
| track_transition | 52.7 | 0.278 | 1.25 | 1.21 | 1.04 | 0.073 | 30.5 | 0.9 | - |
| recovery_after_silence | 47.5 | 0.522 | 0.65 | 1.26 | 0.51 | 0.179 | 25.6 | 0.7 | - |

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

