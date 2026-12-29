#!/usr/bin/env python3
"""
Generate the bundled dead-preset exclude list from an on-device capture index.

Input:  index.jsonl produced by ThumbnailCaptureActivity (pulled off a TV via
        capture-thumbs.sh --pull-only). The file is append-only across capture
        runs, so the same preset id can appear multiple times with conflicting
        `render_dead` values — e.g. the ambient pack was captured both before
        and after the b214569 shader fixes. THE LAST ROW PER ID WINS.

Id-space gotcha (the reason this script exists):
  ThumbnailCaptureActivity records DISPLAY names — the stem has been through
  ProjectMVisualizerRenderer.cleanPresetName(): '_' -> ' ', ' - ' -> ' — '
  (em dash), trimmed. But PresetExtractor and RuntimeDeadPresets match RAW
  filename ids ("<category>/<filename-sans-.milk>"). This script reverse-maps
  display ids back to raw ids by building a display->raw lookup over the
  actual preset tree, so the emitted list unions cleanly with the runtime
  auto-blacklist.

Usage:
  ./gen-dead-presets.py \
      --index output/on-device-thumbs/thumbs/index.jsonl \
      --presets ../../projectm-renderer/src/main/assets/presets \
      --skip-category ambient \
      --out ../../projectm-renderer/src/main/assets/dead_presets.txt

  --skip-category ambient: the 2026-04..05 Shield captures predate the
  b214569 ambient shader-pack fixes; all 28 ambient presets were live-verified
  on both TVs afterwards, so stale ambient render_dead rows must not ship.

Remember to bump PresetExtractor.VERSION whenever the emitted list changes.
"""
from __future__ import annotations

import argparse
import json
import sys
from datetime import date
from pathlib import Path


def display_name(stem: str) -> str:
    """Mirror ProjectMVisualizerRenderer.cleanPresetName()."""
    return stem.replace("_", " ").replace(" - ", " — ").strip()


def build_display_to_raw(presets_dir: Path) -> dict[str, str]:
    mapping: dict[str, str] = {}
    for milk in sorted(presets_dir.rglob("*.milk")):
        category = milk.relative_to(presets_dir).parts[0]
        if category == "favorites":
            continue
        key = f"{category}/{display_name(milk.stem)}"
        raw = f"{category}/{milk.stem}"
        if key in mapping and mapping[key] != raw:
            # Prefer the candidate whose stem survives PresetExcludeList's
            # trim (a stem with surrounding whitespace can never match at
            # extraction time, so it would be a useless exclude entry).
            keep = raw if milk.stem == milk.stem.strip() else mapping[key]
            print(f"WARN: display-name collision for {key!r}: "
                  f"{mapping[key]!r} vs {raw!r} (keeping {keep!r})", file=sys.stderr)
            mapping[key] = keep
            continue
        mapping[key] = raw
    return mapping


def dedup_latest(index_path: Path) -> dict[str, dict]:
    latest: dict[str, dict] = {}
    for line in index_path.read_text().splitlines():
        line = line.strip()
        if not line:
            continue
        try:
            rec = json.loads(line)
        except json.JSONDecodeError:
            continue
        latest[rec["id"]] = rec  # file order == append order; last wins
    return latest


def main() -> int:
    ap = argparse.ArgumentParser()
    ap.add_argument("--index", type=Path, required=True)
    ap.add_argument("--presets", type=Path, required=True,
                    help="assets/presets directory (raw .milk tree)")
    ap.add_argument("--out", type=Path, required=True)
    ap.add_argument("--skip-category", action="append", default=[],
                    help="Categories whose render_dead rows are stale "
                         "(fixed after capture); repeatable.")
    args = ap.parse_args()

    latest = dedup_latest(args.index)
    disp2raw = build_display_to_raw(args.presets)

    dead = [r for r in latest.values()
            if r.get("ok") and r.get("render_dead")
            and r["category"] not in args.skip_category]

    raw_ids: list[str] = []
    unmapped: list[str] = []
    for rec in sorted(dead, key=lambda r: r["id"]):
        raw = disp2raw.get(rec["id"])
        if raw is None:
            unmapped.append(rec["id"])
        else:
            raw_ids.append(raw)

    if unmapped:
        print(f"WARN: {len(unmapped)} dead ids not found in the preset tree "
              f"(renamed/removed?): {unmapped}", file=sys.stderr)

    skipped = sorted({r["category"] for r in latest.values()
                      if r.get("render_dead") and r["category"] in args.skip_category})
    header = f"""\
# Dead-preset exclude list (consumed by PresetExtractor / PresetExcludeList).
#
# One preset id per line, formatted as "<category>/<stem>" where stem is the
# RAW .milk filename without extension (NOT the prettified display name — no
# em dashes; underscores intact). A trailing ".milk" is tolerated and
# stripped. Blank lines and '#' lines are ignored. Listed presets are skipped
# during asset extraction and never reach the projectM playlist; PresetExtractor
# unions this list with the runtime auto-blacklist (RuntimeDeadPresets).
#
# GENERATED — do not hand-edit entries. Regenerate with:
#   tools/vibe-classifier/gen-dead-presets.py \\
#       --index tools/vibe-classifier/output/on-device-thumbs/thumbs/index.jsonl \\
#       --presets projectm-renderer/src/main/assets/presets \\
#       --skip-category ambient \\
#       --out projectm-renderer/src/main/assets/dead_presets.txt
# then bump PresetExtractor.VERSION so cached dead presets get pruned.
#
# Provenance: Garage Shield on-device captures (2026-04/05, recovered
# 2026-07-18 to the maintainer's capture archive/).
# Deduped latest-row-per-id; {len(raw_ids)} confirmed render_dead entries.
# Ambient rows excluded ({'/'.join(args.skip_category) or 'none'}): captures predate the b214569
# shader fixes; all 28 ambient presets verified alive on-device afterwards.
# Generated {date.today().isoformat()}.
"""
    args.out.write_text(header + "\n".join(raw_ids) + "\n")
    print(f"Wrote {args.out}: {len(raw_ids)} entries "
          f"(from {len(latest)} unique captures; "
          f"skipped stale-dead categories: {skipped or 'none'})")
    return 0


if __name__ == "__main__":
    sys.exit(main())
