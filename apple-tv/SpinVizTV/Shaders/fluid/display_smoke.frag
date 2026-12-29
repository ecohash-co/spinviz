// display_smoke.frag — smoke material display variant (material contract:
// materials/smoke/, canonical display.frag untouched).
//
// Volumetric smoke read of the same dye field: dye luminance is smoke
// DENSITY, and the pass renders it as lit MASS rather than tinted noise.
//
//   1. Log-density height field. The shading normal comes from the gradient
//      of log(1+k*d), not of raw density and not of opacity. Raw density
//      amplifies the sim's advection noise into a curdled crust; opacity
//      (1-exp(-k*d)) fixes that but saturates, so any thick billow loses
//      ALL relief and renders as a featureless gray slab. The log keeps the
//      same dynamic-range compression while never flattening, so interiors
//      hold their structure no matter how much density piles up.
//   2. Single key light + 3-tap shadow march. Density is sampled along the
//      light direction and Beer-Lambert extinction attenuates the key, so
//      a billow shades the smoke behind it. This self-shadowing is what
//      separates "volume" from "gray carpet"; the march step comes from
//      the neighbor UVs the shared vert already provides, so the uniform
//      interface stays identical to display.frag (no host changes).
//   3. Real compositing. The smoke is alpha-composited OVER the never-black
//      deep field instead of added to it: thin wisps let the room show
//      through, thick smoke occludes it, and nothing can accumulate past
//      the lit albedo — the flood-to-white failure is structurally gone.
//   4. Embers are chroma-gated. Warm tint only exists where the conductor
//      fresh-injected dye on a beat pulse or burst; a scale-free saturation
//      measure (not an absolute channel difference) picks it out, so the
//      near-neutral body stays monochrome at every brightness and embers
//      cool back to gray as they advect and mix.
//
// Canonical display disciplines kept verbatim: bloom add, never-black deep
// field, vignette, ACES-ish tonemap, hash dither.
in vec2 v_uv;
in vec2 v_l;
in vec2 v_r;
in vec2 v_t;
in vec2 v_b;
out vec4 o_color;

uniform sampler2D u_dye;
uniform sampler2D u_bloom;
uniform float u_bloom_intensity;
uniform float u_base_glow;
uniform float u_vignette;
uniform float u_exposure;
uniform float u_dither;   // dither amplitude in 8-bit LSBs
uniform float u_time;
uniform vec3  u_glow_a;   // deep-field gradient endpoints (dark tints)
uniform vec3  u_glow_b;

// Extinction coefficient: density -> opacity. Tuned so a single walker
// pass is a translucent wisp and a beat billow is nearly opaque.
const float K_EXT   = 2.40;
const float K_SHADOW = 2.80;  // extinction along the light march
const float RELIEF   = 1.90;  // log-density gradient -> normal tilt

vec3 aces_approx(vec3 x)
{
    // Narkowicz's published ACES filmic fit (same as canonical display).
    return clamp((x * (2.51 * x + 0.03)) / (x * (2.43 * x + 0.59) + 0.14), 0.0, 1.0);
}

float density(vec2 uv)
{
    return dot(texture(u_dye, uv).rgb, vec3(0.3333333));
}

// Shading height field: log density. Compresses the dye's huge dynamic
// range without ever saturating, so relief survives inside thick billows.
float H(float dd)
{
    return log(1.0 + 3.2 * dd);
}

void main()
{
    vec3 c = texture(u_dye, v_uv).rgb;

    float d  = dot(c, vec3(0.3333333));
    float dl = density(v_l);
    float dr = density(v_r);
    float du = density(v_t);
    float db = density(v_b);

    // Beer-Lambert opacity — used for COMPOSITING only.
    float a = 1.0 - exp(-K_EXT * d);

    // Texel step recovered from the neighbor UVs the vertex shader already
    // computes (keeps the uniform interface identical to display.frag).
    vec2 texel = vec2(abs(v_r.x - v_l.x), abs(v_t.y - v_b.y)) * 0.5;

    // Shading height field is LOG density, not opacity. Opacity saturates:
    // once a region passes a ~= 1 its gradient is zero, so every thick
    // billow renders as a featureless gray slab — the exact noise-carpet
    // failure inverted. log(1+k*d) compresses the same enormous dynamic
    // range (which is what tames splat-rim aliasing) but never flattens, so
    // interiors keep their relief no matter how much density piles up.
    vec2 g1 = vec2(H(dl) - H(dr), H(db) - H(du));

    // Two-scale gradient: the 1-texel stencil alone aliases the steep rim of
    // a fresh splat into a radial comb; blending in a 3-texel stencil
    // low-passes the normal so buoyant fingers read as plume structure.
    vec2 g3 = vec2(
        H(density(v_uv - vec2(3.0 * texel.x, 0.0)))
      - H(density(v_uv + vec2(3.0 * texel.x, 0.0))),
        H(density(v_uv - vec2(0.0, 3.0 * texel.y)))
      - H(density(v_uv + vec2(0.0, 3.0 * texel.y)))
    ) * 0.3333333;
    vec2 g = mix(g1, g3, 0.12);

    vec3 n = normalize(vec3(g * RELIEF, 1.0));
    vec3 l = normalize(vec3(-0.52, 0.60, 0.61));   // one key, upper-left, front

    // Shadow march toward the light.
    vec2 ls = normalize(l.xy) * texel;
    float occ = density(v_uv + ls * 2.0) * 0.34
              + density(v_uv + ls * 5.0) * 0.27
              + density(v_uv + ls * 9.0) * 0.22
              + density(v_uv + ls * 15.0) * 0.17;
    float shadow = exp(-K_SHADOW * occ);

    // Wrapped diffuse: real smoke has no hard terminator — forward and
    // side scattering carry light well past the geometric edge.
    float key = clamp(dot(n, l) * 0.5 + 0.5, 0.0, 1.0);
    key = pow(key, 2.4) * shadow;

    // Ambient: a dim sky term from above, so shadowed smoke reads cool and
    // gray rather than dead black, and never loses its silhouette.
    float sky = clamp(n.y * 0.5 + 0.5, 0.0, 1.0);

    vec3 albedo   = vec3(0.80, 0.82, 0.87);   // cool neutral soot
    vec3 keyTint  = vec3(1.00, 0.97, 0.92);   // slightly warm key
    vec3 skyTint  = vec3(0.42, 0.48, 0.62);   // cool bounce

    vec3 lit = albedo * (keyTint * key * 1.35 + skyTint * sky * 0.17 + 0.018);

    // Forward scatter: thin smoke glows where the light passes through it.
    lit += keyTint * 0.22 * exp(-d * 1.9) * a;

    // Ember: scale-free saturation gate, so only genuinely warm fresh dye
    // lights up regardless of how bright the injection was.
    float mx  = max(c.r, max(c.g, c.b));
    float sat = (c.r - max(c.g, c.b)) / max(mx, 1e-4);
    float ember = smoothstep(0.16, 0.62, sat) * a;
    lit += vec3(1.00, 0.36, 0.09) * ember * 1.15;

    // Never-black deep field (canonical discipline; charcoal room tints
    // from the material's glow params).
    vec2 q = v_uv - 0.5;
    vec3 deep = mix(u_glow_a, u_glow_b, clamp(v_uv.y + 0.3 * q.x, 0.0, 1.0));
    vec3 bg = u_base_glow * deep * (1.2 - dot(q, q));

    // Composite the smoke OVER the room rather than adding to it.
    vec3 col = mix(bg, lit, a);

    col += texture(u_bloom, v_uv).rgb * u_bloom_intensity;

    col *= 1.0 - u_vignette * smoothstep(0.35, 1.1, length(q) * 1.35);

    col = aces_approx(col * u_exposure);
    col += (fluid_hash(gl_FragCoord.xy + fract(u_time)) - 0.5) * (u_dither / 255.0);
    o_color = vec4(col, 1.0);
}
