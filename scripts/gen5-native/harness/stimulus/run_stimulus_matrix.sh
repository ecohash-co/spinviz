#!/usr/bin/env bash
# run_stimulus_matrix.sh — render one scene against the controlled-stimulus
# WAV suite on gpu-rig (GPU device 1), pull stats back, and summarize.
#
# Usage:
#   scripts/gen5-native/harness/stimulus/run_stimulus_matrix.sh <scene.glsl> [scene_tag]
# Env:
#   FPS=30|60            frame rate (default 30; 60 runs 3600 frames)
#   FRAMES=N             override frame count (default 60*FPS)
#   UNIFORMS=1|0         also run the uniform meter probe (7 channels, default 1)
#   DUMP=1|0             dump PPM frames every 300 frames (default 0)
#   RIG_HOST=gpu-rig       ssh host
#   KEEP_REMOTE=1        keep ~/rig-work/stimulus-run/<tag>/ on gpu-rig
#
# Grid/size are left at the gate defaults (640x360). All runs are sequential
# (gate etiquette: one render process at a time, device 1).
#
# Outputs (in ./out/<tag>/, untracked):
#   stim/<name>.tsv        gate stats per stimulus (frame rms lum delta sat edge)
#   stim/<name>.result     RESULT line; <name>.stderr has the gate log
#   uniforms/<name>.tsv    frame, t, u_bass, u_mid, u_treble, u_energy,
#                          u_beat, u_slowEnergy, u_phrase  (probe: v = (lum/255)^2)
#   STIMULUS-RESULTS-<tag>.md   summary table (also copied to $HERE/)
set -euo pipefail

HERE="$(cd "$(dirname "$0")" && pwd)"
SCENE="${1:?usage: $0 <scene.glsl> [scene_tag]}"
[ -f "$SCENE" ] || { echo "no such shader: $SCENE" >&2; exit 2; }
SCENE_ABS="$(cd "$(dirname "$SCENE")" && pwd)/$(basename "$SCENE")"
TAG="${2:-$(basename "$SCENE_ABS" .glsl)}"
TAG="${TAG//[^A-Za-z0-9_]/_}"
FPS="${FPS:-30}"
FRAMES="${FRAMES:-$((60 * FPS))}"
UNIFORMS="${UNIFORMS:-1}"
DUMP="${DUMP:-0}"
RIG_HOST="${RIG_HOST:-gpu-rig}"
# The shell's in-process rsync builtin mishandles directory sources with the
# trailing slash form; prefer the system binary when present.
RSYNC=/usr/bin/rsync
[ -x "$RSYNC" ] || RSYNC=rsync
REMOTE="rig-work/stimulus-run/$TAG"
OUT="$HERE/out/$TAG"
STIM_LIST="silence_digital silence_near bass_only_events mid_only_events treble_only_events onsets_sparse onsets_dense gain_3db gain_10db gain_20db crescendo_decrescendo same_energy_steady same_energy_gapped track_transition recovery_after_silence"
mkdir -p "$OUT/stim" "$OUT/uniforms"

# --- 1. WAVs (regenerate if missing) ---------------------------------------
if [ ! -f "$HERE/wav/silence_digital.wav" ] || [ ! -f "$HERE/wav/MANIFEST.tsv" ]; then
    python3 "$HERE/make_stimuli.py"
fi

# --- 2. stage on gpu-rig: WAVs + scene + probe variants -----------------------
ssh -o BatchMode=yes "$RIG_HOST" "rm -rf ~/$REMOTE && mkdir -p ~/$REMOTE/wav ~/$REMOTE/stim ~/$REMOTE/probe"
"$RSYNC" -q -rt "$HERE/wav/" "$RIG_HOST:~/$REMOTE/wav/"
"$RSYNC" -q -rt "$SCENE_ABS" "$RIG_HOST:~/$REMOTE/scene.glsl"
# pre-substitute PROBE_CHANNEL 0..6 locally (no remote sed needed)
for ch in 0 1 2 3 4 5 6; do
    sed "s/#define PROBE_CHANNEL 0/#define PROBE_CHANNEL $ch/" "$HERE/probe/uniform_timeline.glsl" \
        >"$OUT/uniforms/_u$ch.glsl"
    "$RSYNC" -q -rt "$OUT/uniforms/_u$ch.glsl" "$RIG_HOST:~/$REMOTE/probe/u$ch.glsl"
done
rm -f "$OUT/uniforms/_u"*.glsl

# --- 3+4. run scene + probe per stimulus (single remote shell batch) --------
DUMP_ARG=""
[ "$DUMP" = 1 ] && DUMP_ARG="--dump stim/dumps --dump-every 300"
PROBE_CMD=""
if [ "$UNIFORMS" = 1 ]; then
    PROBE_CMD='
for s in '"$STIM_LIST"'; do
  for ch in 0 1 2 3 4 5 6; do
    ~/rig-work/glsl_gate --device 1 --fps '"$FPS"' --frames '"$FRAMES"' \
      --wav wav/$s.wav --stats probe/ch${ch}_$s.tsv probe/u$ch.glsl >/dev/null 2>&1
  done
done'
fi

T0=$(date +%s)
ssh -o BatchMode=yes "$RIG_HOST" "cd ~/$REMOTE && set -e
for s in $STIM_LIST; do
  ~/rig-work/glsl_gate --device 1 --fps $FPS --frames $FRAMES \
    --wav wav/\$s.wav --stats stim/\$s.tsv $DUMP_ARG scene.glsl \
    >stim/\$s.result 2>stim/\$s.stderr
done
$PROBE_CMD"
T1=$(date +%s)
echo "gpu-rig render time (scene + probe, $FPS fps, $FRAMES frames): $((T1 - T0)) s"

# --- 5. pull back -----------------------------------------------------------
"$RSYNC" -q -rt "$RIG_HOST:~/$REMOTE/stim/" "$OUT/stim/" --exclude 'dumps'
"$RSYNC" -q -rt "$RIG_HOST:~/$REMOTE/probe/" "$OUT/uniforms/" --exclude '*.glsl' || true
for s in $STIM_LIST; do
    grep -q $'\tPASS\t' "$OUT/stim/$s.result" || { echo "compile/run FAIL: $s"; head -20 "$OUT/stim/$s.stderr"; }
done

# --- 6. stitch per-channel probe TSVs into a uniform timeline ---------------
if [ "$UNIFORMS" = 1 ]; then
    python3 - "$OUT/uniforms" "$FPS" $STIM_LIST <<'PY'
import sys, numpy as np
from pathlib import Path
d, fps = Path(sys.argv[1]), int(sys.argv[2])
for s in sys.argv[3:]:
    chunks = []
    for ch in range(7):
        arr = np.loadtxt(d / f"ch{ch}_{s}.tsv", delimiter="\t", ndmin=2)
        chunks.append((arr[:, 2] / 255.0) ** 2)
    n = len(chunks[0])
    fr = np.arange(n)
    out = np.column_stack([fr, fr / fps] + chunks)
    np.savetxt(d / f"{s}.tsv", out, fmt=["%d", "%.4f"] + ["%.5f"] * 7, delimiter="\t")
    for ch in range(7):
        (d / f"ch{ch}_{s}.tsv").unlink()
PY
fi

# --- 7. analyze -------------------------------------------------------------
python3 "$HERE/analyze_stimulus.py" --stats-dir "$OUT/stim" --scene "$TAG" --fps "$FPS" \
    ${UNIFORMS:+--uniforms-dir "$OUT/uniforms"} \
    --out "$OUT/STIMULUS-RESULTS-$TAG.md" \
    --note "run: \`glsl_gate --device 1 --fps $FPS --frames $FRAMES\` on $RIG_HOST ($(date -u +%Y-%m-%d)); scene: \`$SCENE_ABS\`"
cp "$OUT/STIMULUS-RESULTS-$TAG.md" "$HERE/STIMULUS-RESULTS-$TAG.md"
echo "Wrote $HERE/STIMULUS-RESULTS-$TAG.md"

if [ "${KEEP_REMOTE:-0}" != 1 ]; then
    ssh -o BatchMode=yes "$RIG_HOST" "rm -rf ~/$REMOTE"
fi
