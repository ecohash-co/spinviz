package com.sendspin.tv

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.animation.slideInHorizontally
import androidx.compose.animation.slideOutHorizontally
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Pause
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.SkipNext
import androidx.compose.material.icons.filled.SkipPrevious
import androidx.compose.material.icons.filled.Speaker
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Shadow
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import coil.compose.AsyncImage
import com.sendspin.core.SendspinClient
import com.sendspin.tv.theme.SpinVizPalette

private val AccentColor = SpinVizPalette.Accent

// Rounded scrim behind the now-playing / idle card so title + artist stay
// legible at 10ft over bright, high-contrast visualizer frames (shadow alone
// washed out). ~0x99 black.
private val CardScrim = Color(0x99000000)

/** `m:ss` for readings under 1h, `h:mm:ss` otherwise. Negative values → "0:00". */
private fun formatMmSs(ms: Long): String {
    val s = (ms / 1000).coerceAtLeast(0)
    val h = s / 3600
    val m = (s % 3600) / 60
    val sec = s % 60
    return if (h > 0) String.format("%d:%02d:%02d", h, m, sec)
    else String.format("%d:%02d", m, sec)
}
private val TextShadow = Shadow(
    color = Color.Black.copy(alpha = 0.9f),
    offset = Offset(2f, 2f),
    blurRadius = 8f
)

@Composable
fun NowPlayingOverlay(
    metadata: SendspinClient.MetadataState,
    // Binary artwork@v1 album art (JPEG bytes); preferred over metadata.artworkUrl.
    artwork: ByteArray? = null,
    visible: Boolean,
    controlsExpanded: Boolean,
    focusedControl: Int,
    volume: Int,
    deviceName: String,
    connectionState: String,
    onPlayPause: () -> Unit,
    onNext: () -> Unit,
    onPrevious: () -> Unit,
    // Controller capability gate (I-4). Empty = unknown (before the first
    // server/state) → treat every affordance as available so the UI isn't
    // dead on connect; once known, dim controls the server doesn't support.
    supportedCommands: List<String> = emptyList(),
    demoActive: Boolean = false,
    modifier: Modifier = Modifier
) {
    fun supports(cmd: String) =
        supportedCommands.isEmpty() || supportedCommands.any { it.equals(cmd, ignoreCase = true) }
    val canPrevious = supports("previous")
    // Play/pause rides on either command being offered.
    val canPlayPause = supports("play") || supports("pause")
    val canNext = supports("next")
    AnimatedVisibility(
        visible = visible,
        enter = fadeIn() + slideInHorizontally { it },
        exit = fadeOut() + slideOutHorizontally { it },
        modifier = modifier
    ) {
        Column(
            modifier = Modifier.width(280.dp)
        ) {
            // Rounded scrim so the card reads over bright preset frames.
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .background(CardScrim, RoundedCornerShape(16.dp))
            ) {
                if (metadata.title != null) {
                    // Now playing: artwork + track info
                    NowPlayingCard(metadata, artwork, demoActive = demoActive)
                } else {
                    // Idle: connected and available as target
                    IdleCard(deviceName, connectionState)
                }
            }

            // Progress bar — interpolate locally between server updates so it
            // ticks smoothly instead of jumping once a second when the next
            // server/state lands.
            if (metadata.durationMs > 0 && metadata.title != null) {
                // Anchor: last server-reported position + the wall time we
                // saw that position. While playing, add (now - anchorTime).
                val progressMs by remember(metadata.progressMs, metadata.durationMs, metadata.isPlaying) {
                    mutableLongStateOf(metadata.progressMs)
                }
                var nowMs by remember { mutableLongStateOf(System.currentTimeMillis()) }
                val anchorWall = remember(metadata.progressMs, metadata.durationMs, metadata.isPlaying) {
                    System.currentTimeMillis()
                }

                LaunchedEffect(metadata.isPlaying, metadata.progressMs, metadata.durationMs) {
                    while (metadata.isPlaying) {
                        nowMs = System.currentTimeMillis()
                        kotlinx.coroutines.delay(200)
                    }
                }

                val effective = (progressMs + (nowMs - anchorWall))
                    .coerceAtLeast(0L)
                    .coerceAtMost(metadata.durationMs)
                val progress = (effective.toFloat() / metadata.durationMs).coerceIn(0f, 1f)

                Column(modifier = Modifier.fillMaxWidth().padding(horizontal = 12.dp)) {
                    Box(modifier = Modifier.fillMaxWidth()) {
                        Box(
                            modifier = Modifier
                                .fillMaxWidth()
                                .height(3.dp)
                                .background(Color(0x33FFFFFF))
                        )
                        Box(
                            modifier = Modifier
                                .fillMaxWidth(fraction = progress)
                                .height(3.dp)
                                .background(AccentColor)
                        )
                    }
                    Row(
                        modifier = Modifier.fillMaxWidth().padding(top = 4.dp),
                        horizontalArrangement = Arrangement.SpaceBetween,
                    ) {
                        Text(
                            text = formatMmSs(effective),
                            color = Color(0xCCFFFFFF),
                            fontSize = 16.sp,
                            style = TextStyle(shadow = TextShadow),
                        )
                        Text(
                            text = formatMmSs(metadata.durationMs),
                            color = Color(0xCCFFFFFF),
                            fontSize = 16.sp,
                            style = TextStyle(shadow = TextShadow),
                        )
                    }
                }
            }

            // Expandable controls (only when playing)
            AnimatedVisibility(
                visible = controlsExpanded,
                enter = expandVertically() + fadeIn(),
                exit = shrinkVertically() + fadeOut()
            ) {
                Column(
                    modifier = Modifier.padding(12.dp)
                ) {
                    Row(
                        horizontalArrangement = Arrangement.SpaceEvenly,
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        ControlButton(
                            icon = Icons.Filled.SkipPrevious,
                            contentDescription = "Previous",
                            focused = focusedControl == 0,
                            enabled = canPrevious,
                            size = 44
                        )
                        ControlButton(
                            icon = if (metadata.isPlaying) Icons.Filled.Pause else Icons.Filled.PlayArrow,
                            contentDescription = if (metadata.isPlaying) "Pause" else "Play",
                            focused = focusedControl == 1,
                            accent = true,
                            enabled = canPlayPause,
                            size = 56
                        )
                        ControlButton(
                            icon = Icons.Filled.SkipNext,
                            contentDescription = "Next",
                            focused = focusedControl == 2,
                            enabled = canNext,
                            size = 44
                        )
                    }

                    Text(
                        text = "Vol: ${volume}%",
                        color = Color(0xFF888888),
                        fontSize = 16.sp,
                        style = TextStyle(shadow = TextShadow),
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(top = 8.dp),
                        textAlign = TextAlign.Center
                    )
                }
            }
        }
    }
}

/**
 * Decode artwork bytes with a power-of-two [android.graphics.BitmapFactory.Options.inSampleSize]
 * chosen so the shorter edge lands at >= [maxPx] (nearest-above). Bounds pass
 * first, so oversized covers never fully materialize in memory.
 */
private fun decodeArtworkDownsampled(bytes: ByteArray, maxPx: Int): android.graphics.Bitmap? {
    val bounds = android.graphics.BitmapFactory.Options().apply { inJustDecodeBounds = true }
    android.graphics.BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
    if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return null
    var sample = 1
    while (bounds.outWidth / (sample * 2) >= maxPx && bounds.outHeight / (sample * 2) >= maxPx) {
        sample *= 2
    }
    val opts = android.graphics.BitmapFactory.Options().apply { inSampleSize = sample }
    return android.graphics.BitmapFactory.decodeByteArray(bytes, 0, bytes.size, opts)
}

@Composable
private fun NowPlayingCard(
    metadata: SendspinClient.MetadataState,
    artwork: ByteArray? = null,
    demoActive: Boolean = false,
) {
    Row(
        verticalAlignment = Alignment.CenterVertically,
        modifier = Modifier.padding(12.dp)
    ) {
        // Prefer the binary artwork@v1 album art (MA sends no artwork_url once
        // that channel is negotiated). Decode OFF the main thread and with
        // inSampleSize bounded for the 72dp slot — MA can send multi-thousand-px
        // covers, and a full-res main-thread decode both hitched the frame on
        // every track change and decoded a multi-MB bitmap for a thumbnail.
        // Keyed on identity so we don't re-decode every recomposition. Falls
        // back to the HTTP artwork_url for servers that still send one.
        val artBitmap by androidx.compose.runtime.produceState<android.graphics.Bitmap?>(
            initialValue = null, key1 = artwork
        ) {
            value = artwork?.let { bytes ->
                kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.Default) {
                    runCatching { decodeArtworkDownsampled(bytes, maxPx = 256) }.getOrNull()
                }
            }
        }
        val artModifier = Modifier
            .size(72.dp)
            .shadow(16.dp, RoundedCornerShape(14.dp))
            .clip(RoundedCornerShape(14.dp))
        val art = artBitmap // local val so smart-cast works past the delegate
        if (art != null) {
            androidx.compose.foundation.Image(
                bitmap = art.asImageBitmap(),
                contentDescription = "Album artwork",
                contentScale = ContentScale.Crop,
                modifier = artModifier
            )
        } else if (metadata.artworkUrl != null) {
            AsyncImage(
                model = metadata.artworkUrl,
                contentDescription = "Album artwork",
                contentScale = ContentScale.Crop,
                modifier = artModifier
            )
        }

        Spacer(modifier = Modifier.width(12.dp))

        Column(modifier = Modifier.weight(1f)) {
            if (demoActive) {
                Text(
                    text = "DEMO",
                    color = Color.White.copy(alpha = 0.85f),
                    fontSize = 11.sp,
                    fontWeight = FontWeight.Bold,
                    letterSpacing = 2.sp,
                    modifier = Modifier
                        .padding(bottom = 4.dp)
                        .border(1.dp, Color.White.copy(alpha = 0.3f), RoundedCornerShape(20.dp))
                        .background(Color.White.copy(alpha = 0.16f), RoundedCornerShape(20.dp))
                        .padding(horizontal = 10.dp, vertical = 3.dp),
                )
            }
            metadata.title?.let {
                Text(
                    text = it,
                    color = Color.White,
                    fontSize = 18.sp,
                    fontWeight = FontWeight.Bold,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    style = TextStyle(shadow = TextShadow)
                )
            }
            metadata.artist?.let {
                Text(
                    text = it,
                    color = Color(0xCCFFFFFF),
                    fontSize = 16.sp,
                    fontWeight = FontWeight.Medium,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    style = TextStyle(shadow = TextShadow),
                    modifier = Modifier.padding(top = 2.dp)
                )
            }
        }
    }
}

@Composable
private fun IdleCard(deviceName: String, connectionState: String) {
    Row(
        verticalAlignment = Alignment.CenterVertically,
        modifier = Modifier.padding(12.dp)
    ) {
        Box(
            contentAlignment = Alignment.Center,
            modifier = Modifier
                .size(56.dp)
                .background(AccentColor.copy(alpha = 0.15f), CircleShape)
        ) {
            Icon(
                imageVector = Icons.Filled.Speaker,
                contentDescription = "Speaker",
                tint = AccentColor,
                modifier = Modifier.size(28.dp)
            )
        }

        Spacer(modifier = Modifier.width(12.dp))

        Column(modifier = Modifier.weight(1f)) {
            Text(
                text = deviceName,
                color = Color.White,
                fontSize = 18.sp,
                fontWeight = FontWeight.Bold,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                style = TextStyle(shadow = TextShadow)
            )
            // Truthful, family-readable status per the real ConnectionState enum
            // (ADVERTISING/CONNECTING/CONNECTED/PLAYING/ERROR). No fictional
            // "STREAMING" state; ADVERTISING is the normal idle wait.
            val (statusText, statusReady) = when (connectionState) {
                "PLAYING" -> "Playing" to true
                "CONNECTED" -> "Ready to play" to true
                "ADVERTISING" -> "Waiting for music" to false
                "CONNECTING" -> "Connecting\u2026" to false
                "ERROR" -> "Can't reach the server" to false
                else -> "Waiting for music" to false
            }
            Text(
                text = statusText,
                color = if (statusReady) AccentColor.copy(alpha = 0.85f) else Color(0xFFB0B4BA),
                fontSize = 16.sp,
                style = TextStyle(shadow = TextShadow),
                modifier = Modifier.padding(top = 2.dp)
            )
        }
    }
}

@Composable
private fun ControlButton(
    icon: ImageVector,
    contentDescription: String,
    focused: Boolean,
    accent: Boolean = false,
    enabled: Boolean = true,
    size: Int = 44
) {
    val bgColor = when {
        focused && accent -> AccentColor.copy(alpha = 0.2f)
        focused -> Color.White.copy(alpha = 0.15f)
        else -> Color.White.copy(alpha = 0.15f)
    }
    val borderColor = when {
        focused && accent -> AccentColor
        focused -> Color.White.copy(alpha = 0.4f)
        else -> Color.Transparent
    }
    val iconColor = when {
        accent -> AccentColor
        else -> Color.White
    }

    Box(
        contentAlignment = Alignment.Center,
        modifier = Modifier
            .size(size.dp)
            // Dim a control the server doesn't advertise (I-4). The send is
            // hard-gated in SendspinClient.sendCommand regardless; this just
            // signals unavailability so a 10-ft user isn't left guessing.
            .then(if (enabled) Modifier else Modifier.alpha(0.35f))
            .background(bgColor, CircleShape)
            .then(
                if (focused) Modifier.border(2.dp, borderColor, CircleShape)
                else Modifier
            )
    ) {
        Icon(
            imageVector = icon,
            contentDescription = contentDescription,
            tint = iconColor,
            modifier = Modifier.size((size * 0.5f).dp)
        )
    }
}
