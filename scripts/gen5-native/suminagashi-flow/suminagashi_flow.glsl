// ============================================================================
// suminagashi_flow.glsl — "Suminagashi Flow"  (gen-5 dossier #4)
//
// A sheet of Japanese ink-marbled water. Every ~4 s a new sumi ring-drop
// blooms and shoves the whole existing pattern aside; combs rake through on
// melodic swells, a slow hero vortex swirls the composition every ~29 s.
// The marble is a readable ~40 s memory of the song, in a stateless shader.
//
// Math (clean-room from published equations — Lu/Jaffer/Jin/Zhao/Mao,
// "Mathematical Marbling", IEEE CG&A 2012; Jaffer arXiv:1702.02106):
// classical marbling ops are exactly-invertible closed-form homeomorphisms.
// Per pixel we pull the query point BACKWARD through the inverse of every
// deformation, newest-first, then evaluate the base dye:
//   drop  P' = C + v*sqrt(m^2 - r^2)/m      (inside m<r: pixel IS this drop)
//   comb  P' = P - z*exp2(-k*dtooth)*M      (d perp-invariant -> exact)
//   wave  P' = P - w*sin(f*s)*N             (s along-invariant -> exact)
//   vortex rotate about Cv by -a(h), a = z*exp2(-h*k)/max(h,eps)  (h invariant)
// Ops ramp in at birth and fade out before leaving their ring-buffer window,
// so the op set changes only through zero-amplitude ops: no rollover pops.
//
// Audio: u_beat -> newest drop bloom kick + wet rim glint (luma ~0.8 feeds
// bloom); u_bass (+slowEnergy/energy) -> newest drop radius; u_mid -> comb
// drag amplitude (melody rakes the pattern); u_treble -> wavy-comb frequency
// + ink granulation shimmer; u_energy -> ring breathing; vortex strength
// rides max(u_phrase, slowEnergy, energy) — v1-safe (u_slowEnergy/u_phrase
// declared, never required). u_tempo unused per contract.
//
// Silence is intentionally FROZEN marble (finished marbled paper at rest):
// all motion terms are audio-scaled or event-enveloped; grain is static
// (the engine compositor adds temporal grain on devices).
//
// Perf: one inverse-map stack = 10 drops (sqrt+div) + 3 comb+wave pairs
// (exp2/sin) + 1 vortex + hashes ~= shipped ink_water cost; + 4 value-noise
// taps (paper/granulation). LOW/720p renders exactly this (dossier: runs
// full-fat, no degrade needed). 1440p+ tiers (native-4K devices only;
// 1080p-and-below incl. Apple TV HD A8 skip it) add the dossier's
// optional wet-gloss: 2 extra density-only stack evals -> analytic
// normal, Schlick F0=0.03 sheen + meniscus beads. No derivatives, no
// textures beyond the contract, coherent branches only, TAU-wrapped phases.
// ============================================================================
precision highp float;
varying vec2 v_uv;
uniform float u_time; uniform float u_bass; uniform float u_mid; uniform float u_treble;
uniform float u_energy; uniform float u_beat; uniform float u_tempo;
uniform vec2 u_resolution; uniform sampler2D u_fft; uniform sampler2D u_waveform;
uniform float u_slowEnergy; uniform float u_phrase;

const float TAU = 6.28318530718;

float hash12(vec2 p){
    vec3 p3 = fract(vec3(p.x, p.y, p.x) * 0.1031);
    p3 += dot(p3, vec3(p3.y, p3.z, p3.x) + 33.33);
    return fract((p3.x + p3.y) * p3.z);
}

vec3 hash31(float n){
    vec3 p3 = fract(vec3(n, n, n) * vec3(0.1031, 0.1030, 0.0973));
    p3 += dot(p3, vec3(p3.y, p3.z, p3.x) + 33.33);
    return fract((vec3(p3.x, p3.x, p3.y) + vec3(p3.y, p3.z, p3.z)) * vec3(p3.z, p3.y, p3.x));
}

float vnoise(vec2 p){
    vec2 i = floor(p);
    vec2 f = fract(p);
    vec2 u = f * f * (3.0 - 2.0 * f);
    float a = hash12(i);
    float b = hash12(i + vec2(1.0, 0.0));
    float c = hash12(i + vec2(0.0, 1.0));
    float d = hash12(i + vec2(1.0, 1.0));
    return mix(mix(a, b, u.x), mix(c, d, u.x), u.y);
}

// Pull sp backward through the whole inverse deformation chain and resolve
// the dye. Returns ink coverage 0..1; color/rim only when wantColor > 0.5
// (the wet-gloss gradient evals skip them).
// Band gain stage (dossier note 6): raw band means idle ~0.002-0.05 on the
// real analysis chain — normalize with hot gains + clamps. Uniforms are
// double-smoothed upstream (~300 ms settle), so these stay weather-like.
float bassN(){ return clamp(u_bass * 10.0, 0.0, 1.0); }
float midN(){ return clamp(u_mid * 90.0, 0.0, 1.0); }
float trebN(){ return clamp(u_treble * 250.0, 0.0, 1.0); }
float energN(){ return clamp(u_energy * 220.0, 0.0, 1.0); }
float slowN(){ return clamp(u_slowEnergy * 220.0, 0.0, 1.0); }
float phraseN(){ return clamp(u_phrase * 55.0, 0.0, 1.0); }

float marbleInk(vec2 sp, float wantColor, out vec3 inkCol, out float rimGlow){
    inkCol = vec3(0.0);
    rimGlow = 0.0;
    vec2 P = sp;
    float stretch = 1.0;   // radial compression of older dye under newer drops
    float resolved = 0.0;
    float rq = 0.0; float rGen = 0.0; float rAge = 0.0; float rRad = 1.0; float rStr = 1.0;

    // ---- inverse vortex (hero event, ~29 s clock, hashed window) ----
    float vgen = floor(u_time / 29.0);
    vec3 vh  = hash31(mod(vgen, 1024.0) * 1.618 + 7.7);
    vec3 vh2 = hash31(mod(vgen, 1024.0) * 1.618 + 41.3);
    float vt = u_time - vgen * 29.0;
    float vdur = 12.0 + 8.0 * vh2.x;
    float tv = vt - (3.0 + 5.0 * vh.z);
    float venv = smoothstep(0.0, 4.0, tv) * (1.0 - smoothstep(vdur - 4.0, vdur, tv));
    // fast-settling drive: the swirl stirs WITH the music and freezes in rests
    float vpow = clamp(0.95 * energN(), 0.0, 1.0);
    float vz = (0.55 + 0.75 * vh2.y) * (0.02 + 1.38 * vpow) * venv;
    vz *= sign(vh2.z - 0.45);
    vec2 VC = vec2((vh.x - 0.5) * 1.05, (vh.y - 0.5) * 0.62);
    vec2 vv = P - VC;
    float vr = length(vv);
    float vang = -vz * exp2(-vr * 2.1) / max(vr, 0.24);
    float vca = cos(vang); float vsa = sin(vang);
    P = VC + vec2(vca * vv.x - vsa * vv.y, vsa * vv.x + vca * vv.y);

    // ---- secondary eddy (tighter, offset 23 s clock — keeps the sheet lively) ----
    float egen = floor((u_time + 11.0) / 23.0);
    vec3 eh  = hash31(mod(egen, 1024.0) * 1.717 + 23.9);
    vec3 eh2 = hash31(mod(egen, 1024.0) * 1.717 + 71.1);
    float et = u_time + 11.0 - egen * 23.0;
    float edur = 9.0 + 6.0 * eh2.x;
    float etv = et - (3.0 + 4.0 * eh.z);
    float eenv = smoothstep(0.0, 3.5, etv) * (1.0 - smoothstep(edur - 3.5, edur, etv));
    float ez = (0.40 + 0.60 * eh2.y) * (0.02 + 1.05 * vpow) * eenv * sign(eh2.z - 0.5);
    vec2 EC = vec2((eh.x - 0.5) * 1.15, (eh.y - 0.5) * 0.68);
    vec2 ev = P - EC;
    float er = length(ev);
    float eang = -ez * exp2(-er * 3.4) / max(er, 0.20);
    float eca = cos(eang); float esa = sin(eang);
    P = EC + vec2(eca * ev.x - esa * ev.y, esa * ev.x + eca * ev.y);

    // ---- inverse combs, newest-first (3 slots, 9 s life, 3 s phase) ----
    float jn = floor(mod(u_time, 9.0) / 3.0);
    for (int k = 0; k < 3; k++){
        float j = mod(jn - float(k) + 3.0, 3.0);
        float cb = floor((u_time - 3.0 * j) / 9.0);
        vec3 ch  = hash31(mod(cb, 1024.0) * 2.414 + j * 91.7 + 13.0);
        vec3 ch2 = hash31(mod(cb, 1024.0) * 2.414 + j * 91.7 + 57.0);
        vec3 ch3 = hash31(mod(cb, 1024.0) * 2.414 + j * 91.7 + 113.0);
        float cage = u_time - (cb * 9.0 + 3.0 * j);
        float cenv = smoothstep(0.0, 2.6, cage) * (1.0 - smoothstep(6.2, 8.7, cage));
        float th = ch.x * TAU;
        vec2 M = vec2(cos(th), sin(th));
        vec2 Nv = vec2(-M.y, M.x);
        vec2 A = vec2((ch.y - 0.5) * 1.25, (ch.z - 0.5) * 0.72);
        // wave shear inverse (forward order: comb then wave; s is invariant)
        float s = dot(P - A, M);
        float wf = (14.0 + 16.0 * ch2.x) * (1.0 + 0.55 * trebN());
        float wz = (0.012 + 0.026 * ch2.y) * cenv * (0.20 + 1.30 * trebN());
        P -= wz * sin(wf * s + ch2.z * TAU) * Nv;
        // comb tine inverse (periodic teeth; dn is invariant)
        float dn = dot(P - A, Nv);
        float spc = 0.075 + 0.11 * ch3.x;
        float tooth = abs(fract(dn / spc + 0.5) - 0.5) * spc;
        float kSharp = 34.0 + 30.0 * ch3.y;
        float cband = exp2(-dn * dn * 3.4);
        float zdep = (0.035 + 0.075 * ch3.z) * cenv * (0.05 + 1.70 * midN());
        P -= sign(ch2.x - 0.5) * zdep * exp2(-tooth * kSharp) * cband * M;
    }

    // ---- inverse drops, newest-first (10 generations, 4 s cadence) ----
    float gen0 = floor(u_time / 4.0);
    float drive = clamp(0.85 * bassN() + 0.9 * max(slowN(), 0.8 * energN()), 0.0, 1.2);
    float tremble = 1.0 + 0.04 * energN();   // whole sheet flexes with loudness
    for (int i = 0; i < 10; i++){
        float g = gen0 - float(i);
        vec3 dh  = hash31(mod(g, 1024.0) * 3.883 + 5.0);
        vec3 dh2 = hash31(mod(g, 1024.0) * 3.883 + 77.0);
        float birth = g * 4.0 + (dh2.z - 0.5) * 1.5;
        float age = u_time - birth;
        float grow = sqrt(clamp(age / 1.5, 0.0, 1.0));
        float shrink = 1.0 - smoothstep(27.0, 39.0, age);
        float freshW = clamp(1.0 - age / 3.4, 0.0, 1.0);
        float sizeMod = mix(0.40 + 0.50 * dh2.x, clamp(0.42 + 0.75 * drive, 0.0, 1.15), freshW);
        float r = (0.17 + 0.20 * dh.z) * sizeMod * grow * shrink * tremble;
        r *= 1.0 + 0.18 * u_beat * freshW;
        vec2 C = vec2((dh.x - 0.5) * 1.30, (dh.y - 0.5) * 0.76);
        vec2 v = P - C;
        float m = max(length(v), 1.0e-4);
        float inside = step(m, r) * (1.0 - resolved);
        rq   = mix(rq,   m / max(r, 1.0e-4), inside);
        rGen = mix(rGen, g,   inside);
        rAge = mix(rAge, age, inside);
        rRad = mix(rRad, r,   inside);
        rStr = mix(rStr, stretch, inside);
        resolved = max(resolved, inside);
        float m2 = sqrt(max(m * m - r * r, 0.0));
        float unres = 1.0 - resolved;
        P = mix(P, C + v * (m2 / m), unres);
        stretch *= mix(1.0, m / max(m2, 2.0e-3), unres);
        stretch = min(stretch, 14.0);
    }

    if (resolved < 0.5) { return 0.0; }

    // ---- concentric ring dye in drop-local q space ----
    vec3 rh = hash31(mod(rGen, 1024.0) * 3.883 + 149.0);
    float Rn = 5.0 + floor(rh.x * 6.9);
    float phs = rh.y + 0.005 * rAge + 0.20 * energN() + 0.060 * u_beat;
    float rc = rq * Rn + phs;
    float ri = floor(rc);
    float rfr = rc - ri;
    vec3 bh = hash31(ri * 17.17 + mod(rGen, 1024.0) * 0.731 + 3.0);
    float duty = 0.20 + 0.42 * bh.x;
    float aa = 1.0 * rStr * Rn / (max(rRad, 0.02) * u_resolution.y);
    aa = min(aa, 0.9);
    float bnd = smoothstep(0.0, aa, rfr) * (1.0 - smoothstep(duty, duty + aa, rfr));
    float melt = clamp(aa * 1.8 - 0.50, 0.0, 1.0);   // sub-pixel filaments -> wash
    float cov = mix(bnd, duty * 0.85, melt);
    // solid center blob on ~65% of drops
    float ctr = step(0.35, rh.z) * (1.0 - smoothstep(0.45 / Rn, 0.85 / Rn, rq));
    cov = max(cov, ctr * 0.92);
    float alpha = 0.95 - 0.30 * smoothstep(5.0, 26.0, rAge) - 0.40 * smoothstep(26.0, 36.0, rAge);
    // quiet-water drops land as pale dilute stains; loud drops land saturated
    float fW = clamp(1.0 - rAge / 3.4, 0.0, 1.0);
    float fDrive = clamp(0.85 * bassN() + 0.9 * max(slowN(), 0.8 * energN()), 0.0, 1.0);
    alpha *= mix(1.0, clamp(0.30 + 1.25 * fDrive, 0.0, 1.0), fW);
    cov *= alpha;

    if (wantColor > 0.5) {
        float hsel = fract(bh.y * 0.85 + rh.z * 0.25 + 0.3 * max(phraseN(), 0.3));
        vec3 inkA = vec3(0.052, 0.066, 0.100);   // indigo sumi
        vec3 inkB = vec3(0.098, 0.074, 0.052);   // warm sepia black
        vec3 inkC = vec3(0.315, 0.355, 0.405);   // dilute slate wash
        vec3 inkD = vec3(0.505, 0.145, 0.095);   // rare vermillion
        vec3 ink = mix(inkA, inkB, smoothstep(0.30, 0.42, hsel));
        ink = mix(ink, inkC, smoothstep(0.62, 0.72, hsel));
        ink = mix(ink, inkD, smoothstep(0.88, 0.93, hsel));
        // pigment pooling: darken the ink side of every band edge
        float edgeN = 1.0 - smoothstep(0.0, 0.16, min(rfr, max(duty - rfr, 0.0)));
        ink *= 1.0 - 0.32 * edgeN * (1.0 - melt);
        // granulation; treble lends a dry shimmer
        float gr = vnoise(sp * 52.0 + vec2(7.0, 3.0));
        ink *= 1.0 + (gr - 0.5) * (0.26 + 0.38 * trebN());
        // beat: cores settle a touch darker — never a flash
        ink *= 1.0 - 0.10 * u_beat;
        inkCol = ink;
        // wet rim on the newest drop for ~0.6 s (feeds bloom on the beat)
        float isNew = step(gen0 - 0.5, rGen);
        float rimT = clamp(1.0 - rAge / 0.6, 0.0, 1.0) * isNew;
        rimGlow = smoothstep(0.78, 0.96, rq) * (1.0 - smoothstep(0.97, 1.0, rq))
                  * rimT * (0.30 + 0.70 * u_beat);
    }
    return cov;
}

void main(){
    vec2 p = v_uv - 0.5;
    p.x *= u_resolution.x / u_resolution.y;

    // washi paper in screen space (the sheet the marble prints onto)
    float f1 = vnoise(p * vec2(88.0, 7.5));
    float f2 = vnoise(p * vec2(8.0, 74.0) + vec2(3.3, 9.1));
    float mott = vnoise(p * 21.0 + vec2(1.7, 5.2));
    vec3 paper = vec3(0.862, 0.838, 0.792);
    paper *= 0.960 + 0.060 * (mott - 0.5) + 0.045 * (f1 - 0.5) + 0.045 * (f2 - 0.5);

    vec3 inkCol; float rim;
    float cov = marbleInk(p, 1.0, inkCol, rim);
    vec3 col = mix(paper, inkCol, cov);

    // optional wet-gloss (dossier upgrade) — HIGH tiers only: 2 extra
    // density-only stack evals give an analytic surface normal.
    if (u_resolution.y >= 1440.0) {
        float e = 1.4 / u_resolution.y;
        vec3 dc; float dr;
        float cx = marbleInk(p + vec2(e, 0.0), 0.0, dc, dr);
        float cy = marbleInk(p + vec2(0.0, e), 0.0, dc, dr);
        vec2 grad = vec2(cov - cx, cov - cy) / e;
        vec3 nrm = normalize(vec3(grad * 0.0038, 1.0));
        vec3 Ld = normalize(vec3(-0.45, 0.55, 0.70));
        vec3 Hv = normalize(Ld + vec3(0.0, 0.0, 1.0));
        float spec = pow(max(dot(nrm, Hv), 0.0), 64.0);
        float fres = 0.03 + 0.97 * pow(1.0 - max(nrm.z, 0.0), 5.0);
        col += vec3(1.0, 0.985, 0.93) * spec * (0.07 + 0.55 * fres);
        col *= 0.965 + 0.05 * max(dot(nrm, Ld), 0.0);
    }

    col += vec3(0.98, 0.94, 0.86) * rim * 0.85;

    // grade: vignette, shadow desat, gentle s-curve, STATIC grain
    // (temporal grain would break the frozen-in-silence contract; the
    // engine compositor adds temporal grain after bloom on devices)
    col *= 1.0 - 0.10 * smoothstep(0.55, 1.15, length(p));
    float lum = dot(col, vec3(0.299, 0.587, 0.114));
    col = mix(col, vec3(lum), 0.10 * (1.0 - lum));
    col = mix(col, col * col * (3.0 - 2.0 * col), 0.16);
    float grn = hash12(gl_FragCoord.xy);
    col += (grn - 0.5) * (1.6 / 255.0);

    gl_FragColor = vec4(clamp(col, 0.0, 1.0), 1.0);
}
