package com.sendspin.visualizer.fluid

import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.exp
import kotlin.math.floor
import kotlin.math.max
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * Aurora Drift music conductor — pure Kotlin, NO GL. Line-for-line port of
 * the C++ reference conductor in `scripts/gen5-fluid/harness/fluid_gate.cpp`
 * (the rig-tuned implementation), verified against the shared golden vectors
 * in `scripts/gen5-fluid/params/test_vectors.json`.
 *
 * Deterministic given the seeded xorshift RNG: same seed + same feature
 * trace = same SplatCommand stream on every platform (design doc §3/§6.1).
 *
 * Clean-room provenance: written from the design doc + published math only
 * (see scripts/gen5-fluid/README.md).
 */
class FluidConductor(
    seed: Int,
    private val nWalkers: Int,
    private val pulseArms: Int,
    private val lowTier: Boolean,
    /** Drawable aspect (w/h). */
    private val aspect: Float,
    fps: Int,
    /**
     * The material whose param overlay drives this conductor. Defaults to
     * canonical Aurora, whose every hook value reproduces the original
     * behavior exactly (the shared golden vectors pin this).
     */
    private val mat: FluidMaterial = FluidMaterials.aurora,
) {

    /** One splat injection: position + velocity add + dye add + radius scale. */
    data class SplatCmd(
        val x: Float, val y: Float,
        val dx: Float, val dy: Float,
        val r: Float, val g: Float, val b: Float,
        val radiusScale: Float,
    )

    /** Per-frame sim drives. */
    data class FrameDrives(
        var curl: Float = FluidParams.curl_min,
        var velDiss: Float = FluidParams.vel_dissipation_calm,
        var dyeDiss: Float = FluidParams.dye_dissipation_calm,
        /** Vertical body force for the vorticity pass; 0 = off (Aurora). */
        var buoy: Float = 0f,
    )

    /** Conditioned analysis-rate features (design §3.1). */
    data class Features(
        val nE: Float = 0f,
        val nB: Float = 0f,
        val nM: Float = 0f,
        val nT: Float = 0f,
        val nS: Float = 0f,
        val nP: Float = 0f,
        val cent: Float = 0.3f,
        val nFlux: Float = 0f,
        val beatEdge: Boolean = false,
    )

    /** xorshift32 — bit-exact match with the rig's Rng. */
    internal class Rng(seed: Int) {
        private var s: Int = if (seed != 0) seed else 0x9e3779b9.toInt()

        fun next(): Float {
            s = s xor (s shl 13)
            s = s xor (s ushr 17)
            s = s xor (s shl 5)
            return (s ushr 8) * (1.0f / 16777216.0f)
        }
    }

    private class Walker {
        var x = 0f; var y = 0f; var t = 0f
        var ph0 = 0f; var ph1 = 0f; var ph2 = 0f; var ph3 = 0f
        var hueOff = 0f
    }

    private val rng = Rng(seed)
    private val walkers = Array(nWalkers) { Walker() }

    private var leadX = 0.5f

    // lastSection starts at 0 so the section refractory runs from launch: the
    // silence->music ramp at startup is not a musical section change.
    private var lastPulse = -1e9
    private var lastBurst = -1e9
    private var lastSection = 0.0
    private var silenceTimer = 0f
    private var calm = 0f
    private var tempEma = 0.35f

    private val slowRing = FloatArray(8 * fps)
    private var ringPos = 0
    private var ringFill = 0
    private var sectionHold = 0f
    var palIndex = 0
        private set
    private var palPrev = 0
    var palFade = 1.0f
        private set

    private val pending = ArrayDeque<SplatCmd>()

    init {
        for (i in 0 until nWalkers) {
            val w = walkers[i]
            w.t = rng.next() * 80.0f
            w.ph0 = rng.next() * TAU
            w.ph1 = rng.next() * TAU
            w.ph2 = rng.next() * TAU
            w.ph3 = rng.next() * TAU
            w.hueOff = mat.walker_hue_spread * (i - 0.5f * (nWalkers - 1))
            val p = pathPos(i)
            w.x = p.first
            w.y = p.second
        }
    }

    /**
     * Quasi-Lissajous drift: incommensurate sin/cos products, per-walker
     * frequency detune. Our own curve constants (design §3.3).
     */
    private fun pathPos(i: Int): Pair<Float, Float> {
        val w = walkers[i]
        val d = 1.0f + 0.13f * i
        val t = w.t
        // Path window is a material hook: center/amplitude default to the
        // Aurora full-frame drift (0.5 / 0.42 / 0.38); the smoke material
        // parks its emitters low and lets buoyancy carry the field upward.
        val x = mat.walker_x_center +
            mat.walker_x_amp * sin(0.53f * d * t + w.ph0) * cos(0.211f * d * t + w.ph1)
        val y = mat.walker_y_center +
            mat.walker_y_amp * cos(0.437f * d * t + w.ph2) * sin(0.293f * d * t + w.ph3)
        return x to y
    }

    private fun paletteWindow(): Triple<Float, Float, Float> {
        val a = mat.palettes[palPrev]
        val b = mat.palettes[palIndex]
        return Triple(
            mixf(a.h0, b.h0, palFade),
            mixf(a.h1, b.h1, palFade),
            mixf(a.sat, b.sat, palFade),
        )
    }

    private fun dyeColor(u: Float, intensity: Float): FloatArray {
        val (h0, h1, sat) = paletteWindow()
        // Material hook (default 0 = Aurora): quantize the window position
        // into N discrete ink registers — 2-3 inks chosen by spectral
        // register, never a rainbow.
        var uq = u
        if (mat.hue_quantize > 0.5f) {
            val n = floor(mat.hue_quantize + 0.5f)
            uq = (floor(clampf(uq, 0.0f, 0.999f) * n) + 0.5f) / n
        }
        val shift = clampf(
            (tempEma - 0.35f) * 2.0f * mat.temp_drift,
            -mat.temp_drift, mat.temp_drift,
        )
        val uu = clampf(uq, 0.0f, 1.0f)
        val h = h0 + (h1 - h0) * uu + shift
        // Material hooks (both default 0 = Aurora): ramp saturation down
        // toward the h0 end (buys a near-white register — every acrylic pour
        // has titanium white in it) and value down toward the h1 end (dark
        // veins), so a quantized palette reads ivory / pigment / deep vein.
        val satEff = sat * (1.0f - mat.hue_sat_ramp * (1.0f - uu))
        val rgb = hsv2rgb(h, satEff, 1.0f - mat.hue_value_ramp * uu)
        rgb[0] *= intensity
        rgb[1] *= intensity
        rgb[2] *= intensity
        return rgb
    }

    /**
     * Material hook (default emberMix 0 = Aurora): blend the dye toward a
     * fixed ember tint. Smoke uses this on beat pulses and bursts so
     * fresh-injected density reads as glowing embers that cool into the
     * monochrome mass as the dye advects and mixes.
     */
    private fun dyeColorEmber(u: Float, intensity: Float, emberMix: Float): FloatArray {
        val rgb = dyeColor(u, intensity)
        if (emberMix > 0.0f) {
            val e = hsv2rgb(mat.ember_hue, mat.ember_sat, 1.0f)
            rgb[0] = mixf(rgb[0], e[0] * intensity, emberMix)
            rgb[1] = mixf(rgb[1], e[1] * intensity, emberMix)
            rgb[2] = mixf(rgb[2], e[2] * intensity, emberMix)
        }
        return rgb
    }

    /**
     * Advance one frame: consume conditioned features, emit splat commands
     * into [out] (cleared first) and update [drives] in place.
     */
    fun frame(f: Features, dt: Float, simTime: Double, out: MutableList<SplatCmd>, drives: FrameDrives) {
        out.clear()

        // ---- silence / calm profile (design §3.4) ------------------------
        if (f.nS < mat.silence_slow_gate) silenceTimer += dt else silenceTimer = 0f
        val calmTarget = if (silenceTimer > mat.silence_delay) 1.0f else 0.0f
        calm += (calmTarget - calm) * clampf(dt / (mat.silence_blend / 3.0f), 0.0f, 1.0f)

        // ---- temperature drift + section detection -----------------------
        tempEma += (f.nS - tempEma) * clampf(dt / mat.temp_tau, 0.0f, 1.0f)
        val lagN = slowRing.size
        val lagged = slowRing[ringPos]
        slowRing[ringPos] = f.nS
        ringPos = (ringPos + 1) % lagN
        if (ringFill < lagN) ++ringFill
        if (ringFill >= lagN && abs(f.nS - lagged) > mat.section_gate) {
            sectionHold += dt
        } else {
            sectionHold = 0f
        }
        if (sectionHold > mat.section_hold &&
            simTime - lastSection > mat.section_refractory
        ) {
            lastSection = simTime
            sectionHold = 0f
            palPrev = palIndex
            palIndex = (palIndex + 1) % mat.palettes.size
            palFade = 0.0f
        }
        palFade = clampf(palFade + dt / mat.palette_fade, 0.0f, 1.0f)

        // ---- drives ------------------------------------------------------
        // Velocity dissipation follows FAST energy (smoothstepped nEnergy) so
        // the field visibly settles within ~1 s of the music stopping; dye
        // dissipation follows the slower of nEnergy/nSlow so color lingers
        // through quiet passages. (Tuned deviation from the doc's pure-nSlow
        // mapping — see scripts/gen5-fluid/report/TUNING-REPORT.md.)
        val t01 = clampf(
            (f.nE - mat.vel_level_lo) / (mat.vel_level_hi - mat.vel_level_lo),
            0.0f, 1.0f,
        )
        val velLevel = t01 * t01 * (3.0f - 2.0f * t01)
        // Material hook (default 0.5 = Aurora): how much nSlow may hold dye
        // dissipation up after the music stops. Aurora wants color to keep
        // fading gently through a quiet passage; a medium that SETS — poured
        // acrylic — wants the pigment to stop dead, so marble weights it 0.
        val d01 = clampf((max(f.nE, mat.dye_level_slow_weight * f.nS) - 0.1f) / 0.25f, 0.0f, 1.0f)
        val dyeLevel = d01 * d01 * (3.0f - 2.0f * d01)
        drives.curl = mixf(mixf(mat.curl_min, mat.curl_max, f.nB), mat.calm_curl, calm)
        drives.velDiss = mixf(
            mixf(mat.vel_dissipation_calm, mat.vel_dissipation_loud, velLevel),
            mat.vel_dissipation_calm, calm,
        )
        drives.dyeDiss = mixf(
            mixf(mat.dye_dissipation_calm, mat.dye_dissipation_loud, dyeLevel),
            mat.dye_dissipation_calm, calm,
        )
        // Buoyancy rides bass (smoke hook; all-zero = Aurora, off): the floor
        // keeps a laminar rise alive between beats, bass billows it, and the
        // calm profile drops to slow thread-lift in silence.
        drives.buoy = mixf(
            mat.buoyancy_floor + (mat.buoyancy_bass - mat.buoyancy_floor) * f.nB,
            mat.buoyancy_calm, calm,
        )

        // ---- drag-paint: voice-walkers -----------------------------------
        // Material hook (default 0 = Aurora's nMid): walker_speed_slow_weight
        // shifts the fold-rate source toward sustained energy — geologic
        // materials fold with the arc of the track, not the arrangement.
        val melodic = mixf(f.nM, f.nS, mat.walker_speed_slow_weight)
        val speed = (mat.walker_speed_base + mat.walker_speed_music * melodic) *
            mixf(1.0f, mat.calm_speed, calm)
        val forceScale = mat.splat_force *
            (mat.walker_force_floor + mat.walker_force_music * f.nE) *
            (1.0f + mat.walker_force_bass * f.nB) *
            mixf(1.0f, mat.calm_speed, calm)
        val intensity = mixf(
            mat.walker_dye_floor + mat.walker_dye_music * f.nE +
                mat.dye_bias_slow * f.nS,
            mat.calm_intensity, calm,
        )

        val centX = 0.15f + 0.7f * f.cent
        leadX += (centX - leadX) * (1.0f - exp(-dt / mat.lead_spring_tau))

        var ySum = 0f
        for (i in 0 until nWalkers) {
            val w = walkers[i]
            w.t += dt * speed
            w.hueOff += dt * 0.008f // slow per-walker drift
            var (nx, ny) = pathPos(i)
            if (i == 0) nx = mixf(nx, leadX, mat.lead_centroid_pull)
            var dx = nx - w.x
            var dy = ny - w.y
            if (aspect > 1.0f) dy /= aspect else dx *= aspect
            w.x = nx
            w.y = ny
            ySum += ny

            // Material hook (default 99 = everyone paints = Aurora): in deep
            // calm only the first calm_walkers walkers keep injecting — the
            // smoke material's "one or two laminar threads" silence look.
            // NOTE the walker state above is advanced BEFORE this gate, so a
            // resting walker still drifts and rejoins in phase.
            if (calm > 0.7f && i >= mat.calm_walkers) continue

            val c = dyeColor(f.cent + w.hueOff, intensity)
            // Material hook (default 1.0 = Aurora's fixed radius): narrow the
            // emitter as the calm profile takes over. A source that keeps its
            // full radius in silence just restamps the same fat Gaussian 30x
            // a second and piles into a squat clump; smoke wants a thin
            // thread that buoyancy can draw out.
            val rs = mixf(1.0f, mat.walker_radius_calm, calm)
            out.add(SplatCmd(nx, ny, dx * forceScale, dy * forceScale, c[0], c[1], c[2], rs))
        }
        val walkerY = ySum / nWalkers

        // ---- tap-pulse: beat -> radial arms at the lead walker -----------
        if (f.beatEdge && calm < 0.5f && simTime - lastPulse > mat.pulse_refractory) {
            lastPulse = simTime
            val strength = mat.pulse_strength_base + mat.pulse_strength_bass * f.nB
            if (mat.pulse_edge > 0.5f) {
                // Material hook (default off = Aurora radial splash): the beat
                // is a subtle POUR at the top edge — a narrow fan of
                // inward-aimed splats whose x follows the melody (spectral
                // centroid), like paint tipped onto the canvas rim (marble).
                val ex = clampf(
                    0.15f + 0.7f * f.cent + (rng.next() - 0.5f) * 0.12f,
                    0.06f, 0.94f,
                )
                for (k in 0 until pulseArms) {
                    val frac = if (pulseArms > 1) k.toFloat() / (pulseArms - 1) - 0.5f else 0.0f
                    val ang = -1.5707963f + mat.pulse_edge_spread * frac +
                        (rng.next() - 0.5f) * 0.15f
                    val force = mixf(mat.pulse_force_min, mat.pulse_force_max, rng.next()) * strength
                    val c = dyeColor(
                        f.cent + walkers[0].hueOff,
                        intensity * mat.pulse_dye_dim * strength,
                    )
                    out.add(
                        SplatCmd(
                            clampf(ex + 0.05f * frac, 0.03f, 0.97f), 0.96f,
                            cos(ang) * force, sin(ang) * force, // downward into the frame
                            c[0], c[1], c[2],
                            mat.pulse_radius_scale * strength,
                        ),
                    )
                }
            } else {
                for (k in 0 until pulseArms) {
                    val ang = TAU * k / pulseArms + rng.next() * 0.5f
                    val force = mixf(mat.pulse_force_min, mat.pulse_force_max, rng.next()) * strength
                    val c = dyeColorEmber(
                        f.cent + walkers[0].hueOff,
                        intensity * mat.pulse_dye_dim * strength,
                        mat.pulse_ember,
                    )
                    out.add(
                        SplatCmd(
                            walkers[0].x, walkers[0].y,
                            cos(ang) * force, sin(ang) * force,
                            c[0], c[1], c[2],
                            mat.pulse_radius_scale * strength,
                        ),
                    )
                }
            }
        }

        // ---- burst: big transient reseeds the field ----------------------
        if (f.nFlux > mat.burst_flux_gate && f.nE > mat.burst_energy_gate &&
            calm < 0.5f && simTime - lastBurst > mat.burst_refractory
        ) {
            lastBurst = simTime
            val n = mat.burst_splats_min +
                (rng.next() * (mat.burst_splats_max - mat.burst_splats_min + 1)).toInt()
            for (k in 0 until n) {
                // RNG consumption order matches the rig conductor exactly:
                // ang, rad, dx, dy, hue.
                val ang = rng.next() * TAU
                val rad = sqrt(rng.next()) * mat.burst_disc_radius
                val x = clampf(centX + cos(ang) * rad, 0.05f, 0.95f)
                val y = clampf(walkerY + sin(ang) * rad / aspect, 0.05f, 0.95f)
                val dx = (rng.next() * 2.0f - 1.0f) * mat.burst_vel * f.nE
                val dy = (rng.next() * 2.0f - 1.0f) * mat.burst_vel * f.nE
                val c = dyeColorEmber(
                    f.cent + (rng.next() - 0.5f) * 0.4f, mat.burst_dye, mat.burst_ember,
                )
                val cmd = SplatCmd(
                    x, y, dx, dy,
                    c[0], c[1], c[2],
                    mat.burst_radius_scale,
                )
                // Bursts split across 2 frames on LOW (splat cap discipline).
                if (lowTier && k >= n / 2) pending.addLast(cmd) else out.add(cmd)
            }
        }

        // drain the overflow queue within the per-frame cap
        var budget = nWalkers + pulseArms + (if (lowTier) 8 else 16) - out.size
        while (pending.isNotEmpty() && budget-- > 0) {
            out.add(pending.removeFirst())
        }
    }

    companion object {
        private const val TAU = 6.2831853f

        private fun clampf(v: Float, lo: Float, hi: Float): Float =
            if (v < lo) lo else if (v > hi) hi else v

        private fun mixf(a: Float, b: Float, t: Float): Float = a + (b - a) * t

        /** Textbook HSV -> RGB (matches the rig's hsv2rgb exactly). */
        internal fun hsv2rgb(hIn: Float, s: Float, v: Float): FloatArray {
            val h = hIn - floor(hIn)
            val x = h * 6.0f
            val i = x.toInt()
            val f = x - i
            val p = v * (1.0f - s)
            val q = v * (1.0f - f * s)
            val t = v * (1.0f - (1.0f - f) * s)
            return when (i % 6) {
                0 -> floatArrayOf(v, t, p)
                1 -> floatArrayOf(q, v, p)
                2 -> floatArrayOf(p, v, t)
                3 -> floatArrayOf(p, q, v)
                4 -> floatArrayOf(t, p, v)
                else -> floatArrayOf(v, p, q)
            }
        }
    }
}
