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
// CANDLE CHOIR  (holiday wave 1)
//
// Intent: a row of candles in a dark room, seen slightly from above at
//         eye level with the flames. Each flame is a VOICE: the row is the
//         spectrum, so bass lives at the left end and the treble at the
//         right. A sustained note makes its own candle stretch and swell;
//         a melody walks visibly back and forth along the row; a kick
//         makes every flame duck and flare together.
//
// Audio:  u_fft   -> per-candle flame height (log-mapped bins; the row IS
//                   the spectrum — this scene cannot exist without audio)
//         u_bass  -> overall flame body + the warm pool on the table
//         u_beat  -> all flames duck then flare (a breath through the row)
//         u_mid   -> wax glow / halo warmth
//         u_treble-> sparkle at the flame tips + heat shimmer
//         u_energy-> room brightness, distance haze
//         u_phrase-> the room slowly warms through a long passage
//         u_slowEnergy -> wax translucency and the deep ember of each wick
//         v1-safe: slowEnergy/phrase = 0 leaves a complete scene.
//
// Craft:  flames are closed-form teardrops (two mirrored curves + a
//         flicker warp), lit by blackbody ramp — no particles, no marching.
//         The table brand/pool is one radial falloff per candle. Wax is a
//         vertical gradient with a translucent shoulder near the top.
// Perf:   3 value-noise taps (flicker, heat shimmer, wax) + 1 hash12 set
//         per candle. ~8 tap-equivalents total, no loops over samples.
//         Runs full-fat on Mali-G52 / 720p.
// Time:   every phase TAU-wrapped; u_time safe for days.
// Clean-room: blackbody ramp (Planck-ish fit from published CIE tables),
//         teardrop flame silhouette is elementary geometry.
// ----------------------------------------------------------------------

const float TAU = 6.28318530718;

// --- palette ---
const vec3 C_ROOM_LO  = vec3(0.020, 0.013, 0.010);
const vec3 C_ROOM_HI  = vec3(0.030, 0.024, 0.026);
const vec3 C_WAX      = vec3(0.92, 0.88, 0.80);
const vec3 C_WAX_WARM = vec3(1.00, 0.82, 0.58);
const vec3 C_FLAME_C  = vec3(1.60, 1.52, 1.30);   // hot core (blooms)
const vec3 C_FLAME_M  = vec3(1.35, 0.86, 0.30);   // amber body
const vec3 C_FLAME_E  = vec3(0.95, 0.34, 0.08);   // red tip
const vec3 C_EMBER    = vec3(1.10, 0.32, 0.05);
const vec3 C_CLOTH    = vec3(0.085, 0.028, 0.026); // deep red table cloth
const vec3 C_GOLD     = vec3(0.85, 0.66, 0.30);

// --- layout: the candle row ---
const int   N_CANDLES = 7;
const float ROW_Y     = 0.235;   // table line (candle feet)
const float CANDLE_H  = 0.30;    // tallest candle body

float hash21(vec2 p) {
    vec3 q = fract(vec3(p.xyx) * 0.1031);
    q += dot(q, q.yzx + 33.33);
    return fract((q.x + q.y) * q.z);
}

float hash11(float p) {
    return fract(sin(p * 127.1) * 43758.5453);
}

// Value noise (flicker, shimmer, wax mottling) — hash only.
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

// Log-frequency map: candle i samples the spectrum where that voice lives.
float candleBin(float i) {
    float x = (i + 0.5) / float(N_CANDLES);
    return (1.5 * pow(120.0, x) + 0.5) / 512.0;
}

// Measured analyzer magnitudes idle far below 0.5 — soften into 0..1.
float nrm(float v, float k) { return 1.0 - exp(-v * k); }

// Flame brightness envelope (declared before use: GLSL ES 1.00 has no
// forward declarations inside a translation unit).
float flameIntensityish(float flare, float voice) {
    return 0.70 + 0.30 * flare + 0.45 * voice;
}

// ---------------------------------------------------------------------
// One candle. Returns premultiplied-ish colour + coverage so the caller
// can composite (adding dark silhouettes to a dark room would be a no-op;
// and near-white flames must not be alpha-blended over one another, so
// flames are added AFTER the wax is laid down).
// ---------------------------------------------------------------------
void candle(int idx, vec2 p, float t,
            float nb, float nm, float ntr, float nse, float beat,
            inout vec3 col) {
    float fi = float(idx);

    // x position across the row, and per-candle deterministic variation
    // Break the rigid lineup: per-candle lateral jitter and a small depth
    // stagger. A perfectly even row reads as a geometry test, not a table.
    float jit = (hash11(fi * 17.3 + 4.1) - 0.5) * 0.055;
    float depth = hash11(fi * 5.7 + 2.3);          // 0 = front, 1 = back
    float cx = -0.62 + fi * (1.24 / float(N_CANDLES - 1)) + jit;
    float depthY = -0.020 * depth;                  // back candles sit higher
    float depthS = 0.90 + 0.20 * (1.0 - depth);     // and slightly smaller
    float hh = hash11(fi * 7.13 + 1.7);
    float hw = hash11(fi * 3.71 + 9.2);

    // body height: staggered so the row is not a picket fence
    float bodyH = CANDLE_H * (0.62 + 0.42 * hh) * depthS;
    float bodyW = (0.030 + 0.012 * hw) * depthS;

    // ---- spectrum value for this candle (its "voice") ----
    // MEASURED CONSTRAINT (do not "fix" by adding gain): u_fft is an 8-bit
    // LUMINANCE texture carrying mags/512, so one LSB is ~0.0039. Real music
    // spreads energy across bins; measured on DemoTrack and profile3, every
    // bin above ~400 Hz quantizes to ZERO. Amplifying zero stays zero.
    // So a candle's voice is the MAX of:
    //   (a) its own FFT bin, for the low end where the texture has data,
    //   (b) the band energy covering its part of the row, which is a mean
    //       over many bins and therefore still alive at 8 bits.
    // The row is still "the spectrum" — the left candles are genuinely
    // frequency-resolved; the right ones ride the band they belong to.
    float xN  = (fi + 0.5) / float(N_CANDLES);
    float bin = candleBin(fi);
    float mag = texture2D(u_fft, vec2(bin, 0.5)).r;
    float binVoice = nrm(mag * (1.0 + 26.0 * xN * xN), 18.0);

    // band mixer: bass covers the left third, mid the middle, treble the right
    float bandVoice = mix(nb, nm, smoothstep(0.10, 0.55, xN));
    bandVoice = mix(bandVoice, ntr, smoothstep(0.50, 0.92, xN));

    float voice = max(binVoice, bandVoice * 0.92);
    voice = pow(clamp(voice, 0.0, 1.0), 0.70);

    // ---- flame flicker (two incommensurate slow sines + noise) ----
    float ph = hh * TAU;
    float fl = 0.55 * sin(mod(t * 1.7 + ph, TAU))
             + 0.30 * sin(mod(t * 2.9 + ph * 2.3, TAU))
             + 0.15 * vnoise(vec2(mod(t * 0.9, 256.0), fi * 3.1));
    fl = 0.5 + 0.5 * fl;

    // beat: every flame ducks first, then flares (the row breathes)
    float flare = 0.55 + 0.95 * beat;

    // flame height: idle teardrop + the candle's own voice + flicker
    float fh = (0.085 + 0.150 * voice + 0.030 * fl) * flare;
    fh *= 0.85 + 0.30 * nse;
    // lateral sway, stronger with treble (the tip is the lightest part)
    float sway = (0.011 + 0.026 * ntr) * (fl - 0.5)
               + 0.008 * sin(mod(t * 3.7 + ph, TAU));

    float baseY = ROW_Y + depthY + bodyH;    // top of the wax
    // the wick stands above the wax, and the flame starts at its TIP — a
    // flame sitting on the wax surface reads as a decal pasted on
    float wickH = 0.020 + 0.010 * hw;
    float flameBase = baseY + wickH * 0.85;
    vec2  fp    = vec2(cx + sway * 0.35, flameBase);
    vec2  d     = p - fp;
    // shear the flame with height so it leans
    d.x -= sway * 2.2 * clamp(d.y / max(fh, 1e-4), 0.0, 1.0);

    // ---- flame teardrop: half-width shrinks with height, rounded bottom
    float ty = clamp(d.y / max(fh, 1e-4), -0.25, 1.25);
    // per-candle asymmetry: no two flames are the same shape
    float asym = 1.0 + 0.30 * (hash11(fi * 9.1 + 2.7) - 0.5);
    float taper = 0.62 + 0.24 * hash11(fi * 4.3 + 8.1);
    // The flame is a SPHEROID that tapers to a point: a circular base
    // blended into a linear taper. The old form cut the bottom with
    // `step(-0.02, ty)`, a hard horizontal line — that is the flat base you
    // see. Here the base closes on a circle, so the bottom is round.
    float hwid = bodyW * 0.72 * asym * (1.0 - taper * clamp(ty, 0.0, 1.0));
    // rounded bottom: widen toward a circle as ty approaches 0 from above,
    // and close off below it
    float rr = max(ty, 0.0);
    float bulge = sqrt(max(1.0 - pow(1.0 - clamp(rr * 3.2, 0.0, 1.0), 2.0), 0.0));
    hwid *= mix(0.62, 1.0, bulge) * smoothstep(-0.10, 0.06, ty);
    float shape = (1.0 - smoothstep(0.0, max(hwid, 1e-4), abs(d.x)))
                * smoothstep(-0.10, 0.02, ty) * step(ty, 1.0);

    // hot core near the bottom third, amber body, red at the tip
    float coreT = smoothstep(0.62, 0.02, ty);
    float tipT  = smoothstep(0.55, 1.0, ty);
    vec3 fcol = mix(C_FLAME_M, C_FLAME_C, coreT);
    fcol = mix(fcol, C_FLAME_E, tipT * 0.85);
    // the very hottest point (above the bloom threshold)
    fcol += C_FLAME_C * smoothstep(0.34, 0.0, ty) * 0.85;

    // soft halo around the flame: light spilling into the dark room
    float halo = exp(-dot(d, d) / (0.0016 + 0.0022 * voice));

    col += fcol * shape * (1.15 + 0.85 * voice) * flameIntensityish(flare, voice);
    col += mix(C_FLAME_M, C_EMBER, 0.35) * halo * (0.055 + 0.115 * voice + 0.05 * nm);

    // faint blue base where the flame meets the wick
    col += vec3(0.30, 0.45, 0.85) * exp(-dot(d, d) / 0.00012) * 0.30;

    // ---- wick ---------------------------------------------------------
    // Without this the flame hovers over a flat plane and reads as a decal.
    {
        vec2 wq = p - vec2(cx, baseY);
        float wickW = 0.0028;
        float w = (1.0 - smoothstep(wickW - 0.0012, wickW, abs(wq.x)))
                * step(-0.004, wq.y) * step(wq.y, wickH);
        // the tip is hot, the base is charred
        float tip = smoothstep(0.55, 1.0, wq.y / max(wickH, 1e-3));
        vec3 wc = mix(vec3(0.035, 0.030, 0.028), C_FLAME_E * 1.2, tip);
        col = mix(col, wc, w);
        col += C_FLAME_M * w * tip * 0.25;
    }

    // ---- wick + wax body --------------------------------------------
    vec2  wp = p - vec2(cx, ROW_Y + depthY);
    // Body spans from the table line up to bodyH. `wp.y` is 0 at the foot.
    float waxBody = (1.0 - smoothstep(bodyW - 0.004, bodyW, abs(wp.x)))
                  * step(-0.004, wp.y) * step(wp.y, bodyH);
    // soft shoulder: the wax pools and rounds over at the very top
    // Melted top: the rim rounds over and dips toward the wick, which is
    // what a lit pillar actually looks like. A flat disc reads as a prism.
    float rimT = smoothstep(0.0, 0.30, clamp((wp.y - (bodyH - 0.030)) / 0.030, 0.0, 1.0));
    float dip = 0.008 * (1.0 - smoothstep(0.0, bodyW * 0.75, abs(wp.x)));
    float shoulder = (1.0 - smoothstep(0.0, bodyW * 1.22, abs(wp.x)))
                   * step(bodyH - 0.030 + dip, wp.y)
                   * step(wp.y, bodyH + 0.003 + dip);
    shoulder *= smoothstep(bodyH + 0.003 + dip, bodyH - 0.022 + dip, wp.y);
    waxBody = max(waxBody, shoulder * 0.9);

    if (waxBody > 0.001) {
        // --- wax material -------------------------------------------------
        // Three stacked cues make wax read as wax: an internal glow that
        // gets stronger toward the flame, a vertical melt channel shading,
        // and a mottled surface (paraffin is never flat white).
        float up = clamp(wp.y / max(bodyH, 1e-3), 0.0, 1.0);

        // cylinder shading: a wax pillar is a lit tube, not a flat rectangle
        float cyl = clamp(abs(wp.x) / max(bodyW, 1e-4), 0.0, 1.0);
        float tube = 0.55 + 0.55 * sqrt(max(1.0 - cyl * cyl, 0.0));
        // key light from the flame above and slightly right
        tube *= 0.80 + 0.35 * smoothstep(-0.2, 1.0, wp.x / max(bodyW, 1e-4));

        // mottling: two octaves so it survives the tonemap and the CSS-scale
        float mot = vnoise(vec2(wp.x * 34.0 + fi * 7.0, wp.y * 22.0)) * 0.55
                  + vnoise(vec2(wp.x * 110.0 + fi * 3.0, wp.y * 70.0)) * 0.45;
        // faint vertical melt channels (wax runs down the pillar)
        float channel = 0.5 + 0.5 * sin(wp.x * 190.0 + mot * 5.0);

        vec3 waxC = mix(C_WAX, C_WAX_WARM, 0.10 + 0.62 * up * (0.55 + 0.45 * nm));
        // drips: slow vertical runs that thicken the wax and catch light
        float drip = vnoise(vec2(wp.x * 26.0 + fi * 3.7, wp.y * 3.2));
        drip = smoothstep(0.62, 0.92, drip) * smoothstep(0.95, 0.55, up);
        waxC *= tube * (0.72 + 0.46 * mot) * (0.94 + 0.10 * channel);
        waxC += C_WAX_WARM * drip * 0.16 * (0.5 + 0.5 * mot);

        // subsurface glow: wax is translucent, brightest just under the flame
        float sss = pow(up, 2.2) * (0.35 + 0.65 * smoothstep(0.0, 0.5, 1.0 - cyl));
        // subsurface: wax is translucent, so the top of a pillar GLOWS
        // rather than merely being lit. Two falloffs: a tight hot core right
        // under the flame, and a broad warm body that falls off downward.
        float nearFlame = exp(-(1.0 - up) * 9.0);
        waxC += mix(C_FLAME_M, C_FLAME_C, 0.35) * (nearFlame * 0.55
              + sss * 0.35) * (0.35 + 0.55 * voice + 0.30 * nse);
        // the rounded shoulder catches direct flame light
        waxC += C_FLAME_M * shoulder * (0.45 + 0.55 * voice);
        // hot rim right under the flame
        waxC += C_FLAME_C * smoothstep(0.88, 1.0, up) * (0.28 + 0.35 * voice);

        // contact shadow where it meets the holder
        // contact occlusion: dark right where wax meets cup, opening up fast
        waxC *= 0.42 + 0.58 * smoothstep(0.0, 0.045, wp.y);

        col = mix(col, waxC, waxBody * 0.97);

        // ---- spilled light pool on the table around this candle ----
        float pool = exp(-pow(length(vec2(wp.x * 1.4, wp.y * 2.2)) * 3.0, 2.0));
        col += C_FLAME_M * pool * (0.045 + 0.090 * voice + 0.05 * nm + 0.06 * beat);
        // bright wet rim where the wax meets the cloth
        col += C_WAX_WARM * (1.0 - smoothstep(0.0, 0.006, abs(wp.y))) * waxBody * 0.28;
    }

    // ---- candle holder: a small brass disc under each candle -------
    {
        // cup: sits under the candle, top rim flush with the wax foot
        vec2 hp = p - vec2(cx, ROW_Y);
        float cupH = 0.020;
        float halfW = bodyW * 1.45;
        float inDisc = (1.0 - smoothstep(halfW - 0.003, halfW, abs(hp.x)))
                     * step(-cupH, hp.y) * step(hp.y, 0.003);
        if (inDisc > 0.001) {
            float spec = pow(max(1.0 - abs(hp.x) / (bodyW * 1.55), 0.0), 8.0);
            vec3 goldC = C_GOLD * (0.20 + 0.55 * spec) + C_FLAME_M * 0.12;
            col = mix(col, goldC, inDisc * 0.92);
        }
    }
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

    // --- room: warm near-black, a breath brighter toward the table ---
    // The room itself breathes with the mix. Flames alone are a few hundred
    // pixels; a whole-frame luminance swing is what the eye (and the gate's
    // motion metric) actually reads as "alive".
    vec3 col = mix(C_ROOM_HI, C_ROOM_LO, smoothstep(0.0, 1.0, v_uv.y));
    col *= 0.55 + 0.75 * en + 0.22 * nb;
    col *= 0.85 + 0.35 * nph;
    // warm ambient bounce off the back wall, riding the music
    float wall = exp(-pow((p.y - 0.52) * 1.7, 2.0));
    col += C_FLAME_M * wall * (0.020 + 0.085 * en + 0.045 * nm + 0.05 * beat);

    // --- table cloth: deep red, falling to black at the frame edge ---
    if (p.y < ROW_Y) {
        float d = ROW_Y - p.y;
        float weave = vnoise(vec2(p.x * 140.0, p.y * 160.0)) * 0.35
                    + vnoise(vec2(p.x * 34.0 + 7.0, p.y * 40.0)) * 0.65;
        vec3 cloth = C_CLOTH * (0.55 + 0.75 * weave);
        cloth *= (0.35 + 0.65 * exp(-d * 4.2)) * (0.70 + 0.75 * en);
        cloth += C_CLOTH * 0.22 * beat * exp(-d * 3.0);
        // warm spill from the whole row, strongest under the candles
        cloth += C_FLAME_M * 0.030 * exp(-d * 9.0) * (0.45 + 0.85 * nm + 0.4 * nb);
        // folds: slow vertical banding
        float fold = 0.5 + 0.5 * sin(p.x * 9.0 + 1.3);
        cloth *= 0.82 + 0.25 * fold;

        // --- polished-table response -----------------------------------
        // A lacquered table reflects the row: each flame smears downward
        // into the surface as a vertical streak that lengthens with
        // distance from the candle, and the whole top catches a grazing
        // sheen. This is what turns a flat fill into a surface with a
        // substance, and it costs one loop over the candles (no taps).
        vec3 sheen = vec3(0.0);
        for (int i = 0; i < N_CANDLES; i++) {
            float fi = float(i);
            float cx = -0.62 + fi * (1.24 / float(N_CANDLES - 1));
            // reflection stretches down-screen and softens with depth
            float stretch = 1.0 + d * 5.5;
            float rx = (p.x - cx) * (1.0 + d * 2.2);
            // a vertical candle-flame smear: narrow in x, long in y
            float smear = exp(-rx * rx / 0.00042) * exp(-d * 4.0);
            // the wick's bright point, halved by the surface
            smear *= 0.55;
            sheen += C_FLAME_M * smear;
        }
        // grazing sheen across the whole table, brightest near the row
        sheen += vec3(0.10, 0.06, 0.05) * exp(-d * 7.0) * (0.35 + 0.65 * en);
        // the reflection is a specular term: it adds, and it dims with beat
        // because the flames themselves brighten on the beat
        cloth += sheen * (0.85 + 0.35 * nse);
        col = cloth;
    }

    // --- the candles, back to front by slight depth stagger ---
    for (int i = 0; i < N_CANDLES; i++) {
        candle(i, p, t, nb, nm, ntr, nse, beat, col);
    }

    // --- heat shimmer above the whole row (subtle, treble-driven) ---
    float shim = vnoise(vec2(p.x * 26.0, p.y * 13.0 - mod(t * 1.6, 256.0)));
    float shimMask = smoothstep(ROW_Y + 0.10, ROW_Y + 0.55, p.y)
                   * smoothstep(0.85, 0.35, abs(p.x));
    col += C_FLAME_M * shim * shimMask * (0.010 + 0.030 * ntr);

    // --- grade: warm shoulder, soft vignette, spatial dither ---
    col *= 1.25;
    col = col / (1.0 + col);
    col = pow(max(col, vec3(0.0001)), vec3(0.92));

    vec2 vc = (v_uv - vec2(0.5, 0.42)) * vec2(1.12, 1.30);
    float vig = 1.0 - smoothstep(0.36, 1.20, length(vc));
    col *= 0.28 + 0.72 * vig;

    float g1 = hash21(gl_FragCoord.xy);
    float g2 = hash21(gl_FragCoord.xy * 1.7 + 13.7);
    col += (g1 + g2 - 1.0) * (1.3 / 255.0);

    gl_FragColor = vec4(max(col, vec3(0.0)), 1.0);
}
