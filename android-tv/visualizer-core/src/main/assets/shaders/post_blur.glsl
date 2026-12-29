precision highp float;
varying vec2 v_uv;
uniform sampler2D u_tex;
uniform vec2 u_texel;
uniform float u_spread;

void main() {
    vec2 o = u_texel * max(u_spread, 0.5);
    vec3 s = texture2D(u_tex, v_uv).rgb * 4.0;
    s += texture2D(u_tex, v_uv + vec2(-o.x, -o.y)).rgb;
    s += texture2D(u_tex, v_uv + vec2( o.x, -o.y)).rgb;
    s += texture2D(u_tex, v_uv + vec2(-o.x,  o.y)).rgb;
    s += texture2D(u_tex, v_uv + vec2( o.x,  o.y)).rgb;
    gl_FragColor = vec4(s * 0.125, 1.0);
}
