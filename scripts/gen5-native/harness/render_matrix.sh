#!/usr/bin/env bash
# render_matrix.sh — evidence product #2 from docs/VISUAL-SKILL-PACK §3.2.
#
# What the current glsl_gate CAN vary (verified by reading
# scripts/gen5-native/harness/glsl_gate.cpp, identical to gpu-rig
# ~/rig-work/glsl_gate.cpp):
#   --fps 30|60        u_time = frame/fps; samples_per_frame = rate/fps
#                      (44100/30 = 1470 exact, 44100/60 = 735 exact)
#   --frames N         length; 1800 @30fps = 60 s, 3600 @60fps = 60 s
#   --wav FILE         arbitrary PCM16/float32 WAV (first channel analysed)
#   --width/--height   surface size (u_resolution; default 640x360)
#   --v1               pins u_slowEnergy/u_phrase to 0 (v1-engine fallback)
#   --dump/--dump-every  PPM captures at chosen frames
#   --device N         EGL CUDA device index (1 = RTX 3090)
#
# What it CANNOT vary (gaps, documented honestly):
#   * post graph off/on — glsl_gate is single-pass bare-scene only; no bloom,
#     feedback, or post flag exists in the binary/source. Post-off == gate
#     output; post-on requires the real app engine (Android/tvOS) or a
#     separate post-pass harness; do not claim gate covers post.
#   * time jumps — there is NO --time-offset flag; the gate always feeds
#     u_time = frame/fps starting at 0. Workaround below: a generated
#     wrapper renames every USE of u_time to (u_time + OFFSET) while keeping
#     the uniform declaration name `u_time` so the gate still sets it
#     (L548-611 of glsl_gate.cpp: glGetUniformLocation(prog,"u_time")).
#     This is text substitution, not a gate feature; scenes whose u_time is
#     wrapped through aliases (e.g. `float t = u_time;`) still work because
#     all token uses are rewritten.
#   * pause/seek/lifecycle, per-frame uniform logging — gate has no seek, and
#     uniforms are not logged; use stimulus/probe/uniform_timeline.glsl for
#     the analysis-rate timeline (note: the probe reads the *analysis* chain,
#     independent of the scene; the gate's rPerFrame lerp is not exposed).
#
# Matrix implemented here:
#   A. baseline sections: fixed musical sections x silence before/between/
#      after. Uses the stimulus WAVs (silence_digital, same_energy_steady,
#      same_energy_gapped, track_transition) plus arbitrary WAV passed via
#      --sections-wav.
#   B. frame-schedule equivalence: same WAV at --fps 30 (1800 frames) and
#      --fps 60 (3600 frames); compare stats at identical timestamps
#      (t = f/fps). NOTE: u_beat decays x0.85 *per render frame* (half-life
#      4.27 frames: 142 ms @30, 71 ms @60) so beat-driven scenes are expected
#      to differ; the comparison reports that divergence explicitly.
#   C. time jumps: wrapper offsets 0 s, 3600 s (1 h), 86400 s (1 day),
#      604800 s (7 d) over a short audio pass to test float precision /
#      phase wrapping (resonant-plate did a 24 h soak by hand).
#   D. long-form: 15 min (27000 frames @30) or 30 min (54000) straight run —
#      documented cost: ~4 s per 1800 frames on RTX 3090 for simple scenes,
#      measured per scene here; dumps disabled.
#
# Usage:
#   scripts/gen5-native/harness/render_matrix.sh <scene.glsl> [tag]
# Env:
#   RIG_HOST=gpu-rig  DEVICE=1  LONG_FRAMES=27000  LONG_FPS=30  KEEP_REMOTE=0
#   DO_LONG=1 (default 0 — 15-min run is opt-in; takes ~1 min simple scene)
#   SECTION_WAV=path/to/other.wav (optional extra section track)
set -euo pipefail

HERE="$(cd "$(dirname "$0")" && pwd)"
STIM="$HERE/stimulus"
SCENE="${1:?usage: $0 <scene.glsl> [tag]}"
[ -f "$SCENE" ] || { echo "no such shader: $SCENE" >&2; exit 2; }
SCENE_ABS="$(cd "$(dirname "$SCENE")" && pwd)/$(basename "$SCENE")"
TAG="${2:-$(basename "$SCENE_ABS" .glsl)}"
TAG="${TAG//[^A-Za-z0-9_]/_}"
RIG_HOST="${RIG_HOST:-gpu-rig}"
DEVICE="${DEVICE:-1}"
LONG_FRAMES="${LONG_FRAMES:-27000}"
LONG_FPS="${LONG_FPS:-30}"
DO_LONG="${DO_LONG:-0}"
RSYNC=/usr/bin/rsync; [ -x "$RSYNC" ] || RSYNC=rsync
REMOTE="rig-work/render-matrix/$TAG"
OUT="$STIM/out/matrix/$TAG"
mkdir -p "$OUT/fps30" "$OUT/fps60" "$OUT/time" "$OUT/long" "$OUT/wav"

[ -f "$STIM/wav/silence_digital.wav" ] || python3 "$STIM/make_stimuli.py"

ssh -o BatchMode=yes "$RIG_HOST" "rm -rf ~/$REMOTE && mkdir -p ~/$REMOTE/wav ~/$REMOTE/fps30 ~/$REMOTE/fps60 ~/$REMOTE/time ~/$REMOTE/long"
"$RSYNC" -q -rt "$STIM/wav/" "$RIG_HOST:~/$REMOTE/wav/"
"$RSYNC" -q -rt "$SCENE_ABS" "$RIG_HOST:~/$REMOTE/scene.glsl"
if [ -n "${SECTION_WAV:-}" ]; then
    "$RSYNC" -q -rt "$SECTION_WAV" "$RIG_HOST:~/$REMOTE/wav/section.wav"
    echo "section_extra=section.wav" >>"$OUT/plan.txt"
fi

# time-offset wrappers: replace every token u_time (except the declaration)
# with (u_time + OFFSET). Perl handles token boundaries.
for off in 0 3600 86400 604800; do
    perl -pe 'if (/^\s*uniform\s+float\s+u_time\s*;/) { $_; } else { s/\bu_time\b/(u_time + '"$off"'.0)/g }' \
        "$SCENE_ABS" >"$OUT/time/wrap_${off}.glsl"
    "$RSYNC" -q -rt "$OUT/time/wrap_${off}.glsl" "$RIG_HOST:~/$REMOTE/time/wrap_${off}.glsl"
done

# --- run matrix on gpu-rig ----------------------------------------------------
T0=$(date +%s)
ssh -o BatchMode=yes "$RIG_HOST" "cd ~/$REMOTE && set -e
G=~/rig-work/glsl_gate
# B. frame-schedule equivalence on the same 60 s audio (steady + gapped + events)
for w in same_energy_steady same_energy_gapped onsets_dense; do
  \$G --device $DEVICE --fps 30 --frames 1800 --wav wav/\$w.wav --stats fps30/\$w.tsv scene.glsl > fps30/\$w.result 2> fps30/\$w.stderr
  \$G --device $DEVICE --fps 60 --frames 3600 --wav wav/\$w.wav --stats fps60/\$w.tsv scene.glsl > fps60/\$w.result 2> fps60/\$w.stderr
done
# A. fixed sections x silence before/between/after (25 s clip from the
#    same-energy material; large runs use the stimulus WAVs directly)
for w in silence_digital silence_near track_transition same_energy_gapped; do
  \$G --device $DEVICE --fps 30 --frames 1800 --wav wav/\$w.wav --stats fps30/section_\$w.tsv scene.glsl > fps30/section_\$w.result 2> fps30/section_\$w.stderr
done
# also v1 fallback on the same section WAVs (post/slow-energy off)
for w in same_energy_steady track_transition; do
  \$G --device $DEVICE --fps 30 --frames 1800 --v1 --wav wav/\$w.wav --stats fps30/v1_\$w.tsv scene.glsl > fps30/v1_\$w.result 2> fps30/v1_\$w.stderr
done
# C. time jumps to 0, 1 h, 1 day, 7 d (10 s run each, steady material)
for off in 0 3600 86400 604800; do
  \$G --device $DEVICE --fps 30 --frames 300 --wav wav/same_energy_steady.wav --stats time/t\$off.tsv time/wrap_\$off.glsl > time/t\$off.result 2> time/t\$off.stderr
done
# D. long-form straight run (opt-in)
if [ '$DO_LONG' = 1 ]; then
  \$G --device $DEVICE --fps $LONG_FPS --frames $LONG_FRAMES --wav wav/same_energy_steady.wav --stats long/long.tsv scene.glsl > long/long.result 2> long/long.stderr
fi"
T1=$(date +%s)
echo "gpu-rig matrix render time: $((T1 - T0)) s"

"$RSYNC" -q -rt "$RIG_HOST:~/$REMOTE/fps30/" "$OUT/fps30/"
"$RSYNC" -q -rt "$RIG_HOST:~/$REMOTE/fps60/" "$OUT/fps60/"
"$RSYNC" -q -rt "$RIG_HOST:~/$REMOTE/time/" "$OUT/time/"
"$RSYNC" -q -rt "$RIG_HOST:~/$REMOTE/long/" "$OUT/long/" 2>/dev/null || true

# --- summarize --------------------------------------------------------------
python3 - "$OUT" "$TAG" "$DO_LONG" "$LONG_FRAMES" "$LONG_FPS" <<'PY' | tee "$OUT/RENDER-MATRIX-$TAG.md"
import sys, math
import numpy as np
from pathlib import Path
out, tag, do_long, long_frames, long_fps = Path(sys.argv[1]), sys.argv[2], sys.argv[3], int(sys.argv[4]), int(sys.argv[5])

def load(p):
    d = np.loadtxt(p, delimiter="\t", ndmin=2)
    return d[:, 1], d[:, 2], d[:, 3]  # rms, lum, delta

def summary(p):
    if not p.exists():
        return None
    rms, lum, d = load(p)
    return dict(rms=float(rms.mean()), lum=float(lum.mean()), lum_std=float(lum.std()),
                d_mean=float(d.mean()), d_peak=float(d.max()),
                d_tail=float(d[-1]), n=len(d), lum0=float(lum[0]), lum_end=float(lum[-1]),
                finite=bool(np.all(np.isfinite(np.column_stack([rms, lum, d])))))

print(f"# Render matrix — `{tag}`\n")
print("Bare-scene gate output only; post graph (bloom/feedback) is NOT in glsl_gate — see header of render_matrix.sh.\n")

print("## B. Frame-schedule equivalence (same 60 s WAV: 30 fps / 1800 fr vs 60 fps / 3600 fr)")
print("")
print("| stimulus | fps | mean lum | lum std | mean delta | peak delta |")
print("|---|---|---|---|---|---|")
for w in ("same_energy_steady", "same_energy_gapped", "onsets_dense"):
    for fps in (30, 60):
        s = summary(out / f"fps{fps}" / f"{w}.tsv")
        if s:
            print(f"| {w} | {fps} | {s['lum']:.2f} | {s['lum_std']:.2f} | {s['d_mean']:.3f} | {s['d_peak']:.2f} |")
print("")
print("Sampled at identical timestamps t=f/fps: mean lum should match closely for time-driven scenes; "
      "per-frame delta is expected to differ (30 fps averages more per frame) and beat-decay half-life "
      "is frame-rate dependent (142 ms @30, 71 ms @60) — a difference in beat-shaped response is a "
      "known analyzer property, not a render bug.\n")
# timestamp-aligned comparison
for w in ("same_energy_steady", "onsets_dense"):
    p30, p60 = out / "fps30" / f"{w}.tsv", out / "fps60" / f"{w}.tsv"
    if p30.exists() and p60.exists():
        l30 = np.loadtxt(p30, delimiter="\t", ndmin=2)[:, 2]
        l60 = np.loadtxt(p60, delimiter="\t", ndmin=2)[:, 2]
        # sample 30 fps grid from 60 fps (frame 2k ~ time k/30)
        l60s = l60[::2][: len(l30)]
        err = np.abs(l30 - l60s)
        print(f"- timestamp-aligned lum, {w}: mean |Δlum|={err.mean():.2f}, p95={np.percentile(err,95):.2f}, max={err.max():.2f}")

print("\n## A. Fixed sections × silence before/between/after")
print("")
print("| clip | mean lum | lum std | mean delta | delta first 2 s |")
print("|---|---|---|---|---|")
for w in ("silence_digital", "silence_near", "track_transition", "same_energy_gapped"):
    p = out / "fps30" / f"section_{w}.tsv"
    if p.exists():
        rms, lum, d = load(p)
        print(f"| {w} | {lum.mean():.2f} | {lum.std():.2f} | {d.mean():.3f} | {d[:60].mean():.3f} |")
for w in ("same_energy_steady", "track_transition"):
    p = out / "fps30" / f"v1_{w}.tsv"
    if p.exists():
        rms, lum, d = load(p)
        print(f"| v1 {w} | {lum.mean():.2f} | {lum.std():.2f} | {d.mean():.3f} | {d[:60].mean():.3f} |")

print("\n## C. Time jumps (10 s steady material, wrapper offset on u_time)")
print("")
print("| offset | mean lum | lum std | mean delta | finite |")
print("|---|---|---|---|---|")
for off in (0, 3600, 86400, 604800):
    s = summary(out / "time" / f"t{off}.tsv")
    if s:
        print(f"| {off} s | {s['lum']:.2f} | {s['lum_std']:.2f} | {s['d_mean']:.3f} | {'yes' if s['finite'] else 'NO'} |")
print("\nA jump changes absolute lum/motion if the scene has a long-period drift; what matters is finite output, "
      "no NaN/black/blown, and bounded delta (no precision blow-up in phase wrapping).\n")

print("## D. Long-form")
print("")
if do_long:
    s = summary(out / "long" / "long.tsv")
    if s:
        print(f"{long_frames} frames @ {long_fps} fps ({long_frames/long_fps/60:.1f} min): mean lum={s['lum']:.2f}, "
              f"lum std={s['lum_std']:.2f}, mean delta={s['d_mean']:.3f}, peak delta={s['d_peak']:.2f}, "
              f"lum first/last={s['lum0']:.2f}/{s['lum_end']:.2f}, finite={'yes' if s['finite'] else 'NO'}")
else:
    print("Not run (DO_LONG=0). Enable with `DO_LONG=1 LONG_FRAMES=27000` for a 15 min timeline; "
          "cost is linear in frames (measure: ~4 s per 1800 frames on RTX 3090 for simple scenes).")
PY

if [ "${KEEP_REMOTE:-0}" != 1 ]; then
    ssh -o BatchMode=yes "$RIG_HOST" "rm -rf ~/$REMOTE"
fi
