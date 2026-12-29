#version 300 es
precision highp float;

// snow_spawn.frag — particle INTEGRATION pass for the snow globe engine.
//
// One texel = one flake. RGBA16F carries:
//   rg = position (UV space, 0..1)
//   ba = velocity (UV/sec, small)
//
// This is the pass that fixes the defect Pipeline 1 could never fix: each flake
// keeps its OWN position and velocity across frames, so it can fall at its own
// rate, get pushed by a gust, and settle. In a stateless shader every flake's
// position was a pure function of time and its cell hash, which is why the
// field always rode one lattice scroll no matter how the phases were offset.
//
// The motion field is DIVERGENCE-FREE (curl of a stream function), so
// neighbouring flakes separate rather than translating together. That is the
// mathematical difference between "snow" and "a conveyor belt".

in vec2 v_uv;              // texel centre in the particle texture
out vec4 o_state;

uniform sampler2D u_state; // previous particle state
uniform float u_dt;
uniform float u_time;
uniform vec2  u_globe;     // globe centre in UV
uniform float u_radius;    // globe radius in UV (y units)
uniform float u_aspect;
uniform float u_energy;    // 0..1 music energy
uniform float u_beat;      // 0..1 decaying beat
uniform float u_seed;

const float TAU = 6.28318530718;

float hash21(vec2 p) {
    vec3 q = fract(vec3(p.xyx) * 0.1031);
    q += dot(q, q.yzx + 33.33);
    return fract((q.x + q.y) * q.z);
}

vec2 hash22(vec2 p) {
    vec3 q = fract(vec3(p.xyx) * vec3(0.1031, 0.1030, 0.0973));
    q += dot(q, q.yzx + 33.33);
    return fract((q.xx + q.yz) * q.zy);
}

// Stream function psi(x,y,t). The velocity is its curl:
//   v = ( dpsi/dy, -dpsi/dx )
// which is divergence-free BY CONSTRUCTION, so the flow never compresses
// flakes into a train.
float psi(vec2 p, float t) {
    return 0.060 * sin(p.x * 5.1 + t * 0.13)
         + 0.035 * sin(p.y * 4.3 - t * 0.09 + 1.7)
         + 0.020 * sin((p.x + p.y) * 7.7 + t * 0.21);
}

vec2 curlOfPsi(vec2 p, float t) {
    float e = 0.004;
    float dpdy = (psi(p + vec2(0.0, e), t) - psi(p - vec2(0.0, e), t)) / (2.0 * e);
    float dpdx = (psi(p + vec2(e, 0.0), t) - psi(p - vec2(e, 0.0), t)) / (2.0 * e);
    return vec2(dpdy, -dpdx);
}

bool insideGlobe(vec2 p) {
    vec2 d = (p - u_globe) * vec2(u_aspect, 1.0);
    return dot(d, d) < u_radius * u_radius;
}

// Spawn a flake somewhere in the upper part of the globe.
vec4 spawn(vec2 seedUV) {
    vec2 r = hash22(seedUV + vec2(u_seed));
    // uniform-ish disc sample in the top 70% of the ball
    vec2 off = vec2(r.x - 0.5, abs(r.y) * 0.7) * 2.0 * u_radius;
    off.x /= u_aspect;
    vec2 pos = u_globe + off;
    // each flake leaves with its own fall rate — this is the individual
    // history that a stateless shader could not express
    float rate = 0.030 + 0.055 * hash21(seedUV * 7.3 + u_seed);
    vec2 vel = vec2(0.0, -rate);
    return vec4(pos, vel);
}

void main() {
    vec4 s = texture(u_state, v_uv);
    vec2 pos = s.xy;
    vec2 vel = s.zw;

    // A freshly-allocated state texture reads as zero. Zero is a valid UV
    // coordinate in the corner of the globe, so an all-zero state would park a
    // cluster of flakes at one spot. Treat "never written" as "needs spawn":
    // the initial clear writes alpha 0, and a live flake always has vel.y < 0.
    bool needsSpawn = (s == vec4(0.0)) || (vel.y >= 0.0);

    if (needsSpawn) {
        o_state = spawn(v_uv);
        return;
    }

    // ---- integrate ------------------------------------------------------
    // Gravity is CONSTANT per flake (no audio in it), so it never teleports.
    // Music affects how much the gust field stirs and how much lift a beat
    // gives, both applied as forces over dt — an integral, not a phase.
    vec2 acc = vec2(0.0, -0.010);

    // divergence-free gust, scaled by energy: neighbours separate
    acc += curlOfPsi(pos * u_aspect, u_time) * (0.35 + 1.2 * u_energy);

    // per-flake drift, so no two flakes share a trajectory
    float h = hash21(floor(v_uv * 512.0) + u_seed);
    acc.x += 0.020 * sin(u_time * (0.25 + 0.5 * h) + h * TAU);

    // beat: a radial kick from the globe's centre — the "shake"
    vec2 dp = (pos - u_globe) * vec2(u_aspect, 1.0);
    float dl = max(length(dp), 1e-4);
    acc += (dp / dl) * u_beat * 0.55;
    acc.y += u_beat * 0.20;

    vel += acc * u_dt;
    // terminal velocity: snow does not accelerate forever
    vel = clamp(vel, vec2(-0.35, -0.30), vec2(0.35, 0.16));

    pos += vel * u_dt;

    // ---- recycle --------------------------------------------------------
    // Leaving the ball, or reaching the settled zone, respawns. Respawn is a
    // state transition, not a teleport of the whole field.
    bool below = pos.y < u_globe.y - u_radius * 0.92;
    if (!insideGlobe(pos) || below) {
        o_state = spawn(v_uv + fract(u_time * 0.37));
        return;
    }

    o_state = vec4(pos, vel);
}
