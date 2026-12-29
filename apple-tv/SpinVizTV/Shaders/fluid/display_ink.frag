// display_ink.frag — INK IN WATER material: display variant for the Aurora
// Drift fluid engine (materials/ink). Same uniform interface as the
// canonical display.frag — hosts change nothing but the file they load.
//
// Ground: dark ink on washi paper. The dye field keeps the engine's
// luminous convention (dye = ink_color * density); this pass reinterprets
// it as pigment via Beer–Lambert absorbance over a fibered paper base:
//
//   density  = max component of dye
//   chroma   = dye / density                (the ink's transmission color)
//   absorb   = density*(1 - chroma*penetration)   spectral absorption
//            + pooling*density^2                  dense cores dry to black
//            + edge * |grad density|              filament-front darkening
//            + sharpen * max(density - blur, 0)   unsharp advection
//                                 (edge + sharpen = the ink-v2 lineage pair:
//                                  crisp advected fronts, dark boundaries)
//            + veil * blurred-field density       ghostly wash around ink
//   absorb  *= 1 + grain*(fiber - 0.5)*2          pigment granulates into
//                                                 the paper's fiber valleys
//   color    = paper * exp(-k * absorb)
//
// Uniform reinterpretation (all values come from material_params.json):
//   u_bloom_intensity -> veil strength (bloom chain runs with threshold 0,
//                        so u_bloom is simply the blurred dye field)
//   u_base_glow       -> paper fiber/mottle amplitude
//   u_glow_a/u_glow_b -> paper tint endpoints (warm washi pair)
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

// Material constants (display-side look; sim/conductor knobs live in
// material_params.json).
const float INK_K           = 1.55;  // master optical depth per unit density
const float INK_PENETRATION = 0.80;  // chroma survival (1 = fully colored ink)
const float INK_POOLING     = 0.22;  // density^2 neutral term -> black cores
const float INK_EDGE        = 3.6;   // gradient-magnitude edge darkening
const float INK_SHARPEN     = 1.1;   // unsharp advection (density - blurred)
const float INK_VEIL_GAMMA  = 1.25;  // veil response (>1 keeps paper breathing)
const float INK_GRAIN       = 0.30;  // pigment granulation into paper fiber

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
    vec3 chroma = d / max(den, 1e-4);

    // Spectral absorbance + pigment pooling.
    vec3 absorb = den * (vec3(1.0) - chroma * INK_PENETRATION);
    absorb += vec3(INK_POOLING * den * den);

    // Edge darkening and unsharp are both TIDE-LINE effects: they need real
    // pigment to deposit. Gating them on local density keeps the killer dark
    // filament boundaries in dense passages while stopping a faint silence
    // veil from being outlined — ungated, the low-res bloom ring showed
    // through as scalloped lobes around every quiet blot.
    float inkAmt = smoothstep(0.05, 0.30, den);

    // Edge darkening on the density gradient (dye-texel neighbors).
    float g = length(vec2(dyeDen(v_r) - dyeDen(v_l), dyeDen(v_t) - dyeDen(v_b))) * 0.5;
    absorb += vec3(INK_EDGE * g * inkAmt);

    // Unsharp advection: density minus its own blur. Positive only on the
    // advancing side of a front, so freshly-sheared filaments read crisp
    // while the field behind them stays soft (ink-v2 lineage).
    vec3 halo = texture(u_bloom, v_uv).rgb;
    float haloDen = max(halo.r, max(halo.g, halo.b));
    absorb += vec3(INK_SHARPEN * max(den - haloDen, 0.0) * inkAmt);

    // Ghostly veil: the blurred field reads as dilute wash around the ink.
    // Gamma > 1 keeps the faintest halo off the paper so the sheet breathes
    // instead of every frame washing out edge to edge.
    absorb += vec3(u_bloom_intensity * pow(haloDen, INK_VEIL_GAMMA));

    // Washi paper: warm two-tone gradient + static fiber/mottle (spatial
    // only — contributes zero frame delta, silence stays a resting sheet).
    vec2 q = v_uv - 0.5;
    vec3 paper = mix(u_glow_a, u_glow_b, clamp(v_uv.y + 0.3 * q.x, 0.0, 1.0));
    float fiber = vnoise(vec2(v_uv.x * 36.0, v_uv.y * 300.0)) * 0.55
                + vnoise(v_uv * 90.0) * 0.30
                + fluid_hash(gl_FragCoord.xy) * 0.15;
    paper *= 1.0 + u_base_glow * (fiber - 0.5) * 2.0;

    // Granulation: pigment clumps in the sheet's tooth, so a static noise
    // modulates optical depth and a smooth density field dries mottled
    // rather than airbrushed. This noise is deliberately ISOTROPIC (the x
    // frequencies carry the 16:9 aspect) — reusing the anisotropic paper
    // fiber here striped the ink with visible horizontal scan lines.
    float grain = vnoise(v_uv * vec2(220.0, 124.0)) * 0.6
                + vnoise(v_uv * vec2(70.0, 39.0)) * 0.4;
    absorb *= 1.0 + INK_GRAIN * (grain - 0.5) * 2.0;

    vec3 c = paper * exp(-INK_K * absorb);

    c *= 1.0 - u_vignette * smoothstep(0.35, 1.1, length(q) * 1.35);

    c = aces_approx(c * u_exposure);
    c += (fluid_hash(gl_FragCoord.xy + fract(u_time)) - 0.5) * (u_dither / 255.0);
    o_color = vec4(c, 1.0);
}
