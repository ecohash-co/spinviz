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
// aurora_sea — cinematic ambient v2
// Intent: slow green-teal curtains crowned in violet/rose over a low
//         horizon, mirrored in a ripple-warped black sea.
// Craft:  curtain field is FBM of quintic gradient noise with height in
//         the domain (organic vertical folds, not extruded value-noise
//         columns). u_slowEnergy = curtain brightness. u_phrase walks
//         the oval inland / up the sky (~12s). u_beat = crown sparkle only.
// Scale:  hairline ice / shore plus two almost-still floes in the water.
// Hero:   curtain surge, period 28s from hash(floor(t/28)), ~3s, one band
//         taller and hotter (bloom food).
// Perf:   9 gnoise + 3 vnoise (12 evals). y-fold: one aurora eval for sky
//         and sea. No marching.
// Time:   unbounded-u_time safe. Fast phases tw = mod(u_time, 200*PI) with
//         k*0.01 Hz; drifts wrap the mod-256 hash lattice.
// ============================================================================

const vec3 C_NIGHT  = vec3(0.016, 0.031, 0.059);
const vec3 C_GREEN  = vec3(0.10,  0.85,  0.42);
const vec3 C_TEAL   = vec3(0.12,  0.62,  0.58);
const vec3 C_VIOLET = vec3(0.38,  0.22,  0.62);
const vec3 C_ROSE   = vec3(0.71,  0.30,  0.47);
const vec3 C_HAZE   = vec3(0.13,  0.22,  0.27);
const vec3 C_ICE    = vec3(0.58,  0.76,  0.80);
const vec3 C_HOT    = vec3(0.55,  1.22,  0.72);
const float HOR = -0.16;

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

float gnoise(vec2 p){
    vec2 i = floor(p);
    vec2 f = fract(p);
    vec2 u = f * f * f * (f * (f * 6.0 - 15.0) + 10.0);
    float a = dot(hash22(i) * 2.0 - 1.0, f);
    float b = dot(hash22(i + vec2(1.0, 0.0)) * 2.0 - 1.0, f - vec2(1.0, 0.0));
    float c = dot(hash22(i + vec2(0.0, 1.0)) * 2.0 - 1.0, f - vec2(0.0, 1.0));
    float d = dot(hash22(i + vec2(1.0, 1.0)) * 2.0 - 1.0, f - vec2(1.0, 1.0));
    return mix(mix(a, b, u.x), mix(c, d, u.x), u.y);
}

float fbmG3(vec2 p){
    float s = 0.0;
    float a = 0.5;
    float tot = 0.0;
    for (int i = 0; i < 3; i++){
        s += a * (gnoise(p) * 0.5 + 0.5);
        tot += a;
        p = p * 2.02 + vec2(37.3, 17.7);
        a *= 0.5;
    }
    return s / tot;
}

vec3 tonemapACES(vec3 x){
    return clamp((x * (2.51 * x + 0.03)) / (x * (2.43 * x + 0.59) + 0.14), 0.0, 1.0);
}

float stars(vec2 sp, float tw){
    vec2 sc = sp * 36.0;
    vec2 id = floor(sc);
    vec2 gv = fract(sc) - 0.5;
    float h = hash12(id);
    float sel = step(0.935, h);
    vec2 off = (vec2(fract(h * 37.0), fract(h * 91.0)) - 0.5) * 0.68;
    float d = length(gv - off);
    float pt = 1.0 - smoothstep(0.0, 0.09, d);
    float freq = 0.40 + 0.01 * floor(h * 160.0);
    float twk = 0.55 + 0.45 * sin(tw * freq + h * 41.0);
    return sel * pt * twk;
}

float floe(vec2 q, vec2 c, vec2 ab){
    vec2 d = (q - c) / ab;
    return exp(-dot(d, d));
}

vec3 aurora(vec2 sp, float tw, float surgeX, float surgeAmt){
    float climb = u_phrase;
    float glow = 0.76 + 0.58 * u_slowEnergy + 0.05 * u_energy;
    float bassTall = 2.52 - 0.92 * climb - 0.26 * u_bass;
    float base0 = 0.018 + 0.115 * climb;

    float dx = sp.x - surgeX;
    float band = exp(-dx * dx * 15.0);
    float surge = surgeAmt * band;
    float tall = bassTall * (1.0 - 0.68 * surge);

    float tWx = mod(u_time * 0.011, 256.0);
    float tWy = mod(u_time * 0.017, 256.0);
    float warp = fbmG3(vec2(sp.x * 0.78 + tWx, tWy + 4.7)) - 0.5;

    float shearA = 0.52 + 0.22 * sin(tw * 0.02 + 0.4);
    float tAx = mod(u_time * 0.013, 256.0);
    float tAy = mod(u_time * 0.021, 256.0);
    float rcA = sp.x * 2.05 + warp * 1.35 + sp.y * shearA + tAx;
    float nA = fbmG3(vec2(rcA, sp.y * 0.72 + tAy + 8.1));
    float rayA = smoothstep(0.44, 0.73, nA);
    rayA *= rayA;
    float scallopA = 0.020 * sin(sp.x * 1.35 + tw * 0.02)
                   + 0.014 * sin(sp.x * 2.70 + tw * 0.01 + 2.1);
    float hA = sp.y - (base0 + scallopA);
    float envA = smoothstep(-0.020, 0.055, hA) * exp(-max(hA, 0.0) * tall);
    vec3 gradA = mix(C_GREEN, C_TEAL, clamp(hA * 2.4, 0.0, 1.0));
    gradA = mix(gradA, C_VIOLET, smoothstep(0.18, 0.56, hA));
    gradA += C_ROSE * smoothstep(0.36, 0.80, hA) * 0.50;
    float coreA = rayA * envA;
    vec3 acc = gradA * coreA * 0.95 * glow;
    acc += C_HOT * coreA * coreA * (1.35 + 3.5 * surge) * glow;

    float shearB = -0.38 + 0.26 * sin(tw * 0.01 + 1.3);
    float tBx = mod(u_time * 0.0187, 256.0);
    float tBy = mod(u_time * 0.026, 256.0);
    float rcB = sp.x * 3.15 + warp * 2.05 + sp.y * shearB - tBx;
    float nB = fbmG3(vec2(rcB, sp.y * 1.05 + tBy + 15.6));
    float rayB = smoothstep(0.48, 0.78, nB);
    rayB *= rayB;
    float scallopB = 0.028 * sin(sp.x * 1.90 - tw * 0.01 + 4.0);
    float hB = sp.y - (base0 + 0.034 + scallopB);
    float envB = smoothstep(-0.015, 0.040, hB) * exp(-max(hB, 0.0) * (tall + 1.05));
    vec3 gradB = mix(C_GREEN * 1.12, C_TEAL, clamp(hB * 3.0, 0.0, 1.0));
    gradB = mix(gradB, C_VIOLET, smoothstep(0.14, 0.44, hB));
    float coreB = rayB * envB;
    acc += gradB * coreB * 0.50 * glow * (0.92 + 0.12 * u_mid);
    acc += C_HOT * coreB * coreB * 0.55 * glow;

    float crown = max(smoothstep(0.30, 0.66, hA) * coreA,
                      smoothstep(0.22, 0.52, hB) * coreB);
    float spk = step(0.972, hash12(floor(sp * vec2(52.0, 24.0) + 9.1)));
    acc += vec3(0.98, 0.84, 1.06) * spk * u_beat * crown * 1.25;

    float fx = sp.x - 0.33;
    float focus = 0.52 + 0.48 * exp(-fx * fx * 1.05);
    focus = max(focus, 0.82 * surge);
    return acc * focus;
}

void main(){
    vec2 p = v_uv - 0.5;
    p.x *= u_resolution.x / u_resolution.y;
    float tw = mod(u_time, 628.3185307);

    float hy = p.y - HOR;
    float inWater = 1.0 - smoothstep(-0.003, 0.003, hy);
    float depth = max(-hy, 0.0);

    float tRip = mod(u_time * 0.22, 256.0);
    float tSw  = mod(u_time * 0.05, 256.0);
    float tBrk = mod(u_time * 0.08, 256.0);
    float rip   = vnoise(vec2(p.x * 7.0,            depth * 24.0 - tRip)) - 0.5;
    float swell = vnoise(vec2(p.x * 1.7 + tSw,      depth * 3.2)) - 0.5;
    float brk   = vnoise(vec2(p.x * 9.6 + tBrk,     depth * 18.0));

    vec2 sp;
    sp.x = p.x + inWater * (rip * 0.055 + swell * 0.13 + (brk - 0.5) * 0.07)
                 * (1.0 + depth * 1.75);
    sp.y = mix(hy, depth * 1.40 + rip * 0.032 + (brk - 0.5) * 0.045, inWater);

    float tHero = mod(u_time, 7168.0);
    float epoch = floor(tHero / 28.0);
    float age = tHero - epoch * 28.0;
    vec2 eh = hash22(vec2(epoch, 19.7));
    float surgeX = (eh.x * 2.0 - 1.0) * 0.70;
    float t0 = 1.6 + eh.y * 21.0;
    float hAge = age - t0;
    float surgeAmt = smoothstep(0.0, 0.70, hAge) * (1.0 - smoothstep(2.45, 3.25, hAge));
    surgeAmt *= 0.70 + 0.30 * fract(eh.x * 13.7);

    vec3 aur = aurora(sp, tw, surgeX, surgeAmt);
    float aurLum = dot(aur, vec3(0.299, 0.587, 0.114));

    float hazeY = abs(hy - 0.06 * u_phrase);
    vec3 skyCol = C_NIGHT * (0.75 + 0.50 * exp(-max(hy, 0.0) * 2.0));
    skyCol += C_HAZE * exp(-hazeY * 8.5) * 0.48;

    float st = stars(vec2(sp.x, max(sp.y, 0.0)), tw);
    skyCol += vec3(0.75, 0.82, 0.95) * st * (0.48 + 0.52 * u_treble)
            * (1.0 - clamp(aurLum * 2.0, 0.0, 0.8));
    skyCol += aur;

    float chop = 0.52 + 0.48 * brk;
    float fres = exp(-depth * 2.85);
    float reflAmt = (0.26 + 0.22 * chop) * fres + 0.055;
    vec3 waterBase = mix(vec3(0.010, 0.022, 0.034),
                         vec3(0.004, 0.009, 0.015),
                         clamp(depth * 2.2, 0.0, 1.0));
    float glint = max(rip, 0.0);
    glint = glint * glint * 3.4 * exp(-depth * 3.2);
    vec3 waterCol = waterBase + skyCol * reflAmt * vec3(0.68, 0.88, 1.0);
    waterCol += aur * glint * (0.18 + 0.28 * u_treble);

    vec3 col = mix(skyCol, waterCol, inWater);

    float iceLine = exp(-abs(hy) * 185.0);
    float bays = 0.40 + 0.60 * sin(p.x * 17.4 + 0.4) * sin(p.x * 6.1 + 1.8);
    vec2 q = vec2(p.x, hy);
    float fl = floe(q, vec2( 0.21 + 0.010 * sin(tw * 0.01 + 0.5), -0.014), vec2(0.155, 0.0066))
             + 0.72 * floe(q, vec2(-0.47 + 0.008 * sin(tw * 0.01 + 2.2), -0.020), vec2(0.102, 0.0055));
    col *= 1.0 - 0.16 * exp(-abs(hy + 0.007) * 95.0) * inWater;
    col += C_ICE * iceLine * bays * 0.17;
    col += C_ICE * fl * inWater * 0.14;
    col += aur * fl * inWater * 0.10;

    float vig = 1.0 - 0.36 * smoothstep(0.32, 1.22, length(p - vec2(0.10, 0.05)));
    col *= vig;
    col = tonemapACES(col);
    float lum = dot(col, vec3(0.299, 0.587, 0.114));
    col = mix(vec3(lum), col, 0.82 + 0.18 * smoothstep(0.0, 0.35, lum));
    float gr = hash12(v_uv * u_resolution + vec2(mod(u_time * 61.0, 256.0), mod(u_time * 83.0, 256.0)));
    col += (gr - 0.5) * (1.6 / 255.0);

    gl_FragColor = vec4(max(col, vec3(0.0)), 1.0);
}
