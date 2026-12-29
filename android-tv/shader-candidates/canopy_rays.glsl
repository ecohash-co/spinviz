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
// CANOPY RAYS
// Intent: late-afternoon sun up-left behind a swaying canopy; two layers
//         of amber shafts fall down-right through cool green haze and
//         slow golden dust. Sway periods ~45 s and ~97 s.
// Perf:   ~11 value-noise taps/pixel (2x fbm3 beams, fbm3 canopy, 2 taps
//         detail) + 2 single-cell hash dust layers. No marching.
// Time:   all trig phases TAU-wrapped; scroll speeds small enough that
//         u_time stays fp32-precise for many hours.
// ----------------------------------------------------------------------

const float TAU = 6.28318530718;

// Palette: warm ambers over analogous mossy greens; the restrained
// complement is a cool teal that tints the deep-forest fog.
const vec3 C_SHAD     = vec3(0.043, 0.075, 0.058);  // cool green shadow
const vec3 C_MOSS     = vec3(0.114, 0.161, 0.094);  // mid moss
const vec3 C_AMBER    = vec3(0.91,  0.62,  0.30);   // late sun amber
const vec3 C_GOLDPALE = vec3(0.98,  0.87,  0.62);   // pale gold highlight
const vec3 C_CANOPY   = vec3(0.024, 0.038, 0.030);  // leaf-mass dark
const vec3 C_TEALSH   = vec3(0.055, 0.090, 0.088);  // cool depth fog accent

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

// One dust mote per grid cell, compact support — single lookup, no seams.
float motes(vec2 q, float t, float seed) {
    vec2 id = floor(q);
    vec2 gv = fract(q) - 0.5;
    float h = hash21(id + vec2(seed, seed * 1.7));
    vec2 off = (vec2(fract(h * 53.17), fract(h * 91.31)) - 0.5) * 0.4;
    float d = length(gv - off);
    float body = 1.0 - smoothstep(0.02, 0.13, d);
    float halo = (1.0 - smoothstep(0.04, 0.28, d)) * 0.25;
    float sel = step(0.5, fract(h * 7.77));
    float tw = 0.30 + 0.70 * (0.5 + 0.5 * sin(mod(t * (0.09 + h * 0.19), TAU) + h * 47.0));
    return (body + halo) * sel * tw;
}

void main() {
    float t = u_time;
    vec2 p = v_uv - 0.5;
    p.x *= u_resolution.x / max(u_resolution.y, 1.0);

    float breathe = 1.0 + 0.13 * u_energy;

    // Canopy sway: two incommensurate slow pendulums (~45 s and ~97 s).
    float swayAmp = 0.9 + 0.2 * u_tempo;
    float sway = swayAmp * (0.035 * sin(mod(t * 0.139,  TAU))
                          + 0.020 * sin(mod(t * 0.0647, TAU) + 1.9));

    // Light frame: sun up-left of frame, shafts running down-right.
    vec2 S = vec2(-0.62, 0.98);
    vec2 dir = normalize(vec2(0.47, -0.88));
    vec2 prp = vec2(-dir.y, dir.x);
    vec2 rel = p - S;
    float along  = dot(rel, dir);
    float across = dot(rel, prp) + sway;

    // Two beam layers: far/soft and near/crisp (parallax via sway gain).
    // Bass gently widens the beams by lowering the gap threshold.
    float g1 = fbm3(vec2(across * 3.4 + 2.7, t * 0.010));
    float beams1 = smoothstep(0.46 - 0.05 * u_bass, 0.88, g1);
    float g2 = fbm3(vec2(across * 7.1 + sway * 2.0 + 13.1, t * 0.016 + 5.0));
    float beams2 = smoothstep(0.55 - 0.05 * u_bass, 0.95, g2);
    beams2 *= beams2;
    float fall = exp(-max(along - 0.15, 0.0) * 1.15);
    float shafts = (beams1 * 0.60 + beams2 * 0.85) * fall;
    shafts *= 0.86 + 0.14 * vnoise(vec2(across * 11.0, t * 0.045)); // leaf flicker

    // Canopy silhouette: fringed dark mass across the top.
    float canN = fbm3(vec2(p.x * 1.7 + 31.0 + sway * 0.6, p.y * 2.2 + t * 0.004));
    float edge = 0.30 - canN * 0.42;
    float sil = smoothstep(edge - 0.05, edge + 0.16, p.y);
    shafts *= 1.0 - sil * 0.85;                    // leaves occlude the light

    // Atmosphere: mossy gradient, cooled by teal fog away from the sun,
    // warmed by amber haze along the light path.
    float hazeAmt = exp(-max(along, 0.0) * 1.05);
    vec3 col = mix(C_SHAD, C_MOSS, 0.15 + 0.70 * smoothstep(-0.55, 0.35, p.y));
    col = mix(col, C_TEALSH, 0.6 * smoothstep(0.2, 1.6, along));
    col += C_AMBER * hazeAmt * (0.26 + 0.06 * u_mid) * breathe;

    // Distant trunks: faint static verticals fading up into the haze.
    float trunkN = vnoise(vec2(p.x * 6.5 + sway * 0.4 + 51.0, 0.5));
    float trunks = smoothstep(0.62, 0.80, trunkN)
                 * (1.0 - smoothstep(-0.10, 0.35, p.y));
    col *= 1.0 - trunks * 0.30;

    // The shafts themselves, plus warm dapple pooling near the ground.
    vec3 shaftCol = mix(C_AMBER, C_GOLDPALE, 0.4);
    col += shaftCol * shafts * 0.55 * breathe;
    col += C_AMBER * shafts * (1.0 - smoothstep(-0.50, -0.26, p.y)) * 0.30;

    // Canopy mass painted over everything above its edge.
    col = mix(col, C_CANOPY * (0.7 + 0.5 * canN), sil * 0.94);

    // Focal anchor: sun glow burning through the thin spots of the canopy.
    vec2 sunP = p - vec2(-0.50, 0.40);
    float sunD2 = dot(sunP, sunP);
    float gap = 1.0 - smoothstep(0.25, 0.62, canN);
    float sunGlow = 1.0 / (1.0 + sunD2 * 16.0);
    col += C_GOLDPALE * sunGlow * (0.28 + 0.55 * gap) * breathe;
    col += C_GOLDPALE * sunGlow * u_beat * 0.06;   // faint beat shimmer

    // Dust: two parallax layers sinking slowly along the light direction,
    // visible mostly where the shafts light them; treble adds sparkle.
    mat2 rot = mat2(0.8, 0.6, -0.6, 0.8);
    float lit = 0.10 + 0.90 * clamp(shafts, 0.0, 1.0);
    float sparkle = 0.55 + 0.45 * u_treble;
    float dust1 = motes(p * 8.0  - dir * (t * 0.12) + vec2(0.0, t * 0.020), t, 19.0);
    float dust2 = motes(rot * p * 13.0 - dir * (t * 0.20) + vec2(7.0, 3.0), t, 53.0);
    col += C_GOLDPALE * dust1 * 0.30 * lit * sparkle;
    col += C_AMBER    * dust2 * 0.16 * lit * sparkle;

    // Grade: gentle filmic curve, shadow desat, shaped vignette, grain.
    vec3 x = col * 1.10;
    col = (x * (2.51 * x + 0.03)) / (x * (2.43 * x + 0.59) + 0.14);
    float lum = dot(col, vec3(0.299, 0.587, 0.114));
    col = mix(vec3(lum), col, 0.80 + 0.20 * smoothstep(0.0, 0.4, lum));

    vec2 vc = (v_uv - vec2(0.44, 0.56)) * vec2(1.30, 1.50);
    float vig = 1.0 - smoothstep(0.30, 1.28, length(vc));
    col *= 0.30 + 0.70 * vig;

    float gr = hash21(gl_FragCoord.xy + vec2(fract(t * 0.53) * 67.0,
                                             fract(t * 0.71) * 41.0));
    col += (gr - 0.5) * (1.0 / 256.0);

    gl_FragColor = vec4(clamp(col, 0.0, 1.0), 1.0);
}
