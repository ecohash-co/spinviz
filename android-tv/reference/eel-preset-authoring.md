# Writing Milkdrop Presets with EEL Equations

This is how the community writes beautiful Milkdrop presets. No shaders needed — just parameter animation through EEL equations and the decay feedback loop.

## How It Works

Milkdrop renders by:
1. Taking the previous frame
2. Applying `decay` (fading it slightly)
3. Warping it per-pixel using `zoom`, `rot`, `warp`, `dx`, `dy`, `sx`, `sy`
4. Drawing waveforms on top
5. Repeating at 60fps

The visual effects emerge from the **feedback loop** — each frame builds on the previous one. Slow zoom + high decay = trails. Fast rotation + low decay = clean spinning. Warp creates organic distortion.

## .milk File Format

```
[preset00]
fRating=5.000000
fGammaAdj=1.500000
fDecay=0.970000
fVideoEchoZoom=1.000000
fVideoEchoAlpha=0.000000
nVideoEchoOrientation=0
nWaveMode=0
bAdditiveWaves=0
bWaveDots=0
bModWaveAlphaByVolume=0
bMaximizeWaveColor=1
bTexWrap=1
bDarkenCenter=0
fWaveAlpha=0.500000
fWaveScale=1.000000
fWaveSmoothing=0.500000
fWarpAnimSpeed=1.000000
fWarpScale=1.331000
fZoomExponent=1.000000
fShader=0.000000
zoom=1.000000
rot=0.000000
cx=0.500000
cy=0.500000
dx=0.000000
dy=0.000000
warp=0.010000
sx=1.000000
sy=1.000000
wave_r=0.500000
wave_g=0.500000
wave_b=0.500000
wave_x=0.500000
wave_y=0.500000
ob_size=0.010000
ob_r=0.000000
ob_g=0.000000
ob_b=0.000000
ob_a=0.000000
ib_size=0.000000
ib_r=0.000000
ib_g=0.000000
ib_b=0.000000
ib_a=0.000000
per_frame_init_1=my_var = 0;
per_frame_1=wave_r = 0.5 + 0.5*sin(0.9*time);
per_frame_2=wave_g = 0.5 + 0.5*sin(1.1*time);
per_frame_3=wave_b = 0.5 + 0.5*sin(1.3*time);
per_frame_4=rot = 0.02*sin(0.4*time);
per_pixel_1=zoom = zoom + 0.02*sin(6*ang)*rad;
per_pixel_2=rot = rot + 0.01*(1-rad)*sin(time);
```

## Key Parameters

### Base Values (set the defaults)
| Param | Range | Effect |
|-------|-------|--------|
| `fDecay` | 0.9-1.0 | Trail persistence. 0.95=subtle fade, 0.99=long trails, 1.0=infinite |
| `zoom` | 0.95-1.05 | Zoom per frame. <1=zoom out, >1=zoom in. Small values! |
| `rot` | -0.1 to 0.1 | Rotation per frame (radians). Keep small. |
| `warp` | 0-1 | Built-in warp distortion amount |
| `dx`, `dy` | -0.02 to 0.02 | Horizontal/vertical scroll per frame |
| `sx`, `sy` | 0.99-1.01 | Horizontal/vertical stretch per frame |
| `cx`, `cy` | 0-1 | Center of zoom/rotation (0.5, 0.5 = center) |
| `fGammaAdj` | 1.0-3.0 | Brightness. 2.0 is typical |
| `nWaveMode` | 0-7 | Waveform drawing style |
| `fWaveAlpha` | 0-1 | Waveform opacity |
| `wave_r/g/b` | 0-1 | Waveform color |
| `ob_size/r/g/b/a` | 0-1 | Outer border |

### For Ambient/Chill Presets
- `fDecay`: 0.96-0.99 (subtle trails)
- `zoom`: 0.998-1.002 (barely noticeable)
- `rot`: < 0.01 (very slow)
- `warp`: 0.001-0.05 (gentle distortion)
- `fWaveAlpha`: 0.0-0.3 (subtle or hidden waveform)
- `fGammaAdj`: 1.5-2.5

## EEL Equations

### Per-Frame (run once per frame — animate global parameters)
```
per_frame_1=wave_r = 0.5 + 0.3*sin(0.8*time);
per_frame_2=rot = 0.02*sin(0.3*time) + 0.01*bass*sin(time);
per_frame_3=zoom = 1.0 + 0.005*sin(0.2*time) + 0.002*bass;
per_frame_4=cx = 0.5 + 0.1*sin(0.15*time);
per_frame_5=cy = 0.5 + 0.1*cos(0.12*time);
```

### Per-Pixel (run for each mesh vertex — spatial variation)
```
per_pixel_1=zoom = zoom + 0.03*sin(6*ang + time)*rad;
per_pixel_2=rot = rot + 0.02*(1 - rad)*sin(2*time);
per_pixel_3=dx = dx + 0.005*sin(ang*3 + time)*rad;
per_pixel_4=warp = warp + 0.1*sin(x*3.14 + time)*y;
```

### Available Variables in Equations
**Read-only (per-frame):** `time`, `fps`, `frame`, `bass`, `mid`, `treb`, `bass_att`, `mid_att`, `treb_att`
**Read-only (per-pixel):** `x` (0-1), `y` (0-1), `rad` (distance from center 0-1), `ang` (angle in radians)
**Read-write:** `zoom`, `rot`, `warp`, `cx`, `cy`, `dx`, `dy`, `sx`, `sy`, `wave_r`, `wave_g`, `wave_b`, `wave_x`, `wave_y`, `wave_a`, `ob_r`, `ob_g`, `ob_b`, `ob_a`, `ib_r`, `ib_g`, `ib_b`, `ib_a`
**Custom (persist across frames):** `q1`-`q32` (init in `per_frame_init`)

### EEL Functions
`sin`, `cos`, `tan`, `asin`, `acos`, `atan`, `atan2`, `sqrt`, `pow`, `log`, `exp`, `abs`, `floor`, `ceil`, `min`, `max`, `if(cond, then, else)`, `above(a,b)`, `below(a,b)`, `equal(a,b)`, `mod(a,b)`, `sigmoid(a,b)`

## Recipe: Calm Ambient Preset

```
[preset00]
fGammaAdj=2.000000
fDecay=0.980000
nWaveMode=0
fWaveAlpha=0.200000
fWaveScale=0.500000
fWarpScale=1.500000
bTexWrap=1
zoom=1.001000
warp=0.010000
wave_r=0.400000
wave_g=0.500000
wave_b=0.600000
per_frame_1=wave_r = 0.4 + 0.2*sin(0.7*time);
per_frame_2=wave_g = 0.5 + 0.2*sin(0.9*time);
per_frame_3=wave_b = 0.6 + 0.2*sin(1.1*time);
per_frame_4=rot = 0.005*sin(0.2*time);
per_frame_5=zoom = 1.0 + 0.002*sin(0.15*time) + 0.001*bass;
per_frame_6=cx = 0.5 + 0.05*sin(0.1*time);
per_frame_7=cy = 0.5 + 0.05*cos(0.08*time);
per_frame_8=warp = 0.01 + 0.005*mid;
per_pixel_1=zoom = zoom + 0.01*sin(6*ang + time*0.5)*(1-rad);
per_pixel_2=rot = rot + 0.003*sin(3*ang - time*0.3)*rad;
```

## Recipe: Hypnotic Spiral

```
per_frame_1=rot = 0.04 + 0.02*sin(0.3*time) + 0.01*bass;
per_frame_2=zoom = 1.01 + 0.005*sin(0.2*time);
per_frame_3=warp = 0.1 + 0.05*mid;
per_pixel_1=rot = rot + 0.05*(1-rad);
per_pixel_2=zoom = zoom - 0.02*rad;
```

## Audio Reactivity Tips

- `bass` — raw bass energy (0-1+). Use small multipliers: `0.001*bass` for zoom, `0.01*bass` for rotation
- `bass_att` — attenuated/smoothed bass. `bass - bass_att` gives you transients (beat detection)
- `mid`, `treb` — mid and treble energy
- For ambient: keep audio multipliers ≤ 0.01 for zoom/rot, ≤ 0.1 for color shifts
- Use `sin(time)` envelopes with audio: `0.01*bass*sin(time)` — audio modulates the sine wave

## Visual Evaluation

Your presets will be rendered and evaluated by a vision model. Score ≥ 3.5/5 to pass.
Run: `tools/preset-eval/eval-preset.sh path/to/preset.milk`

Criteria:
- **Beauty** — interesting patterns, visual depth
- **Color Harmony** — pleasing palette, warm tones for ambient
- **Organic** — flowing, natural movement (not mechanical)
- **Calmness** — peaceful, meditative (for ambient presets)
