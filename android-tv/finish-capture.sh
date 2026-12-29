#!/bin/bash
# Pull Shield-captured thumbnails to the workstation, then run the vision
# classifier on the grids to produce vibes.json.
#
# Run this when ./resume-capture.sh shows the capture is done (percent near
# 100%, process not running).
#
# Usage:  ./finish-capture.sh [shield-ip]   (defaults to 192.168.1.23)

set -euo pipefail

IP="${1:-192.168.1.23}"
if [[ "$IP" != *":"* ]]; then IP="${IP}:5555"; fi

PROJECT_DIR="$(cd "$(dirname "$0")" && pwd)"
LOCAL_DEST="$PROJECT_DIR/tools/vibe-classifier/output/on-device-thumbs"
REMOTE_SRC="/sdcard/Android/data/co.ecohash.spinviz/files/thumbs/"

adb connect "$IP" >/dev/null 2>&1 || true
if ! adb devices | grep -q "$IP"; then
    echo "ERROR: Can't reach $IP." >&2
    exit 1
fi

echo "=== Pulling thumbnails from $IP ==="
mkdir -p "$LOCAL_DEST"
adb -s "$IP" pull "$REMOTE_SRC" "$LOCAL_DEST"

TOTAL=$(wc -l < "$LOCAL_DEST/thumbs/index.jsonl" 2>/dev/null || echo 0)
OK=$(grep -c '"ok":true' "$LOCAL_DEST/thumbs/index.jsonl" 2>/dev/null || echo 0)
GRIDS=$(find "$LOCAL_DEST/thumbs" -name '*_grid.jpg' 2>/dev/null | wc -l)
WEBPS=$(find "$LOCAL_DEST/thumbs" -name '*.webp' 2>/dev/null | wc -l)
echo "  records=$TOTAL  ok=$OK  grids=$GRIDS  webps=$WEBPS"

echo ""
echo "=== Classifying via vision model ==="
cd "$PROJECT_DIR/tools/vibe-classifier"
./run.sh --classify-thumbs "$LOCAL_DEST/thumbs"

echo ""
echo "=== Bundle ready ==="
echo "  $PROJECT_DIR/tools/vibe-classifier/output/vibes.json"
echo "  $PROJECT_DIR/tools/vibe-classifier/output/thumbs/"
echo ""
echo "Next: wire vibes.json into the app and build the new rail browser."
