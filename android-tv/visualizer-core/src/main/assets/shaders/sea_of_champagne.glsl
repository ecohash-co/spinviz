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
// SEA OF CHAMPAGNE  (holiday / New Year, gen-5 Pipeline 1 native)
//
// Intent: you are looking across a sea of champagne. A deep warm-amber
//         sky with layered bokeh lights and a quiet festoon swag hangs
//         above a crisp horizon; below it a luminous golden liquid surface
//         has real perspective wave relief, foam on the crests, a sharp
//         glitter path, and caustic shimmer in the foreground. Columns of
//         translucent champagne bubbles rise through the liquid: dense
//         fine fizz plus a few large hero bubbles. Calm in silence:
//         sparse slow fizz over a gently rolling gold sea.
//
// Audio:  u_bass      -> rolling swell amplitude + liquid pressure; also
//                        drifts the glitter path's light azimuth.
//         u_mid       -> bubble streams: opens more fizz columns and
//                        brightens the rising flow.
//         u_treble    -> fine sparkle: bubble specular dots, crest
//                        glitter, sky-light twinkle.
//         u_beat      -> expanding ripple ring on the surface (radius
//                        grows as the decay) + a pressure pulse.
//         u_energy    -> weather: wave/bubble size, overall exposure.
//         u_slowEnergy-> body warmth (deep amber <-> pale straw) and swell.
//         u_phrase    -> sky warmth, horizon glow, saturation.
//         u_fft       -> declared only. Bubble density rides the band
//                        means, never raw high bins (measured: 8-bit FFT
//                        quantizes to zero above ~400 Hz).
//         u_waveform  -> subtle crest shimmer displacement (v*2-1).
//         u_tempo     -> declared only, never read.
//         v1-safe: slowEnergy/phrase = 0 leaves a complete, calm scene.
//
// Craft:  2.5D perspective sea:
//   (1) sky: three-stop warm gradient + narrow horizon glow at the light
//       azimuth + faint vertical shafts + three layers of bokeh (big soft,
//       mid, small crisp) + a distant festoon of warm bulbs;
//   (2) sea: perspective world coords z = 1/(yDist*2.6+0.10); three
//       octaves of quintic gradient noise with ANALYTIC gradients -> normal,
//       diffuse, Fresnel, crest foam, sharp specular glints, caustic
//       shimmer in the foreground;
//   (3) bubbles: three depth layers of translucent spheres (far dense
//       fizz, mid, near hero bubbles). Each sphere: thin directional
//       Fresnel rim, faint inner refraction ring, warm transmitted body,
//       hot specular dot on the light side; per-bubble radius/offset/wobble;
//       constant per-column rise rate (never audio-modulated: a stateless
//       shader that varied rate with audio would jump).
//   (4) hero: champagne fizz bloom on a 30 s generation clock (inside the
//       20-45 s house range): for ~4 s a hashed surface spot lifts into a
//       narrow column of dotted fizz and an expanding ripple ring.
// Perf:   3 gnoiseD (4 hash22 each = 12) + 3 vnoise + 2 hero vnoise
//         (hero only inside its 4 s window) + 3 bubble layers (2 hash22 +
//         3 hash12 each) + 3 bokeh layers + festoon ~ 17-18 noise-equivalents
//         worst case, ~15 outside the hero. No loops, no marching. Fits
//         Mali-G52 / 720p (the 720p and 1080p gate runs render the full
//         1800 frames in seconds on the reference rig).
// Time:   all phases TAU-wrapped; hash lattices mod 256; u_time safe for
//         days.
// Clean-room: gradient noise per cinematic-ambient-v2; analytic normals
//         (iq morenoise); cosine palette (iq).
// ----------------------------------------------------------------------

const float TAU = 6.28318530718;

// --- palette: champagne / warm amber / cream ---
const vec3 C_SKY_TOP = vec3(0.022, 0.011, 0.007);
const vec3 C_SKY_MID = vec3(0.150, 0.074, 0.030);
const vec3 C_HORIZON = vec3(0.930, 0.640, 0.285);
const vec3 C_DEEP    = vec3(0.048, 0.024, 0.008);   // troughs / near liquid
const vec3 C_AMBER   = vec3(0.400, 0.215, 0.065);
const vec3 C_GOLD    = vec3(0.900, 0.650, 0.230);
const vec3 C_STRAW   = vec3(1.000, 0.870, 0.545);
const vec3 C_CREAM   = vec3(1.000, 0.950, 0.800);
const vec3 C_GLINT   = vec3(1.800, 1.550, 1.080);   // hot specular (blooms)
const vec3 C_LIGHT   = vec3(1.320, 0.840, 0.380);   // warm practical light
const vec3 C_BUBBLE  = vec3(1.200, 1.130, 0.950);   // translucent bubble rim

const float HORIZON = 0.645;
const float LIGHT_X = -0.22;                        // warm sun / lamp column

float hash12(vec2 p) {
    p = mod(p, 256.0);
    vec3 p3 = fract(vec3(p.x, p.y, p.x) * 0.1031);
    p3 += dot(p3, p3.yzx + 33.33);
    return fract((p3.x + p3.y) * p3.z);
}

vec2 hash22(vec2 p) {
    p = mod(p, 256.0);
    vec3 p3 = fract(vec3(p.x, p.y, p.x) * vec3(0.1031, 0.1030, 0.0973));
    p3 += dot(p3, p3.yzx + 33.33);
    return fract((p3.xx + p3.yz) * p3.zy);
}

// Value noise — sky haze, surface detail, caustic shimmer.
float vnoise(vec2 p) {
    vec2 i = floor(p);
    vec2 f = fract(p);
    vec2 u = f * f * (3.0 - 2.0 * f);
    float a = hash12(i);
    float b = hash12(i + vec2(1.0, 0.0));
    float c = hash12(i + vec2(0.0, 1.0));
    float d = hash12(i + vec2(1.0, 1.0));
    return mix(mix(a, b, u.x), mix(c, d, u.x), u.y);
}

// Quintic gradient noise with analytic gradient: (value, d/dx, d/dy).
vec3 gnoiseD(vec2 p) {
    vec2 i = floor(p);
    vec2 f = fract(p);
    vec2 u  = f * f * f * (f * (f * 6.0 - 15.0) + 10.0);
    vec2 du = 30.0 * f * f * (f - 1.0) * (f - 1.0);
    vec2 ga = hash22(i) * 2.0 - 1.0;
    vec2 gb = hash22(i + vec2(1.0, 0.0)) * 2.0 - 1.0;
    vec2 gc = hash22(i + vec2(0.0, 1.0)) * 2.0 - 1.0;
    vec2 gd = hash22(i + vec2(1.0, 1.0)) * 2.0 - 1.0;
    float va = dot(ga, f);
    float vb = dot(gb, f - vec2(1.0, 0.0));
    float vc = dot(gc, f - vec2(0.0, 1.0));
    float vd = dot(gd, f - vec2(1.0, 1.0));
    float v = mix(mix(va, vb, u.x), mix(vc, vd, u.x), u.y);
    vec2 G = mix(mix(ga, gb, u.x), mix(gc, gd, u.x), u.y);
    float dX = (1.0 - u.y) * (vb - va) + u.y * (vd - vc);
    float dY = mix(vc, vd, u.x) - mix(va, vb, u.x);
    G += vec2(du.x * dX, du.y * dY);
    return vec3(v, G);
}

// Normalize analyzer values into 0..1 (measured gains, v1-safe).
float nrm(float v, float k) { return clamp(1.0 - exp(-v * k), 0.0, 1.0); }

// ---------------------------------------------------------------------
// Bokeh lights: hashed layer of soft or crisp warm discs in the sky.
// Twinkle is a slow per-light sine (constant rate; audio only modulates
// brightness — never position, so nothing jumps when the mix changes).
// ---------------------------------------------------------------------
vec3 skyLights(vec2 p, float t, float scale, float seed, float thr,
               float rad0, float rad1, float fall, float bright,
               float crisp, float treble, float phrase) {
    vec2 q = vec2(p.x * scale + seed, p.y * scale * 0.72 + seed * 1.7);
    vec2 i = floor(q);
    vec2 f = fract(q) - 0.5;
    vec2 h = hash22(i + vec2(seed * 3.1, 7.7));
    float on = step(thr, h.x);
    if (on < 0.5) return vec3(0.0);
    vec2 c = (h - 0.5) * 0.5;
    float ph = h.x * TAU + h.y * 1.7;
    c.x += 0.05 * sin(mod(t * 0.09 + ph, TAU));
    c.y += 0.04 * sin(mod(t * 0.07 + ph * 1.9, TAU));
    float rad = mix(rad0, rad1, h.y * h.y);
    vec2 d = f - c;
    float rr = length(d) / rad;
    // soft gaussian halo for out-of-focus lights
    float soft = exp(-rr * rr * fall);
    // crisp bokeh: flat disc with a slightly brighter rim (clean circles)
    float disc = 1.0 - smoothstep(0.86, 1.04, rr);
    float rim  = exp(-pow((rr - 0.90) * 7.0, 2.0)) * 0.65;
    float hard = disc + rim * disc;
    float tw = 0.62 + 0.38 * sin(mod(t * (0.5 + h.y * 0.8) + ph * 3.0, TAU));
    tw *= 0.80 + 0.55 * treble + 0.20 * phrase;
    vec3 lc = mix(C_LIGHT, C_GLINT, 0.45 + 0.35 * h.y);
    return lc * mix(soft, hard, crisp) * tw * bright;
}

// ---------------------------------------------------------------------
// Festoon: a quiet swag of warm bulbs across the top of the sky. One
// catenary cable, one bulb per x-cell hanging just below it. Distant,
// small, restrained; twinkle only, no motion.
// ---------------------------------------------------------------------
vec3 festoon(vec2 p, float t, float treble) {
    float span = 0.86;
    float sag  = 0.115;
    float cableY = 0.930 - sag * (1.0 - clamp(p.x / span, -1.0, 1.0) * clamp(p.x / span, -1.0, 1.0));
    vec3 c = vec3(0.0);
    // cable: a soft dark-gold hairline
    float dy = p.y - cableY;
    c += vec3(0.42, 0.27, 0.14) * exp(-dy * dy * 3600.0) * 0.80;

    // bulbs along the cable, one per 0.115 p-units
    float cell = p.x / 0.115;
    float ix = floor(cell);
    float bx = (ix + 0.5) * 0.115;
    float by = 0.930 - sag * (1.0 - clamp(bx / span, -1.0, 1.0) * clamp(bx / span, -1.0, 1.0)) - 0.014;
    float h = hash12(vec2(ix, 17.3));
    vec2 d = vec2(p.x - bx, p.y - by);
    float r2 = dot(d, d);
    float rad = 0.0085 + 0.0040 * h;
    // warm glow halo + hot core
    float halo = exp(-r2 / (rad * rad * 9.0)) * 0.38;
    float core = exp(-r2 / (rad * rad * 0.45)) * 1.35;
    float tw = 0.60 + 0.40 * sin(mod(t * (0.5 + 0.7 * h) + h * TAU, TAU));
    vec3 bc = mix(vec3(1.25, 0.86, 0.44), vec3(1.62, 1.36, 0.92), h);
    c += bc * (halo + core) * tw * (0.75 + 0.45 * treble);
    return c;
}

// ---------------------------------------------------------------------
// One layer of translucent champagne bubbles rising through the liquid.
// Returns PREMULTIPLIED colour + coverage (rgb, alpha) so the caller
// composites the sphere over the sea (adding saturates to flat discs).
//   scale   : columns per unit x
//   spacing : vertical cell height in column widths (so bubbles are round)
//   speed   : rise rate in cells/second (constant per column — never audio
//             modulated)
//   rad0/rad1: bubble radius range in column widths
//   thr     : column presence threshold (lower = more streams)
// Intra-bubble shading: thin directional Fresnel rim (bright on the light
// side, dim amber on the dark side — that contrast is what makes a bubble
// read as a sphere, not a ring), faint cream transmitted body, inner
// refraction ring, hot specular dot + soft catchlight on the light side.
// ---------------------------------------------------------------------
vec4 bubbleLayer(vec2 p, float t, float scale, float spacing, float speed,
                 float rad0, float rad1, float thr, float density,
                 float energy, float treble, float lx, float seed) {
    // whole-sea undulation so columns are not a ruler grid
    float wob = 0.075 * sin(mod(p.y * 2.7 + t * 0.19 + seed * 2.0, TAU));
    float cx = p.x * scale + wob * scale + seed;
    float ix = floor(cx);
    float fx = fract(cx) - 0.5;

    // column identity (two hash fetches give four independent values)
    vec2 ch = hash22(vec2(ix * 1.31 + 0.5, seed * 7.7));
    vec2 ch2 = vec2(fract(ch.x * 13.7 + ch.y * 3.1), fract(ch.y * 17.3 + ch.x * 5.3));

    // presence: density opens more columns as the mids rise
    float pres = smoothstep(1.02 - 0.80 * density, 0.98, ch.x * 0.72 + 0.28 * ch.y);
    if (pres < 0.002) return vec4(0.0);

    // constant upward scroll per column
    float vy = speed * (0.55 + 0.85 * ch2.x);
    float scroll = mod(t * vy + ch2.y * 17.0 + ix * 0.37, 256.0);
    float gy = p.y * scale / spacing - scroll;
    float iy = floor(gy);
    float fy = fract(gy) - 0.5;

    // per-bubble occupancy
    float bh = hash12(vec2(ix * 1.9 + 0.7, iy * 2.7 + seed));
    float occ = smoothstep(0.34, 0.80, bh);
    if (occ < 0.002) return vec4(0.0);

    // per-bubble radius and offset (never identical outlines)
    float hb1 = hash12(vec2(ix * 3.7 + 1.1, iy * 1.7 + seed));
    float hb2 = hash12(vec2(ix * 2.3 + 5.1, iy * 3.1 + seed * 1.7));
    float rad = mix(rad0, rad1, hb1 * hb1) * (0.92 + 0.22 * energy);
    float maxOffX = max(0.5 - rad - 0.02, 0.0);
    float ox = (hb2 - 0.5) * 2.0 * maxOffX;
    // slow per-bubble lateral wobble (constant rate)
    ox += 0.20 * maxOffX * sin(mod(t * (0.35 + 0.45 * hb1) + hb2 * 9.0 + iy * 1.9, TAU));
    float maxOffY = max(spacing * 0.5 - rad - 0.02, 0.0);
    float oy = (ch.y - 0.5) * maxOffY;

    vec2 d = vec2(fx - ox, fy * spacing - oy);
    float r2 = dot(d, d) / (rad * rad);
    if (r2 >= 1.0) return vec4(0.0);

    // --- translucent sphere shading ---
    float rr = sqrt(r2);
    float nz = sqrt(max(1.0 - r2, 0.0));
    vec3 N = vec3(d.x / rad, d.y / rad, nz);
    // light direction toward the horizon light (screen space)
    vec3 L = normalize(vec3((lx - p.x) * 1.1, 0.72, 0.50));
    float lit = max(dot(N, L), 0.0);
    // thin directional Fresnel rim: bright cream on the light side, dim
    // amber on the dark side
    float fres = pow(1.0 - nz, 3.6);
    float rimI = fres * (0.16 + 1.35 * lit);
    vec3 rimCol = mix(C_AMBER * 1.10, C_CREAM * 1.55, 0.26 + 0.74 * lit);
    // slight refraction-like double ring just inside the rim
    rimI += exp(-pow((rr - 0.80) * 9.0, 2.0)) * 0.22 * (0.20 + 0.80 * lit);
    // faint cream transmitted body + inner refraction ring on the dark side
    float bodyI = (0.035 + 0.075 * nz) * occ;
    float inner = exp(-pow((rr - 0.62) * 5.0, 2.0)) * 0.16 * (1.0 - 0.7 * lit);
    // hot specular dot on the light side
    vec3 H = normalize(L + vec3(0.0, 0.0, 1.0));
    float spec = pow(max(dot(N, H), 0.0), 70.0);
    // soft catchlight below (surface tension)
    vec3 H2 = normalize(L + vec3(0.12, -0.45, 0.85));
    float spec2 = pow(max(dot(N, H2), 0.0), 22.0) * 0.30;

    vec3 rgb = rimCol * rimI
             + C_CREAM * bodyI
             + C_STRAW * inner
             + C_GLINT * (spec * 1.35 + spec2) * (0.70 + 0.45 * treble);
    float alpha = clamp(rimI * 1.05 + bodyI * 2.0 + inner * 0.6 + spec * 1.6 + spec2 * 0.7, 0.0, 1.0);
    // per-bubble brightness variation and column presence
    rgb *= occ * pres;
    alpha *= occ * pres;
    return vec4(rgb, alpha);
}

// ---------------------------------------------------------------------
// Hero: champagne fizz bloom. A 30 s generation clock (inside the 20-45 s
// house range); the bloom runs for ~4 s starting at ~27% of each
// generation, so it lands inside the music rather than at an edge. A
// hashed spot on the surface lifts into a narrow column of dotted fizz
// while a ripple ring expands across the water. Closed form, stateless.
// ---------------------------------------------------------------------
float heroBloom(vec2 p, float t) {
    float T = 30.0;
    float g = floor(t / T);
    float local = t - g * T;
    float age = (local - (0.27 * T)) / 4.0;  // 0..1 across the bloom
    if (age < 0.0 || age > 1.0) return 0.0;
    float env = smoothstep(0.0, 0.09, age) * (1.0 - smoothstep(0.35, 1.0, age));
    float cx = 0.04 + 0.30 * (hash12(vec2(g, 2.7)) - 0.5);
    float rise = age * 0.17;
    // narrow column of fine fizz above the horizon: hashed scattered
    // sparkle dots (not a periodic stripe) rising inside a soft envelope
    float w = 0.016 + 0.036 * age;
    float dx = (p.x - cx) / w;
    float yd = (p.y - (HORIZON + 0.018 + rise)) / (0.065 + 0.045 * age);
    float colm = exp(-dx * dx) * exp(-yd * yd);
    // fizz dots: high-frequency value noise thresholded, scrolling up
    float fz = vnoise(vec2(p.x * 78.0 + g * 5.3, (p.y + age * 0.11) * 78.0));
    float fz2 = vnoise(vec2(p.x * 131.0 - g * 2.1, (p.y + age * 0.13) * 131.0));
    float dots = smoothstep(0.74, 0.93, fz) * 0.7 + smoothstep(0.80, 0.96, fz2) * 0.5;
    // surface ripple ring at the bloom foot (expanding with age)
    float r = length(vec2(p.x - cx, (HORIZON - p.y) * 1.6));
    float ring = exp(-pow((r - 0.05 - 0.28 * age) * 14.0, 2.0)) * (1.0 - smoothstep(HORIZON, HORIZON + 0.02, p.y));
    return env * (colm * (0.10 + 1.25 * dots) + ring * 0.85);
}

void main() {
    float t   = u_time;
    float asp = u_resolution.x / max(u_resolution.y, 1.0);
    vec2  p   = vec2((v_uv.x - 0.5) * asp, v_uv.y);

    // --- normalize the analyzer (measured gains; v1-safe) ---
    float nb   = nrm(u_bass,        12.0);
    float nm   = nrm(u_mid,        150.0);
    float ntr  = nrm(u_treble,     400.0);
    float nen  = nrm(u_energy,     300.0);
    float nse  = nrm(u_slowEnergy, 300.0);
    float nph  = nrm(u_phrase,      30.0);
    float beat = u_beat;

    // light azimuth drifts slowly so the glitter path visibly breathes
    float lx = LIGHT_X + 0.24 * sin(mod(t * 0.11, TAU)) + 0.10 * nb;

    // weather: bass lifts the swell, mids open the streams, slowEnergy warms
    float swell = 0.35 + 0.95 * nb + 0.20 * nse;
    float dens  = 0.20 + 0.66 * nm + 0.14 * nse;

    // =================================================================
    // (1) SKY: deep warm gradient, narrow horizon glow, bokeh, festoon
    // =================================================================
    float skyT = clamp((p.y - HORIZON) / max(1.0 - HORIZON, 0.001), 0.0, 1.0);
    vec3 col = mix(C_SKY_MID * 1.55, C_SKY_MID * 1.05, smoothstep(0.0, 0.50, skyT));
    col = mix(col, C_SKY_TOP, smoothstep(0.32, 0.96, skyT));
    // horizon glow centred on the light azimuth, narrow enough to keep
    // the sky deep top-to-bottom (no broad wash)
    float glowX = exp(-pow((p.x - lx) * 1.00, 2.0));
    col += C_HORIZON * exp(-pow(skyT * 4.0, 2.0)) * (0.44 + 0.50 * glowX + 0.22 * nen + 0.16 * nph);
    // faint vertical light shafts rising out of the glow
    float sh = 0.5 + 0.5 * sin(p.x * 21.0 + sin(p.x * 6.7 + t * 0.07) * 1.6);
    sh = pow(clamp(sh, 0.0, 1.0), 7.0) * exp(-skyT * 2.6) * (0.35 + 0.65 * glowX);
    col += C_HORIZON * sh * (0.11 + 0.06 * nen + 0.05 * nph);
    // soft drifting haze (slow, constant scroll)
    float haze = vnoise(vec2(p.x * 3.1 + mod(t * 0.014, 256.0), p.y * 5.2));
    col += C_SKY_MID * haze * (0.45 + 0.30 * nph) * (1.0 - skyT * 0.7);

    if (p.y > HORIZON) {
        // big soft bokeh • mid • small crisp points: three depths of lights
        col += skyLights(p,        t,  4.5, 2.3, 0.68, 0.07, 0.15, 2.2, 0.24, 0.15, ntr * 0.6, nph);
        col += skyLights(p + 3.1,  t,  9.5, 11.1, 0.62, 0.040, 0.090, 2.8, 0.66, 0.70, ntr, nph);
        col += skyLights(p + 7.7,  t, 18.0, 4.9, 0.70, 0.014, 0.038, 4.0, 1.05, 1.00, ntr, nph);
        // distant festoon of warm bulbs across the top of the frame
        col += festoon(p, t, ntr);
    }

    // =================================================================
    // (2) SEA: perspective 3-octave wave surface, foam, glitter, caustics
    // =================================================================
    if (p.y <= HORIZON + 0.01) {
        float yDist = max(HORIZON - p.y, 0.0);
        // perspective depth: 1/z grows toward the horizon
        float zinv = 1.0 / (yDist * 2.6 + 0.10);
        // world-ish coords on the water plane (constant drift: no jumps)
        vec2 w = vec2(p.x * zinv * 0.72, zinv * 1.35 - mod(t * 0.045, 128.0));
        float near = smoothstep(0.015, 0.30, yDist);   // wave relief rises toward camera

        // three octaves, analytic gradients; the fine octaves fade in near
        vec3 g1 = gnoiseD(w * 1.05);
        vec3 g2 = gnoiseD(w * 2.45 + vec2(5.3, 9.1));
        vec3 g3 = gnoiseD(w * 5.20 + vec2(2.1, 7.7));
        float mid = 0.40 + 0.60 * near;
        float amp = (0.55 + 1.00 * swell);             // wave steepness
        float h  = g1.x * 0.58 + g2.x * 0.30 * mid + g3.x * 0.16 * near;
        vec2 grad = (g1.yz * 1.05 + g2.yz * 2.45 * 0.66 * mid
                   + g3.yz * 5.20 * 0.56 * near) * amp * near;
        // fine capillary chop in the foreground (cheap, no extra noise tap)
        grad += vec2(sin(w.x * 13.0 + t * 0.6), cos(w.y * 11.0 - t * 0.5)) * 0.05 * near;

        // beat ripple: an expanding ring on the surface near the centre
        float br = length(vec2(p.x - 0.05, yDist * 2.0));
        float ringR = 0.70 * (1.0 - beat);
        float ringD = br - ringR;
        float ring = cos(ringD * 24.0) * exp(-ringD * ringD * 30.0) * beat;
        grad += vec2(ring * 0.9, ring * 0.4);

        // waveform shimmer on the crests (u_waveform decode, subtle)
        float wav = texture2D(u_waveform, vec2(fract(v_uv.x * 1.5 + t * 0.05), 0.5)).r * 2.0 - 1.0;
        grad.x += wav * 0.06 * near;

        vec3 N = normalize(vec3(-grad.x, -grad.y, 1.0));

        // view straight down z; light from the horizon column at lx
        vec3 H = normalize(vec3(lx * 0.55 - p.x * 0.25, 0.62, 0.80));
        float ndh = max(dot(N, H), 0.0);
        float dif = max(dot(N, normalize(vec3(lx * 0.4, 0.55, 0.55))), 0.0);

        // crest height drives tint: troughs deep amber, crests gold/cream
        float crest = clamp(0.5 + h * 1.15, 0.0, 1.0);
        float crestS = smoothstep(0.50, 0.92, crest);
        float trough = 1.0 - crest;

        // far water reflects the horizon glow, near water is deeper amber
        float farT = exp(-yDist * 3.2);
        vec3 sea = mix(C_DEEP, C_AMBER, 0.34 + 0.62 * crest);
        sea = mix(sea, C_GOLD * 0.95, farT * 0.50);
        // diffuse from the horizon light: stronger relief, darker troughs
        sea *= 0.42 + 1.05 * dif;
        sea *= 0.62 + 0.62 * crest;
        // crest light (broad warm sheen on the lit faces)
        sea += C_GOLD * crestS * crestS * (0.55 + 0.45 * ndh);
        // troughs: deep amber-blue so the relief reads (structural contrast)
        sea = mix(sea, C_DEEP * 1.15, trough * trough * 0.35);

        // detail noise: reused for crest foam breakup and glitter threshold
        float det = vnoise(vec2(w.x * 4.3 + 11.0, w.y * 4.3 + 3.0));
        // foam: lacy pale cream on the strongest crests, near the camera
        float foam = smoothstep(0.55, 0.85, crest) * smoothstep(0.10, 0.55, det);
        // second, finer lace term so the foam breaks up instead of blobbing
        float lace = smoothstep(0.55, 0.82, vnoise(vec2(w.x * 11.0 + 3.0, w.y * 11.0 + 8.0)));
        sea += C_CREAM * foam * (0.30 + 0.45 * lace) * (0.65 + 0.75 * near) * (0.70 + 0.35 * ntr);

        // grazing Fresnel: pale straw reflection, sharpened
        float fres = pow(1.0 - clamp(N.z, 0.0, 1.0), 4.0) * 0.85;
        sea += C_STRAW * fres * (0.45 + 0.30 * nse + 0.15 * ntr);

        // specular glitter path: narrow at the horizon, widening toward
        // the camera, concentrated on the crests
        float path = exp(-pow((p.x - lx) / (0.05 + yDist * 0.95), 2.0));
        float spec = pow(ndh, 140.0 + 70.0 * (1.0 - ntr));
        sea += C_GLINT * spec * path * (1.85 + 0.60 * nb + 0.55 * ntr) * crestS;
        // secondary tighter glint: a thin hot streak riding the crests
        float glint = pow(ndh, 300.0);
        sea += C_GLINT * glint * path * (1.15 + 0.85 * ntr) * crestS;
        // broad sheen: a soft warm reflection band under the light column
        float sheen = pow(ndh, 10.0) * path;
        sea += C_STRAW * sheen * (0.10 + 0.07 * nse + 0.04 * nb);

        // crisp glitter points riding the treble
        float glit = smoothstep(0.78, 0.96, det) * smoothstep(0.52, 0.94, ndh);
        sea += C_GLINT * glit * (0.45 + 1.30 * ntr + 0.35 * nb) * path * (0.35 + 0.65 * crest);

        // caustic shimmer in the foreground water (two crossed cells)
        float ca = 1.0 - abs(det * 2.0 - 1.0);
        float caustic = pow(clamp(ca, 0.0, 1.0), 3.0) * near;
        sea += C_STRAW * caustic * (0.20 + 0.22 * ntr + 0.10 * nb) * (0.40 + 0.60 * crest);

        // beat ripple highlight (only on the ring crest)
        sea += C_STRAW * max(ring, 0.0) * 0.55;

        // crisp horizon: a thin reflected-glow lip, no broad wash
        sea = mix(sea, C_STRAW * (0.92 + 0.20 * nen), (1.0 - smoothstep(0.0, 0.030, yDist)) * 0.55);
        sea = mix(sea, C_HORIZON * (0.55 + 0.25 * nen + 0.18 * nph), (1.0 - smoothstep(0.0, 0.050, yDist)) * 0.22);
        col = sea;
        // very light horizon haze so the far water meets the sky cleanly
        col += C_HORIZON * exp(-yDist * 14.0) * 0.07;
    }

    // =================================================================
    // (3) BUBBLE STREAMS: far dense fizz, mid, and sparse hero bubbles
    // =================================================================
    float belowHorizon = 1.0 - smoothstep(HORIZON - 0.01, HORIZON + 0.015, p.y);
    if (belowHorizon > 0.002) {
        // far: tiny dense fizz columns
        vec4 bubFar = bubbleLayer(p, t, 34.0, 1.7, 0.26, 0.13, 0.26, 0.80 - 0.42 * dens,
                                  dens * 0.95, nen, ntr, lx, 3.1);
        // mid: medium bubbles, moderate columns
        vec4 bubMid = bubbleLayer(p, t, 19.0, 1.6, 0.40, 0.17, 0.32, 0.52 - 0.30 * dens,
                                  dens * 0.95, nen, ntr, lx, 8.7);
        // near: a few large hero bubbles, sparse
        vec4 bubNear = bubbleLayer(p, t, 9.0, 1.45, 0.60, 0.25, 0.42, 0.32,
                                   dens, nen, ntr, lx, 12.7);
        // depth fade: bubbles dissolve into the golden haze near the horizon
        float fade = belowHorizon * (1.0 - smoothstep(HORIZON - 0.11, HORIZON, p.y));
        // composite far -> near (premultiplied: col = col*(1-a) + rgb)
        col = col * (1.0 - bubFar.a * fade * 0.75) + bubFar.rgb * fade * 0.62;
        col = col * (1.0 - bubMid.a * fade * 0.88) + bubMid.rgb * fade * 0.82;
        col = col * (1.0 - bubNear.a * fade) + bubNear.rgb * fade;
    }

    // =================================================================
    // (4) HERO: champagne fizz bloom (rare, 30 s generation clock)
    // =================================================================
    float hero = heroBloom(p, t);
    col += mix(C_LIGHT, C_STRAW, 0.55) * hero * (0.62 + 0.30 * nse + 0.18 * nph);

    // =================================================================
    // (5) GRADE: warm shoulder, tonemap, vignette, grain, dither
    // =================================================================
    col *= 1.06 + 0.20 * nen + 0.16 * nse;
    vec3 over = max(col - 1.0, vec3(0.0));
    col = min(col, vec3(1.0));
    col = col / (1.0 + col * 0.70);
    // hot pixels stay hot for bloom, but a hard cap prevents wide blown patches
    col += min(over, vec3(0.55)) * 0.85;

    vec2 vc = (v_uv - vec2(0.5, 0.46)) * vec2(1.08, 1.26);
    float vig = 1.0 - smoothstep(0.46, 1.22, length(vc));
    col *= 0.34 + 0.66 * vig;

    float gr1 = hash12(gl_FragCoord.xy + 1.7);
    float gr2 = hash12(gl_FragCoord.xy * 1.7 + 13.7);
    col += (gr1 + gr2 - 1.0) * (1.4 / 255.0);

    gl_FragColor = vec4(max(col, vec3(0.0)), 1.0);
}
