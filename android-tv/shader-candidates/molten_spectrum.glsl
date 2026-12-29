precision highp float;
varying vec2 v_uv;
uniform float u_time;
uniform float u_bass;
uniform float u_mid;
uniform float u_treble;
uniform float u_energy;
uniform float u_beat;
uniform float u_tempo;
uniform vec2 u_resolution;
uniform sampler2D u_fft;
uniform sampler2D u_waveform;
uniform float u_slowEnergy;
uniform float u_phrase;

// ----------------------------------------------------------------------
// MOLTEN SPECTRUM  (gen-5 dossier #3, liquids)
// Intent: the audio spectrum poured in liquid chrome — a molten mountain
//         range where every peak is a frequency band, ember-lit from
//         below on the lows, mirrored in a dark glossy floor, with a
//         hair-thin live waveform filament above the crest.
// Perf:   texture-fetch dominated: 3 FFT taps + 1 waveform tap + 2-3
//         analytic-derivative noise evals per zone; floor pixels re-run
//         the profile once (mirror), worst ~8 fetches + 3 noise. No
//         marching, no derivatives (dFdx), single pass. Runs-full both
//         tiers per dossier — no degrade branch required.
// Time:   all trig phases TAU-wrapped; hero clock uses floor(t/T) hash.
// Audio:  geometry IS u_fft (log-warped bins 1-180, 5x gain, pow 0.7,
//         3-tap triangular blur); filament IS u_waveform; bass = ember
//         underglow + amplitude swell; treble = micro-churn shiver;
//         mid = soft-box warmth; beat = bead flare + filament widening;
//         slowEnergy = studio breathing; phrase = chrome->gold->copper.
//         v1-safe: slowEnergy/phrase only tint, never gate visibility.
// ----------------------------------------------------------------------

const float TAU = 6.28318530718;
const float LOG180 = 5.19295685;          // ln(180): d(bin)/dx of the warp

const vec3 C_EMBER  = vec3(1.30, 0.45, 0.12);   // molten interior
const vec3 C_CHROME = vec3(0.94, 0.94, 0.94);   // Schlick F0 chrome
const vec3 C_GOLD   = vec3(1.00, 0.72, 0.30);
const vec3 C_COPPER = vec3(0.95, 0.55, 0.38);
const vec3 C_FLOORE = vec3(0.055, 0.030, 0.024); // env: warm dark floor
const vec3 C_ZENITH = vec3(0.16, 0.20, 0.28);    // env: cool studio zenith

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

// Gradient noise with analytic derivatives (quintic fade, mod-256 lattice).
// Returns vec3(value, d/dx, d/dy).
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
    float k = va - vb - vc + vd;
    float val = va + u.x * (vb - va) + u.y * (vc - va) + u.x * u.y * k;
    vec2 der = ga + u.x * (gb - ga) + u.y * (gc - ga) + u.x * u.y * (ga - gb - gc + gd)
             + du * (u.yx * k + vec2(vb, vc) - va);
    return vec3(val, der);
}

// Log-frequency warp: x in 0..1 -> texture u over FFT bins ~1.5..180
// (<= ~8.4 kHz, where the music lives); slightly compressed sub-bass end
// so the kick hill doesn't own a third of the screen.
float warpU(float x) {
    return (1.5 * pow(120.0, x) + 0.5) / 512.0;
}

// Measured chain (Android FFTAnalyzer on real music): band means idle at
// 0.005-0.1, energy ~0.01, per-bin mags 0.002-0.035. Soft normalizers
// (1 - exp(-k x)) lift them into 0..1 without hard clipping.
float nrm(float v, float k) {
    return 1.0 - exp(-v * k);
}

// FFT magnitude -> terrain height: noise-floor knee, high-bin tilt
// compensation, square-root shaping (measured peaks ~0.035).
float shapeH(float h, float x) {
    return pow(clamp((h - 0.0015) * 14.0 * (1.0 + 3.0 * x), 0.0, 1.0), 0.5);
}

// Procedural studio: vertical gradient + two vertical soft-box "window"
// streaks in reflection-azimuth space — the trick that makes chrome chrome.
vec3 studioEnv(vec3 R, float warmth, float breathe) {
    vec3 env = mix(C_FLOORE, C_ZENITH, smoothstep(-0.55, 0.90, R.y));
    float az = atan(R.x, max(R.z, 0.06));
    float b1 = smoothstep(0.34, 0.06, abs(az + 0.95));
    float b2 = smoothstep(0.28, 0.05, abs(az - 0.80));
    vec3 boxCol = mix(vec3(2.10, 2.02, 1.86), vec3(2.20, 1.55, 0.92), warmth);
    float vband = smoothstep(-0.75, 0.10, R.y) * (1.0 - 0.72 * smoothstep(0.50, 0.95, R.y));
    env += (b1 + 0.72 * b2) * boxCol * vband;
    return env * breathe;
}

// Everything above the floor line: molten ridge, sky backdrop, filament.
// Also evaluated at a mirrored point for the floor reflection.
vec3 shadeUpper(vec2 p, float t) {
    float x = p.x;

    // normalized audio weather (see nrm note above).
    float bN = nrm(u_bass, 12.0);
    float mN = nrm(u_mid, 18.0);
    float tN = nrm(u_treble, 40.0);
    float eN = nrm(u_energy, 70.0);
    float sN = nrm(u_slowEnergy, 70.0);
    float pN = nrm(u_phrase, 60.0);

    // ---- hero pour (every 31 s, ~6.5 s active): base tilts, bead travels.
    float hcell = floor(t / 31.0);
    float pr = t - hcell * 31.0;
    float hh = hash21(vec2(hcell, 7.31));
    float he = smoothstep(0.0, 1.8, pr) * (1.0 - smoothstep(4.8, 6.5, pr));
    // pours happen only while the music plays (v1-safe: u_energy carries it)
    he *= smoothstep(0.15, 0.40, max(sN, eN));
    float tiltDir = hh < 0.5 ? -1.0 : 1.0;
    float tilt = 0.052 * he * tiltDir;                    // ~3 degrees
    float baseY = 0.36 + (x - 0.5) * tilt;

    // ---- FFT terrain: 3-tap triangular blur in SCREEN space (constant
    // visual width) — kills 8-bit bin steps on the left and turns 1-bin
    // tonal needles on the right into molten peaks.
    float dx = 0.012;
    float Hl = shapeH(texture2D(u_fft, vec2(warpU(x - dx), 0.5)).r, x);
    float Hc = shapeH(texture2D(u_fft, vec2(warpU(x), 0.5)).r, x);
    float Hr = shapeH(texture2D(u_fft, vec2(warpU(x + dx), 0.5)).r, x);
    float Hb = (Hl + 2.0 * Hc + Hr) * 0.25;
    float amp = 0.36 * (0.58 + 0.24 * bN + 0.22 * eN) * (1.0 + 0.09 * u_beat);

    // slope for free: outer-tap difference / their screen-space separation.
    float dHdx = (Hr - Hl) * amp / (2.0 * dx);

    // ---- molten churn: 2 octaves analytic-derivative noise flowing
    //      sideways; tiny idle swell so silence is resting mercury.
    float mAmp = 0.0030 + 0.011 * tN + 0.010 * eN
               + 0.0020 * (0.5 + 0.5 * sin(mod(t * 0.23, TAU)));
    vec3 g1 = gnoise2(vec2(x * 7.0 - t * 0.23, t * 0.11));
    vec3 g2 = gnoise2(vec2(x * 15.0 + t * 0.31, 3.7 - t * 0.07));
    float micro = (g1.x * 0.7 + g2.x * 0.3) * mAmp;
    float dmicro = (g1.y * 7.0 * 0.7 + g2.y * 15.0 * 0.3) * mAmp;
    // treble-only shiver octave: fine crest detail that lives with the hats
    vec3 g3 = gnoise2(vec2(x * 34.0 - t * 0.51, 8.9 + t * 0.13));
    micro += g3.x * 0.005 * tN;
    // shimmer rides the NORMAL harder than the geometry: specular streaks
    // flicker with the hats while the silhouette stays liquid-smooth.
    dmicro += g3.y * 34.0 * 0.009 * tN;

    float surf = baseY + Hb * amp + micro;
    float slope = dHdx + dmicro + tilt;
    float s = p.y - surf;                    // + above ridge, - inside metal

    // ---------------- sky backdrop ----------------
    vec3 sky = vec3(0.012, 0.012, 0.017)
             + vec3(0.040, 0.046, 0.062) * smoothstep(0.35, 1.05, p.y);
    sky += C_EMBER * 0.16 * exp(-max(s, 0.0) * 6.5) * (0.15 + 0.85 * bN);

    // ---------------- molten metal ----------------
    // Rounded-bead rollover: crest normal follows the profile, deeper metal
    // rolls toward the viewer like the shoulder of a molten bead.
    float td = clamp(-s / 0.09, 0.0, 1.0);
    float roll = sqrt(max(1.0 - td * td, 0.0));
    vec2 n2 = normalize(vec2(-slope, 1.0));
    vec3 N = normalize(vec3(n2.x * roll, n2.y * roll, 0.22 + 0.95 * td));
    vec3 R = vec3(2.0 * N.z * N.x, 2.0 * N.z * N.y, 2.0 * N.z * N.z - 1.0);

    // phrase walks the alloy: chrome -> gold -> copper.
    float w = clamp(pN * 1.3, 0.0, 1.0);
    vec3 F0 = mix(mix(C_CHROME, C_GOLD, clamp(w * 2.0, 0.0, 1.0)),
                  C_COPPER, clamp(w * 2.0 - 1.0, 0.0, 1.0));
    vec3 F = F0 + (1.0 - F0) * pow(1.0 - clamp(N.z, 0.0, 1.0), 5.0);
    float breathe = 0.72 + 0.65 * max(sN, eN * 0.6);
    vec3 metal = F * studioEnv(R, clamp(mN * 1.3, 0.0, 1.0), breathe) + vec3(0.015);

    // mercury meniscus: crisp specular rim hugging the crest line;
    // brightest where the crest actually curves (kills the flat-tube band).
    metal += vec3(1.35, 1.38, 1.45) * pow(clamp(N.y, 0.0, 1.0), 24.0)
           * (0.55 + 0.45 * eN)
           * (0.35 + 0.65 * smoothstep(0.0, 0.30, abs(slope)));

    // ember underglow: molten interior shining through near the skin,
    // plus a deep glow rising from beneath the range on the big lows.
    float ember = 0.12 + 1.05 * bN + 0.40 * u_beat;
    metal += C_EMBER * ember * (0.22 * exp(s * 11.0)
                                + 0.42 * exp(-max(p.y - 0.285, 0.0) * 20.0));

    // molten flow striations: faint layered banding parallel to the skin
    // (reuses g1 — no extra taps); fades out deep in the body.
    float stri = 0.5 + 0.5 * sin(TAU * (s * 26.0 + g1.x * 1.7) + mod(t * 0.9, TAU));
    metal *= 1.0 + (0.11 + 0.13 * eN) * (stri - 0.5) * (1.0 - td);

    // hero meniscus bead riding the crest (flares on beats).
    float xb = 0.06 + 0.88 * clamp((pr - 1.2) / 4.6, 0.0, 1.0);
    vec2 bd = vec2((x - xb) / 0.05, s / 0.014);
    float bead = exp(-dot(bd, bd)) * he * (1.0 + 2.2 * u_beat);
    metal += vec3(2.1, 1.65, 1.05) * bead;

    // crest anti-aliasing without derivatives (fixed pixel width).
    float aa = 1.5 / u_resolution.y;
    vec3 col = mix(metal, sky, smoothstep(0.0, aa, s));

    // ---------------- waveform filament ----------------
    // hair-thin live chrome wire above the crest; widens one beat-frame.
    float wv = texture2D(u_waveform, vec2(clamp(x, 0.0, 1.0), 0.5)).r * 2.0 - 1.0;
    float fy = surf + 0.13 + wv * (0.045 + 0.035 * eN);
    float fd = abs(p.y - fy);
    float fw = (1.0 + 1.6 * u_beat) * 1.0 / u_resolution.y;
    float fil = fw / (fd + fw);
    col += vec3(1.70, 1.75, 1.85) * fil * fil * fil * 0.80;

    return col;
}

void main() {
    float t = u_time;
    vec2 p = v_uv;
    float floorY = 0.285;

    vec3 col;
    if (p.y < floorY) {
        // glossy dark floor: mirror the whole upper scene with a ripple
        // warp that deepens with distance from the contact line.
        float dpth = floorY - p.y;
        vec3 gr = gnoise2(vec2(p.x * 9.0 + t * 0.12, dpth * 22.0 - t * 0.21));
        float rip = gr.x * 0.011 * (1.0 + 5.0 * dpth)
                  * (0.16 + 1.2 * nrm(u_treble, 40.0));
        vec2 pm = vec2(p.x + rip * 0.35, floorY + dpth * 1.06 + rip);
        vec3 refl = shadeUpper(pm, t);
        float fade = 0.55 * exp(-dpth * 3.2);
        col = vec3(0.014, 0.013, 0.016) + refl * fade * vec3(0.80, 0.85, 0.92);
        col += C_EMBER * 0.10 * exp(-dpth * 7.0) * (0.15 + 0.85 * nrm(u_bass, 12.0));
    } else {
        col = shadeUpper(p, t);
    }

    // ACES-ish tonemap (Narkowicz fit) + gentle lift.
    col *= 1.05;
    col = (col * (2.51 * col + 0.03)) / (col * (2.43 * col + 0.59) + 0.14);
    col = clamp(col, 0.0, 1.0);

    // shaped vignette, slightly high anchor (ridge sits low in frame).
    vec2 vc = (v_uv - vec2(0.5, 0.45)) * vec2(1.15, 1.45);
    float vig = 1.0 - smoothstep(0.42, 1.35, length(vc));
    col *= 0.34 + 0.66 * vig;

    // in-scene grain; the pattern refreshes at full frame rate while the
    // music plays and settles to a slow shimmer in silence (resting metal).
    float gRate = 2.0 + 28.0 * nrm(u_energy, 70.0);
    float gFrame = floor(t * gRate);
    float gr2 = hash21(gl_FragCoord.xy + vec2(mod(gFrame * 13.7, 61.0),
                                              mod(gFrame * 7.3, 83.0)));
    col += (gr2 - 0.5) * (1.4 / 255.0);

    gl_FragColor = vec4(max(col, vec3(0.0)), 1.0);
}
