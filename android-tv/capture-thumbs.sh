#!/bin/bash
# Capture real projectM-rendered thumbnails for every preset on an Android TV.
#
# Usage:
#   ./capture-thumbs.sh <tv_ip>                         # full run (~14h on Mali G52)
#   ./capture-thumbs.sh <tv_ip> --no-build              # skip rebuild
#   ./capture-thumbs.sh <tv_ip> --pull-only             # just pull existing thumbs
#
# Workflow:
#   1. Build + install the current debug APK (unless --no-build).
#   2. Launch ThumbnailCaptureActivity with screen-on flag.
#   3. Tail logcat so progress is visible.
#   4. When you stop the script (Ctrl-C), run with --pull-only to retrieve.

set -euo pipefail

PROJECT_DIR="$(cd "$(dirname "$0")" && pwd)"
TV_IP="${1:?Usage: ./capture-thumbs.sh <tv_ip> [--no-build] [--pull-only]}"
shift || true

BUILD=true
PULL_ONLY=false
RETRY_DEAD=false
for arg in "$@"; do
    case "$arg" in
        --no-build) BUILD=false ;;
        --pull-only) PULL_ONLY=true ;;
        --retry-dead) RETRY_DEAD=true ;;
        *) echo "unknown arg: $arg" >&2; exit 2 ;;
    esac
done

if [[ "$TV_IP" != *":"* ]]; then TV_IP="${TV_IP}:5555"; fi
DEVICE="$TV_IP"

LOCAL_DEST="${PROJECT_DIR}/tools/vibe-classifier/output/on-device-thumbs"
REMOTE_SRC="/sdcard/Android/data/co.ecohash.spinviz/files/thumbs/"

mkdir -p "$LOCAL_DEST"

adb connect "$DEVICE" >/dev/null 2>&1 || true
if ! adb devices | grep -q "$DEVICE"; then
    echo "ERROR: Could not connect to $DEVICE via ADB." >&2
    echo "Make sure the TV is powered on, on the network, and has ADB on 5555." >&2
    exit 1
fi

if $PULL_ONLY; then
    echo "=== Pulling thumbs from $DEVICE ==="
    adb -s "$DEVICE" pull "$REMOTE_SRC" "$LOCAL_DEST"
    echo "Pulled to $LOCAL_DEST"
    wc -l "$LOCAL_DEST/thumbs/index.jsonl" 2>/dev/null || true
    exit 0
fi

if $BUILD; then
    echo "=== Building APK ==="
    "$PROJECT_DIR/build.sh"
fi

APK="$PROJECT_DIR/app/build/outputs/apk/debug/app-debug.apk"
if [[ ! -f "$APK" ]]; then
    echo "ERROR: APK missing at $APK" >&2
    exit 1
fi

echo "=== Installing on $DEVICE ==="
# Allow keystore mismatches by uninstalling first (safe — we're not preserving data).
adb -s "$DEVICE" uninstall co.ecohash.spinviz >/dev/null 2>&1 || true
adb -s "$DEVICE" install -r "$APK"

echo "=== Stopping any running SpinViz and launching capture activity ==="
adb -s "$DEVICE" shell am force-stop co.ecohash.spinviz || true
adb -s "$DEVICE" shell svc power stayon true || true
EXTRAS=""
if $RETRY_DEAD; then
    EXTRAS="--ez retry_dead true"
    echo "   --retry-dead: only presets with render_dead=true in index.jsonl are re-captured"
fi
adb -s "$DEVICE" shell am start -W -n co.ecohash.spinviz/com.sendspin.tv.capture.ThumbnailCaptureActivity $EXTRAS

echo "=== Progress (Ctrl-C to detach — capture continues on the TV) ==="
echo "To pull later: $0 $TV_IP --pull-only"
adb -s "$DEVICE" logcat -s ThumbCapture:I
