// fluid_common.glsl — Aurora Drift fluid engine, shared prelude.
//
// Every host (Android FluidRenderer, tvOS FluidGLView, gpu-rig fluid_gate)
// loads each pass file raw and prepends EXACTLY:
//     "#version 300 es\nprecision highp float;\n" + this file
// to both the vertex and the fragment stage. Keep this file stage-neutral:
// precision statements, macros and plain functions only — no in/out/uniform
// declarations (each pass file declares its own interface).
//
// Written clean-room from the published math: Stam, "Stable Fluids"
// (SIGGRAPH 1999); Harris, GPU Gems ch. 38; Fedkiw/Stam/Jensen vorticity
// confinement. See scripts/gen5-fluid/README.md for provenance notes.

precision highp int;
precision highp sampler2D;

// ---------------------------------------------------------------------------
// Texture-format rung 3 (RGBA8 packed fallback).
// The host defines FLUID_FMT_RGBA8 before the prelude when the context has
// no renderable half-float target. Velocity and scalar sim fields then live
// in normalized RGBA8:  enc = clamp(v / FLUID_PACK_RANGE, -0.5, 0.5) + 0.5.
// Design note: the design doc sketched (v/8 + 0.5); measured field
// velocities reach O(100..1000) grid-cells/s, so the shipped range is ±800
// (see report). Rungs 1/2 (half-float) compile these macros away.
// ---------------------------------------------------------------------------
#ifdef FLUID_FMT_RGBA8
#define FLUID_PACK_RANGE 1600.0
#define VEL_LOAD(s, uv)  ((texture((s), (uv)).xy - 0.5) * FLUID_PACK_RANGE)
#define VEL_STORE(v)     vec4(clamp((v) / FLUID_PACK_RANGE, -0.5, 0.5) + 0.5, 0.5, 1.0)
#define SCL_LOAD(s, uv)  ((texture((s), (uv)).x - 0.5) * FLUID_PACK_RANGE)
#define SCL_STORE(x)     vec4(clamp((x) / FLUID_PACK_RANGE, -0.5, 0.5) + 0.5, 0.5, 0.5, 1.0)
#else
#define VEL_LOAD(s, uv)  (texture((s), (uv)).xy)
#define VEL_STORE(v)     vec4((v), 0.0, 1.0)
#define SCL_LOAD(s, uv)  (texture((s), (uv)).x)
#define SCL_STORE(x)     vec4((x), 0.0, 0.0, 1.0)
#endif

// Screen-space hash for the display dither (integer-free, ES-safe).
float fluid_hash(vec2 p)
{
    return fract(sin(dot(p, vec2(127.1, 311.7))) * 43758.5453123);
}
