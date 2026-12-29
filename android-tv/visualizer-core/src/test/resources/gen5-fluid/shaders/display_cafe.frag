// display_cafe.frag — CAFÉ CON LECHE. Same uniforms as display.frag.
// Dark espresso is the GROUND. Dye is steamed milk poured into it — light
// cream mixing through coffee, not coffee stains on a pale cup.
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

const float CAFE_K        = 1.15;
const float CAFE_EDGE     = 0.85;
const float CAFE_CREMA    = 0.22;
const float CAFE_GRAIN    = 0.10;
const float CAFE_MAX_AMT  = 0.42;

vec3 aces_approx(vec3 x)
{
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

    vec2 q = v_uv - 0.5;
    vec3 coffee = mix(u_glow_a, u_glow_b, clamp(v_uv.y + 0.20 * q.x, 0.0, 1.0));
    float oil = vnoise(v_uv * 18.0) * 0.50 + vnoise(v_uv * 52.0) * 0.50;
    coffee *= 1.0 + u_base_glow * (oil - 0.5) * 2.0;

    // Cortado, not steamed-milk flood: dye is a brown pour that never
    // blows out to white. Coffee always shows through.
    vec3 milk = mix(vec3(0.42, 0.26, 0.14), vec3(0.62, 0.42, 0.24), smoothstep(0.08, 0.55, den));
    milk = mix(milk, chroma, 0.35);

    float amt = (1.0 - exp(-CAFE_K * den)) * CAFE_MAX_AMT;
    float g = length(vec2(dyeDen(v_r) - dyeDen(v_l), dyeDen(v_t) - dyeDen(v_b))) * 0.5;
    amt = clamp(amt + CAFE_EDGE * g * 0.25, 0.0, CAFE_MAX_AMT);

    vec3 c = mix(coffee, milk, amt);

    vec3 halo = texture(u_bloom, v_uv).rgb;
    float haloDen = max(halo.r, max(halo.g, halo.b));
    vec3 crema = vec3(0.82, 0.62, 0.32);
    c += u_bloom_intensity * CAFE_CREMA * halo * crema * (0.35 + 0.65 * haloDen);

    float grain = vnoise(v_uv * vec2(140.0, 80.0));
    c *= 1.0 + CAFE_GRAIN * (grain - 0.5) * amt;

    c *= 1.0 - u_vignette * smoothstep(0.42, 1.18, length(q) * 1.28);
    c = aces_approx(c * u_exposure);
    c += (fluid_hash(gl_FragCoord.xy + fract(u_time)) - 0.5) * (u_dither / 255.0);
    o_color = vec4(c, 1.0);
}
