// gen_vectors_kt.cpp — golden conductor-trace generator (design §6.1/§7.1),
// params/test_vectors.json schema.
//
// Runs the CANONICAL C++ conductor (harness/fluid_conductor.h — the exact
// implementation the gpu-rig rig scores) over a set of synthetic feature traces
// and records the SplatCommand streams + frame drives as
// params/test_vectors.json. The Kotlin port (FluidConductor.kt) must
// reproduce these outputs: splat counts and palette indices exactly, floats
// within 2e-3 (the port uses the platform's float transcendentals; the RNG
// is bit-exact). Consumed by FluidConductorGoldenTest.kt.
//
// NOTE: this is one of TWO golden generators, differing only in output
// schema — see tools/gen_vectors.cpp, which emits the test_vectors.json
// schema replayed by the Swift port (FluidConductorTests). Both read the
// SAME conductor header, so the two goldens can never describe different
// animals; both embed the params sha1 so a stale pair is visible.
//
// Build/run: tools/gen_vectors.sh   (re-run after ANY conductor change)
#include <cstdio>
#include <cstdlib>
#include <cstring>
#include <cstdint>
#include <cmath>
#include <string>
#include <vector>

#include "../harness/fluid_conductor.h"

struct TraceSpec {
    const char* name;
    int walkers;
    int arms;
    bool low;
    int frames;
    int splat_every; // record full splat lists every N frames (1 = all)
};

static Features features_for(const char* name, int f, float dt)
{
    (void)dt;
    float t = f / 30.0f;
    Features feat = {};
    if (!strcmp(name, "silence")) {
        // All-zero features with a beat train that MUST be suppressed once
        // the calm profile engages (pulses off in silence).
        feat.cent = 0.3f;
        feat.beatEdge = (f % 15) == 0;
        return feat;
    }
    if (!strcmp(name, "beat_train")) {
        // Beats every 4 frames (133 ms) — faster than the 250 ms refractory.
        feat.nE = 0.5f; feat.nB = 0.6f; feat.nM = 0.4f; feat.nT = 0.3f;
        feat.nS = 0.3f; feat.nP = 0.4f; feat.cent = 0.5f; feat.nFlux = 1.0f;
        feat.beatEdge = (f % 4) == 0;
        return feat;
    }
    if (!strcmp(name, "burst")) {
        // Flux spikes at f=60, f=90 (inside the 4 s refractory of the first)
        // and f=300 (8 s later — fires again).
        feat.nE = 0.7f; feat.nB = 0.5f; feat.nM = 0.4f; feat.nT = 0.3f;
        feat.nS = 0.4f; feat.nP = 0.4f; feat.cent = 0.45f;
        feat.nFlux = (f == 60 || f == 90 || f == 300) ? 3.0f : 1.0f;
        feat.beatEdge = false;
        return feat;
    }
    if (!strcmp(name, "section")) {
        // Sustained-loudness step at f=1400 (46.7 s — past the 45 s
        // refractory that runs from t=0) -> palette rotation + crossfade.
        feat.nE = 0.4f; feat.nB = 0.4f; feat.nM = 0.35f; feat.nT = 0.3f;
        feat.nS = (f < 1400) ? 0.15f : 0.55f;
        feat.nP = 0.4f; feat.cent = 0.5f; feat.nFlux = 1.0f;
        feat.beatEdge = false;
        return feat;
    }
    // "music": gently varying multi-band drive, beat every 15 frames.
    feat.nE = 0.3f + 0.25f * sinf(0.7f * t);
    feat.nB = 0.4f + 0.3f * sinf(1.3f * t + 1.0f);
    feat.nM = 0.35f + 0.25f * sinf(0.9f * t + 2.0f);
    feat.nT = 0.3f;
    feat.nS = 0.3f + 0.1f * sinf(0.15f * t);
    feat.nP = 0.4f;
    feat.cent = 0.5f + 0.3f * sinf(0.23f * t);
    feat.nFlux = 1.0f;
    feat.beatEdge = (f % 15) == 0;
    return feat;
}

static const char* trace_kind(const char* vec_name)
{
    if (strstr(vec_name, "silence")) return "silence";
    if (strstr(vec_name, "beat_train")) return "beat_train";
    if (strstr(vec_name, "burst")) return "burst";
    if (strstr(vec_name, "section")) return "section";
    return "music";
}

int main(int argc, char** argv)
{
    const char* out_path = argc > 1 ? argv[1] : "../params/test_vectors.json";
    const float dt = 1.0f / 30.0f;
    const float aspect = 16.0f / 9.0f;
    const unsigned seed = 1;

    const TraceSpec specs[] = {
        { "music_rig",      3, FP::pulse_arms,     false, 300,  1 },
        { "music_low",      2, FP::pulse_arms_low, true,  300,  1 },
        { "silence_rig",    3, FP::pulse_arms,     false, 240,  1 },
        { "beat_train_rig", 3, FP::pulse_arms,     false, 120,  1 },
        { "burst_rig",      3, FP::pulse_arms,     false, 400,  4 },
        { "burst_low",      2, FP::pulse_arms_low, true,  400,  4 },
        { "section_rig",    3, FP::pulse_arms,     false, 1800, 60 },
    };

    FILE* fp = fopen(out_path, "w");
    if (!fp) { fprintf(stderr, "cannot open %s\n", out_path); return 1; }

    fprintf(fp, "{\n  \"params_hash\": \"%s\",\n  \"dt\": %.9g,\n  \"aspect\": %.9g,\n"
                "  \"seed\": %u,\n  \"fps\": 30,\n  \"vectors\": [\n",
            FLUID_PARAMS_HASH, dt, aspect, seed);

    for (size_t si = 0; si < sizeof(specs) / sizeof(specs[0]); ++si) {
        const TraceSpec& sp = specs[si];
        Conductor c(seed, sp.walkers, sp.arms, sp.low, aspect, 30);
        std::vector<SplatCmd> out;
        FrameDrives drives = { 0, 0, 0 };

        fprintf(fp, "    {\n      \"name\": \"%s\",\n      \"walkers\": %d,\n"
                    "      \"arms\": %d,\n      \"low\": %s,\n      \"frames\": [\n",
                sp.name, sp.walkers, sp.arms, sp.low ? "true" : "false");
        for (int f = 0; f < sp.frames; ++f) {
            Features feat = features_for(trace_kind(sp.name), f, dt);
            double sim_time = (double)f / 30.0;
            c.frame(feat, dt, sim_time, out, &drives);

            fprintf(fp, "        {\"i\":%d,\"in\":[%.9g,%.9g,%.9g,%.9g,%.9g,%.9g,%.9g,%.9g,%d],"
                        "\"n\":%zu,\"curl\":%.9g,\"vd\":%.9g,\"dd\":%.9g,\"pi\":%d,\"pf\":%.9g",
                    f, feat.nE, feat.nB, feat.nM, feat.nT, feat.nS, feat.nP,
                    feat.cent, feat.nFlux, feat.beatEdge ? 1 : 0,
                    out.size(), drives.curl, drives.velDiss, drives.dyeDiss,
                    c.palIndex, c.palFade);
            bool dump_splats = (f % sp.splat_every) == 0 ||
                               out.size() != (size_t)sp.walkers;
            if (dump_splats) {
                fprintf(fp, ",\"s\":[");
                for (size_t k = 0; k < out.size(); ++k) {
                    const SplatCmd& s = out[k];
                    fprintf(fp, "%s[%.9g,%.9g,%.9g,%.9g,%.9g,%.9g,%.9g,%.9g]",
                            k ? "," : "", s.x, s.y, s.dx, s.dy, s.r, s.g, s.b,
                            s.radiusScale);
                }
                fprintf(fp, "]");
            }
            fprintf(fp, "}%s\n", f + 1 < sp.frames ? "," : "");
        }
        fprintf(fp, "      ]\n    }%s\n",
                si + 1 < sizeof(specs) / sizeof(specs[0]) ? "," : "");
    }
    fprintf(fp, "  ]\n}\n");
    fclose(fp);
    fprintf(stderr, "wrote %s (params %s)\n", out_path, FLUID_PARAMS_HASH);
    return 0;
}
