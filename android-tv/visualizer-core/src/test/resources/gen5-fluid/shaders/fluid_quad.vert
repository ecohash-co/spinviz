// fluid_quad.vert — shared fullscreen quad for every fluid pass.
// Precomputes the four axis neighbor UVs from u_texel so the
// finite-difference passes (curl/vorticity/divergence/pressure/gradient
// and the display relief) do zero per-fragment UV math (GPU Gems ch. 38).
layout(location = 0) in vec2 a_position;

out vec2 v_uv;
out vec2 v_l;
out vec2 v_r;
out vec2 v_t;
out vec2 v_b;

uniform vec2 u_texel; // 1 / target-grid size (set per pass by the host)

void main()
{
    v_uv = a_position * 0.5 + 0.5;
    v_l  = v_uv - vec2(u_texel.x, 0.0);
    v_r  = v_uv + vec2(u_texel.x, 0.0);
    v_t  = v_uv + vec2(0.0, u_texel.y);
    v_b  = v_uv - vec2(0.0, u_texel.y);
    gl_Position = vec4(a_position, 0.0, 1.0);
}
