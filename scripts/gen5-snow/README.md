# Snow Globe particle engine (ES 3.0 multipass)

**Status: prototype, proven on the rig.** Not yet ported to either platform host.

This is a **third capability class** in SpinViz, alongside the stateless
Pipeline-1 GLSL scenes and the Aurora fluid engine. It exists because Snow Globe
had three defects that no amount of Pipeline-1 tuning could fix:

| defect | why Pipeline 1 cannot fix it | fixed here by |
|---|---|---|
| flakes move as one field | every flake's position is a pure function of `u_time` and its hash; giving one a different *history* needs either a wrapped phase (teleports) or a buffer | `snow_spawn.frag` stores per-particle position **and velocity** |
| snow never settles | settling depends on where a flake has been | precedent for a `cover` accumulation texture (next pass) |
| snow draws in front of roofs | no depth buffer, no previous frame; all flake layers must composite after the village | depth-tested draw order in `snow_render.frag` |

## Pass graph — three passes, not twelve

The fluid engine needs 8 of its 12 passes just for incompressible flow (curl,
vorticity confinement, divergence, Jacobi pressure, gradient subtract). A snow
globe needs none of that.

```
SPAWN    integrate particle state    RGBA32F/16F ping-pong, 64²–128²
RENDER   backdrop -> far particles -> village -> near particles -> glass
```

Particle state is `xy = position (UV)`, `zw = velocity (UV/s)`. The motion field
is the **curl of a stream function**, so it is divergence-free by construction:
neighbouring flakes separate instead of translating together. That is the
mathematical difference between "snow" and "a conveyor belt".

Audio drives **forces over dt** (gust strength, beat impulse), never a phase, so
a change in the music can never teleport the field — the defect that cost the
GLSL version ~13 points and three rounds of misdiagnosis.

## Rig

```bash
g++ -O2 -o snow_gate harness/snow_gate.cpp -lEGL -lGLESv2 -lm
./snow_gate --frames 1800 --fps 30 --wav ~/rig-work/profile3.wav \
            --stats out/s.tsv --dump out --dump-every 150 --pcount 64
```

Stats TSV uses the same columns as `glsl_gate` / `preset_gate`, so
`score_reactivity.py` works unchanged.

**Format rung:** float, then half-float. **RGBA8 is a declared no-go** — 8-bit
particle positions quantise to ~4 px of jitter at 1080p. If a GPU offers no
float renderable, this engine does not ship there and the catalog hides the row
(the existing fallback path already handles it).

## First result (2026-11-21)

300 frames at 640×360, `pcount 64`, `pidgin profile3.wav`:

- Tree, two cottages with lit windows, chapel spire and falling snow all present
  on the **first working run** — geometry that took the GLSL version eight
  rounds to get right.
- Per-column flake drift between frames measured at **0, 52, 8, 0 px** —
  independent motion, which is what the GLSL version could never achieve.

## Second result (same day, after the Venice review + two subagents)

The engine now renders a complete snow globe:

- **Sprite particles** — a vertex-per-particle draw. The first version looped
  64x64 in the fragment shader twice = 8192 texel reads/pixel, 7.55 G/frame at
  720p; that cannot run on a Mali-G52. 600 rig frames now take 2.2 s.
- **Lit village** — analytic normals (half-cylinder walls, two distinct roof
  planes, leaning boughs), one cool key + sky ambient. Roof slopes measure
  93 vs 143, so the two planes are visibly different.
- **Window light transport** — light is collected into a separate `glow` term
  and added over the WHOLE pixel, so halos spill onto walls and snow. Adding it
  inside the coverage mix confines it to the pane and the glow vanishes.
- **Pedestal** — analytic profile of revolution with the normal from the
  profile slope; brass collar shares the glass studio env.
- **Glass** — Schlick Fresnel (x^5 by multiplication), studio env reflection,
  screen-space refraction growing toward the rim so the centre stays sharp.
- **Settled snow** (`snow_cover.frag`) — a ping-pong R16F accumulation pass.
  Deposits where particles have landed AND the surface is up-facing; decays on
  a ~45 s constant so a long session does not become a white plate. Verified
  accumulating on both roofs and ground.

Rig verdict from an independent review of the render: **7/10**, up from the
Pipeline-1 version's "rudimentary / programmable clip-art".

Still to do: port to the platform hosts (a `VisualizerRenderer` each), tune the
tier table, and gate on a real BRAVIA + Apple TV.

## What shipping this requires

1. `cover` accumulation pass (settled snow on roofs and ground).
2. Glass pass (Fresnel + studio reflection), applied to the composite so the
   interior is never warped — the "greatly warped houses" defect.
3. Android host: a `VisualizerRenderer` implementation alongside
   `FluidVisualizerRenderer`, plus a catalog row. Note both existing hosts
   hardcode their pass graph, so this is a new small renderer, not a material.
4. Platform gate on the BRAVIA at 720p/30 and tvOS at 4K/60.


## Third result — the two agents' work, merged and verified

Both subagents delivered and their commits landed on top of mine cleanly.

**CoverPass** rewritten (208 lines) with a much better gate than my version:
inverts the shared grade, un-mixes the cover to kill a snow→brighter→more-snow
feedback loop, applies a local-min filter for frame coherence (flakes are
additive so they can only brighten, hence a min recovers the true surface), and
clamps to a diorama band derived from the globe uniforms. Measured admission:
ground 0.92–1.00, roof caps 0.17–0.23, **walls 0.00**, sky 0.00.

**BaseAndGlass** added the turned pedestal (normal from the profile's own slope,
brass sharing the glass studio env, measured collar specular peak 187) and
proper glass (Schlick with `om^5` by multiplication, refraction 0 at the centre
growing to a hard-clamped 2% at the rim).

### Two bugs found by measuring after the merge

1. **The glass rim was being multiplied to nothing.** The globe mask faded over
   the outer 3.5% of the radius — exactly where all the Fresnel energy lives.
   Narrowed to a hairline AA band.
2. **The rim then survived the mask but not the tonemap.** A 0.27 addition
   measured as +13 luminance levels. Pushed to 2.2×/3.0×; the radial profile
   across the outer half went from a 17-level rise to **62**.

### One caveat the CoverPass agent flagged, and it was right

It warned that its gate was tuned against the *un*brightened glass, and that
`LUM_LO/LUM_HI` and the band edges would need re-measuring if the render pass
were retuned. I had already tripled the rim by then. Verified: settling still
works (roof luminance moves 102→112 across a run), but the ground reads flat at
135 because it already renders near-white — extra cover cannot raise luminance
there, only whiten roofs. Added a slight cool tint to settled snow so depth
still reads on the ground.

**Current state: 7/10 by repeated independent review**, consistent across four
assessments. Weakest remaining: the village has no light spill onto the settled
snow, so it reads as a printed diorama rather than a lit miniature.


## Ported to Android (vc377) — and what the device taught us

The engine now runs on the Android TV surface as a third rendering class
(`ENGINE_SNOW` in the catalog), with `SnowRenderer` / `SnowSurfaceView` /
`SnowTier` / `SnowVisualizerRenderer` in `visualizer-core`. It self-hides on a
GPU with no float-renderable target and the host falls back to the classic GLSL
row, exactly like the fluid engine's material failure path.

### The device compiler is stricter than the rig

The first deploy selected the snow row, picked `android_low` (64 particles,
720p) and then failed to compile:

```
E SnowRenderer: compile snow_sprite.vert failed:
  0:23: L0001: Storage qualifier not allowed in GLSL ES version 100
```

The rig (desktop NVIDIA ES 3.2) accepted `const vec2 CORNER[6] = vec2[6](...)`.
Mali does not — array constructors are not ES 3.00. Replaced with a
`cornerOf(int)` if-chain, which costs nothing.

**Lesson for the tvOS port and any future shader work: validate with
`glslangValidator` using the host's exact prepend, not just by running the rig.**
The rig's leniency hid a shader that could never have shipped. All five snow
passes now pass strict ES 3.00 validation.

### Golden vectors must be regenerated after a params change

Changing `features.centroid_f_lo/hi` (the Holly Berry colour-range fix) altered
the canonical conductor's output, so `FluidConductorGoldenTest` failed with a
`params_hash` mismatch. Correct response: re-run `tools/gen_vectors.sh`, which
regenerates BOTH schemas — `params/test_vectors.json` (Kotlin, has `dt`/`vectors`)
and root `test_vectors.json` (Swift, has `traces`). **They are not
interchangeable**; copying one over the other produces
`JSONObject["dt"] not found`, which I did once and had to undo.

All 111 visualizer-core tests pass.
