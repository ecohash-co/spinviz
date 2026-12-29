// gradient.frag — projection step: subtract the pressure gradient so the
// velocity field ends the frame (approximately) divergence-free.
in vec2 v_uv;
in vec2 v_l;
in vec2 v_r;
in vec2 v_t;
in vec2 v_b;
out vec4 o_color;

uniform sampler2D u_pressure;
uniform sampler2D u_velocity;

void main()
{
    float pl = SCL_LOAD(u_pressure, v_l);
    float pr = SCL_LOAD(u_pressure, v_r);
    float pt = SCL_LOAD(u_pressure, v_t);
    float pb = SCL_LOAD(u_pressure, v_b);
    vec2 v = VEL_LOAD(u_velocity, v_uv);
    v -= vec2(pr - pl, pt - pb);
    o_color = VEL_STORE(v);
}
