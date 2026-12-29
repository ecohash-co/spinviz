// ============================================================================
// resonant_plate.glsl — "Resonant Plate" (gen-5 dossier #1, Chladni sand)
//
// Intent: a dark steel plate covered in fine sand, filmed from above. The
// song's harmonic content selects which closed-form plate modes dominate;
// sand shivers into living nodal lace, kicks loft grains into glittering
// dust, and staggered re-tunes sweep the pattern to a new chord's geometry.
//
// Physics: superposition of K=6 square-plate modes
//   A = sum_k w_k [ sin(m pi x) sin(n pi y) + s_k sin(n pi x) sin(m pi y) ]
// with integer m,n in 1..9 hashed per slot on staggered 23-41 s clocks and
// swept continuously old->new over ~3 s (the re-tune). Slots 4 & 5 share a
// 35 s clock: their simultaneous re-tune IS the hero event. Sand density
// D = exp(-sigma |A|); grad A is closed-form (sin/cos pairs of the same
// phases), so the pile normal, self-shadowing AO, and skirts need no
// derivatives. u_fft band taps at ~{60,150,400,1000,2500,6000} Hz drive w_k.
//
// Perf: 48 transcendentals (6 slots x 8 sincos, gradient included) +
// 5 value-noise taps (grain x2, brushed metal x1, dust x2) + 2 exp
// ~ 11 noise-equivalents. No branches in hot path, no derivatives,
// no textures beyond u_fft. Catalog: bloomAmount 0.45, feedbackAmount 0.06.
// Audio modulates amplitudes/weights only — all phases bounded or mod-256
// wrapped (vnoise lattice is periodic 256).
// ============================================================================
precision highp float;
varying vec2 v_uv;
uniform float u_time; uniform float u_bass; uniform float u_mid; uniform float u_treble;
uniform float u_energy; uniform float u_beat; uniform float u_tempo;
uniform float u_slowEnergy; uniform float u_phrase;
uniform vec2 u_resolution; uniform sampler2D u_fft; uniform sampler2D u_waveform;

const float PI  = 3.14159265;

float hash12(vec2 p){
    vec3 p3 = fract(vec3(p.x, p.y, p.x) * 0.1031);
    p3 += dot(p3, vec3(p3.y, p3.z, p3.x) + 33.33);
    return fract((p3.x + p3.y) * p3.z);
}

// value noise on a mod-256 periodic lattice (scroll phases wrap seamlessly)
float vnoise(vec2 p){
    vec2 i = mod(floor(p), 256.0);
    vec2 f = fract(p);
    vec2 u = f * f * (3.0 - 2.0 * f);
    float a = hash12(i);
    float b = hash12(mod(i + vec2(1.0, 0.0), 256.0));
    float c = hash12(mod(i + vec2(0.0, 1.0), 256.0));
    float d = hash12(mod(i + vec2(1.0, 1.0), 256.0));
    return mix(mix(a, b, u.x), mix(c, d, u.x), u.y);
}

// FFT band tap -> mode weight. Real mags are TINY (bass bin ~0.05, treble bins
// ~0.002, texture is un-smoothed and can blip to zero for a frame), so: average
// 3 bins, per-band gain, and blend with the EMA-smoothed band scalar for
// temporal stability. Squared so 1-2 dominant modes give iconic lattices.
float bandW(float bin, float gain, float scal){
    float t = texture2D(u_fft, vec2((bin + 0.5) / 512.0, 0.5)).r
            + texture2D(u_fft, vec2((bin + 1.5) / 512.0, 0.5)).r
            + texture2D(u_fft, vec2((bin - 0.5) / 512.0, 0.5)).r;
    float r = clamp(0.80 * t * 0.3333 * gain + 0.20 * scal, 0.0, 1.0);
    r = smoothstep(0.10, 0.85, r);
    return 0.04 + r * r;
}

// One mode slot: returns w * (A, dA/dx, dA/dy).
// g = generation index, fade = re-tune sweep 0..1, phB = phrase bias 0..1.
vec3 modeSlot(vec2 q, float g, float seed, float fade, float w, float phB){
    float mo = 1.0 + floor(hash12(vec2(g - 1.0, seed))        * 8.999);
    float no = 1.0 + floor(hash12(vec2(g - 1.0, seed + 37.0)) * 8.999);
    float mn = 1.0 + floor(hash12(vec2(g,       seed))        * 8.999);
    float nn = 1.0 + floor(hash12(vec2(g,       seed + 37.0)) * 8.999);
    // degenerate m==n with s=-1 cancels to zero: nudge n
    no += step(abs(no - mo), 0.5);
    nn += step(abs(nn - mn), 0.5);
    float so = sign(hash12(vec2(g - 1.0, seed + 71.0)) - 0.5);
    float sn = sign(hash12(vec2(g,       seed + 71.0)) - 0.5);
    // continuous sweep old->new = the audible "re-tune" frequency glide
    float m = mix(mo, mn, fade) * (1.0 + 0.10 * phB);
    float n = mix(no, nn, fade) * (1.0 + 0.10 * phB);
    float s = mix(so, sn, fade);
    float a = PI * m * q.x, b = PI * n * q.y;
    float c = PI * n * q.x, d = PI * m * q.y;
    float sa = sin(a), ca = cos(a), sb = sin(b), cb = cos(b);
    float sc = sin(c), cc = cos(c), sd = sin(d), cd = cos(d);
    return w * vec3(sa * sb + s * sc * sd,
                    PI * (m * ca * sb + s * n * cc * sd),
                    PI * (n * sa * cb + s * m * sc * cd));
}

void main(){
    float t = u_time;
    vec2 p = v_uv - 0.5;
    p.x *= u_resolution.x / u_resolution.y;

    // ---- plate mask: aspect-corrected rounded rectangle -------------------
    vec2 he = vec2(0.815, 0.462);          // plate half-extent
    float cr = 0.055;                      // corner radius
    vec2 db = abs(p) - he + cr;
    float dbox = length(max(db, 0.0)) + min(max(db.x, db.y), 0.0) - cr;
    float plate = smoothstep(0.006, -0.006, dbox);

    // plate-normalized coords 0..1
    vec2 q = p / (2.0 * he) + 0.5;

    // ---- audio: drive tension, weights, beat, phrase ----------------------
    // calibrated to the real analysis chain: u_energy ~0.0015 in music,
    // u_bass ~0.04, u_treble ~0.001, u_phrase ~0.012 (all near-zero in silence)
    float bassN = clamp(u_bass * 16.0, 0.0, 1.0);
    float midN  = clamp(u_mid * 300.0, 0.0, 1.0);
    float trebN = clamp(u_treble * 600.0, 0.0, 1.0);
    float drive = clamp(bassN * 0.75 + u_energy * 160.0, 0.0, 1.0);
    float phB   = clamp(u_phrase * 60.0 - 0.30, 0.0, 0.8);
    float sigma = (10.0 + 13.0 * drive + 2.5 * phB)
                * (1.0 - 0.20 * u_beat);           // kick defocuses the lace

    // 6 band taps ~{60,150,400,1000,2500,6000} Hz (bin = f/46.875), each
    // stabilized against its smoothed macro band
    float w0 = bandW(1.3,   9.0, bassN);
    float w1 = bandW(3.2,  22.0, bassN * 0.8);
    float w2 = bandW(8.5,  40.0, midN);
    float w3 = bandW(21.3, 90.0, midN * 0.8);
    float w4 = bandW(53.3, 250.0, trebN);
    float w5 = bandW(128.0, 420.0, trebN * 0.8);
    float wsum = w0 + w1 + w2 + w3 + w4 + w5;
    float wn = 1.0 / wsum;

    // ---- beat loft: per-grain-cell jitter of the evaluation point ---------
    vec2 cell = floor(p * 430.0);          // physical coords: square grains
    vec2 jit = (vec2(hash12(cell + 2.3), hash12(cell + 7.9)) - 0.5)
             * 0.016 * u_beat;
    vec2 qe = q + jit;

    // ---- superposed plate modes, staggered re-tune clocks ------------------
    // slots 4 & 5 share T=36 s: their joint re-tune is the hero event.
    vec3 F = vec3(0.0);
    float g, age;
    g = floor(t / 23.0); age = t - g * 23.0;
    F += modeSlot(qe, g, 11.0, smoothstep(0.0, 3.0, age), w0 * wn, phB);
    g = floor(t / 24.0); age = t - g * 24.0;
    F += modeSlot(qe, g, 23.0, smoothstep(0.0, 3.0, age), w1 * wn, phB);
    g = floor(t / 25.0); age = t - g * 25.0;
    F += modeSlot(qe, g, 41.0, smoothstep(0.0, 3.0, age), w2 * wn, phB);
    g = floor(t / 26.0); age = t - g * 26.0;
    F += modeSlot(qe, g, 59.0, smoothstep(0.0, 3.0, age), w3 * wn, phB);
    g = floor(t / 36.0); age = t - g * 36.0;
    F += modeSlot(qe, g, 73.0, smoothstep(0.0, 3.0, age), w4 * wn, phB);
    F += modeSlot(qe, g, 89.0, smoothstep(0.0, 3.0, age), w5 * wn, phB);

    // plate at rest relaxes toward a soft even dusting; music tightens the lace.
    // slow terms dominant so coverage is weather, never a strobe
    float ampDrive = clamp(smoothstep(0.10, 0.65, u_slowEnergy * 400.0) * 0.35
                         + drive * 0.70, 0.0, 1.0);
    F *= 0.40 + 0.60 * ampDrive;
    float A  = F.x;
    float aA = abs(A);

    // ---- sand density: sharp lace + wide soft skirts ----------------------
    float D  = exp(-sigma * aA);            // crest: sand piled on nodal lines
    float Dw = exp(-sigma * 0.4 * aA);      // skirt: grains spilling off piles
    float H  = D + 0.30 * Dw;               // pile height

    // analytic pile normal (no derivatives): dH = -(sD + .16 sDw) sign(A) gradA
    float slope = -(sigma * D + 0.16 * sigma * Dw) * sign(A);
    vec2  gH = slope * F.yz;
    vec3  N = normalize(vec3(-gH * 0.075, 1.0));

    // ---- grain field: 2 octaves + per-texel hash --------------------------
    // driven sand "boils": a scrolling grain octave blends in with drive
    float scb = mod(t * 1.7, 256.0);
    float g1 = vnoise(p * 150.0);
    float g1b = vnoise(p * 150.0 + vec2(scb * 3.7, -scb * 9.1));
    g1 = mix(g1, g1b, 0.55 * drive);
    float g2 = vnoise(p * 322.0 + 13.7);
    float grain = 0.6 * g1 + 0.4 * g2;
    float h3 = hash12(cell + 0.5);

    float cover = clamp(H * (0.55 + 0.90 * grain) * 1.30 - 0.27, 0.0, 1.0);
    cover = cover * cover * (3.0 - 2.0 * cover);

    // ---- lighting: warm key upper-left, AO on pile flanks -----------------
    vec3 L = normalize(vec3(-0.46, 0.56, 0.70));
    vec3 warm = vec3(1.06, 0.97, 0.84);
    float diff = 0.24 + 0.76 * clamp(dot(N, L), 0.0, 1.0);
    float ao = 1.0 - 0.60 * clamp(Dw - D, 0.0, 1.0);

    vec3 sandCol = vec3(0.84, 0.78, 0.66) * (0.74 + 0.30 * grain + 0.12 * h3);
    vec3 lit = sandCol * diff * ao * warm;
    lit += warm * 0.16 * D * diff;          // sunlit crest of the pile

    // sparkle: broad spec + hashed twinkling grains (treble sets density)
    vec3 hv = normalize(L + vec3(0.0, 0.0, 1.0));
    float spec = pow(clamp(dot(N, hv), 0.0, 1.0), 30.0);
    lit += warm * spec * 0.22;
    // silence: frozen sparse glints (zero delta); driven: churning twinkle
    float twS = hash12(cell + vec2(0.771, 7.0));
    float twD = hash12(cell + vec2(floor(t * 6.0) * 0.113, 7.0));
    float tw = mix(twS, twD, drive);
    float gth = 0.984 - 0.045 * trebN;
    float glint = step(gth, tw) * (0.45 + 0.55 * drive);
    lit += vec3(1.40, 1.34, 1.18) * glint;

    // ---- dark steel plate under the sand ----------------------------------
    float brush = vnoise(vec2(p.x * 7.0, p.y * 90.0));
    vec3 steel = vec3(0.075, 0.080, 0.092) * (0.90 + 0.20 * brush);
    steel *= 1.0 - 0.30 * Dw;                       // contact shadow of piles
    steel += vec3(0.05, 0.05, 0.055) *
             clamp(dot(normalize(vec3(-p, 0.9)), L), 0.0, 1.0); // soft sheen

    vec3 colIn = mix(steel, lit, cover);

    // ---- airborne dust on kicks: upward-scrolling glitter -----------------
    float scr = mod(t * 1.9, 256.0);
    float dn1 = vnoise(vec2(p.x * 46.0, p.y * 46.0 - scr * 24.2));
    float dn2 = vnoise(vec2(p.x * 11.0 + 31.0, p.y * 11.0 - scr * 7.6));
    float dust = dn1 * dn1 * dn2 * (u_beat * 0.4 + drive * 0.10)
               * (0.5 + 1.3 * h3 * h3);
    colIn += vec3(1.10, 1.02, 0.86) * dust;

    // ---- brushed-metal exterior + bevel rim (reuses the plate brush tap) --
    vec3 ext = vec3(0.040, 0.042, 0.048) * (0.75 + 0.50 * brush);
    float bev = smoothstep(0.020, 0.0, abs(dbox));
    ext += bev * vec3(0.16, 0.155, 0.145) *
           (0.55 + 0.45 * clamp(dot(normalize(p + 0.0001), vec2(-0.6, 0.75)), 0.0, 1.0));

    vec3 col = mix(ext, colIn, plate);

    // ---- grade: vignette, ACES-ish tonemap, in-scene grain ----------------
    col *= 1.0 - 0.20 * smoothstep(0.55, 1.15, length(p));
    col = (col * (2.51 * col + 0.03)) / (col * (2.43 * col + 0.59) + 0.14);
    float gr = hash12(gl_FragCoord.xy + vec2(fract(t * 0.613) * 61.0,
                                             fract(t * 0.377) * 37.0));
    col += (gr - 0.5) * (1.6 / 255.0);

    gl_FragColor = vec4(col, 1.0);
}
