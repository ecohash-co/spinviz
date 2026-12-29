#!/bin/bash
# Stage the curated hero thumbnails as Android app assets (PREP ONLY — run
# deliberately; adds ~17MB to the APK, see output/README.md "Android
# integration plan" before wiring the UI).
#
#   ./package-android-thumbs.sh          # stage into projectm-renderer assets
#   ./package-android-thumbs.sh --clean  # remove staged assets again
#
# Produces:
#   projectm-renderer/src/main/assets/thumbs/<category>/<safe_stem>.webp
#   projectm-renderer/src/main/assets/thumbs/manifest.txt
#     one line per thumb: "<display-id>\t<category>/<safe_stem>.webp"
#     (display-id = capture id, i.e. cleanPresetName() output — exactly what
#      VibeBrowserOverlay's presetNames contain, so lookup is a map hit).
set -euo pipefail

TOOL_DIR="$(cd "$(dirname "$0")" && pwd)"
SRC="$TOOL_DIR/output/on-device-thumbs/thumbs"
DEST="$TOOL_DIR/../../projectm-renderer/src/main/assets/thumbs"

if [[ "${1:-}" == "--clean" ]]; then
    rm -rf "$DEST"
    echo "Removed $DEST"
    exit 0
fi

[[ -f "$SRC/index.jsonl" ]] || { echo "ERROR: $SRC/index.jsonl missing" >&2; exit 1; }

rm -rf "$DEST"
mkdir -p "$DEST"

python3 - "$SRC" "$DEST" <<'EOF'
import json, re, shutil, sys
from pathlib import Path
src, dest = Path(sys.argv[1]), Path(sys.argv[2])

def safe_name(stem: str) -> str:  # mirrors ThumbnailCaptureActivity.safeName
    return re.sub(r"[^A-Za-z0-9._-]+", "_", stem)[:120]

latest = {}
for line in (src / "index.jsonl").read_text().splitlines():
    if line.strip():
        rec = json.loads(line)
        latest[rec["id"]] = rec

manifest = []
copied = 0
for rec in latest.values():
    if not rec.get("ok") or rec.get("render_dead"):
        continue  # dead presets never reach the playlist; don't ship their thumbs
    rel = f"{rec['category']}/{safe_name(rec['stem'])}.webp"
    if not (src / rel).exists():
        continue
    (dest / rec["category"]).mkdir(parents=True, exist_ok=True)
    shutil.copy2(src / rel, dest / rel)
    manifest.append(f"{rec['id']}\t{rel}")
    copied += 1

(dest / "manifest.txt").write_text("\n".join(sorted(manifest)) + "\n")
print(f"Staged {copied} thumbnails + manifest.txt into {dest}")
print("NOTE: bump PresetExtractor.VERSION is NOT needed (thumbs are read "
      "straight from assets, not extracted), but rebuild the APK.")
EOF
