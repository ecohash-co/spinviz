// ============================================================================
// obsidian_tide.glsl — "Obsidian Tide" (gen-5 dossier #5, moonlit black ocean)
//
// Intent: a moonlit black ocean seen from just above the surface. Swells rise
// with the bass, the moon's glitter path widens and sparkles with the treble,
// underwater caustic webs and a teal glow live with the mids, and each beat
// drops a rain-ring across the water that briefly bends the moonlight.
//
// Audio gain block calibrated from the measured gpu-rig gate uniform ranges
// (profile3.wav, 1800 frames @ 30 fps, 640x360, gate analyzer, 2026-12-28 —
// the same corpus as skills/spinviz-visuals/.../measurements.md):
//   u_bass       music p50 0.040  p90 0.045  max 0.052 | silence ~0
//   u_mid        music p50 0.0022 p90 0.0026 max 0.0030
//   u_treble     music p50 0.0010 p90 0.0015 max 0.0015
//   u_energy     music p50 0.0019 p90 0.0022 max 0.0022
//   u_slowEnergy music p50 0.00186 max 0.00186 | tail silence 0.00025
//   u_phrase     0.0096..0.0158 (12 s EMA; stays ~0.011 in silence — never a
//                music-presence gate)
//   u_beat       snaps 1.0, settles <= 0.71 with render lerp; mean 0.29 music
//   u_fft        bins 1..7 alive (bin1 mean 0.050, bin4 0.014, bin8 p50 0);
//                every bin above ~400 Hz quantises to 0 (8-bit dead zone)
// Soft normaliser nrm(v,k) = 1 - exp(-k*v); fixed curve, no per-frame AGC.
//
// Mapping (uniform -> role -> timescale -> coupling):
//   u_bass       swell amplitude (sea state)   -> loose structure (0.5-1 s)
//   u_energy     swell/chop weather, presence  -> loose structure
//   u_mid        underwater glow + caustic web -> loose structure
//   u_treble     glitter gloss (rougher/wider) + star twinkle -> tight accent
//   u_beat       rain-ring launch + normal bend-> tight accent (~300 ms)
//   u_slowEnergy Beer-Lambert sigma (loud = shallower, more luminous water)
//   u_phrase     moon azimuth drift + steel-blue -> abyssal-green palette walk
//   u_fft        6 log taps -> 6 directional wave trains (max(ownBin, band))
//   u_waveform   declared only (unused)
//   u_tempo      declared only (never read; contract forbids dependence)
//
// Timescales: drift ~0.05 Hz (analytic wind advection, moon sway, phrase walk);
// churn ~0.1-0.6 Hz wave trains + caustic scroll; beat ~300 ms rain ring.
// Rest state: "resting object" — glazed black sea under the moon, slow ambient
// swell/glitter shiver only (analytic time); spatial-static dither (delta 0 in
// digital silence); twinkle/trains/ring all vanish with the bands.
// Hero: 31 s generation clock, age 5-11 s (gated on music presence):
// wind-up swell draw-back 3.2-6.4 s, then a large moonlit tidal surge with a
// hashed direction + moonflare halo. Never fires in the scored silence windows.
// v1 fallback: slowEnergy/phrase = 0 -> deep sigma, neutral palette; the
// bands still drive the whole scene (verified with --v1).
//
// Perf: water path 2 noised() = 8 hash22 + 2 vnoise = 8 hash12 + dither 2
// hash12 + 18 u_fft fetches (6 log taps x 3-bin blur) ~ 15-16 noise-equivalents
// worst case; sky path 2 hash12 + skyColor analytic (evaluated once for the
// reflection and once only in the horizon-mist band). Dossier "y-fold" is
// realised as a coherent sky/water screen split (HORIZON = 0.44): the wave
// field is evaluated once per water pixel and the sky is analytic; the horizon
// band reuses skyColor at the exact horizon row so there is no seam.
// No derivatives, no loops, no arrays, single pass, ES 1.00.
// Catalog (when registered): bloomAmount 0.60, feedbackAmount 0.12.
// ============================================================================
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
uniform vec2 u_resolution;
uniform sampler2D u_fft;
uniform sampler2D u_waveform;

const float TAU = 6.28318531;
const float HORIZON = 0.44;

float hash12(vec2 p){
    vec3 p3 = fract(vec3(p.x, p.y, p.x) * 0.1031);
    p3 += dot(p3, vec3(p3.y, p3.z, p3.x) + 33.33);
    return fract((p3.x + p3.y) * p3.z);
}

// gradient-noise lattice hash on a mod-256 periodic lattice
vec2 hash22(vec2 p){
    p = mod(p, 256.0);
    vec3 p3 = fract(vec3(p.x, p.y, p.x) * vec3(0.1031, 0.1030, 0.0973));
    p3 += dot(p3, p3.yzx + 33.33);
    return fract((p3.xx + p3.yz) * p3.zy);
}

// quintic gradient noise with analytic derivatives: (value, d/dx, d/dy)
vec3 noised(vec2 p){
    vec2 i = floor(p);
    vec2 f = fract(p);
    vec2 u = f * f * f * (f * (f * 6.0 - 15.0) + 10.0);
    vec2 du = 30.0 * f * f * (f * (f - 2.0) + 1.0);
    vec2 ga = hash22(i) * 2.0 - 1.0;
    vec2 gb = hash22(i + vec2(1.0, 0.0)) * 2.0 - 1.0;
    vec2 gc = hash22(i + vec2(0.0, 1.0)) * 2.0 - 1.0;
    vec2 gd = hash22(i + vec2(1.0, 1.0)) * 2.0 - 1.0;
    float va = dot(ga, f);
    float vb = dot(gb, f - vec2(1.0, 0.0));
    float vc = dot(gc, f - vec2(0.0, 1.0));
    float vd = dot(gd, f - vec2(1.0, 1.0));
    float v = va + u.x * (vb - va) + u.y * (vc - va) + u.x * u.y * (va - vb - vc + vd);
    vec2 d = ga + u.x * (gb - ga) + u.y * (gc - ga) + u.x * u.y * (ga - gb - gc + gd)
           + du * (u.yx * (va - vb - vc + vd) + vec2(vb - va, vc - va));
    return vec3(v, d);
}

// quintic value noise on a mod-256 periodic lattice (cheap ridged caustics)
float vnoise(vec2 p){
    vec2 i = floor(p);
    vec2 f = fract(p);
    vec2 u = f * f * f * (f * (f * 6.0 - 15.0) + 10.0);
    vec2 i0 = mod(i, 256.0);
    float a = hash12(i0);
    float b = hash12(mod(i0 + vec2(1.0, 0.0), 256.0));
    float c = hash12(mod(i0 + vec2(0.0, 1.0), 256.0));
    float d = hash12(mod(i0 + vec2(1.0, 1.0), 256.0));
    return mix(mix(a, b, u.x), mix(c, d, u.x), u.y);
}

// one directional wave train: returns (height, dH/dx, dH/dz)
vec3 train(vec2 w, float t, float k, float ang, float amp, float spd){
    vec2 d = vec2(cos(ang), sin(ang));
    float ph = mod(k * dot(d, w) - spd * t, TAU);
    return vec3(amp * sin(ph), amp * k * cos(ph) * d);
}

// night sky: gradient + moon disc (hot -> bloom) + halo + sparse stars
vec3 skyColor(vec3 d, vec3 M, float pal, float trebN, float pres, float hero, float t){
    float up = clamp(d.y, 0.0, 1.0);
    vec3 zen = vec3(0.011, 0.019, 0.042);
    vec3 hor = mix(vec3(0.080, 0.135, 0.195), vec3(0.055, 0.140, 0.130), pal);
    vec3 c = mix(hor, zen, pow(up, 0.52));
    float md = clamp(dot(d, M), -1.0, 1.0);
    float mang = sqrt(max(0.0, 2.0 * (1.0 - md)));
    float disc = 1.0 - smoothstep(0.030, 0.040, mang);
    float halo = exp(-mang * 7.0) * 0.45 + pow(max(md, 0.0), 240.0) * 0.12;
    c += vec3(0.24, 0.30, 0.42) * halo * (1.0 + 1.8 * hero);
    c += hor * 0.40 * exp(-up * 11.0);
    // moon disc: bright enough to cross the 0.55 bright-pass after tonemap
    float mare = 0.82 + 0.18 * sin(mang * 210.0 + 1.3) * sin(md * 57.0);
    c = mix(c, vec3(1.50, 1.45, 1.28) * mare, disc);
    if (up > 0.04) {
        vec2 suv = d.xz / (d.y + 0.32) * 11.0;
        vec2 ci = floor(suv);
        vec2 cf = fract(suv) - 0.5;
        vec2 ch = mod(ci, 256.0);
        float h1 = hash12(ch + vec2(11.7, 3.1));
        float h2 = hash12(ch + vec2(41.3, 77.9));
        float dd = length(cf - (vec2(h1, h2) - 0.5) * 0.7);
        float star = (1.0 - smoothstep(0.0, 0.09, dd)) * step(0.72, h1);
        float twk = 0.72 + 0.28 * sin(mod(t * 2.1 + h2 * 40.0, TAU));
        float tw = mix(1.0, twk * (0.70 + 0.80 * trebN), pres);
        c += vec3(0.75, 0.82, 0.95) * star * (0.35 + 0.55 * h2) * tw * smoothstep(0.04, 0.20, up);
    }
    return c;
}

void main(){
    float t = u_time;
    float aspect = u_resolution.x / max(u_resolution.y, 1.0);
    vec2 p = v_uv;

    // ---- measured gain block (profile3.wav, gpu-rig gate, 2026-12-28) --------
    float bassN = 1.0 - exp(-u_bass * 24.0);          // 0.040 -> 0.62, max 0.052 -> 0.71
    float midN  = 1.0 - exp(-u_mid * 420.0);          // 0.0022 -> 0.60, max 0.0030 -> 0.72
    float trebN = 1.0 - exp(-u_treble * 850.0);       // 0.0010 -> 0.57, max 0.0015 -> 0.72
    float enerN = 1.0 - exp(-u_energy * 520.0);       // 0.0019 -> 0.63, max 0.0022 -> 0.68
    float slowN = 1.0 - exp(-u_slowEnergy * 450.0);   // 0.00186 -> 0.57; tail 0.00025 -> 0.11
    float phrN  = 1.0 - exp(-u_phrase * 110.0);       // 0.0138 -> 0.78; v1 = 0
    // music presence: bands only (phrase stays high in silence; never a gate)
    float pres  = smoothstep(0.10, 0.38, bassN * 0.70 + midN * 0.25 + enerN * 0.25);
    // v1 fallback: phrase = 0 -> neutral palette (0.55); slow = 0 -> full sigma
    float pal   = 0.55 + 0.45 * phrN;
    float beat  = clamp(u_beat, 0.0, 1.0);

    // ---- hero: 31 s generation clock — tidal surge + moonflare ------------
    float hg = floor(t / 31.0);
    float age = mod(t, 31.0);
    float hh = hash12(vec2(mod(hg, 256.0), 91.3));
    float heroW = smoothstep(5.0, 7.0, age) * (1.0 - smoothstep(9.5, 11.5, age));
    float windup = smoothstep(3.2, 5.0, age) * (1.0 - smoothstep(5.0, 6.4, age)) * pres;
    float hero = heroW * pres;

    // moon direction: phrase azimuth walk + slow analytic sway + hero offset
    float az = (pal - 0.55) * 0.55 + 0.05 * sin(t * 0.07) + (hh - 0.5) * 0.22 * hero;
    vec3 M = normalize(vec3(sin(az) * 0.42, 0.135 + 0.03 * hero, -cos(az)));

    float dn = HORIZON - p.y;
    vec3 col;

    if (dn <= 0.0) {
        // ---- sky ----------------------------------------------------------
        vec3 d = normalize(vec3((p.x - 0.5) * aspect * 0.85, (p.y - HORIZON) * 1.45 + 0.012, -1.0));
        col = skyColor(d, M, pal, trebN, pres, hero, t);
    } else {
        // ---- water plane: depth from screen row ---------------------------------
        float s = clamp(0.45 / max(dn, 0.030), 0.0, 16.0);
        vec2 w = vec2((p.x - 0.5) * aspect * s * 0.85, s);
        float sea = (0.62 + 0.38 * bassN + 0.18 * enerN) * (1.0 - 0.45 * windup);
        // far fade: waves flatten into a mirror toward the horizon (no aliasing)
        float far = 1.0 - smoothstep(1.5, 13.0, s);
        far *= far;

        // 2 directional Gerstner-like swell sines, analytic gradient
        vec2 d1 = normalize(vec2(0.78, 0.62));
        vec2 d2 = normalize(vec2(-0.45, 0.89));
        float k1 = 0.95;
        float k2 = 1.85;
        float ph1 = mod(k1 * dot(d1, w) - 0.55 * t, TAU);
        float ph2 = mod(k2 * dot(d2, w) - 0.82 * t, TAU);
        float A1 = 0.085 * sea;
        float A2 = 0.045 * sea * (0.5 + 0.5 * far);
        float h = A1 * sin(ph1) + A2 * sin(ph2);
        vec2 grad = A1 * k1 * cos(ph1) * d1 + A2 * k2 * cos(ph2) * d2;

        // 2 octaves analytic-derivative gnoise, wind-advected (mod-256 wrap)
        float tx = mod(t * 0.045, 256.0);
        float ty = mod(t * 0.028, 256.0);
        vec2 wq = vec2(w.x * 1.55, w.y * 1.15);
        vec3 g1 = noised(wq + vec2(tx, ty));
        vec3 g2 = noised(wq * 2.35 + vec2(17.0 - tx * 0.6, -9.0 + ty * 0.5));
        float aG1 = 0.15 * sea * far;
        float aG2 = 0.075 * sea * far * far;
        h += aG1 * 2.0 * g1.x + aG2 * 2.0 * g2.x;
        grad += aG1 * 2.0 * g1.yz * vec2(1.55, 1.15) + aG2 * 2.0 * g2.yz * 2.35 * vec2(1.55, 1.15);

        // 6 log FFT taps -> directional wave trains; max(ownBin, band scalar)
        // fallback because every bin above ~400 Hz quantises to 0
        float w1 = max((texture2D(u_fft, vec2(1.5 / 512.0, 0.5)).r
                      + texture2D(u_fft, vec2(2.5 / 512.0, 0.5)).r
                      + texture2D(u_fft, vec2(3.5 / 512.0, 0.5)).r) * 4.7, bassN * 0.80);
        float w2 = max((texture2D(u_fft, vec2(3.5 / 512.0, 0.5)).r
                      + texture2D(u_fft, vec2(4.5 / 512.0, 0.5)).r
                      + texture2D(u_fft, vec2(5.5 / 512.0, 0.5)).r) * 6.0, bassN * 0.70);
        float w3 = max((texture2D(u_fft, vec2(5.5 / 512.0, 0.5)).r
                      + texture2D(u_fft, vec2(6.5 / 512.0, 0.5)).r
                      + texture2D(u_fft, vec2(7.5 / 512.0, 0.5)).r) * 13.0, 0.65 * bassN + 0.35 * midN);
        float w4 = max((texture2D(u_fft, vec2(8.5 / 512.0, 0.5)).r
                      + texture2D(u_fft, vec2(9.5 / 512.0, 0.5)).r
                      + texture2D(u_fft, vec2(10.5 / 512.0, 0.5)).r) * 30.0, midN * 0.85);
        float w5 = max((texture2D(u_fft, vec2(21.5 / 512.0, 0.5)).r
                      + texture2D(u_fft, vec2(22.5 / 512.0, 0.5)).r
                      + texture2D(u_fft, vec2(23.5 / 512.0, 0.5)).r) * 66.0, trebN * 0.85);
        float w6 = max((texture2D(u_fft, vec2(63.5 / 512.0, 0.5)).r
                      + texture2D(u_fft, vec2(64.5 / 512.0, 0.5)).r
                      + texture2D(u_fft, vec2(65.5 / 512.0, 0.5)).r) * 140.0, trebN * 0.75);
        w1 = min(w1, 1.2);
        w2 = min(w2, 1.2);
        w3 = min(w3, 1.2);
        w4 = min(w4, 1.2);
        w5 = min(w5, 1.2);
        w6 = min(w6, 1.2);
        vec3 tr;
        tr = train(w, t, 3.1, 0.9, 0.030 * w1 * far, 1.25); h += tr.x; grad += tr.yz;
        tr = train(w, t, 4.3, 2.1, 0.022 * w2 * far, 1.60); h += tr.x; grad += tr.yz;
        tr = train(w, t, 6.1, 3.7, 0.017 * w3 * far, 2.10); h += tr.x; grad += tr.yz;
        tr = train(w, t, 8.7, 0.4, 0.012 * w4 * far, 2.60); h += tr.x; grad += tr.yz;
        tr = train(w, t, 12.4, 4.9, 0.009 * w5 * far, 3.10); h += tr.x; grad += tr.yz;
        tr = train(w, t, 17.8, 5.8, 0.006 * w6 * far, 3.80); h += tr.x; grad += tr.yz;

        // hero tidal surge: hashed direction, travels across as age advances
        vec2 hd = normalize(vec2(cos(hh * TAU), sin(hh * TAU) + 0.8));
        float hph = mod(2.2 * dot(hd, w) - (age - 5.0) * 2.2, TAU);
        float hA = 0.24 * hero * far;
        h += hA * sin(hph);
        grad += hA * 2.2 * cos(hph) * hd;

        // beat rain ring: expanding cosine packet, rides u_beat decay
        float bAge = clamp(1.0 - beat, 0.0, 1.0);
        vec2 bc = vec2(0.55 * sin(t * 0.11), 1.75 + 0.85 * sin(t * 0.073 + 1.0));
        float r = length(w - bc);
        float rb = 0.22 + 4.4 * bAge * bAge;
        float rw = 0.60 + 1.15 * bAge;
        float dR = (r - rb) / rw;
        float rEnv = exp(-dR * dR) * beat * (0.35 + 0.65 * bassN) * far;
        float rPh = mod((r - rb) * 5.5, TAU);
        float rSn = sin(rPh);
        float rCs = cos(rPh);
        h += 0.050 * rEnv * rSn;
        vec2 rDir = (w - bc) / max(r, 0.0001);
        grad += 0.050 * rEnv * (-2.0 * dR * rSn + 5.5 * rw * rCs) / rw * rDir;

        // ---- surface normal, view ray, Fresnel (F0 = 0.02) ----------------
        float steep = 1.05 + 0.95 * (1.0 - smoothstep(0.02, 0.34, dn));
        vec3 N = normalize(vec3(-grad.x * steep, 1.0, -grad.y * steep));
        vec3 rd = normalize(vec3((p.x - 0.5) * aspect * 0.85, -(dn * 1.15 + 0.035), -1.0));
        vec3 R = reflect(rd, N);
        float ndv = clamp(dot(N, -rd), 0.0, 1.0);
        float F = 0.02 + 0.98 * pow(1.0 - ndv, 5.0);
        vec3 refl = skyColor(R, M, pal, trebN, pres, hero, t);

        // glitter path: anisotropic (R.x pre-divided), treble widens gloss.
        // The column exists only in the screen column under the moon; R.y is
        // nearly constant over the plane so the path is x-localised.
        vec3 Ran = normalize(vec3(R.x * 0.30, R.y * 0.75, R.z));
        float rm = clamp(dot(Ran, M), 0.0, 1.0);
        float gloss = mix(900.0, 90.0, trebN);
        float gCore = pow(rm, gloss);
        float gWide = pow(rm, gloss * 0.09);
        // the column sits under the moon: flat-mirror x of the moon direction
        float colX = 0.5 + sin(az) * 0.42 / (aspect * 0.85);
        float dcol = (p.x - colX) / (0.060 + 0.100 * trebN);
        float colMask = exp(-dcol * dcol);
        float colWide = exp(-dcol * dcol * 0.16);
        // maria: micro-roughness speckles along the column (treble + ripple)
        float mott = 0.50 + 0.50 * sin(w.y * 23.0 + sin(w.x * 9.0 + t * 0.6) * 2.0);
        vec3 glitter = (vec3(1.0, 0.95, 0.82) * gCore * 3.2 * colMask
                      + vec3(0.50, 0.63, 0.85) * gWide * 0.34 * colWide)
                     * (0.55 + 0.55 * trebN) * mott * smoothstep(0.03, 0.34, rm);

        // ---- water body: Beer-Lambert + caustic web (same normal) ---------
        float shallow = 1.0 - 0.55 * slowN;
        float dBeer = s * 0.50;
        vec3 trans = exp(-vec3(3.5, 1.2, 0.9) * shallow * dBeer);
        // caustic web only meaningfully visible in the near/mid water
        float caustMask = 1.0 - smoothstep(2.5, 10.0, s);
        vec2 cuv = w * 0.85 + N.xz * (0.9 + 0.45 * dBeer);
        float c1 = vnoise(cuv * 1.35 + vec2(mod(t * 0.11, 256.0), mod(t * 0.07, 256.0)));
        float c2 = vnoise(cuv * 2.15 + vec2(19.0 + mod(t * 0.05, 256.0), -11.0));
        float web = pow(clamp(1.0 - abs(c1 * 2.0 - 1.0), 0.0, 1.0), 5.0)
                  * pow(clamp(1.0 - abs(c2 * 2.0 - 1.0), 0.0, 1.0), 5.0);
        float caustAmp = (0.14 + 1.25 * midN) * caustMask;
        vec3 floorCol = vec3(0.22, 0.80, 0.74) * (web * 2.2 * caustAmp);
        vec3 deepCol = mix(vec3(0.010, 0.022, 0.034), vec3(0.007, 0.028, 0.024), pal);
        vec3 glowCol = mix(vec3(0.028, 0.130, 0.165), vec3(0.032, 0.145, 0.108), pal)
                     * (0.22 + 0.78 * midN);
        vec3 body = deepCol + glowCol * (0.26 + 0.50 * exp(-dBeer * 1.1))
                  + floorCol * trans * (0.55 + 0.55 * midN);
        col = F * refl + (1.0 - F) * body + glitter;
        // horizon mist: far water dissolves into the exact sky colour at the
        // horizon line (reuses skyColor at y = HORIZON -> no seam, halo carries)
        vec3 dH = normalize(vec3((p.x - 0.5) * aspect * 0.85, 0.012, -1.0));
        vec3 horC = skyColor(dH, M, pal, trebN, pres, hero, t);
        col = mix(horC, col, smoothstep(0.0, 0.085, dn));
    }

    // ---- vignette, ACES-ish tonemap, spatial-static triangular dither -----
    vec2 q = vec2(p.x * aspect, p.y);
    col *= 1.0 - 0.22 * smoothstep(0.55, 1.10, length(q));
    col = (col * (2.51 * col + 0.03)) / (col * (2.43 * col + 0.59) + 0.14);
    float dn1 = hash12(gl_FragCoord.xy + vec2(0.37, 0.71))
              + hash12(gl_FragCoord.xy + vec2(12.31, 45.77)) - 1.0;
    col += dn1 * (2.0 / 255.0);
    gl_FragColor = vec4(clamp(col, 0.0, 1.0), 1.0);
}
