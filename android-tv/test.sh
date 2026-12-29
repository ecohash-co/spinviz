#!/bin/bash
# Run all unit tests via the sendspin-builder container.
# No Android device required — all tests are JVM-side.
set -e

MODULES=(
    :common-logging:testDebugUnitTest
    :sendspin-core:testDebugUnitTest
    :visualizer-core:testDebugUnitTest
    :projectm-renderer:testDebugUnitTest
    :app:testDebugUnitTest
)

# Mount-path guard lives in build.sh; route container (re)start through it.
# CONTAINER_NAME override (default sendspin-builder) is honored by build.sh too.
CONTAINER_NAME="${CONTAINER_NAME:-sendspin-builder}"
EXPECTED_DIR="$(cd "$(dirname "$0")" && pwd)"
EXISTING_MOUNT=$(docker inspect "$CONTAINER_NAME" --format \
    '{{range .Mounts}}{{if eq .Destination "/project"}}{{.Source}}{{end}}{{end}}' 2>/dev/null || true)
if ! docker ps --format '{{.Names}}' | grep -q "^${CONTAINER_NAME}$" \
    || [[ -n "$EXISTING_MOUNT" && "$EXISTING_MOUNT" != "$EXPECTED_DIR" ]]; then
    echo "Builder not running or stale mount. Starting it via ./build.sh..."
    CONTAINER_NAME="$CONTAINER_NAME" "$(dirname "$0")/build.sh"
fi

docker exec "$CONTAINER_NAME" ./gradlew "${MODULES[@]}" --no-daemon "$@"
