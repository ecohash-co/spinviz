// gen_vectors.cpp — golden conductor test-vector generator (design doc §6.1/§7.1).
//
// Runs the CANONICAL C++ conductor (harness/fluid_conductor.h — the exact
// implementation the gpu-rig rig scores) over deterministic synthetic feature
// traces and records every frame's inputs, FrameDrives and SplatCommands to
// test_vectors.json. Platform conductors (FluidConductor.swift / .kt) replay
// the recorded INPUTS and must reproduce the outputs within float tolerance —
// that file is the cross-platform contract that all conductors are the same
// animal.
//
// Build + run (from scripts/gen5-fluid/):
//   python3 tools/gen_params.py
//   g++ -O2 -I harness -o /tmp/gen_vectors tools/gen_vectors.cpp -lm
//   /tmp/gen_vectors > test_vectors.json
//
// Traces (design §7.1): music-like drive, silence, beat train, transient
// spikes (bursts), a slow-energy section change, and a LOW-tier variant
// (2 walkers / 8 arms / burst splitting). Inputs are synthesized with plain
// arithmetic + sinf so the trace is deterministic; the JSON records the
// actual float values, so replay does not depend on the synth formulas.
#include <cstdio>
#include <cmath>
#include <vector>

#include "fluid_conductor.h"

static float synth01(float t, float a, float b) // slow deterministic wobble in [0,1]
{
    return 0.5f + 0.5f * sinf(a * t + b);
}

static void emit_trace(const char* name, unsigned seed, int fps, int walkers,
                       int arms, bool low, float aspect, int frames,
                       void (*featFn)(int, float, Features*), bool* first_trace)
{
    Conductor c(seed, walkers, arms, low, aspect, fps);
    std::vector<SplatCmd> splats;
    FrameDrives d = {0, 0, 0};
    const float dt = 1.0f / (float)fps;

    if (!*first_trace) printf(",\n");
    *first_trace = false;
    printf("    {\"name\": \"%s\", \"seed\": %u, \"fps\": %d, \"walkers\": %d, "
           "\"arms\": %d, \"low\": %s, \"aspect\": %.9g, \"frames\": [\n",
           name, seed, fps, walkers, arms, low ? "true" : "false", aspect);
    for (int i = 0; i < frames; ++i) {
        Features f;
        featFn(i, dt, &f);
        double simTime = (double)i / fps;
        c.frame(f, dt, simTime, splats, &d);
        printf("      {\"in\": [%.9g,%.9g,%.9g,%.9g,%.9g,%.9g,%.9g,%.9g,%d], "
               "\"drives\": [%.9g,%.9g,%.9g], \"splats\": [",
               f.nE, f.nB, f.nM, f.nT, f.nS, f.nP, f.cent, f.nFlux,
               f.beatEdge ? 1 : 0, d.curl, d.velDiss, d.dyeDiss);
        for (size_t k = 0; k < splats.size(); ++k)
            printf("%s[%.9g,%.9g,%.9g,%.9g,%.9g,%.9g,%.9g,%.9g]",
                   k ? "," : "", splats[k].x, splats[k].y, splats[k].dx,
                   splats[k].dy, splats[k].r, splats[k].g, splats[k].b,
                   splats[k].radiusScale);
        printf("]}%s\n", i + 1 < frames ? "," : "");
    }
    printf("    ]}");
}

// ---- feature synths --------------------------------------------------------

static void music(int i, float dt, Features* f)
{
    float t = i * dt;
    f->nE = 0.25f + 0.45f * synth01(t, 0.9f, 0.0f);
    f->nB = 0.20f + 0.55f * synth01(t, 1.7f, 1.0f);
    f->nM = 0.30f + 0.40f * synth01(t, 1.3f, 2.0f);
    f->nT = 0.15f + 0.35f * synth01(t, 2.1f, 0.5f);
    f->nS = 0.30f + 0.20f * synth01(t, 0.11f, 0.3f);
    f->nP = 0.40f;
    f->cent = 0.35f + 0.30f * synth01(t, 0.23f, 1.2f);
    f->nFlux = 0.8f + 0.6f * synth01(t, 3.1f, 0.0f);
    f->beatEdge = false;
}

static void silence(int i, float dt, Features* f)
{
    // 2 s of quiet music, then true silence: exercises the calm-profile blend.
    float t = i * dt;
    bool live = t < 2.0f;
    f->nE = live ? 0.15f : 0.0f;
    f->nB = live ? 0.10f : 0.0f;
    f->nM = live ? 0.12f : 0.0f;
    f->nT = live ? 0.08f : 0.0f;
    f->nS = live ? 0.10f : 0.01f;
    f->nP = live ? 0.10f : 0.0f;
    f->cent = 0.30f;
    f->nFlux = live ? 0.6f : 0.1f;
    f->beatEdge = false;
}

static void beats(int i, float dt, Features* f)
{
    music(i, dt, f);
    // beat edge every 12 frames (≈2.5 Hz at 30 fps) — faster than the 250 ms
    // refractory, so the refractory logic is exercised, not just the pulses.
    f->beatEdge = (i % 12) == 0 && i > 0;
    f->nB = 0.6f + 0.3f * synth01(i * dt, 5.0f, 0.0f);
}

static void bursts(int i, float dt, Features* f)
{
    music(i, dt, f);
    // flux spikes every ~1.5 s while loud — gate is (nFlux>2.0 && nE>0.5),
    // refractory 4 s, so only some spikes fire.
    if ((i % 45) == 10) { f->nFlux = 3.0f; f->nE = 0.7f; }
}

static void section(int i, float dt, Features* f)
{
    music(i, dt, f);
    // slow-energy step at t=48 s (past the 45 s from-launch refractory and the
    // 8 s lag ring): |nS - lag8s| > 0.25 held → palette rotation.
    float t = i * dt;
    f->nS = t < 48.0f ? 0.20f : 0.65f;
}

int main()
{
    bool first = true;
    printf("{\n  \"params_hash\": \"%s\",\n  \"traces\": [\n", FLUID_PARAMS_HASH);
    const float ASPECT = 16.0f / 9.0f;
    emit_trace("music",   1, 30, 3, 12, false, ASPECT, 300, music,   &first);
    emit_trace("silence", 1, 30, 3, 12, false, ASPECT, 240, silence, &first);
    emit_trace("beats",   2, 30, 3, 12, false, ASPECT, 240, beats,   &first);
    emit_trace("bursts",  3, 30, 3, 12, false, ASPECT, 240, bursts,  &first);
    emit_trace("section", 1, 20, 3, 12, false, ASPECT, 1040, section, &first);
    emit_trace("low",     7, 30, 2,  8, true,  ASPECT, 240, bursts,  &first);
    printf("\n  ]\n}\n");
    return 0;
}
