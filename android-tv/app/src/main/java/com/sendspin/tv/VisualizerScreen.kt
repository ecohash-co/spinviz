package com.sendspin.tv

import android.view.View
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.material3.Text
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Favorite
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.key
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.material3.Icon
import com.sendspin.core.SendspinClient
import com.sendspin.tv.display.DisplayMode
import com.sendspin.tv.display.PhotoModeScreen
import com.sendspin.tv.display.RustFrameClient
import com.sendspin.tv.doorbell.DoorbellOverlay
import com.sendspin.tv.doorbell.DoorbellOverlayCoordinator
import com.sendspin.tv.theme.SpinVizPalette
import com.sendspin.tv.theme.TvSafeInset

/**
 * The four possible base-layer surfaces (design gen5-fluid §5.1: projectM /
 * GLSL cinematic / rustFrame photos / fluid engine). Internal so the
 * AnimatedContent crossfade keys on the actual surface, not just DisplayMode.
 */
private enum class BaseSurface { PROJECTM, PHOTOS, CINEMATIC, FLUID }

@Composable
fun VisualizerScreen(
    surfaceView: View,
    /** GLSL shader GLSurfaceView for [DisplayMode.AMBIENT]; null until first use. */
    ambientSurfaceView: View? = null,
    /** Aurora Drift fluid GLSurfaceView; null until the fluid row is selected. */
    fluidSurfaceView: View? = null,
    displayMode: DisplayMode = DisplayMode.VISUALIZER,
    /**
     * When true, the GLSL cinematic surface is shown even if [displayMode] is
     * still [DisplayMode.VISUALIZER] (Ambient vibe + cinematic pref). Photos
     * always wins; see [com.sendspin.tv.display.CinematicAmbientPolicy].
     */
    showingCinematic: Boolean = false,
    /**
     * When true (and [showingCinematic]), a fluid-engine catalog row
     * (Aurora Drift / Ink Drift / Smoke / Paint Marble / Café con Leche) is selected.
     */
    showingFluid: Boolean = false,
    rustFrameBaseUrl: String = RustFrameClient.DEFAULT_BASE_URL,
    rustFrameChannelId: String = RustFrameClient.DEFAULT_CHANNEL_ID,
    /** Crossfade ms for photo + display-mode transitions (Issue 5). */
    transitionDurationMs: Int = 650,
    presetName: String,
    presetIndex: Int,
    presetCount: Int,
    showDiagnostics: Boolean,
    nowPlayingVisible: Boolean,
    metadata: SendspinClient.MetadataState,
    // Binary artwork@v1 album art (JPEG bytes), or null → fall back to artwork_url.
    artwork: ByteArray? = null,
    controlsExpanded: Boolean,
    focusedControl: Int,
    volume: Int,
    deviceName: String,
    onPlayPause: () -> Unit,
    onNext: () -> Unit,
    onPrevious: () -> Unit,
    // Controller capability gate (I-4) — drives which transport affordances light up.
    supportedCommands: List<String> = emptyList(),
    connectionState: String,
    serverId: String?,
    host: String?,
    lastError: String? = null,
    /** Hide the "searching" overlay and show a DEMO badge while the bundled track plays. */
    demoActive: Boolean = false,
    codec: String,
    sampleRate: Int,
    channels: Int,
    offsetMs: Long,
    rttMs: Long,
    // Time-sync + player diagnostics (from SendspinClient.Diagnostics)
    timeSynchronized: Boolean = false,
    driftPpm: Double = 0.0,
    offsetStddevUs: Long = 0,
    chunksPlayed: Long = 0,
    chunksDropped: Long = 0,
    chunksDroppedBackpressure: Long = 0,
    bass: Float,
    mid: Float,
    treble: Float,
    energy: Float,
    bpm: Float,
    moodName: String? = null,
    tierName: String? = null,
    renderResolution: String? = null,
    // First-launch preset extraction progress
    extractionActive: Boolean = false,
    extractionCopied: Int = 0,
    extractionTotal: Int = 0,
    extractionFailed: Boolean = false,
    // "Press BACK again to exit" confirmation pill
    showExitHint: Boolean = false,
    // Long-press CENTER hold-to-menu feedback (filling ring)
    menuHoldActive: Boolean = false,
    // Discoverable remote hint until the user opens a menu once
    showNavHint: Boolean = false,
    vibeBrowserVisible: Boolean = false,
    vibeBrowserVibes: List<String> = emptyList(),
    vibeBrowserVibeIndex: Int = 0,
    vibeBrowserShuffleModeIndex: Int = 0,
    vibeBrowserShuffleDuration: Int = 0,
    vibeBrowserPresets: List<com.sendspin.tv.nav.PresetEntry> = emptyList(),
    vibeBrowserCurrentPresetId: String = "",
    vibeBrowserFocused: com.sendspin.tv.nav.FocusTarget =
        com.sendspin.tv.nav.FocusTarget.Slot(com.sendspin.tv.nav.BrowserSlot.VIBE),
    vibeBrowserAlignment: com.sendspin.tv.nav.AlignmentRequest? = null,
    vibeBrowserFavorites: Set<String> = emptySet(),
    vibeBrowserNotice: String = "",
    vibeBrowserHoldPresetId: String? = null,
    vibeBrowserHoldCommitted: Boolean = false,
    onVibeBrowserAlignmentConsumed: (Long) -> Unit = {},
    onVibeBrowserVisiblePresetRows: (Int) -> Unit = {},
    // Photos / rustFrame menu (PHOTOS mode only)
    photosMenuVisible: Boolean = false,
    photosMenuFocusedRow: Int = 0,
    // Ambient shader menu (AMBIENT mode only)
    ambientMenuVisible: Boolean = false,
    ambientMenuFocusedRow: Int = 0,
    photosChannelName: String = "",
    photosChannelId: String = "",
    photosChannelCount: Int = 0,
    photosChannelsLoading: Boolean = false,
    photosChannelsError: String? = null,
    photosHostUrl: String = "",
    currentPresetToastName: String = "",
    // Auto-shuffle advances get a small bottom-left toast, not center-screen
    presetToastAuto: Boolean = false,
    isFavorite: Boolean = false,
    // Multiroom (HA-mediated speaker group + queue) panel
    multiroomVisible: Boolean = false,
    multiroomTab: Int = 0,
    multiroomFocusedRow: Int = 0,
    multiroomConfigured: Boolean = false,
    multiroomPlayers: List<com.sendspin.core.ha.MultiroomPlayer> = emptyList(),
    queueSnapshot: com.sendspin.core.ha.QueueSnapshot? = null,
    queueLoading: Boolean = false,
    // Issue 7 — doorbell / camera notification overlay
    doorbellState: DoorbellOverlayCoordinator.UiState = DoorbellOverlayCoordinator.UiState(),
    doorbellHaBaseUrl: String = "",
    doorbellHaToken: String = "",
) {
    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(Color.Black)
    ) {
        // Base layer: projectM GL surface, GLSL cinematic, fluid engine, or
        // rustFrame photos. Soft crossfade when switching engines (Issue 5) —
        // never a hard black cut. Vibe-driven cinematic keeps
        // DisplayMode.VISUALIZER persisted but still shows the shader surface
        // (Photos always wins over both).
        val surfaceMode = when {
            displayMode == DisplayMode.PHOTOS -> BaseSurface.PHOTOS
            showingCinematic && showingFluid -> BaseSurface.FLUID
            showingCinematic -> BaseSurface.CINEMATIC
            else -> BaseSurface.PROJECTM
        }
        val modeFadeMs = transitionDurationMs.coerceAtLeast(0)
        AnimatedContent(
            targetState = surfaceMode,
            transitionSpec = {
                if (modeFadeMs <= 0) {
                    fadeIn(animationSpec = tween(0)) togetherWith fadeOut(animationSpec = tween(0))
                } else {
                    fadeIn(animationSpec = tween(modeFadeMs)) togetherWith
                        fadeOut(animationSpec = tween(modeFadeMs))
                }
            },
            label = "displayModeCrossfade",
            modifier = Modifier.fillMaxSize(),
        ) { mode ->
            when (mode) {
                BaseSurface.PHOTOS -> {
                    PhotoModeScreen(
                        baseUrl = rustFrameBaseUrl,
                        channelId = rustFrameChannelId,
                        transitionDurationMs = transitionDurationMs,
                        modifier = Modifier.fillMaxSize(),
                    )
                }
                BaseSurface.PROJECTM -> {
                    // key() forces Compose to recreate the AndroidView when the view object changes
                    key(System.identityHashCode(surfaceView)) {
                        AndroidView(
                            factory = { surfaceView },
                            modifier = Modifier.fillMaxSize()
                        )
                    }
                }
                BaseSurface.CINEMATIC -> {
                    // GLSL shader renderer (visualizer-core). MainActivity creates
                    // the view before entering AMBIENT, so null only flashes black.
                    if (ambientSurfaceView != null) {
                        key(System.identityHashCode(ambientSurfaceView)) {
                            AndroidView(
                                factory = { ambientSurfaceView },
                                modifier = Modifier.fillMaxSize()
                            )
                        }
                    }
                }
                BaseSurface.FLUID -> {
                    // Aurora Drift fluid engine (gen-5). MainActivity creates the
                    // view before flipping showingFluid, so null only flashes black.
                    if (fluidSurfaceView != null) {
                        key(System.identityHashCode(fluidSurfaceView)) {
                            AndroidView(
                                factory = { fluidSurfaceView },
                                modifier = Modifier.fillMaxSize()
                            )
                        }
                    }
                }
            }
        }

        // Preset name toast (visualizer + ambient modes — meaningless over photos).
        // User-initiated changes: large, centered. Auto-shuffle advances
        // (every 30-90s): small, bottom-left, so a family member reading
        // isn't interrupted by a full-screen label every minute.
        AnimatedVisibility(
            visible = displayMode != DisplayMode.PHOTOS && currentPresetToastName.isNotEmpty(),
            enter = fadeIn(),
            exit = fadeOut()
        ) {
            if (presetToastAuto) {
                Box(
                    modifier = Modifier.fillMaxSize().padding(24.dp),
                    contentAlignment = Alignment.BottomStart
                ) {
                    Text(
                        text = currentPresetToastName,
                        color = Color(0xE6FFFFFF),
                        fontSize = 15.sp,
                        modifier = Modifier
                            .background(Color(0x99000000), RoundedCornerShape(8.dp))
                            .padding(horizontal = 14.dp, vertical = 8.dp)
                    )
                }
            } else {
                Box(
                    modifier = Modifier.fillMaxSize(),
                    contentAlignment = Alignment.Center
                ) {
                    Text(
                        text = currentPresetToastName,
                        color = Color.White,
                        fontSize = 28.sp,
                        modifier = Modifier
                            .background(Color(0xB3000000), RoundedCornerShape(8.dp))
                            .padding(horizontal = 24.dp, vertical = 12.dp)
                    )
                }
            }
        }

        // First-launch extraction: progress, or a family-copy failure pill.
        AnimatedVisibility(
            visible = extractionActive || extractionFailed,
            enter = fadeIn(),
            exit = fadeOut(),
            modifier = Modifier.align(Alignment.Center)
        ) {
            Column(
                horizontalAlignment = Alignment.CenterHorizontally,
                modifier = Modifier
                    .background(Color(0xCC000000), RoundedCornerShape(14.dp))
                    .padding(horizontal = 32.dp, vertical = 24.dp)
            ) {
                Text(
                    text = if (extractionFailed) {
                        "Couldn't prepare visualizations"
                    } else {
                        "Preparing visualizations…"
                    },
                    color = Color.White,
                    fontSize = 22.sp,
                    fontWeight = FontWeight.Medium,
                )
                if (!extractionFailed && extractionTotal > 0) {
                    Text(
                        text = "$extractionCopied / $extractionTotal",
                        color = SpinVizPalette.Accent,
                        fontSize = 16.sp,
                        modifier = Modifier.padding(top = 8.dp),
                    )
                }
                Text(
                    text = if (extractionFailed) {
                        "Music still plays. Try reopening the app."
                    } else {
                        "First launch only — this takes a moment."
                    },
                    color = Color(0xFFB0B4BA),
                    fontSize = 16.sp,
                    modifier = Modifier.padding(top = 6.dp),
                )
            }
        }

        // Hold-to-menu feedback: filling ring + label while CENTER is held.
        AnimatedVisibility(
            visible = menuHoldActive,
            enter = fadeIn(),
            exit = fadeOut(),
            modifier = Modifier.align(Alignment.Center)
        ) {
            HoldToMenu(active = menuHoldActive)
        }

        // Discoverable remote hint (bottom-center) until the user opens a menu.
        AnimatedVisibility(
            visible = showNavHint && !showExitHint,
            enter = fadeIn(),
            exit = fadeOut(),
            modifier = Modifier.align(Alignment.BottomCenter)
        ) {
            Box(modifier = Modifier.padding(bottom = TvSafeInset)) {
                Text(
                    text = "OK play/pause  ·  Hold OK for menu",
                    color = Color.White,
                    fontSize = 16.sp,
                    modifier = Modifier
                        .background(Color(0xBB000000), RoundedCornerShape(20.dp))
                        .padding(horizontal = 18.dp, vertical = 10.dp)
                )
            }
        }

        // Connection status overlay (bottom-center, only when not playing)
        ConnectionStatusOverlay(
            connectionState = connectionState,
            host = host,
            serverId = serverId,
            lastError = lastError,
            demoActive = demoActive,
        )

        // Favorites heart overlay (top-right, visible when preset is favorited)
        AnimatedVisibility(
            visible = isFavorite,
            enter = fadeIn(),
            exit = fadeOut()
        ) {
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .padding(TvSafeInset),
                contentAlignment = Alignment.TopEnd
            ) {
                Icon(
                    imageVector = Icons.Default.Favorite,
                    contentDescription = "Favorite",
                    modifier = Modifier.size(32.dp),
                    tint = SpinVizPalette.Heart
                )
            }
        }

        // "Press BACK again to exit" confirmation pill (bottom-center)
        AnimatedVisibility(
            visible = showExitHint && !vibeBrowserVisible && !photosMenuVisible && !ambientMenuVisible,
            enter = fadeIn(),
            exit = fadeOut(),
            modifier = Modifier.align(Alignment.BottomCenter)
        ) {
            Box(modifier = Modifier.padding(bottom = TvSafeInset)) {
                Text(
                    text = "Press BACK again to exit",
                    color = Color.White,
                    fontSize = 16.sp,
                    modifier = Modifier
                        .background(Color(0xCC000000), RoundedCornerShape(20.dp))
                        .padding(horizontal = 20.dp, vertical = 10.dp)
                )
            }
        }

        // Diagnostics overlay (top-left)
        if (showDiagnostics) {
            Column(
                modifier = Modifier
                    .padding(16.dp)
                    .align(Alignment.TopStart)
            ) {
                DiagnosticLine("State: $connectionState")
                serverId?.let { DiagnosticLine("Server: $it") }
                host?.let { DiagnosticLine("Host: $host") }
                DiagnosticLine("Codec: $codec")
                if (sampleRate > 0) {
                    DiagnosticLine("Audio: ${sampleRate / 1000}kHz ${channels}ch")
                }
                if (offsetMs != 0L) {
                    DiagnosticLine("Offset: ${offsetMs}ms  RTT: ${rttMs}ms")
                }
                DiagnosticLine(
                    "Sync: ${if (timeSynchronized) "locked" else "acquiring"}  " +
                        "drift=${String.format("%.1f", driftPpm)}ppm  " +
                        "σ=${offsetStddevUs}us"
                )
                DiagnosticLine(
                    "Chunks: played=$chunksPlayed  dropped=$chunksDropped  " +
                        "bp=$chunksDroppedBackpressure"
                )
                DiagnosticLine("FFT: B=${String.format("%.2f", bass)} M=${String.format("%.2f", mid)} T=${String.format("%.2f", treble)}")
                DiagnosticLine("Energy: ${String.format("%.2f", energy)}  BPM: ${String.format("%.0f", bpm)}")
                DiagnosticLine("Preset: $presetName (${presetIndex + 1}/$presetCount)")
                moodName?.let { DiagnosticLine("Mood: $it") }
                tierName?.let { DiagnosticLine("GPU: $it ($renderResolution)") }
            }
        }

        // Vibe browser overlay (left side, slide-in) — VISUALIZER mode menu.
        // Never drawn over Photos/Ambient (MainActivity also closes it on mode change).
        VibeBrowserOverlay(
            visible = vibeBrowserVisible && displayMode == DisplayMode.VISUALIZER,
            vibes = vibeBrowserVibes,
            currentVibeIndex = vibeBrowserVibeIndex,
            shuffleModeIndex = vibeBrowserShuffleModeIndex,
            shuffleDuration = vibeBrowserShuffleDuration,
            presets = vibeBrowserPresets,
            currentPresetId = vibeBrowserCurrentPresetId,
            focused = vibeBrowserFocused,
            alignment = vibeBrowserAlignment,
            favorites = vibeBrowserFavorites,
            notice = vibeBrowserNotice,
            holdPresetId = vibeBrowserHoldPresetId,
            holdCommitted = vibeBrowserHoldCommitted,
            onAlignmentConsumed = onVibeBrowserAlignmentConsumed,
            onVisiblePresetRows = onVibeBrowserVisiblePresetRows,
            modifier = Modifier
                .align(Alignment.TopStart)
                .padding(start = TvSafeInset, top = TvSafeInset, bottom = TvSafeInset)
        )

        // Photos / rustFrame menu (left side) — PHOTOS mode only
        PhotosMenuOverlay(
            visible = photosMenuVisible,
            channelName = photosChannelName,
            channelId = photosChannelId,
            channelCount = photosChannelCount,
            channelsLoading = photosChannelsLoading,
            displayMode = displayMode,
            hostUrl = photosHostUrl,
            focusedRow = photosMenuFocusedRow,
            channelsError = photosChannelsError,
            modifier = Modifier
                .align(Alignment.TopStart)
                .padding(start = TvSafeInset, top = TvSafeInset, bottom = TvSafeInset),
        )

        // Ambient shader menu (left side) — AMBIENT mode only
        AmbientMenuOverlay(
            visible = ambientMenuVisible,
            presetName = presetName,
            presetIndex = presetIndex,
            presetCount = presetCount,
            displayMode = displayMode,
            focusedRow = ambientMenuFocusedRow,
            modifier = Modifier
                .align(Alignment.TopStart)
                .padding(start = TvSafeInset, top = TvSafeInset, bottom = TvSafeInset),
        )

        // Multiroom panel (left side, slide-in) — Speakers | Queue tabs. Mutually
        // exclusive with the vibe browser (MainActivity gates the two).
        SpeakerGroupOverlay(
            visible = multiroomVisible && multiroomTab == 0,
            players = multiroomPlayers,
            focusedRow = multiroomFocusedRow,
            selectedTab = multiroomTab,
            configured = multiroomConfigured,
            modifier = Modifier.align(Alignment.TopStart),
        )
        QueueOverlay(
            visible = multiroomVisible && multiroomTab == 1,
            queue = queueSnapshot,
            loading = queueLoading,
            focusedRow = multiroomFocusedRow,
            selectedTab = multiroomTab,
            configured = multiroomConfigured,
            modifier = Modifier.align(Alignment.TopStart),
        )

        // Now playing overlay (bottom-right)
        if (nowPlayingVisible) {
            NowPlayingOverlay(
                metadata = metadata,
                artwork = artwork,
                visible = true,
                controlsExpanded = controlsExpanded,
                focusedControl = focusedControl,
                volume = volume,
                deviceName = deviceName,
                connectionState = connectionState,
                onPlayPause = onPlayPause,
                onNext = onNext,
                onPrevious = onPrevious,
                supportedCommands = supportedCommands,
                demoActive = demoActive,
                modifier = Modifier
                    .align(Alignment.BottomEnd)
                    .padding(TvSafeInset)
            )
        }

        // Doorbell / camera notification (Issue 7) — topmost when visible.
        DoorbellOverlay(
            state = doorbellState,
            haBaseUrl = doorbellHaBaseUrl,
            haToken = doorbellHaToken,
            liveRefresh = true,
            modifier = Modifier.fillMaxSize(),
        )
    }
}

/**
 * Filling ring + label shown while the user holds CENTER to open the menu.
 * The ring animates 0→1 over ~600ms so a full ring lands at the 750ms
 * long-press threshold (see [RemoteNavModel.LONG_PRESS_MS]).
 */
@Composable
private fun HoldToMenu(active: Boolean) {
    val progress by animateFloatAsState(
        targetValue = if (active) 1f else 0f,
        animationSpec = tween(durationMillis = 600, easing = LinearEasing),
        label = "holdMenu",
    )
    Column(
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.Center,
        modifier = Modifier
            .background(Color(0xCC000000), RoundedCornerShape(16.dp))
            .padding(28.dp)
    ) {
        Box(contentAlignment = Alignment.Center, modifier = Modifier.size(72.dp)) {
            Canvas(modifier = Modifier.size(72.dp)) {
                val stroke = 6.dp.toPx()
                drawArc(
                    color = Color(0x33FFFFFF),
                    startAngle = -90f,
                    sweepAngle = 360f,
                    useCenter = false,
                    style = Stroke(width = stroke),
                )
                drawArc(
                    color = SpinVizPalette.Accent,
                    startAngle = -90f,
                    sweepAngle = 360f * progress,
                    useCenter = false,
                    style = Stroke(width = stroke),
                )
            }
            Text(
                text = "☰",
                color = SpinVizPalette.Accent,
                fontSize = 28.sp,
                fontWeight = FontWeight.Bold,
            )
        }
        Text(
            text = "Hold for menu",
            color = Color.White,
            fontSize = 16.sp,
            modifier = Modifier.padding(top = 12.dp),
        )
    }
}

@Composable
private fun DiagnosticLine(text: String) {
    Text(
        text = text,
        color = Color.White.copy(alpha = 0.85f),
        fontSize = 13.sp,
        modifier = Modifier.background(Color.Black.copy(alpha = 0.5f))
    )
}
