#!/usr/bin/env bash
# validate.sh — glslangValidator gate over the canonical fluid shaders with
# the EXACT host prepend contract (design §7.1):
#   "#version 300 es\nprecision highp float;\n"
#   [+ "#define FLUID_FMT_RGBA8\n" on format rung 3]
#   + fluid_common.glsl
# applied to BOTH stages, for both the float and the rgba8 variants.
# Covers the canonical passes AND every material display variant
# (shaders/*.frag + materials/*/display_*.frag + vert) x 2 format variants.
set -uo pipefail
cd "$(dirname "$0")/.."

command -v glslangValidator >/dev/null || {
    echo "SKIP: glslangValidator not installed"; exit 2; }

fail=0
check() { # stage file variant-define
    local stage="$1" f="$2" define="$3"
    local tmp
    tmp=$(mktemp "/tmp/fluid-XXXX.$stage")
    {
        printf '#version 300 es\nprecision highp float;\n'
        [ -n "$define" ] && printf '#define %s\n' "$define"
        cat shaders/fluid_common.glsl
        cat "$f"
    } > "$tmp"
    local out
    out=$(glslangValidator -S "$stage" "$tmp" 2>&1)
    if [ $? -ne 0 ] || echo "$out" | grep -q "ERROR"; then
        echo "FAIL: $f ${define:-float}"
        echo "$out" | grep -E "ERROR" | head -5 | sed 's/^/    /'
        fail=1
    else
        echo "OK:   $f ${define:-float}"
    fi
    rm -f "$tmp"
}

for variant in "" "FLUID_FMT_RGBA8"; do
    check vert shaders/fluid_quad.vert "$variant"
    for f in shaders/*.frag; do
        check frag "$f" "$variant"
    done
    # Material display variants: each REPLACES display.frag, same prepend.
    for f in materials/*/display_*.frag; do
        [ -e "$f" ] || continue
        check frag "$f" "$variant"
    done
done
exit $fail
