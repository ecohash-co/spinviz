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

// ============================================================================
// nebula_drift — Cosmic & Atmosphere candidate 1/3
// Intent: a vast dust nebula drifting almost imperceptibly past a warm stellar
//         core set off-center; indigo -> mauve -> amber film grade, a thin teal
//         accent along the density edge, three parallax star sheets for depth.
// Perf:   ~12 value-noise evals total (2-ch domain warp 3+2 oct, body 4 oct,
//         near veil 3 oct) + 3 cell-hash star layers. No marching, no branches.
// Time:   unbounded-u_time safe. Fast phases use tw = mod(u_time, 200*PI) and
//         ONLY frequencies that are integer multiples of 0.01 (seamless at the
//         wrap). All noise drifts wrap at 256 = the lattice period (hashes are
//         mod-256 periodic), so drift wraps are invisible.
// ============================================================================

const vec3 C_SPACE  = vec3(0.020, 0.024, 0.046);
const vec3 C_INDIGO = vec3(0.085, 0.080, 0.190);
const vec3 C_MAUVE  = vec3(0.430, 0.255, 0.330);
const vec3 C_AMBER  = vec3(0.980, 0.700, 0.420);
const vec3 C_TEAL   = vec3(0.180, 0.420, 0.430);
const vec3 C_CORE   = vec3(1.000, 0.900, 0.720);

// -- mod-256-periodic hashes (safe for unbounded drifting domains) -----------
float hash12(vec2 p){
    p = mod(p, 256.0);
    vec3 p3 = fract(vec3(p.x, p.y, p.x) * 0.1031);
    p3 += dot(p3, p3.yzx + 33.33);
    return fract((p3.x + p3.y) * p3.z);
}

vec2 hash22(vec2 p){
    p = mod(p, 256.0);
    vec3 p3 = fract(vec3(p.x, p.y, p.x) * vec3(0.1031, 0.1030, 0.0973));
    p3 += dot(p3, p3.yzx + 33.33);
    return fract((p3.xx + p3.yz) * p3.zy);
}

float vnoise(vec2 p){
    vec2 i = floor(p);
    vec2 f = fract(p);
    vec2 u2 = f * f * (3.0 - 2.0 * f);
    float a = hash12(i);
    float b = hash12(i + vec2(1.0, 0.0));
    float c = hash12(i + vec2(0.0, 1.0));
    float d = hash12(i + vec2(1.0, 1.0));
    return mix(mix(a, b, u2.x), mix(c, d, u2.x), u2.y);
}

// lacunarity is exactly 2.0 everywhere so the 256-periodicity survives octaves
float fbm2(vec2 p){
    float s = 0.5 * vnoise(p);
    p = p * 2.0 + vec2(37.3, 17.7);
    s += 0.25 * vnoise(p);
    return s * (1.0 / 0.75);
}

float fbm3(vec2 p){
    float s = 0.0;
    float a = 0.5;
    float tot = 0.0;
    for (int i = 0; i < 3; i++){
        s += a * vnoise(p);
        tot += a;
        p = p * 2.0 + vec2(37.3, 17.7);
        a *= 0.5;
    }
    return s / tot;
}

float fbm4(vec2 p){
    float s = 0.0;
    float a = 0.5;
    float tot = 0.0;
    for (int i = 0; i < 4; i++){
        s += a * vnoise(p);
        tot += a;
        p = p * 2.0 + vec2(37.3, 17.7);
        a *= 0.52;
    }
    return s / tot;
}

// -- one star sheet: cell hash, per-star size/tint/twinkle-phase -------------
// twinkle freqs are k*0.01 so they are seamless across the tw wrap.
vec3 starLayer(vec2 sp, float density, float twAmp, float tw){
    vec2 ci = floor(sp);
    vec2 cf = fract(sp);
    vec2 h = hash22(ci);
    float sel = step(h.x, density);
    vec2 spos = vec2(0.20, 0.20) + 0.60 * fract(h * 7.31);
    float d = length(cf - spos);
    float r1 = fract(h.x * 61.7 + h.y * 113.3);
    float freq = 0.40 + 0.01 * floor(r1 * 160.0);
    float ph = h.y * 6.2831853;
    float twk = 1.0 - twAmp * (0.5 + 0.5 * sin(tw * freq + ph));
    float star = max(0.012 / (d * d + 0.004) - 0.35, 0.0);
    float bright = 0.30 + 0.70 * h.y * h.y;
    vec3 tint = mix(vec3(0.72, 0.80, 1.00), vec3(1.00, 0.93, 0.85), h.y);
    return tint * (star * bright * twk * sel);
}

vec3 tonemapACES(vec3 x){
    return clamp((x * (2.51 * x + 0.03)) / (x * (2.43 * x + 0.59) + 0.14), 0.0, 1.0);
}

void main(){
    vec2 p = v_uv - 0.5;
    p.x *= u_resolution.x / u_resolution.y;
    float tw = mod(u_time, 628.3185307);   // 200*PI

    // audio conditioning (uniforms arrive pre-smoothed 0..1)
    float exposure = 0.90 + 0.13 * u_energy
                   + 0.030 * sin(tw * 0.01 + 1.7)
                   + 0.018 * sin(tw * 0.03 + 4.1);
    float twAmp = clamp(0.28 + 0.42 * u_treble, 0.0, 0.72);

    // compositional anchor: stellar core, off-center (upper-left third)
    vec2 corePos = vec2(-0.24, 0.11);
    vec2 cp = p - corePos;
    float cd = length(cp * vec2(1.0, 1.18));
    float coreProx = exp(-cd * 2.1);

    // --- nebula plane A: domain-warped body (far, slowest drift) ---
    vec2 driftA = vec2(mod(u_time * 0.00470, 256.0), mod(u_time * 0.00291, 256.0));
    vec2 pa = p * 1.55 + driftA;
    float w1 = fbm3(pa + vec2(13.7, 51.2));
    float w2 = fbm2(pa + vec2(71.3, 97.1));
    float dA = fbm4(pa + vec2(w1 - 0.5, w2 - 0.5) * 1.35);

    float dens = dA + 0.17 * coreProx - 0.03;
    dens += 0.05 * u_bass * (dA - 0.5) + 0.03 * u_bass;   // bass swells the big body
    float aA = smoothstep(0.40, 0.80, dens);
    vec3 nebA = mix(C_INDIGO, C_MAUVE, smoothstep(0.34, 0.68, dens + 0.05 * u_mid * coreProx));
    nebA = mix(nebA, C_AMBER, smoothstep(0.60, 0.94, dens + 0.22 * coreProx) * (0.30 + 0.70 * coreProx));
    float band = smoothstep(0.36, 0.45, dens) * (1.0 - smoothstep(0.45, 0.56, dens));
    nebA += C_TEAL * band * 0.20;   // restrained complement, edge only

    // --- nebula plane B: near cool veils (faster parallax, drifts opposed) ---
    vec2 driftB = vec2(mod(u_time * 0.00930, 256.0), mod(u_time * -0.00160, 256.0));
    float dB = fbm3(p * 2.7 + driftB + vec2(31.4, 47.9));
    float aB = smoothstep(0.58, 0.90, dB) * 0.30;
    vec3 nebB = mix(C_INDIGO * 1.7, C_MAUVE * 0.75, smoothstep(0.55, 0.90, dB));
    nebB += C_TEAL * 0.10 * smoothstep(0.62, 0.72, dB) * (1.0 - smoothstep(0.72, 0.85, dB));

    // --- background + three star sheets at increasing parallax rates ---
    vec3 col = C_SPACE * (1.0 - 0.30 * smoothstep(0.2, 1.1, length(p)));
    vec3 stFar  = starLayer(p * 26.0 + vec2(mod(u_time * 0.030, 256.0), 7.0),   0.09, twAmp,        tw) * 0.28;
    vec3 stMid  = starLayer(p * 15.0 + vec2(mod(u_time * 0.042, 256.0), 41.0),  0.07, twAmp * 0.80, tw) * 0.40;
    vec3 stNear = starLayer(p * 8.0  + vec2(mod(u_time * 0.058, 256.0), 113.0), 0.05, twAmp * 0.60, tw) * 0.55;

    // depth-ordered composite: far stars < nebula body < mid stars < veils < near stars
    col += stFar * (1.0 - aA * 0.90);
    col = col * (1.0 - aA * 0.75) + nebA * aA;
    col += stMid * (1.0 - aA * 0.35) * (1.0 - aB * 0.80);
    col = col * (1.0 - aB * 0.65) + nebB * aB;
    col += stNear;

    // --- stellar core: clamped inverse-square glow, veils silhouette it ---
    float glow = min(0.020 / (cd * cd + 0.008), 2.6);
    float kernel = min(0.0035 / (cd * cd + 0.0016), 2.2);
    float beatBloom = 1.0 + 0.10 * u_beat;
    col += (C_AMBER * glow * 0.30 + C_CORE * kernel * 0.38) * beatBloom * (1.0 - aB * 0.55);

    // --- grade: exposure breath, shaped vignette, filmic curve, shadow desat ---
    col *= exposure;
    float vig = 1.0 - 0.42 * smoothstep(0.30, 1.15, length(p - corePos * 0.35));
    col *= vig;
    col = tonemapACES(col);
    float lum = dot(col, vec3(0.299, 0.587, 0.114));
    col = mix(vec3(lum), col, 0.80 + 0.20 * smoothstep(0.0, 0.30, lum));
    float gr = hash12(v_uv * u_resolution + vec2(mod(u_time * 61.0, 256.0), mod(u_time * 83.0, 256.0)));
    col += (gr - 0.5) * (1.6 / 255.0);   // kill TV banding

    gl_FragColor = vec4(col, 1.0);
}
