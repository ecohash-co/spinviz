package com.sendspin.tv.doorbell

import android.graphics.Bitmap
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.sendspin.tv.theme.SpinVizPalette

/**
 * Full-screen dim + announcement + live camera (Issue 7).
 *
 * Camera path (phase 1b): HA `camera_proxy` — try MJPEG multipart stream first,
 * else snapshot refresh ~1 Hz. BACK is handled by MainActivity.
 */
@Composable
fun DoorbellOverlay(
    state: DoorbellOverlayCoordinator.UiState,
    haBaseUrl: String,
    haToken: String,
    /** When true, run live feed (MJPEG or 1 Hz poll); false = stop feed. */
    liveRefresh: Boolean = true,
    modifier: Modifier = Modifier,
) {
    val visible = state.visible
    val fadeMs = when (state.phase) {
        DoorbellOverlayCoordinator.Phase.Announcing ->
            DoorbellOverlayCoordinator.ANNOUNCE_MS.toInt()
        DoorbellOverlayCoordinator.Phase.Dismissing ->
            DoorbellOverlayCoordinator.DISMISS_MS.toInt()
        else -> 200
    }

    AnimatedVisibility(
        visible = visible,
        enter = fadeIn(animationSpec = tween(fadeMs.coerceAtLeast(50))),
        exit = fadeOut(animationSpec = tween(fadeMs.coerceAtLeast(50))),
        modifier = modifier.fillMaxSize(),
    ) {
        Box(
            modifier = Modifier
                .fillMaxSize()
                .background(Color(0xCC000000)),
            contentAlignment = Alignment.Center,
        ) {
            Column(
                horizontalAlignment = Alignment.CenterHorizontally,
                modifier = Modifier
                    .widthIn(max = 960.dp)
                    .fillMaxWidth(0.72f)
                    .padding(24.dp),
            ) {
                Text(
                    text = state.title.ifBlank { "Doorbell" },
                    color = SpinVizPalette.Moon,
                    fontSize = 36.sp,
                    fontWeight = FontWeight.Bold,
                    textAlign = TextAlign.Center,
                )
                if (state.subtitle.isNotBlank()) {
                    Spacer(Modifier.height(8.dp))
                    Text(
                        text = state.subtitle,
                        color = SpinVizPalette.Cloud,
                        fontSize = 16.sp,
                        textAlign = TextAlign.Center,
                    )
                }
                Spacer(Modifier.height(20.dp))

                val camera = state.cameraEntity
                if (camera.isNotBlank() && haBaseUrl.isNotBlank() && haToken.isNotBlank()) {
                    CameraProxyVideo(
                        baseUrl = haBaseUrl,
                        token = haToken,
                        cameraEntity = camera,
                        active = liveRefresh &&
                            state.phase != DoorbellOverlayCoordinator.Phase.Dismissing,
                        modifier = Modifier
                            .fillMaxWidth()
                            .aspectRatio(16f / 9f)
                            .clip(RoundedCornerShape(12.dp))
                            .shadow(12.dp, RoundedCornerShape(12.dp))
                            .background(SpinVizPalette.Slate),
                    )
                } else {
                    Box(
                        modifier = Modifier
                            .fillMaxWidth()
                            .aspectRatio(16f / 9f)
                            .clip(RoundedCornerShape(12.dp))
                            .background(SpinVizPalette.Slate),
                        contentAlignment = Alignment.Center,
                    ) {
                        Text(
                            text = "No camera configured",
                            color = SpinVizPalette.Cloud,
                            fontSize = 18.sp,
                        )
                    }
                }

                Spacer(Modifier.height(16.dp))
                Text(
                    text = "BACK to dismiss",
                    color = SpinVizPalette.Cloud,
                    fontSize = 14.sp,
                )
            }
        }
    }
}

/**
 * HA camera_proxy video surface: MJPEG when the server streams multipart,
 * otherwise ~1 Hz JPEG poll (short “clip” of the ring window).
 */
@Composable
private fun CameraProxyVideo(
    baseUrl: String,
    token: String,
    cameraEntity: String,
    active: Boolean,
    modifier: Modifier = Modifier,
) {
    var bitmap by remember(cameraEntity, baseUrl) { mutableStateOf<Bitmap?>(null) }
    var modeLabel by remember(cameraEntity) { mutableStateOf<String?>(null) }
    var error by remember(cameraEntity) { mutableStateOf<String?>(null) }
    val scope = rememberCoroutineScope()

    DisposableEffect(baseUrl, token, cameraEntity, active) {
        if (!active) {
            return@DisposableEffect onDispose { }
        }
        val mainHandler = android.os.Handler(android.os.Looper.getMainLooper())
        val feed = HaCameraProxyFeed(
            scope = scope,
            onFrame = { bmp ->
                // Compose state updates must land on main; feed emits from IO.
                mainHandler.post {
                    bitmap = bmp
                    error = null
                }
            },
            onStatus = { status ->
                mainHandler.post {
                    modeLabel = when (status.mode) {
                        HaCameraProxyFeed.Mode.MJPEG -> "Live"
                        HaCameraProxyFeed.Mode.SNAPSHOT -> "Live · 1 fps"
                        HaCameraProxyFeed.Mode.IDLE -> null
                    }
                }
            },
            onError = { msg ->
                mainHandler.post {
                    if (bitmap == null) error = msg
                }
            },
        )
        feed.start(baseUrl, token, cameraEntity)
        onDispose { feed.stop() }
    }

    Box(modifier = modifier, contentAlignment = Alignment.Center) {
        val bmp = bitmap
        if (bmp != null) {
            Image(
                bitmap = bmp.asImageBitmap(),
                contentDescription = "Doorbell camera",
                contentScale = ContentScale.Crop,
                modifier = Modifier.fillMaxSize(),
            )
            modeLabel?.let { label ->
                Text(
                    text = label,
                    color = SpinVizPalette.Cloud,
                    fontSize = 12.sp,
                    modifier = Modifier
                        .align(Alignment.TopEnd)
                        .padding(10.dp)
                        .background(Color(0x99000000), RoundedCornerShape(6.dp))
                        .padding(horizontal = 8.dp, vertical = 4.dp),
                )
            }
        } else {
            Text(
                text = error?.let { "Camera unavailable" } ?: "Loading camera…",
                color = SpinVizPalette.Cloud,
                fontSize = 18.sp,
            )
        }
    }
}
