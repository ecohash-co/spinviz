package com.sendspin.tv

import android.graphics.Bitmap
import android.os.Bundle
import android.text.method.ScrollingMovementMethod
import android.widget.TextView
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.setContent
import androidx.compose.foundation.Image
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import com.sendspin.logging.SpinLog
import com.sendspin.tv.logging.LogConfig
import com.sendspin.projectm.PresetPack
import com.sendspin.tv.display.DisplayMode
import com.sendspin.tv.display.PhotoLibraryCopy
import com.sendspin.tv.display.RustFrameClient
import com.sendspin.tv.ha.HaBaseUrlPolicy
import com.sendspin.tv.ha.HaLanAddress
import com.sendspin.tv.ha.HaPairingServer
import com.sendspin.tv.ha.HaPairingSession
import com.sendspin.tv.ha.QrBitmap
import com.sendspin.tv.prefs.DoorbellPrefs
import com.sendspin.tv.prefs.HaPrefs
import com.sendspin.tv.prefs.VizPrefs
import com.sendspin.tv.theme.SpinVizPalette
import com.sendspin.tv.theme.SpinVizTheme
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.withContext

/**
 * Settings screen. Family block first (display mode, visual knobs, player name,
 * licenses); Home Assistant / doorbell / photo-server host live under a
 * collapsed Advanced row so a household remote never lands on a URL field.
 *
 * Launch via the ⚙ Settings row in the vibe browser (activity is not exported).
 */
class SettingsActivity : ComponentActivity() {

    private var pairingServer: HaPairingServer? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val config = LogConfig(this)
        val viz = VizPrefs(this)
        val ha = HaPrefs(this)
        val doorbell = DoorbellPrefs(this)
        setContent {
            SpinVizTheme {
                Surface(modifier = Modifier.fillMaxSize()) {
                    SettingsScreen(
                        config = config,
                        vizPrefs = viz,
                        haPrefs = ha,
                        doorbellPrefs = doorbell,
                        firebaseCompiled = BuildConfig.FIREBASE_ENABLED,
                        showDeveloper = BuildConfig.DEBUG,
                        onTestLog = {
                            SpinLog.i("Settings", "Test log from SettingsActivity (device=${config.deviceId})")
                        },
                        pairingServerProvider = {
                            pairingServer ?: HaPairingServer(
                                onTokenReceived = { token ->
                                    ha.token = token
                                    ha.enabled = true
                                    SpinLog.i("Settings", "HA token paired (${token.length} chars)")
                                },
                                onSessionEnded = { reason ->
                                    SpinLog.i("Settings", "HA pairing ended: $reason")
                                },
                            ).also { pairingServer = it }
                        },
                        stopPairing = {
                            pairingServer?.stop("user")
                            pairingServer = null
                        },
                    )
                }
            }
        }
    }

    override fun onStop() {
        // Home / leaving Settings must tear the listener down — TTL alone
        // only fires after a client connects (or the accept poll wakes).
        pairingServer?.stop("activity_stop")
        pairingServer = null
        super.onStop()
    }

    override fun onDestroy() {
        pairingServer?.stop("activity_destroy")
        pairingServer = null
        super.onDestroy()
    }
}

@Composable
private fun SettingsScreen(
    config: LogConfig,
    vizPrefs: VizPrefs,
    haPrefs: HaPrefs,
    doorbellPrefs: DoorbellPrefs,
    firebaseCompiled: Boolean,
    showDeveloper: Boolean,
    onTestLog: () -> Unit,
    pairingServerProvider: () -> HaPairingServer,
    stopPairing: () -> Unit,
) {
    val context = LocalContext.current
    val displayModeFocus = remember { FocusRequester() }
    var advancedExpanded by remember { mutableStateOf(false) }
    var showLicenses by remember { mutableStateOf(false) }
    var lokiUrl by remember { mutableStateOf(config.lokiUrl) }
    var lokiEnabled by remember { mutableStateOf(config.lokiEnabled) }
    var crashEnabled by remember { mutableStateOf(config.crashlyticsEnabled) }
    var animationFps by remember { mutableStateOf(vizPrefs.animationFps) }
    var visualIntensity by remember { mutableStateOf(vizPrefs.visualIntensity) }
    var comfortReduceFlashes by remember { mutableStateOf(vizPrefs.comfortReduceFlashes) }
    var comfortReduceMotion by remember { mutableStateOf(vizPrefs.comfortReduceMotion) }
    var transitionDuration by remember { mutableStateOf(vizPrefs.transitionDuration) }
    var haEnabled by remember { mutableStateOf(haPrefs.enabled) }
    var haBaseUrl by remember { mutableStateOf(haPrefs.baseUrl) }
    var haUrlError by remember { mutableStateOf<String?>(null) }
    var haTokenDraft by remember { mutableStateOf("") }
    var haTokenVisible by remember { mutableStateOf(false) }
    var haHasToken by remember { mutableStateOf(haPrefs.hasToken) }
    var doorbellEnabled by remember { mutableStateOf(doorbellPrefs.enabled) }
    var doorbellEntities by remember { mutableStateOf(doorbellPrefs.doorbellEntities) }
    var doorbellCamera by remember { mutableStateOf(doorbellPrefs.cameraEntity) }
    var doorbellTitle by remember { mutableStateOf(doorbellPrefs.announcementTitle) }
    var doorbellDuration by remember { mutableStateOf(doorbellPrefs.duration) }
    var doorbellDuck by remember { mutableStateOf(doorbellPrefs.duck) }
    var playerName by remember { mutableStateOf(vizPrefs.playerName) }
    var displayMode by remember { mutableStateOf(vizPrefs.displayMode) }
    var cinematicAmbient by remember { mutableStateOf(vizPrefs.cinematicAmbient) }
    var rustFrameBaseUrl by remember { mutableStateOf(vizPrefs.rustFrameBaseUrl) }
    var rustFrameChannelId by remember { mutableStateOf(vizPrefs.rustFrameChannelId) }
    var preferredPack by remember { mutableStateOf(vizPrefs.preferredPresetPack) }
    var channels by remember { mutableStateOf<List<RustFrameClient.Channel>>(emptyList()) }
    var channelsError by remember { mutableStateOf<String?>(null) }
    var channelsLoading by remember { mutableStateOf(false) }
    var pairingSession by remember { mutableStateOf<HaPairingSession?>(null) }
    var pairingQr by remember { mutableStateOf<Bitmap?>(null) }
    var pairingStatus by remember { mutableStateOf<String?>(null) }
    var pairingUrl by remember { mutableStateOf<String?>(null) }

    DisposableEffect(Unit) {
        onDispose { stopPairing() }
    }

    // Refresh pairing countdown / detect completion.
    LaunchedEffect(pairingSession) {
        if (pairingSession == null) return@LaunchedEffect
        while (isActive && pairingSession != null) {
            delay(1_000)
            val live = pairingServerProvider().session
            if (live == null || live.used || live.isExpired()) {
                val reason = when {
                    live?.used == true -> "Token saved on this TV."
                    live?.isExpired() == true -> "Pairing code expired."
                    else -> "Pairing ended."
                }
                pairingStatus = reason
                if (live?.used == true) {
                    haHasToken = haPrefs.hasToken
                    haEnabled = haPrefs.enabled
                    haTokenDraft = ""
                    haTokenVisible = false
                }
                pairingSession = null
                pairingQr = null
                pairingUrl = null
                break
            }
            pairingStatus = "Code ${live.code} · ${live.remainingSeconds()}s left"
        }
    }

    LaunchedEffect(playerName) {
        delay(1_500)
        if (playerName.trim() != vizPrefs.playerName) vizPrefs.playerName = playerName
    }
    LaunchedEffect(rustFrameBaseUrl) {
        delay(800)
        if (rustFrameBaseUrl.trim() != vizPrefs.rustFrameBaseUrl) {
            vizPrefs.rustFrameBaseUrl = rustFrameBaseUrl
        }
    }

    // Channel list only while Advanced is open and a host is set — never probe
    // the network from the family screen.
    LaunchedEffect(rustFrameBaseUrl, advancedExpanded) {
        if (!advancedExpanded || rustFrameBaseUrl.isBlank()) {
            channels = emptyList()
            channelsError = null
            channelsLoading = false
            return@LaunchedEffect
        }
        channelsLoading = true
        channelsError = null
        val result = withContext(Dispatchers.IO) {
            runCatching { RustFrameClient(rustFrameBaseUrl).fetchChannels() }
        }
        channelsLoading = false
        result.onSuccess { channels = it }
            .onFailure {
                channelsError = PhotoLibraryCopy.UNREACHABLE
                channels = emptyList()
            }
    }

    LaunchedEffect(showLicenses) {
        if (!showLicenses) {
            runCatching { displayModeFocus.requestFocus() }
        }
    }

    if (showLicenses) {
        LicensesNoticeScreen(
            notice = remember { loadOpenSourceNotice(context) },
            onClose = { showLicenses = false },
        )
    } else Column(
        modifier = Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(40.dp),
        verticalArrangement = Arrangement.spacedBy(16.dp),
    ) {
        Text("SpinViz — Settings", style = MaterialTheme.typography.headlineMedium)
        Text(
            "SpinViz plays from Music Assistant on your local network.",
            style = MaterialTheme.typography.bodyMedium,
            color = SpinVizPalette.Cloud,
        )

        // ---- Family: display mode first so IME is never first-focus --------
        Spacer(Modifier.height(8.dp))
        Text("Display mode", style = MaterialTheme.typography.titleLarge)
        Text(
            "What fills the screen while music plays. Live Visualizer is the default. " +
                "Art & Photos shows a slideshow from your photo server. " +
                "Ambient renders calm shader scenes that react gently to the music.",
            style = MaterialTheme.typography.bodyMedium,
            color = SpinVizPalette.Cloud,
        )
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            DisplayMode.entries.forEachIndexed { index, mode ->
                val selected = displayMode == mode
                Button(
                    onClick = {
                        displayMode = mode
                        vizPrefs.displayMode = mode
                    },
                    modifier = if (index == 0) Modifier.focusRequester(displayModeFocus) else Modifier,
                    colors = ButtonDefaults.buttonColors(
                        containerColor = if (selected) SpinVizPalette.Accent else SpinVizPalette.Fog,
                        contentColor = if (selected) SpinVizPalette.Night else SpinVizPalette.Moon,
                    ),
                ) { Text(mode.label) }
            }
        }
        Spacer(Modifier.height(8.dp))
        Text("Ambient visuals", style = MaterialTheme.typography.titleMedium)
        Text(
            "When the Ambient vibe is selected, Cinematic uses six GLSL scenes. " +
                "Classic plays the MilkDrop ambient pack. Default is Cinematic.",
            style = MaterialTheme.typography.bodyMedium,
            color = SpinVizPalette.Cloud,
        )
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Button(
                onClick = {
                    cinematicAmbient = true
                    vizPrefs.cinematicAmbient = true
                },
                colors = ButtonDefaults.buttonColors(
                    containerColor = if (cinematicAmbient) SpinVizPalette.Accent else SpinVizPalette.Fog,
                    contentColor = if (cinematicAmbient) SpinVizPalette.Night else SpinVizPalette.Moon,
                ),
            ) { Text("Cinematic") }
            Button(
                onClick = {
                    cinematicAmbient = false
                    vizPrefs.cinematicAmbient = false
                },
                colors = ButtonDefaults.buttonColors(
                    containerColor = if (!cinematicAmbient) SpinVizPalette.Accent else SpinVizPalette.Fog,
                    contentColor = if (!cinematicAmbient) SpinVizPalette.Night else SpinVizPalette.Moon,
                ),
            ) { Text("Classic (MilkDrop)") }
        }

        if (displayMode == DisplayMode.PHOTOS && rustFrameBaseUrl.isBlank()) {
            Text(
                PhotoLibraryCopy.NOT_CONFIGURED,
                style = MaterialTheme.typography.bodyMedium,
                color = SpinVizPalette.Amber,
            )
        }

        Spacer(Modifier.height(8.dp))
        Text("Preset library", style = MaterialTheme.typography.titleLarge)
        Text(
            "Starter pack (~200 curated visuals across every vibe) is the default and " +
                "fits small TV disks. Full library (~9,800 presets) needs ~200 MB free " +
                "and re-extracts on next launch after you switch.",
            style = MaterialTheme.typography.bodyMedium,
            color = SpinVizPalette.Cloud,
        )
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            PresetPack.entries.forEach { pack ->
                val selected = preferredPack == pack
                Button(
                    onClick = {
                        preferredPack = pack
                        vizPrefs.preferredPresetPack = pack
                    },
                    colors = ButtonDefaults.buttonColors(
                        containerColor = if (selected) SpinVizPalette.Accent else SpinVizPalette.Fog,
                        contentColor = if (selected) SpinVizPalette.Night else SpinVizPalette.Moon,
                    ),
                ) { Text(pack.label) }
            }
        }

        Spacer(Modifier.height(8.dp))
        Text("Visualizer", style = MaterialTheme.typography.titleLarge)
        Text(
            "Animation speed (Live Visualizer mode). Motion always renders smoothly; " +
                "this dials how fast the patterns evolve. Lower = calmer.",
            style = MaterialTheme.typography.bodyMedium,
            color = SpinVizPalette.Cloud,
        )
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            AnimationSpeedChoice(60,  "Full speed", animationFps) { animationFps = it; vizPrefs.animationFps = it }
            AnimationSpeedChoice(90,  "Gentle",     animationFps) { animationFps = it; vizPrefs.animationFps = it }
            AnimationSpeedChoice(120, "Classic",    animationFps) { animationFps = it; vizPrefs.animationFps = it }
            AnimationSpeedChoice(180, "Meditative", animationFps) { animationFps = it; vizPrefs.animationFps = it }
        }

        Spacer(Modifier.height(8.dp))
        Text(
            "Visual intensity. How strongly the visuals react to the music. " +
                "Frame rate stays smooth at every level — Calm is gentler, " +
                "Energetic pulses harder to the beat.",
            style = MaterialTheme.typography.bodyMedium,
            color = SpinVizPalette.Cloud,
        )
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            VizPrefs.Intensity.entries.forEach { level ->
                IntensityChoice(level, visualIntensity) {
                    visualIntensity = it
                    vizPrefs.visualIntensity = it
                }
            }
        }

        Spacer(Modifier.height(8.dp))
        Text("Comfort", style = MaterialTheme.typography.titleMedium)
        Text(
            "Lower flash and motion in the visualizer. Caps beat flashes and bloom; " +
                "does not alter the scene (camera drift is not reduced).",
            style = MaterialTheme.typography.bodyMedium,
            color = SpinVizPalette.Cloud,
        )
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text("Reduce flashes", modifier = Modifier.padding(end = 16.dp))
            Switch(checked = comfortReduceFlashes, onCheckedChange = {
                comfortReduceFlashes = it
                vizPrefs.comfortReduceFlashes = it
            })
        }
        Text(
            "Caps beat flashes (amplitude ×0.6, at most 2.5 beats/s) and bloom ×0.6. " +
                "Does not alter the scene.",
            style = MaterialTheme.typography.bodyMedium,
            color = SpinVizPalette.Cloud,
        )
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text("Reduce motion", modifier = Modifier.padding(end = 16.dp))
            Switch(checked = comfortReduceMotion, onCheckedChange = {
                comfortReduceMotion = it
                vizPrefs.comfortReduceMotion = it
            })
        }
        Text(
            "Calmer beat tail (×1.5 longer), bloom ×0.6, feedback ×0.5, slower fluid " +
                "(speed ×0.6, paint ×0.7), projectM at Calm intensity.",
            style = MaterialTheme.typography.bodyMedium,
            color = SpinVizPalette.Cloud,
        )

        Spacer(Modifier.height(8.dp))
        Text("Transitions", style = MaterialTheme.typography.titleMedium)
        Text(
            "Crossfade between visualizations. Soft cuts blend the outgoing and " +
                "incoming frames — no hard black flash. Off restores instant cuts.",
            style = MaterialTheme.typography.bodyMedium,
            color = SpinVizPalette.Cloud,
        )
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            VizPrefs.TransitionDuration.entries.forEach { td ->
                val selected = transitionDuration == td
                Button(
                    onClick = {
                        transitionDuration = td
                        vizPrefs.transitionDuration = td
                    },
                    colors = ButtonDefaults.buttonColors(
                        containerColor = if (selected) SpinVizPalette.Accent else SpinVizPalette.Fog,
                        contentColor = if (selected) SpinVizPalette.Night else SpinVizPalette.Moon,
                    ),
                ) { Text(td.label, fontSize = 16.sp) }
            }
        }

        Spacer(Modifier.height(8.dp))
        Text("Player", style = MaterialTheme.typography.titleLarge)
        Text(
            "Name this TV shows as in Music Assistant — e.g. \"Kitchen SpinViz\". " +
                "Leave blank for the default (${VizPrefs.defaultPlayerName(context)}). " +
                "Takes effect within a few seconds.",
            style = MaterialTheme.typography.bodyMedium,
            color = SpinVizPalette.Cloud,
        )
        OutlinedTextField(
            value = playerName,
            onValueChange = { playerName = it },
            label = { Text("Player name") },
            singleLine = true,
            modifier = Modifier.fillMaxWidth(),
        )

        Spacer(Modifier.height(8.dp))
        Button(
            onClick = { showLicenses = true },
            colors = ButtonDefaults.buttonColors(
                containerColor = SpinVizPalette.Fog,
                contentColor = SpinVizPalette.Moon,
            ),
        ) { Text("Open-source licenses") }

        // ---- Support (passion-project donation ask; TV has no usable browser,
        // so show the URL as text the user can visit on a phone/computer) ----
        Spacer(Modifier.height(24.dp))
        Text(
            "Support SpinViz",
            style = MaterialTheme.typography.titleLarge,
            color = SpinVizPalette.Moon,
        )
        Text(
            "SpinViz is a free, open-source passion project — no ads, no accounts, " +
                "no data collection. If it brings joy to your living room, " +
                "you can buy the developer a coffee:",
            style = MaterialTheme.typography.bodyMedium,
            color = SpinVizPalette.Cloud,
        )
        Text(
            "buymeacoffee.com/ecohash_co",
            style = MaterialTheme.typography.bodyLarge,
            color = SpinVizPalette.Accent,
        )

        // ---- Advanced (collapsed: widgets not composed, so not focusable) ---
        Spacer(Modifier.height(24.dp))
        Button(
            onClick = { advancedExpanded = !advancedExpanded },
            colors = ButtonDefaults.buttonColors(
                containerColor = SpinVizPalette.Fog,
                contentColor = SpinVizPalette.Moon,
            ),
            modifier = Modifier.fillMaxWidth(),
        ) { Text(if (advancedExpanded) "Advanced ▾" else "Advanced ▸") }

        if (advancedExpanded) {
        Spacer(Modifier.height(8.dp))
        Text("Photo library", style = MaterialTheme.typography.titleLarge)
        Text(
            "Host that serves the Art & Photos slideshow. Leave blank if you are not using photo mode.",
            style = MaterialTheme.typography.bodyMedium,
            color = SpinVizPalette.Cloud,
        )
        OutlinedTextField(
            value = rustFrameBaseUrl,
            onValueChange = { rustFrameBaseUrl = it },
            label = { Text("Photo server URL") },
            placeholder = { Text("http://photos.local:8085") },
            singleLine = true,
            modifier = Modifier.fillMaxWidth(),
        )
        if (rustFrameBaseUrl.isNotBlank()) {
            when {
                channelsLoading -> Text("Loading channels…", color = SpinVizPalette.Cloud)
                channelsError != null -> Text(
                    PhotoLibraryCopy.UNREACHABLE,
                    color = SpinVizPalette.Cloud,
                )
                channels.isEmpty() -> Text("No channels returned.", color = SpinVizPalette.Cloud)
                else -> {
                    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        channels.chunked(3).forEach { row ->
                            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                row.forEach { ch ->
                                    val selected = rustFrameChannelId == ch.id
                                    Button(
                                        onClick = {
                                            rustFrameChannelId = ch.id
                                            vizPrefs.rustFrameChannelId = ch.id
                                        },
                                        colors = ButtonDefaults.buttonColors(
                                            containerColor = if (selected) {
                                                SpinVizPalette.Accent
                                            } else {
                                                SpinVizPalette.Fog
                                            },
                                            contentColor = if (selected) {
                                                SpinVizPalette.Night
                                            } else {
                                                SpinVizPalette.Moon
                                            },
                                        ),
                                    ) { Text(ch.name, fontSize = 16.sp) }
                                }
                            }
                        }
                    }
                }
            }
        }

        // Opt-in side-channel for speaker grouping + queue view. The core
        // Sendspin player works without any of this; leaving the toggle off
        // keeps zero-config playback exactly as it was.
        Spacer(Modifier.height(24.dp))
        Text("Multiroom / Home Assistant", style = MaterialTheme.typography.titleLarge)
        Text(
            "Connect to Home Assistant to group this TV with other speakers and " +
                "see the play queue. Optional — music plays fine without it.",
            style = MaterialTheme.typography.bodyMedium,
            color = SpinVizPalette.Cloud,
        )
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text("Enable multiroom", modifier = Modifier.padding(end = 16.dp))
            Switch(checked = haEnabled, onCheckedChange = {
                haEnabled = it
                haPrefs.enabled = it
            })
        }
        OutlinedTextField(
            value = haBaseUrl,
            onValueChange = {
                haBaseUrl = it
                when {
                    it.isBlank() || HaBaseUrlPolicy.isAllowed(it) -> {
                        haPrefs.baseUrl = it
                        haUrlError = null
                    }
                    else -> haUrlError = "HTTP is only allowed for LAN Home Assistant " +
                        "(RFC1918 / .local). Use HTTPS for remote hosts."
                }
            },
            label = { Text("Home Assistant URL") },
            placeholder = { Text("http://homeassistant.local:8123") },
            singleLine = true,
            enabled = haEnabled,
            isError = haUrlError != null,
            modifier = Modifier.fillMaxWidth(),
        )
        haUrlError?.let { err ->
            Text(err, style = MaterialTheme.typography.bodyMedium, color = SpinVizPalette.Amber)
        }
        Text(
            "Hint: many homes resolve homeassistant.local on the LAN. " +
                "Token status: ${if (haHasToken) "Paired ✓" else "Not paired"}.",
            style = MaterialTheme.typography.bodyMedium,
            color = SpinVizPalette.Cloud,
        )

        Spacer(Modifier.height(8.dp))
        Text("Pair token from phone", style = MaterialTheme.typography.titleMedium)
        Text(
            "Start pairing, scan the QR (or open the URL) on a phone on the same " +
                "Wi-Fi, paste your HA long-lived token. The token is POSTed only to " +
                "this TV and never leaves the device.",
            style = MaterialTheme.typography.bodyMedium,
            color = SpinVizPalette.Cloud,
        )
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Button(
                onClick = {
                    stopPairing()
                    val server = pairingServerProvider()
                    val session = server.start()
                    if (session == null) {
                        pairingStatus = "Could not start pairing server."
                        return@Button
                    }
                    val lan = HaLanAddress.resolve(context) ?: "TV-IP"
                    val url = HaPairingSession.pairUrl(lan, session.port, session.code)
                    pairingSession = session
                    pairingUrl = url
                    pairingStatus = "Code ${session.code} · ${session.remainingSeconds()}s left"
                    pairingQr = runCatching { QrBitmap.encode(url, 480) }.getOrNull()
                },
                enabled = haEnabled && pairingSession == null,
            ) { Text("Start pairing") }
            Button(
                onClick = {
                    stopPairing()
                    pairingSession = null
                    pairingQr = null
                    pairingUrl = null
                    pairingStatus = "Pairing cancelled."
                },
                enabled = pairingSession != null,
                colors = ButtonDefaults.buttonColors(containerColor = SpinVizPalette.Fog),
            ) { Text("Cancel") }
            if (haHasToken) {
                Button(
                    onClick = {
                        haPrefs.clearToken()
                        haTokenDraft = ""
                        haTokenVisible = false
                        haHasToken = false
                        pairingStatus = "Token cleared."
                    },
                    colors = ButtonDefaults.buttonColors(containerColor = SpinVizPalette.Fog),
                ) { Text("Clear token") }
            }
        }
        pairingStatus?.let {
            Text(it, color = SpinVizPalette.Accent, modifier = Modifier.padding(top = 8.dp))
        }
        pairingQr?.let { bmp ->
            Image(
                bitmap = bmp.asImageBitmap(),
                contentDescription = "Pairing QR code",
                modifier = Modifier
                    .padding(top = 12.dp)
                    .size(220.dp),
            )
        }
        pairingUrl?.let {
            Text(it, fontSize = 16.sp, color = SpinVizPalette.Cloud, modifier = Modifier.padding(top = 6.dp))
        }

        Spacer(Modifier.height(8.dp))
        Text(
            if (haHasToken) "Paired ✓ — token stored on this device" else "Not paired",
            style = MaterialTheme.typography.titleMedium,
            color = if (haHasToken) SpinVizPalette.Accent else SpinVizPalette.Cloud,
        )
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            OutlinedTextField(
                value = haTokenDraft,
                onValueChange = {
                    haTokenDraft = it
                    if (it.isNotBlank()) {
                        haPrefs.token = it
                        haHasToken = haPrefs.hasToken
                    }
                },
                label = { Text("Long-lived access token (manual fallback)") },
                singleLine = true,
                enabled = haEnabled,
                visualTransformation = if (haTokenVisible) {
                    VisualTransformation.None
                } else {
                    PasswordVisualTransformation()
                },
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password),
                modifier = Modifier.weight(1f),
            )
            Button(
                onClick = { haTokenVisible = !haTokenVisible },
                enabled = haEnabled && haTokenDraft.isNotEmpty(),
                colors = ButtonDefaults.buttonColors(containerColor = SpinVizPalette.Fog),
            ) { Text(if (haTokenVisible) "Hide" else "Show") }
        }
        Text(
            "Create a token in Home Assistant under your Profile → Long-Lived " +
                "Access Tokens. Stored only on this device (MODE_PRIVATE prefs). " +
                "The stored token is never shown on this screen.",
            style = MaterialTheme.typography.bodyMedium,
            color = SpinVizPalette.Cloud,
        )

        // ---- Doorbell overlay (Issue 7) -------------------------------------
        // Opt-in; requires HA token. When off, no event socket is opened.
        // Only shown when multiroom/HA is enabled (Advanced + HA on).
        if (haEnabled) {
        Spacer(Modifier.height(24.dp))
        Text("Doorbell overlay", style = MaterialTheme.typography.titleLarge)
        Text(
            "When someone rings (or a watched binary sensor flips on), duck the " +
                "music on this TV and show a camera snapshot. Opt-in only — " +
                "needs a paired HA token. Other multiroom speakers stay full volume.",
            style = MaterialTheme.typography.bodyMedium,
            color = SpinVizPalette.Cloud,
        )
        val doorbellToggleEnabled = haHasToken && haEnabled
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(
                "Show doorbell on this TV",
                modifier = Modifier.padding(end = 16.dp),
                color = if (doorbellToggleEnabled) SpinVizPalette.Moon else SpinVizPalette.Cloud,
            )
            Switch(
                checked = doorbellEnabled && doorbellToggleEnabled,
                onCheckedChange = {
                    doorbellEnabled = it
                    doorbellPrefs.enabled = it
                },
                enabled = doorbellToggleEnabled,
            )
        }
        if (!doorbellToggleEnabled) {
            Text(
                "Enable multiroom and store a token first.",
                style = MaterialTheme.typography.bodyMedium,
                color = SpinVizPalette.Amber,
            )
        }
        OutlinedTextField(
            value = doorbellEntities,
            onValueChange = {
                doorbellEntities = it
                doorbellPrefs.doorbellEntities = it
            },
            label = { Text("Doorbell entities (comma-separated)") },
            singleLine = false,
            enabled = doorbellToggleEnabled,
            modifier = Modifier.fillMaxWidth(),
        )
        OutlinedTextField(
            value = doorbellCamera,
            onValueChange = {
                doorbellCamera = it
                doorbellPrefs.cameraEntity = it
            },
            label = { Text("Camera entity (e.g. camera.front_door)") },
            singleLine = true,
            enabled = doorbellToggleEnabled,
            modifier = Modifier.fillMaxWidth(),
        )
        OutlinedTextField(
            value = doorbellTitle,
            onValueChange = {
                doorbellTitle = it
                doorbellPrefs.announcementTitle = it
            },
            label = { Text("Announcement title") },
            singleLine = true,
            enabled = doorbellToggleEnabled,
            modifier = Modifier.fillMaxWidth(),
        )
        Text("Duration", style = MaterialTheme.typography.titleMedium)
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            DoorbellPrefs.Duration.entries.forEach { d ->
                val selected = doorbellDuration == d
                Button(
                    onClick = {
                        doorbellDuration = d
                        doorbellPrefs.duration = d
                    },
                    enabled = doorbellToggleEnabled,
                    colors = ButtonDefaults.buttonColors(
                        containerColor = if (selected) SpinVizPalette.Accent else SpinVizPalette.Fog,
                        contentColor = if (selected) SpinVizPalette.Night else SpinVizPalette.Moon,
                    ),
                ) { Text(d.label, fontSize = 16.sp) }
            }
        }
        Text("Duck", style = MaterialTheme.typography.titleMedium)
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            DoorbellPrefs.DuckLevel.entries.forEach { level ->
                val selected = doorbellDuck == level
                Button(
                    onClick = {
                        doorbellDuck = level
                        doorbellPrefs.duck = level
                    },
                    enabled = doorbellToggleEnabled,
                    colors = ButtonDefaults.buttonColors(
                        containerColor = if (selected) SpinVizPalette.Accent else SpinVizPalette.Fog,
                        contentColor = if (selected) SpinVizPalette.Night else SpinVizPalette.Moon,
                    ),
                ) { Text(level.label, fontSize = 16.sp) }
            }
        }
        } // haEnabled — doorbell

        // ---- Developer section (debug builds only) --------------------------
        if (showDeveloper) {
            Spacer(Modifier.height(24.dp))
            Text("Developer", style = MaterialTheme.typography.titleLarge, color = SpinVizPalette.Amber)
            Text("Device ID: ${config.deviceId}", style = MaterialTheme.typography.bodyMedium, color = SpinVizPalette.Cloud)

            Spacer(Modifier.height(8.dp))
            Text("Loki", style = MaterialTheme.typography.titleMedium)
            OutlinedTextField(
                value = lokiUrl,
                onValueChange = { lokiUrl = it; config.lokiUrl = it },
                label = { Text("Loki push URL") },
                singleLine = true,
                modifier = Modifier.fillMaxWidth(),
            )
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text("Ship logs to Loki", modifier = Modifier.padding(end = 16.dp))
                Switch(checked = lokiEnabled, onCheckedChange = {
                    lokiEnabled = it
                    config.lokiEnabled = it
                })
            }

            Spacer(Modifier.height(8.dp))
            Text("Crashlytics", style = MaterialTheme.typography.titleMedium)
            if (firebaseCompiled) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text("Report non-fatals + crashes", modifier = Modifier.padding(end = 16.dp))
                    Switch(checked = crashEnabled, onCheckedChange = {
                        crashEnabled = it
                        config.crashlyticsEnabled = it
                    })
                }
            } else {
                Text(
                    "Firebase not configured in this build (add app/google-services.json and rebuild).",
                    color = SpinVizPalette.Amber,
                    style = MaterialTheme.typography.bodyMedium,
                )
            }

            Spacer(Modifier.height(16.dp))
            Button(onClick = onTestLog) { Text("Send test log") }
        }
        } // advancedExpanded
    }
}

@Composable
private fun AnimationSpeedChoice(
    fpsValue: Int,
    label: String,
    current: Int,
    onPick: (Int) -> Unit,
) {
    val selected = fpsValue == current
    Button(
        onClick = { onPick(fpsValue) },
        colors = ButtonDefaults.buttonColors(
            containerColor = if (selected) SpinVizPalette.Accent else SpinVizPalette.Fog,
            contentColor = if (selected) SpinVizPalette.Night else SpinVizPalette.Moon,
        ),
    ) {
        Text(label, fontSize = 16.sp)
    }
}

@Composable
private fun IntensityChoice(
    level: VizPrefs.Intensity,
    current: VizPrefs.Intensity,
    onPick: (VizPrefs.Intensity) -> Unit,
) {
    val selected = level == current
    Button(
        onClick = { onPick(level) },
        colors = ButtonDefaults.buttonColors(
            containerColor = if (selected) SpinVizPalette.Accent else SpinVizPalette.Fog,
            contentColor = if (selected) SpinVizPalette.Night else SpinVizPalette.Moon,
        ),
    ) {
        Text(level.label, fontSize = 16.sp)
    }
}

@Composable
private fun LicensesNoticeScreen(
    notice: String,
    onClose: () -> Unit,
) {
    BackHandler(onBack = onClose)
    val backFocus = remember { FocusRequester() }
    LaunchedEffect(Unit) { runCatching { backFocus.requestFocus() } }
    Column(
        modifier = Modifier
            .fillMaxSize()
            .padding(40.dp),
        verticalArrangement = Arrangement.spacedBy(16.dp),
    ) {
        Text("Open-source licenses", style = MaterialTheme.typography.headlineMedium)
        Text(
            "SpinViz uses libprojectM under the GNU LGPL-2.1.",
            style = MaterialTheme.typography.bodyMedium,
            color = SpinVizPalette.Cloud,
        )
        Button(
            onClick = onClose,
            modifier = Modifier.focusRequester(backFocus),
            colors = ButtonDefaults.buttonColors(
                containerColor = SpinVizPalette.Fog,
                contentColor = SpinVizPalette.Moon,
            ),
        ) { Text("Back") }
        AndroidView(
            factory = { ctx ->
                TextView(ctx).apply {
                    setTextColor(0xFFA8ADB5.toInt())
                    textSize = 16f
                    isFocusable = true
                    isFocusableInTouchMode = true
                    movementMethod = ScrollingMovementMethod.getInstance()
                    isVerticalScrollBarEnabled = true
                    setPadding(8, 8, 8, 8)
                }
            },
            update = { it.text = notice },
            modifier = Modifier.fillMaxSize(),
        )
    }
}

private fun loadOpenSourceNotice(context: android.content.Context): String {
    fun read(path: String): String? =
        runCatching {
            context.assets.open(path).bufferedReader().use { it.readText() }
        }.getOrNull()
    val notice = read("licenses/NOTICE.txt")
        ?: "SpinViz uses libprojectM under the GNU Lesser General Public License v2.1 (LGPL-2.1)."
    val lgpl = read("licenses/LGPL-2.1.txt")
    return if (lgpl.isNullOrBlank()) {
        notice
    } else {
        notice.trimEnd() + "\n\n——— GNU LGPL-2.1 —————\n\n" + lgpl
    }
}
