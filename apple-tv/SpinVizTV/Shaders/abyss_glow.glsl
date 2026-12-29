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

// ----------------------------------------------------------------------
// ABYSS GLOW
// Intent: deep-water column; god-rays from an unseen surface; three jellies
//         on incommensurate breaths; plankton as cell-hash sprites.
// Scale:  jelly bells occlude shafts — bodies in the beam, not overlays.
// Hero:   one jelly, hot bell rim, ~2 s, period 36 s (floor(t/36) hash).
// Perf:   8 gnoise + one 16-step cheap density loop (hash+ALU, no gnoise
//         in-loop). Shafts/jellies are 1/(1+d^2) ALU. No derivatives.
// Time:   trig TAU-wrapped; noise drift wraps at hash lattice 256.
// ----------------------------------------------------------------------

const float TAU = 6.28318530718;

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

// lacunarity 2 so the 256-period lattice survives octaves
float fbm2(vec2 p){
    float s = 0.5 * gnoise(p);
    p = p * 2.0 + vec2(37.3, 17.7);
    s += 0.25 * gnoise(p);
    return s;
}

// One plankton mote per cell: compact support (reach <= half cell), so a
// single lookup is seamless — no neighbor scan.
float motes(vec2 q, float t, float seed, float gate){
    vec2 id = floor(q);
    vec2 gv = fract(q) - 0.5;
    float h = hash12(id + vec2(seed, seed * 1.7));
    vec2 off = (vec2(fract(h * 53.17), fract(h * 91.31)) - 0.5) * 0.4;
    float d = length(gv - off);
    float body = 1.0 - smoothstep(0.02, 0.14, d);
    float halo = (1.0 - smoothstep(0.05, 0.30, d)) * 0.30;
    float sel = step(gate, fract(h * 7.77));
    float tw = 0.30 + 0.70 * (0.5 + 0.5 * sin(mod(t * (0.11 + h * 0.21), TAU) + h * 47.0));
    return (body + halo) * sel * tw;
}

// Light sits above the frame so atan never sees the singularity.
// Filaments: 2-octave gnoise + 1 fine; falloff is ALU 1/(1+d^2).
float godRays(vec2 p, vec2 L, float t){
    vec2 d = p - L;
    float dist = length(d);
    float ang = atan(d.x, -d.y);
    float t1 = mod(t * 0.011, 256.0);
    float t2 = mod(t * 0.021, 256.0);
    float a1 = gnoise(vec2(ang * 3.4 + 0.35 * sin(mod(t * 0.019, TAU)), t1));
    float a2 = gnoise(vec2(ang * 6.8 + 17.0, t1 * 1.4 + 9.0));
    float a3 = gnoise(vec2(ang * 12.0 + 9.0, t2));
    float n = 0.5 + 0.5 * (a1 * 0.52 + a2 * 0.30 + a3 * 0.18);
    float shaft = smoothstep(0.40, 0.86, n);
    shaft *= shaft;
    shaft *= 1.0 / (1.0 + dist * dist * 1.15);
    shaft *= smoothstep(-0.82, 0.45, p.y);
    return shaft;
}

// rgb = ALU glow, a = body occupancy used to darken shafts
vec4 jelly(vec2 p, vec2 c, vec3 tint, vec3 core, float pulse, float flare, float kBody, float kCore){
    vec2 r = (p - c) * vec2(1.05, 1.38);
    float q = dot(r, r);
    float body = 1.0 / (1.0 + q * kBody);
    float cg = 1.0 / (1.0 + q * kCore);
    float occ = smoothstep(0.10, 0.40, body);
    float rad = sqrt(q + 1.0e-7);
    float e = (rad - 0.080) * 24.0;
    float rim = exp(-e * e);
    vec2 tr = (p - (c + vec2(0.0, -0.062))) * vec2(2.15, 0.80);
    float trail = 1.0 / (1.0 + dot(tr, tr) * 170.0);
    vec3 acc = tint * (body * 0.32 + trail * 0.10) * pulse
             + core * cg * 0.24 * pulse
             + mix(tint, vec3(0.90, 0.98, 0.95), 0.55) * rim * (0.06 * pulse + 2.35 * flare);
    return vec4(acc, occ);
}

// 16-step density toward the unseen surface light. Murk is hash+sin+exp;
// jelly 1/(1+d^2) adds extinction so bells cast a shadow along the beam.
vec2 marchMurk(vec2 p, vec2 L, vec2 c1, vec2 c2, vec2 c3, float murk, float caust, float t){
    vec2 dir = L - p;
    float span = length(dir);
    dir *= 1.0 / max(span, 0.001);
    float dt = min(span, 1.20) * 0.0625;
    float tau = 0.0;
    float insc = 0.0;
    float mk = clamp(0.55 + murk, 0.05, 1.20);
    float ph = mod(t * 0.07, TAU);
    vec2 q = p + dir * (dt * 0.4);
    for (int i = 0; i < 16; i++){
        float depth = max(1.12 - q.y, 0.0);
        float h = hash12(floor(q * 6.0));
        float layer = 0.5 + 0.5 * sin(q.x * 2.6 + q.y * 3.3 + murk * 3.5 + ph);
        float dens = (0.15 + 0.18 * mk)
                   * (0.72 + 0.28 * layer)
                   * (0.80 + 0.20 * h)
                   * exp(-depth * 0.78)
                   * (0.62 + 0.38 * caust);
        vec2 e1 = (q - c1) * vec2(1.05, 1.38);
        vec2 e2 = (q - c2) * vec2(1.06, 1.40);
        vec2 e3 = (q - c3) * vec2(1.10, 1.48);
        float jd = 1.0 / (1.0 + dot(e1, e1) * 240.0)
                 + 1.0 / (1.0 + dot(e2, e2) * 300.0)
                 + 1.0 / (1.0 + dot(e3, e3) * 420.0);
        dens += jd * jd * 1.65;
        float od = dens * dt * 2.15;
        insc += exp(-tau) * od;
        tau += od;
        q += dir * dt;
    }
    return vec2(insc, tau);
}

vec3 tonemapACES(vec3 x){
    return clamp((x * (2.51 * x + 0.03)) / (x * (2.43 * x + 0.59) + 0.14), 0.0, 1.0);
}

void main(){
    float t = u_time;
    vec2 p = v_uv - 0.5;
    p.x *= u_resolution.x / max(u_resolution.y, 1.0);

    float phrase = clamp(u_phrase, 0.0, 1.0);
    float bio = 0.70 + 0.48 * clamp(u_slowEnergy, 0.0, 1.0);

    // phrase weathers the beam: light walks the upper third, never on-screen
    vec2 L = vec2(0.20 + 0.26 * phrase, 1.12);

    float slot = mod(floor(t / 36.0), 256.0);
    float hh = hash12(vec2(slot, 19.7));
    float which = floor(hh * 2.999);
    float local = mod(t, 36.0);
    float t0 = 4.0 + fract(hh * 31.1) * 28.0;
    float flare = smoothstep(t0, t0 + 0.35, local)
                * (1.0 - smoothstep(t0 + 1.65, t0 + 2.00, local));
    float fl1 = flare * (1.0 - step(0.5, which));
    float fl2 = flare * step(0.5, which) * (1.0 - step(1.5, which));
    float fl3 = flare * step(1.5, which);

    vec2 c1 = vec2(-0.27, -0.04)
            + vec2(0.11 * sin(mod(t * 0.0047, TAU)),
                   0.08 * sin(mod(t * 0.0071, TAU) + 2.1));
    vec2 c2 = vec2(0.36, -0.20)
            + vec2(0.09 * sin(mod(t * 0.0036, TAU) + 4.0),
                   0.06 * sin(mod(t * 0.0059, TAU) + 0.7));
    vec2 c3 = vec2(0.12, 0.24)
            + vec2(0.07 * sin(mod(t * 0.0053, TAU) + 1.3),
                   0.05 * sin(mod(t * 0.0083, TAU) + 3.6));

    // breaths ~14.3 / 21.7 / 10.6 s; u_beat accents bell intensity only
    float pu1 = 0.70 + 0.30 * sin(mod(t * 0.44, TAU));
    float pu2 = 0.70 + 0.30 * sin(mod(t * 0.29, TAU) + 2.4);
    float pu3 = 0.72 + 0.28 * sin(mod(t * 0.59, TAU) + 4.9);
    float b1 = pu1 * (1.0 + 0.20 * u_beat);
    float b2 = pu2 * (1.0 + 0.20 * u_beat);
    float b3 = pu3 * (1.0 + 0.20 * u_beat);

    vec4 j1 = jelly(p, c1, vec3(0.14, 0.72, 0.62), vec3(0.50, 0.95, 0.86),
                    b1, fl1, 240.0 * (1.10 - 0.10 * pu1), 2400.0);
    vec4 j2 = jelly(p, c2, vec3(0.24, 0.38, 0.80), vec3(0.55, 0.70, 0.98),
                    b2, fl2, 300.0 * (1.10 - 0.10 * pu2), 3000.0);
    vec4 j3 = jelly(p, c3, vec3(0.66, 0.30, 0.52), vec3(0.90, 0.55, 0.72),
                    b3, fl3, 420.0 * (1.10 - 0.10 * pu3), 4200.0);
    float occ = clamp(j1.a + j2.a + j3.a, 0.0, 1.0);

    vec2 mu = p * 1.32 + vec2(mod(t * 0.009, 256.0), mod(t * 0.006, 256.0));
    float warp = gnoise(mu * 0.80 + vec2(13.7, 4.1));
    float murk = fbm2(mu + vec2(warp, -warp) * 0.40);

    float cn1 = gnoise(p * 3.2 + vec2(mod(t * 0.037, 256.0), mod(t * 0.019, 256.0)));
    float cn2 = gnoise(p * 5.6 + vec2(mod(t * -0.028, 256.0), 43.0));
    float caust = clamp(0.55 + 0.70 * cn1 * cn2, 0.0, 1.0);
    caust = caust * caust * (0.85 + 0.15 * u_mid);

    float shaft = godRays(p, L, t);
    shaft *= 0.80 + 0.32 * caust;

    vec2 vol = marchMurk(p, L, c1, c2, c3, murk, caust, t);
    float shaftVis = shaft * exp(-vol.y * 0.90) * (1.0 - 0.88 * occ);

    vec3 col = mix(vec3(0.004, 0.009, 0.016),
                   vec3(0.018, 0.060, 0.084),
                   smoothstep(-0.62, 0.70 + 0.10 * phrase, p.y));
    col *= 0.80 + 0.34 * (0.50 + murk);

    col += vec3(0.10, 0.26, 0.24) * vol.x * (0.55 + 0.75 * shaftVis) * (0.85 + 0.25 * bio);

    float distL = length(p - L);
    float wash = (1.0 / (1.0 + distL * distL * 1.70)) * smoothstep(-0.55, 0.62, p.y);
    col += vec3(0.12, 0.24, 0.23) * wash * 0.22;
    col += vec3(0.42, 0.78, 0.72) * shaftVis * 1.55;
    col += vec3(0.92, 1.00, 0.96) * (shaftVis * shaftVis) * 1.45;

    col += (j1.rgb + j2.rgb + j3.rgb) * bio;

    mat2 rot = mat2(0.86, 0.50, -0.50, 0.86);
    float gate = 0.56 - 0.28 * phrase;
    float trebleLift = 0.65 + 0.35 * u_treble;
    float lit = (0.55 + 0.95 * shaftVis) * (1.0 - 0.70 * occ);
    float m1 = motes(p * 5.5       + vec2(-mod(t * 0.018, 256.0), mod(t * 0.030, 256.0)), t, 11.0, gate);
    float m2 = motes(rot * p * 9.5 + vec2(-mod(t * 0.031, 256.0), mod(t * 0.049, 256.0)), t, 37.0, gate);
    float m3 = motes(rot * (rot * p) * 16.0 + vec2(-mod(t * 0.052, 256.0), mod(t * 0.077, 256.0)), t, 73.0, gate);
    col += vec3(0.45, 0.85, 0.78) * m1 * 0.32 * trebleLift * lit * bio;
    col += vec3(0.40, 0.80, 0.80) * m2 * 0.17 * trebleLift * lit * bio;
    col += vec3(0.35, 0.60, 0.70) * m3 * 0.09 * trebleLift * bio;

    col *= 1.04 + 0.05 * u_energy;
    vec2 vc = (v_uv - vec2(0.44, 0.60)) * vec2(1.18, 1.42);
    float vig = 1.0 - 0.36 * smoothstep(0.28, 1.28, length(vc));
    col *= vig;
    col = tonemapACES(max(col, vec3(0.0)));
    float lum = dot(col, vec3(0.299, 0.587, 0.114));
    col = mix(vec3(lum), col, 0.80 + 0.20 * smoothstep(0.0, 0.30, lum));
    col += vec3(0.003, 0.007, 0.011);
    float gr = hash12(v_uv * u_resolution + vec2(mod(t * 61.0, 256.0), mod(t * 83.0, 256.0)));
    col += (gr - 0.5) * (1.6 / 255.0);

    gl_FragColor = vec4(max(col, vec3(0.0)), 1.0);
}
