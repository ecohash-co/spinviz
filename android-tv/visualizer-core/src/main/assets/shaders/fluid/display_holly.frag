// display_holly.frag — HOLLY BERRY: Christmas pigment on white cotton paper.
// Display variant for the Aurora Drift fluid engine (materials/holly).
// Same uniform interface as the canonical display.frag — hosts change
// nothing but the file they load.
//
// WHY THIS IS NOT display_ink.frag WITH A LIGHTER PAPER
// -----------------------------------------------------
// Ink prints dark pigment onto warm washi and the absorbing model does most
// of the work: dense sumi dries neutral black, dilute regions keep their hue,
// and a warm sheet forgives muddy mixtures. On a BRIGHT COLD-WHITE sheet that
// same math fails two ways:
//
//   1. `paper * exp(-k * absorb)` over a 0.96-white base crushes to gray as
//      soon as two pigments overlap, because green + red absorption is
//      broadband. So the transmittance is kept but the pigment is rebuilt
//      around a PER-CHANNEL optical depth — green pigment absorbs red and
//      blue hard, red pigment absorbs green and blue hard — which is what
//      keeps a green mark green and a red mark red where they cross, instead
//      of both going to a brick.
//   2. White paper has no luminance headroom: any film of pigment reads as a
//      stain over the whole sheet. The veil term is therefore much tighter
//      and gamma-corrected upward, and it is gated on local pigment so the
//      bare sheet stays white between marks.
//
// Everything else is the ink lineage, which is correct for paper and worth
// keeping: tide-line edge darkening + unsharp advection (crisp fronts),
// pooling in dense cores, granulation into the sheet's tooth. The gold
// glitter is new — Christmas wants a little sparkle, and it rides the bloom
// path so it costs nothing at rest.
//
// Uniform reinterpretation (all values come from material_params.json):
//   u_bloom_intensity -> veil strength (bloom chain runs at threshold 0, so
//                        u_bloom IS the blurred dye field)
//   u_base_glow       -> paper fiber/mottle amplitude
//   u_glow_a/u_glow_b -> paper tint endpoints (bright cold-white pair)
//   u_vignette/u_exposure/u_dither/u_time -> as canonical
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

// ---- material style constants -------------------------------------------
const float HL_K          = 1.72;  // master optical depth per unit density
// HL_K * dye_max must land near ~1.5. Above that the densest pigment clips
// toward black, and any reservoir left over from a loud passage has no room
// to react — which is the display-side half of the pulse-visibility problem.
const float HL_POOLING    = 0.30;  // density^2 -> dense cores deepen
const float HL_EDGE       = 4.30;  // tide-line darkening on |grad density|
const float HL_SHARPEN    = 1.45;  // unsharp advection (density - blurred)
const float HL_VEIL_GAMMA = 2.40;  // dilute wash response (keeps sheet white)
const float HL_GRAIN      = 0.34;  // pigment granulation into paper tooth
const float HL_WHITE      = 0.985; // the sheet's peak reflectance

// Per-channel absorption profile. A green pigment is STRONG in red and blue
// and weak in green; a red pigment is strong in green and blue. Normalising
// each by its own maximum turns "this pixel is green-ish" into "this pigment
// absorbs these channels", which is what survives overlap.
const vec3 HL_ABS_G = vec3(1.00, 0.16, 0.72);  // green pigment absorbs R,B
const vec3 HL_ABS_R = vec3(0.20, 1.00, 0.86);  // red pigment absorbs G,B

// Gold glitter: sparse grains, tight twinkle, confined to painted area.
const float HL_FLECK_PX   = 1.7;    // grain size in drawable pixels
const float HL_FLECK_THR  = 0.9845; // hash gate: ~1.6% of grains sparkle
const float HL_FLECK_GAIN = 2.10;
const vec3  HL_FLECK_TINT = vec3(1.00, 0.83, 0.46);

// A well-behaved 2D value hash (same construction marble uses; fluid_common's
// fract(sin) hash degenerates into a visible weave at high fragment coords).
float hl_hash(vec2 p)
{
    vec3 q = fract(vec3(p.xyx) * vec3(0.1031, 0.1030, 0.0973));
    q += dot(q, q.yzx + 33.33);
    return fract((q.x + q.y) * q.z);
}

vec3 aces_approx(vec3 x)
{
    // Narkowicz's published ACES filmic fit (same as canonical display).
    return clamp((x * (2.51 * x + 0.03)) / (x * (2.43 * x + 0.59) + 0.14), 0.0, 1.0);
}

float vnoise(vec2 p)
{
    vec2 i = floor(p);
    vec2 f = fract(p);
    f = f * f * (3.0 - 2.0 * f);
    float a = fluid_hash(i);
    float b = fluid_hash(i + vec2(1.0, 0.0));
    float c = fluid_hash(i + vec2(0.0, 1.0));
    float d = fluid_hash(i + vec2(1.0, 1.0));
    return mix(mix(a, b, f.x), mix(c, d, f.x), f.y);
}

float dyeDen(vec2 uv)
{
    vec3 d = texture(u_dye, uv).rgb;
    return max(d.r, max(d.g, d.b));
}

void main()
{
    vec3 d = texture(u_dye, v_uv).rgb;
    float den = max(d.r, max(d.g, d.b));
    float componentSum = d.r + d.g + d.b;   // total pigment, not just the peak
    vec3 chroma = d / max(den, 1e-4);

    // --- pigment identification ------------------------------------------
    // Split the chroma into "how green" and "how red" using the absorption
    // profiles above. Both can be small (a mixed or near-neutral stain);
    // normalising by their sum keeps the pair stable as density falls.
    float gW = max(chroma.g - 0.5 * (chroma.r + chroma.b), 0.0);
    float rW = max(chroma.r - 0.5 * (chroma.g + chroma.b), 0.0);
    float wSum = gW + rW;
    float gShare = wSum > 1e-5 ? gW / wSum : 0.5;

    // The pigment's own absorption profile, blended between the two.
    vec3 absProfile = mix(HL_ABS_R, HL_ABS_G, gShare);

    // --- optical depth ---------------------------------------------------
    // Spectral absorbance: the pigment's profile scaled by density, plus
    // pooling so dense cores deepen instead of clipping flat.
    vec3 absorb = absProfile * (HL_K * den);
    absorb += vec3(HL_POOLING * den * den);

    // Tide lines need real pigment to deposit. Gating on local density keeps
    // the crisp dark boundaries in dense passages while a faint wash is not
    // outlined all over the sheet.
    float paintAmt = smoothstep(0.045, 0.28, den);

    // Edge darkening on the density gradient (dye-texel neighbours).
    float g = length(vec2(dyeDen(v_r) - dyeDen(v_l), dyeDen(v_t) - dyeDen(v_b))) * 0.5;
    absorb += vec3(HL_EDGE * g * paintAmt);

    // Unsharp advection: density minus its own blur. Positive only on the
    // advancing side of a front, so freshly-sheared filaments read crisp
    // while the field behind them stays soft.
    vec3 halo = texture(u_bloom, v_uv).rgb;
    float haloDen = max(halo.r, max(halo.g, halo.b));
    absorb += vec3(HL_SHARPEN * max(den - haloDen, 0.0) * paintAmt);

    // Dilute wash. On bright paper this is the term most likely to gray the
    // whole sheet, so it is gamma-lifted AND gated on local pigment.
    absorb += vec3(u_bloom_intensity * pow(haloDen, HL_VEIL_GAMMA))
            * smoothstep(0.02, 0.20, haloDen);

    // --- the sheet -------------------------------------------------------
    // Bright cold cotton paper: a two-tone gradient for form, plus static
    // fiber/mottle. Spatial only, so silence is a resting sheet with zero
    // frame-to-frame delta.
    vec2 q = v_uv - 0.5;
    vec3 paper = mix(u_glow_a, u_glow_b, clamp(v_uv.y + 0.3 * q.x, 0.0, 1.0));
    float fiber = vnoise(vec2(v_uv.x * 34.0, v_uv.y * 290.0)) * 0.55
                + vnoise(v_uv * 86.0) * 0.30
                + fluid_hash(gl_FragCoord.xy) * 0.15;
    paper *= 1.0 + u_base_glow * (fiber - 0.5) * 2.0;

    // Granulation: pigment clumps in the sheet's tooth, so a smooth density
    // field dries mottled rather than airbrushed. Isotropic on purpose —
    // the paper fiber above carries the aspect stretch, and reusing it here
    // striped the pigment with horizontal scan lines (ink's finding).
    float grain = vnoise(v_uv * vec2(215.0, 121.0)) * 0.6
                + vnoise(v_uv * vec2(68.0, 38.0)) * 0.4;
    absorb *= 1.0 + HL_GRAIN * (grain - 0.5) * 2.0;

    // Beer-Lambert transmittance over the sheet.
    //
    // The FLOOR is what keeps thin pigment from going gray. A partially
    // covered sheet pixel mixes pigment with uncovered paper, so as density
    // falls the result must RISE toward the paper, never settle at a muddy
    // mid-tone. Flooring the absorbed result a little above black and then
    // pulling translucent pigment toward the sheet keeps the light passes
    // pastel and the dense passes jewel-toned, with no gray band between.
    vec3 c = paper * exp(-absorb);
    vec3 deepFloor = paper * vec3(0.035, 0.070, 0.045); // darkest a stain may dry
    c = max(c, deepFloor);
    // Translucency lift: frosted/tinted coverage on white board never greys,
    // it lightens. Restore paper reflectance as coverage thins out.
    // `den` is the max dye channel, which stays high in a mixed smear even
    // when that pixel is mostly bare paper — so coverage is measured from
    // the LOW sides of the pigment too, not just its peak.
    float chromaMax = den;
    float pigment = smoothstep(0.015, 0.135, componentSum * 0.5 + chromaMax * 0.5);
    c = mix(paper, c, pigment);

    // --- metallic shimmer, carried BY the fluid ---------------------------
    // The old version hashed gl_FragCoord, so the "flecks" were locked to the
    // screen and sat still behind the moving dye — they read as a static
    // texture, not as mica suspended in paint. Now the grain cells are hashed
    // in a coordinate that ADVECTS with the dye field: we sample the dye a
    // little ahead and behind and use that displacement to offset the grain
    // lattice, so the sparkle travels with the fluid it belongs to.
    vec3 dA = texture(u_dye, v_uv + vec2(0.004, 0.0)).rgb;
    vec3 dB = texture(u_dye, v_uv + vec2(0.0, 0.004)).rgb;
    float dmx = max(dA.r, max(dA.g, dA.b));
    float dmy = max(dB.r, max(dB.g, dB.b));
    // local flow direction, then integrate it into the grain coordinate
    vec2 flow = vec2(dmx - den, dmy - den) * 38.0;
    vec2 gcoord = gl_FragCoord.xy * (1.0 / HL_FLECK_PX) + flow;

    float g0 = fluid_hash(floor(gcoord));
    float g1 = fluid_hash(floor(gcoord) + 61.7);
    // Slow sheen only where there is pigment; and because gcoord moves with
    // the dye, neighbouring grains stay coherent as the bloom drifts.
    float sheen = 0.86 + 0.14 * sin(u_time * (0.10 + 0.22 * g1) + 6.2831853 * g1);
    float fleck = step(HL_FLECK_THR, g0) * (0.18 + 0.82 * g1 * g1)
                * sheen * paintAmt;

    vec3 bloom = texture(u_bloom, v_uv).rgb;
    // Two metals: warm gold where the pigment is green/crimson, cool silver
    // where it is not. That keeps the sheet from going single-metal, and it
    // gives the palette a third and fourth value beyond the two inks.
    float silverness = smoothstep(0.55, 0.95, gShare);
    vec3 metal = mix(HL_FLECK_TINT, vec3(0.86, 0.90, 1.00), silverness);
    c += bloom * HL_FLECK_GAIN * fleck * metal;

    // --- grade -----------------------------------------------------------
    c *= 1.0 - u_vignette * smoothstep(0.35, 1.15, length(q) * 1.30);

    c = aces_approx(c * u_exposure);

    // Gentle s-curve, shadow-protected so the paper's bright floor survives
    // while the pigment gains snap.
    float luma = dot(c, vec3(0.299, 0.587, 0.114));
    vec3 sc = c * c * (3.0 - 2.0 * c);
    c = mix(c, sc, 0.42 * smoothstep(0.42, 0.88, luma));

    c += (fluid_hash(gl_FragCoord.xy + fract(u_time)) - 0.5) * (u_dither / 255.0);
    o_color = vec4(clamp(c, 0.0, 1.0), 1.0);
}
