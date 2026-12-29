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
// rosensweig — cinematic ambient v2 (gen-5 wave 1, dossier #2)
// Intent: jet-black ferrofluid pool in a lab dish. Quiet = perfect liquid
//         mirror; when bass crosses the magnetic-instability threshold a
//         hexagonal army of glossy spikes erupts (real Rosensweig normal-
//         field instability), ringed in cool key light and amber fill.
// Craft:  single-pass heightfield, no raymarch. Hex field
//         H = (cos k1.p + cos k2.p + cos k3.p)/3, k at 120 deg; peak shape
//         from the amplitude-equation asymmetry S = pow(0.5(H+1), 4+6 sub)
//         (cusped needles, flat troughs). Supercritical bifurcation:
//         amp = smoothstep(threshold, 1, drive). Interstitial 2x-frequency
//         spikes (high-field behavior) come FREE from double-angle trig.
//         All normals closed-form (chain rule through pow) - no derivatives.
// Audio:  u_bass IS the applied magnetic field (below threshold literally
//         nothing happens - silence looks intentional). u_beat = field
//         pulse: 2 Hz ring-down (damping free from u_beat decay).
//         u_treble = micro-ripple on spike flanks only. u_slowEnergy holds
//         the field up through sustained passages; u_phrase gates the
//         interstitial layer for big sections. v1-safe via max() gates.
// Hero:   field flip every 41 s (epoch hash schedules it): lattice rotates
//         30 deg over ~1.5 s while amp dips to 0 and re-erupts.
// Scale:  dish meniscus ring + brushed bench outside the rim.
// Perf:   7 gnoise taps (drift 2, lattice warp 2, height-var 1, pool
//         wobble 2) + 12 scalar sin/cos + 11 pow + 1 atan + 1 exp + 1 hash.
//         The interstitial layer is free (double-angle identities reuse the
//         6 lattice trig results). ~8 noise-equivalents, under every shipped
//         scene; runs full on all tiers, no degrade branch (per dossier).
// Time:   unbounded-u_time safe: lattice spin wraps at 120 s (full turn),
//         fast phases wrapped mod 256 / mod 0.5, epoch hashed mod 256.
// ============================================================================

const float TAU = 6.28318530718;
const float PI  = 3.14159265359;

// Palette
const vec3 C_ZEN    = vec3(0.085, 0.095, 0.115);  // cold gray zenith (env)
const vec3 C_FLOOR  = vec3(0.075, 0.030, 0.135);  // deep violet env floor
const vec3 C_KEY    = vec3(0.78,  0.90,  1.15);   // cool blue-white key
const vec3 C_AMBER  = vec3(1.05,  0.52,  0.16);   // warm amber fill
const vec3 C_TIP    = vec3(0.95,  1.00,  1.10);   // needle-tip glint
const vec3 C_BENCH  = vec3(0.030, 0.031, 0.036);  // bench outside the dish

// Precomputed light frame (camera tilted ~20 deg: V = (0,-0.342,0.940))
const vec3 CAM_V = vec3(0.0, -0.3420, 0.9397);
const vec3 L1 = vec3( 0.6032,  0.4168, 0.6800);   // key, upper-right
const vec3 H1 = vec3( 0.3486,  0.0432, 0.9363);   // half vector of L1+V
const vec3 L2 = vec3(-0.7428, -0.3714, 0.5571);   // amber fill, lower-left
const vec3 H2 = vec3(-0.4088, -0.3926, 0.8238);   // half vector of L2+V
const float AZ_KEY   = 0.6045;                    // atan(0.38, 0.55)
const float AZ_AMBER = -2.6779;                   // atan(-0.30, -0.60)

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

vec3 tonemapACES(vec3 x){
    return clamp((x * (2.51 * x + 0.03)) / (x * (2.43 * x + 0.59) + 0.14), 0.0, 1.0);
}

void main(){
    vec2 p = v_uv - 0.5;
    p.x *= u_resolution.x / u_resolution.y;

    // ---- audio weather (absolute band means are tiny; normalize) ----------
    float bassN   = clamp(u_bass       * 34.0,  0.0, 1.0);
    float energyN = clamp(u_energy     * 600.0, 0.0, 1.0);
    float slowN   = clamp(u_slowEnergy * 650.0, 0.0, 1.0);
    float trebleN = clamp(u_treble     * 900.0, 0.0, 1.0);
    float phraseN = clamp(u_phrase     * 65.0,  0.0, 1.0);

    // drive = the applied magnetic field
    float drive = clamp(0.65 * bassN + 0.35 * max(slowN, energyN), 0.0, 1.0);

    // beat = field pulse; 2 Hz ring-down, damping free from u_beat decay
    float ring = u_beat * cos(TAU * 2.0 * mod(u_time, 0.5));

    // ---- hero: field flip every 41 s --------------------------------------
    float epoch = floor(u_time / 41.0);
    float age = u_time - epoch * 41.0;
    float eh = hash12(vec2(mod(epoch, 256.0), 11.3));
    float t0 = 6.0 + eh * 28.0;
    float fs = clamp((age - t0) / 1.5, 0.0, 1.0);
    float dip = sin(PI * fs);                       // amp collapses mid-flip
    float rotStep = fs * fs * (3.0 - 2.0 * fs);
    float baseRot = (mod(epoch, 12.0) + rotStep) * (TAU / 12.0);

    // ---- supercritical bifurcation ----------------------------------------
    float sub = smoothstep(0.22, 0.85, drive);       // excess above onset
    float amp = sub * (0.8 + 0.4 * ring) * (1.0 - 0.96 * dip);

    // ---- hex lattice frame: slow spin + gnoise drift ----------------------
    float theta = mod(u_time, 120.0) * (TAU / 120.0) + baseRot;
    float cs = cos(theta);
    float sn = sin(theta);
    float tD = mod(u_time * 0.055, 256.0);
    vec2 drift = vec2(gnoise(vec2(tD, 3.7)), gnoise(vec2(tD, 17.2))) * 0.50;
    vec2 pf = vec2(p.x, p.y * 1.35);              // foreshortening (tilt)
    vec2 q = vec2(cs * pf.x - sn * pf.y, sn * pf.x + cs * pf.y) + drift;
    // lattice defects: gentle domain warp so the array is not machine-perfect
    q += 0.030 * vec2(gnoise(q * 1.7 + vec2(17.3, 3.1)),
                      gnoise(q * 1.7 + vec2(41.2, 27.9)));
    // per-region height variation (treated locally constant for the gradient)
    float hvar = 0.70 + 0.60 * (gnoise(q * 0.85 + vec2(tD * 0.5, 9.4)) * 0.5 + 0.5);

    const float KM = 31.0;
    vec2 k1 = KM * vec2(1.0, 0.0);
    vec2 k2 = KM * vec2(-0.5,  0.86602540);
    vec2 k3 = KM * vec2(-0.5, -0.86602540);
    float d1 = dot(k1, q);
    float d2 = dot(k2, q);
    float d3 = dot(k3, q);
    float c1 = cos(d1);
    float c2 = cos(d2);
    float c3 = cos(d3);
    float s1 = sin(d1);
    float s2 = sin(d2);
    float s3 = sin(d3);

    // primary field + closed-form gradient (in q space)
    float Hh = (c1 + c2 + c3) / 3.0;
    vec2 gH = -(k1 * s1 + k2 * s2 + k3 * s3) / 3.0;

    // Rosensweig peak shape: cusped needles over flat troughs
    float u1 = 0.5 * (Hh + 1.0);                    // 0.25 .. 1
    float e1 = 4.0 + 6.0 * sub;
    float p1m = pow(u1, e1 - 1.0);
    float S = p1m * u1;
    vec2 gS = e1 * p1m * 0.5 * gH;

    // interstitial 2x spikes, offset half a cell: cos(2d+pi) = 1-2cos^2(d)
    // -> zero extra transcendentals (double-angle identities)
    float Hi = (3.0 - 2.0 * (c1 * c1 + c2 * c2 + c3 * c3)) / 3.0;
    vec2 gHi = (k1 * (4.0 * s1 * c1) + k2 * (4.0 * s2 * c2) + k3 * (4.0 * s3 * c3)) / 3.0;
    float u2 = 0.5 * (Hi + 1.0);
    float e2 = 4.0 + 3.0 * sub;
    float p2m = pow(u2, e2 - 1.0);
    float Si = p2m * u2;
    vec2 gSi = e2 * p2m * 0.5 * gHi;
    float gate2 = smoothstep(0.60, 0.92, drive) * (0.35 + 0.65 * max(phraseN, 0.30));

    float hgt = amp * hvar * (S + 0.45 * gate2 * Si);
    vec2 gq = amp * hvar * (gS + 0.45 * gate2 * gSi);
    // combined spike-ness: interstitial spikes must be LIT like primaries
    float Sc = clamp(S + 0.62 * gate2 * Si, 0.0, 1.0);

    // rotate gradient back to screen frame (R transpose, then tilt scale)
    vec2 slope = vec2(cs * gq.x + sn * gq.y, (-sn * gq.x + cs * gq.y) * 1.35) * 0.55;

    // treble micro-ripple, masked to spike flanks S(1-S)
    float flank = clamp(4.0 * Sc * (1.0 - Sc), 0.0, 1.0) * amp;
    float rp1 = mod(u_time * 6.0, TAU);
    float rp2 = mod(u_time * 5.2, TAU);
    slope += trebleN * flank * 0.38 *
             vec2(cos(q.x * 120.0 + rp1), cos(q.y * 120.0 - rp2));

    // idle mirror wobble (bass leans on it); fades under erupted spikes
    float tW = mod(u_time * 0.03, 256.0);
    float pool = 1.0 - clamp(hgt * 3.0, 0.0, 1.0);
    vec2 wob = vec2(gnoise(p * 2.6 + vec2(tW, 0.0)),
                    gnoise(p * 2.6 + vec2(37.0, tW * 0.9)));
    slope += pool * (0.008 + 0.09 * bassN) * wob;

    vec3 N = normalize(vec3(-slope, 1.0));

    // ---- material: near-black dielectric under a two-light studio --------
    float ndv = max(dot(N, CAM_V), 0.0);
    float fres = pow(1.0 - ndv, 5.0);
    float F = 0.04 + 0.96 * fres;

    // grazing light is blocked by neighbor spikes except near the tips:
    // spikeVis gates every horizon-hugging term to the upper spike body
    float ampC = clamp(amp * 1.5, 0.0, 1.0);
    float spikeVis = mix(0.12, 1.0, Sc * Sc) * ampC;

    // env reflection: R = reflect(-V, N)
    vec3 Rr = 2.0 * dot(N, CAM_V) * N - CAM_V;
    vec3 env = mix(C_FLOOR, C_ZEN, smoothstep(-0.6, 1.0, Rr.z));
    float az = atan(Rr.y, Rr.x);
    float horiz = (1.0 - abs(Rr.z)) * spikeVis;
    float st1 = pow(max(0.5 + 0.5 * cos(az - AZ_KEY), 0.0), 24.0);
    float st2 = pow(max(0.5 + 0.5 * cos(az - AZ_AMBER), 0.0), 24.0);
    env += C_KEY * st1 * horiz * 0.35 + C_AMBER * st2 * horiz * 0.20;

    // speculars: mid-lobe crescent hugging each cone's lit side + hot core
    float spMask = (0.15 + 0.85 * Sc) * ampC;
    float dH1 = max(dot(N, H1), 0.0);
    float dH2 = max(dot(N, H2), 0.0);
    float cr1 = pow(dH1, 55.0) * spMask;
    float cr2 = pow(dH2, 28.0) * spMask;
    float sp1 = pow(dH1, 120.0) * spMask;
    float sp2 = pow(dH2, 60.0) * spMask;

    // Fresnel rim: directional crescent near each tip, key side (bloom food)
    float side = clamp(0.5 + 1.4 * dot(vec2(N.x, N.y), vec2(0.8226, 0.5684)), 0.0, 1.0);
    float rim = pow(1.0 - ndv, 4.0) * 2.6 * spikeVis * (0.18 + 0.82 * side);
    vec3 rimCol = mix(C_AMBER, C_KEY, side);

    // needle-tip glint
    float tip = pow(Sc, 10.0) * clamp(amp * 1.3, 0.0, 1.0);

    // meniscus web: hot contour line where each cone base meets the pool
    // (u1 mid-band = hex ring around every primary spike base)
    float rw = smoothstep(0.40, 0.55, u1) * (1.0 - smoothstep(0.55, 0.74, u1));
    rw *= clamp(amp * 1.2, 0.0, 1.0);

    float pump = 1.0 + 0.55 * ring;                 // beat flashes the rig
    vec3 col = vec3(0.010, 0.011, 0.014);           // albedo 0.02-ish floor
    // cone bodies: broad wrap light so each spike reads as a lit object
    float body = Sc * clamp(amp * 1.3, 0.0, 1.0);
    col += C_KEY * body * (0.25 + 0.75 * max(dot(N, L1), 0.0)) * 0.12;
    col += C_AMBER * body * max(dot(N, L2), 0.0) * 0.10;
    col += env * F;
    col += C_KEY * (cr1 * 1.70 + sp1 * 1.90) * pump;
    col += C_AMBER * (cr2 * 0.40 + sp2 * 0.55) * pump;
    col += rimCol * rim * pump;
    col += rimCol * rw * (0.22 + 0.55 * side) * 0.75;
    col += C_TIP * tip * 2.80;

    // valley shading: erupted field shadows its own troughs
    col *= 1.0 - 0.50 * amp * (1.0 - Sc) * (1.0 - F);

    // static pool sheen (p-based, no animation -> free in the silence gate)
    float sheenG = 0.10 + 0.10 * (v_uv.y);
    col += mix(C_FLOOR, C_ZEN, v_uv.y) * sheenG * 0.9;

    // ---- dish: meniscus ring + bench (the scale cue) ----------------------
    float r = length(p - vec2(0.0, 0.03));
    const float DISH = 0.84;
    float x = (r - DISH) * 55.0;
    float men = exp(-x * x);
    float fluid = smoothstep(DISH, DISH - 0.025, r);
    col = mix(C_BENCH * (0.7 + 0.3 * smoothstep(1.15, 0.84, r)), col, fluid);
    col += (C_KEY * 0.30 + C_AMBER * 0.14) * men * 0.55;

    // ---- grade ------------------------------------------------------------
    float vig = 1.0 - 0.38 * smoothstep(0.25, 1.15, length(p - vec2(0.08, 0.06)));
    col *= vig;
    col = tonemapACES(col * (1.05 + 0.55 * sub));

    // grain at 4 Hz (dither without buying full-rate temporal noise)
    float gseed = floor(u_time * 4.0) * 0.25;
    float gr = hash12(v_uv * u_resolution * 0.37 +
                      vec2(mod(gseed * 61.0, 256.0), mod(gseed * 83.0, 256.0)));
    col += (gr - 0.5) * (1.2 / 255.0);

    gl_FragColor = vec4(max(col, vec3(0.0)), 1.0);
}
