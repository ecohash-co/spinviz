#!/bin/bash
# Build the SpinViz Release App Bundle for Google Play (modeled on
# companion-app/build-release.sh). Uses the persistent sendspin-builder container.
#
# Signing (the companion app convention):
#   android-tv/release.keystore              — upload keystore (untracked)
#   android-tv/local.properties              — RELEASE_STORE_PASSWORD /
#                                              RELEASE_KEY_ALIAS /
#                                              RELEASE_KEY_PASSWORD (untracked)
#
# Usage:
#   ./build-release.sh          # App Bundle (.aab) for Play Console
#   ./build-release.sh --apk    # Release APK (sideload testing)

set -e

PROJECT_DIR="$(cd "$(dirname "$0")" && pwd)"
# Override with CONTAINER_NAME=... for worktree/release-lane builders (each
# persistent container pins its /project mount at creation, so a different
# checkout needs its own container — see the stale-mount guard in build.sh).
CONTAINER_NAME="${CONTAINER_NAME:-sendspin-builder}"

BUILD_TYPE="bundle"
if [[ "$1" == "--apk" ]]; then
    BUILD_TYPE="apk"
fi

echo "=========================================="
echo "SpinViz Release Build"
echo "=========================================="
echo "Build type: ${BUILD_TYPE^^}"
echo ""

# Signing preflight — fail fast with a useful message.
if [[ ! -f "$PROJECT_DIR/release.keystore" ]]; then
    echo "Error: $PROJECT_DIR/release.keystore not found."
    exit 1
fi
if ! grep -q "RELEASE_STORE_PASSWORD" "$PROJECT_DIR/local.properties" 2>/dev/null; then
    echo "Error: RELEASE_STORE_PASSWORD not set in $PROJECT_DIR/local.properties."
    exit 1
fi

# Route container (re)start through build.sh (it owns the stale-mount guard
# and container creation).
EXISTING_MOUNT=$(docker inspect "$CONTAINER_NAME" --format \
    '{{range .Mounts}}{{if eq .Destination "/project"}}{{.Source}}{{end}}{{end}}' 2>/dev/null || true)
if ! docker ps --format '{{.Names}}' | grep -q "^${CONTAINER_NAME}$" \
    || [[ -n "$EXISTING_MOUNT" && "$EXISTING_MOUNT" != "$PROJECT_DIR" ]]; then
    if docker ps -a --format '{{.Names}}' | grep -q "^${CONTAINER_NAME}$" \
        && [[ "$EXISTING_MOUNT" == "$PROJECT_DIR" ]]; then
        docker start "$CONTAINER_NAME"
        sleep 2
    else
        echo "No usable builder container. Run ./build.sh first to create one."
        exit 1
    fi
fi

echo "Started: $(date '+%H:%M:%S')"
START_TIME=$(date +%s)

# Version resolution on the HOST (container can't see the parent .git) — same
# versionCode scheme as build.sh (commit count keeps Play uploads monotonic).
# versionName is the clean marketing version for Play; the +git.<sha> suffix
# stays on debug builds only (build.sh).
GIT_COUNT="$(git -C "$PROJECT_DIR" rev-list --count HEAD 2>/dev/null || echo 1)"
# versionCode = commit count, floored at SPINVIZ_MIN_VERSION_CODE and
# overridable with SPINVIZ_VERSION_CODE=<n>. Lane worktrees branch from
# main, whose count (325 on 2026-09-24) sits BELOW builds already on the
# TVs (vc329 from longer-lived branches) — a fresh build then emitted
# vc324/325 and `adb install -r` refused the downgrade. The floor keeps
# every build >= the fleet; raise it whenever a deployed vc passes it.
SPINVIZ_MIN_VERSION_CODE=399
SPINVIZ_VERSION_CODE="${SPINVIZ_VERSION_CODE:-$GIT_COUNT}"
if (( SPINVIZ_VERSION_CODE < SPINVIZ_MIN_VERSION_CODE )); then
    SPINVIZ_VERSION_CODE=$SPINVIZ_MIN_VERSION_CODE
fi
SPINVIZ_VERSION_NAME="0.2.0"

if [[ "$BUILD_TYPE" == "bundle" ]]; then
    GRADLE_TASK="bundleRelease"
    OUT_REL="app/build/outputs/bundle/release/app-release.aab"
else
    GRADLE_TASK="assembleRelease"
    OUT_REL="app/build/outputs/apk/release/app-release.apk"
fi

if docker exec "$CONTAINER_NAME" ./gradlew "$GRADLE_TASK" --no-daemon \
        -PspinvizVersionCode="$SPINVIZ_VERSION_CODE" \
        -PspinvizVersionName="$SPINVIZ_VERSION_NAME"; then
    END_TIME=$(date +%s)
    ELAPSED=$((END_TIME - START_TIME))
    if [[ -f "$PROJECT_DIR/$OUT_REL" ]]; then
        OUT_SIZE=$(du -h "$PROJECT_DIR/$OUT_REL" | cut -f1)
        echo ""
        echo "=========================================="
        echo "Release ${BUILD_TYPE} built successfully"
        echo "=========================================="
        echo "Output:  $OUT_REL"
        echo "Size:    $OUT_SIZE"
        echo "Version: $SPINVIZ_VERSION_NAME (versionCode $SPINVIZ_VERSION_CODE)"
        echo "Time:    ${ELAPSED}s"
        if [[ "$BUILD_TYPE" == "bundle" ]]; then
            echo ""
            echo "Upload to: Play Console > SpinViz > Release > Create new release"
        fi
    fi
else
    echo "Release build failed"
    exit 1
fi
