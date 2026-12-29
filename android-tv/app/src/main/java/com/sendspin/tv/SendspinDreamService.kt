package com.sendspin.tv

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.os.IBinder
import android.service.dreams.DreamService
import com.sendspin.logging.SpinLog
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.ComposeView
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.LifecycleRegistry
import androidx.lifecycle.setViewTreeLifecycleOwner
import androidx.savedstate.SavedStateRegistry
import androidx.savedstate.SavedStateRegistryController
import androidx.savedstate.SavedStateRegistryOwner
import androidx.savedstate.setViewTreeSavedStateRegistryOwner
import coil.compose.AsyncImage
import com.sendspin.core.SendspinClient

class SendspinDreamService : DreamService() {

    private var playbackService: PlaybackService? = null
    private var bound = false
    private var client by mutableStateOf<SendspinClient?>(null)
    // Held so onDetachedFromWindow can drive it to the terminal states — without
    // this the Compose lifecycle never leaves RESUMED and its coroutines/effects
    // leak for the life of the process (audit 03/P1-4).
    private var lifecycleOwner: DreamLifecycleOwner? = null

    private val connection = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName?, binder: IBinder?) {
            val service = (binder as PlaybackService.LocalBinder).getService()
            playbackService = service
            bound = true
            client = service.client
        }

        override fun onServiceDisconnected(name: ComponentName?) {
            playbackService = null
            bound = false
            client = null
        }
    }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        isInteractive = false
        isFullscreen = true
        isScreenBright = false

        // Bind to PlaybackService
        val intent = Intent(this, PlaybackService::class.java)
        bindService(intent, connection, Context.BIND_AUTO_CREATE)

        // Set up Compose
        val owner = DreamLifecycleOwner()
        lifecycleOwner = owner
        owner.handleLifecycleEvent(Lifecycle.Event.ON_CREATE)
        owner.handleLifecycleEvent(Lifecycle.Event.ON_START)
        owner.handleLifecycleEvent(Lifecycle.Event.ON_RESUME)

        val composeView = ComposeView(this).apply {
            setViewTreeLifecycleOwner(owner)
            setViewTreeSavedStateRegistryOwner(owner)
            setContent {
                DreamContent(client)
            }
        }
        setContentView(composeView)
    }

    override fun onDetachedFromWindow() {
        // Drive the Compose host to a terminal state so its effects/coroutines
        // unwind instead of leaking (audit 03/P1-4).
        lifecycleOwner?.apply {
            handleLifecycleEvent(Lifecycle.Event.ON_PAUSE)
            handleLifecycleEvent(Lifecycle.Event.ON_STOP)
            handleLifecycleEvent(Lifecycle.Event.ON_DESTROY)
        }
        lifecycleOwner = null
        if (bound) {
            unbindService(connection)
            bound = false
        }
        super.onDetachedFromWindow()
    }
}

@Composable
private fun DreamContent(client: SendspinClient?) {
    val metadata = client?.metadata?.collectAsState()?.value

    // OLED burn-in guard: drift the whole card along a slow ~90s Lissajous path
    // so static art/text never pins to the same pixels.
    val infinite = rememberInfiniteTransition(label = "burnInDrift")
    val phase by infinite.animateFloat(
        initialValue = 0f,
        targetValue = (2 * Math.PI).toFloat(),
        animationSpec = infiniteRepeatable(
            animation = tween(durationMillis = 90_000, easing = LinearEasing),
        ),
        label = "driftPhase",
    )
    val driftX = (kotlin.math.sin(phase) * 24f).dp
    val driftY = (kotlin.math.cos(phase * 0.7f) * 16f).dp

    Box(
        contentAlignment = Alignment.Center,
        modifier = Modifier
            .fillMaxSize()
            .background(Color.Black)
    ) {
        if (metadata?.title != null) {
            Column(
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.Center,
                modifier = Modifier.offset(x = driftX, y = driftY)
            ) {
                // Album art
                if (metadata.artworkUrl != null) {
                    AsyncImage(
                        model = metadata.artworkUrl,
                        contentDescription = "Album artwork",
                        contentScale = ContentScale.Crop,
                        modifier = Modifier
                            .size(200.dp)
                            .clip(RoundedCornerShape(16.dp))
                    )
                } else {
                    Box(
                        contentAlignment = Alignment.Center,
                        modifier = Modifier
                            .size(200.dp)
                            .background(Color(0xFF1C1C1E), RoundedCornerShape(16.dp))
                    ) {
                        Text(
                            text = "\u266A",
                            color = Color(0xFF444444),
                            fontSize = 64.sp
                        )
                    }
                }

                Spacer(modifier = Modifier.height(24.dp))

                // Title
                Text(
                    text = metadata.title ?: "",
                    color = Color.White,
                    fontSize = 24.sp,
                    fontWeight = FontWeight.Bold,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                    textAlign = TextAlign.Center
                )

                // Artist
                metadata.artist?.let {
                    Spacer(modifier = Modifier.height(8.dp))
                    Text(
                        text = it,
                        color = Color(0xCCFFFFFF),
                        fontSize = 18.sp,
                        fontWeight = FontWeight.Medium,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        textAlign = TextAlign.Center
                    )
                }

                // Progress bar — interpolate locally between server updates so
                // it ticks smoothly instead of freezing until the next
                // server/state lands (matches the MainActivity overlay).
                if (metadata.durationMs > 0) {
                    val anchorWall = remember(metadata.progressMs, metadata.durationMs, metadata.isPlaying) {
                        System.currentTimeMillis()
                    }
                    var nowMs by remember { mutableStateOf(System.currentTimeMillis()) }
                    LaunchedEffect(metadata.isPlaying, metadata.progressMs, metadata.durationMs) {
                        while (metadata.isPlaying) {
                            nowMs = System.currentTimeMillis()
                            kotlinx.coroutines.delay(250)
                        }
                    }
                    val effective = (metadata.progressMs + (nowMs - anchorWall))
                        .coerceIn(0L, metadata.durationMs)
                    val progress = (effective.toFloat() / metadata.durationMs).coerceIn(0f, 1f)
                    Spacer(modifier = Modifier.height(24.dp))
                    Box(
                        modifier = Modifier
                            .fillMaxWidth(0.4f)
                            .height(3.dp)
                    ) {
                        Box(
                            modifier = Modifier
                                .fillMaxWidth()
                                .height(3.dp)
                                .background(Color(0x33FFFFFF), RoundedCornerShape(1.5.dp))
                        )
                        Box(
                            modifier = Modifier
                                .fillMaxWidth(fraction = progress)
                                .height(3.dp)
                                .background(com.sendspin.tv.theme.SpinVizPalette.Accent, RoundedCornerShape(1.5.dp))
                        )
                    }
                }
            }
        } else {
            // No metadata — dim branding
            Text(
                text = "SpinViz",
                color = Color(0xFF333333),
                fontSize = 32.sp,
                fontWeight = FontWeight.Light
            )
        }
    }
}

private class DreamLifecycleOwner : LifecycleOwner, SavedStateRegistryOwner {
    private val lifecycleRegistry = LifecycleRegistry(this)
    private val savedStateRegistryController = SavedStateRegistryController.create(this)

    init {
        savedStateRegistryController.performRestore(null)
    }

    override val lifecycle: Lifecycle
        get() = lifecycleRegistry

    override val savedStateRegistry: SavedStateRegistry
        get() = savedStateRegistryController.savedStateRegistry

    fun handleLifecycleEvent(event: Lifecycle.Event) {
        lifecycleRegistry.handleLifecycleEvent(event)
    }
}
