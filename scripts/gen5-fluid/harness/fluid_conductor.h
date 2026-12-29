// fluid_conductor.h — the Aurora Drift conductor, extracted verbatim from
// fluid_gate.cpp so non-GL tools (tools/gen_vectors.cpp) can consume the
// EXACT same implementation the rig scores. fluid_gate.cpp #includes this.
//
// Pure host code: deterministic under a seeded RNG, no GL, no I/O.
// Mirrors FluidConductor.kt / FluidConductor.swift (design doc §3); the
// golden vectors generated from THIS file are the cross-platform contract.
#pragma once

#include <cmath>
#include <cstdint>
#include <vector>

// The material build compiles against materials/<id>/fluid_params.h; the
// indirection must match fluid_gate.cpp's or a material binary would silently
// link the CANONICAL table into the conductor (both headers are #pragma once,
// so whichever is included first wins).
#ifndef FLUID_PARAMS_HEADER
#define FLUID_PARAMS_HEADER "fluid_params.h"
#endif
#include FLUID_PARAMS_HEADER

static inline float clampf(float v, float lo, float hi) { return v < lo ? lo : (v > hi ? hi : v); }
static inline float mixf(float a, float b, float t) { return a + (b - a) * t; }

struct Rng {
    uint32_t s;
    explicit Rng(uint32_t seed) : s(seed ? seed : 0x9e3779b9u) {}
    float next()
    {
        s ^= s << 13; s ^= s >> 17; s ^= s << 5;
        return (float)(s >> 8) * (1.0f / 16777216.0f);
    }
};

struct SplatCmd {
    float x, y;          // UV
    float dx, dy;        // velocity add, sim-grid cells/s
    float r, g, b;       // dye add (already intensity-scaled)
    float radiusScale;   // multiplies FP::splat_radius
};

// buoy: density-proportional vertical body force passed to the vorticity
// pass (the smoke material's buoyancy hook; 0 = off = Aurora behavior).
struct FrameDrives { float curl, velDiss, dyeDiss, buoy; };

struct Features {
    float nE, nB, nM, nT, nS, nP;
    float cent, nFlux;
    bool beatEdge;
};

static void hsv2rgb(float h, float s, float v, float* r, float* g, float* b)
{
    h -= floorf(h);
    float x = h * 6.0f;
    int i = (int)x;
    float f = x - (float)i;
    float p = v * (1.0f - s), q = v * (1.0f - f * s), t = v * (1.0f - (1.0f - f) * s);
    switch (i % 6) {
        case 0: *r = v; *g = t; *b = p; break;
        case 1: *r = q; *g = v; *b = p; break;
        case 2: *r = p; *g = v; *b = t; break;
        case 3: *r = p; *g = q; *b = v; break;
        case 4: *r = t; *g = p; *b = v; break;
        default: *r = v; *g = p; *b = q; break;
    }
}

struct Conductor {
    struct Walker { float x, y, t, ph0, ph1, ph2, ph3, hueOff; };
    Walker walkers[3];
    int nWalkers, pulseArms;
    bool lowTier;
    float aspect; // drawable aspect (w/h)
    Rng rng;

    float leadX = 0.5f;
    // lastSection starts at 0 so the section refractory runs from launch:
    // the silence->music ramp at startup is not a musical section change.
    double lastPulse = -1e9, lastBurst = -1e9, lastSection = 0.0;
    float silenceTimer = 0, calm = 0;
    float tempEma = 0.35f;
    float v1Slow = 0;

    std::vector<float> slowRing;
    int ringPos = 0, ringFill = 0;
    float sectionHold = 0;
    int palIndex = 0, palPrev = 0;
    float palFade = 1.0f;

    std::vector<SplatCmd> pending; // overflow queue (splat caps)

    Conductor(uint32_t seed, int walkers_, int arms, bool low, float aspect_, int fps)
        : nWalkers(walkers_), pulseArms(arms), lowTier(low), aspect(aspect_), rng(seed)
    {
        slowRing.assign((size_t)(8 * fps), 0.0f);
        for (int i = 0; i < nWalkers; ++i) {
            Walker& w = walkers[i];
            w.t = rng.next() * 80.0f;
            w.ph0 = rng.next() * 6.2831853f;
            w.ph1 = rng.next() * 6.2831853f;
            w.ph2 = rng.next() * 6.2831853f;
            w.ph3 = rng.next() * 6.2831853f;
            w.hueOff = FP::walker_hue_spread * ((float)i - 0.5f * (float)(nWalkers - 1));
            pathPos(i, &w.x, &w.y);
        }
    }

    // Quasi-Lissajous drift: incommensurate sin/cos products, per-walker
    // frequency detune. Our own curve constants (design §3.3).
    void pathPos(int i, float* x, float* y) const
    {
        const Walker& w = walkers[i];
        float d = 1.0f + 0.13f * (float)i;
        float t = w.t;
        // Path window is a material hook: center/amplitude default to the
        // Aurora full-frame drift (0.5 / 0.42 / 0.38); the smoke material
        // parks its emitters low in the frame and lets buoyancy carry the
        // field upward.
        *x = FP::walker_x_center
           + FP::walker_x_amp * sinf(0.53f * d * t + w.ph0) * cosf(0.211f * d * t + w.ph1);
        *y = FP::walker_y_center
           + FP::walker_y_amp * cosf(0.437f * d * t + w.ph2) * sinf(0.293f * d * t + w.ph3);
    }

    void paletteWindow(float* h0, float* h1, float* sat) const
    {
        const FluidPalette& a = FP::palettes[palPrev];
        const FluidPalette& b = FP::palettes[palIndex];
        *h0 = mixf(a.h0, b.h0, palFade);
        *h1 = mixf(a.h1, b.h1, palFade);
        *sat = mixf(a.sat, b.sat, palFade);
    }

    void dyeColor(float u, float intensity, float* r, float* g, float* b) const
    {
        float h0, h1, sat;
        paletteWindow(&h0, &h1, &sat);
        // Material hook (default 0 = Aurora behavior): quantize the window
        // position into N discrete ink registers — "2-3 ink colors chosen by
        // spectral register, not a rainbow" (ink material contract).
        if (FP::hue_quantize > 0.5f) {
            float n = floorf(FP::hue_quantize + 0.5f);
            u = (floorf(clampf(u, 0.0f, 0.999f) * n) + 0.5f) / n;
        }
        float shift = clampf((tempEma - 0.35f) * 2.0f * FP::temp_drift,
                             -FP::temp_drift, FP::temp_drift);
        float uu = clampf(u, 0.0f, 1.0f);
        float h = h0 + (h1 - h0) * uu + shift;
        // Material hooks (both default 0 = Aurora behavior): ramp saturation
        // down toward the h0 end of the window (with hue_quantize this buys a
        // near-white register — every acrylic pour has titanium white in it)
        // and value down toward the h1 end, so marble's three paints read
        // ivory / pigment / deep vein.
        float satEff = sat * (1.0f - FP::hue_sat_ramp * (1.0f - uu));
        hsv2rgb(h, satEff, 1.0f - FP::hue_value_ramp * uu, r, g, b);
        *r *= intensity; *g *= intensity; *b *= intensity;
    }

    // Material hook (default emberMix 0 = Aurora behavior): blend the dye
    // toward a fixed ember tint. The smoke material uses this on beat pulses
    // and bursts so fresh-injected density reads as glowing embers that cool
    // into the monochrome mass as the dye advects and mixes.
    void dyeColorEmber(float u, float intensity, float emberMix,
                       float* r, float* g, float* b) const
    {
        dyeColor(u, intensity, r, g, b);
        if (emberMix > 0.0f) {
            float er, eg, eb;
            hsv2rgb(FP::ember_hue, FP::ember_sat, 1.0f, &er, &eg, &eb);
            *r = mixf(*r, er * intensity, emberMix);
            *g = mixf(*g, eg * intensity, emberMix);
            *b = mixf(*b, eb * intensity, emberMix);
        }
    }

    void frame(const Features& f, float dt, double simTime,
               std::vector<SplatCmd>& out, FrameDrives* drives)
    {
        out.clear();

        // ---- silence / calm profile (design §3.4) ------------------------
        if (f.nS < FP::silence_slow_gate) silenceTimer += dt; else silenceTimer = 0;
        float calmTarget = silenceTimer > FP::silence_delay ? 1.0f : 0.0f;
        calm += (calmTarget - calm) * clampf(dt / (FP::silence_blend / 3.0f), 0.0f, 1.0f);

        // ---- temperature drift + section detection -----------------------
        tempEma += (f.nS - tempEma) * clampf(dt / FP::temp_tau, 0.0f, 1.0f);
        int lagN = (int)slowRing.size();
        float lagged = slowRing[ringPos];
        slowRing[ringPos] = f.nS;
        ringPos = (ringPos + 1) % lagN;
        if (ringFill < lagN) ++ringFill;
        if (ringFill >= lagN && fabsf(f.nS - lagged) > FP::section_gate)
            sectionHold += dt;
        else
            sectionHold = 0;
        if (sectionHold > FP::section_hold && simTime - lastSection > FP::section_refractory) {
            lastSection = simTime;
            sectionHold = 0;
            palPrev = palIndex;
            palIndex = (palIndex + 1) % FP::palette_count;
            palFade = 0.0f;
        }
        palFade = clampf(palFade + dt / FP::palette_fade, 0.0f, 1.0f);

        // ---- drives ------------------------------------------------------
        // Velocity dissipation follows FAST energy (smoothstepped nEnergy)
        // so the field visibly settles within ~1 s of the music stopping;
        // dye dissipation follows the slower of nEnergy/nSlow so color
        // lingers through quiet passages. (Deviation from the doc's
        // pure-nSlow mapping — see report.)
        float t01 = clampf((f.nE - FP::vel_level_lo) / (FP::vel_level_hi - FP::vel_level_lo),
                           0.0f, 1.0f);
        float velLevel = t01 * t01 * (3.0f - 2.0f * t01);
        // Material hook (default 0.5 = Aurora behavior): how much nSlow is
        // allowed to hold dye dissipation up after the music stops. A medium
        // that SETS — poured acrylic — wants the pigment to stop dead the
        // moment the energy goes, so marble weights nSlow 0.
        float d01 = clampf((fmaxf(f.nE, FP::dye_level_slow_weight * f.nS) - 0.1f) / 0.25f,
                           0.0f, 1.0f);
        float dyeLevel = d01 * d01 * (3.0f - 2.0f * d01);
        drives->curl = mixf(mixf(FP::curl_min, FP::curl_max, f.nB), FP::calm_curl, calm);
        drives->velDiss = mixf(mixf(FP::vel_dissipation_calm, FP::vel_dissipation_loud, velLevel),
                               FP::vel_dissipation_calm, calm);
        drives->dyeDiss = mixf(mixf(FP::dye_dissipation_calm, FP::dye_dissipation_loud, dyeLevel),
                               FP::dye_dissipation_calm, calm);
        // Buoyancy rides bass (smoke material hook; all-zero = Aurora, off):
        // floor keeps a laminar rise alive between beats, bass billows it,
        // and the calm profile drops to slow thread-lift in silence.
        drives->buoy = mixf(FP::buoyancy_floor + (FP::buoyancy_bass - FP::buoyancy_floor) * f.nB,
                            FP::buoyancy_calm, calm);

        // ---- drag-paint: voice-walkers -----------------------------------
        // Material hook (default 0 = Aurora's nMid): walker_speed_slow_weight
        // shifts the fold-rate source toward sustained energy — geologic
        // materials fold with the arc of the track, not the arrangement.
        float melodic = mixf(f.nM, f.nS, FP::walker_speed_slow_weight);
        float speed = (FP::walker_speed_base + FP::walker_speed_music * melodic)
                    * mixf(1.0f, FP::calm_speed, calm);
        float forceScale = FP::splat_force
                         * (FP::walker_force_floor + FP::walker_force_music * f.nE)
                         * (1.0f + FP::walker_force_bass * f.nB)
                         * mixf(1.0f, FP::calm_speed, calm);
        float intensity = mixf(FP::walker_dye_floor + FP::walker_dye_music * f.nE
                               + FP::dye_bias_slow * f.nS,
                               FP::calm_intensity, calm);

        float centX = 0.15f + 0.7f * f.cent;
        leadX += (centX - leadX) * (1.0f - expf(-dt / FP::lead_spring_tau));

        float ySum = 0;
        for (int i = 0; i < nWalkers; ++i) {
            Walker& w = walkers[i];
            w.t += dt * speed;
            w.hueOff += dt * 0.008f; // slow per-walker drift
            float nx, ny;
            pathPos(i, &nx, &ny);
            if (i == 0) nx = mixf(nx, leadX, FP::lead_centroid_pull);
            float dx = nx - w.x, dy = ny - w.y;
            if (aspect > 1.0f) dy /= aspect; else dx *= aspect;
            w.x = nx; w.y = ny;
            ySum += ny;

            // Material hook (default 99 = everyone paints = Aurora): in deep
            // calm only the first calm_walkers walkers keep injecting — the
            // smoke material's "one or two laminar threads" silence look.
            if (calm > 0.7f && (float)i >= FP::calm_walkers) continue;

            SplatCmd c;
            c.x = nx; c.y = ny;
            c.dx = dx * forceScale;
            c.dy = dy * forceScale;
            dyeColor(f.cent + w.hueOff, intensity, &c.r, &c.g, &c.b);
            // Material hook (default 1.0 = Aurora's fixed walker radius):
            // narrow the emitter as the calm profile takes over. A source
            // that keeps its full radius in silence just restamps the same
            // fat Gaussian 30x a second and piles into a squat clump; the
            // smoke material wants a thin thread buoyancy can draw out.
            c.radiusScale = mixf(1.0f, FP::walker_radius_calm, calm);
            out.push_back(c);
        }
        float walkerY = ySum / (float)nWalkers;

        // ---- tap-pulse: beat -> radial arms at the lead walker -----------
        if (f.beatEdge && calm < 0.5f && simTime - lastPulse > FP::pulse_refractory) {
            lastPulse = simTime;
            float strength = FP::pulse_strength_base + FP::pulse_strength_bass * f.nB;
            if (FP::pulse_edge > 0.5f) {
                // Material hook (default off = Aurora radial splash): the
                // beat is a subtle POUR at the top edge — a narrow fan of
                // inward-aimed splats whose x follows the melody (spectral
                // centroid), like paint tipped onto the canvas rim (marble).
                float ex = clampf(0.15f + 0.7f * f.cent + (rng.next() - 0.5f) * 0.12f,
                                  0.06f, 0.94f);
                for (int k = 0; k < pulseArms; ++k) {
                    float frac = pulseArms > 1
                               ? (float)k / (float)(pulseArms - 1) - 0.5f : 0.0f;
                    float ang = -1.5707963f + FP::pulse_edge_spread * frac
                              + (rng.next() - 0.5f) * 0.15f;
                    float force = mixf(FP::pulse_force_min, FP::pulse_force_max,
                                       rng.next()) * strength;
                    SplatCmd c;
                    c.x = clampf(ex + 0.05f * frac, 0.03f, 0.97f);
                    c.y = 0.96f;
                    c.dx = cosf(ang) * force;
                    c.dy = sinf(ang) * force; // downward into the frame
                    dyeColor(f.cent + walkers[0].hueOff,
                             intensity * FP::pulse_dye_dim * strength,
                             &c.r, &c.g, &c.b);
                    c.radiusScale = FP::pulse_radius_scale * strength;
                    out.push_back(c);
                }
            } else {
                for (int k = 0; k < pulseArms; ++k) {
                    float ang = 6.2831853f * (float)k / (float)pulseArms + rng.next() * 0.5f;
                    float force = mixf(FP::pulse_force_min, FP::pulse_force_max, rng.next()) * strength;
                    SplatCmd c;
                    c.x = walkers[0].x; c.y = walkers[0].y;
                    c.dx = cosf(ang) * force;
                    c.dy = sinf(ang) * force;
                    dyeColorEmber(f.cent + walkers[0].hueOff,
                                  intensity * FP::pulse_dye_dim * strength,
                                  FP::pulse_ember, &c.r, &c.g, &c.b);
                    c.radiusScale = FP::pulse_radius_scale * strength;
                    out.push_back(c);
                }
            }
        }

        // ---- burst: big transient reseeds the field ----------------------
        if (f.nFlux > FP::burst_flux_gate && f.nE > FP::burst_energy_gate &&
            calm < 0.5f && simTime - lastBurst > FP::burst_refractory) {
            lastBurst = simTime;
            int n = FP::burst_splats_min +
                    (int)(rng.next() * (float)(FP::burst_splats_max - FP::burst_splats_min + 1));
            for (int k = 0; k < n; ++k) {
                float ang = rng.next() * 6.2831853f;
                float rad = sqrtf(rng.next()) * FP::burst_disc_radius;
                SplatCmd c;
                c.x = clampf(centX + cosf(ang) * rad, 0.05f, 0.95f);
                c.y = clampf(walkerY + sinf(ang) * rad / aspect, 0.05f, 0.95f);
                c.dx = (rng.next() * 2.0f - 1.0f) * FP::burst_vel * f.nE;
                c.dy = (rng.next() * 2.0f - 1.0f) * FP::burst_vel * f.nE;
                dyeColorEmber(f.cent + (rng.next() - 0.5f) * 0.4f, FP::burst_dye,
                              FP::burst_ember, &c.r, &c.g, &c.b);
                c.radiusScale = FP::burst_radius_scale;
                // Bursts split across 2 frames on LOW (splat cap discipline).
                if (lowTier && k >= n / 2) pending.push_back(c); else out.push_back(c);
            }
        }

        // drain the overflow queue within the per-frame cap
        int budget = nWalkers + pulseArms + (lowTier ? 8 : 16) - (int)out.size();
        while (!pending.empty() && budget-- > 0) {
            out.push_back(pending.front());
            pending.erase(pending.begin());
        }
    }
};
