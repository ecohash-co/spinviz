package com.sendspin.tv

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.getValue
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.sendspin.logging.SpinLog
import com.sendspin.tv.theme.TvSafeInset
import kotlinx.coroutines.delay

/**
 * Bottom-center overlay that tells the user what the app is waiting on
 * when there's no music yet.
 *
 * Visible only in transitional states (ADVERTISING, CONNECTING, ERROR). Once
 * the client reaches CONNECTED or PLAYING we fade out; a brief "Connected"
 * confirmation shows for 2.5s on the low-to-steady transition.
 *
 * Placement is intentionally bottom-center, not full-screen — the visualizer
 * keeps animating underneath so the app never looks frozen. Text is large
 * enough for 10ft viewing.
 */
@Composable
fun ConnectionStatusOverlay(
    connectionState: String,
    host: String?,
    serverId: String?,
    lastError: String?,
    demoActive: Boolean = false,
    modifier: Modifier = Modifier,
) {
    // Show a brief "Connected to ..." blip when we first reach CONNECTED.
    var showConfirmation by remember { mutableStateOf(false) }
    // Demo playback is treated like PLAYING: hide the searching pill so the
    // visuals (and now-playing DEMO badge) have the screen.
    val effectiveState = if (demoActive) "PLAYING" else connectionState
    var lastStableState by remember { mutableStateOf(effectiveState) }

    LaunchedEffect(effectiveState) {
        if (effectiveState == "CONNECTED" && lastStableState != "CONNECTED" &&
            lastStableState != "PLAYING") {
            showConfirmation = true
            delay(2_500)
            showConfirmation = false
        }
        lastStableState = effectiveState
    }

    // Never render the raw exception at 10ft ("mDNS fail -3", "failed to connect
    // to /192.168.4.22 (port 8927) after 5000ms"). Log it for developers; show
    // the family a calm, actionable line instead.
    LaunchedEffect(lastError) {
        if (!lastError.isNullOrBlank()) {
            SpinLog.w("ConnectionStatus", "connection error (raw): $lastError")
        }
    }

    val content: Triple<String, String?, Accent>? = when (effectiveState) {
        "STOPPED" -> null  // app shutting down; don't shout at the user
        "ADVERTISING" -> Triple(
            "Searching for Music Assistant…",
            "Press OK to try the visuals — or add this TV in Music Assistant",
            Accent.Info,
        )
        "CONNECTING" -> Triple(
            "Connecting…",
            host?.let { "to $it" },
            Accent.Info,
        )
        "CONNECTED" -> if (showConfirmation) {
            Triple("Connected", serverId?.let { "to $it" }, Accent.Ok)
        } else null
        "PLAYING" -> null
        "ERROR" -> Triple(
            "Can't find your music right now",
            "Make sure Music Assistant is on — we'll keep trying.",
            Accent.Error,
        )
        else -> null
    }

    AnimatedVisibility(
        visible = content != null,
        enter = fadeIn(),
        exit = fadeOut(),
        modifier = modifier,
    ) {
        Box(
            modifier = Modifier.fillMaxSize().padding(
                start = TvSafeInset,
                end = TvSafeInset,
                bottom = 72.dp.coerceAtLeast(TvSafeInset),
            ),
            contentAlignment = Alignment.BottomCenter,
        ) {
            content?.let { (title, subtitle, accent) ->
                StatusPill(title = title, subtitle = subtitle, accent = accent)
            }
        }
    }
}

private enum class Accent(val dotColor: Color) {
    Info(Color(0xFF80C8FF)),
    Ok(Color(0xFF78E08F)),
    Error(Color(0xFFFF8A80)),
}

@Composable
private fun StatusPill(title: String, subtitle: String?, accent: Accent) {
    Column(
        horizontalAlignment = Alignment.CenterHorizontally,
        modifier = Modifier
            .shadow(elevation = 10.dp, shape = RoundedCornerShape(14.dp))
            .background(Color(0xDD0A0B0E), RoundedCornerShape(14.dp))
            .padding(horizontal = 28.dp, vertical = 18.dp),
    ) {
        Box(
            modifier = Modifier
                .height(6.dp)
                .padding(bottom = 4.dp),
        ) {
            // A single colored hairline above the title acts as the accent.
            Box(
                modifier = Modifier
                    .height(3.dp)
                    .background(accent.dotColor, RoundedCornerShape(2.dp))
                    .padding(horizontal = 24.dp),
            )
        }
        Text(
            text = title,
            color = Color.White,
            fontSize = 24.sp,
            fontWeight = FontWeight.Medium,
            fontFamily = FontFamily.Default,
            textAlign = TextAlign.Center,
        )
        if (!subtitle.isNullOrBlank()) {
            Spacer(Modifier.height(4.dp))
            Text(
                text = subtitle,
                color = Color(0xFFB0B4BA),
                fontSize = 16.sp,
                fontFamily = FontFamily.Monospace,
                textAlign = TextAlign.Center,
            )
        }
    }
}
