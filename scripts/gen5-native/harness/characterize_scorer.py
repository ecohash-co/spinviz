#!/usr/bin/env python3
"""characterize_scorer.py — controlled-input characterization of score_reactivity.py.

Generates synthetic per-frame stats TSVs (same schema glsl_gate emits:
`frame rms lum delta sat edge`, 1800 frames @ 30 fps, same profile3 60 s
music/silence protocol) for a set of canonical visual behaviours, runs the
vendored scorer on each, and prints a table. No GPU, no renderer, numpy only.

Usage:
  python3 scripts/gen5-native/harness/characterize_scorer.py [--json out.json]
"""
import argparse
import json
import subprocess
import sys
from pathlib import Path

import numpy as np

FPS = 30
N = 1800
MUS_S, MUS_E = 1050, 1650
HEAD_S, HEAD_E = 900, 1050
TAIL_S, TAIL_E = 1650, 1800
HERE = Path(__file__).resolve().parent
SCORER = HERE / "score_reactivity.py"
SEED = 1240


def rms_profile():
    """Music windows per the scorer's protocol (warmup, music, silence tail).
    Pulsed envelope (RMS-like bursts every ~10 frames at 30 fps) so the
    scorer's onset envelope has structure, like profile3.wav."""
    rng = np.random.default_rng(SEED + 1)
    env = np.zeros(N)
    for start in range(0, 900, 10):
        amp = rng.uniform(0.08, 0.30)
        env[start:start + 4] = amp * np.array([1.0, 0.7, 0.4, 0.2])[: max(0, min(4, 900 - start))]
    for start in range(MUS_S, MUS_E, 10):
        amp = rng.uniform(0.08, 0.30)
        env[start:start + 4] = amp * np.array([1.0, 0.7, 0.4, 0.2])[: max(0, min(4, MUS_E - start))]
    return env


def onset_from_rms(rms):
    """Smoothed positive rms onset, same filter the scorer uses."""
    o = np.maximum(0.0, np.diff(rms, prepend=rms[0]))
    return np.convolve(o, [0.25, 0.5, 0.25], mode="same")


def make_rows(rms, lum, delta, sat=None, edge=None):
    rows = np.zeros((N, 6))
    rows[:, 0] = np.arange(N)
    rows[:, 1] = rms
    rows[:, 2] = lum
    rows[:, 3] = delta
    rows[:, 4] = np.full(N, 55.0) if sat is None else sat
    rows[:, 5] = np.full(N, 9.0) if edge is None else edge
    return rows


def cases():
    rng = np.random.default_rng(SEED)
    rms = rms_profile()
    onset = onset_from_rms(rms)
    out = {}

    # 1. Static image: constant everywhere.
    out["static_constant"] = make_rows(rms, np.full(N, 80.0), np.zeros(N))

    # 2. White-noise-like random: independent per-frame pixel jitter.
    out["noise_random"] = make_rows(
        rms,
        80.0 + rng.uniform(-25, 25, N),
        np.abs(rng.normal(6.0, 3.0, N)),
        sat=np.full(N, 55.0),
        edge=8.0 + rng.uniform(-2, 2, N),
    )

    # 3a. Periodic flashes (6 Hz square wave, full-depth luminance).
    t = np.arange(N)
    flash = np.where((t // 5) % 2 == 0, 110.0, 50.0)
    out["flashes_6hz"] = make_rows(rms, flash, np.full(N, 8.0))
    # 3b. Mild 1 Hz pulsing (not strobe-flag territory).
    out["pulse_1hz"] = make_rows(
        rms,
        80.0 + 8.0 * np.sin(2 * np.pi * t / FPS),
        0.8 + 0.4 * np.abs(np.cos(2 * np.pi * t / FPS)),
    )

    # 4. Camera-like smooth drift: slow pan, constant-ish motion in and out of music.
    pan = np.arange(N) / FPS
    out["camera_drift"] = make_rows(
        rms,
        80.0 + 10.0 * np.sin(0.35 * pan),
        2.5 + 0.6 * np.sin(0.5 * pan),
        edge=9.0 + 0.8 * np.sin(0.3 * pan),
    )

    # 5a. Palette-only change, sat varies, NO pixel delta (impossible for the
    #     real RGB delta column, but shows which columns the scorer reads).
    out["palette_only_delta0"] = make_rows(
        rms, np.full(N, 80.0), np.zeros(N),
        sat=55.0 + 20.0 * np.sin(2 * np.pi * t / 60.0),
    )
    # 5b. Palette-only change as the gate would record it: RGB delta nonzero,
    #     luminance constant.
    out["palette_only_with_delta"] = make_rows(
        rms, np.full(N, 80.0),
        1.5 + 1.0 * np.abs(onset) * 5.0,
        sat=55.0 + 10.0 * np.sin(2 * np.pi * t / 60.0),
    )

    # 6. Genuine event response: silence -> onset-locked bursts -> decay.
    event = onset * 6.0
    ek = np.zeros(N)
    level = 0.0
    for i in range(N):
        level = max(level * 0.94, event[i])
        ek[i] = level
    ev_lum = 70.0 + 8.0 * np.sin(2 * np.pi * t / 90.0)
    out["genuine_events"] = make_rows(rms, ev_lum, 0.8 + ek)

    # 7. Beat-locked motion at 124 BPM (the rhy feature's tuned period).
    beat = 14.5
    phase = (t % beat) / beat
    out["beat_124bpm"] = make_rows(
        rms,
        80.0 + 6.0 * np.exp(-3.0 * phase),
        0.5 + 2.5 * np.exp(-4.0 * phase),
    )

    # 8. Constant-rate motion: same delta in music and silence, rms flat music.
    out["constant_motion"] = make_rows(
        np.where((t >= MUS_S) & (t < MUS_E), 0.12, 0.0),
        np.full(N, 80.0), np.full(N, 2.0),
    )

    # 9. Flag probes: black, dim, blown+static, fading.
    out["flag_black"] = make_rows(rms, np.full(N, 1.0), np.full(N, 1.0))
    out["flag_dim"] = make_rows(rms, np.full(N, 5.0), np.full(N, 1.0))
    out["flag_blown_static"] = make_rows(rms, np.full(N, 235.0), np.full(N, 0.3))
    fading = np.where(t < 1200, 120.0, 30.0)
    out["flag_fading"] = make_rows(rms, fading, np.full(N, 1.0))

    # 10. Score ceiling probe: ideal reactive signal (delta tracks onset,
    #     high ratio, beat rhythm, rich luminance dynamics).
    ideal_lum = 80.0 + 12.0 * np.sin(2 * np.pi * t / 43.0) + 6.0 * np.sin(2 * np.pi * t / 14.5)
    ideal_delta = np.where((t >= MUS_S) & (t < MUS_E), 2.0 + 8.0 * onset + 1.0 * np.exp(-3.0 * phase), 0.2)
    out["ideal_reactive"] = make_rows(rms, ideal_lum, ideal_delta)
    return out


def run_case(name, rows, tmpdir):
    path = tmpdir / f"{name}.tsv"
    np.savetxt(path, rows, fmt=["%d", "%.5f", "%.3f", "%.3f", "%.3f", "%.3f"], delimiter="\t")
    res = subprocess.run(
        [sys.executable, str(SCORER), "--tsv", name, str(path)],
        capture_output=True, text=True, check=True,
    )
    return res.stdout.strip()


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("--json", help="write raw results as JSON")
    args = ap.parse_args()
    tmp = Path("/tmp/scorer_characterization")
    tmp.mkdir(exist_ok=True)
    results = {}
    for name, rows in cases().items():
        line = run_case(name, rows, tmp)
        results[name] = line
        print(line)
    if args.json:
        Path(args.json).write_text(json.dumps(results, indent=2) + "\n")


if __name__ == "__main__":
    main()
