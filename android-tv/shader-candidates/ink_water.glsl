// ============================================================================
// ink_water.glsl — "Sumi"
//
// Intent: a single indigo-black pigment billowing into still water over warm
// paper-white — dense cores, granulated washes, sepia bleed halos, pigment
// pooling dark at the wash edges. Calligraphic, slow, breathing.
//
// Perf: ~12 octaves of 2D value noise per pixel (2×fbm3 advection warp,
// fbm4 ink body, 1 granulation octave, 1 paper-fiber octave). No raymarch,
// no branches. Time terms stay < ~2e3 noise-units / rad over 24 h.
// Audio modulates AMPLITUDES only, never time rates — phase stays continuous.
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

float fbm3(vec2 p){
    float s = 0.0;
    float a = 0.5;
    for (int i = 0; i < 3; i++){
        s += a * vnoise(p);
        p = ROT * p * 2.03 + vec2(11.7, 7.3);
        a *= 0.5;
    }
    return s;
}

float fbm4(vec2 p){
    float s = 0.0;
    float a = 0.5;
    for (int i = 0; i < 4; i++){
        s += a * vnoise(p);
        p = ROT * p * 2.07 + vec2(3.1, 9.2);
        a *= 0.5;
    }
    return s;
}

void main(){
    vec2 p = v_uv - 0.5;
    p.x *= u_resolution.x / u_resolution.y;
    float t = u_time;

    // Audio: felt, not seen. Amplitude-only modulation.
    float breathe = 1.0 + 0.10 * (u_energy - 0.5);  // whole wash breathes +/-5%
    float swell   = 1.0 + 0.15 * (u_bass   - 0.5);  // bass drives the billow

    // --- advection field: warp of position, evolving on incommensurate rates.
    // This is what makes the ink BILLOW rather than slide.
    vec2 q;
    q.x = fbm3(p * 1.3 + vec2( t * 0.0163, 4.80 + t * 0.0059));
    q.y = fbm3(p * 1.3 + vec2(-t * 0.0127, 1.70 - t * 0.0091));
    vec2 warp = (q - 0.44) * (1.35 * swell);

    // --- compositional anchor: plume source drifting in the upper-left third
    vec2 anchor = vec2(-0.24 + 0.030 * sin(t * 0.0230),
                        0.10 + 0.045 * sin(t * 0.0171 + 1.7));
    vec2 rp = p - anchor;
    float radial = length(rp * vec2(1.0, 0.74));
    float plume  = 1.0 - smoothstep(0.12, 0.92 + 0.05 * (u_mid - 0.5), radial);

    // --- ink body: domain-warped fBm, sinking very slowly
    float body = fbm4((p + warp) * 2.1 + vec2(0.0, t * 0.0083));
    float D = body * plume * 1.62 * breathe;

    // pigment granulation in the mid washes; treble lends it a dry shimmer
    float gr = vnoise((p + warp) * 26.0);
    D *= 1.0 + (gr - 0.5) * smoothstep(0.25, 0.60, D) * (0.20 + 0.10 * u_treble);

    // beat: the dense cores settle a touch darker — never a flash
    D += 0.05 * u_beat * smoothstep(0.60, 0.95, D);

    // --- density → layered wash (back-to-front dilutions of ONE pigment)
    float bloom = smoothstep(0.16, 0.52, D);   // water-stain halo
    float wash  = smoothstep(0.40, 0.76, D);   // pale dilution
    float bodyL = smoothstep(0.60, 0.94, D);   // mid wash
    float core  = smoothstep(0.80, 1.14, D);   // dense pigment
    float rim   = bodyL * (1.0 - bodyL) * 4.0; // pigment pooling at wash edges

    // --- palette: warm paper + indigo-black pigment and its dilutions
    vec3 paper = vec3(0.936, 0.918, 0.878);
    vec3 bleed = vec3(0.852, 0.816, 0.748);
    vec3 washC = vec3(0.612, 0.658, 0.720);
    vec3 midC  = vec3(0.298, 0.356, 0.458);
    vec3 inkC  = vec3(0.060, 0.076, 0.126);

    float fiber = vnoise(p * 90.0 + vec2(3.7, 8.1));
    vec3 col = paper * (0.985 + 0.030 * (fiber - 0.5));
    col = mix(col, bleed, bloom * 0.55);
    col = mix(col, washC, wash);
    col = mix(col, midC,  bodyL);
    col = mix(col, inkC * 0.72, rim * 0.35 * wash);
    col = mix(col, inkC,  core);

    // --- grade: faint vignette, shadow desaturation, gentle s-curve, grain
    col *= 1.0 - 0.08 * smoothstep(0.55, 1.10, length(p));
    float lum = dot(col, vec3(0.299, 0.587, 0.114));
    col = mix(col, vec3(lum), 0.14 * (1.0 - lum));
    col = mix(col, col * col * (3.0 - 2.0 * col), 0.18);
    float g = hash12(gl_FragCoord.xy + vec2(fract(t * 0.613) * 61.0, fract(t * 0.377) * 37.0));
    col += (g - 0.5) * (1.0 / 128.0);

    gl_FragColor = vec4(col, 1.0);
}
