# SpinViz Vibe Classifier

Batch-classifies every preset under `projectm-renderer/src/main/assets/presets/` by **vibe**, produces thumbnails for the TV browser, and emits a `vibes.json` the Android app loads at runtime.

## How it works

Per preset:

1. **Convert** `.milk` → butterchurn JSON using the existing `tools/preset-eval/convert-milk.js`.
2. **Render** in a persistent headless Chromium tab (Playwright). A synthetic audio mix (bass pulse + mid pad + sparkle) drives the visualizer so beat-reactive presets actually animate.
3. **Capture** 9 frames at ~0.5s intervals.
4. **Composite** the 9 frames into a 3×3 grid (single image the vision model can read across time).
5. **Classify** via LiteLLM `vision` route (Gemma 4 on build-mac). Strict-JSON response with: `primary_vibe`, `secondary_vibes`, `tags`, `energy`, `calmness`, `palette`, `description`.
6. **Persist** a hero thumbnail (WebP, 512×288) + append the result to `classifications.jsonl` (resumable).

After the batch completes, `vibes.json` is rolled up — presets land in buckets by their primary vibe plus any secondaries.

## Vibe taxonomy

Kept deliberately small (10 + `other`) so the model commits:

`chill`, `trippy`, `neon`, `cosmic`, `geometric`, `reactive`, `dreamy`, `strobe`, `retro`, `minimal`, `other`

## Usage

```bash
# First run: creates venv, installs Playwright + Chromium + Pillow + aiohttp.
./run.sh --limit 20                # smoke test — ~2 minutes
./run.sh --categories ambient      # process only one folder
./run.sh                           # full 9,819 (multi-hour; overnight)
./run.sh --workers 8 --vision-concurrency 12   # push harder on the homelab
./run.sh --keep-grids              # save the 3x3 grids for QA
./run.sh --retry-failed            # re-attempt prior failures
```

The script is **resumable** — `classifications.jsonl` is read on startup and already-classified preset ids are skipped. Safe to Ctrl-C and re-run.

## Output layout

```
output/
├── classifications.jsonl        # one preset per line
├── vibes.json                   # browser bundle, grouped by vibe
├── thumbs/<category>/*.webp     # hero thumbnails (512×288)
└── grids/<category>/*.jpg       # (only with --keep-grids) 3x3 QA images
```

## Hardware notes

- `VISION_MODEL=vision` → LiteLLM routes to Gemma 4-26B-A4B (LM Studio on build-mac+epi).
- 4 Playwright workers keeps Chromium RAM <1GB. Bump `--workers` if you have more cores.
- Vision throughput is the bottleneck: ~3-5s per preset even with `--vision-concurrency 12`.
- Rough ETA for 9,819 presets at default settings: **4-6 hours**.
- All data stays local — the only network hit is to the LiteLLM proxy on the local server.

## After the batch

The `output/vibes.json` bundle and `output/thumbs/` tree are what the Android app consumes. Shipping plan: bundle ~500 top presets' thumbs in the APK, lazy-load the rest from a local Traefik route pointed at the full `thumbs/` tree.

## On-device thumbnail pipeline (preferred for faithful renders)

Butterchurn is a JS port of projectM with feature gaps — many presets (especially SpinViz's custom ambient EEL/comp-shader work) render as black squares on the web side but render correctly on the actual TV.

For a faithful thumbnail library, use the Android capture pipeline:

```bash
# 1. From the android-tv/ dir: push the current APK to a TV and let it
#    iterate every preset overnight. Resumable; safe to Ctrl-C.
./capture-thumbs.sh 192.168.1.XXX

# 2. Pull the rendered thumbnails back to the workstation:
./capture-thumbs.sh 192.168.1.XXX --pull-only

# 3. Run the vision classifier against the TV-rendered grids (no web render):
cd tools/vibe-classifier
./run.sh --classify-thumbs output/on-device-thumbs/thumbs
```

Output lands in the same `output/classifications.jsonl` + `output/vibes.json` so the downstream app code doesn't care which pipeline produced the thumbnails. Hybrid runs work — let butterchurn handle what it can, then run the on-device pass scoped to failures.
