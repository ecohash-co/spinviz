#!/usr/bin/env python3
# ---------------------------------------------------------------------------
# VENDORED COPY — provenance
#   Source host/path : gpu-rig (ssh gpu-rig) : ~/rig-work/score_reactivity.py
#                      (= /home/agent/rig-work/score_reactivity.py)
#   Date copied      : 2026-12-28
#   Source mtime     : 2026-08-31 18:59:41 UTC
#   Original sha256  : d04241cf98dd170bc2533ba7c3b875901cb40ebf11cd7aea705d29c6ae101e5d
#
# Local adaptations (behaviour of scoring/output is unchanged):
#   - Added this provenance header.
#   - Added `--version` flag (prints vendored/upstream sha256 and exits).
#   - `import hashlib`/`os` added only for `--version`.
# See scripts/gen5-native/harness/SCORER.md (metric definitions),
#     scripts/gen5-native/harness/SCORER-CHARACTERIZATION.md (controlled-input
#     behaviour), scripts/gen5-native/harness/scorer_version.txt.
# ---------------------------------------------------------------------------
"""score_reactivity.py — gate v3 reactivity scorer (calibrated 2026-08-31).

Input: per-frame stats TSV from preset_gate v3
(columns: frame, rms, lum, delta, sat, edge), rendered with
  --fps 30 --frames 1800 --wav profile3.wav
against the scripted 60 s profile:
  frames    0- 899  30 s music warmup (excluded from scoring; lets slow
                    feedback presets develop, like a mid-set preset switch)
  frames  900-1049  5 s silence      (head)
  frames 1050-1649  20 s music       (scored music window)
  frames 1650-1799  5 s silence      (tail)

Features (music window unless noted):
  log1pmo  log(1+mean frame delta)            motion presence
  xcorr    max Pearson r, frame delta vs onset envelope, lag 0..5
  arch     max(reactive, choreographic) archetype:
             reactive      = log(music/silence delta ratio)/log(19)
             choreographic = log1p(silence delta)/log1p(6)
  lr2      p90-p10 of detrended luminance     musical brightness dynamics
  edge     log(1+mean gradient energy)        structural detail
  rhy      beat-period autocorr of detrended delta (124 BPM = 14.5 fr)

Score = 50 + 20 * (standardized features . weights), then sanity penalties:
  static (music delta < 0.5), black (lum < 3), blown+static (lum > 220 and
  delta < 1), strobe (p95 lum jump > 30). Clamped to 0..100.

Calibration (38 presets): 6 study-set masterpieces > 28 SpinViz ambients
> 3 dead controls (margin +0.03; see calibration table in session log).

Usage:
  score_reactivity.py stats.tsv
  score_reactivity.py --tsv ID stats.tsv   -> one machine-readable line
"""
import hashlib
import os
import sys
import numpy as np

UPSTREAM_SHA256 = "d04241cf98dd170bc2533ba7c3b875901cb40ebf11cd7aea705d29c6ae101e5d"


def _self_sha256():
    # Added for --version (not part of upstream scorer).
    try:
        with open(os.path.abspath(__file__), "rb") as fh:
            return hashlib.sha256(fh.read()).hexdigest()
    except OSError:
        return "unknown"

FPS = 30
N_FRAMES = 1800
HEAD_S, HEAD_E = 900, 1050
MUS_S, MUS_E = 1050, 1650
TAIL_S, TAIL_E = 1650, 1800
BEAT = FPS * 60.0 / 124.0

MU = [0.884871, 0.15076, 0.402799, 0.648565, 1.977446, 0.311987]
SD = [0.870637, 0.125498, 0.360179, 0.757879, 0.79324, 0.219892]
W  = [0.040033, 0.050041, 0.546656, 0.0, 0.338249, 0.025021]


def pearson(a, b):
    a = a - a.mean()
    b = b - b.mean()
    den = np.sqrt((a * a).sum() * (b * b).sum())
    return float((a * b).sum() / den) if den > 1e-9 else 0.0


def metrics(d):
    if d.shape[0] < N_FRAMES:
        raise ValueError(f"expected {N_FRAMES} frames, got {d.shape[0]}")
    rms, lum, delta = d[:, 1], d[:, 2], d[:, 3]
    edge = d[:, 5]

    onset = np.maximum(0.0, np.diff(rms, prepend=rms[0]))
    onset = np.convolve(onset, [0.25, 0.5, 0.25], mode="same")
    xc, xlag = 0.0, 0
    for lag in range(6):
        r = pearson(delta[MUS_S + 30 + lag:MUS_E], onset[MUS_S + 30:MUS_E - lag])
        if r > xc:
            xc, xlag = r, lag

    d_mus = float(delta[MUS_S:MUS_E].mean())
    d_sil = float(np.concatenate([delta[HEAD_S + 60:HEAD_E],
                                  delta[TAIL_S + 60:TAIL_E]]).mean())
    ratio = d_mus / max(d_sil, 0.05)

    dm = delta[MUS_S + 30:MUS_E]
    w = int(round(BEAT * 2))
    ker = np.ones(w) / w
    x = dm - np.convolve(dm, ker, mode="same")
    den = (x * x).sum()

    def ac(l):
        l = int(round(l))
        return float((x[l:] * x[:-l]).sum() / den) if den > 1e-9 else 0.0

    rhy = max(ac(BEAT), ac(BEAT / 2), ac(BEAT * 2), 0.0)

    lm = lum[MUS_S:MUS_E]
    lres = lm - np.convolve(lm, ker, mode="same")
    lr2 = float(np.percentile(lres, 90) - np.percentile(lres, 10))

    lum_m = float(lm.mean())
    strobe = float(np.percentile(np.abs(np.diff(lm)), 95))
    decay = float(lum[MUS_E - 300:MUS_E].mean()) / max(float(lum[MUS_S:MUS_S + 300].mean()), 1e-3)

    return dict(xcorr=xc, lag=xlag, d_mus=d_mus, d_sil=d_sil, ratio=ratio,
                rhy=rhy, lr2=lr2, edge=float(edge[MUS_S:MUS_E].mean()),
                lum=lum_m, strobe=strobe, decay=decay)


def score(m):
    f = np.array([
        np.log1p(m["d_mus"]),
        m["xcorr"],
        max(np.log(max(m["ratio"], 0.1)) / np.log(19.0),
            np.log1p(m["d_sil"]) / np.log1p(6.0)),
        np.log1p(m["lr2"]),
        np.log1p(m["edge"]),
        m["rhy"],
    ])
    z = float(((f - np.array(MU)) / np.array(SD)) @ np.array(W))
    s = 50.0 + 20.0 * z

    flags = []
    if m["d_mus"] < 0.5:
        s -= 40.0 * (0.5 - m["d_mus"]) / 0.5
        flags.append("static")
    if m["lum"] < 3.0:
        s -= 30.0
        flags.append("black")
    elif m["lum"] < 8.0:
        flags.append("dim")
    if m["lum"] > 220.0 and m["d_mus"] < 1.0:
        s -= 30.0
        flags.append("blown")
    elif m["lum"] > 220.0:
        flags.append("bright")
    if m["strobe"] > 30.0:
        s -= 25.0 * min((m["strobe"] - 30.0) / 50.0, 1.0)
        flags.append("strobe")
    if m["decay"] < 0.5:
        flags.append("fading")
    return max(0.0, min(100.0, s)), flags


def main():
    args = sys.argv[1:]
    if args and args[0] == "--version":  # Added locally; upstream scorer has no --version.
        print(f"score_reactivity.py vendored_sha256={_self_sha256()} "
              f"upstream_sha256={UPSTREAM_SHA256}")
        return
    as_tsv, ident = False, None
    if args and args[0] == "--tsv":
        as_tsv, ident = True, args[1]
        args = args[2:]
    if len(args) != 1:
        print(__doc__, file=sys.stderr)
        sys.exit(2)
    try:
        d = np.loadtxt(args[0], delimiter="\t", ndmin=2)
        m = metrics(d)
        s, flags = score(m)
    except Exception as e:
        if as_tsv:
            print(f"SCORE\t{ident}\t-1.0\terror={e}")
            return
        raise
    fl = ",".join(flags) or "-"
    print(f"SCORE\t{ident if as_tsv else args[0]}\t{s:.1f}\t"
          f"xcorr={m['xcorr']:.3f}\tlag={m['lag']}\tmo={m['d_mus']:.2f}\t"
          f"ratio={m['ratio']:.2f}\tdsil={m['d_sil']:.2f}\trhy={m['rhy']:.3f}\t"
          f"edge={m['edge']:.2f}\tlr2={m['lr2']:.2f}\tlum={m['lum']:.1f}\t"
          f"decay={m['decay']:.2f}\tstrobe={m['strobe']:.1f}\tflags={fl}")


if __name__ == "__main__":
    main()
