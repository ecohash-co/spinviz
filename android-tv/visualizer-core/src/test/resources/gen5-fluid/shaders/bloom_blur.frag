// bloom_blur.frag — separable 9-tap Gaussian using the published
// linear-sampling optimization (Rastergrid, "Efficient Gaussian blur with
// linear sampling"): 5 fetches stand in for 9 taps via the standard
// offsets 1.3846154 / 3.2307692 and weights 0.2270270 / 0.3162162 /
// 0.0702703. The host premultiplies the spread-ladder step into u_dir.
in vec2 v_uv;
out vec4 o_color;

uniform sampler2D u_source;
uniform vec2 u_dir; // blur direction in UV, already texel-and-ladder scaled

void main()
{
    vec2 o1 = u_dir * 1.3846153846;
    vec2 o2 = u_dir * 3.2307692308;
    vec3 c = texture(u_source, v_uv).rgb * 0.2270270270;
    c += (texture(u_source, v_uv + o1).rgb + texture(u_source, v_uv - o1).rgb) * 0.3162162162;
    c += (texture(u_source, v_uv + o2).rgb + texture(u_source, v_uv - o2).rgb) * 0.0702702703;
    o_color = vec4(c, 1.0);
}
