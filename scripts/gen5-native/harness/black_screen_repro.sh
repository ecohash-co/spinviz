#!/usr/bin/env bash
# black_screen_repro.sh — reproduce-or-record check for the 2026-11-27
# Snow Globe / Midnight Sleigh removal class (Pack 1 eval 09).
#
# Extracts the last pre-removal assets from git, validates them (Pack-1 static
# rules + glslangValidator #version 100), runs them through the gpu-rig gate
# (`glsl_gate`, bare scene, 1800 frames @ 30 fps on profile3.wav, default and
# --v1, 640x360 and 1280x720), and — for the Snow Globe particle engine — builds
# and runs `scripts/gen5-snow/harness/snow_gate.cpp` against the pre-removal
# ES 3.0 shader set from 1be2aeb2^.
#
# This is a *rig* reproduction attempt only. The 2026-11-27 failure was on real
# TVs; the gpu-rig gate is an RTX 3090 ES 3.2 context and cannot establish or
# refute a device/driver cause. A pass here does NOT mean "fixed".
#
# Usage: scripts/gen5-native/harness/black_screen_repro.sh [out_dir]
# Env: REV=1be2aeb2^ (pre-removal revision), RIG_HOST=gpu-rig, DEVICE=1
set -euo pipefail

REV="${REV:-1be2aeb2^}"
RIG_HOST="${RIG_HOST:-gpu-rig}"
DEVICE="${DEVICE:-1}"
REPO="$(cd "$(dirname "$0")/../../.." && pwd)"
OUT="${1:-$(mktemp -d /tmp/black-screen-repro-XXXXXX)}"
mkdir -p "$OUT/shaders" "$OUT/stats" "$OUT/snow-shaders"
RSYNC=/usr/bin/rsync; [ -x "$RSYNC" ] || RSYNC=rsync
SCORER="$REPO/scripts/gen5-native/harness/score_reactivity.py"

echo "== extracting pre-removal assets from $REV"
cd "$REPO"
git show "$REV:android-tv/visualizer-core/src/main/assets/shaders/snow_globe.glsl" > "$OUT/shaders/snow_globe.glsl"
git show "$REV:android-tv/visualizer-core/src/main/assets/shaders/midnight_sleigh.glsl" > "$OUT/shaders/midnight_sleigh.glsl"
git show "$REV:android-tv/visualizer-core/src/main/assets/shaders/snow/snow_render.frag" > "$OUT/snow-shaders/snow_render.frag"
git show "$REV:android-tv/visualizer-core/src/main/assets/shaders/snow/snow_cover.frag" > "$OUT/snow-shaders/snow_cover.frag"
git show "$REV:android-tv/visualizer-core/src/main/assets/shaders/snow/snow_spawn.frag" > "$OUT/snow-shaders/snow_spawn.frag"
git show "$REV:android-tv/visualizer-core/src/main/assets/shaders/snow/snow_sprite.frag" > "$OUT/snow-shaders/snow_sprite.frag"
git show "$REV:android-tv/visualizer-core/src/main/assets/shaders/snow/snow_sprite.vert" > "$OUT/snow-shaders/snow_sprite.vert"
sha256sum "$OUT/shaders/"* "$OUT/snow-shaders/"* | tee "$OUT/sha256.txt"

# --- static checks (same rules as Pack 1 run_probes.sh) ---------------------
echo "== static checks"
static_fail=0
for f in "$OUT/shaders/"*.glsl; do
    first=$(head -1 "$f" | sed 's/[[:space:]]*\r$//')
    [ "$first" = "precision highp float;" ] || { echo "FAIL: $(basename "$f") first line: $first"; static_fail=1; }
    if sed -n '1,20p' "$f" | grep -qE '^\s*#version'; then echo "FAIL: $(basename "$f") has #version"; static_fail=1; fi
    hits=$(grep -nE '\b(dFdx|dFdy|fwidth|textureLod|texelFetch|textureGrad)\b' "$f" | grep -vE '^[0-9]+:\s*//' || true)
    if [ -n "$hits" ]; then echo "FAIL: $(basename "$f") forbidden construct:"; echo "$hits"; static_fail=1; fi
done
[ $static_fail -eq 0 ] && echo "OK: static rules pass"

# --- glslangValidator ES 1.00 (#version 100 prepend) -------------------------
echo "== glslangValidator (ES 1.00, #version 100 prepended)"
if command -v glslangValidator >/dev/null 2>&1; then
    for f in "$OUT/shaders/"*.glsl; do
        t=$(mktemp /tmp/bsr-XXXX.frag); { printf '#version 100\n'; cat "$f"; } > "$t"
        if glslangValidator -S frag "$t" >"$OUT/stats/$(basename "$f").glslang.log" 2>&1; then
            echo "OK:   $(basename "$f")"
        else
            echo "FAIL: $(basename "$f")"; head -6 "$OUT/stats/$(basename "$f").glslang.log"
        fi
        rm -f "$t"
    done
else
    for f in "$OUT/shaders/"*.glsl; do
        b=$(basename "$f"); { printf '#version 100\n'; cat "$f"; } > "/tmp/bsr-$b"
        "$RSYNC" -q "/tmp/bsr-$b" "$RIG_HOST:/tmp/bsr-$b"
        if ssh -o BatchMode=yes "$RIG_HOST" "glslangValidator -S frag /tmp/bsr-$b; rc=\$?; rm -f /tmp/bsr-$b; exit \$rc" >"$OUT/stats/$b.glslang.log" 2>&1; then
            echo "OK:   $b"
        else
            echo "FAIL: $b"; head -6 "$OUT/stats/$b.glslang.log"
        fi
        rm -f "/tmp/bsr-$b"
    done
fi

# --- gpu-rig gate ---------------------------------------------------------------
echo "== gpu-rig gate (bare scene, 1800 frames @ 30 fps, profile3.wav)"
REMOTE="rig-work/black-screen-repro"
ssh -o BatchMode=yes "$RIG_HOST" "rm -rf ~/$REMOTE && mkdir -p ~/$REMOTE/shaders ~/$REMOTE/snow-shaders ~/$REMOTE/stats"
"$RSYNC" -q -rt "$OUT/shaders/" "$RIG_HOST:~/$REMOTE/shaders/"
"$RSYNC" -q -rt "$OUT/snow-shaders/" "$RIG_HOST:~/$REMOTE/snow-shaders/"
"$RSYNC" -q -rt "$REPO/scripts/gen5-snow/harness/snow_gate.cpp" "$RIG_HOST:~/$REMOTE/snow_gate.cpp"

ssh -o BatchMode=yes "$RIG_HOST" "cd ~/$REMOTE && set -e
G=~/rig-work/glsl_gate
for s in snow_globe midnight_sleigh; do
  \$G --device $DEVICE --fps 30 --frames 1800 --wav ~/rig-work/profile3.wav \
     --stats stats/\$s.tsv shaders/\$s.glsl > stats/\$s.result 2> stats/\$s.stderr
  \$G --device $DEVICE --fps 30 --frames 1800 --v1 --wav ~/rig-work/profile3.wav \
     --stats stats/\${s}_v1.tsv shaders/\$s.glsl > stats/\${s}_v1.result 2> stats/\${s}_v1.stderr
  \$G --device $DEVICE --fps 30 --frames 300 --width 1280 --height 720 --wav ~/rig-work/profile3.wav \
     --stats stats/\${s}_720.tsv shaders/\$s.glsl > stats/\${s}_720.result 2> stats/\${s}_720.stderr
done
# particle engine: build the reference rig and run the pre-removal shader set
g++ -O2 -o snow_gate snow_gate.cpp -lEGL -lGLESv2 -lm
./snow_gate --device $DEVICE --frames 120 --fps 30 --wav ~/rig-work/profile3.wav \
    --stats stats/snow_engine.tsv --shaders snow-shaders > stats/snow_engine.result 2> stats/snow_engine.stderr || true"
"$RSYNC" -q -rt "$RIG_HOST:~/$REMOTE/stats/" "$OUT/stats/"
ssh -o BatchMode=yes "$RIG_HOST" "rm -rf ~/$REMOTE"

echo "== results"
for r in "$OUT/stats/"*.result; do echo "  $(cat "$r")"; done
for s in snow_globe midnight_sleigh snow_globe_v1 midnight_sleigh_v1; do
    if [ -f "$OUT/stats/$s.tsv" ]; then
        python3 "$SCORER" --tsv "$s" "$OUT/stats/$s.tsv" | sed 's/^/  /'
    fi
done
echo "artifacts: $OUT"
