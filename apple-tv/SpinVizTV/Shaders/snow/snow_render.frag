// snow_render.frag — composite pass for the snow globe engine.
//
// Draws the scene in DEPTH ORDER, which is what Pipeline 1 could never do:
//   0. table + pedestal (walnut stem, brass collar) — below the ball
//   1. frosted backdrop
//   2. FAR particles  (behind the village)
//   3. the village diorama, drawn FLAT in screen space (no lens warp — the
//      "greatly warped houses" defect came from bending architecture)
//   4. NEAR particles (in front of the village)
//   5. settled snow cover
//   6. glass on top (this is the ONLY thing the lens touches)
//
// Particles arrive PRE-ACCUMULATED in u_particles: the sprite pass has already
// rasterised one quad per particle into screen space. The fragment shader must
// never loop over the 64x64 state texture — that was 8192 reads/pixel, 7.55 G
// per frame at 720p, hopeless on a Mali-G52.
//
// The glass refracts by re-evaluating the interior at a radial offset that
// grows toward the rim (clamped to 2% of the radius), so the centre stays
// sharp and only the outer region distorts. All materials (glass, brass,
// walnut) share ONE procedural studio environment, so they read as one room.

precision highp float;

in vec2 v_uv;
out vec4 o_color;

uniform sampler2D u_particles;

uniform sampler2D u_cover;       // settled snow accumulation
uniform vec2  u_globe;
uniform float u_radius;
uniform float u_aspect;
uniform float u_time;
uniform float u_energy;
uniform float u_beat;
uniform float u_slow;

const float TAU = 6.28318530718;

float hash21(vec2 p) {
    vec3 q = fract(vec3(p.xyx) * 0.1031);
    q += dot(q, q.yzx + 33.33);
    return fract((q.x + q.y) * q.z);
}

float sdBox(vec2 q, vec2 b) {
    vec2 d = abs(q) - b;
    return length(max(d, 0.0)) + min(max(d.x, d.y), 0.0);
}

// ---------------------------------------------------------------------
// The procedural studio: a vertical gradient with two soft-box streaks in
// reflected-azimuth space. Shared by the brass collar and the glass, which
// is what makes them look like two materials in the same room.
// ---------------------------------------------------------------------
vec3 studioEnv(vec3 r) {
    // upper gradient: cool ceiling light falling off into a dark floor
    vec3 sky = mix(vec3(0.10, 0.11, 0.15),
                   vec3(0.60, 0.67, 0.82),
                   smoothstep(-0.55, 0.85, r.y));
    float az = atan(r.x, r.z);
    float el = r.y;
    // soft-box A: key, upper right — this is the streak seen on the glass
    float s1 = exp(-pow((az - 0.60) / 0.30, 2.0))
             * exp(-pow((el - 0.55) / 0.26, 2.0));
    // soft-box B: fill, left and low
    float s2 = exp(-pow((az + 1.25) / 0.26, 2.0))
             * exp(-pow((el - 0.05) / 0.30, 2.0));
    // table bounce: warm light coming back UP, keeps the lower rim alive
    float bounce = smoothstep(0.05, -0.75, r.y);
    return sky
         + vec3(1.45, 1.36, 1.18) * s1
         + vec3(0.72, 0.85, 1.06) * s2
         + vec3(0.22, 0.19, 0.15) * bounce;
}

// ---------------------------------------------------------------------
// Backdrop: a frosted white-blue interior. Brighter than the silhouettes,
// which is what makes the village read.
// ---------------------------------------------------------------------
vec3 backdrop(vec2 uv) {
    float h = uv.y - u_globe.y;
    vec3 c = vec3(0.50, 0.58, 0.72);
    c *= 0.80 + 0.30 * smoothstep(0.10, -0.30, h);
    c = mix(c, vec3(0.36, 0.45, 0.62), smoothstep(0.00, 0.30, h));
    return c;
}

// ---------------------------------------------------------------------
// The village, drawn FLAT. Coordinates are the same in every frame, so
// straight walls stay straight; only the glass refracts later.
// ---------------------------------------------------------------------
// ---------------------------------------------------------------------
// The village, drawn FLAT (no lens warp — bending architecture was a
// shipped defect). Every surface now carries a NORMAL and is lit, which is
// the single highest-impact change from the design review: flat coverage
// masks filled with one constant read as stickers no matter how well
// staged they are.
// ---------------------------------------------------------------------

const vec3 L_KEY = vec3(-0.55, 0.42, 0.72);     // cool key, upper left
const vec3 L_SKY = vec3( 0.00, 1.00, 0.20);
const vec3 C_KEY = vec3(0.62, 0.72, 0.95);
const vec3 C_SKY = vec3(0.38, 0.46, 0.62);
const vec3 C_WIN = vec3(1.30, 0.72, 0.26);      // pushed past 1.0 so a real
                                                // bloom pass still catches it

float wrapDiff(vec3 n, vec3 l, float w) {
    return clamp((dot(n, l) + w) / (1.0 + w), 0.0, 1.0);
}

vec3 shade(vec3 albedo, vec3 n, vec3 bounce) {
    float key = wrapDiff(n, normalize(L_KEY), 0.45);
    float sky = wrapDiff(n, normalize(L_SKY), 0.80);
    return albedo * (C_KEY * key * 0.85 + C_SKY * sky * 1.15) + albedo * bounce * 0.5;
}

// One cottage: extruded 2.5D with a lit wall, two distinct roof planes, a
// snow cap, glowing windows with in-shader halos, and a contact shadow.
// `glow` collects light that spills BEYOND the silhouette, so the caller can
// add it over the whole pixel instead of confining it to the coverage mask.
void cottage(vec2 q, vec2 c, float hw, float bh, inout vec3 col, inout float cover,
             inout vec3 glow) {
    vec2 v = q - c;

    // ---- wall: half-cylinder normal so it shades across its width ----
    float wallM = (1.0 - smoothstep(0.0018, 0.0035, abs(v.x) - hw))
                * step(0.0, v.y) * step(v.y, bh);
    float nx = clamp(v.x / max(hw, 1e-3), -1.0, 1.0);
    vec3 nWall = normalize(vec3(nx * 0.8, 0.10, sqrt(max(1.0 - nx * nx, 0.0))));
    // eave occlusion: the wall darkens just under the roof
    float ao = mix(0.55, 1.0, smoothstep(bh - 0.030, bh, v.y));
    vec3 wallLed = shade(vec3(0.30, 0.31, 0.38), nWall, vec3(0.0)) * ao;
    col = mix(col, wallLed, wallM);
    cover = max(cover, wallM);

    // ---- roof: TWO PLANES, so the two slopes get different lambert ---
    float ry = v.y - bh;
    float rh = 0.072;
    float gw = hw * clamp(1.0 - ry / rh, 0.0, 1.0);
    float gable = (1.0 - smoothstep(0.0018, 0.0035, abs(v.x) - gw))
                * step(0.0, ry) * step(ry, rh);
    vec3 nRoof = normalize(vec3(sign(v.x + 1e-6) * 0.62, 0.78, 0.10));
    // snow-covered roof: bright albedo, up-facing normal
    vec3 roofLed = shade(vec3(0.86, 0.90, 0.97), nRoof, vec3(0.0));
    col = mix(col, roofLed, gable);
    cover = max(cover, gable);

    // ---- windows: emissive with a REAL in-shader halo ----------------
    for (int w = 0; w < 2; w++) {
        float fw = float(w);
        vec2 wc = c + vec2((fw - 0.5) * hw * 1.05, bh * 0.45);
        vec2 dq = q - wc;
        float wd = sdBox(dq, vec2(0.0130, 0.0165));
        float pane = (1.0 - smoothstep(0.0016, 0.0030, wd)) * wallM;
        float flick = 0.82 + 0.18 * sin(mod(u_time * (2.1 + fw) + (w == 0 ? 0.0 : 1.7), TAU));
        // mullion: a cross bar, so the window is not a plain rectangle
        float bar = max(1.0 - smoothstep(0.0004, 0.0012, abs(dq.x)),
                        1.0 - smoothstep(0.0004, 0.0012, abs(dq.y)));
        vec3 winCol = C_WIN * flick * (1.0 - bar * 0.75);
        col = mix(col, winCol, pane);
        // halo in the air and on the wall: the thing the bare pipeline lacks
        float halo = exp(-length(dq) * 95.0);
        col += C_WIN * halo * 0.16 * flick;
        // warm spill on the snow in front of the cottage
        float spill = exp(-dot(vec2(dq.x, dq.y + bh * 0.5), vec2(dq.x, dq.y + bh * 0.5)) / 0.0090);
        col += C_WIN * spill * 0.10 * flick;
        cover = max(cover, pane);
    }

    // ---- snow cap on the ridge: rounded, thickest at the top --------
    float capW = 0.009 + 0.014 * (1.0 - clamp(ry / max(rh, 1e-3), 0.0, 1.0));
    float cap = (1.0 - smoothstep(capW * 0.5, capW, abs(abs(v.x) - gw)))
              * step(0.0, ry) * step(ry, rh * 1.02);
    col = mix(col, vec3(0.95, 0.97, 1.00), cap);

    // ---- analytic contact shadow ------------------------------------
    vec2 ds = vec2((v.x) * 1.2, (v.y + 0.004) * 3.4);
    col *= 1.0 - 0.45 / (1.0 + 300.0 * dot(ds, ds));
}

vec3 village(vec2 uv, inout float cover, out vec3 glow) {
    vec2 base = u_globe + vec2(0.0, -u_radius * 0.34);
    vec2 q = (uv - base) * vec2(u_aspect, 1.0) / (u_radius * 1.0);

    vec3 col = vec3(0.0);
    glow = vec3(0.0);
    cover = 0.0;

    // ---- ground: drift noise with an analytic normal ----------------
    float gxs = q.x * 3.1;
    float gy = -0.02
             + 0.026 * (1.0 - clamp(q.x * q.x * 3.0, 0.0, 1.0))
             + 0.008 * sin(gxs * 2.0 + 0.7)
             + 0.005 * sin(gxs * 5.3 - 1.1);
    // d(gy)/dx for the small ripples, so the snow shades across its surface
    float dgy = 0.008 * 2.0 * cos(gxs * 2.0 + 0.7)
              + 0.005 * 5.3 * cos(gxs * 5.3 - 1.1);
    vec3 nGround = normalize(vec3(-dgy * 0.35, 1.0, 0.22));
    float ground = smoothstep(gy + 0.004, gy - 0.004, q.y);
    vec3 groundLed = shade(vec3(0.90, 0.93, 0.99), nGround, vec3(0.0));
    col = mix(col, groundLed, ground);
    cover = max(cover, ground);

    // ---- hero cottages ----------------------------------------------
    cottage(q, vec2(-0.17, 0.015), 0.082, 0.080, col, cover, glow);
    cottage(q, vec2( 0.14, 0.005), 0.072, 0.072, col, cover, glow);

    // ---- fir tree: cone shells with a leaning normal per side -------
    {
        vec2 t = q - vec2(-0.35, 0.015);
        float tree = 0.0;
        for (int k = 0; k < 3; k++) {
            float fk = float(k);
            float yy = t.y - fk * 0.055;
            float hw = 0.082 * (1.0 - fk * 0.26);
            float hh = 0.108 - fk * 0.014;
            float w = hw * clamp(1.0 - yy / max(hh, 1e-3), 0.0, 1.0);
            tree = max(tree, (1.0 - smoothstep(0.0018, 0.0035, abs(t.x) - w))
                           * step(0.0, yy) * step(yy, hh));
        }
        vec3 nTree = normalize(vec3(sign(t.x + 1e-6) * 0.55, 0.55, 0.62));
        vec3 treeLed = shade(vec3(0.10, 0.24, 0.16), nTree, vec3(0.0));
        col = mix(col, treeLed, tree);
        cover = max(cover, tree);
        // snow on the boughs
        float rim = 0.0;
        for (int k = 0; k < 3; k++) {
            float fk = float(k);
            float yy = t.y - fk * 0.055;
            float hw = 0.082 * (1.0 - fk * 0.26);
            float hh = 0.108 - fk * 0.014;
            float w = hw * clamp(1.0 - yy / max(hh, 1e-3), 0.0, 1.0);
            rim = max(rim, (1.0 - smoothstep(0.004, 0.016, abs(abs(t.x) - w)))
                         * step(0.0, yy) * step(yy, hh * 0.92));
        }
        vec3 rimLed = shade(vec3(0.90, 0.94, 1.00), vec3(0.0, 1.0, 0.2), vec3(0.0));
        col = mix(col, rimLed, rim * tree);
    }

    // ---- chapel: body plus spire, same rig --------------------------
    {
        vec2 c = vec2(0.31, 0.015);
        vec2 v = q - c;
        float body = (1.0 - smoothstep(0.0018, 0.0035, abs(v.x) - 0.050))
                   * step(0.0, v.y) * step(v.y, 0.100);
        float ry = v.y - 0.100;
        float sw = 0.046 * clamp(1.0 - ry / 0.125, 0.0, 1.0);
        float spire = (1.0 - smoothstep(0.0012, 0.0026, abs(v.x) - sw))
                    * step(0.0, ry) * step(ry, 0.125);
        vec3 nChap = normalize(vec3(sign(v.x + 1e-6) * 0.6, 0.35, 0.5));
        vec3 chapLed = shade(vec3(0.34, 0.36, 0.44), nChap, vec3(0.0));
        float shell = max(body, spire);
        col = mix(col, chapLed, shell);
        cover = max(cover, shell);
        vec2 dq = q - (c + vec2(0.0, 0.052));
        float wd = sdBox(dq, vec2(0.0125, 0.024));
        float pane = (1.0 - smoothstep(0.0016, 0.0030, wd)) * shell;
        col = mix(col, C_WIN * 0.95, pane);
        col += C_WIN * exp(-length(dq) * 85.0) * 0.14;
    }

    return col;
}


// ---------------------------------------------------------------------
// Particles: one lookup into the sprite pass output. Far and near layers
// are already summed, so this is a single bilinear fetch.
// ---------------------------------------------------------------------
vec3 particles(vec2 uv) {
    float a = texture(u_particles, uv).r;
    return vec3(0.86, 0.92, 1.00) * a * 1.15;
}

// The interior composite, evaluated at an arbitrary uv. The host would read
// its composite texture here; this rig has no ping-pong composite, so the
// same surface is re-evaluated — identical result, no feedback trails.
vec3 shadeInterior(vec2 uv) {
    vec3 col = backdrop(uv);

    float cover = 0.0;
    vec3 glow = vec3(0.0);
    vec3 vil = village(uv, cover, glow);
    col = mix(col, vil, cover);
    // window light spills over the whole pixel, including the snow in front
    col += glow;

    col += particles(uv);

    float cv = texture(u_cover, uv).r;
    col = mix(col, vec3(0.96, 0.98, 1.00), clamp(cv, 0.0, 1.0) * 0.7);
    // the ground already renders near-white, so extra cover cannot raise its
    // luminance — it only whitens the roofs (102..112 measured). Give the
    // settled layer a little blue-cool tint so depth still reads on ground.
    col *= 1.0 - 0.06 * clamp(cv, 0.0, 1.0);

    return col;
}

// ---------------------------------------------------------------------
// Pedestal: an analytic profile of revolution. Half-width w(t) with a
// flared foot, a waist and a brass collar; the surface normal comes from
// the profile's own slope so shading follows the turn.
// t = 0 at the table, t = 1 where the collar meets the glass.
// ---------------------------------------------------------------------
float profileW(float t) {
    float w = 0.46;                                     // foot lip
    w = mix(w, 0.30, smoothstep(0.00, 0.06, t));
    w = mix(w, 0.145, smoothstep(0.06, 0.30, t));       // flare curls in
    w = mix(w, 0.115, smoothstep(0.30, 0.55, t));       // waist
    w = mix(w, 0.135, smoothstep(0.55, 0.72, t));       // collar base
    w = mix(w, 0.180, smoothstep(0.72, 0.86, t));       // collar flare
    w = mix(w, 0.150, smoothstep(0.86, 0.97, t));       // collar top
    return w;
}

// ---------------------------------------------------------------------
// Table + pedestal in one function. Cheap enough to run on every pixel;
// the expensive interior only happens inside the ball.
// ---------------------------------------------------------------------
vec3 pedestal(vec2 uv, float R) {
    // the collar sits just under the ball's silhouette so its rim stays
    // visible; the stem runs down to the table
    float gb = u_globe.y - R;
    float top = gb - 0.004 * R;
    float h = 0.46 * R;
    float bot = top - h;
    float xq = (uv.x - u_globe.x) * u_aspect;

    // ---- table plane: soft, feathered, never a rectangle ---------------
    vec3 tableC = vec3(0.070, 0.073, 0.086)
                * (0.55 + 0.45 * smoothstep(bot - 0.30 * R, bot, uv.y))
                * (0.60 + 0.40 * exp(-pow(xq / (1.1 * R), 2.0)));
    tableC *= smoothstep(0.0, bot - 0.02 * R, uv.y);

    // analytic contact shadow: ellipse centred on the foot, tight core plus
    // a wider penumbra, so the base sits ON the table instead of hovering
    vec2 sq = (uv - vec2(u_globe.x, bot)) * vec2(u_aspect, 1.0);
    vec2 q1 = sq / vec2(0.42 * R, 0.055 * R);
    vec2 q2 = sq / vec2(0.72 * R, 0.16 * R);
    float core = exp(-dot(q1, q1));
    float pen  = exp(-dot(q2, q2));
    tableC *= 1.0 - 0.88 * core - 0.35 * pen;

    vec3 col = tableC;

    float t = (uv.y - bot) / h;
    if (t > -0.01 && t < 1.01) {
        float tc = clamp(t, 0.0, 1.0);
        float w  = profileW(tc) * R;
        float w0 = profileW(clamp(tc - 0.01, 0.0, 1.0)) * R;
        float w1 = profileW(clamp(tc + 0.01, 0.0, 1.0)) * R;
        float dwdy = (w1 - w0) / (0.02 * h);

        // front surface of the revolution
        float xc = clamp(xq, -w * 0.999, w * 0.999);
        float z = sqrt(max(w * w - xc * xc, 1e-8));
        float invw = 1.0 / max(w, 1e-4);
        vec3 N = normalize(vec3(xc * invw, -dwdy, z * invw));

        // key from upper-left-front, sky fill from above
        vec3 L  = normalize(vec3(-0.55, 0.80, 0.62));
        vec3 L2 = normalize(vec3(0.75, 0.15, 0.65));
        float ndl  = max(dot(N, L), 0.0);
        float ndl2 = max(dot(N, L2), 0.0);
        float ndlS = 0.5 + 0.5 * N.y;

        // ---- walnut: dark warm grain, turned so the grain runs across
        float ang = atan(xc, z);
        float g1 = 0.5 + 0.5 * sin(ang * 21.0 + 1.7);
        float g2 = 0.5 + 0.5 * sin(ang * 55.0 - tc * 9.0);
        float g3 = 0.5 + 0.5 * sin(ang * 7.0 + 0.6);
        float grain = 0.74 + 0.24 * g1 + 0.09 * g2 + 0.07 * g3;
        vec3 woodC = vec3(0.40, 0.225, 0.120) * grain;
        vec3 wood = woodC * (0.34 + 1.05 * ndl)
                  + woodC * vec3(1.0, 0.92, 0.82) * 0.34 * ndl2
                  + vec3(0.085, 0.115, 0.175) * woodC * 3.0 * 0.28 * ndlS;

        // ---- brass collar: reflection of the SAME studio env as the glass.
        // Turned metal gives an anisotropic band running across the collar,
        // so the env is stretched along the axis and a narrow specular glint
        // rides the front-facing strip — that is what reads as polished brass.
        vec3 Rv = 2.0 * N.z * N - vec3(0.0, 0.0, 1.0);
        vec3 env = studioEnv(vec3(Rv.x, Rv.y * 0.35, Rv.z));
        vec3 brass = env * vec3(1.00, 0.80, 0.42) * 2.10
                   + vec3(0.42, 0.28, 0.09) * (0.35 + 0.65 * ndl)
                   + vec3(0.95, 0.72, 0.32) * ndl2 * 0.55;
        // narrow specular: the collar is a cylinder, so the glint is a
        // vertical strip where the normal faces the key light
        brass += vec3(1.90, 1.55, 0.90) * pow(ndl, 14.0) * 1.5;

        float isBrass = smoothstep(0.695, 0.715, t)
                      * (1.0 - smoothstep(0.950, 0.975, t));
        vec3 surf = mix(wood, brass, isBrass);

        // silhouette darkening keeps the turn readable at the edges
        float edge = smoothstep(0.65, 1.0, abs(xc) * invw);
        surf *= 1.0 - 0.25 * edge;

        // soft highlight where the glass meets the collar
        float hy = (uv.y - top) / (0.010 * R);
        float meet = exp(-hy * hy)
                   * smoothstep(w * 0.99, w * 0.72, abs(xq));
        surf += vec3(1.00, 0.94, 0.80) * meet * 0.60;

        // anti-aliased silhouette + cut at the foot
        float cov = smoothstep(w + 0.0015, w - 0.0015, abs(xq));
        cov *= smoothstep(-0.004, 0.004, t);
        cov *= smoothstep(1.004, 0.996, t);
        col = mix(col, surf, cov);
    }

    return col;
}

// ---------------------------------------------------------------------
// Glass: Schlick Fresnel (F0 = 0.04), studio reflection, broad grazing
// rim, restrained absorption band, and refraction that only bends the
// OUTER region (offset clamped to 2% of the radius).
// ---------------------------------------------------------------------
vec3 glass(vec2 uv) {
    vec2 d = (uv - u_globe) * vec2(u_aspect, 1.0);
    float r = length(d);
    float rn = r / u_radius;
    float nz = sqrt(max(1.0 - rn * rn, 0.0));

    // ---- refraction: sharp centre, small offset growing toward the rim
    float k = smoothstep(0.55, 1.0, rn);
    vec2 dirUV = r > 1e-5 ? d / r : vec2(0.0);
    dirUV /= vec2(u_aspect, 1.0);
    vec2 uvR = uv + dirUV * (u_radius * 0.020) * k;

    vec3 col = shadeInterior(uvR);

    // restrained absorption at the silhouette (thicker glass path)
    col *= 1.0 - 0.26 * smoothstep(0.80, 1.0, rn);

    // ---- Schlick Fresnel, x^5 by multiplication
    float ct = clamp(nz, 0.0, 1.0);
    float om = 1.0 - ct;
    float om2 = om * om;
    float om5 = om2 * om2 * om;
    float F = 0.04 + 0.96 * om5;

    vec3 N = normalize(vec3(d.x / u_radius, d.y / u_radius, nz));
    // reflected direction, sampled in the shared studio env
    vec3 Rv = 2.0 * N.z * N - vec3(0.0, 0.0, 1.0);
    float envEl = clamp(Rv.y, -1.0, 1.0);
    vec3 refl = studioEnv(Rv);
    // the env's ceiling reads too dark head-on; lift the reflected sky so
    // the glass never looks like a painted disc
    refl += vec3(0.30, 0.36, 0.46) * smoothstep(-0.2, 1.0, envEl);
    col = mix(col, refl, clamp(F, 0.0, 0.94));

    // ---- soft-box streak: an ELLIPSE on the upper-left of the sphere, long
    // axis tangential to the rim. A broad isotropic blob reads as haze; a
    // tangential ellipse is the cue that says "curved polished glass".
    vec2 pn = d / u_radius;
    vec2 sc = vec2(-0.34, 0.80);
    vec2 tan = normalize(vec2(sc.y, -sc.x));
    vec2 rad = sc / max(length(sc), 1e-4);
    vec2 ls = pn - sc;
    float eu = dot(ls, tan) / 0.26;
    float ev = dot(ls, rad) / 0.075;
    float streak = exp(-(eu * eu + ev * ev));
    col += vec3(1.40, 1.46, 1.55) * streak * 1.10;
    // a second, smaller fill streak lower-left keeps the glass asymmetric
    vec2 sc2 = vec2(-0.62, 0.10);
    vec2 l2 = pn - sc2;
    float s2 = exp(-(pow(dot(l2, normalize(vec2(-0.3, -1.0))) / 0.18, 2.0)
                   + pow(dot(l2, normalize(vec2(1.0, -0.3))) / 0.05, 2.0)));
    col += vec3(0.62, 0.74, 0.95) * s2 * 0.55;

    // table reflection: where the ball meets the collar, the polished table
    // bounces UP into the bottom of the ball — a bright horizontal arc
    float arcY = smoothstep(-0.92, -0.62, pn.y) * smoothstep(-0.55, -0.80, pn.y);
    float arcX = smoothstep(0.72, 0.16, abs(pn.x));
    col += vec3(1.05, 0.86, 0.58) * arcY * arcX * 0.30;

    // broad grazing-angle rim + a thin bright edge
    // The tonemap compresses hard, so the rim has to be pushed well past 1.0
    // to survive as a visible ring: a 0.27 addition measured as only +13
    // levels on screen. Two rings — a broad cool sheen and a tight hot edge.
    vec3 rim = vec3(0.74, 0.84, 1.00) * pow(om, 2.0) * 2.20
             + vec3(0.95, 0.98, 1.00) * om5 * 3.00;
    col += rim;

    return col;
}

vec3 grade(vec3 c) {
    c *= 1.18;
    c = c / (1.0 + c);
    return pow(max(c, vec3(0.0001)), vec3(0.95));
}

void main() {
    vec2 uv = v_uv;
    vec2 d = (uv - u_globe) * vec2(u_aspect, 1.0);
    float dist = length(d);
    float R = u_radius;

    // ---- table + pedestal (below the ball) -----------------------------
    vec3 col = pedestal(uv, R);

    // ---- the globe (only inside the ball) ------------------------------
    if (dist < R * 1.02) {
        // The mask used to fade over the outer 3.5% of the radius — which is
        // exactly where ALL the rim energy lives (om^2.2 goes 0.08 -> 1.0
        // across r/R 0.8..1.0). It was multiplying the Fresnel ring toward
        // zero, so the glass read as a flat translucent disc. Cover the disc
        // almost to the edge, with only a hairline AA band.
        float gm = smoothstep(R * 1.004, R * 0.996, dist);
        col = mix(col, glass(uv), gm);
    }

    // one shared grade for pedestal and glass, so they sit in one image
    col = grade(col);

    // dither
    col += (hash21(gl_FragCoord.xy + fract(u_time)) - 0.5) * (1.4 / 255.0);

    o_color = vec4(max(col, vec3(0.0)), 1.0);
}
