precision highp float;

// glsl_gate smoke-test shader: exercises every contract uniform.
// Left third = bass tint, middle = fft ribbon, right = waveform; beat
// flashes a corner block; base gradient proves v_uv orientation.

varying vec2 v_uv;
uniform float u_time;
uniform float u_bass;
uniform float u_mid;
uniform float u_treble;
uniform float u_energy;
uniform float u_beat;
uniform float u_tempo;
uniform float u_slowEnergy;
uniform float u_phrase;
uniform vec2 u_resolution;
uniform sampler2D u_fft;
uniform sampler2D u_waveform;

void main() {
    vec3 col = vec3(0.08 + 0.10 * v_uv.x, 0.06 + 0.10 * v_uv.y,
                    0.12 + 0.05 * sin(u_time * 0.5));

    // audio bands as vertical thirds
    if (v_uv.x < 0.3333) {
        col += vec3(u_bass, u_mid * 0.4, u_slowEnergy * 0.5);
    } else if (v_uv.x < 0.6667) {
        float s = texture2D(u_fft, vec2((v_uv.x - 0.3333) * 3.0, 0.5)).r;
        s = pow(min(s * 4.0, 1.0), 1.4);
        col += vec3(s, s * 0.6, u_phrase) * step(v_uv.y, s + 0.05);
    } else {
        float w = texture2D(u_waveform, vec2((v_uv.x - 0.6667) * 3.0, 0.5)).r;
        float d = abs(v_uv.y - w);
        col += vec3(0.2, 0.9, 0.7) * smoothstep(0.03, 0.0, d);
    }

    // beat flash block (top-left) + energy strip (bottom)
    if (v_uv.x < 0.12 && v_uv.y > 0.88) col += vec3(u_beat);
    if (v_uv.y < 0.04) col += vec3(u_energy, u_energy, u_treble);

    gl_FragColor = vec4(col, 1.0);
}
