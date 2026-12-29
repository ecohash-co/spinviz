#!/bin/bash
# Build SpinViz Android TV APK/AAB using Docker
# Uses persistent builder container for fast incremental builds
#
# Container: sendspin-builder (thyrlian/android-sdk:latest + SDK 36 + NDK + CMake)
# NDK/CMake required for projectm-renderer JNI bridge
# Gradle cache: .gradle-cache/ (persisted between builds)
#
# Usage:
#   ./build.sh            # Debug APK (default)
#   ./build.sh --release  # Release AAB (requires keystore.properties)
#   ./build.sh clean      # Clean build artifacts
#   ./build.sh shell      # Drop into builder shell for debugging

set -e

PROJECT_DIR="$(cd "$(dirname "$0")" && pwd)"
GRADLE_CACHE="${PROJECT_DIR}/.gradle-cache"

# Override with CONTAINER_NAME=... to give a worktree its own builder (the
# /project bind-mount is pinned at container creation; reusing another
# checkout's container would silently build — or recreate over — that tree).
CONTAINER_NAME="${CONTAINER_NAME:-sendspin-builder}"
BUILD_LOG="${PROJECT_DIR}/.build-history.log"
SDK_PLATFORM="android-36"
BUILD_TOOLS="36.0.0"

# Parse args
BUILD_TYPE="debug"
GRADLE_TASK="assembleDebug"
OUTPUT_DESC="APK: app/build/outputs/apk/debug/app-debug.apk"
case "$1" in
    --release)
        BUILD_TYPE="release"
        GRADLE_TASK="bundleRelease"
        OUTPUT_DESC="AAB: app/build/outputs/bundle/release/app-release.aab"
        if [[ ! -f "$PROJECT_DIR/release.keystore" ]]; then
            echo "Error: release.keystore not found (the companion app convention: keystore at android-tv/release.keystore,"
            echo "credentials in android-tv/local.properties as RELEASE_STORE_PASSWORD/RELEASE_KEY_ALIAS/RELEASE_KEY_PASSWORD)."
            exit 1
        fi
        if ! grep -q "RELEASE_STORE_PASSWORD" "$PROJECT_DIR/local.properties" 2>/dev/null; then
            echo "Error: RELEASE_STORE_PASSWORD not set in local.properties."
            exit 1
        fi
        ;;
    clean)
        mkdir -p "$GRADLE_CACHE"
        if docker ps --format '{{.Names}}' | grep -q "^${CONTAINER_NAME}$"; then
            echo "Cleaning build artifacts..."
            docker exec "$CONTAINER_NAME" ./gradlew clean --no-daemon
            echo "Done."
        else
            echo "Builder not running. Start with: ./build.sh"
        fi
        exit 0
        ;;
    shell)
        mkdir -p "$GRADLE_CACHE"
        if docker ps --format '{{.Names}}' | grep -q "^${CONTAINER_NAME}$"; then
            echo "Entering builder shell (exit to return)..."
            docker exec -it "$CONTAINER_NAME" bash
        else
            echo "Builder not running. Run ./build.sh first to create it."
        fi
        exit 0
        ;;
    "") ;;  # default: debug
    *)
        echo "Usage: ./build.sh [--release|clean|shell]"
        exit 1
        ;;
esac

# Helper to log build timing
log_build() {
    local duration=$1
    local status=$2
    local timestamp=$(date '+%Y-%m-%d %H:%M:%S')
    echo "${timestamp} | ${duration}s | ${status} | ${BUILD_TYPE}" >> "$BUILD_LOG"

    if [[ -f "$BUILD_LOG" ]]; then
        local avg=$(tail -10 "$BUILD_LOG" | grep "SUCCESS" | awk -F'|' '{sum+=$2; count++} END {if(count>0) printf "%.0f", sum/count; else print "N/A"}')
        echo "Recent avg build time: ${avg}s (last 10 successful builds)"
    fi
}

# Keep in lock-step with AGP in build.gradle.kts (AGP 8.9.1 needs Gradle 8.11.1+;
# the pair supports compileSdk 36 and produces 16KB-page-aligned bundles Play accepts).
GRADLE_VERSION="8.11.1"

# Ensure gradle wrapper exists
ensure_wrapper() {
    # Check for gradlew inside the container (volume mount may not expose it to host)
    if ! docker exec "$CONTAINER_NAME" test -f /project/gradlew 2>/dev/null; then
        echo "Generating Gradle wrapper..."
        docker exec "$CONTAINER_NAME" bash -c "
            cd /project
            gradle wrapper --gradle-version ${GRADLE_VERSION}
        "
    fi
}

# Run the build inside the container
run_build() {
    echo "Building SendSpin TV ($BUILD_TYPE)..."
    echo "Started: $(date '+%H:%M:%S')"
    START_TIME=$(date +%s)

    # Resolve git version on the HOST (the build container only mounts the
    # android-tv/ subdir, so git inside it can't see the parent worktree).
    # Pass through to gradle as project properties; app/build.gradle.kts
    # prefers these over its own (failing) git invocation.
    GIT_COUNT="$(git -C "$PROJECT_DIR" rev-list --count HEAD 2>/dev/null || echo 1)"
    GIT_SHA="$(git -C "$PROJECT_DIR" rev-parse --short=7 HEAD 2>/dev/null || echo dev)"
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
    SPINVIZ_VERSION_NAME="0.2.0+git.$GIT_SHA"

    ensure_wrapper
    if docker exec "$CONTAINER_NAME" ./gradlew "$GRADLE_TASK" --no-daemon \
            -PspinvizVersionCode="$SPINVIZ_VERSION_CODE" \
            -PspinvizVersionName="$SPINVIZ_VERSION_NAME"; then
        END_TIME=$(date +%s)
        ELAPSED=$((END_TIME - START_TIME))
        echo ""
        echo "Build complete in ${ELAPSED}s"
        echo "$OUTPUT_DESC"
        log_build "$ELAPSED" "SUCCESS"
    else
        END_TIME=$(date +%s)
        ELAPSED=$((END_TIME - START_TIME))
        log_build "$ELAPSED" "FAILED"
        echo "Build failed after ${ELAPSED}s"
        exit 1
    fi
}

# Create gradle cache directory
mkdir -p "$GRADLE_CACHE"

# Guard: the persistent container pins its /project bind-mount at creation.
# If the repo has moved (worktree deleted, repo relocated), a reused container
# builds a dead tree. Recreate on mismatch.
EXISTING_MOUNT=$(docker inspect "$CONTAINER_NAME" --format \
    '{{range .Mounts}}{{if eq .Destination "/project"}}{{.Source}}{{end}}{{end}}' 2>/dev/null || true)
if [[ -n "$EXISTING_MOUNT" && "$EXISTING_MOUNT" != "$PROJECT_DIR" ]]; then
    echo "Builder container mounts $EXISTING_MOUNT, expected $PROJECT_DIR — recreating."
    docker rm -f "$CONTAINER_NAME"
fi

# Check if persistent builder exists and is running
if docker ps --format '{{.Names}}' | grep -q "^${CONTAINER_NAME}$"; then
    run_build
    exit 0
fi

# Check if container exists but stopped
if docker ps -a --format '{{.Names}}' | grep -q "^${CONTAINER_NAME}$"; then
    echo "Starting builder container..."
    docker start "$CONTAINER_NAME"
    sleep 2
    run_build
    exit 0
fi

# No persistent container - create one
echo "Creating persistent Android builder container..."
echo "(One-time setup - subsequent builds will be faster)"
echo ""

docker run -d \
    --init \
    --name "$CONTAINER_NAME" \
    -v "$PROJECT_DIR":/project \
    -v "$GRADLE_CACHE":/root/.gradle \
    -w /project \
    thyrlian/android-sdk:latest \
    tail -f /dev/null

echo "Installing SDK components (SDK ${SDK_PLATFORM}, NDK, CMake)..."
docker exec "$CONTAINER_NAME" bash -c "
    yes | sdkmanager --licenses > /dev/null 2>&1 || true
    sdkmanager \
        'platforms;${SDK_PLATFORM}' \
        'build-tools;${BUILD_TOOLS}' \
        'ndk;27.0.12077973' \
        'cmake;3.22.1'
"

echo ""
run_build
