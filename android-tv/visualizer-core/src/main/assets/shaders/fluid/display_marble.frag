// display_marble.frag — PAINT POUR / MARBLE display variant (material 'marble').
//
// The canonical display.frag composite, reshaped for acrylic-pour realism.
// The whole material contract is "sharp interfaces WITHOUT sim changes", so
// every trick here is a display-pass reinterpretation of the same dye field
// the canonical engine produces:
//
//   1. unsharp mask over the dye — pulls advection's bilinear smear at the
//      paint interfaces back to a crisp seam;
//   2. chroma normalise + re-saturate — poured acrylic is OPAQUE, so the
//      pigment triple is renormalised to constant chroma and pushed away
//      from grey; brightness alone then carries the structure;
//   3. soft contour banding on that brightness — the flat cell interiors
//      and concentric rings of a real pour, with a dark LACING seam drawn
//      at each band transition (that lacing is the single most recognisable
//      signature of an acrylic pour, and it is a level trick, not a sim
//      change);
//   4. relief lighting taken from the UNBANDED height field, so the wet
//      acrylic skin reads as a smooth glossy surface over flat colour
//      rather than embossing the bands;
//   5. metallic flecks ride the BLOOM path, gated to painted area — mica
//      sits IN the paint, never on the bare canvas;
//   6. the never-black canvas floor is masked out of painted area so the
//      gesso ground never washes the pigment toward grey.
//
// Interface contract is identical to display.frag (same uniforms, same host
// prepend); marble's style constants are baked below — a material tuning
// pass edits THIS file or material_params.json, never the canonical engine.
in vec2 v_uv;
in vec2 v_l;
in vec2 v_r;
in vec2 v_t;
in vec2 v_b;
out vec4 o_color;

uniform sampler2D u_dye;
uniform sampler2D u_bloom;
uniform float u_bloom_intensity;
uniform float u_base_glow;
uniform float u_vignette;
uniform float u_exposure;
uniform float u_dither;
uniform float u_time;
uniform vec3  u_glow_a;
uniform vec3  u_glow_b;

// ---- marble style constants (material-tunable) ----------------------------
const float MB_SHARPEN    = 2.8;   // unsharp-mask amount on the dye
const float MB_SAT        = 1.05;  // chroma re-saturation (opaque pigment)
const float MB_DEEP       = 0.50;  // pigment density: how dark a pure chroma goes
const float MB_BANDS      = 12.0;  // pour-cell contour rings per unit thickness
const float MB_BAND_SOFT  = 0.14;  // fraction of a band spent on the seam
const float MB_LACE       = 0.65;  // seam darkening = cell lacing
const float MB_LACE_G     = 0.03;  // dye gradient at which lacing is full
const float MB_BAND_DITHER= 0.40;  // static band-coordinate jitter, band units
const float MB_PAINT_LO   = 0.05;  // paint-coverage ramp (dye luminance)
const float MB_PAINT_HI   = 0.34;
const float MB_GROUND_CUT = 0.9;   // how much painted area rejects the ground
const float MB_CONTRAST   = 0.38;   // post-tonemap s-curve strength
const float MB_FLECK_PX   = 2.0;   // mica grain size, drawable pixels
const float MB_FLECK_THR  = 0.985; // hash gate: ~1.5% of grains carry mica
const float MB_FLECK_GAIN = 1.6;   // extra bloom admitted through a grain
const vec3  MB_FLECK_TINT = vec3(1.0, 0.86, 0.58); // gold mica

// A well-behaved 2D value hash for the band jitter. fluid_common's
// fract(sin(...)) hash degenerates into a visible weave at 720p+ fragment
// coordinates, which is exactly the artefact this jitter exists to remove;
// this is the standard multiply-and-fold construction (Hoskins-style
// hash12), written fresh here and used ONLY by this material's display.
float mb_hash(vec2 p)
{
    vec3 q = fract(vec3(p.xyx) * vec3(0.1031, 0.1030, 0.0973));
    q += dot(q, q.yzx + 33.33);
    return fract((q.x + q.y) * q.z);
}

vec3 aces_approx(vec3 x)
{
    // Narkowicz's published ACES filmic fit.
    return clamp((x * (2.51 * x + 0.03)) / (x * (2.43 * x + 0.59) + 0.14), 0.0, 1.0);
}

void main()
{
    vec3 c  = texture(u_dye, v_uv).rgb;
    vec3 cl = texture(u_dye, v_l).rgb;
    vec3 cr = texture(u_dye, v_r).rgb;
    vec3 ct = texture(u_dye, v_t).rgb;
    vec3 cb = texture(u_dye, v_b).rgb;

    // (1) Unsharp mask: subtract the local Laplacian so the paint interfaces
    // come back to a crisp seam after advection's bilinear smear.
    vec3 lap = (cl + cr + ct + cb) * 0.25 - c;
    c = max(c - MB_SHARPEN * lap, 0.0);

    // Unbanded height field (raw dye luminance) — drives both the wet-skin
    // relief further down and the lacing gate just below.
    float hl = dot(cl, vec3(0.3333333));
    float hr = dot(cr, vec3(0.3333333));
    float ht = dot(ct, vec3(0.3333333));
    float hb = dot(cb, vec3(0.3333333));
    float gmag = length(vec2(hr - hl, ht - hb));

    // Paint THICKNESS is the brightest channel, not luminance: the splat
    // pass's hue-preserving ceiling clamps exactly that channel, so max(c)
    // is a hue-independent 0..dye_max thickness. Banding luminance instead
    // would give a saturated blue a third as many cells as an ivory.
    float mx  = max(max(c.r, c.g), c.b);
    float cov = smoothstep(MB_PAINT_LO, MB_PAINT_HI, mx);

    // (2) Opaque pigment: renormalise the triple against that thickness and
    // push it away from grey. Poured acrylic does not thin out as it
    // spreads — only its thickness varies.
    vec3 chroma = clamp(mix(vec3(1.0), c / max(mx, 1e-4), MB_SAT), 0.0, 1.0);

    // Pigment density: a saturated paint is DARK because it absorbs, so the
    // purer the chroma the deeper the paint. Without this the additive dye
    // field piles every register up to the ceiling and the "deep vein"
    // register comes out as an electric neon instead of an aubergine — the
    // conductor's hue_value_ramp cannot survive accumulation on its own.
    float pure = 1.0 - min(min(chroma.r, chroma.g), chroma.b);
    float dens = 1.0 - MB_DEEP * pure;

    // (3) Pour cells: a soft staircase over thickness gives flat interiors,
    // and the transition band is darkened into the lacing line that separates
    // one cell from the next. Both are confined to painted area.
    // A STATIC screen-space jitter on the band coordinate. Without it the
    // contour seams snap to dye-texel boundaries and step visibly at high
    // drawable resolutions; with it the seam dissolves into a paint-grain
    // stipple. It uses gl_FragCoord only — no u_time — so it costs nothing
    // in frame-to-frame delta and never shimmers on a set pour.
    // Static screen-space jitter on the band coordinate, scaled by how fast
    // that coordinate moves per pixel. Where a seam crosses the screen the
    // jitter dissolves the dye-texel staircase into a paint-grain stipple;
    // where a cell interior is flat (bands per pixel ~ 0) it fades to zero,
    // so smooth paint stays smooth instead of picking up a noise weave. It
    // uses gl_FragCoord only — no u_time — so it costs nothing in
    // frame-to-frame delta and never shimmers on a set pour.
    float bpp  = fwidth(mx) * MB_BANDS;
    float bv   = mx * MB_BANDS
               + (mb_hash(gl_FragCoord.xy) - 0.5) * MB_BAND_DITHER
                 * smoothstep(0.004, 0.05, bpp);
    float fb   = fract(bv);
    float s    = smoothstep(0.5 - MB_BAND_SOFT * 0.5, 0.5 + MB_BAND_SOFT * 0.5, fb);
    float vq   = (floor(bv) + s) / MB_BANDS;
    float seam = 4.0 * s * (1.0 - s);          // 1 at the band transition
    // Lacing is gated on the dye gradient: real cell lacing forms where two
    // paints of different density MEET, so a folded interface gets a hard
    // dark seam while the smooth interior of one cell only gets a whisper
    // of banding instead of a topographic contour map.
    float lace = MB_LACE * (0.55 + 0.45 * smoothstep(0.0, MB_LACE_G, gmag));
    vq *= 1.0 - lace * seam;
    c = chroma * dens * mix(mx, vq, cov);

    // (4) Wet-paint relief from the UNBANDED height field: flat diffuse plus
    // a tight specular = the glossy skin of poured acrylic.
    vec3 n = normalize(vec3(hr - hl, ht - hb, 0.3));
    vec3 l = normalize(vec3(-0.35, 0.55, 0.8));
    float diffuse = 0.86 + 0.14 * clamp(dot(n, l), 0.0, 1.0);
    float spec = pow(max(dot(reflect(-l, n), vec3(0.0, 0.0, 1.0)), 0.0), 64.0)
               * 0.4 * cov;
    c = c * diffuse + spec;

    // (5) Mica flecks through the bloom path — stable grains, slow twinkle,
    // suspended in the paint (cov-gated), never scattered on bare canvas.
    vec2 grain = floor(gl_FragCoord.xy / MB_FLECK_PX);
    float g0 = fluid_hash(grain);
    float g1 = fluid_hash(grain + 61.7);
    // Mica does not strobe — it catches a slowly moving highlight. A shallow
    // slow sheen plus a cubed per-grain brightness gives a few bright flakes
    // among many dim ones instead of an even dot lattice.
    float sheen = 0.85 + 0.15 * sin(u_time * (0.12 + 0.25 * g1) + 6.2831853 * g1);
    float fleck = step(MB_FLECK_THR, g0) * (0.2 + 0.8 * g1 * g1) * sheen * cov;
    vec3 bloom = texture(u_bloom, v_uv).rgb;
    c += bloom * (u_bloom_intensity + MB_FLECK_GAIN * fleck)
               * mix(vec3(1.0), MB_FLECK_TINT, fleck);

    // (6) Never-black canvas floor: a faint gesso gradient, masked out of the
    // painted area so it lifts the bare canvas without greying the pigment.
    vec2 q = v_uv - 0.5;
    vec3 deep = mix(u_glow_a, u_glow_b, clamp(v_uv.y + 0.3 * q.x, 0.0, 1.0));
    c += u_base_glow * deep * (1.2 - dot(q, q)) * (1.0 - MB_GROUND_CUT * cov);

    c *= 1.0 - u_vignette * smoothstep(0.35, 1.1, length(q) * 1.35);

    c = aces_approx(c * u_exposure);

    // Shadow-protected s-curve: cells meet in crisp bands while the canvas
    // floor keeps its luminance (never-black discipline).
    float luma = dot(c, vec3(0.299, 0.587, 0.114));
    vec3 sc = c * c * (3.0 - 2.0 * c);
    c = mix(c, sc, MB_CONTRAST * smoothstep(0.02, 0.16, luma));

    c += (fluid_hash(gl_FragCoord.xy + fract(u_time)) - 0.5) * (u_dither / 255.0);
    o_color = vec4(c, 1.0);
}
