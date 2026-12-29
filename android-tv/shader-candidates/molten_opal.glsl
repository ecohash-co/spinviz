// ============================================================================
// molten_opal.glsl — "Opaline"
//
// Intent: liquid black glass slowly kneading itself; thin-film interference
// bands (teal → violet → rose, an ANALOGOUS cos-ramp, not a rainbow) ride the
// slopes of the relief, with a faint play-of-color burning far beneath the
// surface and treble-lit micro sparkle on the skin.
//
// Perf: ~14 octaves of 2D value noise per pixel — the heaviest of the set:
// fbm2×2 shared warp, fbm3 height sampled 3× for finite-difference normals
// (no derivative extensions), 1 sparkle octave; the deep-fire layer reuses
// the warp field for free. No raymarch, no branches. If a target device
// struggles, drop the sparkle octave first. Audio modulates gains/amplitudes
// only — never time rates. All time terms < ~1.5e4 rad over 24 h (fp32-safe).
// ============================================================================
precision highp float;
varying vec2 v_uv;
uniform float u_time; uniform float u_bass; uniform float u_mid; uniform float u_treble;
uniform float u_energy; uniform float u_beat; uniform float u_tempo;
uniform vec2 u_resolution; uniform sampler2D u_fft; uniform sampler2D u_waveform;

float hash12(vec2 p){
    vec3 p3 = fract(vec3(p.x, p.y, p.x) * 0.1031);
    p3 += dot(p3, vec3(p3.y, p3.z, p3.x) + 33.33);
    return fract((p3.x + p3.y) * p3.z);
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

const mat2 ROT = mat2(0.80, 0.60, -0.60, 0.80);

float fbm2(vec2 p){
    float s = 0.0;
    float a = 0.5;
    for (int i = 0; i < 2; i++){
        s += a * vnoise(p);
        p = ROT * p * 2.03 + vec2(11.7, 7.3);
        a *= 0.5;
    }
    return s;
}

float fbm3(vec2 p){
    float s = 0.0;
    float a = 0.5;
    for (int i = 0; i < 3; i++){
        s += a * vnoise(p);
        p = ROT * p * 2.07 + vec2(3.1, 9.2);
        a *= 0.5;
    }
    return s;
}

// Height of the glass skin. `warp` is computed ONCE in main and frozen for
// all three taps so the finite-difference normal stays coherent.
float surfH(vec2 p, vec2 warp, float t){
    return fbm3(p * 1.9 + warp + vec2(t * 0.0109, -t * 0.0083));
}

void main(){
    vec2 p = v_uv - 0.5;
    p.x *= u_resolution.x / u_resolution.y;
    float t = u_time;

    // Audio: amplitude-only. Bass kneads the surface, beat is a sheen breath.
    float swell   = 1.0 + 0.15 * (u_bass   - 0.5);
    float breathe = 1.0 + 0.10 * (u_energy - 0.5);
    float sheenG  = breathe * (1.0 + 0.10 * u_beat);

    vec2 sp = p * 1.5 + vec2(0.35, -0.10);

    // shared warp — the slow kneading (incommensurate rates, no loop < 2 min)
    vec2 w;
    w.x = fbm2(sp * 0.9 + vec2( t * 0.0157, 2.30));
    w.y = fbm2(sp * 0.9 + vec2(-1.70, t * 0.0121));
    vec2 warp = (w - 0.37) * (1.60 * swell);

    // height + finite-difference normal from our own noise fn
    float e  = 0.035;
    float h  = surfH(sp, warp, t);
    float hx = surfH(sp + vec2(e, 0.0), warp, t);
    float hy = surfH(sp + vec2(0.0, e), warp, t);
    vec3 n = normalize(vec3((h - hx) / e, (h - hy) / e, 1.55));

    // one implied key light, upper-left; camera straight on
    vec3 L = normalize(vec3(-0.42, 0.50, 0.62));
    vec3 H = normalize(L + vec3(0.0, 0.0, 1.0));
    float diff = clamp(dot(n, L), 0.0, 1.0);
    float spec = pow(clamp(dot(n, H), 0.0, 1.0), 40.0);
    float fres = pow(1.0 - clamp(n.z, 0.0, 1.0), 2.5);

    // thin film: thickness follows the relief; hue drifts imperceptibly.
    // u_mid nudges the film thinner/thicker by a whisker (additive, bounded).
    float thick = h * 2.6 + fres * 1.2 + t * 0.0110 + 0.06 * u_mid;
    vec3 iri = 0.5 + 0.5 * cos(6.28318 * thick + vec3(0.0, 0.85, 1.70));
    iri = iri * vec3(0.55, 0.62, 0.80) + vec3(0.10, 0.06, 0.12);

    // depth layer 1/3: deep fire — slower parallax, reuses the warp field
    float deepv = (w.x + w.y) * 0.68;
    vec3 fire = 0.5 + 0.5 * cos(6.28318 * (deepv * 1.4 + 0.35 + t * 0.0067)
                                + vec3(0.0, 0.85, 1.70));
    fire *= vec3(0.42, 0.38, 0.58);

    // depth layer 3/3: micro sparkle on the skin, alive only when the treble is
    float spk = vnoise(sp * 34.0 + vec2(0.0, t * 0.10));
    float sparkle = smoothstep(0.80, 0.96, spk) * u_treble;

    // compositional anchor: the light pools left of center
    float focus = 1.0 - smoothstep(0.15, 1.20, length(p - vec2(-0.22, 0.12)));
    float band = (fres * 0.85 + spec * 0.60) * (0.55 + 0.45 * focus);

    // composite: charcoal-plum base, inner fire, film bands, hot highlight core
    vec3 base = vec3(0.043, 0.038, 0.058);
    vec3 dcol = vec3(0.118, 0.104, 0.148);
    vec3 col = base + dcol * diff * 0.85;
    col += fire * smoothstep(0.40, 0.85, deepv) * 0.16 * (1.0 - fres);
    col += iri * band * 0.75 * sheenG;
    col += vec3(1.0, 0.93, 0.82) * spec * spec * 0.35 * sheenG;
    col += iri * sparkle * 0.12;

    // grade: vignette, x/(1+x) tonemap, shadow desaturation, grain
    col *= 1.0 - 0.26 * smoothstep(0.45, 1.15, length(p));
    col = col * 1.60;
    col = col / (1.0 + col);
    float lum = dot(col, vec3(0.299, 0.587, 0.114));
    col = mix(col, vec3(lum), 0.18 * (1.0 - smoothstep(0.0, 0.45, lum)));
    float g = hash12(gl_FragCoord.xy + vec2(fract(t * 0.613) * 61.0, fract(t * 0.377) * 37.0));
    col += (g - 0.5) * (1.0 / 128.0);

    gl_FragColor = vec4(col, 1.0);
}
