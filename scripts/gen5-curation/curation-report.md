# Gen-5 starter pack curation report (2026-08-31)

Curated from the completed 9,826-preset reactivity sweep (`gpu-rig:~/rig-work/sweep-gen5/`)
against projectM 4.1. Deliverables in this directory: `starter_presets_v2.txt` (210 entries),
`signature_vibe.txt` (27-step ordered rotation), `gallery.html` (contact-strip gallery for the
veto pass). Nothing committed; nothing in the app repos touched.

## Funnel

| stage | count | notes |
|---|---|---|
| sweep total | 9,826 | 9,466 OK / 290 STDERR / 67 FAIL / 3 CRASH(timeout) |
| ranked (OK) | 9,466 | ranked.tsv |
| reactive-vibe pool | 9,431 | ambient(28)+ink(7) handled separately by design |
| after disqualifying flags | 6,759 | dropped 2,672 with static/black/blown/strobe |
| after profanity filter | 6,579 | 180 dropped on filename (store product, family audience) |
| after family dedupe | 4,970 | fuzzy name key (digits/bracket-variants stripped); e.g. 91x "grind my glitch up", 62x "$$$ Royal - Mashup (n)", 51x "va ultramix" each collapsed to best-scoring member |
| candidates (vision stage) | 432 | top-30/vibe by score (300) + 102 current-pack survivors (continuity) + 30 drawing batch-2 (drawing top-30 was thin after the eye pass; 103 flag-free 100.0-scores existed, tie-order was arbitrary) |
| vision keep/maybe/kill | 257 / 42 / 133 | LiteLLM `vision` route, 6-frame contact grid per preset; 2 flagged not family-safe |
| Claude eye pass (viewed every keep + maybe + drawing kill-rescue) | 160 | final 16 per reactive vibe; composition, palette discipline, per-vibe variety, cross-vibe dedupe, second-pass family caps, name-taste calls |
| final pack | **210** | 10x16 reactive + 16 ambient + 7 ink + 27 signature |

Score context: reactive finalists are all 94-100 calibrated reactivity except a handful of
deliberate current-pack continuity keeps (min 51, e.g. `Fvese-mvfun1` family). Every finalist
verified `OK` + free of static/black/blown/strobe in `results.tsv` (ambient/ink excepted on
`static` -- calm-by-design; their reactivity scored low intentionally).

## Per-vibe changes vs v1 (195 entries)

| vibe | old -> new | kept | added | dropped |
|---|---|---|---|---|
| ambient | 28 -> 16 | 16 | 0 | 12 (per the 2026-08-23 ambient-gen4 session: kept the 13 Hits + the gen-4 "wow" trio Nebula / Oil Slick / Starfield; cut Fireflies, Kaleidoscope, Kandinsky, Lava Lamp, Liquid Crystal, Monet, Moonlit Ocean, Morning Mist, Northern Lights, Paint Strokes, Ripple Pool, Sumi-e) |
| dancer | 16 -> 16 | 7 | 9 | 9 |
| drawing | 16 -> 16 | 2 | 14 | 14 |
| fractal | 16 -> 16 | 2 | 14 | 14 |
| geometric | 16 -> 16 | 6 | 10 | 10 |
| hypnotic | 16 -> 16 | 2 | 14 | 14 (the five "grind my glitch up" variants collapsed to one: [079]) |
| ink | 7 -> 7 | 7 | 0 | 0 (all seven; only seven exist) |
| particles | 16 -> 16 | 2 | 14 | 14 |
| reaction | 16 -> 16 | 6 | 10 | 10 |
| sparkle | 16 -> 16 | 4 | 12 | 12 |
| supernova | 16 -> 16 | 4 | 12 | 12 |
| waveform | 16 -> 16 | 3 | 13 | 13 |
| signature | -- -> 27 | -- | 27 | new vibe |

## Drops of record

**The 5 STDERR-broken v1 entries (confirmed STDERR in the sweep, all replaced):**
- fractal/Cope - domains (this apparatus must be unearthed)
- fractal/stahlregen & bdrv + geiss + shifter - hypno swirl (mashup 38 - random tex crawl)
- geometric/martin - on silent paths roam3-
- hypnotic/amandio c, flexi - Planet escher - random2 nz love grace hope charity
- sparkle/suksma - dotes hostile undertake - frazzle

Also `waveform/A MilkKing Recreation FT Martin - Violet Flash...` is not in the sweep corpus at
all (dropped), and 50 more v1 entries carried disqualifying flags on this build (e.g.
`dancer/ORB - Arctic Chill` static/black, `sparkle/415` static/black, most of the old sparkle
suksma block strobing) -- all replaced.

**Profanity / name-taste drops** (filter: standard profanity list incl. leetspeak, plus
manual calls during the eye pass). 180 corpus-wide; v1 entries hit:
- geometric/suksma - naked gun one forty-fourth and one quarter reich
- hypnotic/MegalomaGreg - Ambitions [Flexi's mix 33 highest grade pixel fucker] [...]
- particles/fewgasm drugged by kenyans nz+ [...]
- reaction/shifter - spincycle(remix) [...] electroplasmic pissbowel roam3-
- particles/skipper skipper kiss me hard [...] ("a rip in mommy's underwear")
- sparkle/fleekus flokus - ap3 roam2 as fuck would have it
Manual eye-pass name kills despite good visuals: `reaction/buxom xuxum sluxtxphuxnx`
(scrambled profanity), `drawing/flexi - identity-killing petting - colon gonad type26`,
`drawing/suksma - coal drapes - lice infested spleen` / `- sperm train`,
`supernova/suksma - delicious carnal amorality`, `supernova/martin - dont drink and drive
(police mix)` (v1 entry, cut).

**Names kept but worth a veto-pass look** (visuals are strong, names display in UI):
`sparkle/drugsincombat - reactive molecule v-05c`, `drawing/suksma - ed geining hateops -
damniour bionicks nz` (v1 carryover), `reaction/LuxXx - Do Drive and Drug` (v1 carryover),
`dancer/fiShbRaiN - psychotic meltdown`.

**Family-cap judgment calls:** kept two visually-distinct members where a family produced
genuinely different renders (Stonecraft: fire-phoenix `dark tides mix_2` + chrome `martin's
metallics`; crystal palace branches: schizotoxin rosettes / serge star003 / martin nz+;
emotive dissonance: metallic swirls + rib tunnels; wild-iris-bloom pair in sparkle). Single
Star Forge (v8c) from eight scoring variants; single Lasershow, single Royal-Mashup per vibe
except reaction/supernova where the (157)/(341) bases are unrelated renders.

## Signature vibe

7 gen-5 heroes (each hand-gated: zero preset stderr, zero sanity flags, scores 84.8-100 per
`scripts/gen5-heroes/*-report.md`) + 20 curated masters chosen across vibes for back-to-back
contrast (palette / structure / energy alternation so the 45s dwell never shows two similar
presets in a row). Order in `signature_vibe.txt`; heroes sit at slots 1, 4, 8, 12, 16, 20, 24.
Non-hero signature entries duplicate presets that also live in their home vibes -- the packing
step must copy those .milk files under `signature/` (or the loader can alias them); the 7
`SpinViz - *` heroes ship as new files from `scripts/gen5-heroes/`.

## Verification

- Every non-hero finalist: status `OK` in `results.tsv` (exact projectM 4.1 sweep build,
  zero stderr) and free of static/black/blown/strobe flags (ambient/ink `static` excepted,
  calm-by-design). Checked programmatically after final assembly: zero problems.
- Heroes: not in the sweep corpus; verified via their own gate-v3 runs (same harness, device,
  audio profile) -- see per-hero reports.
- Soft flags present in the final set (allowed, cosmetic): a few `dim`/`bright`/`fading`.

## Method notes

- Contact sheets: 6 frames (299/599/899/1199/1499/1799 = warm-up end, 4x music, tail silence)
  montaged 3x2 at 480x270/tile.
- Vision stage: LiteLLM `vision` route (gpu-rig vLLM), max_tokens 2000 (thinking model), JSON
  verdict {keep/maybe/kill, look, palette, family_safe, structure}; 2-way parallel; spot-check
  agreed with the model's kills. Verdicts biased generous on "keep" -- the human pass killed
  ~40% of vision-keeps, mostly for static-looking frames, mud, blowouts, or family dupes the
  fuzzy dedupe couldn't see.
- Eye pass: every keep/maybe strip viewed (labeled 3-up stacks), plus a full kill-rescue pass
  for drawing (1 rescue: `AdamFX - WitchCraft Infectio`).
- Scratch artifacts (candidates.tsv, vision_results.jsonl, final_selection.json, strips) in the
  session scratchpad; regenerate from the sweep if ever needed.
