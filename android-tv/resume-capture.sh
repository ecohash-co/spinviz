#!/bin/bash
# Check the state of the Shield thumbnail capture, relaunch if it died.
# Safe to run repeatedly — capture is resumable via index.jsonl.
#
# Usage:  ./resume-capture.sh [shield-ip]    (defaults to 192.168.1.23)

set -uo pipefail

IP="${1:-192.168.1.23}"
if [[ "$IP" != *":"* ]]; then IP="${IP}:5555"; fi

adb connect "$IP" >/dev/null 2>&1 || true
if ! adb devices | grep -q "$IP"; then
    echo "ERROR: Can't reach $IP. Is the Shield on and ADB enabled?" >&2
    exit 1
fi

DONE_COUNT=$(adb -s "$IP" shell 'wc -l < /sdcard/Android/data/co.ecohash.spinviz/files/thumbs/index.jsonl 2>/dev/null || echo 0' | tr -d '\r ')
OK_COUNT=$(adb -s "$IP" shell 'grep -c "\"ok\":true" /sdcard/Android/data/co.ecohash.spinviz/files/thumbs/index.jsonl 2>/dev/null || echo 0' | tr -d '\r ')
TOTAL_ESTIMATE=9819
PCT=$(( DONE_COUNT * 100 / TOTAL_ESTIMATE ))
echo "=== State of capture on $IP ==="
echo "  records written: $DONE_COUNT"
echo "  successful:      $OK_COUNT"
echo "  approx percent:  ${PCT}%  (of ~${TOTAL_ESTIMATE} presets)"

PID=$(adb -s "$IP" shell pidof co.ecohash.spinviz 2>/dev/null | tr -d '\r ')
if [[ -n "$PID" ]]; then
    echo "  capture process: RUNNING (pid $PID)"
    echo ""
    echo "Tail with:  adb -s $IP logcat -s ThumbCapture:I"
    exit 0
fi

echo "  capture process: NOT RUNNING"
echo ""
echo "=== Relaunching ==="
adb -s "$IP" shell am force-stop co.ecohash.spinviz
adb -s "$IP" shell svc power stayon true
adb -s "$IP" logcat -c
adb -s "$IP" shell am start -W -n co.ecohash.spinviz/com.sendspin.tv.capture.ThumbnailCaptureActivity 2>&1 | tail -3

sleep 5
NEW_PID=$(adb -s "$IP" shell pidof co.ecohash.spinviz 2>/dev/null | tr -d '\r ')
if [[ -n "$NEW_PID" ]]; then
    echo "  capture process: RESTARTED (pid $NEW_PID)"
    echo "  it will skip everything already in index.jsonl"
else
    echo "  ERROR: failed to launch. Check logcat crash buffer:"
    echo "    adb -s $IP logcat -d -b crash | tail -40"
    exit 1
fi
