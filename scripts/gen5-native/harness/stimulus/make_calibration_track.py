#!/usr/bin/env python3
"""make_calibration_track.py — latency-calibration marker track (spec §4.1).

48 kHz stereo 16-bit WAV, 30 s, digital silence except a 2 ms band-limited
click (1 kHz burst, −6 dBFS) at t = 0, 2, 4, …, 28 s. Play through the real
Sendspin/MA path; the app's debug calibration mode (Android `--ez calibration
true`, tvOS `-spinviz.calibration YES`) flashes its 2-frame marker on each click
and logs `calib t_tap=… t_present=… frame=… audio_latency_ms=…`.

Usage:
  python3 scripts/gen5-native/harness/stimulus/make_calibration_track.py
  python3 scripts/gen5-native/harness/stimulus/make_calibration_track.py --out DIR
Default output: scripts/gen5-native/harness/stimulus/wav/calibration_clicks.wav
"""
import argparse
import math
import wave
from pathlib import Path

import numpy as np

SR = 48000
DURATION_S = 30.0
CLICK_PERIOD_S = 2.0
CLICK_S = 0.002
CLICK_HZ = 1000.0
AMPLITUDE = 10 ** (-6.0 / 20.0)  # −6 dBFS


def build() -> np.ndarray:
    n = int(SR * DURATION_S)
    track = np.zeros(n, dtype=np.float64)
    m = int(SR * CLICK_S)
    t = np.arange(m) / SR
    click = AMPLITUDE * np.sin(2 * math.pi * CLICK_HZ * t) * np.hanning(m)
    for sec in np.arange(0.0, DURATION_S - CLICK_S, CLICK_PERIOD_S):
        i = int(round(sec * SR))
        track[i:i + m] += click[: min(m, n - i)]
    return track


def main() -> None:
    ap = argparse.ArgumentParser()
    here = Path(__file__).resolve().parent
    ap.add_argument("--out", default=str(here / "wav"))
    args = ap.parse_args()
    out_dir = Path(args.out)
    out_dir.mkdir(parents=True, exist_ok=True)
    track = build()
    pcm = np.clip(np.round(track * 32767.0), -32768, 32767).astype("<i2")
    stereo = np.repeat(pcm[:, None], 2, axis=1).reshape(-1)
    path = out_dir / "calibration_clicks.wav"
    with wave.open(str(path), "wb") as w:
        w.setnchannels(2)
        w.setsampwidth(2)
        w.setframerate(SR)
        w.writeframes(stereo.tobytes())
    clicks = int(math.ceil((DURATION_S - CLICK_S) / CLICK_PERIOD_S))
    print(f"wrote {path} ({DURATION_S:.0f}s, {SR} Hz stereo 16-bit, {clicks} clicks at 0,2,… s)")


if __name__ == "__main__":
    main()
