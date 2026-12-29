#!/usr/bin/env python3
"""gen_params.py — Aurora Drift fluid engine param codegen.

Reads scripts/gen5-fluid/params.json (THE single source of truth) and emits:
  - fluid_params.h     for the gpu-rig rig harness (fluid_gate.cpp)
  - FluidParams.kt     for the Android host (visualizer-core, checked in)
  - FluidParams.swift  for the tvOS host (apple-tv/SpinVizTV/Sources)
each embedding a short sha1 of the JSON so a stale-params build is visible
(rig RESULT line / Android + tvOS freshness unit tests).

Each platform emitter is skipped when its host tree is absent from the
checkout, so the tool still runs in a single-platform working copy.

Material overlays (--material <id>): reads
scripts/gen5-fluid/materials/<id>/material_params.json (ONLY the overridden
keys), deep-merges it over the canonical table (dicts merge recursively,
lists/scalars replace wholesale), and writes the merged header to
materials/<id>/fluid_params.h with FLUID_MATERIAL set to the id. The
canonical params.json is never modified; the default (no --material) output
is the same canonical header as before, with FLUID_MATERIAL "".
The RESULT-line hash for a material build reads "<base>+<overlay>" so a
stale-params run is visible for either half.

The platform emitters are material-AWARE but not material-parameterized: one
run with no --material emits FluidParams.{kt,swift} (the canonical table) AND
FluidMaterials.{kt,swift} (every shipped material as an overlay of defaulted
fields, read straight from materials/*/material_params.json). Both hosts
select a material at runtime, so each needs them all in one binary — unlike
the rig, which compiles one material per binary.

Usage: gen_params.py [params.json] [c_out_dir] [--material <id>]
"""
import hashlib
import json
import sys
from pathlib import Path

# Backward-compatible engine hooks: keys that fluid_gate.cpp references but
# that predate some param tables. Absent keys emit these defaults, which are
# defined as "current Aurora behavior" (hook disabled).
SIM_HOOK_DEFAULTS = {
    "dye_clamp_hue": 0.0,  # splat.frag dye ceiling: 0 = per-channel min
                           # (Aurora; piled dye washes toward white),
                           # 1 = hue-preserving rescale so the brightest
                           # channel lands on dye_max (marble: paint
                           # saturates to a flat opaque color, not white)
}

CONDUCTOR_HOOK_DEFAULTS = {
    "hue_quantize": 0.0,  # >0.5: quantize the palette-window position into
                          # round(hue_quantize) discrete ink registers
    "hue_value_ramp": 0.0,       # >0: darken HSV value toward the h1 end of
                                 # the window (marble: light + dark paints)
    "hue_sat_ramp": 0.0,         # >0: desaturate toward the h0 end of the
                                 # window, so a quantized palette gets a
                                 # near-white register (marble: titanium
                                 # white in the pour); 0 = Aurora
    "walker_speed_slow_weight": 0.0,  # 0 = fold rate from nMid (Aurora);
                                      # 1 = from nSlow (geologic materials)
    "dye_level_slow_weight": 0.5,  # weight of nSlow in the dye-dissipation
                                   # level; 0.5 = Aurora (colour keeps fading
                                   # through a quiet passage), 0 = the medium
                                   # SETS the instant the energy goes (marble)
    "pulse_edge": 0.0,           # >0.5: beat = subtle pour fan at the frame
                                 # edge instead of a radial splash (marble)
    "pulse_edge_spread": 0.7,    # pour-fan angular spread, radians
    "walker_x_center": 0.5,      # walker path window (smoke parks emitters
    "walker_x_amp": 0.42,        # low; Aurora = full-frame 0.5/0.42/0.38)
    "walker_y_center": 0.5,
    "walker_y_amp": 0.38,
    "buoyancy_bass": 0.0,        # vorticity-pass vertical body force
    "buoyancy_floor": 0.0,       # (cells/s^2 per unit dye density) at full
    "buoyancy_calm": 0.0,        # bass / zero bass / in the calm profile;
                                 # all-zero = hook off = Aurora (smoke)
    "pulse_ember": 0.0,          # 0..1 mix of beat-pulse dye toward the
    "burst_ember": 0.0,          # ember tint; 0 = palette dye (Aurora)
    "ember_hue": 0.045,          # ember tint HSV (inert while the ember
    "ember_sat": 0.92,           # mixes above are 0)
    "calm_walkers": 99.0,        # walkers still painting in deep calm;
                                 # 99 = all (Aurora), smoke uses 2
    "walker_radius_calm": 1.0,   # walker splat radiusScale in deep calm;
                                 # 1.0 = unchanged (Aurora), smoke narrows
                                 # the emitter to a thread
}


# Catalog-facing names for the shipped materials. The id is the directory
# name and the on-wire/persisted identifier; the label is what the vibe
# browser shows. Kept here so both platform emitters read one table.
MATERIAL_LABELS = {
    "ink": "Ink Drift",
    "smoke": "Smoke",
    "marble": "Paint Marble",
    "cafe": "Café con Leche",
    "holly": "Holly Berry",
}


def deep_merge(base, over):
    out = dict(base)
    for k, v in over.items():
        if isinstance(v, dict) and isinstance(out.get(k), dict):
            out[k] = deep_merge(out[k], v)
        else:
            out[k] = v
    return out


def flt(x):
    s = f"{float(x):.9g}"
    if "." not in s and "e" not in s and "inf" not in s and "nan" not in s:
        s += ".0"
    return s + "f"


def main():
    args = sys.argv[1:]
    material = None
    if "--material" in args:
        i = args.index("--material")
        material = args[i + 1]
        del args[i:i + 2]
    root = Path(__file__).resolve().parent.parent
    src = Path(args[0]) if len(args) > 0 else root / "params.json"
    raw = src.read_bytes()
    p = json.loads(raw)
    h = hashlib.sha1(raw).hexdigest()[:8]

    if material:
        mat_dir = root / "materials" / material
        mraw = (mat_dir / "material_params.json").read_bytes()
        p = deep_merge(p, json.loads(mraw))
        h = h + "+" + hashlib.sha1(mraw).hexdigest()[:8]
        out_dir = Path(args[1]) if len(args) > 1 else mat_dir
    else:
        out_dir = Path(args[1]) if len(args) > 1 else root / "harness"

    sim, disp = p["sim"], p["display"]
    ag, ft, cd = p["audio_gains"], p["features"], p["conductor"]

    lines = []
    a = lines.append
    a("// fluid_params.h — GENERATED by scripts/gen5-fluid/tools/gen_params.py")
    a("// from params.json. DO NOT EDIT — edit the JSON and re-run the tool.")
    a("#pragma once")
    a("")
    a(f'#define FLUID_PARAMS_HASH "{h}"')
    a(f'#define FLUID_MATERIAL "{material or ""}"')
    a("")
    a("struct FluidPalette { const char* name; float h0, h1, sat; };")
    a("struct FluidTier { const char* name; int sim, dye, bloom, jacobi;")
    a("                   int blur_ladder[4]; int n_blur; int fps; int walkers; };")
    a("")
    a("namespace FP {")
    for k, v in sim.items():
        a(f"constexpr float {k} = {flt(v)};")
    for k, v in SIM_HOOK_DEFAULTS.items():
        if k not in sim:
            a(f"constexpr float {k} = {flt(v)}; // hook default (Aurora behavior)")
    for k, v in disp.items():
        if isinstance(v, list):
            a(f"constexpr float {k}[3] = {{{', '.join(flt(x) for x in v)}}};")
        else:
            a(f"constexpr float {k} = {flt(v)};")
    for k, v in ag.items():
        a(f"constexpr float gain_{k} = {flt(v)};")
    for k, v in ft.items():
        if k == "spectrum_bins":
            a(f"constexpr int {k} = {int(v)};")
        else:
            a(f"constexpr float {k} = {flt(v)};")
    for k, v in cd.items():
        if k in ("walker_count", "walker_count_low", "pulse_arms",
                 "pulse_arms_low", "burst_splats_min", "burst_splats_max"):
            a(f"constexpr int {k} = {int(v)};")
        else:
            a(f"constexpr float {k} = {flt(v)};")
    for k, v in CONDUCTOR_HOOK_DEFAULTS.items():
        if k not in cd:
            a(f"constexpr float {k} = {flt(v)}; // hook default (Aurora behavior)")
    a("")
    pals = p["palettes"]
    a(f"constexpr int palette_count = {len(pals)};")
    a("constexpr FluidPalette palettes[] = {")
    for pl in pals:
        a(f'    {{"{pl["name"]}", {flt(pl["h0"])}, {flt(pl["h1"])}, {flt(pl["sat"])}}},')
    a("};")
    a("")
    tiers = p["tiers"]
    a(f"constexpr int tier_count = {len(tiers)};")
    a("constexpr FluidTier tiers[] = {")
    for name, t in tiers.items():
        bl = list(t["blur_ladder"]) + [0] * (4 - len(t["blur_ladder"]))
        a(f'    {{"{name}", {t["sim"]}, {t["dye"]}, {t["bloom"]}, {t["jacobi"]}, '
          f'{{{", ".join(str(x) for x in bl)}}}, {len(t["blur_ladder"])}, '
          f'{t["fps"]}, {t["walkers"]}}},')
    a("};")
    a("} // namespace FP")
    a("")

    out = out_dir / "fluid_params.h"
    out.write_text("\n".join(lines))
    print(f"wrote {out} (params {h})")

    # Both platform hosts select a material at RUNTIME, so each needs the
    # canonical table plus every overlay in one binary — emitting a merged
    # per-material FluidParams.{kt,swift} would just overwrite the canonical
    # one with whichever material ran last. So the platform emits happen only
    # on the canonical run, and each covers all materials itself. Each emitter
    # is skipped when its host tree is not in this checkout.
    if not material:
        write_kotlin(p, h, src)
        write_kotlin_materials(root, src)
        swift_dir = (Path(__file__).resolve().parent.parent.parent.parent
                     / "apple-tv" / "SpinVizTV" / "Sources")
        if swift_dir.is_dir():
            emit_swift(p, h, swift_dir / "FluidParams.swift")
            emit_swift_materials(root, src, swift_dir / "FluidMaterials.swift")
        else:
            print(f"skip Swift emit ({swift_dir} not found)")


def write_kotlin(p, h, src):
    """Emit FluidParams.kt into the Android host (visualizer-core).

    Names mirror the C++ FP:: namespace exactly (snake_case vals) so the
    Kotlin conductor stays line-for-line comparable with the rig conductor.
    """
    repo = src.resolve().parent.parent.parent  # scripts/gen5-fluid/params.json -> repo root
    out = (repo / "android-tv" / "visualizer-core" / "src" / "main" / "java"
           / "com" / "sendspin" / "visualizer" / "fluid" / "FluidParams.kt")
    if not out.parent.parent.exists():
        print(f"skip Kotlin emit ({out.parent.parent} not found)")
        return

    sim, disp = p["sim"], p["display"]
    ag, ft, cd = p["audio_gains"], p["features"], p["conductor"]
    int_keys = {"walker_count", "walker_count_low", "pulse_arms",
                "pulse_arms_low", "burst_splats_min", "burst_splats_max"}

    def kflt(x):
        return flt(x)

    lines = []
    a = lines.append
    a("// FluidParams.kt — GENERATED by scripts/gen5-fluid/tools/gen_params.py")
    a("// from scripts/gen5-fluid/params.json. DO NOT EDIT — edit the JSON and")
    a("// re-run the tool (a freshness unit test recomputes the hash).")
    a("package com.sendspin.visualizer.fluid")
    a("")
    a("@Suppress(\"unused\", \"ConstPropertyName\", \"MemberVisibilityCanBePrivate\")")
    a("object FluidParams {")
    a(f"    const val PARAMS_HASH = \"{h}\"")
    a("")
    a("    // --- sim ---")
    for k, v in sim.items():
        a(f"    const val {k} = {kflt(v)}")
    for k, v in SIM_HOOK_DEFAULTS.items():
        if k not in sim:
            a(f"    const val {k} = {kflt(v)} // hook default (Aurora behavior)")
    a("")
    a("    // --- display ---")
    for k, v in disp.items():
        if isinstance(v, list):
            a(f"    val {k} = floatArrayOf({', '.join(kflt(x) for x in v)})")
        else:
            a(f"    const val {k} = {kflt(v)}")
    a("")
    a("    // --- audio conditioner gains ---")
    for k, v in ag.items():
        a(f"    const val gain_{k} = {kflt(v)}")
    a("")
    a("    // --- derived features ---")
    for k, v in ft.items():
        if k == "spectrum_bins":
            a(f"    const val {k} = {int(v)}")
        else:
            a(f"    const val {k} = {kflt(v)}")
    a("")
    a("    // --- conductor ---")
    for k, v in cd.items():
        if k in int_keys:
            a(f"    const val {k} = {int(v)}")
        else:
            a(f"    const val {k} = {kflt(v)}")
    for k, v in CONDUCTOR_HOOK_DEFAULTS.items():
        if k not in cd:
            a(f"    const val {k} = {kflt(v)} // hook default (Aurora behavior)")
    a("")
    a("    data class Palette(val name: String, val h0: Float, val h1: Float, val sat: Float)")
    a("")
    a("    val palettes = listOf(")
    for pl in p["palettes"]:
        a(f"        Palette(\"{pl['name']}\", {kflt(pl['h0'])}, {kflt(pl['h1'])}, {kflt(pl['sat'])}),")
    a("    )")
    a("")
    a("    data class Tier(")
    a("        val name: String,")
    a("        val sim: Int,")
    a("        val dye: Int,")
    a("        val bloom: Int,")
    a("        val jacobi: Int,")
    a("        val blurLadder: List<Int>,")
    a("        val fps: Int,")
    a("        val walkers: Int,")
    a("    )")
    a("")
    a("    val tiers = listOf(")
    for name, t in p["tiers"].items():
        bl = ", ".join(str(x) for x in t["blur_ladder"])
        a(f"        Tier(\"{name}\", {t['sim']}, {t['dye']}, {t['bloom']}, "
          f"{t['jacobi']}, listOf({bl}), {t['fps']}, {t['walkers']}),")
    a("    ).associateBy { it.name }")
    a("")
    dg = p["degrade"]
    a("    // --- adaptive degrade ladder ---")
    a(f"    const val degrade_miss_ratio = {kflt(dg['miss_ratio'])}")
    a(f"    const val degrade_hysteresis_s = {kflt(dg['hysteresis_s'])}")
    a(f"    const val degrade_recover_s = {kflt(dg['recover_s'])}")
    steps = dg["steps"]
    a(f"    const val degrade_jacobi = {int(steps[0]['jacobi'])}")
    a(f"    val degrade_blur_ladder = listOf({', '.join(str(x) for x in steps[1]['blur_ladder'])})")
    a(f"    const val degrade_sim_scale = {kflt(steps[2]['sim_scale'])}")
    a("}")
    a("")

    out.parent.mkdir(parents=True, exist_ok=True)
    out.write_text("\n".join(lines))
    print(f"wrote {out} (params {h})")

    # Snapshot the canonical JSON into the module's test resources so the
    # freshness test also runs inside the builder container (which mounts
    # only android-tv/). Written by the same tool run that emits
    # FluidParams.kt, so the two can never drift from each other.
    res = (repo / "android-tv" / "visualizer-core" / "src" / "test"
           / "resources" / "gen5-fluid")
    res.mkdir(parents=True, exist_ok=True)
    (res / "params.json").write_bytes(src.read_bytes())
    print(f"wrote {res / 'params.json'}")


def write_kotlin_materials(root, src):
    """Emit FluidMaterials.kt — every shipped material as a param overlay.

    The rig compiles one material per binary; the Android host picks one at
    runtime, so all overlays ship together. Each material is a FluidMaterial
    whose fields default to the canonical FluidParams value, so the
    generated code lists EXACTLY the keys the material overrides — the
    Kotlin mirrors material_params.json line for line, and a key nobody
    overrides cannot silently drift from canonical.
    """
    repo = src.resolve().parent.parent.parent
    pkg = (repo / "android-tv" / "visualizer-core" / "src" / "main" / "java"
           / "com" / "sendspin" / "visualizer" / "fluid")
    if not pkg.parent.exists():
        print(f"skip Kotlin materials emit ({pkg} not found)")
        return

    canon = json.loads(src.read_bytes())
    sim, disp, cd = canon["sim"], canon["display"], canon["conductor"]
    int_keys = {"walker_count", "walker_count_low", "pulse_arms",
                "pulse_arms_low", "burst_splats_min", "burst_splats_max"}

    # The field list of FluidMaterial: everything a material may override.
    # Ordered canonical-key-first, then hook defaults, matching the header.
    scalar_fields = []   # (key, is_int)
    array_fields = []    # key (display float3s)
    for k in sim:
        scalar_fields.append((k, False))
    for k in SIM_HOOK_DEFAULTS:
        if k not in sim:
            scalar_fields.append((k, False))
    for k, v in disp.items():
        if isinstance(v, list):
            array_fields.append(k)
        else:
            scalar_fields.append((k, False))
    for k in cd:
        scalar_fields.append((k, k in int_keys))
    for k in CONDUCTOR_HOOK_DEFAULTS:
        if k not in cd:
            scalar_fields.append((k, False))

    mats = []
    for mat_dir in sorted((root / "materials").glob("*/")):
        mj = mat_dir / "material_params.json"
        if not mj.exists():
            continue
        mraw = mj.read_bytes()
        over = json.loads(mraw)
        mid = over.get("material") or mat_dir.name
        # Guard: a material may only override these sections. Anything else
        # (tiers, degrade, audio_gains, features) is engine-wide and would
        # silently do nothing here, so fail loudly instead.
        allowed = {"material", "sim", "display", "conductor", "palettes"}
        stray = set(over) - allowed - {"_comment", "comment"}
        if stray:
            raise SystemExit(
                f"gen_params: material '{mid}' overrides non-material "
                f"section(s) {sorted(stray)} — the Android host cannot apply "
                f"those per-material. Move them to params.json or drop them.")
        mats.append((mid, over, hashlib.sha1(mraw).hexdigest()[:8]))

    lines = []
    a = lines.append
    a("// FluidMaterials.kt — GENERATED by scripts/gen5-fluid/tools/gen_params.py")
    a("// from scripts/gen5-fluid/materials/*/material_params.json.")
    a("// DO NOT EDIT — edit the JSON and re-run the tool (a freshness unit")
    a("// test recomputes every overlay hash).")
    a("package com.sendspin.visualizer.fluid")
    a("")
    a("/**")
    a(" * One fluid material: the canonical Aurora param table with a handful of")
    a(" * keys overridden, plus the display-pass shader it swaps in. Every field")
    a(" * defaults to its canonical [FluidParams] value, so a material only")
    a(" * names what it actually changes.")
    a(" */")
    a("@Suppress(\"unused\", \"ConstructorParameterNaming\")")
    a("data class FluidMaterial(")
    a("    val id: String,")
    a("    /** Catalog-facing name. */")
    a("    val label: String,")
    a("    /** Display-pass shader asset under shaders/fluid/. */")
    a("    val displayShader: String = \"display.frag\",")
    a("    /** sha1 of material_params.json; \"\" for canonical Aurora. */")
    a("    val overlayHash: String = \"\",")
    a("    val palettes: List<FluidParams.Palette> = FluidParams.palettes,")
    for f in scalar_fields:
        k, is_int = f
        a(f"    val {k}: {'Int' if is_int else 'Float'} = FluidParams.{k},")
    for k in array_fields:
        a(f"    val {k}: FloatArray = FluidParams.{k},")
    a(") {")
    a("    /** True when this material needs the hue-preserving splat ceiling. */")
    a("    val usesDyeClampHue: Boolean get() = dye_clamp_hue > 0.5f")
    a("")
    a("    /** True when the vorticity pass needs the dye texture bound. */")
    a("    val usesBuoyancy: Boolean")
    a("        get() = buoyancy_bass != 0f || buoyancy_floor != 0f || buoyancy_calm != 0f")
    a("}")
    a("")
    a("@Suppress(\"unused\")")
    a("object FluidMaterials {")
    a("    /** The canonical engine — every field at its params.json value. */")
    a("    val aurora = FluidMaterial(id = \"aurora\", label = \"Aurora Drift\")")
    a("")
    for mid, over, mhash in mats:
        label = MATERIAL_LABELS.get(mid, mid.capitalize())
        a(f"    val {mid} = FluidMaterial(")
        a(f"        id = \"{mid}\",")
        a(f"        label = \"{label}\",")
        a(f"        displayShader = \"display_{mid}.frag\",")
        a(f"        overlayHash = \"{mhash}\",")
        if "palettes" in over:
            a("        palettes = listOf(")
            for pl in over["palettes"]:
                a(f"            FluidParams.Palette(\"{pl['name']}\", "
                  f"{flt(pl['h0'])}, {flt(pl['h1'])}, {flt(pl['sat'])}),")
            a("        ),")
        for sec in ("sim", "display", "conductor"):
            for k, v in over.get(sec, {}).items():
                if isinstance(v, list):
                    a(f"        {k} = floatArrayOf({', '.join(flt(x) for x in v)}),")
                elif k in int_keys:
                    a(f"        {k} = {int(v)},")
                else:
                    a(f"        {k} = {flt(v)},")
        a("    )")
        a("")
    a("    /** Aurora first — it is the default and the catalog order. */")
    a(f"    val all = listOf(aurora, {', '.join(m[0] for m in mats)})")
    a("")
    a("    fun byId(id: String): FluidMaterial? = all.firstOrNull { it.id == id }")
    a("}")
    a("")

    out = pkg / "FluidMaterials.kt"
    out.parent.mkdir(parents=True, exist_ok=True)
    out.write_text("\n".join(lines))
    print(f"wrote {out} ({len(mats)} materials)")

    # Snapshot the overlays into test resources, same reasoning as
    # params.json above: the builder container mounts only android-tv/.
    res = (repo / "android-tv" / "visualizer-core" / "src" / "test"
           / "resources" / "gen5-fluid" / "materials")
    for mid, _, _ in mats:
        d = res / mid
        d.mkdir(parents=True, exist_ok=True)
        (d / "material_params.json").write_bytes(
            (root / "materials" / mid / "material_params.json").read_bytes())
    print(f"wrote {res} ({len(mats)} overlay snapshots)")

def sflt(x):
    s = f"{float(x):.9g}"
    if "." not in s and "e" not in s and "inf" not in s and "nan" not in s:
        s += ".0"
    return s


def emit_swift(p, h, out_path):
    """FluidParams.swift — same flat `FP.` namespace as the C++ header so
    FluidConductor.swift can stay line-for-line with fluid_conductor.h."""
    sim, disp = p["sim"], p["display"]
    ag, ft, cd, dg = p["audio_gains"], p["features"], p["conductor"], p["degrade"]
    int_cd = ("walker_count", "walker_count_low", "pulse_arms",
              "pulse_arms_low", "burst_splats_min", "burst_splats_max")

    lines = []
    a = lines.append
    a("// ABOUTME: Aurora Drift fluid-engine parameter table — GENERATED by")
    a("// ABOUTME: scripts/gen5-fluid/tools/gen_params.py from params.json. DO NOT EDIT.")
    a("//")
    a("// Edit scripts/gen5-fluid/params.json and re-run the tool; a freshness unit")
    a("// test recomputes the JSON sha1 and fails if this file is stale.")
    a("")
    a("import Foundation")
    a("")
    a("struct FluidPalette: Sendable {")
    a("    let name: String")
    a("    let h0: Float")
    a("    let h1: Float")
    a("    let sat: Float")
    a("}")
    a("")
    a("struct FluidTierSpec: Sendable {")
    a("    let name: String")
    a("    let sim: Int")
    a("    let dye: Int")
    a("    let bloom: Int")
    a("    let jacobi: Int")
    a("    let blurLadder: [Int]")
    a("    let fps: Int")
    a("    let walkers: Int")
    a("}")
    a("")
    a("// Same flat namespace as the rig's C++ `namespace FP` (fluid_params.h) so the")
    a("// conductor port stays line-for-line comparable. snake_case is intentional.")
    a("// swiftlint:disable identifier_name")
    a("enum FP {")
    a(f'    static let params_hash = "{h}"')
    a("")
    for k, v in sim.items():
        a(f"    static let {k}: Float = {sflt(v)}")
    for k, v in SIM_HOOK_DEFAULTS.items():
        if k not in sim:
            a(f"    static let {k}: Float = {sflt(v)} // hook default (Aurora behavior)")
    for k, v in disp.items():
        if isinstance(v, list):
            a(f"    static let {k}: [Float] = [{', '.join(sflt(x) for x in v)}]")
        else:
            a(f"    static let {k}: Float = {sflt(v)}")
    for k, v in ag.items():
        a(f"    static let gain_{k}: Float = {sflt(v)}")
    for k, v in ft.items():
        if k == "spectrum_bins":
            a(f"    static let {k}: Int = {int(v)}")
        else:
            a(f"    static let {k}: Float = {sflt(v)}")
    for k, v in cd.items():
        if k in int_cd:
            a(f"    static let {k}: Int = {int(v)}")
        else:
            a(f"    static let {k}: Float = {sflt(v)}")
    for k, v in CONDUCTOR_HOOK_DEFAULTS.items():
        if k not in cd:
            a(f"    static let {k}: Float = {sflt(v)} // hook default (Aurora behavior)")
    a("")
    a(f"    static let palette_count = {len(p['palettes'])}")
    a("    static let palettes: [FluidPalette] = [")
    for pl in p["palettes"]:
        a(f'        FluidPalette(name: "{pl["name"]}", h0: {sflt(pl["h0"])}, '
          f'h1: {sflt(pl["h1"])}, sat: {sflt(pl["sat"])}),')
    a("    ]")
    a("")
    a("    static let tiers: [FluidTierSpec] = [")
    for name, t in p["tiers"].items():
        bl = ", ".join(str(x) for x in t["blur_ladder"])
        a(f'        FluidTierSpec(name: "{name}", sim: {t["sim"]}, dye: {t["dye"]}, '
          f'bloom: {t["bloom"]}, jacobi: {t["jacobi"]}, blurLadder: [{bl}], '
          f'fps: {t["fps"]}, walkers: {t["walkers"]}),')
    a("    ]")
    a("")
    a("    static func tier(named name: String) -> FluidTierSpec? {")
    a("        tiers.first { $0.name == name }")
    a("    }")
    a("")
    a("    // Adaptive degrade ladder (design §2.4): host-side, hysteresis-gated.")
    a(f"    static let degrade_miss_ratio: Float = {sflt(dg['miss_ratio'])}")
    a(f"    static let degrade_hysteresis_s: Float = {sflt(dg['hysteresis_s'])}")
    a(f"    static let degrade_recover_s: Float = {sflt(dg['recover_s'])}")
    a(f"    static let degrade_step_jacobi: Int = {int(dg['steps'][0]['jacobi'])}")
    a("    static let degrade_step_blur_ladder: [Int] = "
      f"[{', '.join(str(x) for x in dg['steps'][1]['blur_ladder'])}]")
    a(f"    static let degrade_step_sim_scale: Float = {sflt(dg['steps'][2]['sim_scale'])}")
    a("}")
    a("// swiftlint:enable identifier_name")
    a("")
    out_path.write_text("\n".join(lines))
    print(f"wrote {out_path} (params {h})")


def emit_swift_materials(root, src, out_path):
    """FluidMaterials.swift — every shipped material as a param overlay.

    The rig compiles one material per binary; the tvOS host picks one at
    runtime, so all overlays ship together. Each material is a FluidMaterial
    whose init defaults every field to the canonical FP value, so the
    generated code lists EXACTLY the keys the material overrides.
    """
    canon = json.loads(src.read_bytes())
    sim, disp, cd = canon["sim"], canon["display"], canon["conductor"]
    int_cd = ("walker_count", "walker_count_low", "pulse_arms",
              "pulse_arms_low", "burst_splats_min", "burst_splats_max")

    scalar_fields = []   # (key, swift_type)
    array_fields = []
    for k in sim:
        scalar_fields.append((k, "Float"))
    for k in SIM_HOOK_DEFAULTS:
        if k not in sim:
            scalar_fields.append((k, "Float"))
    for k, v in disp.items():
        if isinstance(v, list):
            array_fields.append(k)
        else:
            scalar_fields.append((k, "Float"))
    for k in cd:
        scalar_fields.append((k, "Int" if k in int_cd else "Float"))
    for k in CONDUCTOR_HOOK_DEFAULTS:
        if k not in cd:
            scalar_fields.append((k, "Float"))

    mats = []
    for mat_dir in sorted((root / "materials").glob("*/")):
        mj = mat_dir / "material_params.json"
        if not mj.exists():
            continue
        mraw = mj.read_bytes()
        over = json.loads(mraw)
        mid = over.get("material") or mat_dir.name
        allowed = {"material", "sim", "display", "conductor", "palettes"}
        stray = set(over) - allowed - {"_comment", "comment"}
        if stray:
            raise SystemExit(
                f"gen_params: material '{mid}' overrides non-material "
                f"section(s) {sorted(stray)} — the tvOS host cannot apply "
                f"those per-material. Move them to params.json or drop them.")
        mats.append((mid, over, hashlib.sha1(mraw).hexdigest()[:8]))

    lines = []
    a = lines.append
    a("// ABOUTME: Fluid material overlays — GENERATED by")
    a("// ABOUTME: scripts/gen5-fluid/tools/gen_params.py from materials/*/material_params.json.")
    a("//")
    a("// A material is the canonical Aurora param table with a handful of keys")
    a("// overridden, plus the display-pass shader it swaps in. Every field")
    a("// defaults to its canonical FP value, so a material only names what it")
    a("// actually changes. DO NOT EDIT — edit the JSON and re-run the tool.")
    a("")
    a("import Foundation")
    a("")
    a("// swiftlint:disable identifier_name")
    a("struct FluidMaterial: Sendable {")
    a("    let id: String")
    a("    /// Catalog-facing name.")
    a("    let label: String")
    a("    /// Display-pass shader under Shaders/fluid/.")
    a("    let displayShader: String")
    a("    /// sha1 of material_params.json; \"\" for canonical Aurora.")
    a("    let overlayHash: String")
    a("    let palettes: [FluidPalette]")
    for k, t in scalar_fields:
        a(f"    let {k}: {t}")
    for k in array_fields:
        a(f"    let {k}: [Float]")
    a("")
    a("    /// True when this material needs the hue-preserving splat ceiling.")
    a("    var usesDyeClampHue: Bool { dye_clamp_hue > 0.5 }")
    a("")
    a("    /// True when the vorticity pass needs the dye texture bound.")
    a("    var usesBuoyancy: Bool {")
    a("        buoyancy_bass != 0 || buoyancy_floor != 0 || buoyancy_calm != 0")
    a("    }")
    a("")
    a("    init(")
    a("        id: String,")
    a("        label: String,")
    a("        displayShader: String = \"display.frag\",")
    a("        overlayHash: String = \"\",")
    a("        palettes: [FluidPalette] = FP.palettes,")
    inits = [f"        {k}: {t} = FP.{k}" for k, t in scalar_fields]
    inits += [f"        {k}: [Float] = FP.{k}" for k in array_fields]
    a(",\n".join(inits))
    a("    ) {")
    a("        self.id = id")
    a("        self.label = label")
    a("        self.displayShader = displayShader")
    a("        self.overlayHash = overlayHash")
    a("        self.palettes = palettes")
    for k, _ in scalar_fields:
        a(f"        self.{k} = {k}")
    for k in array_fields:
        a(f"        self.{k} = {k}")
    a("    }")
    a("}")
    a("")
    a("enum FluidMaterials {")
    a("    /// The canonical engine — every field at its params.json value.")
    a("    static let aurora = FluidMaterial(id: \"aurora\", label: \"Aurora Drift\")")
    a("")
    for mid, over, mhash in mats:
        label = MATERIAL_LABELS.get(mid, mid.capitalize())
        a(f"    static let {mid} = FluidMaterial(")
        args = [f'        id: "{mid}"', f'        label: "{label}"',
                f'        displayShader: "display_{mid}.frag"',
                f'        overlayHash: "{mhash}"']
        if "palettes" in over:
            pal = ["        palettes: ["]
            for pl in over["palettes"]:
                pal.append(f'            FluidPalette(name: "{pl["name"]}", '
                           f'h0: {sflt(pl["h0"])}, h1: {sflt(pl["h1"])}, '
                           f'sat: {sflt(pl["sat"])}),')
            pal.append("        ]")
            args.append("\n".join(pal))
        # Swift requires init arguments in DECLARATION order, so the
        # overrides are sorted by their position in the field list rather
        # than emitted in whatever order the JSON happens to use.
        order = {k: i for i, (k, _) in enumerate(scalar_fields)}
        order.update({k: len(scalar_fields) + i for i, k in enumerate(array_fields)})
        overrides = []
        for sec in ("sim", "display", "conductor"):
            for k, v in over.get(sec, {}).items():
                if k not in order:
                    raise SystemExit(
                        f"gen_params: material '{mid}' overrides unknown key "
                        f"'{k}' in section '{sec}'")
                if isinstance(v, list):
                    overrides.append((order[k], f"        {k}: [{', '.join(sflt(x) for x in v)}]"))
                elif k in int_cd:
                    overrides.append((order[k], f"        {k}: {int(v)}"))
                else:
                    overrides.append((order[k], f"        {k}: {sflt(v)}"))
        args += [text for _, text in sorted(overrides)]
        a(",\n".join(args))
        a("    )")
        a("")
    a("    /// Aurora first — it is the default and the catalog order.")
    a(f"    static let all: [FluidMaterial] = [aurora, {', '.join(m[0] for m in mats)}]")
    a("")
    a("    static func byId(_ id: String) -> FluidMaterial? {")
    a("        all.first { $0.id == id }")
    a("    }")
    a("}")
    a("// swiftlint:enable identifier_name")
    a("")
    out_path.write_text("\n".join(lines))
    print(f"wrote {out_path} ({len(mats)} materials)")

if __name__ == "__main__":
    main()
