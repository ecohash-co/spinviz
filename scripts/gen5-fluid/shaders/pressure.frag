// pressure.frag — one Jacobi iteration of the pressure Poisson solve:
//     p' = (L + R + T + B - div) / 4          (GPU Gems ch. 38)
// The design's "pressure ×pressure_decay clear" pass is folded in here:
// the host sets u_prev_scale = pressure_decay on the FIRST iteration of a
// frame (scaling the carried-over pressure exactly as a clear pass would)
// and 1.0 on every subsequent iteration. Identical math, one fewer draw.
in vec2 v_uv;
in vec2 v_l;
in vec2 v_r;
in vec2 v_t;
in vec2 v_b;
out vec4 o_color;

uniform sampler2D u_pressure;
uniform sampler2D u_divergence;
uniform float u_prev_scale;

void main()
{
    float pl = SCL_LOAD(u_pressure, v_l) * u_prev_scale;
    float pr = SCL_LOAD(u_pressure, v_r) * u_prev_scale;
    float pt = SCL_LOAD(u_pressure, v_t) * u_prev_scale;
    float pb = SCL_LOAD(u_pressure, v_b) * u_prev_scale;
    float dv = SCL_LOAD(u_divergence, v_uv);
    o_color = SCL_STORE((pl + pr + pt + pb - dv) * 0.25);
}
