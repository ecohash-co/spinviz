precision highp float;
varying vec2 v_uv;
uniform sampler2D u_tex;
uniform float u_threshold;

void main() {
    vec3 c = texture2D(u_tex, v_uv).rgb;
    float l = dot(c, vec3(0.2126, 0.7152, 0.0722));
    float m = smoothstep(u_threshold, u_threshold + 0.28, l);
    gl_FragColor = vec4(c * m, 1.0);
}
