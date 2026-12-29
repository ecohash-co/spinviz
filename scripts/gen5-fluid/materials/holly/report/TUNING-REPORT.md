# HOLLY BERRY — material tuning report

2026-11-21, gpu-rig rig (`/tmp/gen5-fluid-holly`, `--device 1`), branch
`holiday/2026-11-christmas-scenes`. Engine: `docs/gen5-fluid-engine-design.md`
+ `scripts/gen5-fluid/`. Canonical material: Aurora Drift (75.4).

## Verdict

**76.4, zero sanity flags** (seed 1, `profile3.wav`, 1800 frames) — level with
the shipped `ink` material (76.2) and above canonical Aurora. Shipped as
`holly`. Green and red are on the sheet **at the same time**, which is the
whole point: an alternating single-hue wash reads as ink, not as holly.

| feature | Aurora | ink | **holly** |
|---|---|---|---|
| score | 75.4 | 76.2 | **76.4** |
| edge (structure) | 9.21 | 9.36 | **12.37** |
| ratio (music/silence) | 24.83 | 25.68 | **19.94** |
| strobe | 2.4 | 5.2 | **1.5** |
| lr2 (brightness dynamics) | 8.38 | 13.63 | 7.09 |
| flags | – | – | **–** |

`edge` is the standout: white board plus hard pigment boundaries gives more
structure than dark ink on washi. `lr2` is lower than ink's by design — a
white ground has far less luminance headroom to swing through, which is also
why the strobe term is the lowest in the family (1.5).

## How the two pigments work

`hue_quantize 2` snaps the palette-window position `u` into two registers,
sampled at 0.25 and 0.75. Solving the window so those quantiles land on the
intended hues:

$$h(u)=h_0+(h_1-h_0)u \;\Rightarrow\; h(0.25)=0.330\ (\text{green}),\quad h(0.75)=0.980\ (\text{red})$$

which gives $h_0 = 0.005$, $h_1 = 1.305$ for the `Holly & Berry` palette.
`hsv2rgb` wraps hue (`h -= floor(h)`), so `h1 > 1` is fine and the two
registers sit on opposite sides of the wheel.

**But a global spectral centroid drives one register at a time.** With the
default `walker_hue_spread` (0.05) all three walkers land in the same bucket,
so the sheet is green for several seconds and then red for several seconds —
measured at 0% green across a third of the scored window. Widening the spread
to **0.36** makes the walkers straddle the register boundary, and both
pigments coexist:

| `walker_hue_spread` | frames with green | frames with red | both |
|---|---|---|---|
| 0.05 | most | some | never |
| 0.36 | most | most | yes |

## Why this is not `display_ink.frag` with lighter paper

Ink's absorbing model prints onto warm washi, where dense sumi dries neutral
black and a warm sheet forgives muddy mixtures. On a **bright cold-white**
sheet that same math fails two ways, both found by measuring the dumps rather
than by eye:

**(1) No luminance headroom.** The first build's frame statistics showed
**25–30 % of pixels crushed to near-black and under 3 % white**. With
`HL_K 2.35` against `dye_max 1.75`, optical depth reached 4.1 in dense
regions, so pigment clipped and the sheet never read as white board.

This is also the **display-side half of the pulse-visibility problem** (see
below): when dense pigment is already pinned at the floor, a louder beat has
nowhere to show up. Fixed by `dye_max 1.75 → 1.15` and `HL_K → 1.30`, so
`HL_K · dye_max ≈ 1.5` — within the exponential's useful range but not
clipping it. Result: **0.0 % near-black at every dump, 1–10 % white**.

**(2) Thin pigment went gray.** A partially covered pixel must rise toward
paper as density falls, never settle at a mid-tone. Two fixes: the deep floor
is lifted (`paper * vec3(0.10, 0.16, 0.12)`) so a stain dries to a jewel tone
rather than a hole, and coverage is measured from the **sum** of the dye
channels as well as the peak — using only `max(dye)` counts a mixed smear as
fully covered even where it is mostly bare paper, which is what produced the
pinkish-gray halo.

Per-channel absorption keeps the pigments apart where they meet: green
absorb­s red and blue hard (`1.00, 0.16, 0.72`), red absorbs green and blue
(`0.20, 1.00, 0.86`). A green mark crossing a red one stays green rather than
both going to brick.

## Gate

| run | result |
|---|---|
| `tools/validate.sh` (ES 3.0, float + RGBA8) | 32/32 OK |
| `fluid_gate` 1800f scored | PASS, **76.4**, flags: none |
| params hash | `3cfb49ad+ce1b42ff` |

## Tuning history

| build | score | change |
|---|---|---|
| v1 | 71.6 | first faithful build; 25–30 % crushed to near-black |
| v2 | 74.3 | headroom fix (`dye_max` 1.15, `HL_K` 1.30); 0 % near-black |
| v3 | 76.2 | `walker_hue_spread` 0.36 → green and red coexist |
| v4 | **76.4** | coverage from channel sum → thin edges go pastel, not gray |

## Registration

- `tools/gen_params.py` `MATERIAL_LABELS["holly"] = "Holly Berry"`.
- `FluidMaterials.kt` / `.swift` regenerated (5 materials).
- `display_holly.frag` synced to Android assets, the Android test-resource
  snapshot, and the tvOS bundle (md5-identical).
- Catalog rows on both platforms, category `holiday` (Android) /
  `shipped: true` (tvOS), matching the three GLSL holiday scenes.

## Known limits

- Muddiness remains in the narrow band where the two pigments actually
  overlap. That is physically what green + red pigment does on paper; removing
  it entirely would mean suppressing one register wherever they meet.
- Not device-verified. Rig is the gpu-rig reference; a Fireplace/Kitchen TV pass
  is still owed.
- `lr2` 7.09 is the lowest in the material family. If a brightness-swing term
  is ever wanted, the lever is `HL_VEIL_GAMMA` + `exposure`, but a white
  ground cannot swing like a dark one without looking like a light leak.


---

# Revision 2 — three registers (after Alex's hands-on feedback)

**Feedback (verbatim):** "the intent is correct, it resolves to being red almost
all the time during music that I am listening to. More colors, contrast and
possibly more ink could be a win for this one."

Correct on every point, and the cause was measurable.

## Why it was always red

Instrumented the conductor's spectral centroid over 1800 frames:

| | p10 | p50 | p90 | p99 |
|---|---|---|---|---|
| centroid | 0.252 | **0.348** | 0.444 | 0.455 |

**The centroid never reaches 0.5** (100% of frames below it, mean 0.343), so the
quantize boundary at u=0.5 was never crossed. Worse, the three walkers offset by
$-0.36, 0, +0.36$ from that centroid, and after wrapping:

$$u = 0.343-0.36 = -0.017 \to \text{register } 0.75\ (\text{red}),\quad u = 0.343+0.36 = 0.703 \to 0.75\ (\text{red})$$

**Two of three walkers were red**, and the pulse path uses `walkers[0]` — the red
one. Hence red ~always.

## Why 2 registers could never fix it

Hue is linear in `u`, so quantize samples the window at *equally spaced* hues.
Two registers can only ever produce one pair. Three can produce a Christmas run.

With `hue_quantize 3` the registers sample at u = 1/6, 1/2, 5/6. Fitting
h0 = -0.200, h1 = 0.440 gives:

| register | u | hue | colour |
|---|---|---|---|
| 0 | 1/6 | 0.907 | crimson |
| 1 | 1/2 | 0.120 | gold |
| 2 | 5/6 | 0.333 | holly green |

Three walkers at `hue_spread 0.333` land one each, so all three pigments are on
the sheet simultaneously and the music walks between them.

## More ink / more contrast

- `dye_max` 1.15 → 1.35, `HL_K` 1.30 → **1.72** (optical depth raised with it, so
  `HL_K · dye_max` stays ~2.3 — deep, but short of the clipping that produced the
  black crush in rev 1).
- Deep floor `0.10/0.16/0.12` → **`0.035/0.070/0.045`**: a stain dries to a
  strong jewel tone rather than a wash.
- Coverage ramp `0.02..0.22` → **`0.015..0.135`**: pigment reaches full strength
  sooner, so less of the sheet sits in the pastel zone.
- Post s-curve 0.22 → **0.42**.
- Palette saturation raised toward 1.0.

## Result

**79.3, zero flags** (was 76.0) — the highest of any material, above marble 77.7.

| feature | rev 1 | rev 2 |
|---|---|---|
| score | 76.0 | **79.3** |
| edge | 10.09 | **12.24** |
| lr2 | 8.21 | **20.25** |
| ratio | 22.06 | 25.79 |

Green appears in **every** sampled frame (0.8–18.3% coverage), alongside red and
gold — no single-hue frames remain.
