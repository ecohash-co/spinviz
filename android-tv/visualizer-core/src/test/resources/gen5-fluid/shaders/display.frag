// display.frag — final composite to the drawable:
//   dye  ->  pseudo-normal relief light (diffuse + spec from the dye
//   luminance gradient)  +  bloom * intensity  +  base-glow deep-field
//   (never-black floor)  ->  vignette  ->  ACES-ish tonemap  ->  hash dither.
// The host sets u_texel to the DYE grid texel so the relief normals read
// dye-resolution structure regardless of drawable size.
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
uniform float u_dither;   // dither amplitude in 8-bit LSBs (params: 1.6)
uniform float u_time;
uniform vec3  u_glow_a;   // deep-field gradient endpoints (dark tints)
uniform vec3  u_glow_b;

vec3 aces_approx(vec3 x)
{
    // Narkowicz's published ACES filmic fit.
    return clamp((x * (2.51 * x + 0.03)) / (x * (2.43 * x + 0.59) + 0.14), 0.0, 1.0);
}

void main()
{
    vec3 c = texture(u_dye, v_uv).rgb;

    // Relief lighting: treat dye brightness as a height field.
    float hl = dot(texture(u_dye, v_l).rgb, vec3(0.3333));
    float hr = dot(texture(u_dye, v_r).rgb, vec3(0.3333));
    float ht = dot(texture(u_dye, v_t).rgb, vec3(0.3333));
    float hb = dot(texture(u_dye, v_b).rgb, vec3(0.3333));
    vec3 n = normalize(vec3(hr - hl, ht - hb, 0.25));
    vec3 l = normalize(vec3(-0.4, 0.6, 0.8));
    float diffuse = 0.75 + 0.25 * clamp(dot(n, l), 0.0, 1.0);
    float spec = pow(max(dot(reflect(-l, n), vec3(0.0, 0.0, 1.0)), 0.0), 32.0)
               * 0.25 * min(dot(c, vec3(1.0)), 1.0);
    c = c * diffuse + spec;

    c += texture(u_bloom, v_uv).rgb * u_bloom_intensity;

    // Never-black deep field: a faint two-tone gradient with a soft center lift.
    vec2 q = v_uv - 0.5;
    vec3 deep = mix(u_glow_a, u_glow_b, clamp(v_uv.y + 0.3 * q.x, 0.0, 1.0));
    c += u_base_glow * deep * (1.2 - dot(q, q));

    c *= 1.0 - u_vignette * smoothstep(0.35, 1.1, length(q) * 1.35);

    c = aces_approx(c * u_exposure);
    c += (fluid_hash(gl_FragCoord.xy + fract(u_time)) - 0.5) * (u_dither / 255.0);
    o_color = vec4(c, 1.0);
}
