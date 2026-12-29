package com.sendspin.projectm

import android.opengl.GLES30
import android.os.Build
import android.util.Log

data class HardwareProfile(
    val tier: Tier,
    val meshWidth: Int,
    val meshHeight: Int,
    val renderWidth: Int,
    val renderHeight: Int,
    val fpsTarget: Int,
    val detectionSource: String,
) {
    enum class Tier(val displayName: String) {
        LOW("Low"),
        MEDIUM("Medium"),
        HIGH("High"),
    }

    companion object {
        private const val TAG = "HardwareProfile"

        // Known low-end SoCs (TV chipsets, entry-level mobile GPUs)
        private val LOW_TIER_HARDWARE = setOf(
            "mt5895",    // MediaTek TV SoC (Sony BRAVIA XR-65A80CJ, XR-55A80CJ)
            "mt5893",    // MediaTek TV SoC (older Sony BRAVIAs)
            "mt5891",    // MediaTek TV SoC
            "s905x3",    // Amlogic (budget Android TV boxes)
            "s905x4",    // Amlogic (budget Android TV boxes)
            "s905y4",    // Amlogic (Chromecast with Google TV)
        )

        // GL_RENDERER substrings for low-end GPUs
        private val LOW_TIER_GL = setOf(
            "mali-g52",   // Single-core mobile GPU (Sony BRAVIAs)
            "mali-g31",   // Entry-level mobile GPU
            "adreno 3",   // Adreno 3xx series
            "powervr ge8",// Amlogic TV boxes
        )

        // Known high-end devices
        private val HIGH_TIER_HARDWARE = setOf(
            "darcy",     // NVIDIA Shield TV (2017)
            "mdarcy",    // NVIDIA Shield TV Pro (2019)
            "sif",       // NVIDIA Shield TV tube (2019)
        )

        // GL_RENDERER substrings for high-end GPUs
        private val HIGH_TIER_GL = setOf(
            "adreno 6",   // Adreno 6xx series
            "adreno 7",   // Adreno 7xx series
            "mali-g78",   // High-end ARM GPU
            "mali-g710",  // High-end ARM GPU
            "mali-g720",  // High-end ARM GPU
            "nvidia",     // Shield TV / Tegra
        )

        fun detect(): HardwareProfile {
            val hardware = Build.HARDWARE.lowercase()
            val model = Build.MODEL.lowercase()
            val board = Build.BOARD.lowercase()
            val soc = if (Build.VERSION.SDK_INT >= 31) {
                Build.SOC_MODEL.lowercase()
            } else ""

            val identifiers = "$hardware|$model|$board|$soc"
            Log.i(TAG, "Build detection: HARDWARE=${Build.HARDWARE} MODEL=${Build.MODEL} BOARD=${Build.BOARD}" +
                    if (soc.isNotEmpty()) " SOC=$soc" else "")

            val (tier, source) = matchBuildTier(hardware, board, soc)
            if (source == "build:unknown") {
                Log.i(TAG, "No match, defaulting to LOW tier [$identifiers]")
            } else {
                Log.i(TAG, "Matched ${tier.name} tier: $source in [$identifiers]")
            }
            return forTier(tier, source)
        }

        /**
         * Build-prop tier match. LOW patterns first, then HIGH (Shield).
         * Unknown SoC → LOW. Pure so JVM tests don't need [Build].
         */
        fun matchBuildTier(hardware: String, board: String, soc: String = ""): Pair<Tier, String> {
            val h = hardware.lowercase()
            val b = board.lowercase()
            val s = soc.lowercase()
            for (pattern in LOW_TIER_HARDWARE) {
                if (h.contains(pattern) || b.contains(pattern) || s.contains(pattern)) {
                    return Pair(Tier.LOW, "build:$pattern")
                }
            }
            for (pattern in HIGH_TIER_HARDWARE) {
                if (h.contains(pattern) || b.contains(pattern)) {
                    return Pair(Tier.HIGH, "build:$pattern")
                }
            }
            return Pair(Tier.LOW, "build:unknown")
        }

        /**
         * GL confirmation may **downgrade** MEDIUM/HIGH → LOW when the
         * renderer is a cheap GPU (mali-g52/g31, …). Never upgrades.
         */
        fun glSuggestedTier(glRenderer: String): Tier? {
            val lower = glRenderer.lowercase()
            return when {
                LOW_TIER_GL.any { lower.contains(it) } -> Tier.LOW
                HIGH_TIER_GL.any { lower.contains(it) } -> Tier.HIGH
                else -> null
            }
        }

        fun downgradeFromGl(buildTier: Tier, glRenderer: String): Tier {
            val glTier = glSuggestedTier(glRenderer) ?: return buildTier
            return if (glTier == Tier.LOW && buildTier != Tier.LOW) Tier.LOW else buildTier
        }

        fun confirmFromGl(buildProfile: HardwareProfile): HardwareProfile {
            val glRenderer = GLES30.glGetString(GLES30.GL_RENDERER) ?: "unknown"
            val glVendor = GLES30.glGetString(GLES30.GL_VENDOR) ?: "unknown"

            Log.i(TAG, "GL confirmation: renderer=$glRenderer vendor=$glVendor")

            val glTier = glSuggestedTier(glRenderer)
            val newTier = downgradeFromGl(buildProfile.tier, glRenderer)
            val source = "${buildProfile.detectionSource}+gl:$glRenderer"

            if (newTier != buildProfile.tier) {
                Log.w(TAG, "GL downgrade ${buildProfile.tier} → $newTier (renderer=$glRenderer)")
                return forTier(newTier, source)
            }
            if (glTier != null && glTier != buildProfile.tier) {
                Log.i(TAG, "GL suggests $glTier but not upgrading from ${buildProfile.tier}")
            }

            return buildProfile.copy(detectionSource = source)
        }

        fun forTier(tier: Tier, source: String): HardwareProfile = when (tier) {
            Tier.LOW -> HardwareProfile(
                tier = Tier.LOW,
                // tvOS parity (ProjectMEngine: mesh 32×24, native framebuffer).
                // 720p on a 4K BRAVIA was the softness the maintainer saw vs Apple TV.
                // Kitchen 2026-08-03: 1080p ink held 43–44 fps (CPU/vertex-bound
                // tail). Sharpness over a locked 60 fps is the product call.
                meshWidth = 32,
                meshHeight = 24,
                renderWidth = 1920,
                renderHeight = 1080,
                fpsTarget = 60,
                detectionSource = source,
            )
            Tier.MEDIUM -> HardwareProfile(
                tier = Tier.MEDIUM,
                meshWidth = 32,
                meshHeight = 24,
                renderWidth = 1920,
                renderHeight = 1080,
                fpsTarget = 60,
                detectionSource = source,
            )
            Tier.HIGH -> HardwareProfile(
                tier = Tier.HIGH,
                meshWidth = 48,
                meshHeight = 36,
                renderWidth = 1920,
                renderHeight = 1080,
                fpsTarget = 60,
                detectionSource = source,
            )
        }
    }
}
