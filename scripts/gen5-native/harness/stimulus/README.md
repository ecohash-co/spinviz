# Controlled-stimulus response suite + render matrix

Evidence product #1 and #2 from `docs/VISUAL-SKILL-PACK-2026-12-28.md`
§3.2. Wave-2 recommendation #4.

## What this is for

`glsl_gate` renders a scene against one 60 s music clip (`profile3.wav`) and
emits `frame rms lum delta sat edge` per frame, plus the opaque composite
reactivity score. Neither answers "does this scene respond to the controls it
is *supposed* to respond to, and rest when it should?".

This directory supplies **synthetic, musically meaningless WAVs** and a runner
that renders a scene against each one, plus a probe that reads back the actual
analyser uniforms (`u_bass…u_phrase`) that drove the frame. The result is a
**behavioural response profile** of the scene to supplied controls:

- digital silence → visual rest (delta ≈ 0, lum steady)
- near-silence (dither, −70 dBFS) → no analyser-floor pumping
- isolated bass / mid / treble events → response is distinguishable per band,
  and `xcorr`/lag shows whether picture follows the onset
- sparse vs dense onsets → bounded response, no runaway under dense material
- same material at −20/−10/−3 dBFS → gain response is bounded and monotonic
- crescendo/decrescendo → luminance/motion tracks the energy arc, not a jump
- same mean energy, steady vs 3×16 s sections with gaps → structure is visible
  (rest in gaps), not forced constant motion
- track transition (bass → 1.5 s digital silence → mid/treble) → no visual
  jump at the boundary and recovery after silence
- recovery after 20 s of silence → post-gap motion returns to pre-gap level

**It tests response to the supplied controls — not musical understanding.**
The gate replicates Android `FFTAnalyzer`/`BeatDetector`; a reflection here
does not prove the controls represent beats or phrases. `u_phrase` is a slow
energy EMA, not a phrase detector.

## Files

| path | what |
|---|---|
| `make_stimuli.py` | deterministic WAV generator (numpy + stdlib `wave`). 15 WAVs, 60 s, 44.1 kHz, stereo, 16-bit PCM — identical format to `~/rig-work/profile3.wav`. |
| `wav/` | generated WAVs + `MANIFEST.tsv` (sha256, bytes, peak, rms, description). 15 × 10.6 MB ≈ 159 MB; **untracked** (regenerate; do not commit). |
| `probe/uniform_timeline.glsl` | meter shader: flat grey encodes one uniform as `sqrt(v)` so gate `lum/255` decodes to `v = (lum/255)²` (8-bit luma grid alone, 1/255 = 0.0039, is too coarse for the real analyser magnitudes: `u_mid`/`u_treble` peak ~0.004–0.015 on band-noise stimuli). Channels 0–6 = bass, mid, treble, energy, beat, slowEnergy, phrase; 7 = 64-tap `u_fft` mean. |
| `run_stimulus_matrix.sh` | rsyncs WAVs + scene to gpu-rig, runs `glsl_gate` per stimulus, runs the 7-channel probe, pulls stats, runs the analyzer. |
| `analyze_stimulus.py` | per-stimulus summary + derived invariants → markdown. |
| `STIMULUS-RESULTS-<scene>.md` | pilot results (see `STIMULUS-RESULTS-candle_choir.md`). |
| `out/<tag>/` | untracked scratch: stats TSVs, uniform timelines, result lines. |
| `../render_matrix.sh` | evidence product #2: frame-schedule equivalence, fixed sections × silence, time jumps, long-form. |

## Regenerate the WAVs

```bash
python3 scripts/gen5-native/harness/stimulus/make_stimuli.py
# → wav/*.wav + wav/MANIFEST.tsv  (deterministic: fixed seeds 9000+i)
python3 scripts/gen5-native/harness/stimulus/make_stimuli.py --out /tmp/stim
```

`profile3.wav` is **not** copied into the repo: it lives on gpu-rig
`~/rig-work/profile3.wav` (sha256 `48da45ab…e37028`), which the skill pack
should reference as the historical reference track for the scorer's protocol.

## Run the suite on one scene

Requires: ssh to `gpu-rig`, `~/rig-work/glsl_gate` (binary, including the
matching `glsl_gate.cpp`, sha256 `5383b66e…52222`), GPU device 1
(RTX 3090). Uses the customary scored-run flags (`--device 1 --fps 30
--frames 1800 --wav <stim> --stats <tsv>`), with dumps off by default.

```bash
scripts/gen5-native/harness/stimulus/run_stimulus_matrix.sh \
    scripts/gen5-native/candle-choir/candle_choir.glsl candle_choir
# env: FPS=30|60  FRAMES=N  UNIFORMS=1|0  DUMP=1|0  KEEP_REMOTE=1
```

Cost on RTX 3090 (measured, candle_choir): 15 scene runs × ~4 s + 15 × 7
probe runs × ~2 s ≈ **5 min** per scene at 30 fps/1800 frames. Output goes to
`out/<tag>/`, the markdown table is copied to `STIMULUS-RESULTS-<tag>.md`
beside this README (untracked or committed as evidence — pilot is kept).

## How to interpret

A "good" response profile is scene-dependent, but the invariants are shared:

| stimulus | expected good response |
|---|---|
| `silence_digital` | `delta` mean ≈ 0 (≤ ~0.05, dither only), `lum` steady. Any design that needs an "alive at quiet" idle must justify a small non-zero rest motion here. |
| `silence_near` | same order as `silence_digital` — the −70 dBFS analyser floor must not pump uniform-driven motion. |
| `bass_only_events`, `mid_only_events`, `treble_only_events` | some response during event windows (`delta_event` > `delta_rest`, `contrast` > 1); the *pattern* should distinguish the bands (e.g. bass→large-scale body, treble→sparkle); `xcorr` > 0 and lag small (0–2 frames expected, up to ~5 allowed). |
| `onsets_sparse` / `onsets_dense` | bounded: dense response has similar peak delta to sparse, not runaway; `strobe` p95 lum jump stays < 30. |
| `gain_20db` / `gain_10db` / `gain_3db` | response (mean delta and/or lum) is **monotonic non-decreasing** with gain (unless the scene intentionally has a floor/gate); no clipping/blowout at −3 dBFS. |
| `crescendo_decrescendo` | luminance/motion rises through 10–20 s and falls 20–30 s; quiet windows match the digital-silence rest state. |
| `same_energy_steady` vs `same_energy_gapped` | same average energy, different structure: gapped track shows the same ~rest level in the 4 s gaps (its `delta_rest`) while steady has no rest — trajectories need not be identical. |
| `track_transition` | 1.5 s digital silence around 26.5–28 s reads as rest; no discontinuity jump at 26.5 s or 28.0 s; post/pre motion ratio ≈ 1 after recovery. |
| `recovery_after_silence` | delta after the 20 s gap returns to pre-gap level (ratio ≈ 1); no lingering state. |
| all | finite output, `lum` not 0 (black) or > 220 (blown), flags not black/blown/strobe on the stimulus runs. |

The uniform timeline (`out/<tag>/uniforms/<stim>.tsv`) reports the *actual*
`u_bass..u_phrase` values the analyser produced for each stimulus; use it to
confirm the gain stage and to separate "scene doesn't react" from "uniform is
flat/mis-scaled" (the Pack-1 probe discipline).

### Scorer-window caveat (important)

`score_reactivity.py` hard-codes the `profile3.wav` 60 s protocol — warmup
0–30 s excluded, HEAD silence 30–35 s, MUSIC 35–55 s, TAIL silence 55–60 s
(frames 900–1049 / 1050–1649 / 1650–1799 at 30 fps). Stimulus WAVs do **not**
share that schedule, so their `score`, `mo`, `ratio`, `dsil`, `rhy`, and
`flags` are arbitrary numbers. The analyzer only prints the scorer's
components as a reproducibility footnote; contrast/recovery/lag here are
computed from windows derived from each stimulus's own schedule. `xcorr`/`lag`
recomputed over the whole file and `strobe`/`lum` are the meaningful scorer
analogues.

## Render matrix (evidence product #2)

`scripts/gen5-native/harness/render_matrix.sh <scene.glsl> [tag]` — see its
header for the exact capability table. Summary of `glsl_gate` (source-verified
2026-12-28, repo copy identical to gpu-rig binary's source):

| matrix axis | gate support | workaround / note |
|---|---|---|
| post off / post on | **no** — single pass, no bloom/feedback/post flag | gate judges the bare scene (contract requires scenes to look acceptable bare). Post-on requires the app engine or a separate post-pass harness; do not claim gate covers post. |
| fixed sections × silence before/between/after | yes — any WAV | uses the stimulus WAVs (`silence_digital`, `track_transition`, `same_energy_gapped`) |
| 30 / 60 fps over identical audio timestamps | yes — `--fps 30 --frames 1800` vs `--fps 60 --frames 3600`; `samples_per_frame = rate/fps` (44100/30 and 44100/60 both exact) | compare `lum` at `t = f/fps`. `u_beat` decays ×0.85 **per render frame** (142 ms @30 vs 71 ms @60 half-life) so beat-shaped response legitimately differs. |
| time jumps to 1 h / 1 day / 7 day | **no `--time-offset` flag** — gate feeds `u_time = frame/fps` from 0 | wrapper generated by `render_matrix.sh`: rewrites every `u_time` token (except the declaration) to `(u_time + OFFSET)` so the gate still sets the uniform. Text transform, not a gate feature. |
| long-form 15–30 min | yes — just `--frames 27000` / `54000` (30 fps) | cost is linear: ~4 s per 1800 frames for `candle_choir` on RTX 3090 → ~60 s for 27 000 frames. Opt-in via `DO_LONG=1`. |
| `--v1` (no slowEnergy/phrase) | yes | matrix runs `same_energy_steady` and `track_transition` with `--v1` |
| width/height | yes — `--width/--height` | default 640×360 |
| dumps at chosen timestamps | yes — `--dump dir --dump-every N` | off by default in the suite (`DUMP=1` enables) |

## Tie-in to the skill pack

The skill pack (built separately under `skills/`) should link to this
directory rather than duplicate it:

- `spinviz-target-truth`: probe kit + uniform-timeline probe; the
  black-screen decision tree references `probe/uniform_timeline.glsl`
  (uniforms flat / NaN / mis-scaled → stop). `render_matrix.sh` time-jump and
  long-form rows belong to the lifecycle/precision checklist.
- `spinviz-musical-mapping`: the "response to controls" invariant table
  above is the executable version of the rest-state, relative-vs-absolute
  gain, saturation-under-dense-onsets, and track-transition rules.
  `STIMULUS-RESULTS-<scene>.md` is required report evidence.

## Caveats / gaps found in `glsl_gate`

- No `--time-offset`; no post-off/on switch; single-pass only.
- `u_tempo` always 0; `u_beat` decay is per render frame (frame-rate
  dependent); `u_slowEnergy`/`u_phrase` are pinned to 0 by `--v1`.
- `glsl_gate` stats do not expose uniform values; the probe shader recovers
  the analysis-rate values via flat-grey luma, but the per-render-frame lerp
  (0.12, beat 0.25) is already applied to the uniforms the scene sees — the
  probe measures exactly what the scene receives.
- Only channel 0 of the WAV is analysed (Android path); RMS column averages
  L+R. Stimulus WAVs write identical L/R.
- No per-frame uniform logging inside the gate itself; no pause/seek/lifecycle.
- Gate is RTX 3090 ES 3.2 at 640×360 — not a target-device fidelity or perf
  measure (Pack 1 covers that).
