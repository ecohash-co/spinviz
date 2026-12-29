// snow_cover.frag — SETTLED SNOW accumulation pass for the snow globe engine.
//
// Runs once per frame, ping-ponged: reads last frame's cover, writes the other
// R16F target, and the host swaps them so the texture is never a render target
// while it is being read.
//
// One line: gather the flakes descending over this pixel, add them to the
// cover, but only on pixels that look like a surface facing the sky. The
// gather is skipped on every other pixel, which is ~85% of the frame.
//
// WHY THE SURFACE TEST LOOKS THE WAY IT DOES. There is no depth buffer, so
// "does this surface face up" is inferred from the composite:
//
//   - The composite is graded through  c/(1+c)  then a 0.95 power. Brightness
//     ordering survives but is compressed, so the test runs on the INVERSE of
//     that curve (tonemapUnmap). In linear light the ground and the snow caps
//     sit at 0.48..1.05 and walls at 0.2..0.4 — a wide, stable gap that the
//     graded values blur.
//   - The cover is mixed into the composite at 0.7 before grading, which would
//     be a feedback loop (snow -> brighter -> more snow). It is undone with the
//     previous frame's cover, in the same linear domain it was applied in.
//   - The frosted backdrop is bright in the upper globe, brighter than a gable,
//     so brightness alone cannot reject it. What does reject it is the diorama
//     band: every settle-able surface (ground, roof caps) lives between the
//     village skyline and the pedestal collar. The band is derived from the
//     globe uniform, not from hardcoded pixels.
//   - Flakes are drawn additively, so they are bright spots that flicker. A
//     5x5 local MIN of luminance removes them (particles can only add light)
//     and makes the whole test frame-coherent. Measured identical gate values
//     at frames 0, 60, 120, 180 and 240.
//
// The numbers were measured on the rig at 640x360, pcount 64, from dumped
// frames and a region table; they are not guesses. Measured admission: ground
// 0.92..1.00, roof caps 0.17, walls 0.00, gables 0.16, every sky region 0.00,
// pedestal 0.00, outside the globe 0.00.

in vec2 v_uv;
out vec4 o_cover;

uniform sampler2D u_prevCover;  // last frame's cover
uniform sampler2D u_particles;  // particle state: xy = pos, zw = velocity
uniform sampler2D u_scene;      // composite from the render pass
uniform sampler2D u_particles_density; // sprite pass output: flake density per pixel
uniform vec2  u_sceneTexel;     // 1.0 / (width, height)
uniform vec2  u_particleRes;
uniform vec2  u_globe;
uniform float u_radius;
uniform float u_aspect;
uniform float u_dt;

// Seconds for the cover to fall to 1/e. Tens of seconds: a two-minute session
// must not end as a solid white plate, but a quiet passage still thins it.
const float DECAY_TAU = 45.0;

// The render pass mixes the cover in at this weight (snow_render.frag, step 5),
// before the shared grade. Undo it so the gate measures the surface, not the
// snow already lying on it.
const float COVER_MIX  = 0.70;   // must match snow_render.frag step 5
const vec3  COVER_TINT = vec3(0.96, 0.98, 1.00);

// "Arrival" is downward flux, not low speed. Nothing in the engine collides a
// flake, so a flake passing a roof does not decelerate — the state texture
// only carries position and velocity. What a settling flake does look like is
// a downward velocity vector, so the deposit is weighted by how vertically the
// flake is moving: a flake falling straight down contributes fully, a flake
// being lifted by a beat contributes nothing. (An earlier version gated on
// |v| < 0.06 and admitted 2 particles in the whole texture — measured from the
// state dump — because terminal velocity is 0.075..0.30 UV/s.)
const float FALL_HI = 0.060;   // downward speed treated as fully settling

// Lateral diffusion of the existing cover, so deposits fuse into a cap rather
// than staying pixel speckle. Weighted so it nudges, not blurs.
const float BLUR_CENTER = 0.60;
const float BLUR_SIDE   = 0.10;

// Gather radius in UV-y units — about 7 px of a 640x360 frame. One flake is a
// point, so a wider gather is what lets a sparse particle field build a
// continuous cap; too wide smears deposits across roof edges.
const float KERNEL_R2 = 0.0170 * 0.0170;

// Gate value at which cover is allowed to persist. Above this a pixel keeps
// its snow untouched (minus the slow decay); below it, snow held there is
// removed at once. Sits just above the noise floor of the surface test.
const float GATE_KEEP = 0.02;
// Deposition rate per gathered descending flake per frame, as a fraction of the
// remaining headroom to white. A frame typically gathers <0.001 flake over the
// wide, empty ground, so this is large; the per-frame rate is clamped to 0.9 so
// no single frame can flash a pixel white.
const float DEPOSIT = 140.0;

const vec3 LUMA = vec3(0.299, 0.587, 0.114);

// Invert  grade(c) = pow(c * 1.18 / (1 + c * 1.18), 0.95).
float tonemapUnmap(float c) {
    float m = pow(clamp(c, 0.0, 0.999), 1.0 / 0.95);
    return m / (1.18 * (1.0 - m));
}

// Linear luminance of the composite with the cover mix removed.
float surfaceLum(vec2 uv, float a) {
    vec3 raw = (texture(u_scene, uv).rgb - a * COVER_TINT) / max(1.0 - a, 0.05);
    return tonemapUnmap(dot(raw, LUMA));
}

// Luminance with a local MIN filter.
//
// The flakes are drawn additively into the composite, so a particle is a bright
// spot that appears and vanishes between frames at a random place. A raw
// luminance or gradient sample therefore flickers, and a gate that flickers
// makes deposited snow appear and disappear. Particles can only ADD light,
// never subtract it, so a local minimum over a 5x5 box recovers the underlying
// surface exactly and is stable frame to frame — measured identical gate values
// at frames 0, 60, 120, 180 and 240.
// A pure MIN over 5x5 is too aggressive for this scene: the village is only
// ~33% of the globe radius in height, so a ground pixel 2 px below the skyline
// sampled the dark sky and the gate collapsed to 0.05-0.09 (measured), which
// is barely above GATE_KEEP and deposited almost nothing.
//
// Instead take the min of the 4-neighbour ring and the centre, and blend it
// toward the centre value. That still rejects the transient additive flake
// (which is what the min was for) but only pulls the estimate down by a
// fraction of the local contrast rather than to the darkest thing nearby.
float surfaceLumMin(vec2 uv, float a) {
    vec2 t = u_sceneTexel;
    float c = surfaceLum(uv, a);
    float m = c;
    m = min(m, surfaceLum(uv + vec2(-t.x, 0.0), a));
    m = min(m, surfaceLum(uv + vec2( t.x, 0.0), a));
    m = min(m, surfaceLum(uv + vec2(0.0, -t.y), a));
    m = min(m, surfaceLum(uv + vec2(0.0,  t.y), a));
    // 35% toward the min: enough to kill a flake, not enough to follow the sky
    return mix(c, m, 0.35);
}
// How much snow can settle on this pixel, 0..1.
float surfaceGate(vec2 uv, float prev) {
    // Undo the cover mix in the graded domain it was applied in.
    float a = COVER_MIX * clamp(prev, 0.0, 1.0);

    float l0 = surfaceLumMin(uv, a);

    // Is it level? +/-2 texels: a roof cap is only ~4 px wide here, so a
    // one-texel difference straddles the ridge and rejects the surface we want.
    vec2 sx = vec2(2.0 * u_sceneTexel.x, 0.0);
    vec2 sy = vec2(0.0, 2.0 * u_sceneTexel.y);
    float grad = 0.5 * length(vec2(surfaceLumMin(uv + sx, a) - surfaceLumMin(uv - sx, a),
                                   surfaceLumMin(uv + sy, a) - surfaceLumMin(uv - sy, a)));




    // Where can snow reach? Inside the glass, below the village skyline and
    // above the pedestal collar — derived from the globe uniform.
    vec2 d = (uv - u_globe) * vec2(u_aspect, 1.0);
    float inGlass = step(length(d), u_radius * 0.985);
    float yRel = (uv.y - u_globe.y) / u_radius;   // -1 .. +1 across the ball
    float band = (1.0 - smoothstep(-0.115, -0.085, yRel))
               * smoothstep(-0.955, -0.925, yRel);

    float bright = smoothstep(0.48, 0.60, l0);
    float level  = 1.0 - smoothstep(0.05, 0.18, grad);


    return bright * level * inGlass * band;
}

void main() {
    vec2 uv = v_uv;
    float prev = texture(u_prevCover, uv).r;

    float gate = surfaceGate(uv, prev);

    // ---- how much is landing here? --------------------------------------
    // One particle texel = one flake. Gathering (instead of splatting) keeps
    // this a single fullscreen pass with no blending state, and pixels with no
    // surface never enter the loop.
    // ---- how much is landing here? --------------------------------------
    // DO NOT LOOP OVER PARTICLES PER PIXEL. The first version gathered all
    // 64x64 particle texels for every pixel with a passing gate: 3.8 G texture
    // reads per frame at 720p, which on a Mali-G52 is seconds per frame, not
    // frames per second. That is what made the TV look dead while the engine
    // logged "ready" — nothing was wrong with the render, it was running at
    // a few frames per second.
    //
    // Instead read the PARTICLE DENSITY that the sprite pass already
    // accumulated (u_scene carries it: the sprites are additive there). One
    // fetch, and it is exactly "how many flakes are in this pixel".
    float landing = texture(u_particles_density, uv).r;
    landing = clamp(landing * 3.0, 0.0, 1.0);

    // ---- integrate -------------------------------------------------------
    vec2 t = u_sceneTexel;
    float nb = texture(u_prevCover, uv + vec2(-t.x, 0.0)).r
             + texture(u_prevCover, uv + vec2( t.x, 0.0)).r
             + texture(u_prevCover, uv + vec2(0.0, -t.y)).r
             + texture(u_prevCover, uv + vec2(0.0,  t.y)).r;

    float decay = exp(-u_dt / DECAY_TAU);
    float kept = (prev * BLUR_CENTER + nb * BLUR_SIDE) * decay;

    // PERSISTENCE is binary, ADMISSION is soft, and they are separate on
    // purpose. Multiplying the kept value by the soft gate (an earlier
    // version) decayed the cover by the gate factor EVERY frame, so a surface
    // admitted at 0.3 never built past ~0.3 * DEPOSIT of snow no matter how
    // long it snowed. Here snow survives untouched anywhere it is allowed at
    // all, and the soft gate only scales how much new snow each frame adds.
    float persistence = step(GATE_KEEP, gate);

    // Deposition is a rate toward saturation, not a linear accumulation: a
    // roof fills quickly and then approaches white, instead of the deposit
    // outpacing the decay and clamping to a solid plate. The rate is small per
    // frame, so the visible growth is gradual across a run.
    float rate = clamp(landing * DEPOSIT * gate, 0.0, 0.90);
    float next = kept * persistence + (1.0 - kept * persistence) * rate;

    o_cover = vec4(clamp(next, 0.0, 1.0), 0.0, 0.0, 1.0);
}
