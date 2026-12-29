// ABOUTME: Fluid-engine tier selection (model string → params tier), grid sizing,
// ABOUTME: and the adaptive degrade ladder. Pure Foundation — unit-tested.
//
// Tier selection mirrors DeviceTier's projectM mesh mapping (design doc §2.4):
// only the A8-era Apple TV HD ("AppleTV5,x") gets the conservative `tvos_hd`
// tier; every 4K model, unknown FUTURE models, and the simulator ("arm64" /
// "x86_64") get `tvos_4k`. Tier numbers live in scripts/gen5-fluid/params.json
// (→ generated FluidParams.swift), never in code.

import Foundation

enum FluidTier {
    /// params.json tier key for a hardware model identifier (`utsname.machine`).
    static func tierName(forModel model: String) -> String {
        model.hasPrefix("AppleTV5,") ? "tvos_hd" : "tvos_4k"
    }

    /// The full tier spec for a model. The force-unwrap-free fallback can only
    /// trigger if params.json ever dropped a tvOS tier — FluidParamsTests pins both.
    static func spec(forModel model: String) -> FluidTierSpec {
        FP.tier(named: tierName(forModel: model))
            ?? FluidTierSpec(name: "tvos_hd", sim: 112, dye: 640, bloom: 128,
                             jacobi: 14, blurLadder: [1, 2], fps: 30, walkers: 3)
    }

    /// `getResolution(n)` semantics (design §2.4): `n` is the SHORT dimension of
    /// the grid; the long dimension scales with the drawable aspect. Port of the
    /// rig's `get_res` (fluid_gate.cpp).
    static func gridSize(short n: Int, drawableWidth dw: Int, drawableHeight dh: Int)
        -> (width: Int, height: Int) {
        guard dw > 0, dh > 0 else { return (n, n) }
        var aspect = Float(dw) / Float(dh)
        if aspect < 1.0 { aspect = 1.0 / aspect }
        let mn = n
        let mx = Int((Float(n) * aspect).rounded())
        return dw > dh ? (mx, mn) : (mn, mx)
    }
}

/// Adaptive degrade ladder (design §2.4): if sustained frame time misses the
/// target by more than `degrade_miss_ratio`, step down after `hysteresis_s` of
/// continuous missing; recover one step after `recover_s` of continuous headroom.
///
///   level 0: full tier      level 1: Jacobi → degrade_step_jacobi
///   level 2: + blur ladder → degrade_step_blur_ladder
///   level 3: + sim res × degrade_step_sim_scale (host rebuilds sim FBOs)
///
/// Pure accumulation over reported frame times — no clocks — so it's testable.
struct FluidDegradeLadder {
    static let maxLevel = 3

    private(set) var level = 0
    private var missAccum: Float = 0
    private var okAccum: Float = 0

    /// Report one rendered frame. `frameTime` is the measured wall duration,
    /// `target` = 1/tier.fps. Returns the new level when it changed, else nil.
    mutating func update(frameTime: Float, target: Float) -> Int? {
        let missed = frameTime > target * (1.0 + FP.degrade_miss_ratio)
        if missed {
            missAccum += frameTime
            okAccum = 0
        } else {
            okAccum += max(frameTime, 0)
            missAccum = 0
        }
        if missAccum >= FP.degrade_hysteresis_s && level < Self.maxLevel {
            level += 1
            missAccum = 0
            okAccum = 0
            return level
        }
        if okAccum >= FP.degrade_recover_s && level > 0 {
            level -= 1
            okAccum = 0
            return level
        }
        return nil
    }

    /// Effective per-frame numbers for a ladder level over a base tier.
    func jacobi(for tier: FluidTierSpec) -> Int {
        level >= 1 ? min(FP.degrade_step_jacobi, tier.jacobi) : tier.jacobi
    }

    func blurLadder(for tier: FluidTierSpec) -> [Int] {
        level >= 2 ? FP.degrade_step_blur_ladder : tier.blurLadder
    }

    func simScale() -> Float {
        level >= 3 ? FP.degrade_step_sim_scale : 1.0
    }
}
