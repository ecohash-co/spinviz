package com.sendspin.tv.display

import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.SizeTransform
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import coil.compose.AsyncImage
import com.sendspin.logging.SpinLog
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.withContext

/** Family-facing copy for Art & Photos. Never surface raw exceptions. */
object PhotoLibraryCopy {
    const val NOT_CONFIGURED =
        "Photo library isn’t set up. Open Settings → Advanced to point at your photo server."
    const val UNREACHABLE = "Couldn’t reach the photo server."
}

/**
 * Aspect-fit (letterboxed) photo slideshow. Polls `/frame/next`, crossfades, and respects
 * [RustFrameClient.Frame.dwellSeconds]. Attribution is dim (burn-in safe).
 *
 * Audio / overlays are owned by the parent; this view is display-only.
 */
@Composable
fun PhotoModeScreen(
    baseUrl: String,
    channelId: String,
    /** Crossfade duration in ms (Issue 5). 0 = hard cut. */
    transitionDurationMs: Int = 650,
    modifier: Modifier = Modifier,
) {
    var frame by remember { mutableStateOf<RustFrameClient.Frame?>(null) }
    var absoluteUrl by remember { mutableStateOf<String?>(null) }
    var error by remember { mutableStateOf<String?>(null) }
    val fadeMs = transitionDurationMs.coerceAtLeast(0)

    LaunchedEffect(baseUrl, channelId) {
        frame = null
        absoluteUrl = null
        error = null
        if (baseUrl.isBlank()) {
            error = PhotoLibraryCopy.NOT_CONFIGURED
            return@LaunchedEffect
        }
        val client = RustFrameClient(baseUrl)
        while (isActive) {
            val next = withContext(Dispatchers.IO) {
                runCatching { client.fetchNext(channelId) }
            }
            next.onSuccess { f ->
                frame = f
                absoluteUrl = f.absoluteImageUrl(client.baseUrl)
                error = null
                delay(f.dwellSeconds * 1000L)
            }.onFailure { e ->
                SpinLog.w(TAG, "frame/next failed: ${e.message}")
                error = PhotoLibraryCopy.UNREACHABLE
                // Back off before retry so a dead server doesn't spin the CPU.
                delay(5_000)
            }
        }
    }

    Box(
        modifier = modifier
            .fillMaxSize()
            .background(Color.Black),
    ) {
        // Overlapping fade (not sequential) so we never drop to black between photos.
        AnimatedContent(
            targetState = absoluteUrl,
            transitionSpec = {
                if (fadeMs <= 0) {
                    fadeIn(animationSpec = androidx.compose.animation.core.tween(0)) togetherWith
                        fadeOut(animationSpec = androidx.compose.animation.core.tween(0))
                } else {
                    (fadeIn(animationSpec = androidx.compose.animation.core.tween(fadeMs)) togetherWith
                        fadeOut(animationSpec = androidx.compose.animation.core.tween(fadeMs)))
                        .using(SizeTransform(clip = false))
                }
            },
            label = "photoCrossfade",
            modifier = Modifier.fillMaxSize(),
        ) { url ->
            if (url != null) {
                // Fit, not Crop: rustFrame serves photos at native aspect (portrait,
                // square, and landscape all come through unmodified — see
                // RustFrameClient). Crop on a 16:9 canvas center-crops a portrait
                // photo down to a sliver at ~2.5x zoom, which reads as "super
                // zoomed in." Letterbox/pillarbox on the black background instead
                // of cropping.
                AsyncImage(
                    model = url,
                    contentDescription = frame?.title?.ifBlank { "Photo" } ?: "Photo",
                    contentScale = ContentScale.Fit,
                    modifier = Modifier.fillMaxSize(),
                )
            } else {
                // Keep previous layer visible — empty box only on true first load.
                Box(Modifier.fillMaxSize())
            }
        }

        val attr = frame?.attribution?.trim().orEmpty()
        val title = frame?.title?.trim().orEmpty()
        if (attr.isNotEmpty() || title.isNotEmpty()) {
            Text(
                text = listOf(title, attr).filter { it.isNotEmpty() }.joinToString(" · "),
                color = Color.White.copy(alpha = 0.55f),
                fontSize = 14.sp,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier
                    .align(Alignment.BottomStart)
                    .padding(24.dp)
                    .background(Color.Black.copy(alpha = 0.35f), RoundedCornerShape(8.dp))
                    .padding(horizontal = 12.dp, vertical = 6.dp),
            )
        }

        if (error != null && absoluteUrl == null) {
            Text(
                text = error ?: PhotoLibraryCopy.UNREACHABLE,
                color = Color.White.copy(alpha = 0.7f),
                fontSize = 18.sp,
                modifier = Modifier
                    .align(Alignment.Center)
                    .padding(32.dp),
            )
        }
    }
}

private const val TAG = "PhotoMode"
