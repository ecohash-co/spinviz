// snow_sprite.frag — the per-sprite fragment: a soft analytic disc.
precision highp float;
in vec2  v_local;
in float v_alpha;
out vec4 o_color;

void main() {
    float r2 = dot(v_local, v_local);
    if (r2 > 1.0) discard;
    // gaussian-ish falloff; 1 at centre, 0 at the rim
    float a = exp(-r2 * 3.2) * v_alpha;
    o_color = vec4(vec3(1.0, 1.0, 1.0) * a, a);
}
