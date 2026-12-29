# Snow Globe — honest assessment and salvage plan

**2026-11-21.** Written after the maintainer said "snow globe is terrible… seems like we
are making it worse… might need to just scrap this one."

He is right, and the history bears it out. This note records what actually
happened, what is measurably wrong, and what it would take to fix it properly.

## Score history — it peaked weeks ago

| build | score | what changed |
|---|---|---|
| original (pre-review) | 60.4 | first working version |
| lens-monotonic fix | 62.5 | fixed a fold-back bug Kimi found |
| emissive-preserving tonemap | **74.5** | the best this scene ever scored |
| lit material model + diorama | 72.8 | flats → lit surfaces |
| + glass optics | 67.6 | dimmed the interior; partially recovered |
| + screen-space snow | 74.5 | recovered |
| audio-scale removal (unison fix) | 61.6 | **removed motion the scorer rewarded** |
| village zoom, camera, dressing | 62.8 | current |

**The 74.5 high was a better-looking-but-wrong scene.** It scored well partly
because the snow's position was driven by bass, which produced motion energy the
scorer likes and the eye reads as "the whole field jumping". Removing that —
which was the right call for the product — cost ~13 points and the score never
came back.

That is the core lesson: **the scorer and the eye diverged on this scene, and I
kept optimising the scorer.** Every subsequent "improvement" was verified by a
number that no longer correlated with whether it looked good.

## What is measurably wrong (not opinion)

1. **Buildings were pinned to the top of the ball.** Caught by measuring dark
   pixel rows: they sat at 18–38 % down the globe. Root cause: `cottage()`
   expects a LOCAL offset, but the zoom helper returned an ABSOLUTE
   coordinate, so `step(0.0, q.y)` tested against the *globe's* centre instead
   of the building's base. Fixed (now 48–72 %), but this bug existed for
   several rounds while I "verified" it with vision-model descriptions that
   could not be trusted at 720p.

2. **The lens bends straight lines.** For a horizontal building base the lens
   map produces a slope of −0.171 on the left half and +0.084 on the right: the
   line is visibly **bent**. That is "greatly warped", and it is geometry, not
   taste. Softening the lens (k 0.923 → 0.26) reduced the bend by 65 % but cost
   motion and dropped the score to 55.3 with a `static` flag, so it was
   reverted. **This is the fundamental tension: the lens that makes the ball
   read as glass is the same lens that makes the architecture look wrong.**

3. **Snow still reads as a conveyor belt.** Per-flake bob amplitude was raised
   from 0.05 to 0.24–0.54 cells and the per-column motion is now measurably
   uncorrelated (spread 0.1–0.5 px between columns), but the underlying lattice
   still scrolls as one, and at a glance the eye still sees a moving sheet.
   A stateless single-pass shader cannot give every flake an independent
   trajectory without either wrapping a phase (which teleports) or a state
   buffer.

4. **Snow covers the architecture.** Three snow layers composite after the
   village, so flakes fall *in front of* everything, including roofs. Real
   globes settle snow ON surfaces. Doing that properly needs depth, i.e. state.

## Why more iteration in this pipeline will not fix it

Points 2–4 are all the same limitation: **Pipeline 1 is stateless, single-pass,
no depth, no feedback.** Every reviewer said the same thing — GLM: "the failure
is craft, not the constraint set"; Kimi: "adding more noise, more flakes, or
more reactive glints will make it busier, not better". Both were right about the
village, and the village *was* substantially improved. But the three remaining
failures need:

- **depth ordering** (snow behind/in front of buildings, settling on roofs),
- **per-flake state** (independent trajectories over time),
- **refraction that respects geometry** (bend the glass, not the houses).

None of those are available in one stateless fragment shader.

## Three real options

### A. Scrap it (defensible)
It has consumed far more effort than the other scenes combined and is still the
weakest. Removing it costs nothing except one less Ambient entry. **If the goal
is a shippable holiday set, this is the rational choice.**

### B. Rebuild it as a Pipeline 2 preset (recommended if it stays)
The `.milk` pipeline has `sampler_main` — a real previous-frame buffer. That
buys:
- per-flake advection and settling (particles that actually accumulate),
- snow that can be occluded by architecture via a depth-ish mask,
- an evolving, non-repeating interior (the "generative" feel the maintainer wanted).

Cost: the full gate protocol, EEL's restrictions, and authoring on tvOS first.
Roughly the effort of the other three scenes combined, but it would be genuinely
better rather than incrementally less-bad.

### C. Keep it as-is and cut the dressing
Accept a simple, stylised snow globe: clean glass, a lit village, gentle snow,
no pretence of optical realism. Set `VILLAGE_ZOOM` modestly, drop the lens
distortion question by flattening the map, and stop trying to make it
photographic. Lower ceiling, ~1 hour, honest about what it is.

## Recommendation

**Ship the currently-built version (62.8) for this holiday season, and plan
option B for next year.** It is not embarrassing — it reads as a snow globe —
but it will not get materially better in Pipeline 1, and I should stop spending
on it. The candles and the aurora sleigh are the better scenes; both were
improved today and both are genuinely good now.

## Process lessons worth keeping

1. **The scorer stopped predicting quality on this scene** once the audio-driven
   position hack was removed. Verify with the eye at ship scale, not with the
   number.
2. **Vision-model descriptions at 720p are unreliable** and led me to three
   wrong conclusions in a row. Measure pixels instead: dark-pixel row
   distribution, per-column motion spread, base-line slope.
3. **A coordinate contract in a comment is not a contract.** `cottage()`
   assumed a local offset; the caller supplied an absolute position; nothing
   caught it for several rounds. Functions that take a coordinate should state
   the frame in the signature.
