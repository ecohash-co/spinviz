# GLSL-GATE — native ambient-shader judging harness (v1, 2026-08-31)

`glsl_gate` renders a SpinViz cinematic/ambient fragment shader headless and
emits the same per-frame stats TSV as `preset_gate` v3, so
`score_reactivity.py` scores ambient GLSL scenes exactly like MilkDrop
presets. Same EGL device-platform setup, WAV parser, stats columns, RESULT
line format, and dump behavior as `preset_gate`.

## Build

    g++ -O2 -o glsl_gate glsl_gate.cpp -lEGL -lGLESv2 -lm

Requires NVIDIA libGLESv2 + /usr/include/GLES2 (both present on gpu-rig).
The context is a real OpenGL ES context (NVIDIA returns ES 3.2, which
compiles version-less GLSL ES 1.00 source — same as the devices' ES3
fallback path). Shaders are compiled RAW, no prepend, exactly like
Android `ShaderRenderer.kt` / tvOS `ShaderGLView.swift`.

## Usage

    # Stage 1 — compile + non-black gate (90 frames, synthetic sine)
    ./glsl_gate --device 1 --frames 90 scene.glsl

    # Stage 2 — scored run (identical protocol to the .milk gate)
    ./glsl_gate --device 1 --fps 30 --frames 1800 --wav profile3.wav \
        --stats out/stats.tsv --dump out --dump-every 300 scene.glsl
    python3 scripts/gen5-native/harness/score_reactivity.py --tsv scene out/stats.tsv

Flags (superset of preset_gate v3): `--frames --fps --wav --stats --dump
--dump-every --device --width --height` plus `--v1` (pins `u_slowEnergy` /
`u_phrase` to 0 — the v1-engine fallback; scenes must still look right) and
`--legacy-beat` (restores the pre-2026-12-28 per-call `×0.85` beat decay and
per-frame 0.25 render lerp for historical score comparison).

Output per shader: `RESULT\t<path>\t<PASS|FAIL>\tlum=<mean>\t<msg|->`.
FAIL = compile/link failure (full GLSL info log on stderr). Stats TSV
columns: `frame rms lum delta sat edge` — unchanged from preset_gate.

## What it replicates (the app contract, cross-checked 2026-08-31)

Sources of truth: `docs/gen5-native-visuals-dossier.md` Appendix A;
Android `visualizer-core` (`ShaderRenderer.kt`, `FFTAnalyzer.kt`,
`BeatDetector.kt`, `ShaderVisualizerRenderer.kt` — the Ambient display
mode path); tvOS `ShaderGLView.swift`, `ShaderAudio.swift`,
`ShaderAudioLogic.swift` (fable-tvos-launch worktree).

- **Vertex shader:** byte-copy of shipped `vertex_quad.glsl`
  (`a_position`/`a_uv` → `v_uv`, 0..1, (0,0) = bottom-left).
- **Uniforms:** `u_time` (fixed-timestep seconds, frame/fps), `u_bass`,
  `u_mid`, `u_treble`, `u_energy`, `u_beat`, `u_tempo` (**always 0** —
  tvOS ships 0; the contract forbids depending on it), `u_resolution`,
  `u_fft` (512×1 GL_LUMINANCE 8-bit), `u_waveform` (1024×1 GL_LUMINANCE
  8-bit, bipolar encode (v+1)/2), `u_slowEnergy`, `u_phrase`.
- **Audio analysis** (Android FFTAnalyzer, bit-faithful): FIRST channel of
  the WAV only (Android reads channel 0; tvOS averages L+R — left-only is
  the judged reference), 1024-pt Hann radix-2 FFT every 1024 samples
  (~47 Hz at 48 k), mags `sqrt(re²+im²)/512` clamped 0..1, bands
  bins 0–5 / 5–85 / 85–341 (20–250 / 250–4000 / 4000–16000 Hz), band
  mean; energy = sum(unclamped mags)/512; EMA α 0.3 at analysis rate.
- **Beat** (Android BeatDetector on simulated time): 64-frame running mean
  of smoothed bass, fire at >1.4×avg with avg>0.01 and 200 ms cooldown,
  snap to 1, time-based decay `0.85^(dt/(1/30 s))` (half-life 142.2 ms at any
  fps), floor 0.01. `--legacy-beat` restores ×0.85/render frame.
- **v2 weather** (tvOS ShaderAudioLogic): `u_slowEnergy` = EMA α 0.015 of
  energy; `u_phrase` = EMA α 0.002 of clamp(0.6·energy + 0.4·bass).
  Fed by default; `--v1` zeroes them (both apps' v1 engines send 0 —
  scenes must declare them but never require nonzero).
- **Render-frame smoothing** (both apps): uniforms lerp toward analysis
  values at 0.12/frame; beat lerp is time-based `1 − 0.75^(dt/(1/30 s))`
  (0.25 at 30 fps; legacy per-frame 0.25 with `--legacy-beat`) — the
  "weather, not strobes" filter.
- **Single pass, bare scene.** No bloom, no feedback: scene shaders are
  forbidden feedback by contract, and the engine post graph (bright-pass →
  Kawase bloom → prev-mix ≤0.4 + grain) has a silent v1 fallback of
  NOTHING, so the contract requires every scene to look acceptable bare.
  The gate judges exactly that bare surface.

## Interpreting scores

`score_reactivity.py` is calibrated on MilkDrop (masterpieces > ambients >
dead controls). Ambient scenes legitimately score LOWER than reactive
.milk heroes — they are designed as slow weather (shipped `aurora_sea`
≈ 20 "static", `ink_water` ≈ 45 at the current calibration; a raw
FFT-bars test shader hits ≈ 77). Use scores to RANK ambient candidates
against each other and against the shipped six, not against the .milk
bar. The sanity flags (black / blown / strobe / static) carry over
unchanged and are the hard gates.

## Etiquette (unchanged)

One render process at a time, 640×360, short runs, `--device 1`
(GATE_DEVICE convention). On EGL/CUDA alloc failure wait 60 s and retry.
Never touch tmux `gatesweep`, `~/rig-work/sweep-gen5/`,
`~/rig-work/allpresets/`.

## Scorer

`score_reactivity.py` is now vendored in this directory (2026-12-28) from gpu-rig
`~/rig-work/score_reactivity.py`; upstream sha256
`d04241cf98dd170bc2533ba7c3b875901cb40ebf11cd7aea705d29c6ae101e5d`,
vendored sha256 `ae205b2690b392d59273b29a61fef0886e84347c03683fbb37196856f27d063e`
(see `scorer_version.txt`). Run from the repo root:

    python3 scripts/gen5-native/harness/score_reactivity.py --tsv <name> <stats.tsv>
    python3 scripts/gen5-native/harness/score_reactivity.py --version

- Metric/input/threshold definitions: `SCORER.md`.
- Controlled-input behaviour (static, noise, flashes, drift, palette-only,
  genuine events): `SCORER-CHARACTERIZATION.md`; reproduce with
  `python3 scripts/gen5-native/harness/characterize_scorer.py`.
- Version convention: each report's Score line appends
  `score_reactivity sha256=<first 16 hex of the vendored script> (upstream <first 16 hex>)`.
- Caveat: the composite score is a **regression/diagnostic signal, not a
  pass/fail target**; controlled inputs show noise (64.6) and constant camera
  drift (56.7) scoring above a coupled onset response (52.6). Use
  `flags = none` as the hard gate and read `xcorr`/`lag`/`ratio`/`rhy`/
  `strobe`/`lum` individually. See proposal §3.2–3.3.

## Files

- `~/rig-work/glsl_gate.cpp`, `~/rig-work/glsl_gate` (binary)
- **Beat-decay fix (2026-12-28):** the repo `glsl_gate.cpp` now matches
  `~/rig-work/glsl_gate.cpp.new` (`--legacy-beat` restores pre-fix
  per-call decay). GPU rig rebuilt binary: `~/rig-work/glsl_gate_new`
  (active legacy binary untouched at `~/rig-work/glsl_gate`; pre-fix copy
  at `~/rig-work/glsl_gate.pre-decay`). Rebuild/switch:
  `cd ~/rig-work && g++ -O2 -x c++ -o glsl_gate_new glsl_gate.cpp.new -lEGL -lGLESv2 -lm`
  then `cp glsl_gate_new glsl_gate` when ready. 30 fps stats are
  byte-identical old vs new; 60 fps beat half-life is 142.2 ms (was 71.1 ms).
- `score_reactivity.py` — vendored reactivity scorer (this dir), with
  `SCORER.md`, `SCORER-CHARACTERIZATION.md`, `characterize_scorer.py`,
  `scorer_version.txt`
- `~/rig-work/test_uniforms.glsl` — smoke-test shader exercising every
  uniform (bands / fft ribbon / waveform trace / beat block / v2 tints)
- `~/rig-work/glsl/` — copies of shipped scene shaders for reference runs
- Repo copy (not committed):
  `./scripts/gen5-native/harness/`

Validated 2026-08-31 (device 1, RTX 3090, driver 580.173.02):
`aurora_sea`, `ink_water`, `abyss_glow`, `nebula_drift` all PASS and
render non-black; full 1800-frame scored runs on aurora_sea / ink_water /
test_uniforms produce scorer output with no format changes.
