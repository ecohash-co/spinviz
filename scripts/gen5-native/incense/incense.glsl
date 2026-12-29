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
uniform float u_slowEnergy;
uniform float u_phrase;

// ----------------------------------------------------------------------
// INCENSE (gen-5 dossier #8)
// Intent: one glowing ember releases a single glassy laminar smoke thread
//         that shatters into curling turbulence at a height that rides
//         loudness — Reynolds number = the mix. Quiet music lets the
//         thread rise almost untouched; a drop boils it apart at the base.
// Perf:   pure 2.5D, NO march. 8 flow-noise taps + 3 value-noise taps
//         (~11 tap-equivalents) + ALU spirals; cheaper than aurora_sea.
//         Runs full-fat on Mali-G52/720p — LOW showpiece, no degrade.
// Time:   all trig phases TAU-wrapped, all noise scrolls mod-256 against
//         a mod-256 lattice so u_time stays fp32-safe for days.
// Audio:  u_energy -> transition height yT + turbulence amplitude (core
//         mapping); u_treble -> fine flutter; u_mid -> flow-noise gradient
//         rotation offset (melody stirs the swirl, stateless);
//         u_beat -> ember flare over bloom threshold + climbing puff
//         (stateless expanding-pulse: y = maxY*(1-u_beat)); u_bass ->
//         source width/brightness; u_phrase -> accumulated haze bank
//         (room fills over a loud passage, clears in the bridge);
//         u_slowEnergy -> gentle exposure. v1 (phrase=slowEnergy=0):
//         haze absent, thread intact — still a complete still scene.
// Catalog: bloomAmount 0.45, feedbackAmount 0.10.
// Clean-room from published math: Perlin & Neyret "Flow Noise" (SIGGRAPH
// 2001) rotating-gradient construction; log-spiral vortex arcs are
// elementary analytic geometry.
// ----------------------------------------------------------------------

const float TAU = 6.28318530718;

const vec3 C_BG_LOW   = vec3(0.036, 0.024, 0.016);  // warm near-black floor
const vec3 C_BG_HIGH  = vec3(0.010, 0.012, 0.018);  // cool dark ceiling
const vec3 C_SMOKE    = vec3(0.58, 0.66, 0.78);     // cool blue-grey smoke
const vec3 C_SMOKE_W  = vec3(0.88, 0.74, 0.58);     // warm smoke near ember
const vec3 C_EMBER    = vec3(1.00, 0.40, 0.09);     // blackbody orange
const vec3 C_CORE     = vec3(1.00, 0.85, 0.58);     // near-white hot core

float hash21(vec2 p) {
    vec3 q = fract(vec3(p.xyx) * 0.1031);
    q += dot(q, q.yzx + 33.33);
    return fract((q.x + q.y) * q.z);
}

// Value noise (haze bank, heat shimmer).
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

// Flow noise (Perlin-Neyret): gradient noise whose lattice gradients all
// rotate by 'rot' — the smoke rolls and billows in place instead of
// sliding. Lattice hashed on a 256-wrapped grid; output ~[-1, 1].
float fnoise(vec2 p, float rot) {
    vec2 i = floor(p);
    vec2 f = fract(p);
    vec2 u = f * f * (3.0 - 2.0 * f);
    vec2 i00 = mod(i, 256.0);
    vec2 i10 = mod(i + vec2(1.0, 0.0), 256.0);
    vec2 i01 = mod(i + vec2(0.0, 1.0), 256.0);
    vec2 i11 = mod(i + vec2(1.0, 1.0), 256.0);
    float a00 = hash21(i00) * TAU + rot;
    float a10 = hash21(i10) * TAU + rot;
    float a01 = hash21(i01) * TAU + rot;
    float a11 = hash21(i11) * TAU + rot;
    float v00 = dot(vec2(cos(a00), sin(a00)), f);
    float v10 = dot(vec2(cos(a10), sin(a10)), f - vec2(1.0, 0.0));
    float v01 = dot(vec2(cos(a01), sin(a01)), f - vec2(0.0, 1.0));
    float v11 = dot(vec2(cos(a11), sin(a11)), f - vec2(1.0, 1.0));
    return mix(mix(v00, v10, u.x), mix(v01, v11, u.x), u.y) * 1.6;
}

// One arm of an analytic log spiral around c; hand = winding direction.
// Drawn straight from r = a*exp(b*theta) — no simulation, pure ALU.
float spiralArm(vec2 p, vec2 c, float hand, float phase) {
    vec2 q = p - c;
    float r = length(q);
    float th = atan(q.y, q.x) * hand;
    float s = fract(log(r + 0.004) * 0.55 - th / TAU + phase);
    float band = pow(0.5 + 0.5 * cos(s * TAU), 3.0);
    float mask = exp(-r * r / 0.0038) * smoothstep(0.004, 0.016, r);
    return band * mask;
}

void main() {
    float t = u_time;
    float asp = u_resolution.x / max(u_resolution.y, 1.0);
    vec2 p = vec2((v_uv.x - 0.5) * asp, v_uv.y);

    vec2 ember = vec2(-0.06, 0.105);
    float ty = clamp((p.y - ember.y) / 0.86, 0.0, 1.0);  // 0 ember .. 1 top

    // --- normalize audio drives to the REAL platform analyzer scale ---
    // (measured via the glsl_gate harness, bit-faithful to Android
    //  FFTAnalyzer: music on the gate profile gives u_energy ~0.0016,
    //  u_bass ~0.04, u_mid ~0.002, u_treble ~0.0008, u_phrase ~0.012 —
    //  the dossier formulas assume O(0.5) drives, so gains live HERE.)
    float en  = clamp(u_energy * 300.0, 0.0, 1.0);
    float nb  = clamp(u_bass * 12.0, 0.0, 1.0);
    float nm  = clamp(u_mid * 150.0, 0.0, 1.0);
    float ntr = clamp(u_treble * 400.0, 0.0, 1.0);
    float nse = clamp(u_slowEnergy * 300.0, 0.0, 1.0);
    float nph = clamp(u_phrase * 30.0, 0.0, 1.0);

    // --- regime: transition height + turbulence envelope ride loudness ---
    float yT = 0.62 - 0.38 * clamp(en * 1.7, 0.0, 1.0);  // Reynolds = the mix
    float S = smoothstep(yT, yT + 0.14, ty);            // breakup gate
    float Aamp = S * (0.012 + 0.16 * en) * 2.3;         // turbulence amplitude
    float grow = smoothstep(yT, yT + 0.30, ty);         // width growth gate

    // --- laminar centerline: slow sinusoid + rising gradient-noise meander
    float rise = 0.30;                                   // thread climb speed
    float sway = mod(t * 0.07, TAU);
    float scr1 = mod(t * rise * 2.2, 256.0);
    float mea = fnoise(vec2(ty * 2.2 - scr1, 5.0),
                       0.4 * sin(mod(t * 0.07, TAU)));
    float xc = ember.x
             + 0.058 * sin(ty * 2.6 + sway) * ty
             + mea * (0.016 + 0.120 * ty) * (0.55 + 0.45 * en);

    // --- hero draft (~31 s): lateral pulse bends the whole thread.
    // Amplitude rides u_slowEnergy: a resting room has no drafts.
    float cyc = mod(t + 12.0, 31.0);
    float ci = floor((t + 12.0) / 31.0);
    float dir = sign(hash21(vec2(ci, 3.7)) - 0.5);
    float he = clamp(cyc / 4.2, 0.0, 1.0);
    float henv = smoothstep(0.0, 0.30, he) * (1.0 - smoothstep(0.55, 1.0, he))
               * (0.20 + 0.80 * nse);
    xc += dir * 0.15 * henv * smoothstep(0.05, 0.85, ty);

    // --- flow-noise turbulence (rotating gradients, alternating spin) ---
    // Base spin is slow; loud music rocks the gradients hard (billow roils),
    // silence nearly freezes the roll — Reynolds number rides the mix.
    float roil = en * 2.2 + u_beat * 2.0;
    float rot1 =  mod(t * 0.10, TAU) + roil * sin(mod(t * 1.5, TAU))
               + nm * 1.3;                               // melody stirs swirl
    float rot2 = -mod(t * 0.20, TAU) - roil * sin(mod(t * 2.3, TAU) + 1.1)
               - nm * 1.3;
    float rot3 =  mod(t * 0.33, TAU) + roil * sin(mod(t * 3.4, TAU) + 2.3)
               + nm * 1.3;
    float scr2 = mod(t * rise * 3.1, 256.0);
    float scr3 = mod(t * rise * 6.5, 256.0);
    float scr4 = mod(t * rise * 12.0, 256.0);
    float fine = fnoise(vec2(ty * 12.0 - scr4, 9.1), rot3)
               * (0.05 + 0.95 * ntr);

    // --- beat: stateless climbing puff (y = maxY*(1-u_beat)) ---
    float puffY = 0.55 * (1.0 - u_beat);
    float dpuff = ty - puffY;
    float puffGain = 1.0 + 4.0 * u_beat * exp(-dpuff * dpuff / 0.014);

    // --- three depth layers, mass-conserving intensity ---
    float wpx = 1.4 / max(u_resolution.y, 1.0);          // ~1.3 px floor
    float w0 = 0.0031 * (0.8 + 1.0 * nb) + wpx;
    float baseI = (0.80 + 0.70 * nb)
                * exp(-ty * 1.05) * (0.88 + 0.45 * en);

    float smoke = 0.0;
    for (int j = 0; j < 3; j++) {
        float fj = float(j);
        float o = fj * 7.31;
        float d1 = fnoise(vec2(ty * 3.1 - scr2, 3.0 + o), rot1);
        float d2 = fnoise(vec2(ty * 6.5 - scr3, 11.0 + o), rot2);
        float disp = Aamp * (d1 + 0.7 * d2 + 0.4 * fine)
                   + u_beat * 0.05 * fine * S;   // wisps jolt on hits
        float sep = (fj * fj * 0.09 - 0.10) * grow * (0.5 + 0.9 * en);
        float wj0 = w0 * (1.0 + fj * 0.9);               // sheath layers wider
        float w = wj0 * (1.0 + 5.5 * grow);              // wisps stay legible
        float dx = p.x - (xc + disp + sep);
        float g = exp(-dx * dx / (2.0 * w * w));
        float massI = pow(wj0 / w, 0.55);                // wider = fainter
        float li = 1.0 - fj * 0.36;                      // depth attenuation
        smoke += g * massI * li * (1.0 + 1.9 * en * S * fine);
    }
    smoke *= baseI * puffGain * smoothstep(0.0, 0.025, ty);
    smoke *= 1.0 + 1.0 * u_beat * exp(-ty * 2.5);        // ember flare lights
                                                         // the lower column

    // --- hero sheds a detached vortex pair: two analytic log-spiral arcs
    float ve = clamp((he - 0.28) / 0.72, 0.0, 1.0);      // shed + fade phase
    float va = smoothstep(0.24, 0.40, he) * (1.0 - smoothstep(0.70, 1.0, he));
    if (va > 0.001) {
        vec2 vc = vec2(ember.x + dir * (0.10 + 0.22 * ve),
                       ember.y + 0.30 + 0.34 * ve);
        float ph = cyc * 0.45;
        float sp1 = spiralArm(p, vc + vec2( 0.055, 0.0),  dir, ph);
        float sp2 = spiralArm(p, vc + vec2(-0.055, 0.0), -dir, -ph);
        smoke += (sp1 + sp2) * 0.30 * va * (0.20 + 0.80 * nse) * (0.55 + 0.45 * fine);
    }

    // --- accumulated haze bank above the breakup (u_phrase weather) ---
    float hz1 = vnoise(vec2(p.x * 1.6 + mod(t * 0.005, 256.0),
                            p.y * 2.2 + mod(t * 0.007, 256.0)));
    float hz2 = vnoise(vec2(p.x * 3.4 - mod(t * 0.008, 256.0),
                            p.y * 4.4 + 7.0));
    float hazeN = hz1 * 0.65 + hz2 * 0.35;
    hazeN = 0.35 + 0.65 * smoothstep(0.33, 0.72, hazeN);  // wispy contrast
    float hz4 = vnoise(vec2(p.x * 13.0 + mod(t * 0.02, 256.0),
                            p.y * 15.0 - mod(t * 0.03, 256.0)));
    hazeN *= 0.70 + 0.60 * hz4;                           // fibrous detail
    // Treble churn: a fast-scrolling fine octave, amplitude-gated by the
    // music (position never depends on audio — stateless-safe). The filled
    // room shimmers while music plays, stills the instant it stops.
    float hz3 = vnoise(vec2(p.x * 7.5 + mod(t * 2.7, 256.0),
                            p.y * 9.0 - mod(t * 3.8, 256.0)));
    float churn = (hz3 - 0.5) * clamp(0.7 * ntr + 0.7 * en, 0.0, 1.0) * 1.5;
    float haze = 0.42 * nph
               * smoothstep(yT - 0.18, yT + 0.50, ty)
               * (hazeN + churn);

    // --- ember: blackbody disc, radiance crosses bloom threshold on beats
    float ed = length(p - ember);
    float rad = 0.4 + 0.6 * u_beat;
    float core = exp(-ed * ed / 0.00020) * 1.3;
    float glow = exp(-ed * 9.0) * 0.70;
    vec3 emberCol = (C_CORE * core + C_EMBER * glow) * rad;

    // --- faint heat-shimmer column above the ember ---
    float shm = vnoise(vec2(p.x * 30.0, p.y * 16.0 - mod(t * 2.6, 256.0)));
    float shmCol = exp(-abs(p.x - ember.x) * 13.0) * exp(-ty * 4.5)
                 * (0.55 + 0.45 * shm) * 0.06 * rad;

    // --- composite ---
    float exposure = 0.92 + 0.35 * nse;
    vec3 col = mix(C_BG_LOW, C_BG_HIGH, smoothstep(0.0, 1.0, v_uv.y));
    col += C_EMBER * exp(-ed * 3.0) * (0.07 + 0.38 * u_beat);  // warm pool +
    col += C_EMBER * exp(-ed * 1.3) * 0.14 * u_beat;     // room throb on hits
    vec3 smokeCol = mix(C_SMOKE_W, C_SMOKE, smoothstep(0.0, 0.20, ty));
    col += smokeCol * smoke * exposure;
    col += C_SMOKE * haze * exposure;
    col += emberCol + C_EMBER * shmCol;

    // Ember flash lights the whole room a breath brighter on each hit.
    col *= 1.0 + 0.12 * u_beat;

    // --- grade: soft knee, shaped vignette, mandatory triangular dither
    col *= 1.30;
    col = col / (1.0 + col);
    col = pow(max(col, vec3(0.0001)), vec3(0.94));

    vec2 vcn = (v_uv - vec2(0.47, 0.48)) * vec2(1.15, 1.35);
    float vig = 1.0 - smoothstep(0.35, 1.30, length(vcn));
    col *= 0.34 + 0.66 * vig;

    // Triangular dither, SPATIAL (time-static): kills RGBA8 banding on the
    // beam falloffs without injecting whole-frame temporal churn — the
    // engine's own v2 post grain supplies temporal noise where it exists.
    float g1 = hash21(gl_FragCoord.xy);
    float g2 = hash21(gl_FragCoord.xy * 1.7 + 13.7);
    col += (g1 + g2 - 1.0) * (1.0 / 255.0);

    gl_FragColor = vec4(max(col, vec3(0.0)), 1.0);
}
