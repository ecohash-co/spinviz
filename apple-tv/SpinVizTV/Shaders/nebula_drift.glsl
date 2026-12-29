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

// ============================================================================
// nebula_drift — cinematic v2
// Intent: vast dust drifting past an off-center warm core; indigo -> mauve ->
//         amber grade, teal density-edge, three parallax star sheets. A darker
//         dust lane crosses the core (scale cue). Body is gradient-noise FBM;
//         thickness is one fixed 16-step view ray (participating-media cheat).
//         Phrase rotates/drifts the near veil; slowEnergy swells core glow;
//         beat is a tiny kernel spark only. Rare core flare (~40 s, ~2 s) is
//         bloom food.
// Perf:   13 gnoise evals (warp 3+2, body 4, veil 3, lane 1) + 16 density
//         samples reusing one gnoise + 3 cell-hash star layers. for-16, no
//         early-out, no derivatives, no unique FBM per step.
// Time:   unbounded-u_time. Fast phases tw = mod(u_time, 200*PI), freqs are
//         k*0.01. Noise drifts wrap at 256 (hash lattice). Hero slots wrap at
//         256*40 s.
// ============================================================================

const vec3 C_SPACE  = vec3(0.020, 0.024, 0.046);
const vec3 C_INDIGO = vec3(0.085, 0.080, 0.190);
const vec3 C_MAUVE  = vec3(0.430, 0.255, 0.330);
const vec3 C_AMBER  = vec3(0.980, 0.700, 0.420);
const vec3 C_TEAL   = vec3(0.180, 0.420, 0.430);
const vec3 C_CORE   = vec3(1.000, 0.900, 0.720);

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

float gnoise(vec2 p){
    vec2 i = floor(p);
    vec2 f = fract(p);
    vec2 u = f*f*f*(f*(f*6.0-15.0)+10.0);
    float a = dot(hash22(i)*2.0-1.0, f);
    float b = dot(hash22(i+vec2(1.0,0.0))*2.0-1.0, f-vec2(1.0,0.0));
    float c = dot(hash22(i+vec2(0.0,1.0))*2.0-1.0, f-vec2(0.0,1.0));
    float d = dot(hash22(i+vec2(1.0,1.0))*2.0-1.0, f-vec2(1.0,1.0));
    return mix(mix(a,b,u.x), mix(c,d,u.x), u.y);
}

// lacunarity 2.0 so the 256-periodicity survives octaves
float fbm2(vec2 p){
    float s = 0.5 * (gnoise(p) * 0.5 + 0.5);
    p = p * 2.0 + vec2(37.3, 17.7);
    s += 0.25 * (gnoise(p) * 0.5 + 0.5);
    return s * (1.0 / 0.75);
}

float fbm3(vec2 p){
    float s = 0.0;
    float a = 0.5;
    float tot = 0.0;
    for (int i = 0; i < 3; i++){
        s += a * (gnoise(p) * 0.5 + 0.5);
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
        s += a * (gnoise(p) * 0.5 + 0.5);
        tot += a;
        p = p * 2.0 + vec2(37.3, 17.7);
        a *= 0.52;
    }
    return s / tot;
}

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

    float exposure = 0.90 + 0.12 * u_slowEnergy
                   + 0.030 * sin(tw * 0.01 + 1.7)
                   + 0.018 * sin(tw * 0.03 + 4.1);
    float twAmp = clamp(0.28 + 0.42 * u_treble, 0.0, 0.72);

    vec2 corePos = vec2(-0.24, 0.11);
    vec2 cp = p - corePos;
    float cd = length(cp * vec2(1.0, 1.18));
    float coreProx = exp(-cd * 2.1);

    // rare hero: hashed 40 s slots, ~2 s hot core flare
    float tHero = mod(u_time, 10240.0);    // 256*40, matches hash lattice
    float slot = floor(tHero / 40.0);
    float local = mod(tHero, 40.0);
    vec2 hs = hash22(vec2(slot, 9.17));
    float gate = step(0.30, hs.x);
    float t0 = 5.0 + 20.0 * hs.y;
    float dtF = local - t0;
    float flare = gate * smoothstep(0.0, 0.30, dtF) * smoothstep(2.00, 1.40, dtF);

    // scale cue: dark dust lane crossing the core (bowed band, 1 gnoise ragged)
    float along =  0.55 * cp.x + 0.84 * cp.y;
    float across = -0.84 * cp.x + 0.55 * cp.y;
    float bow = 0.10 * along * along + 0.045;
    float rag = gnoise(vec2(along * 2.4 + mod(u_time * 0.0031, 256.0), 8.3));
    float halfW = 0.050 + 0.026 * rag;
    float dust = 1.0 - smoothstep(halfW, halfW * 2.15, abs(across - bow));
    dust *= smoothstep(1.08, 0.26, abs(along));

    vec2 driftA = vec2(mod(u_time * 0.00470, 256.0), mod(u_time * 0.00291, 256.0));
    vec2 pa = p * 1.55 + driftA;
    float w1 = fbm3(pa + vec2(13.7, 51.2));
    float w2 = fbm2(pa + vec2(71.3, 97.1));
    float dA = fbm4(pa + vec2(w1 - 0.5, w2 - 0.5) * 1.35);

    float dens = dA + 0.17 * coreProx - 0.03;
    dens += 0.05 * u_slowEnergy * (dA - 0.5) + 0.025 * u_slowEnergy;
    float aA = smoothstep(0.38, 0.76, dens);
    vec3 nebA = mix(C_INDIGO, C_MAUVE, smoothstep(0.34, 0.68, dens + 0.05 * u_mid * coreProx));
    nebA = mix(nebA, C_AMBER, smoothstep(0.60, 0.94, dens + 0.22 * coreProx) * (0.30 + 0.70 * coreProx));
    float band = smoothstep(0.36, 0.45, dens) * (1.0 - smoothstep(0.45, 0.56, dens));
    nebA += C_TEAL * band * 0.20;
    nebA *= 1.0 - 0.64 * dust;

    // near veil: phrase rotates about the core and drifts the sheet
    float pang = u_phrase * 0.45;
    float pc = cos(pang);
    float ps = sin(pang);
    vec2 vr = p - corePos;
    vec2 pv = vec2(pc * vr.x - ps * vr.y, ps * vr.x + pc * vr.y) + corePos;
    pv += vec2(u_phrase * 0.12, -u_phrase * 0.07);
    vec2 driftB = vec2(mod(u_time * 0.00930 + u_phrase * 0.55, 256.0),
                       mod(u_time * -0.00160 - u_phrase * 0.30, 256.0));
    float dB = fbm3(pv * 2.7 + driftB + vec2(31.4, 47.9));
    float aB = smoothstep(0.58, 0.90, dB) * 0.30;
    vec3 nebB = mix(C_INDIGO * 1.7, C_MAUVE * 0.75, smoothstep(0.55, 0.90, dB));
    nebB += C_TEAL * 0.10 * smoothstep(0.62, 0.72, dB) * (1.0 - smoothstep(0.72, 0.85, dB));

    // 16-step view ray through density. No early-out (ES2). One gnoise per sample.
    vec3 vol = vec3(0.0);
    float trans = 1.0;
    float transFront = 1.0;
    float fi = 0.5;
    for (int i = 0; i < 16; i++){
        float z = fi * 0.0625;
        float zc = z - 0.5;
        vec2 q = p * (1.0 - 0.26 * zc) + driftA
               + vec2(w1 - 0.5, w2 - 0.5) * (0.70 + 0.20 * z);
        float n = gnoise(q * 2.05 + vec2(z * 2.4, 13.7));
        float dustZ = dust * (1.0 - z);
        float densZ = max(dens * 0.82 + 0.20 * n - 0.08 - 0.38 * dustZ, 0.0);
        densZ *= 0.72 + 0.28 * (1.0 - 4.0 * zc * zc);
        float ext = densZ * 2.15 + dustZ * 2.60;
        float absorb = 1.0 - exp(-ext * 0.0625);
        vec2 cq = q - corePos;
        float l2 = dot(cq, cq) + zc * zc * 0.20;
        float L = (0.20 + 0.62 * u_slowEnergy) / (l2 * 5.2 + 0.11);
        L = min(L, 2.8);
        L *= 1.0 + 2.2 * flare * exp(-l2 * 7.0);
        vec3 alb = mix(C_INDIGO, C_MAUVE, clamp(densZ * 1.35, 0.0, 1.0));
        alb = mix(alb, C_AMBER, clamp(coreProx * 0.85 + densZ * 0.20, 0.0, 1.0));
        float edge = densZ * (1.0 - densZ) * 4.0;
        alb += C_TEAL * edge * edge * 0.14;
        alb *= 1.0 - 0.70 * dustZ;
        vol += trans * absorb * alb * (0.10 + L);
        trans *= (1.0 - absorb);
        transFront = mix(trans, transFront, step(0.5, z));
        fi += 1.0;
    }

    vec3 col = C_SPACE * (1.0 - 0.30 * smoothstep(0.2, 1.1, length(p)));
    vec3 stFar  = starLayer(p * 26.0 + vec2(mod(u_time * 0.030, 256.0), 7.0),   0.09, twAmp,        tw) * 0.28;
    vec3 stMid  = starLayer(p * 15.0 + vec2(mod(u_time * 0.042, 256.0), 41.0),  0.07, twAmp * 0.80, tw) * 0.40;
    vec3 stNear = starLayer(p * 8.0  + vec2(mod(u_time * 0.058, 256.0), 113.0), 0.05, twAmp * 0.60, tw) * 0.55;

    col += stFar * (1.0 - aA * 0.90) * (0.55 + 0.45 * trans);
    col = col * (1.0 - aA * 0.72) + nebA * aA;
    col = col * (0.78 + 0.22 * trans) + vol;
    col += stMid * (1.0 - aA * 0.35) * (1.0 - aB * 0.80);
    col = col * (1.0 - aB * 0.65) + nebB * aB;
    col += stNear;

    float swell = 1.0 + 0.70 * u_slowEnergy;
    float spark = 1.0 + 0.07 * u_beat;
    float glow = min((0.020 + 0.034 * flare) / (cd * cd + 0.008), 2.6 + 1.3 * flare);
    float kernel = min(0.0035 / (cd * cd + 0.0016), 2.2);
    col += (C_AMBER * glow * 0.30 * swell
          + C_CORE * kernel * 0.38 * spark * (1.0 + 3.2 * flare))
         * (1.0 - aB * 0.55) * mix(1.0, transFront, 0.65) * (1.0 - 0.45 * dust);

    col *= exposure;
    float vig = 1.0 - 0.42 * smoothstep(0.30, 1.15, length(p - corePos * 0.35));
    col *= vig;
    col = tonemapACES(col);
    float lum = dot(col, vec3(0.299, 0.587, 0.114));
    col = mix(vec3(lum), col, 0.80 + 0.20 * smoothstep(0.0, 0.30, lum));
    float gr = hash12(v_uv * u_resolution + vec2(mod(u_time * 61.0, 256.0), mod(u_time * 83.0, 256.0)));
    col += (gr - 0.5) * (1.6 / 255.0);

    gl_FragColor = vec4(col, 1.0);
}
