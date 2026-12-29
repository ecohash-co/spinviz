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
// ember_sky — Cosmic & Atmosphere candidate 2/3
// Intent: the last ten minutes of a sunset held forever — a half-set sun right
//         of center, two stratus decks lit from below (gold near the sun,
//         mauve away), a twilight teal band between rose and dusk violet, and
//         a glittering reflection column on dark water. Rare slow bird specks.
// Perf:   ~12 value-noise evals (far deck 4+2 oct, near deck 3+2 oct, 1 glitter
//         eval) + 3 analytic bird glyphs. No marching, no branches.
// Time:   unbounded-u_time safe. Fast phases use tw = mod(u_time, 200*PI) with
//         frequencies that are integer multiples of 0.01 (seamless at wrap);
//         all noise drifts wrap at the mod-256 lattice period.
// ============================================================================

const vec3 C_ZENITH = vec3(0.075, 0.090, 0.170);
const vec3 C_TEALB  = vec3(0.205, 0.320, 0.360);   // twilight band (restrained complement)
const vec3 C_ROSE   = vec3(0.780, 0.350, 0.320);
const vec3 C_GOLD   = vec3(1.000, 0.580, 0.230);
const vec3 C_SUN    = vec3(1.000, 0.870, 0.620);
const vec3 C_CSHAD  = vec3(0.240, 0.175, 0.265);   // cloud shadow mauve
const vec3 C_SEA    = vec3(0.042, 0.048, 0.082);
const vec2 SUNP = vec2(0.30, -0.125);              // half-set, right of center
const float HY = -0.16;                            // horizon on the lower third

// -- mod-256-periodic hash / value noise (safe for unbounded drift) ----------
float hash12(vec2 p){
    p = mod(p, 256.0);
    vec3 p3 = fract(vec3(p.x, p.y, p.x) * 0.1031);
    p3 += dot(p3, p3.yzx + 33.33);
    return fract((p3.x + p3.y) * p3.z);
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

vec3 tonemapACES(vec3 x){
    return clamp((x * (2.51 * x + 0.03)) / (x * (2.43 * x + 0.59) + 0.14), 0.0, 1.0);
}

void main(){
    vec2 p = v_uv - 0.5;
    p.x *= u_resolution.x / u_resolution.y;
    float tw = mod(u_time, 628.3185307);   // 200*PI

    float exposure = 0.92 + 0.12 * u_energy
                   + 0.028 * sin(tw * 0.01 + 0.9)
                   + 0.016 * sin(tw * 0.03 + 3.3);

    float h = p.y - HY;                     // height above horizon
    float hh = clamp(h / 0.85, 0.0, 1.0);
    float dsun = length((p - SUNP) * vec2(1.0, 1.30));
    float sunH = exp(-abs(p.x - SUNP.x) * 1.15);   // horizontal warmth falloff

    // --- scattering gradient: gold -> rose -> teal band -> dusk violet ---
    vec3 warmH = mix(C_ROSE * 0.72, C_GOLD, sunH);
    vec3 sky = mix(warmH, C_ROSE, smoothstep(0.02, 0.30, hh));
    sky = mix(sky, C_TEALB, smoothstep(0.20, 0.55, hh));
    sky = mix(sky, C_ZENITH, smoothstep(0.42, 1.00, hh));

    // --- sun disc + clamped inverse-square glow (subtle beat bloom) ---
    float beatGlow = 1.0 + 0.07 * u_beat;
    float sun = 1.0 - smoothstep(0.043, 0.050, dsun);
    vec3 glow = C_SUN * min(0.050 / (dsun * dsun + 0.030), 1.6) * 0.55
              + C_GOLD * exp(-dsun * 2.6) * 0.38;
    sky += glow * beatGlow;
    sky += C_SUN * sun * 1.30;

    // --- two stratus decks, undersides lit from below ---
    // vertical uv rate >> horizontal near the horizon => stratus elongation,
    // relaxing to puffier forms overhead. Second sample above = cheap normal:
    // denser above means this pixel is an underside => lit warm.
    float warm = exp(-length((p - SUNP) * vec2(0.85, 1.0)) * 1.55) * (1.0 + 0.08 * u_mid);
    vec3 cShad = mix(C_CSHAD, C_CSHAD * 0.80 + C_ZENITH * 0.35, hh);
    vec3 cLitC = mix(C_ROSE * 1.05, C_GOLD * 1.25, warm);

    float hpos = max(h, 0.0);
    float cyF = 7.0 * h / (1.0 + 2.5 * hpos);
    vec2 cuvF = vec2(p.x * 1.45 + mod(u_time * 0.0058, 256.0), cyF + 3.0);
    float dF = fbm4(cuvF);
    float dFu = fbm2(cuvF + vec2(0.0, 0.34));
    float litF = clamp((dFu - dF) * 3.2, 0.0, 1.0);
    float bandF = smoothstep(0.010, 0.060, h) * (1.0 - smoothstep(0.34, 0.80, h));
    float covF = smoothstep(0.470 - 0.045 * u_bass, 0.740, dF) * bandF;
    vec3 cloudF = mix(cShad, cLitC, litF * (0.30 + 0.70 * warm));
    sky = mix(sky, cloudF, covF * 0.85);

    float cyN = 4.2 * h / (1.0 + 1.6 * hpos);
    vec2 cuvN = vec2(p.x * 2.35 + mod(u_time * 0.0165, 256.0) + 61.0, cyN + 9.0);
    float dN = fbm3(cuvN);
    float dNu = fbm2(cuvN + vec2(0.0, 0.40));
    float litN = clamp((dNu - dN) * 3.0, 0.0, 1.0);
    float bandN = smoothstep(0.005, 0.045, h) * (1.0 - smoothstep(0.22, 0.55, h));
    float covN = smoothstep(0.500 - 0.050 * u_bass, 0.780, dN) * bandN;
    vec3 cloudN = mix(cShad * 0.92, cLitC * 1.05, litN * (0.25 + 0.75 * warm));
    sky = mix(sky, cloudN, covN * 0.92);
    // treble: faint rim shimmer on near-cloud edges facing the sun
    sky += C_SUN * covN * (1.0 - covN) * litN * warm * 0.10 * u_treble;

    // --- rare slow bird silhouettes crossing the teal band ---
    float bmask = smoothstep(0.10, 0.20, h) * (1.0 - smoothstep(0.42, 0.58, h));
    for (int i = 0; i < 3; i++){
        float fi = float(i);
        float bspd = 0.0105 + fi * 0.0034;
        float bx = mod(u_time * bspd + fi * 2.61, 5.8) - 2.9;
        float by = 0.16 + fi * 0.08 + 0.030 * sin(tw * 0.05 + fi * 2.1);
        vec2 bp = p - vec2(bx, HY + by);
        float flap = sin(tw * (2.30 + fi * 0.40) + fi * 1.7);   // 2.3/2.7/3.1 = k*0.01
        float wamp = 0.16 + 0.42 * flap;
        float bs = 0.0105 - fi * 0.0015;
        float ax = abs(bp.x);
        float seg = min(ax, bs);
        float dy = bp.y - wamp * seg;
        float db = length(vec2(max(ax - bs, 0.0), dy));
        float bird = 1.0 - smoothstep(0.0009, 0.0026, db);
        sky = mix(sky, sky * 0.30, bird * 0.85 * bmask);
    }

    // --- sea: dark gradient + widening reflection column + treble glitter ---
    float depth = max(-h, 0.0);
    vec3 sea = mix(C_SEA * 2.1 + C_GOLD * 0.10 * sunH, C_SEA, smoothstep(0.0, 0.24, depth));
    float rw = 0.055 + 0.50 * depth;
    float refl = exp(-pow(abs(p.x - SUNP.x) / rw, 1.7)) * exp(-depth * 3.2);
    sea += (C_GOLD * 0.30 + C_ROSE * 0.10) * refl;
    float gl = vnoise(vec2(p.x * 150.0, depth * 110.0 + mod(u_time * 1.1, 256.0)));
    gl = pow(max(gl - 0.55, 0.0) * 2.2, 3.0);
    sea += C_SUN * gl * refl * (0.25 + 1.10 * u_treble) * beatGlow;

    // --- combine across a soft horizon + haze line ---
    float hmix = smoothstep(-0.0035, 0.0035, h);
    vec3 col = mix(sea, sky, hmix);
    col += C_GOLD * exp(-abs(h) * 26.0) * 0.14 * sunH;

    // --- grade ---
    col *= exposure;
    float vig = 1.0 - 0.40 * smoothstep(0.32, 1.20, length(p - vec2(0.12, -0.06)));
    col *= vig;
    col = tonemapACES(col);
    float lum = dot(col, vec3(0.299, 0.587, 0.114));
    col = mix(vec3(lum), col, 0.82 + 0.18 * smoothstep(0.0, 0.28, lum));
    float gr = hash12(v_uv * u_resolution + vec2(mod(u_time * 61.0, 256.0), mod(u_time * 83.0, 256.0)));
    col += (gr - 0.5) * (1.6 / 255.0);

    gl_FragColor = vec4(col, 1.0);
}
