// snow_sprite.vert — expand each particle to a screen-space quad.
//
// WHY THIS EXISTS. The first version accumulated particles inside the fragment
// shader with a 64x64 nested loop, twice (far + near) = 8192 texture reads per
// pixel, i.e. 7.55 G reads/frame at 720p. That cannot run on a Mali-G52.
// Here each particle is 6 vertices (two triangles) and the rasteriser only
// touches the pixels the quad covers.
//
// Per particle we fetch its state once with texelFetch (no filtering, exact):
//   xy = position in globe UV, zw = velocity in UV/s (zw.y < 0 = falling).
// Dead or not-yet-spawned particles are pushed outside clip space.
//
// No vertex attributes are used at all: the corner is derived from
// gl_VertexID, so there is no per-vertex buffer to upload.
uniform sampler2D u_state;
uniform vec2  u_particleRes;
uniform vec2  u_globe;
uniform float u_radius;
uniform float u_aspect;
uniform float u_layer;      // 0 = far (slow), 1 = near (fast)
uniform float u_sizeScale;

out vec2  v_local;          // -1..1 inside the quad
out float v_alpha;

// Corners of two triangles: (0,1,2) (2,1,3).
// NOTE: a `const vec2[6]` array constructor is NOT legal in GLSL ES 3.00 —
// building the corner with comparisons does compile, and costs nothing.
vec2 cornerOf(int i) {
    if (i == 0) return vec2(-1.0, -1.0);
    if (i == 1) return vec2( 1.0, -1.0);
    if (i == 2) return vec2(-1.0,  1.0);
    if (i == 3) return vec2(-1.0,  1.0);
    if (i == 4) return vec2( 1.0, -1.0);
    return vec2(1.0, 1.0);
}

void main() {
    int pid    = gl_VertexID / 6;
    int corner = gl_VertexID - pid * 6;

    int px = int(u_particleRes.x);
    ivec2 texel = ivec2(pid % px, pid / px);
    vec4 st = texelFetch(u_state, texel, 0);

    float speed = -st.w;                 // positive when falling
    bool alive  = (st.w != 0.0) && (speed > 0.0);
    bool wanted = (u_layer < 0.5) ? (speed <= 0.045) : (speed > 0.045);

    if (!alive || !wanted) {
        gl_Position = vec4(2.0, 2.0, 0.0, 1.0);   // discarded by clipping
        v_local = vec2(0.0);
        v_alpha = 0.0;
        return;
    }

    vec2 c = cornerOf(corner);
    v_local = c;

    // radius grows with fall speed so nearer flakes read larger
    float rad = (0.0016 + 0.0022 * clamp(speed * 14.0, 0.0, 1.0)) * u_sizeScale;

    vec2 uv   = st.xy + vec2(c.x / u_aspect, c.y) * rad;
    vec2 clip = uv * 2.0 - 1.0;
    gl_Position = vec4(clip, 0.0, 1.0);

    v_alpha = (u_layer < 0.5) ? 0.55 : 0.95;
}
