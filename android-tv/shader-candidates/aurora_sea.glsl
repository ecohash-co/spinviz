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

// ----------------------------------------------------------------------
// AURORA SEA
// Intent: slow green-teal curtains crowned in violet/rose over a low
//         horizon, mirrored in a ripple-warped black sea; audio breathes.
// Perf:   ONE scene evaluation shared by sky and reflection via a y-fold
//         (~10 value-noise taps/pixel, no marching, no derivatives).
// Time:   all trig phases TAU-wrapped; noise scroll speeds kept small so
//         u_time stays fp32-precise for many hours.
// ----------------------------------------------------------------------

const float TAU = 6.28318530718;

// Palette: analogous night blues + aurora green/teal/violet, rose accent.
const vec3 C_NIGHT  = vec3(0.016, 0.031, 0.059);  // deep indigo sky
const vec3 C_GREEN  = vec3(0.10,  0.85,  0.42);   // aurora core
const vec3 C_TEAL   = vec3(0.12,  0.62,  0.58);   // mid curtain
const vec3 C_VIOLET = vec3(0.38,  0.22,  0.62);   // upper crown
const vec3 C_ROSE   = vec3(0.71,  0.30,  0.47);   // restrained fringe accent
const vec3 C_HAZE   = vec3(0.13,  0.22,  0.27);   // horizon airglow

float hash21(vec2 p) {
    vec3 q = fract(vec3(p.xyx) * 0.1031);
    q += dot(q, q.yzx + 33.33);
    return fract((q.x + q.y) * q.z);
}

float vnoise(vec2 p) {
    vec2 i = floor(p);
    vec2 f = fract(p);
    vec2 u = f * f * (3.0 - 2.0 * f);
    float a = hash21(i);
    float b = hash21(i + vec2(1.0, 0.0));
    float c = hash21(i + vec2(0.0, 1.0));
    float d = hash21(i + vec2(1.0, 1.0));
    return mix(mix(a, b, u.x), mix(c, d, u.x), u.y);
}

float fbm3(vec2 p) {
    float v = 0.0;
    float a = 0.5;
    mat2 r = mat2(0.8, 0.6, -0.6, 0.8);
    for (int i = 0; i < 3; i++) {
        v += a * vnoise(p);
        p = r * (p * 2.07);
        a *= 0.53;
    }
    return v;
}

// Curtain field. sp.x = horizontal, sp.y = height above horizon (>= 0).
vec3 aurora(vec2 sp, float t) {
    float bassTall = 2.35 - 0.55 * u_bass;      // bass lets curtains climb
    float warp = fbm3(vec2(sp.x * 0.85 + t * 0.011, t * 0.017)) - 0.5;

    vec3 acc = vec3(0.0);

    // Curtain A: far, broad, slow eastward drift.
    float shearA = (0.9 + 0.2 * u_tempo) * (0.55 + 0.25 * sin(mod(t * 0.023, TAU)));
    float rcA = sp.x * 1.9 + warp * 1.4 + sp.y * shearA + t * 0.013;
    float rayA = fbm3(vec2(rcA, t * 0.021 + 4.7));
    rayA = smoothstep(0.32, 0.86, rayA);
    float baseA = 0.030 + 0.045 * sin(sp.x * 1.3 + mod(t * 0.019,  TAU))
                        + 0.028 * sin(sp.x * 2.9 + mod(t * 0.0083, TAU) + 2.1);
    float hA = sp.y - baseA;
    float envA = smoothstep(-0.02, 0.05, hA) * exp(-max(hA, 0.0) * bassTall);
    vec3 gradA = mix(C_GREEN, C_TEAL, clamp(hA * 2.6, 0.0, 1.0));
    gradA = mix(gradA, C_VIOLET, smoothstep(0.22, 0.55, hA));
    gradA += C_ROSE * smoothstep(0.40, 0.78, hA) * 0.55;
    acc += gradA * rayA * envA * 0.9;

    // Curtain B: nearer, finer filaments, opposite drift (incommensurate).
    float shearB = -0.4 + 0.3 * sin(mod(t * 0.0117, TAU) + 1.3);
    float rcB = sp.x * 3.1 + warp * 2.2 + sp.y * shearB - t * 0.0187;
    float rayB = vnoise(vec2(rcB,        t * 0.026 + 9.2)) * 0.65
               + vnoise(vec2(rcB * 2.13, t * 0.031 + 3.4)) * 0.35;
    rayB = smoothstep(0.45, 0.90, rayB);
    float baseB = 0.05 + 0.04 * sin(sp.x * 1.9 - mod(t * 0.0127, TAU) + 4.0);
    float hB = sp.y - baseB;
    float envB = smoothstep(-0.015, 0.04, hB) * exp(-max(hB, 0.0) * (bassTall + 1.1));
    vec3 gradB = mix(C_GREEN * 1.15, C_TEAL, clamp(hB * 3.2, 0.0, 1.0));
    gradB = mix(gradB, C_VIOLET, smoothstep(0.16, 0.42, hB));
    acc += gradB * rayB * envB * 0.55 * (0.9 + 0.2 * u_mid);

    // Compositional anchor: brightest activity sits right of center.
    float fx = sp.x - 0.33;
    float focus = 0.55 + 0.45 * exp(-fx * fx * 1.1);
    return acc * focus;
}

float stars(vec2 sp, float t) {
    vec2 sc = sp * 34.0;
    vec2 id = floor(sc);
    vec2 gv = fract(sc) - 0.5;
    float h = hash21(id);
    float sel = step(0.93, h);                                  // sparse field
    vec2 off = (vec2(fract(h * 37.0), fract(h * 91.0)) - 0.5) * 0.7;
    float d = length(gv - off);
    float pt = 1.0 - smoothstep(0.0, 0.10, d);
    float tw = 0.55 + 0.45 * sin(mod(t * (0.31 + h * 0.9), TAU) + h * 41.0);
    return sel * pt * tw;
}

void main() {
    float t = u_time;
    vec2 p = v_uv - 0.5;
    p.x *= u_resolution.x / max(u_resolution.y, 1.0);

    float breathe = 1.0 + 0.13 * u_energy;

    float hor = -0.16;                       // horizon low in frame
    float hy = p.y - hor;                    // + above waterline, - below
    float inWater = step(hy, 0.0);
    float depth = max(-hy, 0.0);

    // Water surface detail (cheap, reused for warp and glints).
    float rip   = vnoise(vec2(p.x * 7.0,            depth * 26.0 - t * 0.40)) - 0.5;
    float swell = vnoise(vec2(p.x * 1.7 + t * 0.03, depth * 3.0  - t * 0.07)) - 0.5;

    // Fold: water pixels sample the sky mirrored, stretched, ripple-warped.
    vec2 sp;
    sp.x = p.x + inWater * (rip * 0.045 + swell * 0.10) * (1.0 + depth * 1.5);
    sp.y = mix(hy, depth * 1.35 + rip * 0.02, inWater);

    vec3 aur = aurora(sp, t) * breathe;
    float aurLum = dot(aur, vec3(0.299, 0.587, 0.114));

    // Sky: indigo gradient + airglow band hugging the horizon.
    vec3 skyCol = C_NIGHT * (0.75 + 0.5 * exp(-max(hy, 0.0) * 2.0));
    skyCol += C_HAZE * exp(-abs(hy) * 9.0) * 0.5;

    float st = stars(vec2(sp.x, max(sp.y, 0.0)), t);
    skyCol += vec3(0.75, 0.82, 0.95) * st * (0.5 + 0.5 * u_treble)
            * (1.0 - clamp(aurLum * 2.0, 0.0, 0.8));

    skyCol += aur;
    skyCol += aur * u_beat * 0.10;           // gentle beat bloom

    // Sea: dark gradient + decaying mirror + treble glints on ripple crests.
    float reflAmt = 0.42 * exp(-depth * 2.6) + 0.10;
    vec3 waterBase = mix(vec3(0.010, 0.022, 0.034),
                         vec3(0.004, 0.009, 0.015),
                         clamp(depth * 2.2, 0.0, 1.0));
    float glint = max(rip, 0.0) * max(rip, 0.0) * 4.0 * exp(-depth * 3.0);
    vec3 waterCol = waterBase + skyCol * reflAmt * vec3(0.75, 0.92, 1.0);
    waterCol += aur * glint * (0.25 + 0.35 * u_treble);

    vec3 col = mix(skyCol, waterCol, inWater);

    // Grade: soft tonemap, shadow desaturation, shaped vignette, grain.
    col = col * 1.25;
    col = col / (1.0 + col);
    col = pow(max(col, vec3(0.0001)), vec3(0.92));
    float lum = dot(col, vec3(0.299, 0.587, 0.114));
    col = mix(vec3(lum), col, 0.82 + 0.18 * smoothstep(0.0, 0.4, lum));

    vec2 vc = (v_uv - vec2(0.58, 0.55)) * vec2(1.25, 1.50);
    float vig = 1.0 - smoothstep(0.30, 1.25, length(vc));
    col *= 0.30 + 0.70 * vig;

    float gr = hash21(gl_FragCoord.xy + vec2(fract(t * 0.71) * 61.0,
                                             fract(t * 0.37) * 83.0));
    col += (gr - 0.5) * (1.0 / 256.0);

    gl_FragColor = vec4(max(col, vec3(0.0)), 1.0);
}
