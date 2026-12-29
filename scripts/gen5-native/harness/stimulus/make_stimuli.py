#!/usr/bin/env python3
"""make_stimuli.py — generate the controlled-stimulus WAV suite (wave-2 #4).

Deterministic, numpy + stdlib (wave) only. Every WAV is 60 s, 44.1 kHz,
stereo, 16-bit PCM — the same format as gpu-rig ~/rig-work/profile3.wav
(`ffprobe`: pcm_s16le, 44100, 2 ch, 60.0 s). 44.1 kHz divides evenly by both
30 and 60 fps (1470 / 735 samples per frame), so the gate's
`samples_per_frame = sample_rate / fps` is exact for the 30/60 fps render
matrix. glsl_gate reads channel 0 only (FFTAnalyzer) and averages L/R for
the RMS column; channels are written identical.

The material is deliberately not music: these WAVs test behavioural
response to the *supplied controls* (bands, energy, onsets, silence,
gain), NOT beat detection, phrase detection, or musical meaning. The gate
replicates Android FFTAnalyzer/BeatDetector; see GLSL-GATE.md.

Usage:
  python3 scripts/gen5-native/harness/stimulus/make_stimuli.py
  python3 scripts/gen5-native/harness/stimulus/make_stimuli.py --out DIR
Writes <out>/<name>.wav and <out>/MANIFEST.tsv (sha256, bytes, peak, rms,
description). Default out = ./wav next to this script.
"""
import argparse
import hashlib
import math
import wave
from pathlib import Path

import numpy as np

RATE = 44100
DUR = 60.0
N = int(RATE * DUR)
HERE = Path(__file__).resolve().parent


def db(x):
    return 10.0 ** (x / 20.0)


def t_axis():
    return np.arange(N, dtype=np.float64) / RATE


def env_ar(n, attack=0.005, release=0.04):
    """Raised-cosine attack/release envelope over n samples (click-free)."""
    e = np.ones(n)
    a = min(int(attack * RATE), n // 2)
    r = min(int(release * RATE), n // 2)
    if a > 0:
        e[:a] = 0.5 - 0.5 * np.cos(np.pi * np.arange(a) / a)
    if r > 0:
        e[n - r:] = 0.5 + 0.5 * np.cos(np.pi * np.arange(r) / r)
    return e


def place(dst, start_s, sig):
    i = int(round(start_s * RATE))
    j = min(i + len(sig), len(dst))
    if j > i:
        dst[i:j] += sig[: j - i]


def band_noise(rng, lo, hi, dur, amp, attack=0.005, release=0.04, decay=None):
    """Band-limited white noise burst [lo,hi] Hz via FFT mask, AR envelope.
    Noise (not a pure tone) so the Android band-mean over many bins sees the
    energy: a single tone puts all energy in one bin and the band mean
    divides by the bin count (measured: a -6 dBFS 0.5 s tone gives
    u_mid ~0.004, i.e. 1 LSB of the 8-bit probe)."""
    n = int(round(dur * RATE))
    x = rng.standard_normal(n)
    X = np.fft.rfft(x)
    freqs = np.fft.rfftfreq(n, 1.0 / RATE)
    X[(freqs < lo) | (freqs > hi)] = 0.0
    y = np.fft.irfft(X, n)
    y -= y.mean()
    pk = np.max(np.abs(y))
    if pk > 0:
        y = y / pk * amp
    e = env_ar(n, attack, release)
    if decay is not None:
        e = e * np.exp(-np.arange(n) / RATE / decay)
    return y * e


def event_times(period, t0=None, t1=58.0):
    if t0 is None:
        t0 = period
    ts = []
    t = t0
    while t < t1:
        ts.append(round(t, 6))
        t += period
    return ts


def silence_digital(rng):
    return np.zeros(N)


def silence_near(rng):
    # -70 dBFS RMS dither-level white noise (deterministic)
    rms = db(-70.0)
    return rng.standard_normal(N) * rms


def bass_only_events(rng):
    x = np.zeros(N)
    for t in event_times(3.0):
        place(x, t, band_noise(rng, 40.0, 120.0, 0.5, db(-6)))
    return x


def mid_only_events(rng):
    x = np.zeros(N)
    for t in event_times(3.0):
        place(x, t, band_noise(rng, 200.0, 800.0, 0.5, db(-6)))
    return x


def treble_only_events(rng):
    x = np.zeros(N)
    for t in event_times(3.0):
        place(x, t, band_noise(rng, 4000.0, 12000.0, 0.25, db(-6),
                               attack=0.002, release=0.01, decay=0.04))
    return x


def broadband_pulse(rng, amp, dur=0.08, decay=0.03):
    """Percussive broadband click: 40 Hz..12 kHz noise burst, exp decay."""
    return band_noise(rng, 40.0, 12000.0, dur, amp, attack=0.002, release=0.005, decay=decay)


def onsets_sparse(rng):
    x = np.zeros(N)
    for t in event_times(2.0):
        place(x, t, broadband_pulse(rng, db(-3)))
    return x


def onsets_dense(rng):
    x = np.zeros(N)
    for t in event_times(0.25):
        place(x, t, broadband_pulse(rng, db(-9), dur=0.06, decay=0.012))
    return x


def _gain_pattern(rng):
    """The identical pattern used by all gain_* WAVs: 1 s period, bass+mid pulse."""
    x = np.zeros(N)
    for k, t in enumerate(event_times(1.0, t0=1.0, t1=59.0)):
        if k % 2 == 0:
            place(x, t, band_noise(rng, 50.0, 150.0, 0.35, 1.0))
        else:
            place(x, t, band_noise(rng, 300.0, 1200.0, 0.35, 0.7))
    return x


def gain_pattern_seeded():
    # Same seed for all gains so the three files are sample-identical apart
    # from one scalar. Peak of raw pattern is normalised to 1.0.
    rng = np.random.default_rng(4101)
    raw = _gain_pattern(rng)
    return raw / np.max(np.abs(raw))


def gain(peak_db, rng=None):
    return gain_pattern_seeded() * db(peak_db)


def crescendo_decrescendo(rng):
    # 0-10 silence, 10-20 linear amplitude ramp 0 -> -3 dBFS, 20-30 ramp back
    # to 0, 30-60 digital silence. Material: 110/330/2200 Hz tones with slow AM.
    t = t_axis()
    s = rng.standard_normal(N)
    S = np.fft.rfft(s)
    fr = np.fft.rfftfreq(N, 1.0 / RATE)
    S[(fr < 40.0) | (fr > 8000.0)] = 0.0
    s = np.fft.irfft(S, N)
    s /= np.max(np.abs(s))
    env = np.zeros(N)
    i0, i1, i2 = int(10 * RATE), int(20 * RATE), int(30 * RATE)
    env[i0:i1] = np.linspace(0.0, 1.0, i1 - i0)
    env[i1:i2] = np.linspace(1.0, 0.0, i2 - i1)
    return db(-3) * s * env


def _structure_source(rng):
    """Steady broadband material for same_energy_diff_structure: 110 Hz +
    330 Hz + 2200 Hz + filtered noise, mild 0.5 Hz AM, unit RMS."""
    n = N
    t = np.arange(n) / RATE
    s = (np.sin(2 * np.pi * 110 * t)
         + 0.7 * np.sin(2 * np.pi * 330 * t + 0.4)
         + 0.4 * np.sin(2 * np.pi * 2200 * t + 1.1))
    noise = rng.standard_normal(n)
    # cheap low-pass via cumulative boxcar (keeps it broadband-ish)
    k = 32
    noise = np.convolve(noise, np.ones(k) / k, mode="same")
    noise /= np.max(np.abs(noise))
    s = s / np.sqrt(np.mean(s ** 2)) + 0.5 * noise / np.sqrt(np.mean(noise ** 2))
    s *= 0.8 + 0.2 * np.sin(2 * np.pi * 0.5 * t)
    return s / np.sqrt(np.mean(s ** 2))


def same_energy_steady(rng):
    s = _structure_source(rng)
    return s * db(-18.0)


def same_energy_gapped(rng):
    # 3 sections x 16 s separated by 4 s digital silence (0-16, 20-36, 40-56),
    # 56-60 silence tail; section gain sqrt(60/48) so the 60 s *mean energy*
    # equals the steady track's exactly.
    s = _structure_source(rng)
    e = np.zeros(N)
    for a, b in ((0, 16), (20, 36), (40, 56)):
        e[int(a * RATE):int(b * RATE)] = 1.0
    scale = math.sqrt(DUR / 48.0)
    return s * e * scale * db(-18.0)


def track_transition(rng):
    x = np.zeros(N)
    # A: 0-26.5 s, bass-heavy 1 s pulses
    for k, t in enumerate(event_times(1.0, t0=1.0, t1=26.0)):
        place(x, t, band_noise(rng, 50.0, 150.0, 0.35, db(-6)))
    # 1.5 s digital silence 26.5-28.0
    # B: 28.0-60 s, mid/treble 0.5 s pulses (different material)
    for k, t in enumerate(event_times(0.5, t0=28.0, t1=59.0)):
        lo, hi = ((300.0, 1200.0) if k % 2 == 0 else (4000.0, 9000.0))
        place(x, t, band_noise(rng, lo, hi, 0.3, db(-6)))
    return x


def recovery_after_silence(rng):
    # Material A 0-20 s, 20 s digital silence, same material A 40-60 s.
    base = gain_pattern_seeded()
    x = np.zeros(N)
    x[: int(20 * RATE)] = base[: int(20 * RATE)]
    x[int(40 * RATE):] = base[: int(20 * RATE)]
    return x


STIMULI = [
    ("silence_digital", silence_digital,
     "all-zero PCM; rest-state baseline. Ideal: delta -> 0, lum steady"),
    ("silence_near", silence_near,
     "white dither at -70 dBFS RMS; checks the analyser floor does not pump the scene"),
    ("bass_only_events", bass_only_events,
     "0.5 s 40-120 Hz band-noise bursts every 3 s, -6 dBFS peak, silence between"),
    ("mid_only_events", mid_only_events,
     "0.5 s 200-800 Hz band-noise bursts every 3 s, -6 dBFS peak, silence between"),
    ("treble_only_events", treble_only_events,
     "0.25 s decaying 4-12 kHz band-noise bursts every 3 s, -6 dBFS peak"),
    ("onsets_sparse", onsets_sparse,
     "broadband percussive events every 2 s (30-59 s); sparse onset train"),
    ("onsets_dense", onsets_dense,
     "broadband events every 0.25 s (4 Hz), lower level (-9 dBFS); dense onset train"),
    ("gain_3db", lambda r: gain(-3.0),
     "same 1 s pulse pattern, peak -3 dBFS (loud master)"),
    ("gain_10db", lambda r: gain(-10.0),
     "same 1 s pulse pattern, peak -10 dBFS"),
    ("gain_20db", lambda r: gain(-20.0),
     "same 1 s pulse pattern, peak -20 dBFS (quiet master)"),
    ("crescendo_decrescendo", crescendo_decrescendo,
     "0-10 s silence, 10-20 s linear ramp 0->-3 dBFS, 20-30 s ramp down, 30-60 s silence (40-8000 Hz noise)"),
    ("same_energy_steady", same_energy_steady,
     "continuous broadband material, -18 dBFS RMS, whole 60 s"),
    ("same_energy_gapped", same_energy_gapped,
     "same material in 3 x 16 s sections with 4 s digital gaps; mean energy equal to steady"),
    ("track_transition", track_transition,
     "bass pulses 0-26.5 s, 1.5 s digital silence, mid/treble pulses 28-60 s"),
    ("recovery_after_silence", recovery_after_silence,
     "same material 0-20 s, 20 s digital silence, same material 40-60 s"),
]


def write_wav(path, x):
    x = np.asarray(x, dtype=np.float64)
    # clamp before int16 conversion; report exact peak
    y = np.clip(x, -1.0, 1.0)
    pcm = np.round(y * 32767.0).astype("<i2")
    stereo = np.repeat(pcm[:, None], 2, axis=1)
    with wave.open(str(path), "wb") as w:
        w.setnchannels(2)
        w.setsampwidth(2)
        w.setframerate(RATE)
        w.writeframes(stereo.tobytes())
    return pcm


def main():
    ap = argparse.ArgumentParser(description=__doc__,
                                 formatter_class=argparse.RawDescriptionHelpFormatter)
    ap.add_argument("--out", default=str(HERE / "wav"), help="output dir (default: ./wav)")
    args = ap.parse_args()
    out = Path(args.out)
    out.mkdir(parents=True, exist_ok=True)

    rows = []
    for idx, (name, fn, desc) in enumerate(STIMULI):
        rng = np.random.default_rng(9000 + idx)
        x = fn(rng)
        if len(x) != N:
            raise SystemExit(f"{name}: generated {len(x)} samples, expected {N}")
        path = out / f"{name}.wav"
        pcm = write_wav(path, x)
        data = path.read_bytes()
        sha = hashlib.sha256(data).hexdigest()
        peak = float(np.max(np.abs(pcm)) / 32768.0)
        rms = float(np.sqrt(np.mean((pcm / 32768.0) ** 2)))
        rows.append((name, sha, len(data), peak, rms, desc))
        print(f"{name:24s} {len(data):9d} B  peak={peak:7.4f}  rms={rms:8.5f}  sha256={sha[:16]}")

    man = out / "MANIFEST.tsv"
    with open(man, "w") as fh:
        fh.write("name\tsha256\tbytes\tpeak\trms\tdescription\n")
        for r in rows:
            fh.write(f"{r[0]}\t{r[1]}\t{r[2]}\t{r[3]:.6f}\t{r[4]:.6f}\t{r[5]}\n")
    print(f"wrote {len(rows)} WAVs + {man}")


if __name__ == "__main__":
    main()
