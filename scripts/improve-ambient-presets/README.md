# Ambient preset improvement pipeline

**2026-08-15** — All 28 SpinViz ambient `.milk` presets were rewritten via the homelab
`coder` route (Qwen3.8-27B on gpu-rig `:8006`), replacing the first-generation
machine-generated set in both platform dirs. Homelab session log:
`homelab/sessions/2026-08-14-qwen38-27b-research.md` (model context).

## Why the old set was weak

All shared one template with the same defects:
- **Dead warp pass** (`ret = tex2D(sampler_main, uv)`) — zero frame feedback, so no
  trails/accumulated motion. MilkDrop's whole aesthetic is the feedback loop.
- **No per_frame EEL** — no smoothed audio envelopes, no q-vars, no state.
- **Brightness-pumping** (`color *= vol`) instead of real audio mapping.
- TV-panel banding (no dithering), unbounded `time` in tex coords (precision drift
  over an evening of runtime).

## What the improved set has

- Real feedback: 18 presets with custom warp shaders (noise displacement, zoom
  drift, decay), 10 using fixed-function feedback (`fDecay` 0.96–0.975 + zoom/warp
  config). *(Rothko was hand-written — near-static color fields defeated the model twice.)*
- Smoothed q-var envelopes in per_frame (bass→structure, mid→color, treb→detail),
  `frac()`-wrapped phases, dithering before output.

## Files

- `PROMPT.md` — the model prompt. Battle-tested: encodes the projectM 4.1/GLES 3.0
  HLSL-subset constraints, compile-killer rules (never redeclare `uv`; config keys
  like `fDecay` are NOT shader uniforms), and a mandatory design checklist.
- `run.sh` — runner. Calls LiteLLM `coder` (`max_tokens=16000` — thinking model,
  small budgets return EMPTY content), extracts the fenced output, validates
  (rejects passthrough warps / thin EEL / truncation), strips empty numbered lines
  and **renumbers sequentially** (projectM stops at numbering gaps), retries once.
  Usage: `./run.sh` (all, skips existing) or `./run.sh "Nebula" "Rothko"`.
- `improved/` — generated output (what was copied into the app dirs).
- `critiques/` — the model's per-preset diagnosis.
- `sweep.log` — last full run.

## Shipping a new preset set

1. Copy keepers into **both** dirs:
   `apple-tv/SpinVizTV/presets/ambient/` and
   `android-tv/projectm-renderer/src/main/assets/presets/ambient/`
2. **Bump `PresetExtractor.VERSION`** (`android-tv/projectm-renderer/.../PresetExtractor.kt`)
   — assets are extracted to local storage once and cached; without the bump,
   devices never re-extract and keep showing the old presets.
3. Android: `android-tv/build.sh` then `android-tv/deploy.sh <tv-ip>`
   (Kitchen 192.168.1.20, Bedroom 192.168.1.21).
4. Apple TV: rebuild/deploy `SpinVizTV` via Xcode on a Mac (presets are bundle
   resources; no extractor-version equivalent documented — verify on device).

### ⚠️ Runtime blacklist survives rewrites (name-keyed)

Each device keeps `files/runtime_dead_presets.txt` (black-frame detector,
`RuntimeDeadPresets.kt`) and the extractor UNIONS it with the bundled dead
list — so a preset blacklisted under its old broken version stays pruned
after a rewrite **under the same filename** (hit 2026-08-15: old Glacier +
Great Wave were device-blacklisted; the rewrites vanished silently — 26/28
extracted). After shipping rewritten presets, check the device blacklist:

```
adb -s <tv> shell "run-as co.ecohash.spinviz cat files/runtime_dead_presets.txt"
# remove stale entries, delete cache/presets/preset_version, force-stop + relaunch
```

Proper fix (TODO): key runtime-dead entries by content hash, or drop entries
whose bundled content changed at VERSION-bump extraction.

### Other extraction landmines (both fixed in code 2026-08-15, kept for context)

- Migration shortcut used to stamp new VERSIONs without re-extracting
  (pinned to pre-v11 now; that's why VERSION jumped 11→13).
- Re-extraction used to downgrade grandfathered FULL libraries to STARTER
  (`PresetPack.resolve` now keeps FULL when space allows).
