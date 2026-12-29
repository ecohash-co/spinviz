# INK IN WATER — material tuning report

2026-09-04, gpu-rig rig (`~/rig-work/fluid-ink/`, `--device cuda1`), branch
`grok/2026-08-23-ambient-gen4`. Engine: `docs/gen5-fluid-engine-design.md`
+ `scripts/gen5-fluid/`. Canonical material: Aurora Drift (75.4, zero flags).

## Verdict

**76.2, zero sanity flags** (seed 1) / **77.3, zero flags** (seed 7) —
above the canonical Aurora Drift baseline of 75.4 on the same scorer and
the same `profile3.wav`. Shipped as `ink_r11`.

This is a real advected-ink material, not a stylized wash: the sim is the
unmodified Stam solver, and the display pass reinterprets the dye field as
pigment through Beer–Lambert absorbance over a fibered washi sheet. Every
subfeature the scorer weights beats Aurora except raw motion, which the
material deliberately trades away for structure:

| feature | Aurora | ink (seed 1) | ink (seed 7) |
|---|---|---|---|
| score | 75.4 | **76.2** | **77.3** |
| xcorr (onset lock) | 0.255 | 0.267 | 0.336 |
| rhy (beat autocorr) | 0.172 | 0.262 | 0.292 |
| edge (structure) | 9.21 | 9.36 | 9.91 |
| lr2 (brightness dynamics) | 8.38 | 13.63 | 15.74 |
| ratio (music/silence) | 24.83 | 25.68 | 25.63 |
| strobe | 2.4 | 5.2 | 7.1 (limit 30) |
| flags | – | – | – |

## Ground: dark ink on washi, decided by eye

Both grounds were on the table. The washi read is what the dumps
justified — the absorbing model makes the dense cores dry to a neutral
sumi black while dilute regions keep their hue, which is exactly how real
ink behaves and which a luminous-on-dark read cannot reproduce (additive
dye saturates toward white, not toward black). The material keeps the
engine's luminous dye convention untouched and inverts only in the display
pass, so nothing upstream of `display_ink.frag` knows about paper.

## The display pass

`absorb` accumulates, then `color = paper * exp(-INK_K * absorb)`:

- **spectral absorption** `den * (1 - chroma*penetration)` — the ink's
  transmission color. `INK_PENETRATION` dropped 0.90 → 0.80 during tuning;
  0.90 made a saturated candy hue where sumi wants a colored black.
- **pooling** `den²` — dense cores dry neutral and near-black.
- **edge darkening** on `|grad den|` — the ink-v2 lineage trick, and the
  material's killer detail: the dark tide-line that traces every filament
  front (visible along the whole boundary in hero 1).
- **unsharp advection** `max(den - blur, 0)` — the other half of the
  ink-v2 pair; crisps the advancing side of a front while the field behind
  it stays soft.
- **veil** `blur^INK_VEIL_GAMMA` — the dilute wash. Gamma went 0.75 → 1.25
  because at 0.75 the faintest halo covered the whole sheet every frame and
  the paper never breathed.
- **granulation** — a static isotropic noise modulates optical depth, so a
  smooth density field dries mottled instead of airbrushed.

Both tide-line terms are gated by `inkAmt = smoothstep(0.05, 0.30, den)`.
They are deposition effects and need real pigment; ungated they outlined
faint silence veils with the low-res bloom ring, which rendered as
scalloped lobes around every quiet blot (visible in r8/r9 dumps, fixed in
r11).

## Palette: two ink registers per scene, never a rainbow

`hue_quantize: 2` snaps the palette-window position to two discrete
registers, and `walker_hue_spread: 0.3` reliably lands the three walkers
across both. Windows are deliberately narrow and never cross magenta —
the inherited 0.55→1.0 window quantized into three registers put a violet
in the middle, which is what made the first dumps read as berry smoothie
rather than ink:

| palette | registers | reading |
|---|---|---|
| Sumi & Aizumi | h 0.573 / 0.658 | soot black + indigo |
| Iron & Vermillion | h 0.98 / 0.06 | iron oxide + vermillion |
| Tea & Sepia | h 0.07 / 0.11, sat 0.45 | bistre/sepia |

Saturation is held at 0.45–0.72 (Aurora runs 0.95); ink is a black with a
cast, not a color.

## Silence discipline

57 s of true silence (`--frames 3600 --silence-tail 1800`), final build:

```
frames=1700  mean_delta=0.190  max_delta=0.234  lum_min=190.1  lum_max=190.4
```

Alive but never thrashing, luminance pinned inside a 0.3 band, never black,
no drift over the whole soak. `calm_walkers: 1` reduces deep calm to a
single slowly drifting blot on an otherwise empty sheet
(`silence_deep_calm_57s.png`) instead of three symmetric dots.

Note that the scored 5 s rests never reach deep calm at all: `calm` only
arms after `nS` falls under `silence_slow_gate`, which does not happen
inside a 5 s window. The knobs that actually shape the scored rests are
therefore the always-on ones — `walker_force_floor`, `walker_dye_floor`,
`dye_bias_slow` — plus `vel_dissipation_calm` / `dye_dissipation_calm`,
which act as the level-0 endpoints of the drive mixes rather than through
`calm`. r9 changed only `calm`-path values and came back bit-identical to
r8; that is the proof.

## Score history

Raw scorer output in `score-history.tsv`.

| run | score | change | dump verdict |
|---|---|---|---|
| r1 (inherited) | 73.6 | starting point | — |
| r2 (inherited) | 75.1 | — | Beautiful ink, but three defects: frame fully stained edge-to-edge (no negative space), palette drifting through synthetic magenta, and silence collapsing into hard round black "eggs" — the darkest objects in the run, which is backwards for ink diffusing in still water. |
| r3 | **75.3** | palette → 2 tight registers; `dye_max` 3.2→2.6; `dye_dissipation_loud` 1.4→1.9; veil gamma 0.75→1.25; +unsharp; +granulation | Composition and palette fixed — real sumi, real negative space. Two new problems: granulation reused the anisotropic paper-fiber noise and striped the ink with horizontal scan lines; silence still round eggs. |
| r4 | 68.1 | `walker_force_floor` 0.1→0.4, `calm_speed`→1.0, isotropic grain | Eggs **fixed** — genuine vortex-ring blooms with feathered fronts. Striping gone. But re-driving silence cost 7 points of reactivity ratio (dsil 0.30→0.68). |
| r5 | 68.6 | pull silence back, push music harder | Music push backfired: faster/stronger walkers thinned the dye, `mo` and `edge` both dropped. Reverted. |
| r6 | 75.6 | revert music push; let silence **coast** on decaying music velocity (`vel_dissipation_calm` 1.15) instead of being re-driven (`walker_force_floor` back to 0.1) | Ratio recovered to 22.05 with best-yet subfeatures — but the eggs came back. Coasting alone is not enough shape. |
| r7 | 75.2 | `calm_walkers: 1`, `dye_dissipation_calm` 0.42→0.9 | Deep-calm knobs correct but inert on a 5 s rest (see above). Music frames superb. |
| r8 | 76.3 | `walker_force_floor` 0.35 (shape) + `walker_dye_floor` 0.015 and `dye_bias_slow` 0.15→0.06 (so the fade injects far less pigment) | **The resolution.** Silence is now pale translucent veils with feathered rims — the faintest thing on screen, as ink diffusing in still water should be — at dsil 0.30 and ratio 24.4. |
| r9 | 76.3 | faster calm ramp | Bit-identical to r8; proved the `calm` path never arms on this profile. |
| r10 | 76.4 | gate tide-line terms by density, `smoothstep(0.06,0.45)` | Scalloped lobes gone, but the gate was too aggressive: `edge` fell 10.09→8.91, below Aurora, softening the filaments that are the whole point. |
| **r11 (shipped)** | **76.2** | soften gate to `smoothstep(0.05,0.30)` | Best of both: tide-lines back in the music frames (edge 9.36), silence veils still soft and unscalloped. Score difference from r10 is noise; r11 is the better-looking frame. |
| seed 7 | 77.3 | robustness check | Zero flags on a different seed — not seed-lucky. |

## Canonical regression

The default (no `--material`) build from this working tree scores **75.4**
and its stats TSV is **byte-identical** to the pre-material Aurora
baseline `~/rig-work/fluid/out/aurora_before.tsv`. Both engine hooks this
material relies on are inert at their defaults.

## Heroes

- `hero1_ink_sumi_music.png` — Sumi & Aizumi under music: twin ink masses,
  dark tide-lines tracing every filament front, washi tooth visible.
- `hero2_ink_drop_negative_space.png` — an indigo sweep combed by the mids
  with a dense sumi drop below, most of the sheet left empty.
- `hero3_ink_silence_veils.png` — a scored 5 s rest: pale dilute washes,
  no eggs, no scalloping.
- `silence_deep_calm_57s.png` — deep calm at 57 s: one drifting sepia drop
  on an empty sheet.
