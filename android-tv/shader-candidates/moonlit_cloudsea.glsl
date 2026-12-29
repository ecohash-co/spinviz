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
// moonlit_cloudsea — Cosmic & Atmosphere candidate 3/3
// Intent: gliding gently above a sea of cloud tops silvered by a low moon at
//         upper-left; slopes facing the moon catch a specular sheen, gaps drop
//         into blue-black, and everything dissolves into haze at the horizon
//         under a quiet field of twinkling stars.
// Perf:   ~11 value-noise evals (perspective plane 5 oct w/ distance detail
//         fade, 3-oct light sample, 1 bass-swell eval, 2 moon-maria evals) +
//         2 cell-hash star sheets. 2.5D projection, no marching, no branches.
// Time:   unbounded-u_time safe. Fast phases use tw = mod(u_time, 200*PI) with
//         frequencies that are integer multiples of 0.01; the flight drift and
//         all other noise offsets wrap at the mod-256 lattice period, so hours
//         of forward flight never degrade the hash.
// ============================================================================

const vec3 C_SKY    = vec3(0.012, 0.017, 0.040);
const vec3 C_HAZE   = vec3(0.108, 0.138, 0.205);
const vec3 C_CSHAD  = vec3(0.070, 0.090, 0.150);   // shadowed cloud
const vec3 C_CMID   = vec3(0.160, 0.195, 0.280);
const vec3 C_SILVER = vec3(0.735, 0.800, 0.905);
const vec3 C_MOON   = vec3(0.995, 0.970, 0.905);
const vec3 C_WARMA  = vec3(0.870, 0.720, 0.480);   // restrained warm accent (halo only)
const vec2 MP = vec2(-0.36, 0.30);                 // moon, upper-left third
const float HY = 0.185;                            // horizon on the upper third
const float MR = 0.046;                            // moon radius

// -- mod-256-periodic hashes / value noise (safe for unbounded drift) --------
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

// 5 octaves with a per-pixel detail fade: high octaves attenuate with distance
// so the band under the horizon doesn't shimmer/alias at 4K.
float fbm5f(vec2 p, float fade){
    float s = 0.0;
    float a = 0.5;
    float tot = 0.0;
    for (int i = 0; i < 5; i++){
        s += a * vnoise(p);
        tot += a;
        p = p * 2.0 + vec2(37.3, 17.7);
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
    float freq = 0.40 + 0.01 * floor(r1 * 160.0);   // k*0.01 => seamless at tw wrap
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

    float exposure = 0.90 + 0.13 * u_energy
                   + 0.026 * sin(tw * 0.01 + 2.2)
                   + 0.015 * sin(tw * 0.03 + 0.6);
    float twAmp = clamp(0.30 + 0.42 * u_treble, 0.0, 0.72);

    float h = p.y - HY;                        // >0 sky, <0 cloud sea
    float az = exp(-abs(p.x - MP.x) * 1.9);    // moon-azimuth column weight

    // --- sky: deep gradient, stars, moon halo ---
    vec3 sky = mix(C_HAZE, C_SKY, smoothstep(0.0, 0.42, max(h, 0.0)));

    float dm = length(p - MP);
    float halo = min(0.0018 / (dm * dm + 0.0028), 0.60) * (1.0 + 0.06 * u_beat);
    float svis = smoothstep(0.015, 0.10, h) * (1.0 - 0.8 * clamp(halo * 1.6, 0.0, 1.0));
    vec3 st1 = starLayer(p * 24.0 + vec2(mod(u_time * 0.014, 256.0), 5.0),  0.10, twAmp,        tw) * 0.30;
    vec3 st2 = starLayer(p * 13.0 + vec2(mod(u_time * 0.024, 256.0), 57.0), 0.06, twAmp * 0.75, tw) * 0.45;
    sky += (st1 + st2) * svis;
    sky += mix(C_SILVER, C_WARMA, 0.20) * halo;

    // --- moon disc: maria blotches + limb darkening ---
    float disc = 1.0 - smoothstep(MR - 0.0035, MR + 0.0035, dm);
    vec2 ml = (p - MP) / MR;
    float mar = vnoise(ml * 2.3 + vec2(4.7, 9.2)) * 0.65
              + vnoise(ml * 5.1 + vec2(21.3, 3.8)) * 0.35;
    vec3 moonCol = C_MOON * (0.84 + 0.16 * (1.0 - smoothstep(0.30, 0.62, mar)));
    moonCol *= 0.72 + 0.28 * (1.0 - smoothstep(0.25, 1.05, dm / MR));
    sky = mix(sky, moonCol, disc);

    // --- cloud sea: perspective plane, forward flight, moon-facing slopes lit ---
    float m = max(-h, 0.0009);
    float dist = 0.30 / (m + 0.016);
    float detf = clamp(1.15 - dist * 0.045, 0.55, 1.0);   // fade fine octaves far away
    vec2 wuv = vec2(p.x * dist * 1.30, dist * 1.15);
    wuv.y += mod(u_time * 0.040, 256.0);                  // gentle forward flight
    wuv.x += 0.8 * sin(tw * 0.02 + 0.7);                  // slow lateral banking, ~314s

    float large = vnoise(wuv * 0.5 + vec2(9.1, 3.7));     // the big swells, for bass
    float dclRaw = fbm5f(wuv, detf);
    vec2 mdir = vec2(-0.6, 0.8);                          // toward the moon, in-plane
    float dcl2 = fbm3(wuv + mdir * 0.55);
    float lit = clamp((dclRaw - dcl2) * 2.9, 0.0, 1.0);   // density falls toward moon => lit slope
    float dcl = dclRaw + 0.09 * u_bass * (large - 0.5) + 0.02 * u_bass;

    float top = smoothstep(0.42, 0.86, dcl);
    vec3 cloud = mix(C_CSHAD, C_CMID, top);
    float silver = lit * (0.20 + 0.80 * top) * (0.45 + 0.55 * az) * (1.0 + 0.06 * u_mid);
    cloud = mix(cloud, C_SILVER, silver * 0.85);
    float sheen = silver * silver * top;
    cloud += C_MOON * sheen * 0.40 * (1.0 + 0.05 * u_beat);
    cloud += C_MOON * sheen * sheen * 0.35 * u_treble;    // treble micro-glints on rims

    float capa = smoothstep(0.30, 0.52, dcl);
    vec3 below = mix(C_SKY * 1.6 + C_CSHAD * 0.4, cloud, capa);   // gaps drop into darkness
    float fog = 1.0 - exp(-dist * 0.16);
    below = mix(below, C_HAZE, fog);

    // --- combine over a soft horizon; moon-glow kiss on the haze line ---
    float hmix = smoothstep(-0.004, 0.008, h);
    vec3 col = mix(below, sky, hmix);
    col += mix(C_SILVER, C_WARMA, 0.25) * exp(-abs(h) * 18.0) * 0.10 * az;

    // --- grade ---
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
