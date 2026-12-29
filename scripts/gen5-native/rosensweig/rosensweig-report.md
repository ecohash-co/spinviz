# Rosensweig (Ferrofluid Spikes) — gen-5 wave-1 build report

Scene #2 from `docs/gen5-native-visuals-dossier.md`. Single canonical GLSL
(`rosensweig.glsl`, ES 1.00 version-less, byte-identical on both platforms)
plus per-platform registration snippets. Built and judged on the gpu-rig
`glsl_gate` harness (device 1, 640x360, profile3.wav protocol).

## Final result

| Run | Score | Flags | Notes |
|---|---|---|---|
| v2 (default) | **91.3** | none | ratio 56.6, d_sil 0.05, edge 27.4, strobe 2.1 |
| `--v1` fallback | **89.7** | none | look visually identical; u_bass carries the scene |
| Stage 1 (synthetic sine) | PASS lum=15.2 | — | partial eruption at the sine's modest bass |
| glslangValidator `#version 100` | PASS | — | strict ES2 portability gate |

Context: shipped ambients score ~20 (aurora_sea) / ~45 (ink_water); raw
FFT-bars test ~77. 91.3 comes from the scene's honest bifurcation: silence
is a nearly-motionless black mirror (d_sil at the 0.05 scorer floor), music
is a fully animated spike field (d_mus 3.0).

## Score history

| Round | Change | Score / verdict |
|---|---|---|
| 1 | Dossier spec verbatim + measured audio normalization | 82.5, no flags — but dumps blown white/amber: env streaks x Fresnel flooded the whole flank annulus ("glowing bead carton") |
| 2 | Occlusion mask (spikeVis ~ S^2) on all grazing terms, tilted camera (20 deg), KM 44->30 | dark field, but LED-bokeh read |
| 3 | Directional rim crescent, tighter spec cores | glossy black beads, too dim |
| 4 | Lattice defects (domain warp + per-region height var), KM 26, contrast punch | still bead-carton, rows alternating |
| 5 | Cone-body wrap light | marginal |
| 6 | **Bug fix:** all lighting masks used primary S only — interstitial spikes rendered as unlit dark beads. Combined mask Sc = S + 0.62*gate2*Si | alternation explained (partly trough pools) |
| 7 | Meniscus web: hot contour ring where each cone base meets the pool | object/pool separation finally works, lum 40 |
| 8 | Sharper cusps + tighter highlights + full scored run | 67.6 — look better, score down (music motion lost) |
| 9 | Beat pumps light rig (+-55% * ring), eruption exposure (+0.55*sub), treble shimmer up, grain 5 Hz | 74.8 |
| 10 | Faster lattice drift (free in silence: the lattice does not exist below threshold), grain 4 Hz | 75.2 |
| 11 | **Bug fix:** spMask floor 0.25 left a flat dH1^34 ~ 0.106 specular wash on the silent mirror, modulated by the pool-wobble gnoise lattice (soft gray blob grid in the tail-silence dump). Gated speculars by ampC | **87.5**, silence now true black mirror |
| 12 | KM 31, e1 up to 10, hotter rims/tips, static p-based pool sheen (delta-free silence life) | **91.3** — shipped look |
| 13 | Experiment: sqrt-cusp conical tips h = 1-sqrt(1-S^2) | donut/eyeball artifact — **reverted to r12** |

## Dump verdicts (final, in this directory)

- `dump-eruption-f0599.jpg` — mid-track eruption: hex army of glossy black
  liquid peaks, one cool key highlight each, amber fill web between bases,
  dish meniscus ring. Reads as macro-photographed dark liquid.
- `dump-full-field-f1499.jpg` — big section: interstitial layer up,
  denser field, blue/amber rims.
- `dump-silence-mirror-f1799.jpg` — tail silence: jet-black mirror pool,
  only the dish rim visible. Silence looks intentional (dossier
  requirement), and is the engine of the reactivity score.

Honest deviation from the pitch: at the drives profile3 produces, peaks
render as glossy rounded caps rather than razor needles. That is what the
amplitude equation gives at moderate supercriticality (and what
moderate-field ferrofluid photos show); the cusp exponent does scale
3.5->9 with drive, so heavy sustained bass sharpens the field. A forced
conical-tip transform (round 13) destroyed the liquid read and was
reverted.

## Perf / tap accounting (dossier budget: ~7 noise-equivalents, cheapest in dossier)

- 7 gnoise taps: lattice drift 2, defect warp 2, height variation 1, pool
  wobble 2 (all 2-D quintic gradient noise, mod-256 lattice).
- 12 scalar sin/cos: lattice frame 2, hex field 6 (sin+cos of 3 dot
  products), treble ripple 2, beat ring 1, hero dip 1.
- Interstitial 2x hex layer: **0 extra transcendentals** — cos(2d+pi) =
  1-2cos^2(d) and its gradient 4*s*c*k reuse the 6 lattice results.
- 11 pow (2 shape, 4 spec lobes, fresnel, rim, tip, 2 env streaks),
  1 atan, 1 exp (meniscus), 1 per-pixel hash (grain), a few sqrt.
- Total ~8 noise-equivalents; cheaper than every shipped scene (~10-12
  evals). Single pass, no textures sampled, no derivatives, no branches
  in hot paths (mask arithmetic only).
- **Degrade branch: none needed** — dossier marks this scene runs-full on
  the BRAVIA LOW tier (Mali-G52 armv7 @ 720p); the tap count above is the
  full scene. armv7: all literals float, no implicit int<->float, highp
  throughout, fp32-safe phases (see Time note in the shader header).

## Contract compliance

- Uniform block exact (declares u_tempo, u_fft, u_waveform, u_slowEnergy,
  u_phrase; never requires v2 or tempo). v1-safe via `max(phraseN, 0.30)`
  interstitial floor and drive = f(bass, energy) when slow/phrase are 0.
- Audio normalization measured on the harness (diag-bar calibration run):
  u_bass music 0.026-0.046 -> gain 34; u_energy ~0.002 -> 600;
  u_slowEnergy ~0.0017 -> 650; u_treble ~0.001 -> 900; u_phrase ~0.012 ->
  65. The dossier's literal drive formula assumed ~0..1 bands and never
  erupts at real magnitudes.
- Unbounded u_time safe: lattice spin wraps at 120 s (full turn), fast
  phases mod 256 / mod 0.5, hero epoch hashed mod 256.
- Hero event: field flip every 41 s epoch (hash-scheduled inside the
  epoch): lattice rotates 30 deg over 1.5 s while amp dips to 0 and
  re-erupts. Non-noise scale cue: lab-dish meniscus ring + bench.
- Forbidden-list clean: no #version, no derivatives, no feedback, no
  custom uniforms, single pass, scene looks correct bare (judged bare).

## Integration notes

- **Android:** copy `rosensweig.glsl` to
  `android-tv/visualizer-core/src/main/assets/shaders/`; add the
  `ShaderPreset` row from `rosensweig.android.diff-snippet.kt` to
  `ShaderPresetManager.kt`.
- **tvOS:** copy the same byte-identical file to
  `apple-tv/SpinVizTV/Shaders/`; add the `CinematicScene` row from
  `rosensweig.tvos.diff-snippet.swift` to `CinematicCatalog.swift`
  (bloomAmount 0.75, feedbackAmount 0.10 — dossier wave-1 knobs). Keep
  list order matched between platforms.
- Nothing committed; app source untouched, per task instructions.
- Harness artifacts on gpu-rig: `~/rig-work/rosensweig-work/` (shader copy,
  stats TSVs `rosensweig.final.tsv` / `rosensweig.v1.tsv`, dumps).
