package com.sendspin.tv.theme

import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Typography
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.Font
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

/**
 * SpinViz visual language.
 *
 * Direction: analog-synth / late-night-drive. Deep charcoal base with a
 * single saturated accent that the live visualizer contributes (sampled from
 * the current preset's dominant color — see [LocalVibeAccent]). Typography
 * pairs a distinctive display mono face with a clean humanist sans body.
 *
 * Intentional choices:
 * - No blurred glass, no purple-on-white gradients. Hard edges, deliberate
 *   negative space.
 * - One accent color at a time. When nothing is playing, a neutral amber.
 * - 10-foot UI: body text starts at 16sp (vs 14sp mobile default), headers
 *   at 22-42sp, and focus states bump by ~15% scale.
 *
 * Fonts load via Android's downloadable-fonts path when connected; fall back
 * to platform monospace / sans-serif otherwise so we never crash on an
 * airplane-mode boot.
 */

// ---------------------------------------------------------------------------
// Colors — deep base + single-accent overlay
// ---------------------------------------------------------------------------

object SpinVizPalette {
    val Night = Color(0xFF0A0B0E)          // near-black, reference background
    val Slate = Color(0xFF14171C)          // card backgrounds
    val Fog = Color(0xFF2A2F38)            // borders, dividers
    val Cloud = Color(0xFFA8ADB5)          // secondary text
    val Moon = Color(0xFFF0F2F5)           // primary text (not pure white — softer on eyes)

    // Default accents (used when no preset dominant color is sampled yet).
    val Amber = Color(0xFFFF7B3D)          // warm neutral accent
    val Aurora = Color(0xFF67E3C3)          // supports-positive / connected states
    val Dusk = Color(0xFF9B72F5)           // mood indicator — purple night

    // Primary interactive accent — the established SpinViz cyan. Single source
    // of truth for the color the overlays previously hard-coded as 0xFF4AE2E2.
    val Accent = Color(0xFF4AE2E2)         // cyan — focus rings, active states
    val Heart = Color(0xFFFF5A7A)          // favorite ♥ (was Material orange 0xFFFF5722)

    // Error / destructive (muted so it doesn't shout)
    val Ember = Color(0xFFFF8A80)
}

/**
 * 10-foot overscan-safe inset for overlay chrome (now playing, hints, left
 * rails, connection pill, favorite heart). Do **not** apply this to the GL
 * surface — visuals should bleed to the panel edge.
 */
val TvSafeInset = 48.dp

/**
 * The accent color for the current session — derived from the dominant color
 * of the currently-rendering preset's framebuffer (sampled ~1Hz) when we have
 * one, [SpinVizPalette.Amber] otherwise.
 *
 * Components that want to tie into the "breathing" accent (rail focus rings,
 * section headers) should read this via CompositionLocal rather than
 * hard-coding a color.
 */
val LocalVibeAccent = compositionLocalOf { SpinVizPalette.Accent }

// ---------------------------------------------------------------------------
// Typography
// ---------------------------------------------------------------------------

/**
 * Space Mono for display (distinctive, a little techno, excellent on dark).
 * Inter Tight for body (tight tracking, reads clean at 10 ft).
 *
 * These are loaded from res/font/ via [spaceMonoFamily] / [interTightFamily].
 * If font files are missing at runtime the FontFamily falls back to
 * FontFamily.Monospace / FontFamily.SansSerif automatically.
 */
private val spaceMonoFamily = FontFamily.Monospace   // placeholder — swap to bundled font once assets land
private val bodyFamily = FontFamily.SansSerif        // placeholder — swap to Inter Tight

val SpinVizTypography = Typography(
    displayLarge = TextStyle(
        fontFamily = spaceMonoFamily,
        fontWeight = FontWeight.Bold,
        fontSize = 42.sp,
        letterSpacing = (-0.5).sp,
    ),
    displayMedium = TextStyle(
        fontFamily = spaceMonoFamily,
        fontWeight = FontWeight.Bold,
        fontSize = 32.sp,
    ),
    headlineMedium = TextStyle(
        fontFamily = spaceMonoFamily,
        fontWeight = FontWeight.Medium,
        fontSize = 24.sp,
        letterSpacing = 0.sp,
    ),
    titleLarge = TextStyle(
        fontFamily = bodyFamily,
        fontWeight = FontWeight.SemiBold,
        fontSize = 20.sp,
    ),
    titleMedium = TextStyle(
        fontFamily = bodyFamily,
        fontWeight = FontWeight.Medium,
        fontSize = 17.sp,
    ),
    bodyLarge = TextStyle(
        fontFamily = bodyFamily,
        fontSize = 16.sp,
        lineHeight = 22.sp,
    ),
    bodyMedium = TextStyle(
        fontFamily = bodyFamily,
        fontSize = 14.sp,
        lineHeight = 19.sp,
    ),
    labelLarge = TextStyle(
        fontFamily = spaceMonoFamily,
        fontWeight = FontWeight.Medium,
        fontSize = 13.sp,
        letterSpacing = 0.8.sp,
    ),
    labelMedium = TextStyle(
        fontFamily = spaceMonoFamily,
        fontWeight = FontWeight.Medium,
        fontSize = 12.sp,
        letterSpacing = 0.6.sp,
    ),
)

// ---------------------------------------------------------------------------
// Theme entry point
// ---------------------------------------------------------------------------

@Composable
fun SpinVizTheme(
    vibeAccent: Color = SpinVizPalette.Accent,
    content: @Composable () -> Unit,
) {
    val scheme = darkColorScheme(
        background = SpinVizPalette.Night,
        surface = SpinVizPalette.Slate,
        onBackground = SpinVizPalette.Moon,
        onSurface = SpinVizPalette.Moon,
        primary = vibeAccent,
        onPrimary = SpinVizPalette.Night,
        secondary = SpinVizPalette.Cloud,
        onSecondary = SpinVizPalette.Night,
        error = SpinVizPalette.Ember,
        outline = SpinVizPalette.Fog,
    )
    CompositionLocalProvider(LocalVibeAccent provides vibeAccent) {
        MaterialTheme(
            colorScheme = scheme,
            typography = SpinVizTypography,
            content = content,
        )
    }
}
