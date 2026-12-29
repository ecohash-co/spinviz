// advect.frag — semi-Lagrangian back-trace (Stam, "Stable Fluids" 1999):
// sample the source field at x - dt*v(x), then apply the standard
// dissipation decay 1/(1 + k*dt). Used twice per frame: velocity through
// itself (k = vel_dissipation), then dye through velocity (k = dye_dissipation).
in vec2 v_uv;
out vec4 o_color;

uniform sampler2D u_velocity;
uniform sampler2D u_source;
uniform vec2  u_vel_texel;   // 1 / velocity-grid size
uniform float u_dt;
uniform float u_dissipation;
uniform float u_is_velocity;

void main()
{
    vec2 back = v_uv - u_dt * VEL_LOAD(u_velocity, v_uv) * u_vel_texel;
    float k = 1.0 / (1.0 + u_dissipation * u_dt);
    if (u_is_velocity > 0.5) {
        o_color = VEL_STORE(VEL_LOAD(u_source, back) * k);
    } else {
        o_color = vec4(texture(u_source, back).rgb * k, 1.0);
    }
}
