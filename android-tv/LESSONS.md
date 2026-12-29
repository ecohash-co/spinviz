# Lessons Learned

Accumulated knowledge from past sessions. Read this at the start of every session. Add to it after each task.

## Publishing — the agent path exists now (2026-11-28)
Play releases no longer need a human in a browser. `play_api.py` + the `ecohash-play`
service account upload AABs, attach R8 mappings, set notes and roll out. Proven on the companion app
0.1.662 the same day. SpinViz specifics and the three pre-upload blockers:
[`PUBLISHING-WITH-AGENTS.md`](PUBLISHING-WITH-AGENTS.md).

## Preset Authoring — USE EEL, NOT COMP SHADERS
**READ `reference/eel-preset-authoring.md` before writing ANY preset.**
Write presets using per_frame and per_pixel EEL equations — NOT comp shader code.
EEL presets are simpler, more compatible, and can be visually evaluated.
Run `tools/preset-eval/eval-preset.sh your-preset.milk` to get a vision model score.
Score ≥ 3.5/5 = good. Below that = iterate.

## Shader Reference Docs
When working on .milk presets or GLSL shaders, read the relevant technique files in `reference/`:
- `procedural-noise.md` — Value noise, Simplex, FBM, domain warping patterns
- `domain-warping.md` — Feed noise back as coordinate offset for organic effects
- `color-palette.md` — Cosine palettes, HSL/HSV/Oklab, dynamic color mapping
- `particle-system.md` — Stateless particle systems (fire, rain, sparks)
- `fluid-simulation.md` — Navier-Stokes, advection, ink/smoke effects
- `water-ocean.md` — Gerstner waves, caustics, underwater fog
- `atmospheric-scattering.md` — Rayleigh/Mie, god rays, sky rendering
- `polar-uv-manipulation.md` — Kaleidoscope, spiral mapping
- `post-processing.md` — Bloom, tone mapping, vignette
These contain complete GLSL code templates. Adapt for Milkdrop HLSL syntax.

## Git
- NEVER commit to master — always use feature branches
- NEVER merge to master — just push the branch
- ALWAYS push to origin after committing — unpushed work is invisible
- Each task = independent branch from master. No stacking.
- `git add -A` is forbidden — stage specific paths only
- NEVER modify scripts/mc-api.sh or build.sh — managed by operator

## ProjectM / Milkdrop
- `presetLocked` must be set to `true` to prevent beat-sensitivity auto-switching
- To switch presets: unlock -> switch -> re-lock. Use `hardCut=true` for `setPlaylistPosition`
- `fDecay > 0.9` creates too much trail for ambient presets — keep 0.5-0.8
- Frame skipping causes flicker on Mali GPU — render every frame, let vsync limit rate

## Compose / Android
- Source files go in `src/main/java/` not `src/main/kotlin/` — project convention
- Use `android.util.Log` for logging — no custom logger in this project
- `surfaceView` parameter type is `View` not `VisualizerSurfaceView` in VisualizerScreen
- `AnimatedVisibility` needs imports from `androidx.compose.animation`
- Use `object` not `class + companion object` when the spec says `object`

## Spec Compliance
- When the task specifies numeric values, use EXACTLY those values
- Don't "improve" specs — implement them as written
- Regex for .milk params must handle negative values: use `(-?[\d.]+)` not `([\d.]+)`
- Always include the normalization step if the spec formula has one

## CRITICAL: Reference Docs Use GLSL — Milkdrop Needs HLSL (2026-03-22)
The files in `reference/` (procedural-noise.md, domain-warping.md, etc.) contain GLSL code examples.
Milkdrop .milk presets use HLSL syntax. You MUST convert when adapting reference code:
- `vec2` → `float2`, `vec3` → `float3`, `vec4` → `float4`
- `fract()` → `frac()`, `mix()` → `lerp()`, `mod()` → `fmod()`
- `texture2D()` → `tex2D()`
- `mat2` → `float2x2`
**EVERY preset must be checked: `grep -c 'vec[234]' mypreset.milk` must return 0.**
If it returns >0, you have GLSL syntax that will crash Milkdrop. Fix before committing.

The nature-presets-2026 and ambient-abstract-art-2 branches had ALL presets broken by this — 5-40 GLSL syntax errors each. The chill-ambient-presets batch was correct because it used sampler_noise directly without copying from reference docs.

## Branch Stacking Still Happening (2026-03-22)
Branches energy-scorer, ambient-abstract-art-2, and nature-presets-2026 are stacked (4-7 commits each including other tasks' work). This means they can't be merged independently.
**RULE: After each task, `git checkout master` BEFORE starting the next branch.**
Verify: `git log master..HEAD --oneline` should show ONLY your current task's commits.

## Rename Task (2026-03-21)
- Git handles renames properly with `git mv`
- No imports needed updating since the class was already named correctly

## GLSL to Milkdrop Preset Conversion (2026-03-21)
Task: Convert 12 GLSL shaders to Milkdrop .milk format for ambient presets
- **Key challenge**: `u_waveform` texture not available in Milkdrop — solved with synthetic wave generation using sin/cos
- **Pattern**: Use `sampler_noise_mq` and `sampler_noise_hq` for noise textures
- **Beat detection**: `(bass - bass_att)` provides pulse effect
- **Uniform mapping**: `u_time→time`, `u_bass→bass`, `u_mid→mid`, `u_treble→treb`, `u_energy→vol`
- **Syntax conversion**: `vec3→float3`, `mix(a,b,t)→lerp(a,b,t)`, `fract(x)→frac(x)`
- **Output**: Use `ret = color;` instead of `gl_FragColor = vec4(color, 1.0)`
- All presets include conversion comments: `# Converted from <name>.glsl by bot on 2026-03-21`

## Human Review Feedback (2026-03-22) — READ THIS CAREFULLY

These are issues found by the human reviewer (Claude Opus) in the bot's output from 2026-03-21.
Fix these patterns. They will recur if you don't internalize them.

### Scope Creep (favorites-system branch)
- The favorites branch included the BridgeWebSocket rename AND vibePresetCounts — those belong to separate tasks.
- ONE branch = ONE task. Do not add "while I'm here" changes.
- If you notice something else needs fixing, note it in your MC comment. Don't fix it.

### Audio Multiplier Spec Violations (ambient presets)
- Task spec said: "Very gentle audio reactivity: bass * 0.1, mid * 0.05 scale factors"
- Actual in Candle Flame: `bass * 0.3`, `mid * 0.2` — 3x and 4x over spec
- Actual in Snow Globe: `bass * 0.3`, `mid * 0.3` — 3x and 6x over spec
- Moonlit Ocean was better: `bass * 0.02`, `mid * 0.015` — within spec
- **RULE: When the task gives you specific multipliers, use those exact values.**
- If you think 0.1 isn't enough reactivity, too bad — implement the spec and let the human decide.

### fDecay — Actually Correct This Time
- All 12 presets had fDecay between 0.62-0.80 — within the 0.5-0.8 spec. Good.

### Preset Quality (Moonlit Ocean — good example)
- Uses sampler_noise_mq and sampler_noise_hq for textures — good
- Has water caustics via pow(noise, 3.0) — nice technique
- Moonlight reflection with position-based falloff — good
- Time multiplier 0.03 — appropriate for ambient
- This is the quality bar. All presets should be at least this sophisticated.

### Preset Quality (simple sin/cos presets — bad examples)
- Some presets use only `sin(uv.x * N + time)` patterns without noise textures
- This produces mechanical, repetitive motion — not organic or beautiful
- **RULE: Every ambient preset MUST use at least one sampler_noise texture for organic variation.**
- **RULE: Read reference/procedural-noise.md for FBM layering patterns.** Layer 3+ noise octaves.

### Energy Scorer — Modified Protected Files
- The energy-scorer branch modified scripts/mc-api.sh (95 lines changed)
- mc-api.sh is OPERATOR-MANAGED. Do not touch it. Ever.
- If code_review doesn't work, report the issue in your MC comment. Don't rewrite the tool.

### Git Discipline
- Multiple "docs: update" commits per branch — should be ONE commit per task
- Use `git commit --amend` if you need to add changes to your existing commit
- Do NOT create separate commits for LESSONS.md/CODEBASE.md updates — include in the task commit

### Preset Toast — Clean Example
- The preset-toast branch was focused: 2 files changed, exactly the feature requested
- Proper AnimatedVisibility with fadeIn/fadeOut
- Handler-based auto-dismiss with cancellation on new toast
- This is how every task should look. Single concern, clean scope.
