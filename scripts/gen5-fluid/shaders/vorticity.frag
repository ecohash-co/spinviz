// vorticity.frag — vorticity confinement (Fedkiw/Stam/Jensen 2001).
// N = normalize(grad |omega|);  force = eps * omega * (N x z-hat)
//   = eps * omega * (N.y, -N.x).  Velocity clamped to ±u_vel_clamp:
// this pass is the sim's NaN firewall (design §2.1).
//
// Material hook (backward-compatible, added for the smoke material): a
// density-proportional vertical body force — the Boussinesq buoyancy term
// from Fedkiw/Stam/Jensen §"smoke" — scaled by u_buoyancy. u_buoyancy = 0.0
// (the canonical Aurora value, and the GLSL uniform default) multiplies the
// term to vec2(0,0) and reproduces the original pass exactly.
//
// Density is read as a 5-tap cross average over THIS pass's neighbor UVs,
// i.e. a box filter at the SIM grid's own scale. The dye field is carried
// at a higher resolution than the velocity field (rig: 640x360 dye vs
// 341x192 sim), so a point sample of the dye aliases the sub-sim-texel
// density detail straight into the velocity grid; the resulting comb in the
// body force gets advected into visible saw teeth along every buoyant
// interface. Prefiltering to the sim scale is the standard fix and costs
// four extra taps in a pass that already fetches five.
in vec2 v_uv;
in vec2 v_l;
in vec2 v_r;
in vec2 v_t;
in vec2 v_b;
out vec4 o_color;

uniform sampler2D u_velocity;
uniform sampler2D u_curl;
uniform sampler2D u_dye;       // density source for the buoyancy body force
uniform float u_curl_strength;
uniform float u_buoyancy;      // cells/s^2 per unit density; 0 = off (Aurora)
uniform float u_dt;
uniform float u_vel_clamp;

void main()
{
    float wl = SCL_LOAD(u_curl, v_l);
    float wr = SCL_LOAD(u_curl, v_r);
    float wt = SCL_LOAD(u_curl, v_t);
    float wb = SCL_LOAD(u_curl, v_b);
    float wc = SCL_LOAD(u_curl, v_uv);

    vec2 grad = 0.5 * vec2(abs(wr) - abs(wl), abs(wt) - abs(wb));
    vec2 n = grad / (length(grad) + 1e-5);
    vec2 force = u_curl_strength * wc * vec2(n.y, -n.x);

    const vec3 LUM = vec3(0.3333333);
    float dens = (dot(texture(u_dye, v_uv).rgb, LUM) * 2.0
                + dot(texture(u_dye, v_l).rgb, LUM)
                + dot(texture(u_dye, v_r).rgb, LUM)
                + dot(texture(u_dye, v_t).rgb, LUM)
                + dot(texture(u_dye, v_b).rgb, LUM)) * (1.0 / 6.0);
    force += vec2(0.0, u_buoyancy * dens);

    vec2 v = VEL_LOAD(u_velocity, v_uv) + force * u_dt;
    v = clamp(v, vec2(-u_vel_clamp), vec2(u_vel_clamp));
    o_color = VEL_STORE(v);
}
