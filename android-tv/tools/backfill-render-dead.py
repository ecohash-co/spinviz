#!/usr/bin/env python3
"""
Backfill render_dead flag on the existing on-device capture index.

The flag was added to ThumbnailCaptureActivity (via a frame-equality check)
after the first full capture was already complete. This script walks the
existing thumbs tree and retroactively marks each record based on the
WebP hero file size — a strong proxy for "shader never advanced" (a true
render is almost always >1.5KB after compression).

Run against the pulled output first to preview the count; optionally
push the modified index back to the Shield so the --retry-dead launch
re-captures exactly the dead subset.

Usage:
    python3 tools/backfill-render-dead.py <thumbs-dir>
    python3 tools/backfill-render-dead.py <thumbs-dir> --push 192.168.1.23

Where <thumbs-dir> contains `index.jsonl` and the per-category folders.
"""
import argparse
import json
import os
import subprocess
import sys
from pathlib import Path


DEAD_SIZE_BYTES = 1500


def main() -> int:
    p = argparse.ArgumentParser()
    p.add_argument("thumbs_dir", type=Path,
                   help="Directory containing index.jsonl (e.g. .../on-device-thumbs/thumbs)")
    p.add_argument("--push", metavar="IP",
                   help="After rewriting, push the updated index.jsonl to the Shield via ADB.")
    p.add_argument("--dry-run", action="store_true", help="Preview only; don't write.")
    args = p.parse_args()

    idx_path = args.thumbs_dir / "index.jsonl"
    if not idx_path.exists():
        print(f"ERROR: {idx_path} not found", file=sys.stderr)
        return 2

    rows = []
    dead_count = 0
    already_flagged = 0
    for line in idx_path.read_text().splitlines():
        if not line.strip():
            continue
        try:
            rec = json.loads(line)
        except json.JSONDecodeError:
            rows.append(line)  # preserve malformed rows verbatim
            continue

        hero = rec.get("hero")
        if hero and not rec.get("ok"):
            rows.append(rec)
            continue

        if rec.get("render_dead") is True:
            already_flagged += 1
            rows.append(rec)
            continue

        # Infer local path from the on-device path or fall back to reconstructing it.
        local_hero: Path | None = None
        if hero:
            # hero stored as /sdcard/Android/data/com.sendspin.tv/files/thumbs/<cat>/<stem>.webp
            tail = hero.split("/files/thumbs/", 1)[-1]
            local_hero = args.thumbs_dir / tail
        if local_hero is None or not local_hero.exists():
            # best-effort fallback by category + safe-name stem
            cat = rec.get("category", "")
            stem = rec.get("stem", "")
            safe = "".join(ch if ch.isalnum() or ch in "._-" else "_" for ch in stem)[:120]
            local_hero = args.thumbs_dir / cat / f"{safe}.webp"

        size = local_hero.stat().st_size if local_hero.exists() else 0
        is_dead = 0 < size < DEAD_SIZE_BYTES
        if is_dead:
            rec["render_dead"] = True
            dead_count += 1

        rows.append(rec)

    print(f"Scanned {len(rows)} records")
    print(f"Already had render_dead=true: {already_flagged}")
    print(f"Newly flagged dead (size < {DEAD_SIZE_BYTES}B): {dead_count}")
    total_dead = already_flagged + dead_count
    print(f"Total dead to re-capture: {total_dead}")

    if args.dry_run:
        return 0

    # Rewrite the file (atomic via tmp + rename).
    tmp = idx_path.with_suffix(".jsonl.tmp")
    with tmp.open("w") as f:
        for rec in rows:
            if isinstance(rec, str):
                f.write(rec + "\n")
            else:
                f.write(json.dumps(rec) + "\n")
    tmp.replace(idx_path)
    print(f"Wrote {idx_path}")

    if args.push:
        ip = args.push
        if ":" not in ip:
            ip = f"{ip}:5555"
        print(f"Pushing to {ip}...")
        subprocess.run(["adb", "-s", ip, "push", str(idx_path),
                        "/sdcard/Android/data/com.sendspin.tv/files/thumbs/index.jsonl"],
                       check=True)
        print("Pushed. Launch the capture activity with retry_dead=true:")
        print(f"  adb -s {ip} shell am start -n com.sendspin.tv/.capture.ThumbnailCaptureActivity --ez retry_dead true")
    return 0


if __name__ == "__main__":
    sys.exit(main())
