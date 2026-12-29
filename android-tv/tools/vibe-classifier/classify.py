#!/usr/bin/env python3
"""
Batch vibe classifier for SpinViz presets.

Pipeline, per preset:
  1. Load .milk → butterchurn JSON (via existing convert-milk.js)
  2. Render in a persistent headless Chromium (Playwright)
  3. Capture 9 frames at ~0.5s intervals, composite into a 3x3 grid
  4. Save a smaller hero thumbnail (webp)
  5. Send the grid to the vision model (LiteLLM `vision` route) with a
     classification prompt expecting strict JSON output
  6. Append result to classifications.jsonl (resumable — skip presets
     already present)

Scaling:
  - N parallel Playwright workers (default 4).
  - Each worker = one Chromium instance, one tab reused across presets.
  - Vision calls run concurrently with each worker (an async semaphore
    caps total concurrent vision calls so we don't thrash LiteLLM).

Output layout:
  output/
    classifications.jsonl         # one preset per line
    thumbs/<category>/*.webp      # hero thumbnails, 512x288
    grids/<category>/*.jpg        # grid PNGs (optional --keep-grids)
    vibes.json                    # derived bundle grouped by primary vibe

Run:
    python3 classify.py --limit 20         # smoke test
    python3 classify.py                    # full 9,819 batch
"""

from __future__ import annotations

import argparse
import asyncio
import base64
import dataclasses
import io
import json
import os
import re
import subprocess
import sys
import time
from pathlib import Path
from typing import Any

from PIL import Image
import aiohttp
from playwright.async_api import async_playwright, Page, Browser


# ---------------------------------------------------------------------------
# Configuration
# ---------------------------------------------------------------------------

TOOL_DIR = Path(__file__).resolve().parent
PROJECT_ROOT = TOOL_DIR.parent.parent
PRESETS_DIR = PROJECT_ROOT / "projectm-renderer" / "src" / "main" / "assets" / "presets"
CONVERTER = PROJECT_ROOT / "tools" / "preset-eval" / "convert-milk.js"

# Vision taxonomy — kept small so the model commits to a decisive label
# rather than hedging. "other" is a pressure-release valve for truly
# novel presets; we expect <5% to land there.
VIBES = [
    ("chill",      "Chill",         "Slow, gentle motion, soft palette"),
    ("trippy",     "Trippy",        "Psychedelic, morphing, kaleidoscope"),
    ("neon",       "Neon",          "Vivid, sharp contrast, lines and glow"),
    ("cosmic",     "Cosmic",        "Space, starfield, nebula, drift"),
    ("geometric",  "Geometric",     "Shapes, symmetry, precise patterns"),
    ("reactive",   "Reactive",      "Clearly beat-synced bursts and pulses"),
    ("dreamy",     "Dreamy",        "Soft, blurred, watercolor, flowing"),
    ("strobe",     "Strobe",        "High-contrast, flashy, intense"),
    ("retro",      "Retro",         "80s arcade, grid, retrowave"),
    ("minimal",    "Minimal",       "Simple, sparse, elegant"),
    ("other",      "Other",         "Doesn't fit the other buckets"),
]
VIBE_IDS = [v[0] for v in VIBES]

RENDER_URL = "http://localhost:8788/vibe-classifier/render.html"
LITELLM_URL = "http://localhost:4000/v1/chat/completions"
LITELLM_KEY = os.environ.get("LITELLM_KEY")  # Infisical/env; no hardcoded fallback
# Qwen3.6 (vision-gpu-rig) doesn't burn a huge reasoning preamble the way Gemma 4
# does, so it returns JSON fast and on-budget. Override via env if needed.
VISION_MODEL = os.environ.get("VISION_MODEL", "vision-gpu-rig")

DEFAULT_WORKERS = 4
DEFAULT_VISION_CONCURRENCY = 6

# Rendering — 9 frames across ~5 seconds post-warmup.
WARMUP_MS = 800
FRAME_INTERVAL_MS = 500
FRAMES_PER_PRESET = 9
CANVAS_W, CANVAS_H = 512, 288  # matches TV 16:9 thumbnails

# Grid: 3x3 composite for vision (so it's a single image the model can
# reason across temporally). Downscale cells slightly to keep the
# grid image under the LiteLLM max_tokens budget.
GRID_CELL_W, GRID_CELL_H = 256, 144


# ---------------------------------------------------------------------------
# Data types
# ---------------------------------------------------------------------------

@dataclasses.dataclass
class Preset:
    path: Path
    category: str  # e.g. "particles"
    stem: str      # filename without extension

    @property
    def rel_id(self) -> str:
        return f"{self.category}/{self.stem}"


@dataclasses.dataclass
class VisionResult:
    primary_vibe: str
    secondary_vibes: list[str]
    tags: list[str]
    energy: int       # 1..5
    calmness: int     # 1..5
    palette: list[str]  # hex colors
    description: str

    def to_dict(self) -> dict[str, Any]:
        return dataclasses.asdict(self)


# ---------------------------------------------------------------------------
# File discovery + .milk → JSON conversion
# ---------------------------------------------------------------------------

def discover_presets(limit: int | None, categories: list[str] | None) -> list[Preset]:
    out = []
    for cat_dir in sorted(PRESETS_DIR.iterdir()):
        if not cat_dir.is_dir():
            continue
        if categories and cat_dir.name not in categories:
            continue
        for milk in sorted(cat_dir.glob("*.milk")):
            out.append(Preset(path=milk, category=cat_dir.name, stem=milk.stem))
            if limit and len(out) >= limit:
                return out
    return out


def convert_milk_to_json(preset: Preset) -> str | None:
    """Return butterchurn-compatible JSON, or None on conversion failure."""
    try:
        result = subprocess.run(
            ["node", str(CONVERTER), str(preset.path)],
            capture_output=True, text=True, timeout=15,
        )
        if result.returncode != 0 or result.stdout.startswith("ERROR"):
            return None
        return result.stdout
    except Exception:
        return None


# ---------------------------------------------------------------------------
# Rendering worker
# ---------------------------------------------------------------------------

async def render_and_capture(page: Page, preset_json: str) -> list[bytes] | None:
    """Load a preset and capture [FRAMES_PER_PRESET] PNG frames.

    Returns the raw PNG bytes for each frame, or None on render error.
    """
    # Escape the JSON for injection via page.evaluate (avoids URL size limits).
    await page.evaluate("json => window.__loadPreset(json)", preset_json)

    # Wait for warmup + readiness.
    try:
        await page.wait_for_function(
            "() => window.__renderReady === true || window.__renderError",
            timeout=5_000,
        )
    except Exception:
        return None
    err = await page.evaluate("() => window.__renderError")
    if err:
        return None

    await asyncio.sleep(WARMUP_MS / 1000)

    frames: list[bytes] = []
    for _ in range(FRAMES_PER_PRESET):
        png = await page.locator("#canvas").screenshot(type="png")
        frames.append(png)
        await asyncio.sleep(FRAME_INTERVAL_MS / 1000)
    return frames


def build_grid(frames: list[bytes]) -> tuple[bytes, bytes]:
    """Return (grid_jpg_bytes, hero_webp_bytes).

    Grid: 3x3 composite at GRID_CELL_W × GRID_CELL_H per cell.
    Hero: the middle frame (frame 4, index), downscaled to CANVAS_W × CANVAS_H.
    """
    images = [Image.open(io.BytesIO(b)).convert("RGB") for b in frames]

    # Hero = middle frame, already at CANVAS_W × CANVAS_H.
    hero = images[len(images) // 2]

    # Grid: resize each cell, paste into 3x3.
    grid = Image.new("RGB", (GRID_CELL_W * 3, GRID_CELL_H * 3), (0, 0, 0))
    for idx, img in enumerate(images[:9]):
        cell = img.resize((GRID_CELL_W, GRID_CELL_H), Image.LANCZOS)
        row, col = divmod(idx, 3)
        grid.paste(cell, (col * GRID_CELL_W, row * GRID_CELL_H))

    grid_buf = io.BytesIO()
    grid.save(grid_buf, format="JPEG", quality=82)

    hero_buf = io.BytesIO()
    hero.save(hero_buf, format="WEBP", quality=80, method=4)

    return grid_buf.getvalue(), hero_buf.getvalue()


# ---------------------------------------------------------------------------
# Vision classification
# ---------------------------------------------------------------------------

VISION_PROMPT = f"""Classify this music visualizer preset.

The attached image is a 3x3 grid of nine frames captured across ~5 seconds of animation, read left-to-right, top-to-bottom. Judge based on ALL nine frames (motion, color, density).

CRITICAL: Respond with ONE JSON OBJECT. No explanation, no prose, no analysis commentary, no markdown code fences, no preamble. Start your reply with `{{` and end with `}}`. Anything else will be discarded.

Required JSON fields:
- "primary_vibe": one of {VIBE_IDS}
- "secondary_vibes": 0 to 2 additional ids from the same list (never duplicate primary)
- "tags": 3 to 5 lowercase single-word or hyphenated tags that describe the preset
- "energy": integer 1 (still/static) to 5 (frenetic/explosive)
- "calmness": integer 1 (chaotic) to 5 (serene)
- "palette": 3 to 5 dominant hex colors observed, format "#RRGGBB"
- "description": one short sentence (<= 20 words) describing the visual experience

Vibe guide:
- chill: slow, gentle, pastel, easy on the eyes
- trippy: psychedelic, kaleidoscope, morphing, hypnotic
- neon: vivid saturated colors, sharp edges, glow
- cosmic: starfield, nebula, space drift
- geometric: precise shapes, symmetry, grids, tessellations
- reactive: clearly beat-synced bursts (not just steady motion)
- dreamy: blurred, soft, watercolor, flowing without sharp edges
- strobe: high-contrast flashes, intense, possibly epilepsy risk
- retro: 80s arcade, scanlines, grid horizon, synthwave
- minimal: sparse, lots of negative space, refined
- other: does not fit ANY of the above
"""


async def classify_vision(session: aiohttp.ClientSession, grid_jpg: bytes,
                          timeout_s: int = 90) -> VisionResult | None:
    if not LITELLM_KEY:
        print("  vision skipped: LITELLM_KEY is required (Infisical/env)", flush=True)
        return None
    img_b64 = base64.b64encode(grid_jpg).decode()
    payload = {
        "model": VISION_MODEL,
        "messages": [{
            "role": "user",
            "content": [
                {"type": "text", "text": VISION_PROMPT},
                {"type": "image_url", "image_url": {"url": f"data:image/jpeg;base64,{img_b64}"}},
            ],
        }],
        # Gemma 4 uses a `reasoning_content` channel before emitting the final
        # `content` — generous budget so thinking doesn't starve the answer.
        "max_tokens": 1500,
        "temperature": 0.2,
    }
    headers = {
        "Authorization": f"Bearer {LITELLM_KEY}",
        "Content-Type": "application/json",
    }
    try:
        async with session.post(LITELLM_URL, headers=headers, json=payload,
                                timeout=aiohttp.ClientTimeout(total=timeout_s)) as resp:
            if resp.status != 200:
                body_text = await resp.text()
                print(f"  vision http {resp.status}: {body_text[:200]}", flush=True)
                return None
            body = await resp.json()
            content = body["choices"][0]["message"]["content"].strip()
            finish = body["choices"][0].get("finish_reason")
            if not content or finish != "stop":
                print(f"  vision finish={finish} len={len(content)} head={content[:80]!r}", flush=True)
    except Exception as e:
        print(f"  vision exception: {e}", flush=True)
        return None

    parsed = parse_vision_json(content)
    if parsed is None:
        print(f"  vision parse failed; raw={content[:200]!r}", flush=True)
    return parsed


def parse_vision_json(content: str) -> VisionResult | None:
    # Model sometimes wraps in ```json fences despite instructions.
    content = re.sub(r"^```(?:json)?\s*|\s*```\s*$", "", content.strip(),
                     flags=re.MULTILINE)
    # Sometimes it emits a leading "Here is..." — find the first {.
    first = content.find("{")
    last = content.rfind("}")
    if first < 0 or last < 0:
        return None
    try:
        data = json.loads(content[first:last + 1])
    except Exception:
        return None

    primary = str(data.get("primary_vibe", "other")).lower()
    if primary not in VIBE_IDS:
        primary = "other"

    secondary_raw = data.get("secondary_vibes") or []
    secondary = [s.lower() for s in secondary_raw
                 if isinstance(s, str) and s.lower() in VIBE_IDS and s.lower() != primary]
    secondary = secondary[:2]

    tags = [t.lower() for t in (data.get("tags") or []) if isinstance(t, str)][:5]

    def as_int(v, lo, hi, default):
        try:
            n = int(v)
            return max(lo, min(hi, n))
        except Exception:
            return default

    palette_raw = data.get("palette") or []
    palette = [p for p in palette_raw
               if isinstance(p, str) and re.fullmatch(r"#[0-9A-Fa-f]{6}", p)][:5]

    desc = str(data.get("description", "")).strip()[:200]

    return VisionResult(
        primary_vibe=primary,
        secondary_vibes=secondary,
        tags=tags,
        energy=as_int(data.get("energy"), 1, 5, 3),
        calmness=as_int(data.get("calmness"), 1, 5, 3),
        palette=palette,
        description=desc,
    )


# ---------------------------------------------------------------------------
# Worker coroutine
# ---------------------------------------------------------------------------

async def worker(
    worker_id: int,
    browser: Browser,
    session: aiohttp.ClientSession,
    vision_sem: asyncio.Semaphore,
    queue: asyncio.Queue[Preset | None],
    out_dir: Path,
    keep_grids: bool,
    results_file,
    results_lock: asyncio.Lock,
    stats: dict[str, int],
):
    ctx = await browser.new_context(
        viewport={"width": CANVAS_W, "height": CANVAS_H},
        user_agent="HeadlessChrome/SpinVizClassifier",
    )
    page = await ctx.new_page()
    page.set_default_timeout(15_000)
    await page.goto(RENDER_URL, wait_until="networkidle")

    while True:
        preset: Preset | None = await queue.get()
        if preset is None:
            queue.task_done()
            break

        try:
            record = await process_one(
                preset=preset, page=page, session=session,
                vision_sem=vision_sem, out_dir=out_dir, keep_grids=keep_grids,
            )
            async with results_lock:
                results_file.write(json.dumps(record) + "\n")
                results_file.flush()
            stats["done"] += 1
            if record.get("ok"):
                stats["ok"] += 1
            else:
                stats["failed"] += 1
            if stats["done"] % 10 == 0 or stats["done"] == stats["total"]:
                elapsed = time.time() - stats["start"]
                rate = stats["done"] / max(elapsed, 1)
                eta_s = (stats["total"] - stats["done"]) / max(rate, 0.01)
                print(f"[{stats['done']}/{stats['total']}] "
                      f"ok={stats['ok']} failed={stats['failed']} "
                      f"rate={rate:.2f}/s eta={eta_s/60:.1f}m",
                      flush=True)
        finally:
            queue.task_done()

    await page.close()
    await ctx.close()


async def process_one(
    preset: Preset, page: Page, session: aiohttp.ClientSession,
    vision_sem: asyncio.Semaphore, out_dir: Path, keep_grids: bool,
) -> dict[str, Any]:
    record: dict[str, Any] = {
        "id": preset.rel_id,
        "category": preset.category,
        "stem": preset.stem,
        "ok": False,
    }

    preset_json = convert_milk_to_json(preset)
    if preset_json is None:
        record["error"] = "convert_failed"
        return record

    frames = await render_and_capture(page, preset_json)
    if not frames:
        record["error"] = "render_failed"
        return record

    grid_jpg, hero_webp = build_grid(frames)

    # Persist thumbnail to disk (lazy-loaded by the app browser later).
    thumb_dir = out_dir / "thumbs" / preset.category
    thumb_dir.mkdir(parents=True, exist_ok=True)
    thumb_path = thumb_dir / f"{safe_name(preset.stem)}.webp"
    thumb_path.write_bytes(hero_webp)
    record["thumbnail"] = str(thumb_path.relative_to(out_dir))

    if keep_grids:
        grid_dir = out_dir / "grids" / preset.category
        grid_dir.mkdir(parents=True, exist_ok=True)
        (grid_dir / f"{safe_name(preset.stem)}.jpg").write_bytes(grid_jpg)

    async with vision_sem:
        result = await classify_vision(session, grid_jpg)
    if result is None:
        record["error"] = "vision_failed"
        return record

    record.update(result.to_dict())
    record["ok"] = True
    return record


def safe_name(stem: str) -> str:
    # Keep it filesystem-safe across Android/Linux/macOS. Butterchurn
    # filenames are all over the place (spaces, em dashes, parens).
    return re.sub(r"[^A-Za-z0-9._-]+", "_", stem)[:120]


# ---------------------------------------------------------------------------
# Orchestration
# ---------------------------------------------------------------------------

def load_existing(jsonl_path: Path) -> set[str]:
    if not jsonl_path.exists():
        return set()
    done = set()
    for line in jsonl_path.read_text().splitlines():
        try:
            rec = json.loads(line)
            if rec.get("ok"):
                done.add(rec["id"])
        except Exception:
            continue
    return done


def start_http_server(port: int = 8788) -> subprocess.Popen:
    """Serve tools/ so render.html can pull butterchurn from preset-eval/."""
    tools_dir = TOOL_DIR.parent  # .../tools
    return subprocess.Popen(
        [sys.executable, "-m", "http.server", str(port), "--bind", "127.0.0.1"],
        cwd=str(tools_dir), stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL,
    )


async def main():
    parser = argparse.ArgumentParser()
    parser.add_argument("--limit", type=int, default=None,
                        help="Process only the first N presets (for smoke tests).")
    parser.add_argument("--workers", type=int, default=DEFAULT_WORKERS,
                        help="Parallel Chromium workers.")
    parser.add_argument("--vision-concurrency", type=int, default=DEFAULT_VISION_CONCURRENCY,
                        help="Max concurrent vision API calls.")
    parser.add_argument("--categories", nargs="*", default=None,
                        help="Only process these category folders.")
    parser.add_argument("--output", type=Path, default=TOOL_DIR / "output",
                        help="Output directory.")
    parser.add_argument("--keep-grids", action="store_true",
                        help="Keep the 3x3 grid JPGs (useful for QA).")
    parser.add_argument("--retry-failed", action="store_true",
                        help="Re-attempt previously-failed entries.")
    parser.add_argument("--classify-thumbs", type=Path, default=None,
                        help="Skip web rendering; classify an existing on-device thumb tree "
                             "(produced by capture-thumbs.sh). The path should contain an "
                             "index.jsonl and <category>/ subfolders with *_grid.jpg files.")
    args = parser.parse_args()

    if not LITELLM_KEY:
        print(
            "LITELLM_KEY is required (Infisical/env; no hardcoded fallback)",
            file=sys.stderr,
        )
        return 1

    if args.classify_thumbs is not None:
        return await classify_existing_thumbs(
            src_dir=args.classify_thumbs,
            out_dir=args.output,
            vision_concurrency=args.vision_concurrency,
            limit=args.limit,
            retry_failed=args.retry_failed,
        )

    out_dir: Path = args.output
    out_dir.mkdir(parents=True, exist_ok=True)
    jsonl_path = out_dir / "classifications.jsonl"

    presets = discover_presets(args.limit, args.categories)
    if not presets:
        print("No presets found.", file=sys.stderr)
        return 1

    done_ids = load_existing(jsonl_path) if not args.retry_failed else set()
    pending = [p for p in presets if p.rel_id not in done_ids]
    print(f"Total={len(presets)} already_done={len(done_ids)} pending={len(pending)}")
    if not pending:
        print("Nothing to do.")
        emit_vibes_json(out_dir)
        return 0

    server = start_http_server()
    try:
        # Give the http server a moment to come up.
        await asyncio.sleep(0.5)

        async with async_playwright() as pw:
            browser = await pw.chromium.launch(
                headless=True,
                args=[
                    "--no-sandbox",
                    "--disable-gpu-vsync",
                    "--autoplay-policy=no-user-gesture-required",
                ],
            )
            queue: asyncio.Queue[Preset | None] = asyncio.Queue()
            for p in pending:
                queue.put_nowait(p)
            for _ in range(args.workers):
                queue.put_nowait(None)  # sentinel per worker

            stats = {"total": len(pending), "done": 0, "ok": 0, "failed": 0,
                     "start": time.time()}
            results_lock = asyncio.Lock()

            with jsonl_path.open("a", encoding="utf-8") as results_file:
                async with aiohttp.ClientSession() as session:
                    vision_sem = asyncio.Semaphore(args.vision_concurrency)
                    workers = [asyncio.create_task(worker(
                        worker_id=i, browser=browser, session=session,
                        vision_sem=vision_sem, queue=queue, out_dir=out_dir,
                        keep_grids=args.keep_grids,
                        results_file=results_file, results_lock=results_lock,
                        stats=stats,
                    )) for i in range(args.workers)]
                    await asyncio.gather(*workers)

            await browser.close()

        emit_vibes_json(out_dir)
        return 0
    finally:
        server.terminate()
        try:
            server.wait(timeout=5)
        except subprocess.TimeoutExpired:
            server.kill()


async def classify_existing_thumbs(src_dir: Path, out_dir: Path,
                                   vision_concurrency: int,
                                   limit: int | None,
                                   retry_failed: bool) -> int:
    """Second-pass classifier: consumes TV-rendered grid JPGs and runs only
    the vision step. Used after [capture-thumbs.sh] has produced real
    projectM renderings on an Android TV, which are faithful in a way that
    butterchurn's web-side renders aren't for EEL/comp-shader presets.
    """
    src_dir = src_dir.resolve()
    index_file = src_dir / "index.jsonl"
    if not index_file.exists():
        print(f"ERROR: {index_file} missing — point --classify-thumbs at the dir "
              f"that contains index.jsonl from the on-device capture.",
              file=sys.stderr)
        return 2

    out_dir.mkdir(parents=True, exist_ok=True)
    jsonl_out = out_dir / "classifications.jsonl"
    done = load_existing(jsonl_out) if not retry_failed else set()

    pending = []
    for line in index_file.read_text().splitlines():
        try:
            rec = json.loads(line)
        except Exception:
            continue
        if not rec.get("ok"):
            continue
        if rec["id"] in done:
            continue
        pending.append(rec)
        if limit and len(pending) >= limit:
            break

    print(f"Classifying {len(pending)} on-device thumbnails "
          f"(already_done={len(done)})")
    if not pending:
        emit_vibes_json(out_dir)
        return 0

    # Also copy hero thumbnails into out_dir/thumbs so the shipped bundle is
    # self-contained (so the app can reference a single tree later).
    thumbs_dest_root = out_dir / "thumbs"
    thumbs_dest_root.mkdir(parents=True, exist_ok=True)

    sem = asyncio.Semaphore(vision_concurrency)
    done_count = {"ok": 0, "failed": 0, "done": 0, "total": len(pending),
                  "start": time.time()}
    results_lock = asyncio.Lock()

    async with aiohttp.ClientSession() as session:
        async def process(rec):
            grid_path = Path(rec["grid"])
            # index.jsonl on the TV stored absolute /sdcard paths; fall back to
            # parsing relative to src_dir if needed.
            if not grid_path.exists():
                safe_stem = safe_name(rec["stem"])
                grid_path = src_dir / rec["category"] / f"{safe_stem}_grid.jpg"
            hero_path = Path(rec.get("hero", ""))
            if not hero_path.exists():
                safe_stem = safe_name(rec["stem"])
                hero_path = src_dir / rec["category"] / f"{safe_stem}.webp"

            result_rec: dict[str, Any] = {
                "id": rec["id"],
                "category": rec["category"],
                "stem": rec["stem"],
                "ok": False,
            }

            if not grid_path.exists():
                result_rec["error"] = "grid_missing"
                return result_rec

            grid_bytes = grid_path.read_bytes()

            async with sem:
                result = await classify_vision(session, grid_bytes)
            if result is None:
                result_rec["error"] = "vision_failed"
                return result_rec

            # Copy hero into the shipped tree.
            if hero_path.exists():
                dest_dir = thumbs_dest_root / rec["category"]
                dest_dir.mkdir(parents=True, exist_ok=True)
                dest = dest_dir / f"{safe_name(rec['stem'])}.webp"
                dest.write_bytes(hero_path.read_bytes())
                result_rec["thumbnail"] = str(dest.relative_to(out_dir))

            result_rec.update(result.to_dict())
            result_rec["ok"] = True
            return result_rec

        async def worker_task(rec):
            out = await process(rec)
            async with results_lock:
                with jsonl_out.open("a", encoding="utf-8") as f:
                    f.write(json.dumps(out) + "\n")
            done_count["done"] += 1
            if out.get("ok"):
                done_count["ok"] += 1
            else:
                done_count["failed"] += 1
            if done_count["done"] % 50 == 0 or done_count["done"] == done_count["total"]:
                elapsed = time.time() - done_count["start"]
                rate = done_count["done"] / max(elapsed, 1)
                eta = (done_count["total"] - done_count["done"]) / max(rate, 0.01)
                print(f"[{done_count['done']}/{done_count['total']}] "
                      f"ok={done_count['ok']} failed={done_count['failed']} "
                      f"rate={rate:.2f}/s eta={eta/60:.1f}m", flush=True)

        # Chunk into bounded number of in-flight classifications.
        tasks = [asyncio.create_task(worker_task(rec)) for rec in pending]
        await asyncio.gather(*tasks)

    emit_vibes_json(out_dir)
    return 0


DEAD_THUMBNAIL_MAX_BYTES = 1500

DEAD_DESCRIPTION_HINTS = (
    "black screen",
    "no visible",
    "pitch black",
    "nothing visible",
    "empty screen",
    "mostly black",
    "entirely black",
    "no visual activity",
    "no visible activity",
    "no visible elements",
)


def _max_rgb(hex_str: str) -> int:
    """Max of RGB channels for a '#RRGGBB' string, 0 on parse failure."""
    try:
        h = hex_str.lstrip("#")
        if len(h) != 6:
            return 0
        return max(int(h[0:2], 16), int(h[2:4], 16), int(h[4:6], 16))
    except Exception:
        return 0


def classify_deadness(rec: dict, thumbs_root: Path) -> tuple[bool, str | None]:
    """Return (is_dead, reason) by combining three signals.

    1. Thumbnail file size — a non-rendering projectM preset produces a
       near-uniform near-black WebP that compresses to <1500 bytes. Very
       high precision; catches ~1,249 presets in the current library.
    2. Dark palette — every palette entry has max(R,G,B) < 0x40. Catches
       presets that render SOMETHING but only in very dark tones (nobody
       wants to browse those).
    3. Description keywords — the vision model sometimes writes
       "completely black screen" or "no visible activity"; those are
       unambiguous dead markers.
    """
    # File size — most decisive signal.
    thumb_rel = rec.get("thumbnail")
    if thumb_rel:
        thumb_path = thumbs_root / thumb_rel
        if thumb_path.exists() and thumb_path.stat().st_size < DEAD_THUMBNAIL_MAX_BYTES:
            return True, f"thumbnail_size={thumb_path.stat().st_size}B"

    # Palette darkness — every entry must be very dark.
    palette = rec.get("palette") or []
    if len(palette) >= 3 and all(_max_rgb(c) < 0x40 for c in palette):
        return True, "palette_all_dark"

    # Description keywords from the VLM.
    desc = (rec.get("description") or "").lower()
    for hint in DEAD_DESCRIPTION_HINTS:
        if hint in desc:
            return True, f"description_hint:{hint}"

    return False, None


def emit_vibes_json(out_dir: Path):
    """Roll classifications.jsonl up into a browser-friendly vibes.json.

    Each vibe bucket gets the presets that listed it as primary OR secondary.
    Dead presets (see [classify_deadness]) are filtered out here rather than
    at classification time — we keep the raw classification in the .jsonl
    so future re-filters with new signals stay cheap.

    Also writes a diagnostic `dead_presets.jsonl` next to vibes.json so the
    shader-diagnostic follow-up session has a canonical list to target.
    """
    jsonl_path = out_dir / "classifications.jsonl"
    if not jsonl_path.exists():
        return
    entries = []
    dead_records: list[dict] = []
    for line in jsonl_path.read_text().splitlines():
        try:
            rec = json.loads(line)
        except Exception:
            continue
        if not rec.get("ok"):
            continue
        is_dead, reason = classify_deadness(rec, out_dir)
        if is_dead:
            dead_records.append({**rec, "dead_reason": reason})
            continue
        entries.append(rec)

    buckets: dict[str, list[dict]] = {vid: [] for vid, _, _ in VIBES}
    for rec in entries:
        primary = rec["primary_vibe"]
        item = {
            "id": rec["id"],
            "category": rec["category"],
            "thumbnail": rec.get("thumbnail"),
            "tags": rec.get("tags", []),
            "energy": rec.get("energy", 3),
            "calmness": rec.get("calmness", 3),
            "palette": rec.get("palette", []),
            "description": rec.get("description", ""),
        }
        buckets[primary].append({**item, "role": "primary"})
        for sec in rec.get("secondary_vibes", []):
            if sec in buckets:
                buckets[sec].append({**item, "role": "secondary"})

    bundle = {
        "version": 1,
        "generated_at": int(time.time()),
        "vibes": [
            {
                "id": vid,
                "display_name": name,
                "description": desc,
                "count": len(buckets[vid]),
                "presets": buckets[vid],
            }
            for vid, name, desc in VIBES
        ],
    }
    (out_dir / "vibes.json").write_text(json.dumps(bundle, indent=2))

    # Diagnostic: raw list of dead presets + why we rejected each. Feeds the
    # shader-diagnostic follow-up session — "these 1,233 are the ones we
    # need libprojectM to tell us about." Also useful for spot-checking
    # the filter (should all really be dead? any false positives?).
    dead_path = out_dir / "dead_presets.jsonl"
    if dead_records:
        with dead_path.open("w") as f:
            for rec in dead_records:
                f.write(json.dumps(rec) + "\n")

    total_placements = sum(len(b) for b in buckets.values())
    print(f"Wrote {out_dir/'vibes.json'}")
    print(f"  live presets kept: {len(entries)}")
    print(f"  dead presets filtered: {len(dead_records)} → {dead_path}")
    print(f"  total bucket placements (primary+secondary): {total_placements}")
    print()
    print("  Filtered-out reasons:")
    from collections import Counter as _C
    # Normalize "thumbnail_size=886B" and "thumbnail_size=1450B" to a single
    # "thumbnail_size" category; keep "palette_all_dark" / "description_hint"
    # as-is. Everything before the first '=' or ':' is the category.
    def _key(reason: str) -> str:
        for sep in ("=", ":"):
            if sep in reason:
                return reason.split(sep, 1)[0]
        return reason
    reason_counts = _C(_key(r["dead_reason"]) for r in dead_records)
    for reason, count in reason_counts.most_common():
        print(f"    {reason:25}  {count}")


if __name__ == "__main__":
    sys.exit(asyncio.run(main()) or 0)
