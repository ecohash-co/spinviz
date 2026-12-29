// curl.frag — scalar vorticity omega = dv.y/dx - dv.x/dy
// (central differences over the precomputed neighbor UVs).
in vec2 v_uv;
in vec2 v_l;
in vec2 v_r;
in vec2 v_t;
in vec2 v_b;
out vec4 o_color;

uniform sampler2D u_velocity;

void main()
{
    float yl = VEL_LOAD(u_velocity, v_l).y;
    float yr = VEL_LOAD(u_velocity, v_r).y;
    float xt = VEL_LOAD(u_velocity, v_t).x;
    float xb = VEL_LOAD(u_velocity, v_b).x;
    o_color = SCL_STORE(0.5 * ((yr - yl) - (xt - xb)));
}
