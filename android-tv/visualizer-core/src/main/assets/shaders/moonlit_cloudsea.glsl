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
// moonlit_cloudsea — cinematic ambient v2
// Intent: gliding above a sea of cloud tops silvered by a low moon at
//         upper-left; moon-facing slopes catch a specular sheen, gaps drop
//         into blue-black, haze holds the horizon under a quiet star field.
// Craft:  FBM of quintic gradient noise for large cloud forms; value noise
//         for maria / stars / grain. u_slowEnergy = exposure + air; u_phrase
//         banks altitude and haze (weather). u_beat = rim glints only.
// Scale:  distant two-pixel aircraft strobe, ~2s, rare on the horizon.
// Hero:   meteor streak, period 35s from hash(floor(t/35)), ~1.2s, hot
//         white-blue for bloom.
// Perf:   9 gnoise + 2 vnoise (~11 evals). 2.5D plane, no marching.
// Time:   unbounded-u_time safe. Fast phases tw = mod(u_time, 200*PI) with
//         k*0.01 Hz; drifts wrap the mod-256 hash lattice.
// ============================================================================

const vec3 C_SKY    = vec3(0.012, 0.017, 0.040);
const vec3 C_HAZE   = vec3(0.108, 0.138, 0.205);
const vec3 C_CSHAD  = vec3(0.070, 0.090, 0.150);
const vec3 C_CMID   = vec3(0.160, 0.195, 0.280);
const vec3 C_SILVER = vec3(0.735, 0.800, 0.905);
const vec3 C_MOON   = vec3(0.995, 0.970, 0.905);
const vec3 C_WARMA  = vec3(0.870, 0.720, 0.480);
const vec3 C_METEOR = vec3(1.25, 1.42, 1.95);
const vec2 MP = vec2(-0.36, 0.30);
const float HY = 0.185;
const float MR = 0.046;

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

float fbmG5f(vec2 p, float fade){
    float s = 0.0;
    float a = 0.5;
    float tot = 0.0;
    for (int i = 0; i < 5; i++){
        s += a * (gnoise(p) * 0.5 + 0.5);
        tot += a;
        p = p * 2.02 + vec2(37.3, 17.7);
        a *= 0.52 * fade;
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
    float tw = mod(u_time, 628.3185307);

    // phrase: slow weather bank (roll), not a kick
    p = vec2(p.x, p.y + 0.034 * (u_phrase - 0.5) * p.x);

    float exposure = 0.88 + 0.17 * u_slowEnergy
                   + 0.022 * sin(tw * 0.01 + 2.2)
                   + 0.012 * sin(tw * 0.03 + 0.6);
    float twAmp = clamp(0.28 + 0.38 * u_treble, 0.0, 0.70);

    float h = p.y - HY;
    float az = exp(-abs(p.x - MP.x) * 1.9);

    vec3 sky = mix(C_HAZE, C_SKY, smoothstep(0.0, 0.42, max(h, 0.0)));

    float dm = length(p - MP);
    float halo = min(0.0022 / (dm * dm + 0.0024), 0.70);
    float svis = smoothstep(0.015, 0.10, h) * (1.0 - 0.8 * clamp(halo * 1.6, 0.0, 1.0));
    vec3 st1 = starLayer(p * 24.0 + vec2(mod(u_time * 0.014, 256.0), 5.0),  0.10, twAmp,        tw) * 0.30;
    vec3 st2 = starLayer(p * 13.0 + vec2(mod(u_time * 0.024, 256.0), 57.0), 0.06, twAmp * 0.75, tw) * 0.45;
    sky += (st1 + st2) * svis;
    sky += mix(C_SILVER, C_WARMA, 0.20) * halo;

    // moon disc: maria (value noise) + limb; hot so bloom halos the disc
    float disc = 1.0 - smoothstep(MR - 0.0028, MR + 0.0028, dm);
    vec2 ml = (p - MP) / MR;
    float mar = vnoise(ml * 2.3 + vec2(4.7, 9.2)) * 0.65
              + vnoise(ml * 5.1 + vec2(21.3, 3.8)) * 0.35;
    float limb = 0.74 + 0.26 * (1.0 - smoothstep(0.22, 1.06, dm / MR));
    vec3 moonCol = C_MOON * (0.82 + 0.22 * (1.0 - smoothstep(0.30, 0.62, mar))) * limb;
    moonCol *= 2.05;
    sky = mix(sky, moonCol, disc);

    // cloud sea: 2.5D plane, forward flight, phrase altitude
    float m = max(-h, 0.0009);
    float camH = 0.30 + 0.09 * (u_phrase - 0.5);
    float dist = camH / (m + 0.016);
    float detf = clamp(1.15 - dist * 0.045, 0.50, 1.0);
    vec2 wuv = vec2(p.x * dist * 1.30, dist * 1.15);
    wuv.y += mod(u_time * 0.040, 256.0);
    wuv.x += 0.8 * sin(tw * 0.02 + 0.7) + 0.42 * (u_phrase - 0.5);

    float warp = gnoise(wuv * 0.32 + vec2(2.1, 8.4));
    wuv += vec2(warp, warp * 0.70) * 0.26;

    float dclRaw = fbmG5f(wuv, detf);
    vec2 mdir = vec2(-0.6, 0.8);
    float dcl2 = fbmG3(wuv + mdir * 0.55);
    float lit = clamp((dclRaw - dcl2) * 2.9, 0.0, 1.0);
    float dcl = dclRaw;

    float top = smoothstep(0.42, 0.86, dcl);
    vec3 cloud = mix(C_CSHAD, C_CMID, top);
    float silver = lit * (0.20 + 0.80 * top) * (0.45 + 0.55 * az) * (0.96 + 0.04 * u_mid);
    cloud = mix(cloud, C_SILVER, silver * 0.85);
    float sheen = silver * silver * top;
    cloud += C_MOON * sheen * 1.05;
    cloud += C_MOON * sheen * sheen * (0.28 + 0.14 * u_treble);
    cloud += C_MOON * sheen * 0.10 * u_beat;

    // faint moon glitter path on the silvered tops (photographic, not a mesh)
    float glitter = exp(-abs(p.x - MP.x) * (2.2 + 8.0 * m)) * sheen;
    cloud += C_MOON * glitter * 0.35;

    float capa = smoothstep(0.30, 0.52, dcl);
    vec3 below = mix(C_SKY * 1.6 + C_CSHAD * 0.4, cloud, capa);
    float fogK = 0.135 + 0.095 * u_slowEnergy + 0.085 * u_phrase;
    float fog = 1.0 - exp(-dist * fogK);
    below = mix(below, C_HAZE * (0.92 + 0.16 * u_slowEnergy), fog);

    float hmix = smoothstep(-0.004, 0.008, h);
    vec3 col = mix(below, sky, hmix);
    col += mix(C_SILVER, C_WARMA, 0.25) * exp(-abs(h) * 18.0) * 0.10 * az;

    // rare hero: meteor, hash(floor(t/35)), ~1.2s, hot white-blue
    float tHero = mod(u_time, 8960.0);
    float epoch = floor(tHero / 35.0);
    float age = tHero - epoch * 35.0;
    vec2 eh = hash22(vec2(epoch, 41.7));
    float mT0 = 2.4 + eh.y * 30.2;
    float mage = age - mT0;
    float mProg = clamp(mage / 1.20, 0.0, 1.0);
    float mLive = step(0.0, mage) * (1.0 - smoothstep(1.00, 1.20, mage));
    vec2 m0 = vec2(mix(-0.82, 0.84, eh.x), mix(HY + 0.10, 0.48, fract(eh.y * 3.7)));
    vec2 mDir = vec2(mix(-0.72, 0.72, fract(eh.x * 5.1)), mix(-0.42, -0.14, eh.y));
    mDir *= inversesqrt(max(dot(mDir, mDir), 1e-6));
    float mLen = 0.40 + 0.30 * eh.y;
    vec2 head = m0 + mDir * (mProg * mLen);
    vec2 tail = head - mDir * (0.11 + 0.10 * mProg);
    vec2 pa = p - tail;
    vec2 ba = head - tail;
    float th = clamp(dot(pa, ba) / max(dot(ba, ba), 1e-5), 0.0, 1.0);
    float md = length(pa - ba * th);
    float mCore = (0.00048 / (md * md + 0.00010)) * mix(0.18, 1.40, th * th);
    float mSky = smoothstep(0.010, 0.055, h) * (1.0 - disc);
    col += C_METEOR * mCore * mLive * mSky;

    // scale cue: distant aircraft, two-pixel strobe, period ~2s
    float tAc = mod(u_time, 11520.0);
    float acEpoch = floor(tAc / 90.0);
    float acAge = tAc - acEpoch * 90.0;
    vec2 acH = hash22(vec2(acEpoch, 88.2));
    float acU = acAge / 38.0;
    float acGo = step(0.32, acH.x) * step(acU, 1.0)
               * smoothstep(0.0, 0.04, acU) * (1.0 - smoothstep(0.96, 1.0, acU));
    float acx = mix(-1.12, 1.12, mix(acU, 1.0 - acU, step(0.5, acH.y)));
    vec2 acP = vec2(acx, HY + 0.011 + 0.008 * (acH.y - 0.5));
    float acd = length(p - acP);
    float acDot = 0.0000038 / (acd * acd + 0.00000085);
    float acBlink = 1.0 - smoothstep(0.0, 0.06, mod(u_time, 2.0));
    float acMask = (1.0 - disc) * smoothstep(0.0, 0.010, h);
    col += vec3(1.55, 1.38, 1.18) * acDot * acBlink * acGo * acMask * 1.65;

    col *= exposure;
    float vig = 1.0 - 0.42 * smoothstep(0.30, 1.18, length(p - vec2(-0.10, 0.05)));
    col *= vig;
    col = tonemapACES(col);
    float lum = dot(col, vec3(0.299, 0.587, 0.114));
    col = mix(vec3(lum), col, 0.80 + 0.20 * smoothstep(0.0, 0.30, lum));
    float gr = hash12(v_uv * u_resolution + vec2(mod(u_time * 61.0, 256.0), mod(u_time * 83.0, 256.0)));
    col += (gr - 0.5) * (1.6 / 255.0);

    gl_FragColor = vec4(col, 1.0);
}
