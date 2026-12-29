precision highp float;
varying vec2 v_uv;
uniform sampler2D u_scene;
uniform sampler2D u_bloom;
uniform sampler2D u_prev;
uniform float u_bloomAmount;
uniform float u_feedback;
uniform vec2 u_resolution;
uniform float u_time;

float hash12(vec2 p) {
    vec3 p3 = fract(vec3(p.x, p.y, p.x) * 0.1031);
    p3 += dot(p3, p3.yzx + 33.33);
    return fract((p3.x + p3.y) * p3.z);
}

void main() {
    vec3 scene = texture2D(u_scene, v_uv).rgb;
    vec3 bloom = texture2D(u_bloom, v_uv).rgb;
    vec3 prev = texture2D(u_prev, v_uv).rgb;
    vec3 col = scene + bloom * u_bloomAmount;
    col = mix(col, prev, clamp(u_feedback, 0.0, 0.4));
    float g = hash12(v_uv * u_resolution + vec2(mod(u_time * 61.0, 256.0), mod(u_time * 83.0, 256.0)));
    col += (g - 0.5) * (1.2 / 255.0);
    gl_FragColor = vec4(clamp(col, 0.0, 1.0), 1.0);
}
