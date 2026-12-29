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
// ember_sky — Cosmic & Atmosphere candidate 2/3  (cinematic v2)
// Intent: the last ten minutes of a sunset held forever — a half-set sun right
//         of center, two stratus decks lit from below (gold near the sun,
//         mauve away), a twilight teal band between rose and dusk violet, and
//         a glittering reflection column on dark water. Rare slow bird specks.
// Audio:  u_slowEnergy = dusk exposure + deck fill. u_phrase lifts sun glow
//         and gold-vs-mauve (held last-ten-minutes). u_beat ticks water
//         glitter only. Clouds and sun never strobe.
// Hero:   ~4 s sun pillar + hotter water column every ~32 s (hashed slot).
// Perf:   14 noise evals (far: 1 warp + 4-oct gFBM + 2-oct light; near: 1 warp
//         + 3-oct gFBM + 2-oct light; 1 value-noise glitter) + 3 analytic
//         bird glyphs. 2.5D bands, no marching, no branches.
// Time:   unbounded-u_time safe. Fast phases use tw = mod(u_time, 200*PI) with
//         frequencies that are integer multiples of 0.01 (seamless at wrap);
//         noise drifts wrap at the mod-256 lattice. Hero uses floor(u_time/32).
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

// -- mod-256-periodic hashes / quintic gradient noise (unbounded drift) ------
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
    vec2 u = f * f * f * (f * (f * 6.0 - 15.0) + 10.0);
    float a = dot(hash22(i) * 2.0 - 1.0, f);
    float b = dot(hash22(i + vec2(1.0, 0.0)) * 2.0 - 1.0, f - vec2(1.0, 0.0));
    float c = dot(hash22(i + vec2(0.0, 1.0)) * 2.0 - 1.0, f - vec2(0.0, 1.0));
    float d = dot(hash22(i + vec2(1.0, 1.0)) * 2.0 - 1.0, f - vec2(1.0, 1.0));
    return mix(mix(a, b, u.x), mix(c, d, u.x), u.y);
}

// Signed FBM; high octaves carve billows. Rotate to break lattice alignment.
vec2 rotOct(vec2 p){
    return vec2(0.80 * p.x - 0.60 * p.y, 0.60 * p.x + 0.80 * p.y) * 2.02
         + vec2(17.7, 37.3);
}

float gfbm2(vec2 p){
    float s = 0.5 * gnoise(p);
    p = rotOct(p);
    s += 0.25 * gnoise(p);
    return s * (1.0 / 0.75);
}

float gfbm3(vec2 p){
    float s = 0.0;
    float a = 0.5;
    float tot = 0.0;
    for (int i = 0; i < 3; i++){
        s += a * gnoise(p);
        tot += a;
        p = rotOct(p);
        a *= 0.5;
    }
    return s / tot;
}

float gfbm4(vec2 p){
    float s = 0.0;
    float a = 0.5;
    float tot = 0.0;
    for (int i = 0; i < 4; i++){
        s += a * gnoise(p);
        tot += a;
        p = rotOct(p);
        a *= 0.52;
    }
    return s / tot;
}

// Value noise — glitter / grain micro only.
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

vec3 tonemapACES(vec3 x){
    return clamp((x * (2.51 * x + 0.03)) / (x * (2.43 * x + 0.59) + 0.14), 0.0, 1.0);
}

void main(){
    vec2 p = v_uv - 0.5;
    p.x *= u_resolution.x / u_resolution.y;
    float tw = mod(u_time, 628.3185307);   // 200*PI
    float phrase = clamp(u_phrase, 0.0, 1.0);
    float dusk = clamp(u_slowEnergy, 0.0, 1.0);

    // phrase=0 still a full sunset (mauve end); missing uniforms stay at 0
    float goldW = 0.42 + 0.50 * phrase;
    float glowK = 0.80 + 0.42 * phrase;
    float exposure = 0.92 + 0.16 * dusk
                   + 0.024 * sin(tw * 0.01 + 0.9)
                   + 0.014 * sin(tw * 0.03 + 3.3);

    float h = p.y - HY;                     // height above horizon
    float hh = clamp(h / 0.85, 0.0, 1.0);
    float yStr = 1.32 - 0.20 * phrase;      // phrase unsquashes / lifts the glow
    float dsun = length((p - SUNP) * vec2(1.0, yStr));
    float sunH = exp(-abs(p.x - SUNP.x) * 1.15);

    // --- rare hero: sun pillar + hotter glitter column, ~4 s / 32 s ----------
    float heroSlot = floor(u_time * (1.0 / 32.0));
    float heroSeed = hash12(vec2(heroSlot, 23.7));
    float heroT = mod(u_time, 32.0);
    float heroEnv = smoothstep(13.8, 15.0, heroT) * (1.0 - smoothstep(17.6, 18.8, heroT));
    float hero = heroEnv * step(0.30, heroSeed) * (0.75 + 0.25 * fract(heroSeed * 9.1));

    // --- scattering gradient: gold -> rose -> teal band -> dusk violet ------
    vec3 warmH = mix(C_ROSE * 0.72, mix(C_ROSE, C_GOLD, goldW), sunH);
    vec3 sky = mix(warmH, C_ROSE, smoothstep(0.02, 0.30, hh));
    sky = mix(sky, C_TEALB, smoothstep(0.20, 0.55, hh));
    sky = mix(sky, C_ZENITH, smoothstep(0.42, 1.00, hh));

    // --- sun disc + inverse-square glow (hot for bloom; no beat) ------------
    float sun = 1.0 - smoothstep(0.040, 0.051, dsun);
    vec3 glow = C_SUN * min(0.058 / (dsun * dsun + 0.026), 1.85) * (0.62 * glowK)
              + C_GOLD * exp(-dsun * 2.35) * (0.44 * glowK);
    sky += glow;
    sky += C_SUN * sun * (1.65 + 0.45 * phrase);

    // --- two stratus decks, undersides lit from below -----------------------
    // vertical uv rate >> horizontal near the horizon => stratus elongation,
    // relaxing overhead. 1-eval x-warp + rotated gFBM = organic billows.
    // Second sample above = cheap normal: denser above => underside, lit warm.
    float warm = exp(-length((p - SUNP) * vec2(0.85, 1.0)) * 1.55) * (0.92 + 0.10 * dusk);
    vec3 cShad = mix(C_CSHAD, mix(C_CSHAD * 0.82 + C_ZENITH * 0.28,
                                  C_CSHAD * 0.88 + C_ROSE * 0.14, 1.0 - phrase), hh);
    vec3 cLitC = mix(C_ROSE * 1.12, C_GOLD * 1.52, goldW * warm);

    float hpos = max(h, 0.0);
    float cyF = 7.0 * h / (1.0 + 2.5 * hpos);
    vec2 cuvF = vec2(p.x * 1.45 + mod(u_time * 0.0058, 256.0), cyF + 3.0);
    float wF = gnoise(cuvF * 0.62 + vec2(11.0, 2.0));
    cuvF += vec2(0.40, 0.12) * wF;
    float dF = gfbm4(cuvF);
    float dFu = gfbm2(cuvF + vec2(0.0, 0.36));
    float litF = clamp((dFu - dF) * 3.2, 0.0, 1.0);
    float densF = dF * 0.5 + 0.5;
    float bandF = smoothstep(0.010, 0.060, h) * (1.0 - smoothstep(0.34, 0.80, h));
    float covF = smoothstep(0.430 - 0.050 * dusk, 0.705, densF) * bandF;
    vec3 cloudF = mix(cShad, cLitC, litF * (0.28 + 0.72 * warm));
    cloudF += C_GOLD * litF * warm * (0.16 + 0.14 * phrase);
    sky = mix(sky, cloudF, covF * 0.85);

    float cyN = 4.2 * h / (1.0 + 1.6 * hpos);
    vec2 cuvN = vec2(p.x * 2.35 + mod(u_time * 0.0165, 256.0) + 61.0, cyN + 9.0);
    float wN = gnoise(cuvN * 0.55 + vec2(19.0, 7.0));
    cuvN += vec2(0.36, 0.11) * wN;
    float dN = gfbm3(cuvN);
    float dNu = gfbm2(cuvN + vec2(0.0, 0.40));
    float litN = clamp((dNu - dN) * 3.0, 0.0, 1.0);
    float densN = dN * 0.5 + 0.5;
    float bandN = smoothstep(0.005, 0.045, h) * (1.0 - smoothstep(0.22, 0.55, h));
    float covN = smoothstep(0.455 - 0.048 * dusk, 0.740, densN) * bandN;
    vec3 cloudN = mix(cShad * 0.92, cLitC * 1.08, litN * (0.24 + 0.76 * warm));
    cloudN += C_SUN * litN * warm * (0.20 + 0.16 * phrase);
    sky = mix(sky, cloudN, covN * 0.92);

    // --- sun pillar (analytic; bloom food; not a strobe) --------------------
    float dxs = p.x - SUNP.x;
    float fan = 0.026 + 0.10 * max(p.y - SUNP.y, 0.0);
    float pillar = exp(-dxs * dxs / (fan * fan));
    float pillarH = exp(-max(p.y - SUNP.y, 0.0) * (2.40 - 0.70 * phrase))
                  * smoothstep(SUNP.y - 0.018, SUNP.y + 0.012, p.y);
    float pillarAmt = pillar * pillarH * hero * (1.0 - 0.40 * covN);
    sky += mix(C_GOLD, C_SUN, 0.55) * pillarAmt * 1.15;
    sky += C_SUN * pillarAmt * 0.55;

    // --- rare slow bird silhouettes crossing the teal band ------------------
    float bmask = smoothstep(0.10, 0.20, h) * (1.0 - smoothstep(0.42, 0.58, h));
    for (int i = 0; i < 3; i++){
        float fi = float(i);
        float bspd = 0.0105 + fi * 0.0034;
        float bx = mod(u_time * bspd + fi * 2.61, 5.8) - 2.9;
        float by = 0.16 + fi * 0.08 + 0.030 * sin(tw * 0.05 + fi * 2.1);
        vec2 bp = p - vec2(bx, HY + by);
        float flap = sin(tw * (2.30 + fi * 0.40) + fi * 1.7);   // 2.3/2.7/3.1 = k*0.01
        float wamp = 0.18 + 0.48 * flap;
        float bs = 0.0128 - fi * 0.0018;
        float ax = abs(bp.x);
        float seg = min(ax, bs);
        float dy = bp.y - wamp * seg;
        float db = length(vec2(max(ax - bs, 0.0), dy));
        float wing = 1.0 - smoothstep(0.00105, 0.00335, db);
        float body = 1.0 - smoothstep(0.00115, 0.00285, length(bp * vec2(1.15, 1.0)));
        float bird = max(wing, body);
        sky = mix(sky, vec3(0.038, 0.030, 0.046), bird * bmask);
    }

    // --- sea: dark gradient + widening reflection column + beat glitter -----
    float depth = max(-h, 0.0);
    vec3 sea = mix(C_SEA * 2.1 + C_GOLD * 0.10 * sunH, C_SEA, smoothstep(0.0, 0.24, depth));
    float rw = 0.050 + 0.52 * depth;
    float refl = exp(-pow(abs(p.x - SUNP.x) / rw, 1.7)) * exp(-depth * 3.2);
    sea += (C_GOLD * (0.26 + 0.12 * phrase) + C_ROSE * (0.14 - 0.06 * phrase)) * refl;
    sea += mix(C_GOLD, C_SUN, 0.60) * refl * hero * 0.90;
    float coreW = exp(-pow(abs(p.x - SUNP.x) / (0.018 + 0.20 * depth), 2.0));
    sea += C_SUN * coreW * exp(-depth * 2.4) * hero * 0.70;
    float gl = vnoise(vec2(p.x * 150.0, depth * 110.0 + mod(u_time * 1.1, 256.0)));
    gl = pow(max(gl - 0.52, 0.0) * 2.15, 3.2);
    sea += C_SUN * gl * refl * (0.22 + 0.95 * u_treble) * (1.0 + 1.65 * u_beat)
         * (1.0 + 2.20 * hero);

    // --- combine across a soft horizon + haze line --------------------------
    float hmix = smoothstep(-0.0035, 0.0035, h);
    vec3 col = mix(sea, sky, hmix);
    col += C_GOLD * exp(-abs(h) * 26.0) * 0.14 * sunH * (0.90 + 0.18 * phrase);

    // --- grade --------------------------------------------------------------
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
