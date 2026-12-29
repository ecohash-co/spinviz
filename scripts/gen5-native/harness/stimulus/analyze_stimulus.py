#!/usr/bin/env python3
"""analyze_stimulus.py — per-stimulus response summary for one scene.

Reads the glsl_gate stats TSVs produced by run_stimulus_matrix.sh
(`frame rms lum delta sat edge`, 60 s @ 30 fps = 1800 rows, or @ 60 fps =
3600 rows) plus optional cached uniform-timeline TSVs
(`frame t u_bass u_mid u_treble u_energy u_beat u_slow u_phrase rms`), and
writes a markdown report.

The composite scorer's windows are hard-coded to the profile3 60 s protocol
(frames 900-1049 silence / 1050-1649 music / 1650-1799 silence); on
stimulus WAVs those windows do not line up with the stimulus's own event
schedule. So the scorer's *subset* metrics that are window-independent
(xcorr, lag, mo, dsil, ratio, strobe, edge) are reported only as
diagnostics, and all contrast/lag/recovery numbers here are computed on
windows this script derives from the *stimulus definition*, at any fps.

Usage:
  python3 analyze_stimulus.py --stats-dir DIR --scene NAME [--fps 30]
        [--uniforms-dir DIR] [--out STIMULUS-RESULTS-<scene>.md]
where DIR/<stim>.tsv are the gate stats files named after the stimuli.
"""
import argparse
import math
from pathlib import Path

import numpy as np

HERE = Path(__file__).resolve().parent
STIMULI = [
    "silence_digital", "silence_near",
    "bass_only_events", "mid_only_events", "treble_only_events",
    "onsets_sparse", "onsets_dense",
    "gain_3db", "gain_10db", "gain_20db",
    "crescendo_decrescendo",
    "same_energy_steady", "same_energy_gapped",
    "track_transition", "recovery_after_silence",
]

# Event schedule per stimulus in seconds: (event_intervals, silent_intervals)
# Derived from make_stimuli.py (keep in sync if the generator changes).
def schedule(name):
    if name in ("silence_digital", "silence_near"):
        return [], [(0.0, 60.0)]
    if name in ("bass_only_events", "mid_only_events"):
        return [(t, t + 0.5) for t in np.arange(3.0, 58.0, 3.0)], None
    if name == "treble_only_events":
        return [(t, t + 0.25) for t in np.arange(3.0, 58.0, 3.0)], None
    if name == "onsets_sparse":
        return [(t, t + 0.08) for t in np.arange(2.0, 58.0, 2.0)], None
    if name == "onsets_dense":
        return [(t, t + 0.06) for t in np.arange(0.25, 58.0, 0.25)], None
    if name.startswith("gain_"):
        return [(float(k), float(k) + 0.35) for k in range(1, 59)], None
    if name == "crescendo_decrescendo":
        return [(10.0, 30.0)], [(0.0, 10.0), (30.0, 60.0)]
    if name == "same_energy_steady":
        return [(0.0, 60.0)], []
    if name == "same_energy_gapped":
        return [(0.0, 16.0), (20.0, 36.0), (40.0, 56.0)], [(16.0, 20.0), (36.0, 40.0), (56.0, 60.0)]
    if name == "track_transition":
        return [(0.0, 26.5), (28.0, 60.0)], [(26.5, 28.0)]
    if name == "recovery_after_silence":
        return [(0.0, 20.0), (40.0, 60.0)], [(20.0, 40.0)]
    return [], []


def intervals_mask(intervals, n, fps):
    m = np.zeros(n, dtype=bool)
    for a, b in intervals:
        i0 = max(0, int(math.floor(a * fps)))
        i1 = min(n, int(math.ceil(b * fps)))
        m[i0:i1] = True
    return m


def mask_windows(name, n, fps):
    ev, si = schedule(name)
    me = intervals_mask(ev, n, fps)
    if si is None:
        ms = ~me
    else:
        ms = intervals_mask(si, n, fps)
    return me, ms


def best_lag(rms, delta, max_lag=15):
    """Positive lag = visual delta lags audio onset (frames)."""
    o = np.maximum(0.0, np.diff(rms, prepend=rms[0]))
    o = np.convolve(o, [0.25, 0.5, 0.25], mode="same")
    best_r, best_l = 0.0, 0
    for lag in range(-3, max_lag + 1):
        if lag >= 0:
            a, b = delta[lag:], o[: len(o) - lag] if lag else o
        else:
            a, b = delta[:lag], o[-lag:]
        if len(a) < 10 or a.std() < 1e-9 or b.std() < 1e-9:
            continue
        r = float(np.corrcoef(a, b)[0, 1])
        if abs(r) > abs(best_r):
            best_r, best_l = r, lag
    return best_r, best_l


def compute_scorer(tsv_path):
    """Run the vendored scorer; report its component metrics, flag caveat."""
    import subprocess
    import sys
    scorer = HERE.parent / "score_reactivity.py"
    try:
        out = subprocess.run(
            [sys.executable, str(scorer), "--tsv", "x", str(tsv_path)],
            capture_output=True, text=True, timeout=60)
        line = out.stdout.strip()
        if not line.startswith("SCORE\t"):
            return None
        parts = line.split("\t")
        d = {"_score": float(parts[2])}
        for p in parts[3:]:
            k, _, v = p.partition("=")
            d[k] = v
        return d
    except Exception:
        return None


def fmt(x, nd=3):
    if x is None or (isinstance(x, float) and not math.isfinite(x)):
        return "n/a"
    return f"{x:.{nd}f}"


def analyze_one(name, tsv_path, fps, uniforms=None):
    d = np.loadtxt(tsv_path, delimiter="\t", ndmin=2)
    n = d.shape[0]
    rms, lum, delta, sat, edge = d[:, 1], d[:, 2], d[:, 3], d[:, 4], d[:, 5]
    ev, si = mask_windows(name, n, fps)
    finite = bool(np.all(np.isfinite(d)))
    row = {
        "name": name, "frames": n, "finite": finite,
        "rms_mean": float(rms.mean()), "rms_peak": float(rms.max()),
        "lum_mean": float(lum.mean()), "lum_peak": float(lum.max()),
        "lum_std": float(lum.std()),
        "delta_mean": float(delta.mean()), "delta_peak": float(delta.max()),
        "delta_event": float(delta[ev].mean()) if ev.any() else None,
        "delta_rest": float(delta[si].mean()) if si.any() else None,
        "delta_last": float(delta[-1]),
        "edge_mean": float(edge.mean()),
    }
    if row["delta_event"] is not None and row["delta_rest"] is not None:
        row["contrast"] = row["delta_event"] / max(row["delta_rest"], 1e-6)
    else:
        row["contrast"] = None
    row["xcorr"], row["lag"] = best_lag(rms, delta)
    row["scorer"] = compute_scorer(tsv_path)
    if uniforms is not None and len(uniforms) == n:
        row["u"] = {k: (float(uniforms[:, i].mean()), float(uniforms[:, i].max()))
                    for i, k in enumerate(["u_bass", "u_mid", "u_treble", "u_energy",
                                           "u_beat", "u_slow", "u_phrase"])}
    else:
        row["u"] = None
    return row


def recovery_metrics(rows_by_name, fps):
    """Recovery: delta right after a silent gap vs steady-state before it."""
    out = {}
    for name, t_before, gap_a, gap_b in [
        ("recovery_after_silence", 20.0, 20.0, 40.0),
        ("track_transition", 26.5, 26.5, 28.0),
    ]:
        if name not in rows_by_name:
            continue
        r = rows_by_name[name]
        d = r["_delta"]
        n = len(d)
        pre = slice(int((gap_a - 3.0) * fps), int(gap_a * fps))
        after = slice(int(gap_b * fps), min(n, int((gap_b + 2.0) * fps)))
        gap = slice(int((gap_a + 0.3) * fps), int(max(gap_a + 0.3, gap_b - 0.3) * fps))
        out[name] = {
            "pre": float(d[pre].mean()), "gap": float(d[gap].mean()) if gap.stop > gap.start else None,
            "post": float(d[after].mean()),
            "ratio_post_pre": float(d[after].mean() / max(d[pre].mean(), 1e-6)),
        }
    return out


def main():
    ap = argparse.ArgumentParser(description=__doc__,
                                 formatter_class=argparse.RawDescriptionHelpFormatter)
    ap.add_argument("--stats-dir", required=True)
    ap.add_argument("--scene", required=True, help="scene tag, e.g. candle_choir")
    ap.add_argument("--fps", type=int, default=30)
    ap.add_argument("--uniforms-dir", default=None)
    ap.add_argument("--out", default=None)
    ap.add_argument("--note", default="", help="one-line run note (binary, host, time)")
    args = ap.parse_args()

    sdir = Path(args.stats_dir)
    rows = []
    deltas = {}
    for name in STIMULI:
        p = sdir / f"{name}.tsv"
        if not p.exists():
            continue
        u = None
        if args.uniforms_dir:
            up = Path(args.uniforms_dir) / f"{name}.tsv"
            if up.exists():
                ud = np.loadtxt(up, delimiter="\t", ndmin=2)
                if ud.shape[1] >= 3:
                    u = ud[:, 2:10]
        r = analyze_one(name, p, args.fps, u)
        d = np.loadtxt(p, delimiter="\t", ndmin=2)
        deltas[name] = d[:, 3]
        r["_delta"] = deltas[name]
        rows.append(r)

    rec = recovery_metrics({r["name"]: dict(r, _delta=deltas[r["name"]]) for r in rows}, args.fps)

    # gain monotonicity: gain_20db <= gain_10db <= gain_3db for mean delta and lum
    gain = {r["name"]: r for r in rows if r["name"].startswith("gain_")}
    gain_note = ""
    if len(gain) == 3:
        dm = [gain[k]["delta_mean"] for k in ("gain_20db", "gain_10db", "gain_3db")]
        lm = [gain[k]["lum_mean"] for k in ("gain_20db", "gain_10db", "gain_3db")]
        gain_note = (f"mean delta 20→3 dB: {dm[0]:.3f} → {dm[1]:.3f} → {dm[2]:.3f} "
                     f"({'monotonic' if dm[0] <= dm[1] <= dm[2] else 'NOT monotonic'}); "
                     f"mean lum: {lm[0]:.1f} → {lm[1]:.1f} → {lm[2]:.1f} "
                     f"({'monotonic' if lm[0] <= lm[1] <= lm[2] else 'NOT monotonic'})")

    lines = []
    lines.append(f"# Controlled-stimulus response — `{args.scene}`")
    lines.append("")
    if args.note:
        lines.append(args.note)
        lines.append("")
    lines.append(f"Stats: {args.stats_dir} ({args.fps} fps). Windows derived from the "
                 "stimulus schedule, not the scorer's fixed profile3 windows.")
    lines.append("")
    lines.append("## Per-stimulus summary")
    lines.append("")
    lines.append("| stimulus | lum mean/peak | delta mean/peak | delta event | delta rest | contrast | xcorr | lag (fr) | edge | finite |")
    lines.append("|---|---|---|---|---|---|---|---|---|---|")
    for r in rows:
        lines.append(
            f"| {r['name']} | {r['lum_mean']:.1f}/{r['lum_peak']:.0f} | "
            f"{r['delta_mean']:.3f}/{r['delta_peak']:.2f} | "
            f"{fmt(r['delta_event'])} | {fmt(r['delta_rest'])} | {fmt(r['contrast'], 2)} | "
            f"{r['xcorr']:.2f} | {r['lag']} | {r['edge_mean']:.2f} | {'yes' if r['finite'] else 'NO'} |")
    lines.append("")
    lines.append("`contrast` = mean delta in event windows / mean delta in non-event windows "
                 "(silent windows per the stimulus schedule). `xcorr`/`lag`: Pearson r between "
                 "per-frame `delta` and the smoothed positive RMS onset, best lag in frames over "
                 "−3..15; positive lag = picture trails sound.")
    lines.append("")
    lines.append("## Derived invariants")
    lines.append("")
    lines.append(f"- **Gain sweep** (identical material, 20/10/3 dBFS peak): {gain_note or 'n/a'}")
    if rec:
        for k, v in rec.items():
            lines.append(f"- **Recovery — {k}**: delta pre-gap={v['pre']:.3f}, in-gap={fmt(v['gap'])}, "
                         f"post-gap={v['post']:.3f}, post/pre={v['ratio_post_pre']:.2f}")
    sd = next((r for r in rows if r["name"] == "silence_digital"), None)
    if sd:
        lines.append(f"- **Digital silence** (rest state): delta mean={sd['delta_mean']:.3f}, peak={sd['delta_peak']:.2f}, "
                     f"lum mean={sd['lum_mean']:.1f} (delta→0 and lum steady is the intended rest state)")
    sn = next((r for r in rows if r["name"] == "silence_near"), None)
    if sn and sd:
        lines.append(f"- **Near silence vs digital**: delta mean {sn['delta_mean']:.3f} vs {sd['delta_mean']:.3f} "
                     f"(analyser floor must not pump the scene)")
    se = {r["name"]: r for r in rows if r["name"].startswith("same_energy_")}
    if len(se) == 2:
        a, b = se["same_energy_steady"], se["same_energy_gapped"]
        lines.append(f"- **Same mean energy, different structure**: steady delta mean={a['delta_mean']:.3f}, "
                     f"gapped delta mean={b['delta_mean']:.3f}, rest delta={fmt(b['delta_rest'])} "
                     f"(same average energy should not force identical visual trajectories)")
    lines.append("")
    lines.append("## Scorer component metrics (diagnostic only)")
    lines.append("")
    lines.append("The vendored scorer's windows are hard-coded to the profile3 60 s layout "
                 "(music = frames 1050–1649). On stimulus WAVs those frames are arbitrary, so "
                 "**do not read `mo`, `ratio`, `dsil`, `rhy`, `score`, or `flags` as stimulus "
                 "contrast**; `xcorr`/`lag` (computed by this script over the whole file) and "
                 "`strobe`/`lum` are the only meaningful columns. Recorded for reproducibility only.")
    lines.append("")
    lines.append("| stimulus | score | xcorr(scorer) | mo | ratio | dsil | rhy | lum | strobe | flags |")
    lines.append("|---|---|---|---|---|---|---|---|---|---|")
    for r in rows:
        s = r["scorer"]
        if not s:
            lines.append(f"| {r['name']} | n/a | | | | | | | | |")
            continue
        lines.append(f"| {r['name']} | {s.get('_score')} | {s.get('xcorr')} | {s.get('mo')} | "
                     f"{s.get('ratio')} | {s.get('dsil')} | {s.get('rhy')} | {s.get('lum')} | "
                     f"{s.get('strobe')} | {s.get('flags')} |")
    lines.append("")
    with_u = [r for r in rows if r["u"]]
    if with_u:
        lines.append("## Uniform timeline means/peaks (probe/uniform_timeline.glsl)")
        lines.append("")
        lines.append("| stimulus | bass | mid | treble | energy | beat | slow | phrase |")
        lines.append("|---|---|---|---|---|---|---|---|")
        for r in with_u:
            u = r["u"]
            lines.append("| " + r["name"] + " | " + " | ".join(
                f"{u[k][0]:.4f}/{u[k][1]:.4f}" for k in
                ["u_bass", "u_mid", "u_treble", "u_energy", "u_beat", "u_slow", "u_phrase"]) + " |")
        lines.append("")
    out = args.out or str(Path(f"STIMULUS-RESULTS-{args.scene}.md"))
    Path(out).write_text("\n".join(lines) + "\n")
    print(f"wrote {out} ({len(rows)} stimuli)")


if __name__ == "__main__":
    main()
