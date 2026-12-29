// divergence.frag — div(v) = 0.5 * (R - L + T - B), central differences.
// Frame edges act as free-slip solid walls: the normal component of the
// out-of-bounds neighbor reflects the center sample (GPU Gems ch. 38
// boundary treatment folded into the interior pass).
in vec2 v_uv;
in vec2 v_l;
in vec2 v_r;
in vec2 v_t;
in vec2 v_b;
out vec4 o_color;

uniform sampler2D u_velocity;

void main()
{
    vec2 c = VEL_LOAD(u_velocity, v_uv);
    float xl = VEL_LOAD(u_velocity, v_l).x;
    float xr = VEL_LOAD(u_velocity, v_r).x;
    float yt = VEL_LOAD(u_velocity, v_t).y;
    float yb = VEL_LOAD(u_velocity, v_b).y;

    if (v_l.x < 0.0) { xl = -c.x; }
    if (v_r.x > 1.0) { xr = -c.x; }
    if (v_t.y > 1.0) { yt = -c.y; }
    if (v_b.y < 0.0) { yb = -c.y; }

    o_color = SCL_STORE(0.5 * (xr - xl + yt - yb));
}
