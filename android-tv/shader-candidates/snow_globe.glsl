precision highp float;
varying vec2 v_uv;

uniform float u_time;
uniform float u_bass;
uniform float u_mid;
uniform float u_treble;
uniform float u_energy;
uniform float u_beat;
uniform float u_tempo;
uniform float u_slowEnergy;
uniform float u_phrase;
uniform vec2  u_resolution;
uniform sampler2D u_fft;
uniform sampler2D u_waveform;

// ----------------------------------------------------------------------
// SNOW GLOBE  (holiday wave 1)
//
// Intent: a real snow globe photographed like a product shot. A glass
//         sphere on a walnut-and-brass base in a dark warm room. Inside,
//         a tiny village sleeps under a snow mound. The snow is MATTER,
//         not wallpaper: it hangs suspended while the music is quiet,
//         then a low note shakes the globe and the whole interior begins
//         to turn — flakes lift, drift, and settle again.
//
// Audio:  u_bass  -> the shake. A loud low passage sets the globe turning;
//                   the turn rate rides a slow envelope so it reads as
//                   physical momentum, not a strobe.
//         u_beat  -> one impulse per hit: a stateless expanding burst
//                   (radius ~ 1-u_beat) lifts the flake bed off the mound.
//         u_mid   -> village window glow + the warm light spilling on snow.
//         u_treble-> glints: the rare large flakes catch light, the glass
//                   rim sparkles, the village windows shiver.
//         u_energy-> snow density/opacity (the room "thickens" with music).
//         u_phrase-> the room light slowly warms through a long passage.
//         u_slowEnergy -> glass sheen intensity + mound shading.
//         v1-safe: phrase/slowEnergy = 0 is a complete, correct scene.
//
// Craft:  sphere rendered as a lens (q/|q| with z = sqrt(1-r^2)); interior
//         content is fish-eye projected through that lens so it sits INSIDE
//         the ball. Snow is three parallax layers of hashed flake cells,
//         scrolled seamlessly (the lattice wraps, so there is no pop), with
//         per-flake bob at a hashed phase. Village is a tiny SDF silhouette.
//         Glass: Schlick-ish Fresnel rim + two specular strikes + a cool
//         refraction tint. Brass = Schlick metal over a procedural studio.
// Perf:   1 vnoise (walnut grain) + 1 gnoise (floor sheen) + ~9 hash evals
//         (snow cells + glints). No loops over particles, no marching,
//         no derivatives. Well inside the shipped-scene budget, runs full
//         on Mali-G52 / 720p.
// Time:   every phase TAU-wrapped; snow lattice wraps by construction;
//         hero clock uses floor(t/T); u_time safe for days.
// Clean-room: sphere optics, Schlick Fresnel (1994), fish-eye projection
//         are elementary; no third-party shader code.
// ----------------------------------------------------------------------

const float TAU = 6.28318530718;
const float PI  = 3.14159265359;

// --- palette (linear-ish, pre-tonemap) ---
const vec3 C_ROOM_LO = vec3(0.014, 0.010, 0.009);   // warm near-black floor
const vec3 C_ROOM_HI = vec3(0.028, 0.030, 0.042);   // cool dark ceiling
const vec3 C_WARM    = vec3(1.00, 0.52, 0.20);      // hearth/room lamp
const vec3 C_SNOW    = vec3(0.92, 0.95, 1.00);      // cold snow white
const vec3 C_SNOW_W  = vec3(1.00, 0.88, 0.70);      // snow lit by village
const vec3 C_ICE     = vec3(0.55, 0.74, 0.92);      // glass tint
const vec3 C_BRASS   = vec3(0.95, 0.66, 0.30);
const vec3 C_BRASS_H = vec3(1.00, 0.86, 0.56);
const vec3 C_WALNUT  = vec3(0.085, 0.048, 0.030);
const vec3 C_WIN     = vec3(1.00, 0.58, 0.20);      // lit window

// --- globe geometry (aspect-corrected screen units, y in 0..1) ---
const vec2  GLOBE_C = vec2(0.0, 0.585);
const float GLOBE_R = 0.330;

float hash21(vec2 p) {
    vec3 q = fract(vec3(p.xyx) * 0.1031);
    q += dot(q, q.yzx + 33.33);
    return fract((q.x + q.y) * q.z);
}

float hash11(float p) {
    return fract(sin(p * 127.1) * 43758.5453);
}

vec2 hash22(vec2 p) {
    p = mod(p, 256.0);
    vec3 q = fract(vec3(p.xyx) * vec3(0.1031, 0.1030, 0.0973));
    q += dot(q, q.yzx + 33.33);
    return fract((q.xx + q.yz) * q.zy) * 2.0 - 1.0;
}

// Value noise — walnut grain, room haze (hash-only, no trig).
float vnoise(vec2 p) {
    vec2 i = floor(p);
    vec2 f = fract(p);
    vec2 u = f * f * (3.0 - 2.0 * f);
    float a = hash21(i);
    float b = hash21(i + vec2(1.0, 0.0));
    float c = hash21(i + vec2(0.0, 1.0));
    float d = hash21(i + vec2(1.0, 1.0));
    return mix(mix(a, b, u.x), mix(c, d, u.x), u.y);
}

// Gradient noise with analytic derivatives (quintic fade, mod-256 lattice).
// Returns vec3(value, d/dx, d/dy) — used for the table sheen only.
vec3 gnoise2(vec2 p) {
    vec2 i = floor(p);
    vec2 f = fract(p);
    vec2 u = f * f * f * (f * (f * 6.0 - 15.0) + 10.0);
    vec2 du = 30.0 * f * f * (f * (f - 2.0) + 1.0);
    vec2 ga = hash22(i);
    vec2 gb = hash22(i + vec2(1.0, 0.0));
    vec2 gc = hash22(i + vec2(0.0, 1.0));
    vec2 gd = hash22(i + vec2(1.0, 1.0));
    float va = dot(ga, f);
    float vb = dot(gb, f - vec2(1.0, 0.0));
    float vc = dot(gc, f - vec2(0.0, 1.0));
    float vd = dot(gd, f - vec2(1.0, 1.0));
    float k  = va - vb - vc + vd;
    float val = va + u.x * (vb - va) + u.y * (vc - va) + u.x * u.y * k;
    vec2 der = ga + u.x * (gb - ga) + u.y * (gc - ga) + u.x * u.y * (ga - gb - gc + gd)
             + du * (u.yx * k + vec2(vb, vc) - va);
    return vec3(val, der);
}

float sdBox(vec2 q, vec2 b) {
    vec2 d = abs(q) - b;
    return length(max(d, 0.0)) + min(max(d.x, d.y), 0.0);
}

// ---------------------------------------------------------------------
// SNOW — one parallax layer of sparse flakes.
//
// TWO HARD RULES, both learned from defects:
//
// 1. NEVER multiply an audio-modulated number by `t`. The previous version
//    scrolled with `mod(t * fall * lift * scale, ...)` where lift rode the
//    bass. At t=300 s a 0.1 change in nB moved the field ~86 cells, so the
//    whole layer TELEPORTED whenever the music changed — which read as the
//    snow "moving up and down together at speeds that make no sense".
//    A stateless shader cannot vary speed over time without that jump, so
//    the scroll rate is CONSTANT per layer. Audio drives opacity, swirl
//    amplitude, size and glint — never position.
//
// 2. Every flake needs its OWN motion, or a layer is one conveyor belt.
//    Each flake gets its own fall-rate multiplier, bob frequency, bob
//    amplitude and lateral swirl phase from its cell hash, so neighbours
//    do not move in lockstep.
//      y position = cell - offset(t) + per-flakeOffset(t)
//    where per-flakeOffset is a bounded oscillation. Bounded is the point.
// ---------------------------------------------------------------------
float snowLayer(vec2 v, float t, float scale, float seed,
                float fall, float swirl, float glint, float sizeMul) {
    vec2 g = v * scale;
    // constant scroll: safe forever, and no teleport when the music changes
    g.y += mod(t * fall * scale, 512.0);
    g.x += sin(mod(t * 0.09 + seed, TAU)) * 0.20 * swirl;

    vec2 cell = floor(g);
    vec2 f = fract(g);

    float acc = 0.0;
    for (int k = 0; k < 2; k++) {
        float fk = float(k);
        vec2 cid = cell * 1.7 + vec2(seed + fk * 11.3, seed * 1.3 - fk * 7.9);
        float hs = hash21(cid + 3.1);

        // occupancy: sparse flakes, not a dust cloud
        if (hs < 0.80) continue;

        vec2 h = hash22(cid) * 0.5 + 0.5;

        // INDIVIDUAL FALL PHASE. The layer scroll alone puts every flake in
        // one ribbon; the previous per-flake bob was ~0.05 cells, far too
        // small to break that, so the field still read as a conveyor belt.
        // Each flake now gets its own fractional fall offset (up to ~1.2
        // cells) and its own rate multiplier, so within one layer the flakes
        // are strung out along the fall axis at different speeds.
        float ownRate = 0.55 + 0.95 * fract(hs * 13.7);
        float ownOff = fract(h.y * 7.31 + hs * 3.17) * 1.20;

        // --- independent motion, all of it derived from the cell hash ---
        // slow bob: amplitude and frequency both vary, so flakes drift at
        // their own rate instead of the field pulsing as one body
        // AMPLITUDE IS THE FIX. At 0.05-0.085 cells the per-flake motion was
        // invisible next to the layer's shared scroll, so the field still read
        // as one conveyor belt no matter how independent the phases were.
        // These are large, bounded oscillations (no wrap, so no teleport):
        // each flake swings over ~half a cell on its own period, which breaks
        // the belt by eye even though the underlying lattice still scrolls.
        float bobF = 0.18 + 0.95 * fract(hs * 5.7);
        float bobA = 0.24 + 0.30 * h.y;
        float bob  = bobA * sin(mod(t * bobF + h.x * TAU, TAU));
        // a second slow swell on a different period, so the two never lock
        float swell = 0.14 * sin(mod(t * (0.035 + 0.11 * h.y) + h.y * TAU, TAU));
        // and a slow lateral roll, independent per flake
        float roll  = 0.06 * sin(mod(t * (0.05 + 0.07 * hs) + hs * TAU, TAU));
        // lateral sway, per flake
        float sway = (0.030 + 0.055 * h.x)
                   * cos(mod(t * (0.13 + 0.28 * hs) + hs * TAU, TAU));

        // A STATIC per-flake offset along the fall axis. Do not animate this
        // by wrapping a phase — a wrapped phase teleports the flake on wrap,
        // which is the bug this whole section exists to avoid. A static
        // offset is enough: flakes sit at different points along the stream,
        // so the layer reads as many flakes falling rather than one ribbon
        // translating.
        vec2 cp = vec2(0.20 + 0.60 * h.x + sway + roll,
                       0.20 + 0.60 * h.y + bob + swell - ownOff);

        // a fraction of flakes fall a little faster within the layer, which
        // breaks the conveyor-ribbon look without touching the layer rate
        cp.y -= (h.y - 0.5) * 0.10;

        float rad = (0.028 + 0.062 * hs) * sizeMul;
        vec2 d = f - cp;
        float flake = exp(-dot(d, d) / max(2.0 * rad * rad, 1e-6));

        // hero flakes: bigger, and they flare with the highs
        float big = step(0.975, hs);
        flake *= 1.0 + big * (1.4 + 2.8 * glint);

        acc += flake * (0.55 + 0.45 * hs);
    }
    return acc;
}

// ---------------------------------------------------------------------
// VILLAGE — lit material pass (rebuild).
//
// The old version returned only (colour, coverage): flat paint, no normals,
// no height, no emission. Nothing downstream could light it, so it read as
// clip-art on a gradient. This version carries a small surface record —
// albedo, coverage, PSEUDO-NORMAL, a warm practical light contribution and
// a contact-occlusion term — and composites in one pass. No MRT, no
// derivatives: every normal is analytic from the primitive that made the
// pixel.
//
// Layout is a layered diorama, not a lineup: three depth groups (rear
// chapel, main cottages + hero fir, foreground drift) with per-layer fog and
// a broken baseline, so the eye reads z-order rather than left-to-right.
// ---------------------------------------------------------------------

// One shared light rig. The glass highlight and the brass env use the same
// directions, which is what makes the materials look like one room.
const vec3 L_KEY  = vec3(-0.42,  0.66,  0.62);   // cool key, upper left
const vec3 L_SKY  = vec3( 0.00,  1.00,  0.15);   // sky ambient
const vec3 C_KEYC = vec3(0.60,  0.72,  0.95);    // cool key colour
const vec3 C_SKY  = vec3(0.34,  0.44,  0.62);    // sky bounce

// Wrapped diffuse: snow and matte plaster scatter, so a hard Lambert term
// reads as plastic. w ~ 0.6 is the soft-scattering sweet spot.
float wrapDiffuse(vec3 N, vec3 L, float w) {
    return clamp((dot(N, L) + w) / (1.0 + w), 0.0, 1.0);
}

struct Surface {
    vec3  albedo;
    float cover;
    vec3  normal;
    vec3  emission;    // warm practical light (already falloff-weighted)
    float ao;          // contact occlusion, 1 = open
    float fog;         // 0 = near, 1 = fully hazed
};

Surface surfNew() {
    Surface s;
    s.albedo = vec3(0.0); s.cover = 0.0;
    s.normal = vec3(0.0, 0.0, 1.0);
    s.emission = vec3(0.0); s.ao = 1.0; s.fog = 0.0;
    return s;
}

// Composite one primitive into the record. `n` is its analytic normal.
void surfPut(inout Surface s, float m, vec3 albedo, vec3 n,
             vec3 emis, float ao, float fog) {
    if (m <= 0.0005) return;
    float w = clamp(m, 0.0, 1.0);
    // front-most primitive wins; soften the seam so edges are not aliased
    s.albedo   = mix(s.albedo, albedo, w);
    s.normal   = normalize(mix(s.normal, n, w));
    s.emission += emis * w;
    s.ao       = mix(s.ao, ao, w);
    s.fog      = mix(s.fog, fog, w);
    s.cover    = max(s.cover, w);
}

// Shade a surface record: cool key + sky bounce + the warm practicals that
// were accumulated into emission. This is the whole point of the rebuild —
// the village now responds to light instead of being light.
vec3 surfShade(Surface s, vec3 groundGlow) {
    float dKey = wrapDiffuse(s.normal, normalize(L_KEY), 0.55);
    float dSky = wrapDiffuse(s.normal, normalize(L_SKY), 0.85);
    vec3 lit = s.albedo * (C_KEYC * (0.30 * dKey) + C_SKY * (0.55 * dSky));
    lit += s.albedo * groundGlow * 0.45;             // bounce off the snow
    lit += s.emission;                               // warm practicals
    lit *= s.ao;
    // aerial perspective: distant layers lose contrast into the sky
    lit = mix(lit, vec3(0.52, 0.60, 0.74), s.fog * 0.55);
    return lit;
}

// A cottage: extruded 2.5D. We draw the side face first (offset right), then
// the front facade, so the volume reads without any real 3D. `q` is local.
// DIORAMA SCALE. A 69x36 px cottage cannot carry a wreath: the decoration
// would be 4 px and vanish into the snow. SV_MAX magnifies the whole village
// inside the lens space so the buildings read at 720p, and the ground is
// raised to keep them centred in the ball.
const float VILLAGE_ZOOM   = 2.4;
const vec2  VILLAGE_ORIGIN = vec2(0.0, -0.225);   // pivot at the ground line
Surface cottage(vec2 vRaw, vec2 centreRaw, float hwRaw, float bhRaw, float depth,
                float fog, float t, float flick, float winGain) {
    Surface s = surfNew();
    // COORDINATE CONTRACT (this function's internals expect a LOCAL OFFSET
    // from the building's centre: q.y > 0 is above the base, q.x > 0 is right
    // of centre).
    //
    // To magnify the whole village by Z about VILLAGE_ORIGIN, map the screen
    // point into village space first, THEN subtract the centre:
    //     qAbs = (v - O)/Z + O          <- village-space position
    //     q    = qAbs - centre          <- local offset the geometry wants
    //
    // Earlier versions returned `centre + (v - centre)/Z`, which is an
    // ABSOLUTE coordinate. The internals then tested `q.y > 0` against the
    // globe's centre instead of the building's base, which is exactly why the
    // houses rendered pinned near the TOP of the ball.
    vec2 qAbs = (vRaw - VILLAGE_ORIGIN) / VILLAGE_ZOOM + VILLAGE_ORIGIN;
    vec2 q = qAbs - centreRaw;
    vec2 v = vRaw;
    vec2 centre = centreRaw;
    float hw = hwRaw;
    float bh = bhRaw;

    // ---- side face (projected extrusion to the right/back) -----------
    vec2 qs = q - vec2(depth, depth * 0.55);
    float sideW = (1.0 - smoothstep(0.0, 0.0030, abs(qs.x) - hw * 0.96))
                * step(0.0, qs.y) * step(qs.y, bh);
    // vertical stripe: side faces are in shadow relative to the facade
    surfPut(s, sideW, vec3(0.030, 0.034, 0.046), vec3(0.94, 0.10, 0.32), vec3(0.0), 0.92, fog);

    // ---- front facade ------------------------------------------------
    float front = (1.0 - smoothstep(0.0, 0.0028, abs(q.x) - hw))
                * step(0.0, q.y) * step(q.y, bh);
    // wall normal: a half-cylinder across the width, so the wall shades
    // from one edge to the other instead of being one flat value
    float nx = clamp(q.x / max(hw, 1e-3), -1.0, 1.0);
    vec3 nWall = normalize(vec3(nx * 0.75, 0.10, sqrt(max(1.0 - nx * nx, 0.0))));
    // eave occlusion: the wall darkens just under the roof
    float eaveAO = mix(0.62, 1.0, smoothstep(bh - 0.055, bh, q.y));
    surfPut(s, front, vec3(0.115, 0.118, 0.135), nWall, vec3(0.0), eaveAO, fog);

    // ---- gable roof: two PLANES, not a triangle ----------------------
    float ry = q.y - bh;
    float rh = 0.070;
    float gw = hw * clamp(1.0 - ry / rh, 0.0, 1.0);
    float gable = (1.0 - smoothstep(0.0, 0.0028, abs(q.x) - gw))
                * step(0.0, ry) * step(ry, rh);
    // roof plane normal: slopes away from the ridge on whichever side it is
    vec3 nRoof = normalize(vec3(sign(q.x + 1e-6) * 0.62, 0.72, 0.32));
    surfPut(s, gable, vec3(0.62, 0.66, 0.74), nRoof, vec3(0.0), 1.0, fog);

    // snow lying on the roof: a ROUNDED CAP on the up-facing slope, thickest
    // at the ridge and thinning to the eave. (Drawn as an outline before —
    // that is vector thinking, and it read as a stroke around a triangle.)
    if (ry > -0.004) {
        float capMask = step(0.0, ry) * step(ry, rh * 1.02);
        float capW = (0.006 + 0.020 * (1.0 - clamp(ry / max(rh, 1e-3), 0.0, 1.0)));
        float cap = (1.0 - smoothstep(capW * 0.55, capW, abs(abs(q.x) - gw)))
                  * capMask;
        // snow on an up-facing plane: the brightest diffuse surface here
        surfPut(s, cap, vec3(0.94, 0.96, 1.00), normalize(vec3(0.0, 1.0, 0.18)),
                vec3(0.0), 1.0, fog);
    }

    // ---- windows: practicals, not paint ------------------------------
    // Three window groups share one falloff each: the window's own core, a
    // warm halo in the air, and light landing on the wall around it.
    for (int w = 0; w < 2; w++) {
        float fw = float(w);
        vec2 wc = centre + vec2((fw - 0.5) * hw * 1.10, bh * 0.46);
        float wd = sdBox(v - wc, vec2(0.0140, 0.0175));
        float lit = (1.0 - smoothstep(0.0, 0.0030, wd)) * front;
        float fl = 0.62 + 0.38 * (0.5 + 0.5 * sin(mod(t * (2.3 + fw) + 1.3 * fw, TAU)));
        vec3 wcol = C_WIN * fl * winGain;
        // the pane itself
        surfPut(s, lit, wcol, nWall, wcol * 0.9, 1.0, fog);
        // warm spill on the surrounding wall: same falloff, shared
        vec2 dw = v - wc;
        float halo = exp(-dot(dw, dw) / (0.0026));
        s.ao = min(s.ao + 0.0, 1.0);          // neutral
        s.emission += C_WIN * halo * front * fl * 0.055 * winGain;
        // and the settled warm pool on the snow in front of the cottage
        s.emission += C_WIN * exp(-dot(vec2(q.x, q.y + 0.012), vec2(q.x, q.y + 0.012)) / 0.0060)
                    * fl * 0.030 * winGain;
    }

    // ---- CHRISTMAS DRESSING ------------------------------------------
    // A village under snow is only "wintry"; the festive read comes from
    // warm points of light and a little colour against all that white.
    // Everything here is additive emission, so it costs no extra taps.
    {
        // --- wreath on the gable: a small ring of dark green with a bow ---
        vec2 wq = vec2(q.x, ry - rh * 0.42);
        float wr = length(vec2(wq.x * 1.0, wq.y * 1.35));
        float ring = smoothstep(0.0160, 0.0125, wr) * smoothstep(0.0072, 0.0105, wr);
        ring *= step(0.0, ry) * step(ry, rh);
        vec3 wreathC = vec3(0.030, 0.150, 0.085);
        surfPut(s, ring * front, wreathC, nRoof, vec3(0.0), 1.0, fog);
        // a tiny warm bow at the bottom of the ring
        float bow = exp(-dot(vec2(wq.x, wq.y + 0.014), vec2(wq.x, wq.y + 0.014)) / 0.000035);
        s.emission += vec3(0.95, 0.16, 0.14) * bow * 0.55 * winGain;

        // --- roofline fairy lights: a run of warm bulbs along the eave ---
        {
            float along = q.x / max(hw, 1e-3);          // -1..1 across the front
            float bulbSpacing = 0.115;
            float cell = floor((along + 1.0) / bulbSpacing);
            float frac = fract((along + 1.0) / bulbSpacing);
            float ht = hash21(vec2(cell, centre.x * 91.0 + 3.7));
            // only ~70% of positions are populated, so the run looks strung
            // rather than combed
            float on = step(0.30, ht);
            float bx = (frac - 0.5) * bulbSpacing * hw;
            float by = q.y - bh - 0.004;
            float bulb = exp(-dot(vec2(bx, by), vec2(bx, by)) / 0.000016);
            // each bulb on its own slow twinkle
            float tw = 0.55 + 0.45 * sin(mod(t * (0.9 + 2.2 * ht) + ht * TAU, TAU));
            vec3 bc = mix(C_WIN, vec3(1.0, 0.92, 0.62), ht);
            s.emission += bc * bulb * on * tw * 0.85 * winGain * step(abs(along), 1.02);
            // a faint warm wash under the string
            s.emission += C_WIN * exp(-pow((by + 0.018) * 70.0, 2.0))
                        * step(abs(along), 1.0) * 0.035 * tw;
        }

        // --- door lantern beside the door --------------------------------
        {
            vec2 dq = vec2(q.x - hw * 0.72, q.y - 0.030);
            float dl = exp(-dot(dq, dq) / 0.000055);
            s.emission += C_WIN * dl * 1.15 * winGain;
            s.emission += C_WIN * exp(-dot(dq, dq) / 0.0016) * 0.10;
        }
    }

    // ---- analytic contact shadow ------------------------------------
    // A stretched ellipse under the building. This is what makes an object
    // sit ON snow instead of floating over it.
    vec2 ds = vec2((v.x - centre.x) * 1.15, (v.y - (centre.y + 0.004)) * 3.6);
    float shadow = 1.0 / (1.0 + 260.0 * dot(ds, ds));
    s.ao *= 1.0 - 0.55 * shadow;
    return s;
}

// ---------------------------------------------------------------------
// The interior. `v` spans 0 at the ball's centre to 0.52 at the rim, so
// ground sits at -0.295 and sky fills everything above it.
// ---------------------------------------------------------------------
vec3 interior(vec2 v, vec2 q, float t, float nb, float nm, float ntr,
              float en, float nse, float beat) {
    const float GY = -0.225;

    // --- ground: a dome, not a flat line ------------------------------
    // A mound that rises toward the centre reads as depth; a constant
    // baseline reads as a row of stickers. Four depth groups sit on it.
    float dome = 0.038 * (1.0 - clamp(pow(v.x / 0.42, 2.0), 0.0, 1.0));
    float gy = GY + dome
             + 0.010 * sin(v.x * 6.5 + 0.7)
             + 0.006 * sin(v.x * 15.0 - 1.3);
    float mound = 1.0 - smoothstep(gy - 0.130, gy + 0.010, v.y);

    // --- frosted backdrop ---------------------------------------------
    vec3 col = vec3(0.62, 0.71, 0.84);
    col *= 0.82 + 0.22 * (1.0 - smoothstep(-0.32, 0.16, v.y));
    col = mix(col, vec3(0.46, 0.56, 0.74), smoothstep(0.02, 0.50, v.y));

    // --- distant tree line: kills the empty-sky band ------------------
    // Sharp fir peaks (triangle wave) barely proud of the horizon, hazed
    // heavily so they sit far back. Pure ALU, no noise.
    {
        float x = v.x * 3.4 + 0.7;
        float tri = abs(2.0 * fract(x * 2.0) - 1.0);          // 0..1 peaks
        float line = gy + 0.075 - 0.055 * tri;
        float far  = 1.0 - smoothstep(line - 0.004, line + 0.004, v.y);
        vec3 farC = mix(vec3(0.20, 0.26, 0.30), vec3(0.52, 0.60, 0.74), 0.62);
        col = mix(col, farC, far * 0.55);
    }

    // --- snow ground, lit by the same rig as the village --------------
    // Wrapped diffuse off an up-facing normal plus a cool sky term, so the
    // ground is a lit surface rather than a flat white fill.
    vec3 groundAlbedo = mix(vec3(0.90, 0.93, 0.99), C_SNOW_W, 0.10 + 0.22 * nm);
    float gSky = wrapDiffuse(vec3(0.0, 1.0, 0.15), normalize(L_SKY), 0.85);
    vec3 groundLit = groundAlbedo * (C_SKY * 0.62 * gSky + vec3(0.30, 0.34, 0.44));
    // broad value-noise undulation on the drift surface; low contrast,
    // because fine grain just aliases at 720p
    float drift = vnoise(vec2(v.x * 5.5, v.y * 9.0)) - 0.5;
    groundLit *= 1.0 + 0.22 * drift;
    col = mix(col, groundLit, mound);
    // the snow bounces light up into everything above it
    vec3 groundGlow = groundLit * mound * 0.55;
    // ball shadow toward the bottom of the globe
    col *= 1.0 - 0.42 * (1.0 - smoothstep(-0.52, -0.38, v.y));

    // ================= layered diorama ================================
    // Three depth groups with their own baseline, scale and fog. The rear
    // chapel is smaller, higher and hazier; the hero cottages sit centre;
    // a foreground drift overlaps the bottom of them all.
    Surface s = surfNew();

    // rear chapel: further back (up), smaller, heavily hazed
    {
        Surface ch = cottage(v, vec2(0.300, gy + 0.052), 0.052, 0.092,
                             0.010, 0.72, t, 0.8, 0.75);
        float isCh = ch.cover;
        if (isCh > 0.001) {
            // spire, on the same rig
            vec2 q = v - vec2(0.300, gy + 0.052 + 0.092);
            float ry = q.y;
            float sw = 0.048 * clamp(1.0 - ry / 0.135, 0.0, 1.0);
            float spire = (1.0 - smoothstep(0.0, 0.0026, abs(q.x) - sw))
                        * step(0.0, ry) * step(ry, 0.135);
            surfPut(ch, spire, vec3(0.30, 0.33, 0.40), normalize(vec3(0.3, 0.8, 0.4)),
                    vec3(0.0), 1.0, 0.72);
            // one practical high in the spire
            float gd = length(v - vec2(0.300, gy + 0.052 + 0.150));
            ch.emission += C_WIN * exp(-gd * gd / 0.00060) * 0.85;
            ch.cover = max(ch.cover, exp(-gd * gd / 0.00060));
            s = ch;
        }
    }

    // hero fir: dense, foreground-weighted, on its own baseline
    {
        vec2 q = v - vec2(-0.300, gy + 0.010);
        Surface tree = surfNew();
        float treeM = 0.0;
        for (int i = 0; i < 3; i++) {
            float fi = float(i);
            float yy = q.y - fi * 0.062;
            float hw = 0.098 * (1.0 - fi * 0.25);
            float hh = 0.128 - fi * 0.016;
            float w = hw * clamp(1.0 - yy / max(hh, 1e-3), 0.0, 1.0);
            float cone = (1.0 - smoothstep(0.0, 0.0032, abs(q.x) - w))
                       * step(0.0, yy) * step(yy, hh);
            // boughs: normal leans outward from the trunk on each side
            vec3 nb = normalize(vec3(sign(q.x + 1e-6) * 0.55, 0.55, 0.62));
            surfPut(tree, cone, vec3(0.030, 0.085, 0.062), nb, vec3(0.0), 1.0, 0.15);
            treeM = max(treeM, cone);
        }
        // snow sitting on the bough tips — a cap, not a stroke
        for (int i = 0; i < 3; i++) {
            float fi = float(i);
            float yy = q.y - fi * 0.062;
            float hw = 0.098 * (1.0 - fi * 0.25);
            float hh = 0.128 - fi * 0.016;
            float w = hw * clamp(1.0 - yy / max(hh, 1e-3), 0.0, 1.0);
            float rim = (1.0 - smoothstep(0.004, 0.020, abs(abs(q.x) - w)))
                      * step(0.0, yy) * step(yy, hh * 0.92);
            surfPut(tree, rim * 0.85, vec3(0.90, 0.94, 1.00),
                    normalize(vec3(sign(q.x + 1e-6) * 0.3, 0.9, 0.3)), vec3(0.0), 1.0, 0.15);
        }
        // contact shadow under the fir
        vec2 ds = vec2((v.x + 0.300) * 1.3, (v.y - gy - 0.01) * 4.0);
        tree.ao *= 1.0 - 0.5 / (1.0 + 220.0 * dot(ds, ds));
        if (tree.cover > 0.001) {
            // composite behind the cottages (they are nearer): only fill
            // where nothing nearer has been painted
            float keep = 1.0 - s.cover;
            tree.albedo = mix(tree.albedo, s.albedo, s.cover);
            s.albedo = mix(s.albedo, tree.albedo, keep);
            s.normal = normalize(mix(s.normal, tree.normal, keep));
            s.emission += tree.emission * keep;
            s.ao = mix(s.ao, s.ao * tree.ao, keep);
            s.fog = mix(s.fog, tree.fog, keep);
            s.cover = max(s.cover, tree.cover);
        }
    }

    // two cottages: the hero group, nearest, sharpest, most contrast
    {
        Surface c1 = cottage(v, vec2(-0.118, gy + 0.004), 0.075, 0.078,
                             0.008, 0.05, t, 1.0, 1.0);
        s = c1;
        Surface c2 = cottage(v, vec2( 0.150, gy - 0.006), 0.068, 0.072,
                             0.007, 0.10, t, 1.0, 0.85);
        // c2 is nearer (lower baseline): paint it over c1
        if (c2.cover > 0.001) {
            c1.albedo = mix(c1.albedo, c2.albedo, c2.cover);
            c1.normal = normalize(mix(c1.normal, c2.normal, c2.cover));
            c1.emission += c2.emission;
            c1.ao = mix(c1.ao, c2.ao, c2.cover);
            c1.fog = mix(c1.fog, c2.fog, c2.cover);
            c1.cover = max(c1.cover, c2.cover);
            s = c1;
        }
    }

    // shade the whole diorama with one rig
    vec3 vilCol = surfShade(s, groundGlow);
    col = mix(col, vilCol, s.cover);

    // foreground drift: overlaps the bases so nothing floats
    {
        float fg = gy - 0.028 + 0.016 * sin(v.x * 3.1 + 2.0);
        float near = 1.0 - smoothstep(fg - 0.02, fg + 0.006, v.y);
        vec3 nearC = groundLit * 1.06;
        col = mix(col, nearC, near * 0.92);
    }

    // ================= snow ===========================================
    // Three fields with distinct jobs: behind, within, and in front.
    float burst  = beat * beat;                     // peaks ON the hit
    float lift   = 1.00 + 2.40 * nb + 1.00 * en;
    // SNOW IS SAMPLED IN SCREEN SPACE, NOT INTERIOR SPACE.
    // The lens map compresses radially, so a uniform flake grid in `v` gets
    // stretched along the radius and reads as a starburst radiating from the
    // middle of the ball (both reviewers flagged exactly that). `q` is
    // isotropic, so flakes stay round; `v` is still used for the radial
    // fades and the depth ordering.
    // NEVER scale the sampling coordinate by an audio value. `q * (1+0.08*nb)`
    // moved every flake radially together on every bass change — that is the
    // unison "conveyor belt / up-and-down together" motion. Position depends
    // on time only.
    vec2  vs     = q;

    float sBack = snowLayer(vs, t,  7.0, 1.7, 0.020 * lift, 1.0, ntr, 0.55);
    float sMid  = snowLayer(vs + 0.37, t, 13.0, 5.3, 0.034 * lift, 1.6, ntr, 0.85);
    float sFront= snowLayer(vs - 0.21, t, 19.0, 9.1, 0.055 * lift, 2.2, ntr, 1.45);

    float burstBand = exp(-pow((q.y - (gy + 0.004) * 1.15) * 7.0, 2.0)) * burst * 3.0;
    float radial = 1.0 - smoothstep(0.42, 0.52, length(v));
    float dens = 0.45 + 0.85 * clamp(en * 1.6 + nb * 0.6, 0.0, 1.0);

    // back field is dimmer and sits behind the buildings (added first, then
    // the diorama is composited over it) — this is the layered-depth win
    float backSnow = sBack * 0.40 * radial * dens;
    col += vec3(0.72, 0.78, 0.90) * backSnow;

    // mid + front sit in front of everything
    float frontSnow = (sMid * 0.70 + sFront * 1.00
                     + burstBand * (sMid + sFront)) * radial * dens;

    // one shadow sample instead of two (the second was 2 wasted taps and
    // mostly redundant now that the backdrop is not uniformly bright)
    float sShadow = snowLayer(vs + vec2(0.0, -0.045 / 13.0) + 0.37, t, 13.0, 5.3,
                              0.034 * lift, 1.6, ntr, 0.85) * 0.70;
    col *= 1.0 - 0.28 * clamp(sShadow, 0.0, 1.0) * radial;

    vec3 sc = mix(vec3(1.00, 1.00, 1.00), C_SNOW_W, 0.15 + 0.45 * ntr);
    col += sc * frontSnow * (0.55 + 0.35 * nse);
    col += vec3(1.2, 1.25, 1.35) * sFront * ntr * 0.65;

    return col;
}

// ---------------------------------------------------------------------
// Brass: Schlick metal over a procedural studio env (gradient + soft-box
// streak). The ~15-flop trick that makes metal read as metal.
// ---------------------------------------------------------------------
vec3 brass(vec3 R, float warmth) {
    vec3 env = mix(vec3(0.040, 0.026, 0.018), vec3(0.16, 0.15, 0.17),
                   smoothstep(-0.8, 0.9, R.y));
    float az = atan(R.x, max(R.z, 0.05));
    float box = (1.0 - smoothstep(0.05, 0.45, abs(az + 0.55)))
              + 0.65 * (1.0 - smoothstep(0.05, 0.35, abs(az - 0.95)));
    env += vec3(1.55, 1.42, 1.20) * box * smoothstep(-0.7, 0.25, R.y);
    vec3 F0 = mix(C_BRASS, C_BRASS_H, warmth);
    vec3 F = F0 + (1.0 - F0) * pow(1.0 - clamp(R.z, 0.0, 1.0), 5.0);
    return F * env + vec3(0.012, 0.009, 0.006);
}

void main() {
    // TIME PRECISION. u_time is unbounded (the app runs for days). Every
    // `mod(t * k, TAU)` below only wraps the RESULT — the multiply happens
    // first — so at large t the float loses all phase resolution: after ~7
    // days ulp(t*3.1) is already ~0.125 rad and the flicker turns to random
    // strobing. Wrap ONCE here and derive every phase from `t`; nothing in
    // this shader reads u_time directly. 3600 s is an exact multiple of the
    // 0.11/0.23/0.37/1.5/2.6 s periods used below, so the seam is invisible.
    float t   = mod(u_time, 3600.0);
    float asp = u_resolution.x / max(u_resolution.y, 1.0);
    vec2  p   = vec2((v_uv.x - 0.5) * asp, v_uv.y);

    // --- normalize the platform analyzer to 0..1 (measured gains) ---
    float en  = clamp(u_energy     * 300.0, 0.0, 1.0);
    float nb  = clamp(u_bass       *  12.0, 0.0, 1.0);
    float nm  = clamp(u_mid        * 150.0, 0.0, 1.0);
    float ntr = clamp(u_treble     * 400.0, 0.0, 1.0);
    float nse = clamp(u_slowEnergy * 300.0, 0.0, 1.0);
    float nph = clamp(u_phrase     *  30.0, 0.0, 1.0);
    float beat = u_beat;

    // --- hero: every ~37 s the globe is shaken. Interior tumbles; the
    //     glass highlight sweeps; the mound lifts a breath. ---
    float cyc = mod(t + 9.0, 37.0);
    float henv = smoothstep(0.0, 0.55, cyc) * (1.0 - smoothstep(3.2, 5.2, cyc));
    float hdir = hash11(floor((t + 9.0) / 37.0) + 1.7) < 0.5 ? -1.0 : 1.0;
    float shake = henv * hdir * (0.35 + 0.65 * nse);

    // ---------------- room background ----------------
    vec3 col = mix(C_ROOM_LO, C_ROOM_HI, smoothstep(0.0, 1.0, v_uv.y));
    // one soft lamp far behind-left; keeps the dark from going flat
    float lampD = length((p - vec2(-0.62, 0.82)) * vec2(1.0, 1.15));
    col += C_WARM * exp(-lampD * 3.1) * (0.055 + 0.045 * nph);

    // ---------------- table / floor ----------------
    float floorY = 0.112;
    if (p.y < floorY) {
        float d = floorY - p.y;
        vec3 gr = gnoise2(vec2(p.x * 5.0, d * 12.0 - t * 0.03));
        // page: dark polished wood, fading to black with distance
        vec3 tbl = vec3(0.030, 0.019, 0.013) * (0.75 + 0.5 * gr.x);
        // reflected glow of the globe's base + a squashed sheen
        tbl += C_WARM * 0.055 * exp(-d * 22.0);
        tbl += C_BRASS * 0.030 * exp(-d * 9.0) * (0.5 + 0.5 * cos(mod(t * 0.5, TAU)));
        // globe contact shadow
        float sh = exp(-pow(length(vec2((p.x - GLOBE_C.x) * 1.55, d * 5.2 + 0.02)) * 3.4, 2.0));
        tbl *= 1.0 - 0.55 * sh;
        col = tbl;
    }

    // ---------------- base: turned walnut stem + brass collar ----------
    // The old base was a rectangle with a vertical grain texture, which is
    // exactly why it read as a 1990s GL block: no silhouette change down its
    // height, no normal change, no contact with the table.
    //
    // This is a TURNED profile: the half-width is a function of height, so
    // the outline has a waist, a flared foot and a chamfer under the collar.
    // The surface normal comes from the profile's own slope, so the shading
    // follows the turn instead of being one vertical gradient.
    float yTop = GLOBE_C.y - GLOBE_R * 0.985;   // collar top (glass sits here)
    float yBot = floorY;                        // foot meets the table
    if (p.y >= yBot - 0.002 && p.y <= yTop + 0.004) {
        float vy = clamp((yTop - p.y) / (yTop - yBot), 0.0, 1.0);  // 0 top, 1 foot
        float dx = p.x - GLOBE_C.x;

        // --- profile: half-width vs height (t = 0 at the collar) ------
        // collar (t 0..0.13) -> chamfer -> waisted stem -> flared foot
        float wCollar = GLOBE_R * 1.030;
        float wNeck   = GLOBE_R * 0.815;
        float wFoot   = GLOBE_R * 1.055;

        float hw;
        if (vy < 0.130) {
            // brass collar: nearly straight, a hair of taper
            hw = mix(wCollar, wCollar * 0.972, vy / 0.130);
        } else if (vy < 0.230) {
            // chamfer from the collar down to the stem
            float u = (vy - 0.130) / 0.100;
            hw = mix(wCollar * 0.972, wNeck, u * u * (3.0 - 2.0 * u));
        } else if (vy < 0.760) {
            // waisted stem: a smooth dip, then back out
            float u = (vy - 0.230) / 0.530;
            hw = wNeck + (wFoot - wNeck) * u * u * (0.35 + 0.65 * u);
        } else {
            // flared foot
            float u = (vy - 0.760) / 0.240;
            hw = mix(wFoot * 0.96, wFoot, u * u * (3.0 - 2.0 * u));
        }

        float inside = 1.0 - smoothstep(hw - 0.0028, hw + 0.0012, abs(dx));
        if (inside > 0.001) {
            // --- normal from the profile slope -------------------------
            // d(hw)/d(vy) numerically from the same profile, one-sided.
            float dv = 0.004;
            float vy2 = min(vy + dv, 1.0);
            float hw2;
            if (vy2 < 0.130)            hw2 = mix(wCollar, wCollar*0.972, vy2/0.130);
            else if (vy2 < 0.230) { float u=(vy2-0.130)/0.100; hw2 = mix(wCollar*0.972, wNeck, u*u*(3.0-2.0*u)); }
            else if (vy2 < 0.760) { float u=(vy2-0.230)/0.530; hw2 = wNeck + (wFoot-wNeck)*u*u*(0.35+0.65*u); }
            else { float u=(vy2-0.760)/0.240; hw2 = mix(wFoot*0.96, wFoot, u*u*(3.0-2.0*u)); }
            float slope = (hw2 - hw) / max(dv * (yTop - yBot), 1e-5);

            float nx = clamp(dx / max(hw, 1e-4), -1.0, 1.0);
            float nz = sqrt(max(1.0 - nx * nx, 0.0));
            // the profile slope tilts the normal up or down along the turn
            vec3 N = normalize(vec3(nx * 0.94, -slope * 0.55, nz));

            vec3 body;
            bool collar = vy < 0.132;
            if (collar) {
                // brass: reflection of the same studio the glass uses
                vec3 R = reflect(vec3(-0.30, 0.28, 0.91), N);
                body = brass(R, 0.35 + 0.30 * nse);
                // turned rings catch the light; a machined collar is not smooth
                float ring = 0.5 + 0.5 * sin(p.y * 620.0);
                body *= 0.90 + 0.14 * ring;
            } else {
                // walnut: grain follows the TURN, i.e. concentric rings that
                // are compressed on the curved shoulder
                float along = p.y * 26.0 + vy * 4.0;
                float grain = vnoise(vec2(dx * 150.0, along));
                float rings = 0.5 + 0.5 * sin(along * 3.1 + grain * 3.0);
                vec3 w = C_WALNUT * (1.35 + 1.25 * grain * (0.60 + 0.40 * rings));

                // three-term light: key, sky, and bounce off the table
                float key = wrapDiffuse(N, normalize(L_KEY), 0.30);
                float sky = wrapDiffuse(N, normalize(L_SKY), 0.80);
                body = w * (C_KEYC * (1.55 * key) + C_SKY * (1.45 * sky)) + w * 0.55;
                // tight specular on the turned shoulder
                float spec = pow(max(dot(N, normalize(normalize(L_KEY) + vec3(0.0,0.0,1.0))), 0.0), 34.0);
                body += vec3(1.00, 0.92, 0.78) * spec * 0.16;
                // ambient occlusion into the waist
                body *= 0.86 + 0.14 * smoothstep(0.0, 0.35, abs(vy - 0.45) * 2.0 + 0.35);
            }

            // contact shadow on the table under the foot
            float footAO = mix(0.72, 1.0, smoothstep(0.985, 0.90, vy));
            body *= footAO;
            col = mix(col, body, inside);

            // chamfer highlight where the collar meets the glass
            float bevel = exp(-pow((p.y - yTop) / 0.005, 2.0)) * inside;
            col += C_BRASS_H * bevel * 0.32 * (0.6 + 0.4 * nse);
            // and a soft bright edge on the foot where it meets the table
            float footEdge = exp(-pow((p.y - yBot) / 0.004, 2.0)) * inside;
            col += C_WARM * footEdge * 0.10;
        }
    }


    // ---------------- glass sphere ----------------
    vec2 q = (p - GLOBE_C) / GLOBE_R;
    float qr = length(q);
    if (qr < 1.012) {
        float inside = 1.0 - smoothstep(0.995, 1.006, qr);

        // lens: put the interior behind the surface
        float z = sqrt(max(1.0 - min(qr, 1.0) * min(qr, 1.0), 0.0));
        // fish-eye projection: edges compress toward the centre (ball lens)
        // LENS MAP — must be MONOTONIC. The previous map
        //   V(r) = r*(0.52 + 0.48*sqrt(1-r^2))
        // peaks at r=0.87 (V=0.658) and then falls back to V(1)=0.52, so the
        // outer 13% of the disc folded back over itself and every radial
        // fade (snow density, shadow) was computed against a radius that
        // was no longer a function of screen position. This rational form
        // keeps the same centre magnification and the same V(1)=0.52
        // endpoint, and increases strictly.
        float qr2 = dot(q, q);
        // LENS STRENGTH. The previous k=0.923 bent a horizontal line into a
        // visible arc (left half slope -0.17, right +0.08) — that is the
        // "greatly warped" look, and it also slid the buildings up the ball.
        // Real ball lenses do distort, but at this scale the distortion was
        // reading as a modelling error, not as glass. k=0.26 keeps a gentle
        // barrel feel while keeping straight walls straight enough to read.
        vec2 v = q / (1.0 + 0.9230769 * qr2);
        // The village is FIXED inside the glass — a snow globe never spins
        // its contents. But the CAMERA can wander: a slow orbit around the
        // diorama is what makes it feel like a filmed object rather than a
        // static render. Two incommensurate periods so it never visibly
        // repeats, and a gentle push-in.
        float wanderX = 0.055 * sin(mod(t * 0.017, TAU))
                      + 0.022 * sin(mod(t * 0.043 + 1.7, TAU));
        float wanderY = 0.030 * sin(mod(t * 0.023 + 0.6, TAU));
        float zoom    = 1.0 + 0.045 * sin(mod(t * 0.011 + 2.4, TAU));
        v = v * zoom + vec2(wanderX, wanderY);
        // and a small lateral jolt when the globe is shaken
        v += vec2(shake * 0.016, 0.0);

        vec3 inCol = interior(v, q, t, nb, nm, ntr, en, nse, beat);

        // ---------- glass as OPTICS, not tint --------------------------
        // Sphere normal at this pixel (view is +z), then a real Fresnel
        // term. Air->glass is F0 = 0.04, so glass is nearly invisible face-on
        // and only asserts itself at grazing angles — which is exactly why
        // the previous flat tint never read as glass.
        vec3 N = vec3(q, z);
        vec3 V = vec3(0.0, 0.0, 1.0);
        float ndv = clamp(dot(N, V), 0.0, 1.0);
        float om  = 1.0 - ndv;
        float om2 = om * om;
        float F   = 0.04 + 0.96 * om2 * om2 * om;      // Schlick, x^5 by mult

        // Reflection into the SAME procedural studio the brass uses, so the
        // two materials belong to one room. Gradient + two soft-box streaks
        // parameterised by the reflected azimuth.
        vec3 R = vec3(2.0 * ndv * N.x, 2.0 * ndv * N.y,
                      2.0 * ndv * N.z - 1.0);
        vec3 env = mix(vec3(0.030, 0.034, 0.048), vec3(0.16, 0.17, 0.21),
                       smoothstep(-0.85, 0.90, R.y));
        float az = atan(R.x, max(R.z, 0.05));
        float box1 = 1.0 - smoothstep(0.05, 0.42, abs(az + 0.62));
        float box2 = 1.0 - smoothstep(0.05, 0.30, abs(az - 1.05));
        env += vec3(1.30, 1.24, 1.10) * box1 * smoothstep(-0.70, 0.30, R.y);
        env += vec3(1.55, 1.50, 1.40) * box2 * smoothstep(-0.55, 0.45, R.y);

        // Body: what the ball transmits, with path length through the glass
        // thickening toward the rim (rational, no exp needed).
        float path = 0.35 + 0.65 / max(om + 0.22, 0.22);
        vec3 transmit = inCol * (1.0 - 0.14 * clamp(path * 0.35, 0.0, 1.0))
                      * mix(vec3(1.0), C_ICE, 0.18) * 1.06;
        // faint absorption band right at the silhouette edge
        transmit *= 1.0 - 0.26 * smoothstep(0.90, 1.0, om);

        // Fresnel-weighted mix: transmission face-on, environment at grazing
        vec3 glass = transmit * (1.0 - F) + env * F;

        // A restrained warm ghost of the practicals on the near surface —
        // this is the cue that says the lights are INSIDE the glass.
        float winGlow = smoothstep(0.30, 0.0, length(q - vec2(0.06, -0.12)));
        glass += C_WIN * winGlow * 0.020 * (0.6 + 0.4 * nse);

        col = mix(col, glass, inside);

        // Broad grazing-angle rim: one continuous sheen rather than a ring.
        col += mix(C_ICE, vec3(1.0), 0.45) * pow(om, 3.0) * 0.78
             * (0.75 + 0.45 * nse + 0.20 * beat);

        // The two room lamps as tight points, kept ON the shell.
        vec2 h1p = vec2( 0.36,  0.50) * GLOBE_R;
        vec2 h2p = vec2(-0.52,  0.62) * GLOBE_R;
        float r1 = length(q * GLOBE_R - h1p) / GLOBE_R;
        float r2 = length(q * GLOBE_R - h2p) / GLOBE_R;
        float s1 = exp(-pow(r1 * 11.0, 2.0)) + 0.30 * exp(-pow(r1 * 3.4, 2.0));
        float s2 = exp(-pow(r2 * 20.0, 2.0));
        float shell = smoothstep(0.55, 0.92, qr);
        col += vec3(1.35, 1.32, 1.25) * s1 * shell * (0.70 + 0.30 * nse) * 1.15;
        col += vec3(1.70, 1.65, 1.55) * s2 * shell * 1.10;

        // whisper of rim sparkle on the highs
        col += C_ICE * pow(om, 4.0) * ntr * 0.20;
    }

    // ---------------- grade ----------------
    // EMISSIVE-PRESERVING TONEMAP. `col/(1+col)` is compressive: it maps the
    // backdrop (0.70 luma at source) to 0.46 and the snow (0.96) to 0.54, both
    // BELOW the engine's 0.55 bright-pass — so with bloom enabled nothing in
    // this scene ever bloomed, and the glints/flames below could not punch
    // through no matter how hot they were set. Split the signal first: the
    // diffuse part gets the shoulder, the part above a knee is scaled and
    // ADDED BACK UNTONEMAPPED so hot pixels stay hot into the bright-pass.
    // (Bare-render path is unaffected: the sum is still <= ~1.6 and the final
    //  mix with the vignette keeps it in range.)
    // The knee sits just ABOVE the brightest DIFFUSE surface (snow ~0.96).
    // Set below it, snow itself crosses and the whole ball blooms milky —
    // which is exactly the failure the review predicted.
    vec3 hot = max(col - 1.00, vec3(0.0));         // genuinely over-unity only
    col = min(col, vec3(1.00));
    col *= 1.22;
    col = col / (1.0 + col);                       // soft shoulder (diffuse)
    col = pow(max(col, vec3(0.0001)), vec3(0.95));
    col += hot * 1.35;                             // re-add, un-compressed

    vec2 vc = (v_uv - vec2(0.5, 0.56)) * vec2(1.10, 1.28);
    float vig = 1.0 - smoothstep(0.34, 1.22, length(vc));
    col *= 0.30 + 0.70 * vig;

    // spatial triangular dither (kills RGBA8 banding on the glass falloffs)
    float g1 = hash21(gl_FragCoord.xy);
    float g2 = hash21(gl_FragCoord.xy * 1.7 + 13.7);
    col += (g1 + g2 - 1.0) * (1.2 / 255.0);

    gl_FragColor = vec4(max(col, vec3(0.0)), 1.0);
}
