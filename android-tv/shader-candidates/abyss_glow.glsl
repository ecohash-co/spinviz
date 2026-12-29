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
// ABYSS GLOW
// Intent: deep-water column lit by faint god-rays from an unseen surface;
//         three jellies pulse on incommensurate breaths, plankton drifts.
// Perf:   ~8 value-noise taps/pixel; motes are single-cell hash sprites
//         with compact support (no neighbor scan); glows are pure ALU
//         1/(1+d^2) falloffs. No marching, no derivatives.
// Time:   all trig phases TAU-wrapped; drift speeds kept small so u_time
//         stays fp32-precise for many hours.
// ----------------------------------------------------------------------

const float TAU = 6.28318530718;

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

// One plankton mote per grid cell: compact support (reach <= half cell),
// so a single cell lookup is seamless — no neighbor scan needed.
float motes(vec2 q, float t, float seed) {
    vec2 id = floor(q);
    vec2 gv = fract(q) - 0.5;
    float h = hash21(id + vec2(seed, seed * 1.7));
    vec2 off = (vec2(fract(h * 53.17), fract(h * 91.31)) - 0.5) * 0.4;
    float d = length(gv - off);
    float body = 1.0 - smoothstep(0.02, 0.14, d);
    float halo = (1.0 - smoothstep(0.05, 0.30, d)) * 0.30;
    float sel = step(0.5, fract(h * 7.77));           // ~half the cells lit
    float tw = 0.30 + 0.70 * (0.5 + 0.5 * sin(mod(t * (0.11 + h * 0.21), TAU) + h * 47.0));
    return (body + halo) * sel * tw;
}

// Angular shaft field from a light just above the frame (never on-screen,
// so atan never sees the singularity).
float godRays(vec2 p, float t) {
    vec2 L = vec2(0.28, 1.10);
    vec2 d = p - L;
    float dist = length(d);
    float ang = atan(d.x, -d.y);
    float a1 = fbm3(vec2(ang * 3.2 + 0.4 * sin(mod(t * 0.019, TAU)), t * 0.011));
    float a2 = vnoise(vec2(ang * 7.5 + 9.0, t * 0.021));
    float shaft = smoothstep(0.40, 0.92, a1 * 0.78 + a2 * 0.30);
    shaft *= exp(-dist * 1.25);                       // distance falloff
    shaft *= smoothstep(-0.80, 0.40, p.y);            // dies with depth
    return shaft;
}

// Three drifting jellies: soft 1/(1+d^2) bells with brighter cores.
// Pulse periods ~14.3 s / 21.7 s / 10.6 s (incommensurate); drift periods
// are 20-30 minutes, so composition never visibly loops.
vec3 jellies(vec2 p, float t) {
    float swell = 1.0 + 0.26 * u_bass + 0.10 * u_beat;
    vec3 acc = vec3(0.0);

    vec2 c1 = vec2(-0.27, -0.04)
            + vec2(0.11 * sin(mod(t * 0.0047, TAU)),
                   0.08 * sin(mod(t * 0.0071, TAU) + 2.1));
    float pu1 = 0.70 + 0.30 * sin(mod(t * 0.44, TAU));
    vec2 r1 = p - c1;
    float q1 = dot(r1, r1);
    acc += vec3(0.14, 0.72, 0.62) * (pu1 * swell * 0.26) / (1.0 + q1 * 240.0);
    acc += vec3(0.50, 0.95, 0.86) * (pu1 * swell * 0.20) / (1.0 + q1 * 2400.0);

    vec2 c2 = vec2(0.36, -0.20)
            + vec2(0.09 * sin(mod(t * 0.0036, TAU) + 4.0),
                   0.06 * sin(mod(t * 0.0059, TAU) + 0.7));
    float pu2 = 0.70 + 0.30 * sin(mod(t * 0.29, TAU) + 2.4);
    vec2 r2 = p - c2;
    float q2 = dot(r2, r2);
    acc += vec3(0.24, 0.38, 0.80) * (pu2 * swell * 0.20) / (1.0 + q2 * 300.0);
    acc += vec3(0.55, 0.70, 0.98) * (pu2 * swell * 0.13) / (1.0 + q2 * 3000.0);

    vec2 c3 = vec2(0.12, 0.24)
            + vec2(0.07 * sin(mod(t * 0.0053, TAU) + 1.3),
                   0.05 * sin(mod(t * 0.0083, TAU) + 3.6));
    float pu3 = 0.72 + 0.28 * sin(mod(t * 0.59, TAU) + 4.9);
    vec2 r3 = p - c3;
    float q3 = dot(r3, r3);
    acc += vec3(0.66, 0.30, 0.52) * (pu3 * swell * 0.12) / (1.0 + q3 * 420.0);

    return acc;
}

void main() {
    float t = u_time;
    vec2 p = v_uv - 0.5;
    p.x *= u_resolution.x / max(u_resolution.y, 1.0);

    float breathe = 1.0 + 0.14 * u_energy;

    // Water column: near-black floor rising to a dim teal ceiling.
    vec3 col = mix(vec3(0.004, 0.009, 0.016),
                   vec3(0.016, 0.055, 0.075),
                   smoothstep(-0.62, 0.72, p.y));

    // Slow drifting murk — the water feels inhabited even when still.
    float murk = fbm3(p * 1.4 + vec2(t * 0.009, t * 0.006));
    col *= 0.78 + (0.40 + 0.06 * u_mid) * murk;

    // God-rays: bass swells them, energy breathes them.
    float shaft = godRays(p, t);
    col += vec3(0.42, 0.71, 0.66) * shaft * (0.30 + 0.14 * u_bass) * breathe;

    // Jellies (the large structures; bass + beat live here).
    col += jellies(p, t) * breathe;

    // Plankton: three parallax layers riding a slow up-and-left current.
    mat2 rot = mat2(0.86, 0.5, -0.5, 0.86);
    float trebleLift = 0.65 + 0.35 * u_treble;
    float lit = 0.70 + 0.60 * shaft;                  // motes catch the rays
    float m1 = motes(p * 5.5        + vec2(-t * 0.018, t * 0.030), t, 11.0);
    float m2 = motes(rot * p * 9.5  + vec2(-t * 0.031, t * 0.049), t, 37.0);
    float m3 = motes(rot * (rot * p) * 16.0 + vec2(-t * 0.052, t * 0.077), t, 73.0);
    col += vec3(0.45, 0.85, 0.78) * m1 * 0.30 * trebleLift * lit;
    col += vec3(0.40, 0.80, 0.80) * m2 * 0.16 * trebleLift * lit;
    col += vec3(0.35, 0.60, 0.70) * m3 * 0.09 * trebleLift;

    // Grade: reinhard, shadow desat, lifted cool floor, vignette, grain.
    col *= 1.15;
    col = col / (1.0 + col);
    float lum = dot(col, vec3(0.299, 0.587, 0.114));
    col = mix(vec3(lum), col, 0.80 + 0.20 * smoothstep(0.0, 0.35, lum));
    col += vec3(0.004, 0.008, 0.012);                 // never true black on TV

    vec2 vc = (v_uv - vec2(0.42, 0.62)) * vec2(1.20, 1.45);
    float vig = 1.0 - smoothstep(0.25, 1.30, length(vc));
    col *= 0.32 + 0.68 * vig;

    float gr = hash21(gl_FragCoord.xy + vec2(fract(t * 0.61) * 71.0,
                                             fract(t * 0.43) * 53.0));
    col += (gr - 0.5) * (1.0 / 256.0);

    gl_FragColor = vec4(max(col, vec3(0.0)), 1.0);
}
