# EEL Milkdrop Preset Authoring

## When to Use

When creating .milk preset files for the SpinViz ambient visualizer. **You MUST use EEL equations (per_frame / per_pixel), NOT comp shaders.** EEL presets are compatible with visual evaluation via `tools/preset-eval/eval-preset.sh`.

## What is EEL?

Milkdrop's visual effects come from a feedback loop:
1. Previous frame fades by `fDecay`
2. Each pixel warps based on `zoom`, `rot`, `warp`, `dx`, `dy`
3. Audio waveform draws on top
4. Repeat at 60fps

You control the visuals by writing `per_frame` equations (animate globals each frame) and `per_pixel` equations (spatial variation across the screen). No shaders, no GLSL, no HLSL.

## Complete .milk File Template

```
[preset00]
fRating=5.000000
fGammaAdj=2.000000
fDecay=0.970000
fVideoEchoZoom=1.000000
fVideoEchoAlpha=0.000000
nVideoEchoOrientation=0
nWaveMode=0
bAdditiveWaves=0
bWaveDots=0
bWaveThick=0
bModWaveAlphaByVolume=0
bMaximizeWaveColor=1
bTexWrap=1
bDarkenCenter=0
bRedBlueStereo=0
bBrighten=0
bDarken=0
bSolarize=0
bInvert=0
fWaveAlpha=0.500000
fWaveScale=1.000000
fWaveSmoothing=0.500000
fWaveParam=0.000000
fModWaveAlphaStart=0.750000
fModWaveAlphaEnd=0.950000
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
nMotionVectorsX=0.000000
nMotionVectorsY=0.000000
mv_dx=0.000000
mv_dy=0.000000
mv_l=0.000000
mv_r=0.000000
mv_g=0.000000
mv_b=0.000000
mv_a=0.000000
per_frame_1=<YOUR FRAME EQUATIONS HERE>
per_pixel_1=<YOUR PIXEL EQUATIONS HERE>
```

## Per-Frame Equations

Run once per frame. Animate global parameters over time.

**Syntax:** `per_frame_N=<equation>;` where N is sequential (1, 2, 3...).

**Available variables (read-only):**
- `time` — seconds since start
- `fps` — current framerate
- `frame` — frame counter
- `bass` — bass energy (0-1+)
- `mid` — mid energy (0-1+)
- `treb` — treble energy (0-1+)
- `bass_att` — smoothed bass (for detecting beats: `bass - bass_att` = transient)
- `mid_att`, `treb_att` — smoothed mid/treble

**Available variables (read-write, set defaults then animate):**
- `decay` — trail persistence (override fDecay per frame)
- `zoom` — zoom factor (1.0 = no zoom)
- `rot` — rotation in radians per frame
- `warp` — warp distortion amount
- `cx`, `cy` — center of zoom/rotation (0.5 = center)
- `dx`, `dy` — horizontal/vertical scroll
- `sx`, `sy` — horizontal/vertical stretch
- `wave_r`, `wave_g`, `wave_b` — waveform color
- `wave_a` — waveform alpha
- `wave_x`, `wave_y` — waveform position
- `ob_r`, `ob_g`, `ob_b`, `ob_a` — outer border color/alpha
- `q1` through `q32` — custom variables (pass data to per_pixel)

**Functions:** `sin`, `cos`, `tan`, `asin`, `acos`, `atan`, `atan2`, `sqrt`, `pow`, `log`, `exp`, `abs`, `floor`, `ceil`, `min`, `max`, `if(cond,then,else)`, `above(a,b)`, `below(a,b)`, `equal(a,b)`, `mod(a,b)`

## Per-Pixel Equations

Run for each vertex in the render mesh. Create spatial variation.

**Additional read-only variables:**
- `x` — horizontal position (0 to 1)
- `y` — vertical position (0 to 1)
- `rad` — distance from center (0 = center, ~0.7 = edge)
- `ang` — angle from center (radians)

**Syntax:** `per_pixel_N=<equation>;`

## Complete Example: Calm Ocean

```
[preset00]
fRating=5.000000
fGammaAdj=1.800000
fDecay=0.970000
fVideoEchoZoom=1.000000
fVideoEchoAlpha=0.000000
nVideoEchoOrientation=0
nWaveMode=2
bAdditiveWaves=0
bWaveDots=0
bWaveThick=0
bModWaveAlphaByVolume=0
bMaximizeWaveColor=1
bTexWrap=1
bDarkenCenter=0
bRedBlueStereo=0
bBrighten=0
bDarken=0
bSolarize=0
bInvert=0
fWaveAlpha=0.300000
fWaveScale=0.800000
fWaveSmoothing=0.750000
fWaveParam=0.000000
fModWaveAlphaStart=0.750000
fModWaveAlphaEnd=0.950000
fWarpAnimSpeed=1.000000
fWarpScale=1.500000
fZoomExponent=1.000000
fShader=0.000000
zoom=0.999000
rot=0.000000
cx=0.500000
cy=0.500000
dx=0.000000
dy=0.000000
warp=0.020000
sx=1.000000
sy=1.000000
wave_r=0.200000
wave_g=0.400000
wave_b=0.600000
wave_x=0.500000
wave_y=0.500000
ob_size=0.000000
ob_r=0.000000
ob_g=0.000000
ob_b=0.000000
ob_a=0.000000
ib_size=0.000000
ib_r=0.000000
ib_g=0.000000
ib_b=0.000000
ib_a=0.000000
nMotionVectorsX=0.000000
nMotionVectorsY=0.000000
mv_dx=0.000000
mv_dy=0.000000
mv_l=0.000000
mv_r=0.000000
mv_g=0.000000
mv_b=0.000000
mv_a=0.000000
per_frame_1=wave_r = 0.2 + 0.15*sin(0.7*time);
per_frame_2=wave_g = 0.4 + 0.15*sin(0.9*time);
per_frame_3=wave_b = 0.6 + 0.1*sin(1.1*time);
per_frame_4=rot = 0.003*sin(0.15*time);
per_frame_5=zoom = 0.999 + 0.002*sin(0.1*time) + 0.001*bass;
per_frame_6=cx = 0.5 + 0.04*sin(0.08*time);
per_frame_7=cy = 0.5 + 0.03*cos(0.07*time);
per_frame_8=warp = 0.02 + 0.01*mid;
per_pixel_1=zoom = zoom + 0.015*sin(6*ang + time*0.3)*(1 - rad);
per_pixel_2=rot = rot + 0.005*sin(3*ang - time*0.2)*rad;
per_pixel_3=dx = dx + 0.003*sin(y*6.28 + time*0.4);
per_pixel_4=dy = dy + 0.002*cos(x*6.28 + time*0.3);
```

## Complete Example: Gentle Spiral

```
[preset00]
fRating=5.000000
fGammaAdj=2.000000
fDecay=0.960000
fVideoEchoZoom=1.000000
fVideoEchoAlpha=0.000000
nVideoEchoOrientation=0
nWaveMode=5
bAdditiveWaves=0
bWaveDots=0
bWaveThick=0
bModWaveAlphaByVolume=0
bMaximizeWaveColor=1
bTexWrap=1
bDarkenCenter=0
bRedBlueStereo=0
bBrighten=0
bDarken=0
bSolarize=0
bInvert=0
fWaveAlpha=0.400000
fWaveScale=0.500000
fWaveSmoothing=0.600000
fWaveParam=0.000000
fModWaveAlphaStart=0.500000
fModWaveAlphaEnd=1.000000
fWarpAnimSpeed=1.000000
fWarpScale=2.000000
fZoomExponent=1.000000
fShader=0.000000
zoom=1.010000
rot=0.000000
cx=0.500000
cy=0.500000
dx=0.000000
dy=0.000000
warp=0.050000
sx=1.000000
sy=1.000000
wave_r=0.600000
wave_g=0.500000
wave_b=0.700000
wave_x=0.500000
wave_y=0.500000
ob_size=0.005000
ob_r=0.100000
ob_g=0.050000
ob_b=0.150000
ob_a=0.300000
ib_size=0.000000
ib_r=0.000000
ib_g=0.000000
ib_b=0.000000
ib_a=0.000000
nMotionVectorsX=0.000000
nMotionVectorsY=0.000000
mv_dx=0.000000
mv_dy=0.000000
mv_l=0.000000
mv_r=0.000000
mv_g=0.000000
mv_b=0.000000
mv_a=0.000000
per_frame_1=wave_r = 0.5 + 0.3*sin(0.8*time);
per_frame_2=wave_g = 0.4 + 0.3*sin(1.0*time);
per_frame_3=wave_b = 0.6 + 0.2*sin(1.2*time);
per_frame_4=rot = 0.02 + 0.01*sin(0.25*time) + 0.005*bass;
per_frame_5=zoom = 1.01 + 0.003*sin(0.2*time);
per_frame_6=warp = 0.05 + 0.03*mid;
per_frame_7=ob_r = 0.1 + 0.1*sin(0.5*time);
per_frame_8=ob_g = 0.05 + 0.05*sin(0.6*time);
per_frame_9=ob_b = 0.15 + 0.1*sin(0.7*time);
per_pixel_1=rot = rot + 0.03*(1 - rad);
per_pixel_2=zoom = zoom - 0.01*rad;
per_pixel_3=dx = 0.002*sin(ang*2 + time*0.5)*rad;
```

## Complete Example: Breathing Colors (community style)

Adapted from "Geiss - Many Colors 1" — the classic approach:

```
[preset00]
fGammaAdj=2.200000
fVideoEchoZoom=1.000000
fVideoEchoAlpha=0.000000
nVideoEchoOrientation=0
fDecay=0.975000
nWaveMode=0
bAdditiveWaves=0
bWaveDots=0
bModWaveAlphaByVolume=0
bMaximizeWaveColor=1
bTexWrap=1
bDarkenCenter=0
fWaveAlpha=0.500000
fWaveScale=0.700000
fWaveSmoothing=0.600000
fWarpAnimSpeed=1.000000
fWarpScale=1.331000
fZoomExponent=1.000000
zoom=1.005000
rot=0.000000
cx=0.500000
cy=0.500000
dx=0.000000
dy=0.000000
warp=0.300000
sx=1.000000
sy=1.000000
wave_r=0.500000
wave_g=0.500000
wave_b=0.500000
wave_x=0.500000
wave_y=0.500000
ob_size=0.000000
ob_r=0.000000
ob_g=0.000000
ob_b=0.000000
ob_a=0.000000
ib_size=0.000000
ib_r=0.000000
ib_g=0.000000
ib_b=0.000000
ib_a=0.000000
nMotionVectorsX=0.000000
nMotionVectorsY=0.000000
mv_dx=0.000000
mv_dy=0.000000
mv_l=0.000000
mv_r=0.000000
mv_g=0.000000
mv_b=0.000000
mv_a=0.000000
per_frame_1=wave_r = wave_r + 0.30*(0.60*sin(0.980*time) + 0.40*sin(1.047*time));
per_frame_2=wave_g = wave_g + 0.30*(0.60*sin(0.835*time) + 0.40*sin(1.081*time));
per_frame_3=wave_b = wave_b + 0.30*(0.60*sin(0.814*time) + 0.40*sin(1.011*time));
per_frame_4=rot = 0.02*(0.60*sin(0.381*time) + 0.40*sin(0.479*time));
per_frame_5=cx = 0.5 + 0.08*(0.60*sin(0.374*time) + 0.40*sin(0.294*time));
per_frame_6=cy = 0.5 + 0.08*(0.60*sin(0.393*time) + 0.40*sin(0.223*time));
per_frame_7=zoom = 1.005 + 0.001*bass;
per_pixel_1=zoom = zoom + 0.02*sin(6*ang + time*0.3)*(1 - rad);
per_pixel_2=rot = rot + 0.01*(1 - rad)*sin(time*0.5);
per_pixel_3=warp = warp + 0.1*sin(x*3.14 + time*0.2)*y;
```

## Ambient Preset Design Rules

For SpinViz ambient presets, follow these constraints:

| Parameter | Range | Why |
|-----------|-------|-----|
| `fDecay` | 0.96-0.98 | Subtle trails, not smeared |
| `zoom` | 0.998-1.005 | Barely perceptible zoom |
| `rot` | < 0.03 | Slow, gentle rotation |
| `warp` | 0.01-0.3 | Gentle organic distortion |
| `fWaveAlpha` | 0.1-0.5 | Subtle waveform, not dominant |
| `fGammaAdj` | 1.5-2.5 | Pleasant brightness |
| Audio reactivity | `bass * 0.001` for zoom, `bass * 0.01` for rot | Very gentle response |
| Color shifts | `0.1-0.3 * sin(slow_time)` | Slow, warm transitions |
| per_pixel zoom | `0.01-0.03 * sin(ang)` | Subtle spatial variation |
| per_pixel rot | `0.005-0.02 * (1-rad)` | Center rotates slightly faster |

## Techniques for Organic Motion

### Layered Sine Waves (the Geiss technique)
Use two sine waves at different frequencies to avoid mechanical repetition:
```
per_frame_1=rot = 0.02*(0.60*sin(0.381*time) + 0.40*sin(0.479*time));
```
The 0.60/0.40 weights + irrational frequency ratios create motion that never exactly repeats.

### Radial Per-Pixel Variation
Make the center and edges behave differently:
```
per_pixel_1=zoom = zoom + 0.02*sin(6*ang + time*0.3)*(1 - rad);
```
`(1 - rad)` = effect strongest at center. `6*ang` = 6-fold symmetry. `time*0.3` = slow rotation.

### Audio-Reactive Beats
Use the difference between bass and smoothed bass for transient detection:
```
per_pixel_1=thresh = above(bass_att,thresh)*2 + (1-above(bass_att,thresh))*((thresh-1.3)*0.96+1.3);
per_frame_1=decay = decay - 0.01*equal(frame%6,0);
```

### Wandering Center
Move the zoom/rotation center for a drifting, dreamy feel:
```
per_frame_5=cx = 0.5 + 0.08*sin(0.15*time);
per_frame_6=cy = 0.5 + 0.06*cos(0.12*time);
```

## Visual Evaluation

After creating a preset, evaluate it:
```bash
tools/preset-eval/eval-preset.sh path/to/preset.milk
```

Scores: Beauty, Color Harmony, Organic Motion, Calmness (each 1-5).
**Target: average >= 3.5 to pass.** Iterate if below.

## DO NOT

- **Do NOT write comp shader code** (`comp_1=`, `comp_2=`, etc.)
- **Do NOT write warp shader code** (`warp_1=`, `warp_2=`, etc.)
- **Do NOT use GLSL syntax** (`vec2`, `vec3`, `texture2D`, etc.)
- **Do NOT use HLSL syntax** (`float2`, `float3`, `tex2D`, etc.)
- Only use the base parameters + per_frame + per_pixel EEL equations shown above
