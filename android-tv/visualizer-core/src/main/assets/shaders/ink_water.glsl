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
// ink_water — Sumi Ink
// Intent: indigo-black pigment blooming into still water on warm paper —
//         granulated mid-wash, sepia bleed, pigment pooling at the edge, a
//         hair-thin residual brush mark as the scale cue. Calligraphic, slow.
//         Catalog bloom 0.22: only the wet front is allowed to go hot.
// Perf:   10 noise evals (gfbm2+gfbm2 advection, gfbm3 body, 1 lobe gnoise,
//         1 granulation vnoise, 1 paper-fiber vnoise). Stroke + drop analytic.
// Time:   unbounded. Fast phases use tw = mod(u_time, 200*PI); noise offsets
//         wrap at the mod-256 lattice. Hero drop from floor(u_time/30).
// ============================================================================

const vec3 C_PAPER = vec3(0.936, 0.918, 0.878);
const vec3 C_BLEED = vec3(0.852, 0.816, 0.748);
const vec3 C_WASH  = vec3(0.612, 0.658, 0.720);
const vec3 C_MID   = vec3(0.298, 0.356, 0.458);
const vec3 C_INK   = vec3(0.060, 0.076, 0.126);
const vec3 C_WET   = vec3(1.14, 1.06, 0.96);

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

float gfbm2(vec2 p){
    return 0.5 * gnoise(p) + 0.25 * gnoise(p * 2.0 + vec2(37.3, 17.7));
}

float gfbm3(vec2 p){
    float s = 0.0;
    float a = 0.5;
    for (int i = 0; i < 3; i++){
        s += a * gnoise(p);
        p = p * 2.0 + vec2(37.3, 17.7);
        a *= 0.5;
    }
    return s;
}

vec3 tonemapACES(vec3 x){
    return clamp((x * (2.51 * x + 0.03)) / (x * (2.43 * x + 0.59) + 0.14), 0.0, 1.0);
}

void main(){
    vec2 p = v_uv - 0.5;
    p.x *= u_resolution.x / max(u_resolution.y, 1.0);
    float tw = mod(u_time, 628.3185307);
    float px = 1.6 / max(u_resolution.y, 1.0);

    // phrase feeds pigment; slowEnergy is how far the stain travels
    float load  = 0.70 + 0.48 * u_phrase + 0.05 * u_energy
                + 0.03 * sin(tw * 0.01 + 1.1);
    float reach = 0.48 + 0.30 * u_slowEnergy + 0.03 * (u_mid - 0.5);

    // --- gradient-noise advection (fluid wash, not hashed clouds) ---
    vec2 q;
    q.x = gfbm2(p * 1.08 + vec2(mod(u_time * 0.0063, 256.0), 4.80));
    q.y = gfbm2(p * 1.08 + vec2(13.7, mod(u_time * 0.0049, 256.0) + 1.70));
    vec2 warp = q * (0.36 + 0.10 * u_bass);

    // --- standing wash, sourced from the brush; irregular stain lobes ---
    vec2 anchor = vec2(-0.205 + 0.016 * sin(tw * 0.01 + 0.4),
                        0.072 + 0.020 * sin(tw * 0.02 + 1.7));
    float lobes = gnoise(p * 1.35 + vec2(17.0, mod(u_time * 0.0027, 256.0)));
    vec2 rp = p - anchor;
    float radial = length(rp * vec2(1.0, 0.78)) + 0.11 * lobes;
    float plume = 1.0 - smoothstep(0.09, reach, radial);

    vec2 sink = vec2(mod(u_time * 0.0038, 256.0),
                     mod(u_time * 0.0054, 256.0) + 11.0);
    float body = gfbm3((p + warp) * 1.72 + sink) * 0.5 + 0.5;
    float D = plume * (0.52 + 0.82 * body) * load;

    // --- rare hero: a new drop, circular wash ~3s, dark core ---
    float hid = mod(floor(u_time / 30.0), 256.0);
    vec2 hh = hash22(vec2(hid, 27.1));
    vec2 hg = hash22(vec2(hid, 91.3));
    vec2 dropP = vec2(mix(-0.40, 0.50, hh.x), mix(-0.34, 0.36, hg.x));
    float age = mod(u_time, 30.0) - (3.0 + 20.0 * hh.y);
    float fade = smoothstep(0.0, 0.16, age) * (1.0 - smoothstep(2.55, 3.25, age));
    float expand = 1.0 - exp(-max(age, 0.0) * 1.25);
    float rad = mix(0.016, 0.150, expand);
    float dDrop = length(p - dropP);
    float dropD = fade * (1.0 - smoothstep(rad * 0.14, rad, dDrop)) * 1.08;
    D = max(D, dropD);

    // granulation in the mid wash; beat = dry specks only
    float gran = vnoise((p + warp * 0.30) * 26.0);
    float midM = smoothstep(0.16, 0.38, D) * (1.0 - smoothstep(0.62, 0.92, D));
    D *= 1.0 + (gran - 0.5) * midM * (0.20 + 0.08 * u_treble);

    // --- density → dilutions of one pigment ---
    float halo  = smoothstep(0.07, 0.30, D);
    float wash  = smoothstep(0.20, 0.52, D);
    float bodyL = smoothstep(0.40, 0.76, D);
    float core  = smoothstep(0.66, 1.06, D);
    float rim   = bodyL * (1.0 - bodyL) * 4.0;

    float fiber = vnoise(p * 88.0 + vec2(3.7, 8.1));
    vec3 col = C_PAPER * (1.0 + 0.022 * (fiber - 0.5));
    col = mix(col, C_BLEED, halo * 0.48);
    col = mix(col, C_WASH,  wash * 0.88);
    col = mix(col, C_MID,   bodyL);
    col = mix(col, C_INK * 0.72, rim * 0.38 * wash);
    col = mix(col, C_INK,   core);

    // --- scale cue: hair-thin residual calligraphy, almost still ---
    vec2 ps = p + warp * 0.028;
    vec2 a0 = vec2(-0.258, 0.258);
    vec2 b0 = vec2(-0.038, -0.228);
    vec2 ba = b0 - a0;
    float h = clamp(dot(ps - a0, ba) / dot(ba, ba), 0.0, 1.0);
    vec2 nrm = vec2(-ba.y, ba.x);
    vec2 closest = a0 + ba * h + nrm * (0.050 * sin(h * 3.14159265) / length(nrm));
    float sd = length(ps - closest);
    float halfW = mix(0.0040, 0.00105, h * h);
    halfW += 0.0026 * exp(-h * 16.0);
    halfW *= 1.0 + 0.16 * sin(h * 29.0 + 0.7);
    float along = 1.0 - smoothstep(0.92, 1.0, h);
    float feather = (1.0 - smoothstep(halfW, halfW + 0.011, sd)) * along;
    float stroke  = (1.0 - smoothstep(halfW, halfW + px, sd)) * along;
    col = mix(col, mix(C_MID, C_INK, 0.55), feather * 0.32);
    col = mix(col, C_INK, stroke);

    // wet front (standing rim + drop ring) — the only emissive; dark cores stay dark
    float washWet = rim * (1.0 - core) * 0.045;
    float dropWet = fade
                  * smoothstep(rad * 0.70, rad * 0.90, dDrop)
                  * (1.0 - smoothstep(rad * 0.90, rad * 1.14, dDrop));
    float sparkle = smoothstep(0.84, 0.98, gran) * midM * u_beat;

    col *= 1.0 - 0.030 * smoothstep(0.72, 1.28, length(p));
    col = tonemapACES(col);
    col *= 1.2441;   // Narkowicz ACES(1)^-1 — paper stays paper, not gray
    float lum = dot(col, vec3(0.299, 0.587, 0.114));
    col = mix(vec3(lum), col, 0.88 + 0.12 * smoothstep(0.0, 0.32, lum));
    col += C_WET * (washWet + dropWet * 0.42);
    col += vec3(0.82, 0.78, 0.70) * sparkle * 0.045;
    float g = hash12(v_uv * u_resolution + vec2(mod(u_time * 61.0, 256.0), mod(u_time * 83.0, 256.0)));
    col += (g - 0.5) * (1.6 / 255.0);

    gl_FragColor = vec4(col, 1.0);
}
