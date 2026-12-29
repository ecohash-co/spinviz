#!/usr/bin/env bash
# sync_shaders.sh — copy the canonical fluid shaders (scripts/gen5-fluid/shaders/,
# the single source of truth) PLUS every material's display-pass variant
# (scripts/gen5-fluid/materials/<id>/display_<id>.frag) into the platform asset
# dirs. Platform unit tests assert byte-equality with the canonical set, so run
# this after ANY shader edit.
#
# Material variants land FLAT alongside the canonical passes, because a host
# loads a display pass by filename: display.frag for Aurora, display_<id>.frag
# for a material.
#
# Destinations are synced only if their parent host tree exists in the checkout:
#   apple-tv/SpinVizTV/Shaders/fluid/                           (tvOS, folder ref)
#   android-tv/visualizer-core/src/main/assets/shaders/fluid/   (Android runtime)
#   android-tv/visualizer-core/src/test/resources/gen5-fluid/shaders/
#       The Android test-resource snapshot. It exists because the byte-equality
#       unit test also runs inside the builder container, which mounts only
#       android-tv/ and so cannot see the canonical dir: the test compares the
#       runtime assets against this snapshot, and against the canonical dir
#       directly when that is visible (host runs).
set -euo pipefail

HERE="$(cd "$(dirname "$0")" && pwd)"
SRC="$HERE/../shaders"
MATERIALS="$HERE/../materials"
ROOT="$HERE/../../.."

# Material display variants (may be empty on a checkout with no materials).
MATERIAL_FRAGS=$(ls "$MATERIALS"/*/display_*.frag 2>/dev/null || true)

sync_to() {
    local host_dir="$1" dest="$2"
    if [ ! -d "$host_dir" ]; then
        echo "skip: $host_dir not in this checkout"
        return
    fi
    mkdir -p "$dest"
    rm -f "$dest"/*.frag "$dest"/*.vert "$dest"/*.glsl
    cp "$SRC"/*.frag "$SRC"/*.vert "$SRC"/*.glsl "$dest/"
    local n
    n=$(ls "$SRC" | wc -l | tr -d ' ')
    if [ -n "$MATERIAL_FRAGS" ]; then
        # shellcheck disable=SC2086
        cp $MATERIAL_FRAGS "$dest/"
        n=$((n + $(echo "$MATERIAL_FRAGS" | wc -w)))
    fi
    echo "synced $n shader files -> $dest"
}

sync_to "$ROOT/apple-tv/SpinVizTV" "$ROOT/apple-tv/SpinVizTV/Shaders/fluid"
sync_to "$ROOT/android-tv/visualizer-core" \
        "$ROOT/android-tv/visualizer-core/src/main/assets/shaders/fluid"
sync_to "$ROOT/android-tv/visualizer-core" \
        "$ROOT/android-tv/visualizer-core/src/test/resources/gen5-fluid/shaders"
