#!/usr/bin/env bash
# sync_shaders.sh — copy the canonical snow-engine shaders into the platform
# asset dirs. The unit test asserts byte-equality, so run this after ANY shader
# edit (same discipline as scripts/gen5-fluid/tools/sync_shaders.sh).
set -euo pipefail

HERE="$(cd "$(dirname "$0")" && pwd)"
SRC="$HERE/shaders"
ROOT="$HERE/../.."

sync_to() {
    local host_dir="$1" dest="$2"
    if [ ! -d "$host_dir" ]; then
        echo "skip: $host_dir not in this checkout"
        return
    fi
    mkdir -p "$dest"
    rm -f "$dest"/*.frag "$dest"/*.vert "$dest"/*.glsl
    cp "$SRC"/*.frag "$SRC"/*.vert "$dest/"
    echo "synced $(ls "$SRC" | wc -l | tr -d ' ') shader files -> $dest"
}

sync_to "$ROOT/android-tv/visualizer-core" \
        "$ROOT/android-tv/visualizer-core/src/main/assets/shaders/snow"
sync_to "$ROOT/apple-tv/SpinVizTV" \
        "$ROOT/apple-tv/SpinVizTV/Shaders/snow"
