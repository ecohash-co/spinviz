#!/usr/bin/env python3
"""Generate the SpinViz demo placeholder instrumental.

Fully synthesized (no samples) -> CC0-equivalent, we own it outright.
~77 s, 124 BPM, E-minor, 48 kHz stereo. Rhythmic (4-on-floor kick, snare,
hats) with wide spectral content (sub bass ... 12 kHz sparkle) so MilkDrop
presets get energy in every band. Rendered with wrap-around (modulo) writes
so the file loops seamlessly.
"""
import numpy as np

SR = 48000
BPM = 124.0
BEAT = 60.0 / BPM
BAR = 4 * BEAT
BARS = 40
TOTAL = int(round(BARS * BAR * SR))

rng = np.random.default_rng(0xB0551EED)
L = np.zeros(TOTAL)
R = np.zeros(TOTAL)


def add(t0_sec, sig, pan=0.0, gain=1.0):
    """Add `sig` starting at t0 with equal-power pan in [-1, 1], wrapping at the loop end."""
    i0 = int(round(t0_sec * SR)) % TOTAL
    n = len(sig)
    gl = gain * np.sqrt(0.5 * (1 - pan))
    gr = gain * np.sqrt(0.5 * (1 + pan))
    end = i0 + n
    if end <= TOTAL:
        L[i0:end] += sig * gl
        R[i0:end] += sig * gr
    else:
        k = TOTAL - i0
        L[i0:] += sig[:k] * gl
        R[i0:] += sig[:k] * gr
        L[:end - TOTAL] += sig[k:] * gl
        R[:end - TOTAL] += sig[k:] * gr


def env_exp(n, tau):
    return np.exp(-np.arange(n) / (tau * SR))


def kick():
    n = int(0.30 * SR)
    t = np.arange(n) / SR
    f = 45 + 115 * np.exp(-t / 0.045)          # 160 -> 45 Hz sweep
    ph = 2 * np.pi * np.cumsum(f) / SR
    body = np.sin(ph) * env_exp(n, 0.11)
    click = rng.standard_normal(int(0.008 * SR)) * 0.4
    out = body
    out[:len(click)] += click * env_exp(len(click), 0.004)
    return out * 0.9


def snare():
    n = int(0.22 * SR)
    noise = rng.standard_normal(n)
    # crude bandpass 1.2-6 kHz: diff (highpass) + one-pole lowpass
    hp = np.diff(noise, prepend=0.0)
    lp = np.copy(hp)
    a = np.exp(-2 * np.pi * 6000 / SR)
    for i in range(1, n):
        lp[i] = (1 - a) * hp[i] + a * lp[i - 1]
    tone = np.sin(2 * np.pi * 190 * np.arange(n) / SR) * env_exp(n, 0.05) * 0.5
    return (lp * env_exp(n, 0.055) * 1.6 + tone) * 0.55


def hat(open_=False):
    n = int((0.18 if open_ else 0.05) * SR)
    noise = rng.standard_normal(n)
    hp = noise - np.concatenate(([0.0], noise[:-1])) * 0.95   # highpass-ish
    hp = np.diff(hp, prepend=0.0)                              # steeper, ~8k+
    return hp * env_exp(n, 0.05 if open_ else 0.012) * 0.35


def pluck(freq, dur, harmonics=8, tau=0.09, bright=1.0):
    n = int(dur * SR)
    t = np.arange(n) / SR
    out = np.zeros(n)
    for h in range(1, harmonics + 1):
        f = freq * h
        if f > 15000:
            break
        out += np.sin(2 * np.pi * f * t + rng.uniform(0, 2 * np.pi)) * (bright ** (h - 1)) / h
    return out * env_exp(n, tau)


def pad_chord(freqs, dur):
    n = int(dur * SR)
    t = np.arange(n) / SR
    out = np.zeros(n)
    for f in freqs:
        for det in (-0.15, 0.12):
            out += np.sin(2 * np.pi * (f + det) * t + rng.uniform(0, 2 * np.pi))
            out += 0.35 * np.sin(2 * np.pi * 2 * (f + det) * t + rng.uniform(0, 2 * np.pi))
    a = int(0.4 * SR)
    envl = np.ones(n)
    envl[:a] = np.linspace(0, 1, a)
    envl[-a:] *= np.linspace(1, 0, a)
    return out * envl / (len(freqs) * 2.7)


# E minor progression, one chord per bar: Em, G, Am, C
E1, G1, A1, C2 = 41.20, 49.00, 55.00, 65.41
prog_roots = [E1, G1, A1, C2]
chord_tones = {
    E1: [164.81, 196.00, 246.94],       # E3 G3 B3
    G1: [196.00, 246.94, 293.66],       # G3 B3 D4
    A1: [220.00, 261.63, 329.63],       # A3 C4 E4
    C2: [261.63, 329.63, 392.00],       # C4 E4 G4
}

for bar in range(BARS):
    t_bar = bar * BAR
    root = prog_roots[bar % 4]
    tones = chord_tones[root]
    section_break = 16 <= bar < 20      # short breakdown: no kick/snare

    # Kick: 4 on the floor
    if not section_break:
        for b in range(4):
            add(t_bar + b * BEAT, kick(), gain=1.0)
        # Snare on 2 and 4
        add(t_bar + 1 * BEAT, snare(), gain=0.9)
        add(t_bar + 3 * BEAT, snare(), gain=0.9)

    # Hats: closed 8ths, open on the offbeats of 2/4
    for e in range(8):
        t = t_bar + e * BEAT / 2
        if e % 2 == 1:
            add(t, hat(open_=(e in (3, 7))), pan=0.35 if e % 4 == 3 else -0.2,
                gain=0.8 if not section_break else 0.5)
        else:
            add(t, hat(), pan=-0.1, gain=0.5 if not section_break else 0.3)

    # Sub bass: root 8ths with a gap on the kick (poor man's sidechain)
    for e in range(8):
        t = t_bar + e * BEAT / 2
        g = 0.55 if e % 2 == 1 else 0.28
        n = int(BEAT / 2 * 0.9 * SR)
        tt = np.arange(n) / SR
        sig = np.sin(2 * np.pi * root * tt) + 0.3 * np.sin(2 * np.pi * 2 * root * tt)
        a = max(1, int(0.01 * SR))
        sig[:a] *= np.linspace(0, 1, a)
        sig[-a:] *= np.linspace(1, 0, a)
        add(t, sig, gain=g * 0.5)

    # Chord stabs on offbeats (skip in breakdown; pad instead)
    if not section_break:
        for b in range(4):
            t = t_bar + b * BEAT + BEAT / 2
            for i, f in enumerate(tones):
                add(t, pluck(f, 0.35, harmonics=10, tau=0.07, bright=0.8),
                    pan=(-0.4, 0.0, 0.4)[i], gain=0.30)
    else:
        add(t_bar, pad_chord(tones, BAR), gain=0.5)

    # Arp: 16th-note chord tones up-down in the 5th octave (grooves + high mids)
    arp = [f * 4 for f in tones] + [tones[1] * 8]
    order = [0, 1, 2, 3, 2, 1]
    for s in range(16):
        t = t_bar + s * BEAT / 4
        f = arp[order[s % 6] % len(arp)]
        g = 0.16 if s % 4 else 0.22
        add(t, pluck(f, 0.16, harmonics=4, tau=0.045, bright=0.6),
            pan=0.5 * np.sin(2 * np.pi * s / 16), gain=g)
        # simple wrapped echo
        add(t + 3 * BEAT / 8, pluck(f, 0.14, harmonics=3, tau=0.04, bright=0.5),
            pan=-0.3, gain=g * 0.35)

    # Sparkle pings (top octave energy) every other bar
    if bar % 2 == 0:
        f = rng.choice([8372, 9956, 11175])
        add(t_bar + rng.integers(0, 4) * BEAT, pluck(f, 0.25, harmonics=1, tau=0.09),
            pan=rng.uniform(-0.7, 0.7), gain=0.10)

# Mixdown: RMS-normalize then soft-limit
mix = np.stack([L, R])
rms = np.sqrt(np.mean(mix ** 2))
mix *= 0.16 / rms
mix = np.tanh(mix * 1.1) / np.tanh(1.1)   # gentle limiter
peak = np.max(np.abs(mix))
if peak > 0.98:
    mix *= 0.98 / peak

out = (mix.T * 32767).astype(np.int16)
import wave
# Encode for the app bundle with:
#   ffmpeg -i DemoTrack.wav -c:a aac -b:a 256k apple-tv/SpinVizTV/DemoTrack.m4a
with wave.open("DemoTrack.wav", "wb") as w:
    w.setnchannels(2)
    w.setsampwidth(2)
    w.setframerate(SR)
    w.writeframes(out.tobytes())
print(f"len={TOTAL/SR:.2f}s rms={np.sqrt(np.mean(mix**2)):.3f} peak={np.max(np.abs(mix)):.3f}")
