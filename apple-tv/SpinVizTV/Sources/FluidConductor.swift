// ABOUTME: Aurora Drift fluid-engine conductor — pure Swift port of the canonical
// ABOUTME: C++ conductor (scripts/gen5-fluid/harness/fluid_conductor.h), golden-vector-tested.
//
// The conductor is the music→fluid translation layer (design doc §3): it consumes
// conditioned analysis-rate audio features and emits per-frame SplatCommands
// (voice-walker drag-paint, beat tap-pulses, transient bursts) plus FrameDrives
// (curl strength, velocity/dye dissipation). Deterministic under a seeded RNG;
// scripts/gen5-fluid/test_vectors.json (generated from the C++ implementation the
// gpu-rig rig scored) is the cross-platform contract — FluidConductorTests replays it.
//
// No GL, no audio, Foundation only. Keep this file line-for-line comparable with
// fluid_conductor.h: same op order, same float32 math, same FP.* names.

import Foundation

/// One splat command: velocity add-splat + dye add-splat at (x, y).
struct FluidSplat: Sendable {
    var x: Float          // UV
    var y: Float
    var dx: Float         // velocity add, sim-grid cells/s
    var dy: Float
    var r: Float          // dye add (already intensity-scaled)
    var g: Float
    var b: Float
    var radiusScale: Float // multiplies mat.splat_radius
}

struct FluidFrameDrives: Sendable {
    var curl: Float
    var velDiss: Float
    var dyeDiss: Float
    /// Density-proportional vertical body force for the vorticity pass
    /// (the smoke material's buoyancy hook; 0 = off = Aurora behavior).
    var buoy: Float = 0
}

/// Conditioned analysis-rate features (design §3.1) — the conductor's whole world.
struct FluidFrameFeatures: Sendable {
    var nE: Float = 0
    var nB: Float = 0
    var nM: Float = 0
    var nT: Float = 0
    var nS: Float = 0
    var nP: Float = 0
    var cent: Float = 0.3
    var nFlux: Float = 0
    var beatEdge: Bool = false
}

/// xorshift32 — bit-identical to the rig's `Rng` (fluid_conductor.h).
struct FluidRng: Sendable {
    private var s: UInt32

    init(seed: UInt32) {
        s = seed != 0 ? seed : 0x9e37_79b9
    }

    mutating func next() -> Float {
        s ^= s << 13
        s ^= s >> 17
        s ^= s << 5
        return Float(s >> 8) * (1.0 / 16_777_216.0)
    }
}

/// The measured-gain audio conditioner (design §3.1): clamp(raw × gain) then a
/// gentle pow knee. Gains live in params.json → FluidParams.swift.
enum FluidConditioner {
    static func shape(_ v: Float, gain: Float) -> Float {
        powf(min(max(v * gain, 0), 1), FP.gain_shape_pow)
    }

    /// Raw analysis-rate magnitudes → conditioned drives. cent/flux/beat pass
    /// through (they are already normalized by the analyzer).
    static func condition(_ a: FluidAudioFeatures, beatEdge: Bool) -> FluidFrameFeatures {
        FluidFrameFeatures(
            nE: shape(a.energy, gain: FP.gain_energy),
            nB: shape(a.bass, gain: FP.gain_bass),
            nM: shape(a.mid, gain: FP.gain_mid),
            nT: shape(a.treble, gain: FP.gain_treble),
            nS: shape(a.slowEnergy, gain: FP.gain_slow),
            nP: shape(a.phrase, gain: FP.gain_phrase),
            cent: a.centroid,
            nFlux: a.fluxRatio,
            beatEdge: beatEdge
        )
    }
}

private func clampf(_ v: Float, _ lo: Float, _ hi: Float) -> Float {
    v < lo ? lo : (v > hi ? hi : v)
}

private func mixf(_ a: Float, _ b: Float, _ t: Float) -> Float {
    a + (b - a) * t
}

/// Textbook HSV→RGB, matching the rig's `hsv2rgb` exactly.
func fluidHsvToRgb(h hIn: Float, s: Float, v: Float) -> (r: Float, g: Float, b: Float) {
    let h = hIn - floorf(hIn)
    let x = h * 6.0
    let i = Int(x)
    let f = x - Float(i)
    let p = v * (1.0 - s)
    let q = v * (1.0 - f * s)
    let t = v * (1.0 - (1.0 - f) * s)
    switch i % 6 {
    case 0: return (v, t, p)
    case 1: return (q, v, p)
    case 2: return (p, v, t)
    case 3: return (p, q, v)
    case 4: return (t, p, v)
    default: return (v, p, q)
    }
}

final class FluidConductor {
    private struct Walker {
        var x: Float = 0, y: Float = 0, t: Float = 0
        var ph0: Float = 0, ph1: Float = 0, ph2: Float = 0, ph3: Float = 0
        var hueOff: Float = 0
    }

    private var walkers: [Walker]
    private let nWalkers: Int
    private let pulseArms: Int
    private let lowTier: Bool
    private let aspect: Float // drawable aspect (w/h)
    private var rng: FluidRng

    private var leadX: Float = 0.5
    // lastSection starts at 0 so the section refractory runs from launch: the
    // silence→music ramp at startup is not a musical section change.
    private var lastPulse: Double = -1e9
    private var lastBurst: Double = -1e9
    private var lastSection: Double = 0.0
    private var silenceTimer: Float = 0
    private var calm: Float = 0
    private var tempEma: Float = 0.35

    private var slowRing: [Float]
    private var ringPos = 0
    private var ringFill = 0
    private var sectionHold: Float = 0
    private var palIndex = 0
    private var palPrev = 0
    private var palFade: Float = 1.0

    private var pending: [FluidSplat] = [] // overflow queue (splat caps)

    /// Current palette name (for logs / debugging; not used by the sim).
    var paletteName: String { mat.palettes[palIndex].name }

    /// The material whose param overlay drives this conductor. Aurora's
    /// values reproduce the original behavior exactly (the golden vectors
    /// and the rig's byte-identical Aurora TSV both pin this).
    private let mat: FluidMaterial

    init(seed: UInt32, walkers walkers_: Int, arms: Int, low: Bool, aspect aspect_: Float,
         fps: Int, mat: FluidMaterial = FluidMaterials.aurora) {
        self.mat = mat
        nWalkers = walkers_
        pulseArms = arms
        lowTier = low
        aspect = aspect_
        rng = FluidRng(seed: seed)
        slowRing = [Float](repeating: 0, count: 8 * fps)
        walkers = [Walker](repeating: Walker(), count: nWalkers)
        for i in 0..<nWalkers {
            walkers[i].t = rng.next() * 80.0
            walkers[i].ph0 = rng.next() * 6.2831853
            walkers[i].ph1 = rng.next() * 6.2831853
            walkers[i].ph2 = rng.next() * 6.2831853
            walkers[i].ph3 = rng.next() * 6.2831853
            walkers[i].hueOff = mat.walker_hue_spread * (Float(i) - 0.5 * Float(nWalkers - 1))
            let p = pathPos(i)
            walkers[i].x = p.x
            walkers[i].y = p.y
        }
    }

    // Quasi-Lissajous drift: incommensurate sin/cos products, per-walker
    // frequency detune. Same curve constants as the rig (design §3.3).
    private func pathPos(_ i: Int) -> (x: Float, y: Float) {
        let w = walkers[i]
        let d = 1.0 + 0.13 * Float(i)
        let t = w.t
        // Path window is a material hook: center/amplitude default to the
        // Aurora full-frame drift (0.5 / 0.42 / 0.38); the smoke material
        // parks its emitters low and lets buoyancy carry the field upward.
        let x = mat.walker_x_center
            + mat.walker_x_amp * sinf(0.53 * d * t + w.ph0) * cosf(0.211 * d * t + w.ph1)
        let y = mat.walker_y_center
            + mat.walker_y_amp * cosf(0.437 * d * t + w.ph2) * sinf(0.293 * d * t + w.ph3)
        return (x, y)
    }

    private func paletteWindow() -> (h0: Float, h1: Float, sat: Float) {
        let a = mat.palettes[palPrev]
        let b = mat.palettes[palIndex]
        return (mixf(a.h0, b.h0, palFade), mixf(a.h1, b.h1, palFade), mixf(a.sat, b.sat, palFade))
    }

    private func dyeColor(_ u: Float, _ intensity: Float) -> (r: Float, g: Float, b: Float) {
        let (h0, h1, sat) = paletteWindow()
        // Material hook (default 0 = Aurora): quantize the window position
        // into N discrete ink registers — 2-3 inks chosen by spectral
        // register, never a rainbow.
        var uq = u
        if mat.hue_quantize > 0.5 {
            let n = floorf(mat.hue_quantize + 0.5)
            uq = (floorf(clampf(uq, 0.0, 0.999) * n) + 0.5) / n
        }
        let shift = clampf((tempEma - 0.35) * 2.0 * mat.temp_drift, -mat.temp_drift, mat.temp_drift)
        let uu = clampf(uq, 0.0, 1.0)
        let h = h0 + (h1 - h0) * uu + shift
        // Material hooks (both default 0 = Aurora): ramp saturation down
        // toward the h0 end (buys a near-white register — every acrylic pour
        // has titanium white in it) and value down toward the h1 end, so a
        // quantized palette reads ivory / pigment / deep vein.
        let satEff = sat * (1.0 - mat.hue_sat_ramp * (1.0 - uu))
        var (r, g, b) = fluidHsvToRgb(h: h, s: satEff, v: 1.0 - mat.hue_value_ramp * uu)
        r *= intensity
        g *= intensity
        b *= intensity
        return (r, g, b)
    }

    /// Material hook (default emberMix 0 = Aurora): blend the dye toward a
    /// fixed ember tint. Smoke uses this on beat pulses and bursts so
    /// fresh-injected density reads as glowing embers that cool into the
    /// monochrome mass as the dye advects and mixes.
    private func dyeColorEmber(_ u: Float, _ intensity: Float,
                               _ emberMix: Float) -> (r: Float, g: Float, b: Float) {
        var (r, g, b) = dyeColor(u, intensity)
        if emberMix > 0.0 {
            let e = fluidHsvToRgb(h: mat.ember_hue, s: mat.ember_sat, v: 1.0)
            r = mixf(r, e.r * intensity, emberMix)
            g = mixf(g, e.g * intensity, emberMix)
            b = mixf(b, e.b * intensity, emberMix)
        }
        return (r, g, b)
    }

    /// One conductor step: consume this frame's features, emit splats + drives.
    func frame(_ f: FluidFrameFeatures, dt: Float, simTime: Double,
               into out: inout [FluidSplat]) -> FluidFrameDrives {
        out.removeAll(keepingCapacity: true)

        // ---- silence / calm profile (design §3.4) ------------------------
        if f.nS < mat.silence_slow_gate { silenceTimer += dt } else { silenceTimer = 0 }
        let calmTarget: Float = silenceTimer > mat.silence_delay ? 1.0 : 0.0
        calm += (calmTarget - calm) * clampf(dt / (mat.silence_blend / 3.0), 0.0, 1.0)

        // ---- temperature drift + section detection -----------------------
        tempEma += (f.nS - tempEma) * clampf(dt / mat.temp_tau, 0.0, 1.0)
        let lagN = slowRing.count
        let lagged = slowRing[ringPos]
        slowRing[ringPos] = f.nS
        ringPos = (ringPos + 1) % lagN
        if ringFill < lagN { ringFill += 1 }
        if ringFill >= lagN && abs(f.nS - lagged) > mat.section_gate {
            sectionHold += dt
        } else {
            sectionHold = 0
        }
        if sectionHold > mat.section_hold && simTime - lastSection > Double(mat.section_refractory) {
            lastSection = simTime
            sectionHold = 0
            palPrev = palIndex
            palIndex = (palIndex + 1) % mat.palettes.count
            palFade = 0.0
        }
        palFade = clampf(palFade + dt / mat.palette_fade, 0.0, 1.0)

        // ---- drives ------------------------------------------------------
        // Velocity dissipation follows FAST energy (smoothstepped nEnergy) so
        // the field visibly settles within ~1 s of the music stopping; dye
        // dissipation follows the slower of nEnergy/nSlow so color lingers
        // through quiet passages. (Deviation from the design doc's pure-nSlow
        // mapping — tuned on the rig, see scripts/gen5-fluid/report/.)
        let t01 = clampf((f.nE - mat.vel_level_lo) / (mat.vel_level_hi - mat.vel_level_lo), 0.0, 1.0)
        let velLevel = t01 * t01 * (3.0 - 2.0 * t01)
        // Material hook (default 0.5 = Aurora): how much nSlow may hold dye
        // dissipation up after the music stops. A medium that SETS — poured
        // acrylic — wants the pigment to stop dead, so marble weights it 0.
        let d01 = clampf((max(f.nE, mat.dye_level_slow_weight * f.nS) - 0.1) / 0.25, 0.0, 1.0)
        let dyeLevel = d01 * d01 * (3.0 - 2.0 * d01)
        let drives = FluidFrameDrives(
            curl: mixf(mixf(mat.curl_min, mat.curl_max, f.nB), mat.calm_curl, calm),
            velDiss: mixf(mixf(mat.vel_dissipation_calm, mat.vel_dissipation_loud, velLevel),
                          mat.vel_dissipation_calm, calm),
            dyeDiss: mixf(mixf(mat.dye_dissipation_calm, mat.dye_dissipation_loud, dyeLevel),
                          mat.dye_dissipation_calm, calm),
            // Buoyancy rides bass (smoke hook; all-zero = Aurora, off): the
            // floor keeps a laminar rise alive between beats, bass billows
            // it, and the calm profile drops to thread-lift in silence.
            buoy: mixf(mat.buoyancy_floor + (mat.buoyancy_bass - mat.buoyancy_floor) * f.nB,
                       mat.buoyancy_calm, calm)
        )

        // ---- drag-paint: voice-walkers -----------------------------------
        // Material hook (default 0 = Aurora's nMid): walker_speed_slow_weight
        // shifts the fold-rate source toward sustained energy — geologic
        // materials fold with the arc of the track, not the arrangement.
        let melodic = mixf(f.nM, f.nS, mat.walker_speed_slow_weight)
        let speed = (mat.walker_speed_base + mat.walker_speed_music * melodic)
                  * mixf(1.0, mat.calm_speed, calm)
        let forceScale = mat.splat_force
                       * (mat.walker_force_floor + mat.walker_force_music * f.nE)
                       * (1.0 + mat.walker_force_bass * f.nB)
                       * mixf(1.0, mat.calm_speed, calm)
        let intensity = mixf(mat.walker_dye_floor + mat.walker_dye_music * f.nE
                             + mat.dye_bias_slow * f.nS,
                             mat.calm_intensity, calm)

        let centX = 0.15 + 0.7 * f.cent
        leadX += (centX - leadX) * (1.0 - expf(-dt / mat.lead_spring_tau))

        var ySum: Float = 0
        for i in 0..<nWalkers {
            walkers[i].t += dt * speed
            walkers[i].hueOff += dt * 0.008 // slow per-walker drift
            var (nx, ny) = pathPos(i)
            if i == 0 { nx = mixf(nx, leadX, mat.lead_centroid_pull) }
            var dx = nx - walkers[i].x
            var dy = ny - walkers[i].y
            if aspect > 1.0 { dy /= aspect } else { dx *= aspect }
            walkers[i].x = nx
            walkers[i].y = ny
            ySum += ny

            // Material hook (default 99 = everyone paints = Aurora): in deep
            // calm only the first calm_walkers walkers keep injecting — the
            // smoke material's "one or two laminar threads" silence look.
            // NOTE the walker state above advances BEFORE this gate, so a
            // resting walker still drifts and rejoins in phase.
            if calm > 0.7 && Float(i) >= mat.calm_walkers { continue }

            let (r, g, b) = dyeColor(f.cent + walkers[i].hueOff, intensity)
            // Material hook (default 1.0 = Aurora's fixed radius): narrow the
            // emitter as the calm profile takes over, so a silent source draws
            // a thin thread instead of restamping one fat Gaussian.
            let rs = mixf(1.0, mat.walker_radius_calm, calm)
            out.append(FluidSplat(x: nx, y: ny, dx: dx * forceScale, dy: dy * forceScale,
                                  r: r, g: g, b: b, radiusScale: rs))
        }
        let walkerY = ySum / Float(nWalkers)

        // ---- tap-pulse: beat → radial arms at the lead walker ------------
        if f.beatEdge && calm < 0.5 && simTime - lastPulse > Double(mat.pulse_refractory) {
            lastPulse = simTime
            let strength = mat.pulse_strength_base + mat.pulse_strength_bass * f.nB
            if mat.pulse_edge > 0.5 {
                // Material hook (default off = Aurora radial splash): the beat
                // is a subtle POUR at the top edge — a narrow fan of
                // inward-aimed splats whose x follows the melody (spectral
                // centroid), like paint tipped onto the canvas rim (marble).
                let ex = clampf(0.15 + 0.7 * f.cent + (rng.next() - 0.5) * 0.12, 0.06, 0.94)
                for k in 0..<pulseArms {
                    let frac = pulseArms > 1
                        ? Float(k) / Float(pulseArms - 1) - 0.5 : 0.0
                    let ang = -1.5707963 + mat.pulse_edge_spread * frac
                        + (rng.next() - 0.5) * 0.15
                    let force = mixf(mat.pulse_force_min, mat.pulse_force_max,
                                     rng.next()) * strength
                    let (r, g, b) = dyeColor(f.cent + walkers[0].hueOff,
                                             intensity * mat.pulse_dye_dim * strength)
                    out.append(FluidSplat(x: clampf(ex + 0.05 * frac, 0.03, 0.97), y: 0.96,
                                          dx: cosf(ang) * force,
                                          dy: sinf(ang) * force, // downward into the frame
                                          r: r, g: g, b: b,
                                          radiusScale: mat.pulse_radius_scale * strength))
                }
            } else {
                for k in 0..<pulseArms {
                    let ang = 6.2831853 * Float(k) / Float(pulseArms) + rng.next() * 0.5
                    let force = mixf(mat.pulse_force_min, mat.pulse_force_max, rng.next()) * strength
                    let (r, g, b) = dyeColorEmber(f.cent + walkers[0].hueOff,
                                                  intensity * mat.pulse_dye_dim * strength,
                                                  mat.pulse_ember)
                    out.append(FluidSplat(x: walkers[0].x, y: walkers[0].y,
                                          dx: cosf(ang) * force, dy: sinf(ang) * force,
                                          r: r, g: g, b: b,
                                          radiusScale: mat.pulse_radius_scale * strength))
                }
            }
        }

        // ---- burst: big transient reseeds the field ----------------------
        if f.nFlux > mat.burst_flux_gate && f.nE > mat.burst_energy_gate &&
            calm < 0.5 && simTime - lastBurst > Double(mat.burst_refractory) {
            lastBurst = simTime
            let n = mat.burst_splats_min +
                Int(rng.next() * Float(mat.burst_splats_max - mat.burst_splats_min + 1))
            for k in 0..<n {
                let ang = rng.next() * 6.2831853
                let rad = sqrtf(rng.next()) * mat.burst_disc_radius
                let x = clampf(centX + cosf(ang) * rad, 0.05, 0.95)
                let y = clampf(walkerY + sinf(ang) * rad / aspect, 0.05, 0.95)
                let dx = (rng.next() * 2.0 - 1.0) * mat.burst_vel * f.nE
                let dy = (rng.next() * 2.0 - 1.0) * mat.burst_vel * f.nE
                let (r, g, b) = dyeColorEmber(f.cent + (rng.next() - 0.5) * 0.4,
                                              mat.burst_dye, mat.burst_ember)
                let c = FluidSplat(x: x, y: y, dx: dx, dy: dy, r: r, g: g, b: b,
                                   radiusScale: mat.burst_radius_scale)
                // Bursts split across 2 frames on LOW (splat cap discipline).
                if lowTier && k >= n / 2 { pending.append(c) } else { out.append(c) }
            }
        }

        // drain the overflow queue within the per-frame cap
        var budget = nWalkers + pulseArms + (lowTier ? 8 : 16) - out.count
        while !pending.isEmpty && budget > 0 {
            budget -= 1
            out.append(pending.removeFirst())
        }
        return drives
    }
}
