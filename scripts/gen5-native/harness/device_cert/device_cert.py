#!/usr/bin/env python3
"""SpinViz target-device certification lane (Wave-2 recommendation #7).

Small golden-frame set + tolerant image comparison on actual devices + frame-time
percentiles/fps evidence, usable pre-ship. Read-only toward devices: never installs,
never uninstalls, never clears app data. Packages under co.ecohash.spinviz /
co.ecohash.spinviz.SpinVizTV only.

Subcommands:
  probe                          read-only reachability of Android TVs + build-mac tvOS sim
  capture                        Android: launch app (or use foreground), wait, screencap
  tvos-capture                   tvOS simulator (via ssh build-mac): launch with hooks, screenshot
  compare A B                    tolerant perceptual comparison (never MD5 parity)
  perf                           Android frame-time percentiles (gfxinfo, SurfaceFlinger fallback)
  tvos-logs                      tvOS simulator: parse `fluid fps=` / `render fps=` / hitch lines

Examples:
  device_cert.py probe --connect 192.168.1.21:5555
  device_cert.py capture --device 192.168.1.21:5555 --state fluid-holly --delay 14
  device_cert.py tvos-capture --state fluid-aurora --material aurora --delay 14
  device_cert.py compare golden/mbr-sony-4k-ur3/fluid-holly/a.png golden/.../b.png
  device_cert.py perf --device 192.168.1.21:5555 --window 30 --budget-ms 33.3

Golden frames are stored downscaled (default 960x540) to stay small; comparison
always resizes both inputs to a common working size (default 320x180) and clips
to the common aspect ratio.
"""

from __future__ import annotations

import argparse
import glob
import json
import os
import re
import shutil
import statistics
import subprocess
import sys
import tempfile
import time
from pathlib import Path

HERE = Path(__file__).resolve().parent
GOLDEN_DIR = HERE / "golden"

ANDROID_PKG = "co.ecohash.spinviz"
ANDROID_ACTIVITY = "com.sendspin.tv.MainActivity"
TVOS_UDID_DEFAULT = "4303592E-B3E7-418B-B820-5499C30C019B"
TVOS_BUNDLE = "co.ecohash.spinviz.SpinVizTV"
TVOS_HOST = "build-mac"

# --- comparison profiles -----------------------------------------------------
# Tolerant only: cross-driver FP output differs; exact hashes are reserved for
# controlled same-host regressions (gpu-rig gate), never across devices.
PROFILES = {
    # Same device, same screen/state, same timing — exact screen parity in the
    # practical sense (a frame that is not animating, or two captures at the same
    # deterministic settle). A byte-identical image scores 0.0/1.0.
    "regression": {
        "mae_max": 0.06,
        "hist_max": 0.12,
        "ssim_min": 0.70,
        "block_max": 0.30,
    },
    # Fluid / live scenes: chaotic state means two captures of the SAME material at
    # different times differ substantially (measured 2026-12-28 on build-mac tvOS sim:
    # aurora repeat mae 0.16 ssim 0.56; holly repeat mae 0.12 ssim 0.76). A
    # different material scored mae 0.69 / ssim 0.13, so this still separates them.
    "fluid": {
        "mae_max": 0.25,
        "hist_max": 0.45,
        "ssim_min": 0.35,
        "block_max": 0.85,
    },
    # Different device / driver / capture timing, same scene family.
    "cross-device": {
        "mae_max": 0.30,
        "hist_max": 0.50,
        "ssim_min": 0.25,
        "block_max": 0.90,
    },
    # Loose: "is this the same broad scene family / not a different scene".
    "family": {
        "mae_max": 0.35,
        "hist_max": 0.60,
        "ssim_min": 0.20,
        "block_max": 1.01,
    },
}

# Black/constant-output guard (Pack 1 decision tree Stage 4).
BLACK_MEAN_LUM = 0.015
BLACK_P99_LUM = 0.05

SCREEN_STATES = {
    # name -> (vibeId, shuffleMode, shuffleDuration, material, extra args)
    "fluid-aurora": ("ambient", "off", "45", "aurora", []),
    "fluid-holly": ("ambient", "off", "45", "holly", []),
}


def run(cmd, timeout=30, capture=True, check=False):
    """Run a command; return (rc, stdout+stderr text)."""
    try:
        p = subprocess.run(
            cmd,
            stdout=subprocess.PIPE if capture else None,
            stderr=subprocess.STDOUT if capture else None,
            timeout=timeout,
            text=True,
        )
        out = (p.stdout or "") if capture else ""
        if check and p.returncode != 0:
            raise RuntimeError(f"command failed ({p.returncode}): {' '.join(cmd)}\n{out}")
        return p.returncode, out
    except subprocess.TimeoutExpired as e:
        out = ""
        if e.stdout:
            out = e.stdout.decode(errors="replace") if isinstance(e.stdout, bytes) else e.stdout
        return 124, out + f"\n[timeout after {timeout}s: {' '.join(cmd)}]"
    except FileNotFoundError as e:
        return 127, str(e)


def adb_serial(device: str) -> str:
    return device


def adb(device, args, timeout=30):
    return run(["adb", "-s", device] + args, timeout=timeout)


def adb_connect(device, timeout=15):
    rc, out = run(["adb", "connect", device], timeout=timeout)
    return rc, out.strip()


def device_state(device):
    rc, out = run(["adb", "devices"], timeout=10)
    for line in out.splitlines():
        parts = line.split()
        if len(parts) >= 2 and parts[0] == device:
            return parts[1]
    return "absent"


# --- probe -------------------------------------------------------------------


def cmd_probe(args):
    print("== adb devices -l ==")
    rc, out = run(["adb", "devices", "-l"], timeout=10)
    print(out.rstrip() or f"(rc={rc})")
    if args.connect:
        for dev in args.connect:
            rc, out = adb_connect(dev)
            print(f"adb connect {dev}: {out}")
    print("\n== reachability summary ==")
    rc, out = run(["adb", "devices"], timeout=10)
    online = {}
    for line in out.splitlines()[1:]:
        parts = line.split()
        if len(parts) >= 2:
            online[parts[0]] = parts[1]
    for dev in args.devices:
        st = online.get(dev, "absent")
        print(f"  android {dev}: {st}")
        if st == "device":
            rc, info = adb(dev, ["shell", "getprop ro.product.model; getprop ro.build.version.release; getprop ro.hardware"], timeout=10)
            print("    " + " | ".join(x.strip() for x in info.strip().splitlines() if x.strip()))
            rc, pkg = adb(dev, ["shell", "dumpsys", "package", ANDROID_PKG], timeout=10)
            for ln in pkg.splitlines():
                if any(k in ln for k in ("versionCode=", "versionName=", "lastUpdateTime=")):
                    print("    " + ln.strip())
            rc, fg = adb(dev, ["shell", "dumpsys activity activities"], timeout=10)
            m = re.search(r"mResumedActivity: ActivityRecord\{\S+ u0 ([^ /]+/[^ }]+)", fg)
            print(f"    foreground: {m.group(1) if m else 'unknown'}")
    print("\n== build-mac tvOS simulator ==")
    if args.no_build-mac:
        print("  (skipped --no-build-mac)")
    else:
        rc, out = run(["ssh", TVOS_HOST, "xcrun simctl list devices booted"], timeout=20)
        for ln in out.splitlines():
            if "Booted" in ln:
                print("  " + ln.strip())
        rc, out = run(
            ["ssh", TVOS_HOST, f"xcrun simctl listapps {TVOS_UDID_DEFAULT} 2>/dev/null | grep -c 'CFBundleIdentifier = \"{TVOS_BUNDLE}\";'"],
            timeout=20,
        )
        print(f"  app installed on {TVOS_UDID_DEFAULT[:8]}…: {out.strip() or '?'} (1=yes)")
    return 0


# --- image metrics -----------------------------------------------------------


def _require_pil():
    try:
        import numpy as np
        from PIL import Image
        return np, Image
    except Exception as e:  # pragma: no cover
        sys.exit(f"PIL/numpy required: {e}")


def load_rgb(path, size=(320, 180)):
    np, Image = _require_pil()
    im = Image.open(path)
    if im.mode == "RGBA":
        # flatten alpha over black (screencaps are opaque; be safe)
        bg = Image.new("RGB", im.size, (0, 0, 0))
        bg.paste(im, mask=im.split()[3])
        im = bg
    else:
        im = im.convert("RGB")
    if size:
        im = _center_crop(im, size[0] / size[1]).resize(size, Image.LANCZOS)
    return np.asarray(im).astype(np.float32) / 255.0


def _center_crop(im, aspect):
    w, h = im.size
    cur = w / h
    if abs(cur - aspect) < 1e-3:
        return im
    if cur > aspect:
        nw = int(round(h * aspect))
        x = (w - nw) // 2
        return im.crop((x, 0, x + nw, h))
    nh = int(round(w / aspect))
    y = (h - nh) // 2
    return im.crop((0, y, w, y + nh))


def luma(rgb):
    return 0.2126 * rgb[..., 0] + 0.7152 * rgb[..., 1] + 0.0722 * rgb[..., 2]


def _box_mean(x, win):
    import numpy as np
    c = np.cumsum(np.cumsum(np.pad(x, ((1, 0), (1, 0))), axis=0), axis=1)
    s = c[win:, win:] - c[:-win, win:] - c[win:, :-win] + c[:-win, :-win]
    return s / (win * win)


def ssim_luma(la, lb, win=8):
    if la.shape[0] <= win or la.shape[1] <= win:
        return float("nan")
    mu1, mu2 = _box_mean(la, win), _box_mean(lb, win)
    s11 = _box_mean(la * la, win) - mu1 * mu1
    s22 = _box_mean(lb * lb, win) - mu2 * mu2
    s12 = _box_mean(la * lb, win) - mu1 * mu2
    c1, c2 = 0.01 ** 2, 0.03 ** 2
    m = ((2 * mu1 * mu2 + c1) * (2 * s12 + c2)) / ((mu1 * mu1 + mu2 * mu2 + c1) * (s11 + s22 + c2))
    return float(m.mean())


def image_stats(path, size=(320, 180), grid=8):
    np, _ = _require_pil()
    rgb = load_rgb(path, size)
    lum = luma(rgb)
    return {
        "mean_lum": round(float(lum.mean()), 4),
        "p50_lum": round(float(np.median(lum)), 4),
        "p95_lum": round(float(np.percentile(lum, 95)), 4),
        "p99_lum": round(float(np.percentile(lum, 99)), 4),
        "nonblack_frac": round(float((lum > 0.02).mean()), 4),
    }


def compare_images(a_path, b_path, size=(320, 180), grid=8):
    np, _ = _require_pil()
    a = load_rgb(a_path, size)
    b = load_rgb(b_path, size)
    diff = np.abs(a - b)
    la, lb = luma(a), luma(b)

    mae = float(diff.mean())
    # luminance histogram L1 distance (32 bins, 0..1)
    ha, _ = np.histogram(la, bins=32, range=(0, 1))
    hb, _ = np.histogram(lb, bins=32, range=(0, 1))
    ha = ha / max(1, ha.sum())
    hb = hb / max(1, hb.sum())
    hist = 0.5 * float(np.abs(ha - hb).sum())

    # block-wise MAE on a grid (localizes a black wedge / region mismatch)
    H, W = la.shape
    bh, bw = H // grid, W // grid
    bd = diff[: bh * grid, : bw * grid].reshape(grid, bh, grid, bw, 3).mean(axis=(1, 3, 4))
    block_mean = float(bd.mean())
    block_max = float(bd.max())

    return {
        "mae": round(mae, 4),
        "hist": round(hist, 4),
        "ssim": round(ssim_luma(la, lb), 4),
        "block_mean": round(block_mean, 4),
        "block_max": round(block_max, 4),
        "mean_lum_a": round(float(la.mean()), 4),
        "mean_lum_b": round(float(lb.mean()), 4),
        "p99_lum_a": round(float(np.percentile(la, 99)), 4),
        "p99_lum_b": round(float(np.percentile(lb, 99)), 4),
        "is_black_a": bool(la.mean() < BLACK_MEAN_LUM or np.percentile(la, 99) < BLACK_P99_LUM),
        "is_black_b": bool(lb.mean() < BLACK_MEAN_LUM or np.percentile(lb, 99) < BLACK_P99_LUM),
    }


def judge(m, profile):
    prof = PROFILES[profile]
    checks = {
        "mae": (m["mae"] <= prof["mae_max"], f"{m['mae']} <= {prof['mae_max']}"),
        "hist": (m["hist"] <= prof["hist_max"], f"{m['hist']} <= {prof['hist_max']}"),
        "ssim": (m["ssim"] >= prof["ssim_min"], f"{m['ssim']} >= {prof['ssim_min']}"),
        "block_max": (m["block_max"] <= prof["block_max"], f"{m['block_max']} <= {prof['block_max']}"),
        "not_black_a": (not m["is_black_a"], f"mean_lum={m['mean_lum_a']} p99={m['p99_lum_a']}"),
        "not_black_b": (not m["is_black_b"], f"mean_lum={m['mean_lum_b']} p99={m['p99_lum_b']}"),
    }
    ok = all(v[0] for v in checks.values())
    return ok, checks


def cmd_compare(args):
    if not Path(args.a).exists() or not Path(args.b).exists():
        sys.exit(f"missing file: {args.a if not Path(args.a).exists() else args.b}")
    size = tuple(int(x) for x in args.size.split("x"))
    m = compare_images(args.a, args.b, size=size, grid=args.grid)
    ok, checks = judge(m, args.profile)
    if args.json:
        print(json.dumps({"a": args.a, "b": args.b, "profile": args.profile, "pass": ok, "metrics": m}, indent=2))
    else:
        print(f"A: {args.a}")
        print(f"B: {args.b}")
        print(f"profile: {args.profile}")
        print(
            "metrics: "
            + " ".join(f"{k}={m[k]}" for k in ("mae", "hist", "ssim", "block_mean", "block_max", "mean_lum_a", "mean_lum_b"))
        )
        for name, (good, detail) in checks.items():
            print(f"  {'PASS' if good else 'FAIL'}  {name}: {detail}")
        print(f"RESULT: {'PASS' if ok else 'FAIL'}")
    return 0 if ok else 1


# --- capture (Android) -------------------------------------------------------


def _downscale(src, dst, max_w=960, max_h=540):
    np, Image = _require_pil()
    im = Image.open(src).convert("RGB")
    im.thumbnail((max_w, max_h), Image.LANCZOS)
    dst.parent.mkdir(parents=True, exist_ok=True)
    im.save(dst, "PNG", optimize=True)
    return dst


def _write_meta(path, meta):
    Path(str(path) + ".json").write_text(json.dumps(meta, indent=2) + "\n")


def cmd_capture(args):
    dev = args.device
    st = device_state(dev)
    if st != "device":
        rc, out = adb_connect(dev)
        st = device_state(dev)
        if st != "device":
            sys.exit(f"device {dev} not reachable (state={st}; connect said: {out})")

    out_dir = Path(args.out or (HERE / "captures" / f"{time.strftime('%Y%m%d-%H%M%S')}-{args.state}"))
    out_dir.mkdir(parents=True, exist_ok=True)

    # identify device + installed build (read-only)
    rc, model = adb(dev, ["shell", "getprop ro.product.model"], timeout=10)
    rc, build = adb(dev, ["shell", "getprop ro.build.version.release"], timeout=10)
    rc, pkg = adb(dev, ["shell", "dumpsys", "package", ANDROID_PKG], timeout=10)
    vc = re.search(r"versionCode=(\d+)", pkg)
    vn = re.search(r"versionName=([^\s]+)", pkg)
    meta = {
        "device": dev,
        "model": model.strip(),
        "android": build.strip(),
        "package": ANDROID_PKG,
        "versionCode": int(vc.group(1)) if vc else None,
        "versionName": vn.group(1) if vn else None,
        "state": args.state,
        "delay_s": args.delay,
        "captured_at": time.strftime("%Y-%m-%dT%H:%M:%S%z"),
    }

    if not args.no_launch:
        # clear logcat so the launch log is scoped to this capture
        adb(dev, ["logcat", "-c"], timeout=10)
        rc, out = adb(
            dev,
            [
                "shell", "monkey", "-p", ANDROID_PKG,
                "-c", "android.intent.category.LEANBACK_LAUNCHER", "1",
            ],
            timeout=20,
        )
        meta["launch"] = out.strip().splitlines()[-1] if out.strip() else ""
        # wait for PlaybackService foreground (bounded)
        deadline = time.time() + args.settle
        fg = False
        while time.time() < deadline:
            rc, svc = adb(dev, ["shell", "dumpsys", "activity", "services", ANDROID_PKG], timeout=10)
            if "isForeground=true" in svc:
                fg = True
                break
            time.sleep(1.0)
        meta["playback_service_foreground"] = fg

    if args.delay > 0:
        time.sleep(args.delay)

    raw = out_dir / "raw.png"
    # binary exec (run() captures text and cannot carry PNG bytes)
    try:
        p = subprocess.run(
            ["adb", "-s", dev, "exec-out", "screencap", "-p"],
            stdout=subprocess.PIPE,
            stderr=subprocess.PIPE,
            timeout=30,
        )
        if p.returncode != 0 or not p.stdout.startswith(b"\x89PNG"):
            raise RuntimeError(f"screencap failed rc={p.returncode} bytes={len(p.stdout)}")
        raw.write_bytes(p.stdout)
    except Exception as e:
        # fallback: shell screencap to /data/local/tmp then pull (no app data touched)
        tmp = "/data/local/tmp/spinviz-cert.png"
        adb(dev, ["shell", "screencap", "-p", tmp], timeout=20)
        rc, pull_out = adb(dev, ["pull", tmp, str(raw)], timeout=20)
        adb(dev, ["shell", "rm", "-f", tmp], timeout=10)
        if not raw.exists() or raw.stat().st_size == 0:
            sys.exit(f"screencap failed: {e}; pull: {pull_out}")

    # relevant logcat lines
    rc, log = adb(dev, ["logcat", "-d", "-v", "time"], timeout=20)
    keep = []
    for line in log.splitlines():
        low = line.lower()
        if any(k in low for k in ("shaderrenderer", "shaderpost", "schaden", "compiled", "post pipeline", "played preset", "vibe browser", "display mode", "spinlog", "playbackservice isforeground", "fluid")):
            if "airplay" not in low:
                keep.append(line)
    (out_dir / "logcat-relevant.txt").write_text("\n".join(keep[-400:]) + "\n")

    dst = out_dir / f"{args.state}.png"
    _downscale(raw, dst, max_w=args.max_w, max_h=args.max_h)
    meta["raw_png"] = str(raw)
    meta["golden_png"] = str(dst)
    meta["golden_bytes"] = dst.stat().st_size
    meta["raw_bytes"] = raw.stat().st_size
    _write_meta(dst, meta)
    if args.golden_dest:
        gdir = Path(args.golden_dest)
        gdir.mkdir(parents=True, exist_ok=True)
        shutil.copy2(dst, gdir / f"{args.state}.png")
        shutil.copy2(out_dir / "logcat-relevant.txt", gdir / f"{args.state}.logcat.txt")
        _write_meta(gdir / f"{args.state}.png", meta)

    print(json.dumps(meta, indent=2))
    return 0


# --- capture (tvOS sampler via ssh build-mac) ------------------------------------


def _tvos_sh(cmd, timeout=60):
    return run(["ssh", TVOS_HOST, cmd], timeout=timeout)


def cmd_tvos_capture(args):
    udid = args.udid
    out_dir = Path(args.out or (HERE / "captures" / f"{time.strftime('%Y%m%d-%H%M%S')}-tvos-{args.state}"))
    out_dir.mkdir(parents=True, exist_ok=True)

    # identify app on the simulator (read-only)
    rc, appinfo = _tvos_sh(
        f"xcrun simctl listapps {udid} 2>/dev/null | grep -A20 '{TVOS_BUNDLE}' | grep -E 'Bundle =|CFBundleVersion|CFBundleShortVersionString' | head -5",
        timeout=30,
    )
    # launch args from hooks (docs/marketing-screenshots/tvos/CAPTURES.md)
    launch_args = [
        f"-spinviz.vibeId {args.vibe}",
        f"-spinviz.cinematicAmbient {'YES' if args.cinematic else 'NO'}",
        f"-spinviz.vibeShuffleMode {args.shuffle}",
        f"-spinviz.vibeShuffleDuration {args.shuffle_duration}",
        "-spinviz.autoDemo YES",
        "-spinviz.showNowPlayingOverlay NO",
        "-spinviz.serverAddress ''",
        "-spinviz.navHintDismissed YES",
    ]
    if args.material:
        launch_args.append(f"-spinviz.fluidMaterial {args.material}")
    if args.extra:
        launch_args.append(args.extra)
    launch_cmd = (
        f"xcrun simctl terminate {udid} {TVOS_BUNDLE} 2>/dev/null; sleep 1; "
        f"xcrun simctl launch {udid} {TVOS_BUNDLE} {' '.join(launch_args)}"
    )
    rc, out = _tvos_sh(launch_cmd, timeout=40)
    pid_line = out.strip().splitlines()[-1] if out.strip() else ""
    meta = {
        "platform": "tvos-simulator",
        "host": TVOS_HOST,
        "udid": udid,
        "bundle": TVOS_BUNDLE,
        "installed": appinfo.strip(),
        "state": args.state,
        "launch": launch_cmd,
        "pid_line": pid_line,
        "delay_s": args.delay,
        "captured_at": time.strftime("%Y-%m-%dT%H:%M:%S%z"),
        "note": "simulator renders on the Mac GPU; visual performance != Apple TV hardware",
    }

    # The pid returned by simctl launch is the NEW process; scope the scene
    # wait to it so a line from the previous (terminating) process cannot match.
    mpid = re.search(r":\s*(\d+)\s*$", pid_line.strip())
    new_pid = mpid.group(1) if mpid else None
    want_list = [w.strip() for w in (args.wait_scene or "").split(",") if w.strip()]
    matched_scene = None
    deadline = time.time() + args.delay
    while True:
        time.sleep(min(2.0, max(0.2, deadline - time.time())))
        if time.time() >= deadline:
            break
        if want_list and new_pid:
            # filter the PID in the line itself: the `processID` predicate was
            # observed to still return the previous process's lines after relaunch.
            rc, log = _tvos_sh(
                f"xcrun simctl spawn {udid} log show --last 4s --style compact 2>/dev/null | grep -E 'SpinVizTV\\[{new_pid}:.*ShaderGLView\\] compiled' | tail -1",
                timeout=20,
            )
            for w in want_list:
                if f"compiled {w}" in log:
                    matched_scene = w
                    break
            if matched_scene:
                time.sleep(args.post_scene_delay)
                break

    remote_png = f"/tmp/spinviz-cert-{args.state}-{int(time.time())}.png"
    rc, out = _tvos_sh(f"xcrun simctl io {udid} screenshot {remote_png}", timeout=40)
    raw = out_dir / "raw.png"
    rc, scp_out = run(["scp", "-q", f"{TVOS_HOST}:{remote_png}", str(raw)], timeout=60)
    _tvos_sh(f"rm -f {remote_png}", timeout=15)

    # console log capture (visuals + shader compile + demo)
    rc, log = _tvos_sh(
        f"xcrun simctl spawn {udid} log show --last {max(20, int(args.delay + 10))}s --predicate 'process == \"SpinVizTV\"' --style compact 2>/dev/null",
        timeout=40,
    )
    keep = []
    for line in log.splitlines():
        if "main stall" in line:
            continue
        if any(k in line for k in ("[visuals]", "[demo]", "[ShaderGLView]", "[FluidGLView]", "[ShaderPost]", "compiled ", "fluid fps=", "fluid degrade", "render fps=")):
            keep.append(line)
    (out_dir / "console-visuals.txt").write_text("\n".join(keep[-600:]) + "\n")

    if not raw.exists() or raw.stat().st_size == 0:
        sys.exit(f"tvOS screenshot failed: {out}; scp: {scp_out}")
    dst = out_dir / f"{args.state}.png"
    _downscale(raw, dst, max_w=args.max_w, max_h=args.max_h)
    meta["raw_png"] = str(raw)
    meta["golden_png"] = str(dst)
    meta["golden_bytes"] = dst.stat().st_size
    meta["raw_bytes"] = raw.stat().st_size
    if want_list:
        meta["wait_scene"] = want_list
        meta["scene_matched"] = matched_scene
    _write_meta(dst, meta)
    if args.golden_dest:
        if want_list and not matched_scene:
            print(f"WARNING: wait-scene {want_list} never matched before delay; golden NOT written to {args.golden_dest}", file=sys.stderr)
            print(json.dumps(meta, indent=2))
            return 2
        gdir = Path(args.golden_dest)
        gdir.mkdir(parents=True, exist_ok=True)
        shutil.copy2(dst, gdir / f"{args.state}.png")
        shutil.copy2(out_dir / "console-visuals.txt", gdir / f"{args.state}.console.txt")
        _write_meta(gdir / f"{args.state}.png", meta)
    print(json.dumps(meta, indent=2))
    return 0


# --- perf (Android) ----------------------------------------------------------


def _percentile_from_sorted(vals, p):
    if not vals:
        return float("nan")
    k = (len(vals) - 1) * p
    f = int(k)
    c = min(f + 1, len(vals) - 1)
    return vals[f] + (vals[c] - vals[f]) * (k - f)


def summarize_dts(dts_ms, budget_ms):
    dts = sorted(dts_ms)
    n = len(dts)
    if n == 0:
        return None
    p50 = _percentile_from_sorted(dts, 0.50)
    p95 = _percentile_from_sorted(dts, 0.95)
    p99 = _percentile_from_sorted(dts, 0.99)
    missed = sum(1 for d in dts if d > budget_ms)
    run = cur = 0
    for d in dts:
        if d > budget_ms:
            cur += 1
            run = max(run, cur)
        else:
            cur = 0
    return {
        "frames": n,
        "p50_ms": round(p50, 2),
        "p95_ms": round(p95, 2),
        "p99_ms": round(p99, 2),
        "max_ms": round(dts[-1], 2),
        "min_ms": round(dts[0], 2),
        "budget_ms": budget_ms,
        "missed": missed,
        "missed_pct": round(100.0 * missed / n, 2),
        "longest_miss_run": run,
        "avg_ms": round(sum(dts) / n, 2),
    }


def parse_gfxinfo(text):
    d = {}
    m = re.search(r"Total frames rendered:\s*(\d+)", text)
    if m:
        d["total_frames"] = int(m.group(1))
    for label, key in (
        (r"50th percentile:\s*([0-9.]+)ms", "p50_ms"),
        (r"90th percentile:\s*([0-9.]+)ms", "p90_ms"),
        (r"95th percentile:\s*([0-9.]+)ms", "p95_ms"),
        (r"99th percentile:\s*([0-9.]+)ms", "p99_ms"),
        (r"Number Missed Vsync:\s*(\d+)", "missed_vsync"),
        (r"Number Slow UI thread:\s*(\d+)", "slow_ui"),
        (r"Number Slow bitmap uploads:\s*(\d+)", "slow_bitmap"),
        (r"Number Slow issue draw commands:\s*(\d+)", "slow_draw"),
        (r"Number Frame deadline missed:\s*(\d+)", "deadline_missed"),
    ):
        m = re.search(label, text)
        if m:
            d[key] = float(m.group(1)) if "ms" in label else int(m.group(1))
    return d


def parse_framestats(text):
    """Parse `dumpsys gfxinfo pkg framestats` ---PROFILEDATA--- rows."""
    dt = []
    in_data = False
    header = None
    for line in text.splitlines():
        line = line.strip()
        if line.startswith("---PROFILEDATA---"):
            in_data = not in_data
            continue
        if not line:
            continue
        if in_data:
            parts = [p.strip() for p in line.split(",")]
            if header is None:
                header = parts
                continue
            try:
                row = dict(zip(header, parts))
                fs = int(row.get("FrameCompleted", ""))
                iv = int(row.get("IntendedVsync", ""))
                # frame time = FrameCompleted - IntendedVsync (ns); FLAGS bit 0x10 = first frame
                flags = int(row.get("Flags", "0") or "0")
                if fs > 0 and iv > 0 and (fs - iv) < 10_000_000_000:
                    dt.append((fs - iv) / 1e6)
            except Exception:
                continue
    return dt


def parse_sf_latency_raw(text):
    """Parse `dumpsys SurfaceFlinger --latency <layer>` -> (sorted actual-present ns, refresh_ns)."""
    lines = [l.strip() for l in text.splitlines() if l.strip()]
    if len(lines) < 3:
        return [], None
    try:
        refresh_ns = int(lines[0])
    except ValueError:
        return [], None
    presents = []
    INT64_MAX = 9223372036854775807
    for line in lines[1:]:
        parts = line.split()
        if len(parts) < 3:
            continue
        try:
            vals = [int(x) for x in parts[:3]]
        except ValueError:
            continue
        # columns: desiredPresentTime, actualPresentTime, frameReadyTime (ns)
        actual = vals[1]
        if actual <= 0 or actual >= INT64_MAX:
            continue
        presents.append(actual)
    presents = sorted(set(presents))
    return presents, refresh_ns


def parse_sf_latency(text):
    """Parse `dumpsys SurfaceFlinger --latency <layer>` -> (present intervals ms, refresh ms)."""
    presents, refresh_ns = parse_sf_latency_raw(text)
    if len(presents) < 2:
        return [], (refresh_ns / 1e6 if refresh_ns else None)
    dts = [(b - a) / 1e6 for a, b in zip(presents, presents[1:]) if b > a and (b - a) < 10_000_000_000]
    return dts, refresh_ns / 1e6


def find_sf_layer(device, pkg):
    rc, out = adb(device, ["shell", "dumpsys", "SurfaceFlinger", "--list"], timeout=15)
    cands = []
    for line in out.splitlines():
        s = line.strip()
        if pkg in s and s.endswith("#0") and "ActivityRecordInputSink" not in s:
            cands.append(s)
    # prefer a SurfaceView layer, then the activity layer
    cands.sort(key=lambda s: (0 if "SurfaceView" in s else 1, len(s)))
    return cands


PERF_LINE_RE = re.compile(
    r"perf fps=([0-9.]+) frames=(\d+) p50_ms=([0-9.]+) p95_ms=([0-9.]+) p99_ms=([0-9.]+) "
    r"max_ms=([0-9.]+) missed=(\d+)/(\d+) budget_ms=([0-9.]+) engine=(\S+) scene=(\S+) "
    r"drawable=(\S+) post=(\d)"
)


def parse_perf_lines(text):
    """Parse in-app `perf ...` lines (Android FrameStats.kt / tvOS FrameStats.swift)."""
    rows = []
    for ln in text.splitlines():
        m = PERF_LINE_RE.search(ln)
        if not m:
            continue
        rows.append({
            "fps": float(m.group(1)),
            "frames": int(m.group(2)),
            "p50_ms": float(m.group(3)),
            "p95_ms": float(m.group(4)),
            "p99_ms": float(m.group(5)),
            "max_ms": float(m.group(6)),
            "missed": int(m.group(7)),
            "missed_of": int(m.group(8)),
            "budget_ms": float(m.group(9)),
            "engine": m.group(10),
            "scene": m.group(11),
            "drawable": m.group(12),
            "post": int(m.group(13)),
        })
    return rows


def summarize_perf_lines(rows, window_s):
    """Roll up 5 s in-app windows: latest + worst p95/p99 + missed total."""
    if not rows:
        return None
    n = max(1, int(round(window_s / 5.0)))
    win = rows[-n:]
    worst_p95 = max(win, key=lambda r: r["p95_ms"])
    worst_p99 = max(win, key=lambda r: r["p99_ms"])
    return {
        "windows": win,
        "window_count": len(rows),
        "worst_p95_ms": worst_p95["p95_ms"],
        "worst_p95_window": worst_p95,
        "worst_p99_ms": worst_p99["p99_ms"],
        "missed_total": sum(r["missed"] for r in win),
        "frames_total": sum(r["frames"] for r in win),
        "note": (
            "in-app 5 s histogram line: frame-interval wall time between onDrawFrame entries "
            "(includes vsync wait + submit); percentiles are histogram bucket upper edges (0.5 ms buckets)."
        ),
    }


def cmd_perf(args):
    dev = args.device
    st = device_state(dev)
    if st != "device":
        adb_connect(dev)
        st = device_state(dev)
        if st != "device":
            sys.exit(f"device {dev} not reachable (state={st})")
    budget = args.budget_ms
    result = {"device": dev, "package": ANDROID_PKG, "method": None, "budget_ms": budget}

    # 1) try gfxinfo (HWUI only; GLSurfaceView usually reports 0 frames)
    rc, gi = adb(dev, ["shell", "dumpsys", "gfxinfo", ANDROID_PKG], timeout=20)
    parsed = parse_gfxinfo(gi)
    result["gfxinfo_raw_head"] = "\n".join(gi.splitlines()[:40])
    result["gfxinfo"] = parsed
    hwui_frames = parsed.get("total_frames", 0)
    dwm = False
    if hwui_frames and hwui_frames > 0 and "p50_ms" in parsed:
        # HWUI tracked the app; still only valid if it wasn't a GLSurfaceView bypass
        result["method"] = "dumpsys gfxinfo (HWUI percentiles)"
        result["hwui_reportable"] = True
    else:
        result["hwui_reportable"] = False
        result["hwui_note"] = (
            f"gfxinfo reports total_frames={hwui_frames} (ViewRootImpl/attached views may be 0) — "
            "GLSurfaceView/GLES draws bypass HWUI, so gfxinfo percentiles are NOT evidence here."
        )

    # 2) framestats
    rc, fs = adb(dev, ["shell", "dumpsys", "gfxinfo", ANDROID_PKG, "framestats"], timeout=20)
    fs_dts = parse_framestats(fs)
    result["framestats_frames"] = len(fs_dts)
    if fs_dts:
        result["framestats"] = summarize_dts(fs_dts, budget)
        if not result["method"]:
            result["method"] = "dumpsys gfxinfo framestats (HWUI frame completed - intended vsync)"
    else:
        result["framestats_note"] = "no framestats rows (HWUI not rendering this surface)"

    # 3) SurfaceFlinger --latency fallback: sample presents over --window seconds
    layers = find_sf_layer(dev, ANDROID_PKG)
    result["sf_layers"] = layers[:8]
    # Each query returns the last ~127 actual-present timestamps for a layer;
    # poll repeatedly and merge by unique timestamp so overlapping polls are not
    # double counted.
    presents_by_layer = {}
    used_layer = None
    refresh_ms = None
    t0 = time.time()
    deadline = t0 + args.window
    while time.time() < deadline:
        for layer in layers[:3]:
            rc, lat = adb(dev, ["shell", "dumpsys", "SurfaceFlinger", "--latency", layer], timeout=15)
            rows, refresh = parse_sf_latency_raw(lat)
            if rows:
                used_layer = layer
                presents_by_layer.setdefault(layer, set()).update(rows)
                if refresh:
                    refresh_ms = refresh / 1e6
        time.sleep(max(0.5, args.poll))
    if used_layer and len(presents_by_layer.get(used_layer, ())) >= 2:
        presents = sorted(presents_by_layer[used_layer])
        dts = [(b - a) / 1e6 for a, b in zip(presents, presents[1:]) if b > a and (b - a) < 10_000_000_000]
        result["sf_latency"] = summarize_dts(dts, budget)
        result["sf_latency"]["note"] = (
            "present intervals from merged unique SurfaceFlinger --latency timestamps for the app layer "
            "(compositor cadence, i.e. present-to-present; not GPU submit time). Includes any dropped presents."
        )
        result["sf_layer_used"] = used_layer
        result["sf_refresh_period_ms"] = round(refresh_ms, 3) if refresh_ms else None
        if not result["method"]:
            result["method"] = "dumpsys SurfaceFlinger --latency (present interval, compositor cadence)"

    # 4) in-app 5 s histogram line (works on release builds; GLSurfaceView-aware)
    rc, lc = adb(dev, ["logcat", "-d", "-s", "SpinVizPerf:I"], timeout=20)
    perf_rows = parse_perf_lines(lc)
    result["app_perf"] = summarize_perf_lines(perf_rows, args.window)
    if perf_rows:
        result["app_perf"]["command"] = f"adb -s {dev} logcat -d -s SpinVizPerf:I"
        if not result["method"]:
            result["method"] = "in-app perf line (adb logcat -s SpinVizPerf; 5 s windows)"

    if not result["method"]:
        result["method"] = "none available"
        result["gap"] = (
            "No frame-time source on this device: gfxinfo/framestats have no HWUI frames "
            "(GLSurfaceView bypasses HWUI), SurfaceFlinger --latency returned no present rows "
            "for the app layer, and logcat had no SpinVizPerf `perf ...` lines (app not running "
            "or build predates the line). See docs/BLACK-SCREEN-TRIAGE-2026-12-28.md §5."
        )

    out = json.dumps(result, indent=2)
    if args.out:
        Path(args.out).parent.mkdir(parents=True, exist_ok=True)
        Path(args.out).write_text(out + "\n")
    print(out)
    return 0


# --- tvOS log perf (averages only) -------------------------------------------


def cmd_tvos_logs(args):
    udid = args.udid
    seconds = args.window + 5
    rc, log = _tvos_sh(
        f"xcrun simctl spawn {udid} log show --last {int(seconds)}s --predicate 'process == \"SpinVizTV\"' --style compact 2>/dev/null",
        timeout=60,
    )
    lines = log.splitlines()
    fps_vals = []
    render_fps = []
    hitches = []
    degrade = []
    compiled = []
    perf_rows = parse_perf_lines(log)
    for line in lines:
        if "main stall" in line:
            continue
        m = re.search(r"fluid fps=([0-9.]+)", line)
        if m:
            fps_vals.append(float(m.group(1)))
        m = re.search(r"render fps=([0-9.]+)", line)
        if m:
            render_fps.append(float(m.group(1)))
        m = re.search(r"fluid hitch dt=(\d+)ms", line)
        if m:
            hitches.append(int(m.group(1)))
        m = re.search(r"fluid degrade level=(\d+)", line)
        if m:
            degrade.append(int(m.group(1)))
        m = re.search(r"\[ShaderGLView\] compiled (\S+)", line)
        if m:
            compiled.append(m.group(1))
    out = {
        "platform": "tvos-simulator",
        "udid": udid,
        "window_s": args.window,
        "fluid_fps_samples": fps_vals,
        "fluid_fps_min": min(fps_vals) if fps_vals else None,
        "fluid_fps_max": max(fps_vals) if fps_vals else None,
        "fluid_fps_mean": round(statistics.mean(fps_vals), 2) if fps_vals else None,
        "fluid_degrade_levels": degrade,
        "fluid_hitch_dt_ms": hitches,
        "fluid_hitch_count": len(hitches),
        "projectm_render_fps_samples": render_fps,
        "glsl_compiled": compiled,
        "app_perf": summarize_perf_lines(perf_rows, args.window),
        "gap": (
            "`perf` lines (5 s histogram, all three engines) are parsed into app_perf when present; "
            "older builds only log 5 s averages. Simulator performance != Apple TV hardware."
        ),
    }
    out_text = json.dumps(out, indent=2)
    if args.out:
        Path(args.out).parent.mkdir(parents=True, exist_ok=True)
        Path(args.out).write_text(out_text + "\n")
    print(out_text)
    return 0


# --- CLI ---------------------------------------------------------------------


def main(argv=None):
    ap = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    sub = ap.add_subparsers(dest="cmd", required=True)

    p = sub.add_parser("probe", help="read-only reachability probe")
    p.add_argument("--connect", nargs="*", default=[], help="Android adb hosts to connect (e.g. 192.168.1.21:5555)")
    p.add_argument("--devices", nargs="*", default=[], help="Android hosts to summarize")
    p.add_argument("--no-build-mac", action="store_true")
    p.set_defaults(func=cmd_probe)

    c = sub.add_parser("capture", help="Android TV: capture a representative frame + logcat")
    c.add_argument("--device", required=True)
    c.add_argument("--state", required=True, help="state/scene label, e.g. idle, fluid-holly, vibe-browser")
    c.add_argument("--out", default=None)
    c.add_argument("--delay", type=float, default=8.0, help="seconds after launch/foreground before screencap")
    c.add_argument("--settle", type=float, default=30.0, help="max seconds to wait for PlaybackService foreground")
    c.add_argument("--no-launch", action="store_true", help="do not launch; capture whatever is foreground")
    c.add_argument("--golden-dest", default=None, help="also copy into golden/<device>/<state>/")
    c.add_argument("--max-w", type=int, default=960)
    c.add_argument("--max-h", type=int, default=540)
    c.set_defaults(func=cmd_capture)

    tc = sub.add_parser("tvos-capture", help="tvOS simulator: launch with hooks, screenshot")
    tc.add_argument("--state", required=True)
    tc.add_argument("--udid", default=TVOS_UDID_DEFAULT)
    tc.add_argument("--vibe", default="ambient")
    tc.add_argument("--cinematic", action="store_true", default=True)
    tc.add_argument("--shuffle", default="off")
    tc.add_argument("--shuffle-duration", default="45")
    tc.add_argument("--material", default=None, help="fluid material id: aurora|ink|smoke|marble|cafe|holly")
    tc.add_argument("--wait-scene", default=None, help="wait until log shows `compiled <scene>.glsl` (e.g. sea_of_champagne.glsl)")
    tc.add_argument("--post-scene-delay", type=float, default=3.0)
    tc.add_argument("--delay", type=float, default=14.0)
    tc.add_argument("--extra", default=None, help="extra launch args appended verbatim")
    tc.add_argument("--out", default=None)
    tc.add_argument("--golden-dest", default=None)
    tc.add_argument("--max-w", type=int, default=960)
    tc.add_argument("--max-h", type=int, default=540)
    tc.set_defaults(func=cmd_tvos_capture)

    cp = sub.add_parser("compare", help="tolerant perceptual image comparison")
    cp.add_argument("a")
    cp.add_argument("b")
    cp.add_argument("--profile", default="regression", choices=sorted(PROFILES.keys()))
    cp.add_argument("--size", default="320x180")
    cp.add_argument("--grid", type=int, default=8)
    cp.add_argument("--json", action="store_true")
    cp.set_defaults(func=cmd_compare)

    pf = sub.add_parser("perf", help="Android frame-time percentiles (gfxinfo + SurfaceFlinger)")
    pf.add_argument("--device", required=True)
    pf.add_argument("--window", type=float, default=15.0, help="SurfaceFlinger sampling window seconds")
    pf.add_argument("--poll", type=float, default=2.0)
    pf.add_argument("--budget-ms", type=float, default=33.3)
    pf.add_argument("--out", default=None)
    pf.set_defaults(func=cmd_perf)

    tl = sub.add_parser("tvos-logs", help="tvOS simulator: parse fps/hitch lines (averages only)")
    tl.add_argument("--udid", default=TVOS_UDID_DEFAULT)
    tl.add_argument("--window", type=float, default=30.0)
    tl.add_argument("--out", default=None)
    tl.set_defaults(func=cmd_tvos_logs)

    args = ap.parse_args(argv)
    return args.func(args)


if __name__ == "__main__":
    sys.exit(main())
