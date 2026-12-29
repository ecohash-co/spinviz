precision highp float;

// stimulus/probe/uniform_timeline.glsl — audio-uniform meter probe.
//
// NOT a scene. Emits ONE uniform as a flat full-screen grey (value 0..1 ->
// luma 0..255), so glsl_gate's per-frame `lum` column (Rec.709 mean luma)
// encodes the uniform. The 8-bit luma grid (1/255 = 0.0039) is too coarse
// for the small analyser outputs (u_mid/u_treble are ~0.004-0.015), so the
// probe encodes sqrt(clamp(v)) -> luma/255, decoded as v = (lum/255)^2
// (resolution ~0.004 at v=0.004; (lum/255)^2). Pick the channel with
// PROBE_CHANNEL (default 0):
//   0 u_bass   1 u_mid   2 u_treble   3 u_energy
//   4 u_beat   5 u_slowEnergy   6 u_phrase   7 u_fft (64-bin texture mean)
//
// run_stimulus_matrix.sh generates probe/u<ch>.glsl by substituting
// PROBE_CHANNEL and runs one glsl_gate invocation per channel per WAV.
// analyze_stimulus.py reads the resulting per-channel timestamps as the
// actual uniform timeline that drove the scene.

#ifndef PROBE_CHANNEL
#define PROBE_CHANNEL 0
#endif

varying vec2 v_uv;
uniform float u_time;
uniform float u_bass;
uniform float u_mid;
uniform float u_treble;
uniform float u_energy;
uniform float u_beat;
uniform float u_slowEnergy;
uniform float u_phrase;
uniform sampler2D u_fft;

void main() {
    float v = u_bass;
#if PROBE_CHANNEL == 1
    v = u_mid;
#elif PROBE_CHANNEL == 2
    v = u_treble;
#elif PROBE_CHANNEL == 3
    v = u_energy;
#elif PROBE_CHANNEL == 4
    v = u_beat;
#elif PROBE_CHANNEL == 5
    v = u_slowEnergy;
#elif PROBE_CHANNEL == 6
    v = u_phrase;
#elif PROBE_CHANNEL == 7
    v = 0.0;
    for (int i = 0; i < 64; i++) {
        v += texture2D(u_fft, vec2((float(i) + 0.5) / 64.0, 0.5)).r;
    }
    v /= 64.0;
#endif
    v = sqrt(clamp(v, 0.0, 1.0));
    gl_FragColor = vec4(vec3(v), 1.0);
}
