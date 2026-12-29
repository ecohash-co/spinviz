#!/bin/bash
# Deploy SpinViz APK to Android TV via ADB
#
# Usage:
#   ./deploy.sh                    # Build + deploy to default TV
#   ./deploy.sh 192.168.1.21      # Build + deploy to specific IP
#   ./deploy.sh --skip-build 100   # Deploy existing APK to kitchen TV (last octet shorthand)
#
# Known TVs:
#   192.168.1.20  Kitchen TV (Sony BRAVIA)
#   192.168.1.21  Master Bedroom TV (Sony BRAVIA)

set -e

PROJECT_DIR="$(cd "$(dirname "$0")" && pwd)"
APK_PATH="$PROJECT_DIR/app/build/outputs/apk/debug/app-debug.apk"
DEFAULT_TV="192.168.1.20"
SKIP_BUILD=false

# Parse args
while [[ $# -gt 0 ]]; do
    case $1 in
        --skip-build)
            SKIP_BUILD=true
            shift
            ;;
        *)
            TV_IP="$1"
            shift
            ;;
    esac
done

# Expand shorthand IPs (just last octet)
TV_IP="${TV_IP:-$DEFAULT_TV}"
if [[ "$TV_IP" =~ ^[0-9]{1,3}$ ]]; then
    TV_IP="192.168.1.${TV_IP}"
fi

# Build if needed
if [[ "$SKIP_BUILD" == "false" ]]; then
    echo "=== Building ==="
    "$PROJECT_DIR/build.sh"
    echo ""
fi

# Check APK exists
if [[ ! -f "$APK_PATH" ]]; then
    echo "Error: APK not found at $APK_PATH"
    echo "Run ./build.sh first"
    exit 1
fi

echo "=== Deploying to $TV_IP ==="

# Connect ADB
adb connect "$TV_IP:5555" 2>/dev/null || true
sleep 1

# Verify connection
if ! adb devices | grep -q "$TV_IP"; then
    echo "Error: Could not connect to $TV_IP"
    echo "Make sure:"
    echo "  1. TV is on and connected to WiFi"
    echo "  2. Developer options + ADB debugging enabled"
    echo "  3. TV IP is correct"
    exit 1
fi

# Install
echo "Installing SpinViz..."
adb -s "$TV_IP:5555" install -r "$APK_PATH"

echo ""
echo "Deployed to $TV_IP"
echo "Launch: adb -s $TV_IP:5555 shell am start -n co.ecohash.spinviz/com.sendspin.tv.MainActivity"
