// splat.frag — Gaussian add-splat, used for both velocity and dye injection.
// One draw per SplatCommand per field. u_is_velocity selects the packed
// velocity path (rung-3 safe); dye is clamped to u_dye_max for bloom
// headroom without blowout (design §2.1 NaN/HDR firewall).
//
// Material hook (backward-compatible, added for the marble material):
// u_dye_clamp_hue selects HOW the dye ceiling is applied. 0 (the canonical
// Aurora value, and the GLSL uniform default) is the original per-channel
// min() — accumulating dye drifts toward white at the ceiling, which reads
// as luminous gas. 1 rescales the color so the brightest channel sits at
// u_dye_max — paint saturates to a FLAT SOLID COLOR instead of white,
// which is what an opaque poured acrylic does.
in vec2 v_uv;
out vec4 o_color;

uniform sampler2D u_base;   // field being splatted into (read side)
uniform vec2  u_center;     // splat center, UV
uniform vec3  u_value;      // velocity in .xy (cells/s), or dye RGB
uniform float u_radius;     // Gaussian denominator, aspect-corrected UV^2
uniform float u_aspect;     // target width / height
uniform float u_dye_max;    // dye ceiling (ignored for velocity)
uniform float u_is_velocity;
uniform float u_dye_clamp_hue; // 0 = per-channel min (Aurora), 1 = hue-preserving

void main()
{
    vec2 d = v_uv - u_center;
    d.x *= u_aspect;
    float g = exp(-dot(d, d) / u_radius);
    if (u_is_velocity > 0.5) {
        vec2 v = VEL_LOAD(u_base, v_uv) + g * u_value.xy;
        o_color = VEL_STORE(v);
    } else {
        vec3 c = texture(u_base, v_uv).rgb + g * u_value;
        if (u_dye_clamp_hue > 0.5) {
            // Hue-preserving ceiling: scale the whole triple so its
            // brightest channel lands on u_dye_max. Below the ceiling this
            // is the identity, so it only bites where paint piles up — and
            // there it holds the pigment's hue instead of washing to white.
            float m = max(max(c.r, c.g), c.b);
            c *= min(1.0, u_dye_max / max(m, 1e-5));
        } else {
            c = min(c, vec3(u_dye_max)); // Aurora: per-channel min
        }
        o_color = vec4(c, 1.0);
    }
}
