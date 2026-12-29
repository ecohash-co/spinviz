// bloom_prefilter.frag — soft-knee bright pass (the standard quadratic
// threshold curve from the published physically-based-bloom literature,
// e.g. Jimenez SIGGRAPH 2014 / Unity docs):
//   knee = threshold * knee_ratio
//   soft = clamp(br - threshold + knee, 0, 2*knee)^2 / (4*knee)
//   contribution = max(soft, br - threshold) / max(br, eps)
in vec2 v_uv;
out vec4 o_color;

uniform sampler2D u_source;
uniform float u_threshold;
uniform float u_knee; // knee ratio (params: bloom_knee)

void main()
{
    vec3 c = texture(u_source, v_uv).rgb;
    float br = max(c.r, max(c.g, c.b));
    float knee = u_threshold * u_knee;
    float soft = clamp(br - u_threshold + knee, 0.0, 2.0 * knee);
    soft = soft * soft / (4.0 * knee + 1e-4);
    float w = max(soft, br - u_threshold) / max(br, 1e-4);
    o_color = vec4(c * w, 1.0);
}
