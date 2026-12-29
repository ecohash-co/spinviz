// ============================================================================
// silk_current.glsl — "Undertow"
//
// Intent: three translucent silk sheets adrift in a deep slow current, folds
// rolling at three parallax depths; a champagne sheen travels along each fold
// from one upper-right key light, with a cool blue fill in the troughs.
//
// Perf: ~14 octaves of 2D value noise per pixel (3 sheets × two fbm2 fields
// that serve as both cloth warp and sheet silhouette, + 1 background-haze
// octave + 1 shimmer octave). Fold normals are ANALYTIC (cos of the fold
// phase) so no extra height taps. Fixed 3-iteration composite loop,
// back-to-front, no raymarch. Audio modulates amplitudes only — never time
// rates. All trig args < ~1e4 rad over 24 h (fp32-safe).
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

void main(){
    vec2 p = v_uv - 0.5;
    p.x *= u_resolution.x / u_resolution.y;
    float t = u_time;

    // Audio: amplitude-only. Bass is the current's swell; energy breathes light.
    float swell   = 1.0 + 0.15 * (u_bass   - 0.5);
    float breathe = 1.0 + 0.10 * (u_energy - 0.5);

    // --- palette: midnight water, indigo silk, champagne key, cool fill
    vec3 deepC  = vec3(0.028, 0.043, 0.076);
    vec3 hazeC  = vec3(0.068, 0.098, 0.148);
    vec3 silkLo = vec3(0.104, 0.136, 0.228);
    vec3 silkHi = vec3(0.278, 0.342, 0.470);
    vec3 keyC   = vec3(0.972, 0.868, 0.698);
    vec3 fillC  = vec3(0.428, 0.558, 0.758);

    // ground: deep water, faintly lifted toward the key light
    float haze  = vnoise(p * 2.0 + vec2(t * 0.0080, -t * 0.0051));
    float gradv = clamp(0.5 + 0.42 * p.x + 0.30 * p.y, 0.0, 1.0);
    vec3 col = mix(deepC, hazeC, clamp(gradv * 0.70 + haze * 0.30, 0.0, 1.0));

    // compositional anchor: light pools upper-right of center
    float focus = 1.0 - smoothstep(0.18, 1.15, length(p - vec2(0.26, 0.13)));

    float sheenSum = 0.0;

    // three sheets, composited back-to-front (fixed constant-bound loop)
    for (int i = 0; i < 3; i++){
        float fi = float(i);
        float depth = 0.55 + 0.225 * fi;              // 0.55 far -> 1.0 near
        float sc = mix(2.25, 1.35, fi * 0.5);         // far sheets look finer

        // per-sheet fold axis, rotated so folds never align across layers
        float ang = 0.42 + fi * 0.53;
        vec2 dir = vec2(cos(ang), sin(ang));

        // parallax drift: near sheets ride the current faster
        vec2 pos = p * sc + vec2(7.1 * fi, -3.3 * fi)
                 + vec2(0.0170, -0.0078) * (t * (0.45 + 0.55 * depth));

        // cloth warp; wn doubles as the sheet's soft silhouette
        float wn  = fbm2(pos * 0.55 + vec2(2.7 * fi, t * 0.0107));
        float wn2 = fbm2(pos * 0.55 + vec2(-t * 0.0086, 5.1 + 3.1 * fi));
        vec2 warp = (vec2(wn, wn2) - 0.37) * (2.1 * swell);

        // folds with analytic slope — the cheap, exact normal
        float ph = dot(pos + warp, dir) * 5.5 + fi * 1.9;
        float slope = cos(ph);

        // traveling sheen: a soft band of light rolls along the folds
        // (periods ~47-70 s per layer, mutually incommensurate)
        float env = 0.5 + 0.5 * cos(ph * 0.23 - t * (0.0890 + 0.0233 * fi) + fi * 2.6);
        env = env * env * env;

        // soft-edged sheet silhouette (translucent panel, not a full screen)
        float mask = smoothstep(0.26, 0.54, wn) * (1.0 - smoothstep(0.76, 0.96, wn));

        // shade: lambert across the fold, champagne spec, cool backscatter
        vec3 sheet = mix(silkLo, silkHi, clamp(0.5 + 0.45 * slope, 0.0, 1.0));
        float spec = pow(clamp(slope, 0.0, 1.0), 6.0) * env * (0.55 + 0.45 * focus);
        sheet += keyC * spec * (0.50 + 0.22 * fi) * breathe * (1.0 + 0.10 * u_beat);
        sheet += fillC * pow(clamp(-slope, 0.0, 1.0), 4.0) * 0.10;
        sheet *= mix(0.72, 1.0, fi * 0.5);            // depth dimming

        float alpha = mask * (0.36 + 0.10 * fi);
        col = mix(col, sheet, alpha);
        sheenSum += spec * alpha;
    }

    // treble: micro-shimmer riding only where the sheen already lives
    float shim = vnoise(p * 46.0 + vec2(t * 0.13, 0.0)) - 0.5;
    col += keyC * shim * sheenSum * 0.16 * u_treble;

    // grade: vignette, x/(1+x) tonemap, shadow desaturation, grain
    col *= 1.0 - 0.24 * smoothstep(0.50, 1.15, length(p));
    col = col * 1.55;
    col = col / (1.0 + col);
    float lum = dot(col, vec3(0.299, 0.587, 0.114));
    col = mix(col, vec3(lum), 0.16 * (1.0 - smoothstep(0.0, 0.40, lum)));
    float g = hash12(gl_FragCoord.xy + vec2(fract(t * 0.613) * 61.0, fract(t * 0.377) * 37.0));
    col += (g - 0.5) * (1.0 / 128.0);

    gl_FragColor = vec4(col, 1.0);
}
