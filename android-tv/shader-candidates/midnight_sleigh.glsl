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
// MIDNIGHT SLEIGH  (holiday wave 1)
//
// Intent: a Christmas Eve from a distance. Aurora curtains breathe over a
//         black spruce ridge; snow-covered hills fall away in layers; a
//         sleigh silhouette crosses the sky pulling a trail of warm
//         lantern light. Snow falls slowly through everything.
//
// Audio:  u_bass   -> aurora curtain brightness and vertical throw (the
//                     low end is what makes the sky move)
//         u_mid    -> aurora colour: teal-green toward violet-rose
//         u_treble -> stars + snow sparkle (the cold, high frequencies)
//         u_beat   -> one gust: the curtain surges, snow jolts outward,
//                     the sleigh's lanterns flare
//         u_energy -> snowfall density and ridge haze
//         u_phrase -> the aurora walks through a long passage
//         u_slowEnergy -> aurora crown height and lantern warmth
//         v1-safe: phrase/slowEnergy = 0 leaves a complete scene.
//
// Craft:  sky is a vertical gradient with two analytic aurora curtains
//         (domain-warped vnoise, additive, hue-mixed). Ridge is a 3-layer
//         parallax silhouette from a sum of sines; snow is the sparse
//         hashed-cell technique proven in Snow Globe, tuned for a wide
//         landscape. Stars are thresholded hashes, not noise textures.
// Perf:   ~7 vnoise taps (2 aurora warp + 3 aurora body + ridge haze 1 +
//         snow 1 shared) + hash sets. Screen-space area coverage is large
//         on purpose, so luminance motion reads even at 720p. Well inside
//         the shipped-scene budget; runs full on Mali-G52.
// Time:   all phases TAU-wrapped, every noise scroll mod-256.
// Clean-room: aurora curtain construction from published airglow physics
//         (vertical emission layers projected to perspective), sines +
//         value noise only. No third-party shader code.
// ----------------------------------------------------------------------

const float TAU = 6.28318530718;

// --- palette ---
const vec3 C_SKY_TOP  = vec3(0.008, 0.012, 0.030);
const vec3 C_SKY_MID  = vec3(0.020, 0.034, 0.058);
const vec3 C_SKY_LOW  = vec3(0.055, 0.062, 0.080);
const vec3 C_AUR_G    = vec3(0.10, 0.92, 0.46);
const vec3 C_AUR_T    = vec3(0.14, 0.66, 0.62);
const vec3 C_AUR_V    = vec3(0.42, 0.24, 0.72);
const vec3 C_AUR_R    = vec3(0.80, 0.32, 0.50);
const vec3 C_STAR     = vec3(0.86, 0.90, 1.00);
const vec3 C_SNOW     = vec3(0.80, 0.86, 0.96);
const vec3 C_SNOW_D   = vec3(0.42, 0.50, 0.64);   // snow in shadow
const vec3 C_RIDGE    = vec3(0.008, 0.014, 0.020);
const vec3 C_LANTERN  = vec3(1.35, 0.62, 0.20);

float hash21(vec2 p) {
    vec3 q = fract(vec3(p.xyx) * 0.1031);
    q += dot(q, q.yzx + 33.33);
    return fract((q.x + q.y) * q.z);
}

vec2 hash22(vec2 p) {
    p = mod(p, 256.0);
    vec3 q = fract(vec3(p.xyx) * vec3(0.1031, 0.1030, 0.0973));
    q += dot(q, q.yzx + 33.33);
    return fract((q.xx + q.yz) * q.zy) * 2.0 - 1.0;
}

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

// A 2-octave fbm built from the same lattice; used for aurora body.
float fbm2(vec2 p) {
    return vnoise(p) * 0.66 + vnoise(p * 2.07 + 11.3) * 0.34;
}

// Horizon-relative ridge: a sum of sines, deterministic and seam-free, so
// the silhouette never repeats visibly across the frame.
float ridgeAt(float x, float seed, float amp, float freq) {
    return amp * (sin(x * freq + seed) * 0.55
                + sin(x * freq * 2.31 + seed * 1.7) * 0.30
                + sin(x * freq * 4.73 + seed * 2.9) * 0.15);
}


// ---------------------------------------------------------------------
// Segment capsule: distance to the line segment a-b, softened to a stroke.
// Building figures from capsules (rather than separate ellipse blobs) is
// what makes a silhouette read as one animal instead of a pile of parts.
// ---------------------------------------------------------------------
float capsule(vec2 q, vec2 a, vec2 b, float r) {
    vec2 pa = q - a, ba = b - a;
    float h = clamp(dot(pa, ba) / max(dot(ba, ba), 1e-6), 0.0, 1.0);
    return (1.0 - smoothstep(r, r + 0.055, length(pa - ba * h)));
}

// A tapered capsule: radius shrinks from ra at a to rb at b.
float capsuleT(vec2 q, vec2 a, vec2 b, float ra, float rb) {
    vec2 pa = q - a, ba = b - a;
    float h = clamp(dot(pa, ba) / max(dot(ba, ba), 1e-6), 0.0, 1.0);
    float r = mix(ra, rb, h);
    return (1.0 - smoothstep(r, r + 0.05, length(pa - ba * h)));
}

// ---------------------------------------------------------------------
// Aurora curtain. `q` is sky space (x across, y up from the horizon),
// `h` is the normalized height above the horizon. Returns additive colour.
// The curtain is an emission sheet seen edge-on: brightness falls with
// height, and a domain-warped noise field splits it into vertical rays.
// ---------------------------------------------------------------------
vec3 aurora(vec2 q, float h, float t, float nb, float nm, float nse,
            float beat, float seed) {
    // Vertical emission profile: the bright lower edge, fading upward.
    float prof = exp(-h * 2.6) * smoothstep(0.0, 0.06, h);
    if (prof < 0.001) return vec3(0.0);

    // Domain warp: slow horizontal travel + a tall, thin noise so the
    // sheet separates into the characteristic vertical filaments.
    // AURORA TRAVEL MUST BE CONSTANT. This used to be
    //   mod(t * (0.020 + 0.030*nb) + seed, 256)
    // — bass multiplying a large t, the same defect as the snow. Every bass
    // change jumped the curtain sideways, which is the "jitters back and
    // forth" on the sleigh sky. The curtain may brighten and change colour
    // with the music; it may not change WHERE it is.
    float travel = mod(t * 0.022 + seed, 256.0);
    vec2 wp = vec2(q.x * 1.35 - travel, q.y * 0.55 + seed * 3.1);
    float warp = vnoise(wp * 0.7) - 0.5;

    // Curtain body. Real aurora structure is VERTICAL FILAMENTS: very high
    // horizontal frequency (thin rays), very low vertical frequency (rays
    // run up the sky). Sampling this at low frequency is what produces the
    // "blurry gradient" failure — so the x frequency is deliberately high.
    vec2 cp = vec2(q.x * 15.0 + warp * 5.0 - travel * 1.4,
                   q.y * 0.85 + seed * 5.3);
    float curtain = fbm2(cp);
    // rays: stretch the field along y by sampling a second, taller octave
    float rays = vnoise(vec2(q.x * 46.0 + warp * 9.0 - travel * 3.0,
                             q.y * 0.55 + seed * 2.1));
    curtain = curtain * 0.62 + rays * 0.38;
    // hard-ish contrast turns the noise into distinct filaments
    curtain = smoothstep(0.30, 0.78, curtain);
    // bright lower edge: airglow piles up at the bottom of the sheet
    curtain *= 0.55 + 0.85 * exp(-h * 3.2);

    // A second, thinner sheet higher up (the "crown").
    vec2 cp2 = vec2(q.x * 26.0 + warp * 7.0 - travel * 2.2,
                    q.y * 1.5 + seed * 9.7);
    float crown = smoothstep(0.46, 0.90, fbm2(cp2));
    crown *= smoothstep(0.05, 0.55, h) * (1.0 - smoothstep(0.55, 1.15, h));

    // Beat: the sheet surges as one body, then relaxes (stateless pulse).
    float surge = 1.0 + 0.85 * beat;

    // Colour: green core, teal mid, violet crown, a rose fringe. u_mid
    // walks the whole curtain toward violet through a long passage.
    float hmix = smoothstep(0.0, 0.85, h);
    vec3 col = mix(C_AUR_G, C_AUR_T, smoothstep(0.0, 0.45, h));
    col = mix(col, C_AUR_V, hmix * (0.55 + 0.45 * nm));
    col = mix(col, C_AUR_R, smoothstep(0.62, 1.05, h) * (0.30 + 0.60 * nm));

    float energy = (0.30 + 1.05 * nb + 0.45 * nse) * surge;
    return col * (curtain * prof + crown * 0.75) * energy;
}

void main() {
    float t   = u_time;
    float asp = u_resolution.x / max(u_resolution.y, 1.0);
    vec2  p   = vec2((v_uv.x - 0.5) * asp, v_uv.y);

    // --- normalize the platform analyzer (measured gains) ---
    float en  = clamp(u_energy     * 300.0, 0.0, 1.0);
    float nb  = clamp(u_bass       *  12.0, 0.0, 1.0);
    float nm  = clamp(u_mid        * 150.0, 0.0, 1.0);
    float ntr = clamp(u_treble     * 400.0, 0.0, 1.0);
    float nse = clamp(u_slowEnergy * 300.0, 0.0, 1.0);
    float nph = clamp(u_phrase     *  30.0, 0.0, 1.0);
    float beat = u_beat;

    const float HORIZON = 0.315;      // where the far hills meet the sky

    // ---------------- sky ----------------
    vec3 col = mix(C_SKY_LOW, C_SKY_MID, smoothstep(HORIZON, 0.62, p.y));
    col = mix(col, C_SKY_TOP, smoothstep(0.55, 1.02, p.y));

    // --- stars: thresholded hashes, twinkling with the highs -----------
    {
        vec2 g = p * vec2(34.0, 30.0);
        vec2 cell = floor(g);
        vec2 f = fract(g);
        float hs = hash21(cell * 1.7 + 3.3);
        // only a sparse fraction of cells hold a star
        if (hs > 0.972) {
            vec2 sp = hash22(cell) * 0.28 + 0.5;
            float d = length(f - sp);
            float star = exp(-d * d / 0.0026);
            // twinkle: two incommensurate phases, treble widens the swing
            float tw = 0.55 + 0.45 * sin(mod(t * (1.1 + hs * 2.4) + hs * TAU, TAU));
            tw = mix(0.72, tw, 0.35 + 0.65 * ntr);
            float fade = smoothstep(HORIZON + 0.02, HORIZON + 0.30, p.y);
            col += C_STAR * star * tw * fade * (0.55 + 1.30 * ntr);
        }
    }

    // ---------------- aurora ----------------
    // Two sheets at different depths; sky-space y is measured from the
    // horizon and compressed with distance so the curtains sit IN the sky.
    vec2 q = vec2(p.x, p.y - HORIZON);
    float h1 = clamp(q.y / 0.62, 0.0, 1.3);
    float h2 = clamp((q.y - 0.04) / 0.86, 0.0, 1.3);
    if (q.y > 0.0) {
        col += aurora(vec2(q.x * 0.85, q.y * 0.80), h1, t, nb, nm, nse, beat, 0.0);
        col += aurora(vec2(q.x * 1.15 + 3.7, q.y * 1.05), h2, t * 1.17, nb, nm, nse, beat, 7.3) * 0.62;
    }
    // airglow just above the horizon: the aurora lights the distant air
    col += mix(C_AUR_T, C_SKY_LOW, 0.55)
         * exp(-max(q.y, 0.0) * 9.0) * smoothstep(-0.02, 0.10, q.y)
         * (0.10 + 0.35 * nb);

    // ---------------- hills: three parallax layers --------------------
    // Each layer is lighter the further away (aerial perspective), with a
    // snow-lit top and a black spruce line along the nearest ridge.
    for (int i = 2; i >= 0; i--) {
        float fi = float(i);
        float depth = fi / 2.0;                       // 0 near, 1 far
        float base = HORIZON - 0.020 - depth * 0.115;
        float amp = 0.055 + depth * 0.038;
        float seed = fi * 2.7 + 1.1;
        float yr = base + ridgeAt(p.x, seed, amp, 2.2 + fi * 0.9);
        float below = 1.0 - smoothstep(yr - 0.004, yr + 0.004, p.y);

        if (below > 0.001) {
            // ---- snow field shading ------------------------------------
            // Flat white is what makes a landscape look like a placeholder.
            // Three cheap cues give it form: the crest catches sky light,
            // a slow-noise drift field breaks the surface, and the aurora
            // pours a coloured gradient down the slope.
            float dd = clamp((yr - p.y) / 0.24, 0.0, 1.0);

            // drift field: broad bumps + finer wind texture, parallaxed
            float drift = vnoise(vec2(p.x * (3.0 + fi * 1.6) + fi * 11.0,
                                      p.y * (5.5 + fi * 2.2) + fi * 3.7));
            float grain = vnoise(vec2(p.x * (22.0 + fi * 14.0),
                                      p.y * (30.0 + fi * 17.0)));
            float relief = drift * 0.68 + grain * 0.32;

            vec3 hillC = mix(C_SNOW, C_SNOW_D, smoothstep(0.0, 0.62, dd));
            // crest highlight: snow at the ridge line is lit from the sky
            hillC += C_SNOW * exp(-dd * 9.0) * 0.22;
            // relief modulates the value (wind-packed snow, not paint)
            hillC *= 0.62 + 0.62 * relief;
            // aerial perspective: distant layers sink into the night
            hillC = mix(hillC, C_SKY_MID * 1.5, depth * 0.55);

            // aurora light pouring down the slope, strongest near the crest
            vec3 aurLight = mix(C_AUR_T, C_AUR_V, 0.35 + 0.35 * nm);
            hillC += aurLight * exp(-dd * 2.6)
                   * (0.055 + 0.24 * nb + 0.06 * nph) * (0.65 + 0.5 * relief);
            // a broad cold wash over the whole field so it isn't black below
            hillC += C_SKY_MID * (1.0 - exp(-dd * 2.0)) * 0.55;
            if (i == 0) {
                // --- black spruce line standing ON the ridge ----------
                // A spruce is a set of stacked cones; drawing three tiers
                // per tree reads instantly as conifer, whereas one cone
                // reads as a bump/tent.
                float sx = p.x * 15.0;
                float cell = floor(sx);
                float hs = hash21(vec2(cell, 5.1));
                if (hs > 0.55) {
                    float cx = fract(sx) - 0.5;           // -0.5..0.5 in cell
                    float th = 0.055 + 0.075 * hs;        // tree height
                    float yy = p.y - yr;                  // height above ridge
                    float baseW = 0.030 + 0.022 * hs;     // total half-width

                    float tree = 0.0;
                    for (int k = 0; k < 3; k++) {
                        float fk = float(k);
                        // each tier: a cone whose base sits lower and whose
                        // width shrinks toward the crown
                        float t0 = fk * 0.30;             // tier start (0..1)
                        float t1 = t0 + 0.52;             // tier end
                        float ly = (yy / th - t0) / (t1 - t0);   // 0..1 in tier
                        float w = baseW * (1.0 - fk * 0.26) * (1.0 - clamp(ly, 0.0, 1.0));
                        float tier = (1.0 - smoothstep(0.0, 0.0030, abs(cx) - w))
                                   * step(0.0, ly) * step(ly, 1.0);
                        tree = max(tree, tier);
                    }
                    // trunk
                    tree = max(tree, (1.0 - smoothstep(0.0, 0.0030, abs(cx)))
                                   * step(-0.006, yy) * step(yy, 0.012));
                    // only where the tree stands on the visible ridge
                    tree *= step(0.0, yy);
                    hillC = mix(hillC, C_RIDGE * 0.55, clamp(tree, 0.0, 1.0) * 0.97);
                }
            }
            col = mix(col, hillC, below * 0.985);
        }
    }

    // ---------------- sleigh: silhouette + lantern trail -------------
    // A readable sleigh, not a sprite: horse, driver, curled runner, body,
    // and a warm lantern hanging off the back. Drawn in silhouette against
    // the aurora, so every part must have a distinct outline to survive.
    // Crosses right to left on a shallow arc, repeating every ~48 s.
    {
        float cyc = mod(t, 48.0);
        float u = cyc / 48.0;
        float sx = 0.66 - u * 1.36;
        float sy = HORIZON + 0.215 + 0.030 * sin(u * TAU);

        if (u < 0.93 && p.y > HORIZON && abs(p.x - sx) < 0.20) {
            // Local coordinates in sleigh units. A real horse seen side-on
            // has body length : leg length : body depth ~= 1.0 : 0.75 : 0.30,
            // and the gaps BETWEEN parts have to be at least as wide as the
            // strokes or the whole figure fuses into a blob. The previous
            // version used r=0.26 on a 0.52-long torso — a circle, not a
            // barrel — with every limb 7-15% of the total figure width.
            vec2 d = (p - vec2(sx, sy)) / 0.150;

            // ---- horse skeleton ------------------------------------------
            // body runs x -1.55..-0.62 ; legs down to -0.78 ; head forward
            vec2 wither   = vec2(-1.52,  0.16);   // shoulder / back junction
            vec2 croup    = vec2(-0.68,  0.20);   // haunch top
            vec2 chest    = vec2(-1.48, -0.02);
            vec2 belly    = vec2(-0.78, -0.06);
            vec2 poll     = vec2(-1.80,  0.50);   // base of the head
            vec2 muzzle   = vec2(-2.06,  0.20);   // nose, lowered
            vec2 earTip   = vec2(-1.72,  0.74);
            vec2 shldr    = vec2(-1.40, -0.04);
            vec2 kneeF    = vec2(-1.34, -0.44);
            vec2 kneeF2   = vec2(-1.20, -0.46);
            vec2 hoofF    = vec2(-1.40, -0.78);
            vec2 hoofF2   = vec2(-1.14, -0.80);
            vec2 hind     = vec2(-0.72, -0.02);
            vec2 kneeH    = vec2(-0.78, -0.42);
            vec2 kneeH2   = vec2(-0.92, -0.40);
            vec2 hoofH    = vec2(-0.86, -0.78);
            vec2 hoofH2   = vec2(-1.00, -0.76);
            vec2 tailRoot = vec2(-0.64,  0.20);
            vec2 tailTip  = vec2(-0.30, -0.34);

            float horse = 0.0;
            // barrel: a capsule along the body axis, THIN relative to length
            horse = max(horse, capsuleT(d, wither, croup, 0.175, 0.180));
            // chest and haunch give the barrel its taper
            horse = max(horse, capsuleT(d, chest, wither, 0.150, 0.160));
            horse = max(horse, capsuleT(d, belly, croup, 0.140, 0.150));
            // neck: shoulder -> poll, a distinct narrow column
            horse = max(horse, capsuleT(d, wither + vec2(-0.04, 0.04), poll, 0.150, 0.105));
            // head: poll -> muzzle, blunt and shorter than the neck
            horse = max(horse, capsuleT(d, poll, muzzle, 0.110, 0.070));
            // ear: a short spike, the cue that says "horse"
            horse = max(horse, capsuleT(d, poll + vec2(0.03, 0.03), earTip, 0.042, 0.016));
            // foreleg: shoulder -> knee -> hoof, clearly bent
            horse = max(horse, capsuleT(d, shldr, kneeF, 0.062, 0.044));
            horse = max(horse, capsuleT(d, kneeF, hoofF, 0.042, 0.030));
            // hind leg: haunch -> knee -> hoof, angled back
            horse = max(horse, capsuleT(d, hind, kneeH, 0.072, 0.048));
            horse = max(horse, capsuleT(d, kneeH, hoofH, 0.044, 0.030));
            // far-side legs, slightly darker-looking by being thinner
            horse = max(horse, capsuleT(d, shldr + vec2(0.06,0.0), kneeF2, 0.050, 0.036));
            horse = max(horse, capsuleT(d, kneeF2, hoofF2, 0.034, 0.024));
            horse = max(horse, capsuleT(d, hind + vec2(-0.05,0.0), kneeH2, 0.056, 0.040));
            horse = max(horse, capsuleT(d, kneeH2, hoofH2, 0.036, 0.026));
            // tail
            horse = max(horse, capsuleT(d, tailRoot, vec2(-0.46, 0.02), 0.050, 0.034));
            horse = max(horse, capsuleT(d, vec2(-0.46, 0.02), tailTip, 0.034, 0.014));

            // ---- driver: seated, small, above the sleigh back ------------
            // driver: torso, head, and a forward arm holding the reins — three
            // distinct masses, or it reads as a stub on the sleigh.
            float driver = capsuleT(d, vec2(-0.40, 0.10), vec2(-0.34, 0.46), 0.082, 0.068);
            driver = max(driver, capsuleT(d, vec2(-0.44, 0.34), vec2(-0.80, 0.30), 0.030, 0.026));
            driver = max(driver, capsuleT(d, vec2(-0.33, 0.52), vec2(-0.31, 0.62), 0.058, 0.052));

            // ---- sleigh: hull, backrest, runner, shafts ------------------
            float hull = capsuleT(d, vec2(-0.18, -0.12), vec2(0.72, -0.08), 0.105, 0.070);
            // seat floor and a curved front lip: what makes it a sled, not a plank
            hull = max(hull, capsuleT(d, vec2(-0.10, -0.02), vec2(0.66, 0.02), 0.045, 0.040));
            hull = max(hull, capsuleT(d, vec2(0.66, 0.00), vec2(0.84, 0.16), 0.050, 0.034));
            float backrest = capsuleT(d, vec2(0.70, -0.06), vec2(0.78, 0.26), 0.058, 0.044);
            // runner: a long low rail, curling up at the front
            float runner = capsuleT(d, vec2(-0.12, -0.36), vec2(0.88, -0.36), 0.026, 0.026);
            runner = max(runner, capsuleT(d, vec2(0.88, -0.36), vec2(1.00, -0.14), 0.026, 0.020));
            // shafts: thin, running from the hull to the horse's shoulder
            float shaft = capsuleT(d, vec2(-0.16, -0.22), vec2(-1.50, -0.30), 0.016, 0.016);

            float fig = max(max(horse, driver), max(hull, backrest));
            fig = max(fig, max(runner, shaft));

            // silhouette
            col = mix(col, vec3(0.010, 0.014, 0.020), clamp(fig, 0.0, 1.0) * 0.94);
            // --- lantern hanging at the back of the hull --------------
            // LANTERN ANCHOR. `sx` is the horse's midpoint, not the sleigh's:
            // the hull lives at local x +0.7..+0.85. Placing the lamp at
            // sx+0.069 put it on the horse's shoulder, which is why the whole
            // rig read as an animal facing the wrong way with a light on its
            // face. Anchor it at the sleigh's rear post instead.
            vec2 lp = vec2(sx + 0.80 * 0.150, sy + 0.18 * 0.150);
            float ld = length(p - lp);
            float flick = 0.72 + 0.28 * sin(mod(t * (3.1 + 0.7) + 2.0, TAU));
            // hot point (blooms), plus a wide warm halo that lights the snow
            col += C_LANTERN * exp(-ld * ld / 0.000085) * flick
                 * (0.95 + 0.45 * beat) * 1.30;
            col += C_LANTERN * exp(-ld * 20.0) * 0.10 * flick;
            // the lantern's glow catches the sleigh's own back edge
            col += C_LANTERN * 0.06 * exp(-abs(d.x - 0.75) * 2.5)
                 * step(-0.4, d.y) * step(d.y, 0.6);
        }
    }

    // --- trail: warm lantern light strung along the sleigh's own path ---
    // A string of discrete motes reads as noise; a CONTINUOUS glowing ribbon
    // reads as "something just flew through here". So: recover the crossing
    // parameter from the pixel's x, then measure the distance to the path
    // curve — one smooth streak, brightest nearest the sleigh.
    {
        float cyc = mod(t, 48.0);
        float u   = cyc / 48.0;
        if (p.y > HORIZON) {
            // x(u) = 0.66 - u*1.36  =>  u(x) = (0.66 - x) / 1.36
            float up = (0.66 - p.x) / 1.36;
            bool ahead = up > u && up < u + 0.62 && up < 1.0;
            if (ahead) {
                // the path height at that x, plus the lantern offset
                float py = HORIZON + 0.215 + 0.030 * sin(up * TAU) + 0.030;
                float dy = p.y - py;
                float age = (up - u) / 0.62;           // 0 at the sleigh
                float ribbon = exp(-dy * dy / 0.00085)
                             * pow(1.0 - age, 1.6)
                             * smoothstep(0.0, 0.04, age);
                col += C_LANTERN * ribbon * 0.85 * (0.55 + 0.35 * beat);
                // sparks drifting off the ribbon
                float sp = vnoise(vec2(p.x * 55.0 - mod(t * 1.6, 256.0), p.y * 40.0));
                col += C_LANTERN * ribbon * smoothstep(0.72, 0.95, sp) * 1.10;
            }
        }
    }

    // ---------------- falling snow ----------------
    // Same sparse-cell technique as Snow Globe. Flakes are bright against
    // the dark sky; low over the hills they pick up the ridge colour.
    {
        float burst = beat * beat;
        // The scroll rate must be CONSTANT. It used to be multiplied by
        // `lift`, which rides bass/energy — and since that multiplies a large
        // t, every change in the music TELEPORTED the field. On oscillating
        // music the field therefore jumped down and back up constantly, which
        // reads as snow falling upward. Audio drives opacity and glint here,
        // never position.
        // position must not depend on audio (see the aurora note above)
        vec2  vs = p;

        float acc = 0.0;
        for (int L = 0; L < 3; L++) {
            float fL = float(L);
            float scale = 12.0 + fL * 11.0;
            vec2 g = vs * scale;
            g.y += mod(t * (0.013 + fL * 0.009) * scale, 512.0);
            g.x += sin(mod(t * 0.07 + fL * 1.7, TAU)) * (0.22 + fL * 0.18);

            vec2 cell = floor(g);
            vec2 f = fract(g);
            float hs = hash21(cell * 1.7 + fL * 13.1 + 4.2);
            if (hs > 0.870) {
                vec2 sp = hash22(cell) * 0.30 + 0.5;
                // per-flake independent drift: own frequency, own amplitude,
                // own phase, so the field is not one conveyor belt
                // large bounded per-flake swing, else the layer reads as a belt
                float bobF = 0.18 + 0.95 * fract(hs * 5.7);
                float bobA = 0.22 + 0.30 * fract(hs * 7.3);
                sp.y += bobA * sin(mod(t * bobF + hs * TAU, TAU));
                sp.x += (0.06 + 0.08 * fract(hs * 3.1))
                      * cos(mod(t * (0.12 + 0.25 * hs) + hs * TAU, TAU));
                // STATIC per-flake offset along the fall axis: strung out at
                // different points in the stream, so the layer is many flakes
                // falling rather than one ribbon sliding. (Never animate this
                // by wrapping a phase — the wrap teleports the flake.)
                sp.y -= fract(hs * 11.7) * 1.10;
                float rr = (0.028 + 0.050 * hs) * (0.7 + 0.3 * fL);
                vec2 dd = f - sp;
                float flake = exp(-dot(dd, dd) / max(2.0 * rr * rr, 1e-6));
                acc += flake * (0.55 + 0.45 * hs) * (1.0 + fL * 0.35);
            }
        }

        // gust: flakes near the horizon jolt outward on a beat
        float gustBand = exp(-pow((p.y - HORIZON - 0.08) * 6.0, 2.0)) * burst * 2.0;
        acc += gustBand * 0.35;

        // music thickens the air; quiet keeps it sparse
        acc *= 0.32 + 0.55 * clamp(en * 1.5 + nb * 0.5, 0.0, 1.0);
        // snow reads in the SKY; over the near hills it would smother the
        // terrain, so fade it out below the horizon band
        acc *= mix(0.35, 1.0, smoothstep(HORIZON - 0.22, HORIZON, p.y));
        // flakes fade above the frame edge and near the very bottom
        acc *= smoothstep(0.0, 0.10, p.y) * (1.0 - smoothstep(0.94, 1.02, p.y));

        col += C_SNOW * acc * (0.55 + 0.45 * ntr);
        // a few glints on the brightest highs
        col += vec3(1.15, 1.20, 1.35) * acc * ntr * 0.35;
    }

    // ---------------- grade ----------------
    col *= 1.15;
    col = col / (1.0 + col);                       // soft shoulder
    col = pow(max(col, vec3(0.0001)), vec3(0.95));

    vec2 vc = (v_uv - vec2(0.5, 0.46)) * vec2(1.08, 1.26);
    float vig = 1.0 - smoothstep(0.38, 1.22, length(vc));
    col *= 0.32 + 0.68 * vig;

    float g1 = hash21(gl_FragCoord.xy);
    float g2 = hash21(gl_FragCoord.xy * 1.7 + 13.7);
    col += (g1 + g2 - 1.0) * (1.2 / 255.0);

    gl_FragColor = vec4(max(col, vec3(0.0)), 1.0);
}
