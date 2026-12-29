package com.sendspin.tv

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.os.Bundle
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import com.sendspin.logging.SpinLog
import android.view.KeyEvent
import android.view.WindowManager
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.foundation.focusable
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.foundation.layout.Box
import androidx.compose.runtime.LaunchedEffect
import androidx.lifecycle.lifecycleScope
import com.sendspin.core.SendspinClient
import com.sendspin.core.ha.HaClient
import com.sendspin.core.ha.HaMediatedBackend
import com.sendspin.core.ha.MultiroomPlayer
import com.sendspin.core.ha.QueueSnapshot
import com.sendspin.tv.doorbell.DoorbellOverlayCoordinator
import com.sendspin.tv.doorbell.HaEventBus
import com.sendspin.tv.prefs.DoorbellPrefs
import com.sendspin.tv.prefs.HaPrefs
import com.sendspin.tv.prefs.VizPrefs
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import com.sendspin.projectm.ExtractionState
import com.sendspin.projectm.FavoritesManager
import com.sendspin.projectm.MoodPresetManager
import com.sendspin.projectm.ProjectMVisualizerRenderer
import com.sendspin.projectm.ShuffleMode
import com.sendspin.projectm.VibeSettings
import com.sendspin.tv.display.CinematicAmbientPolicy
import com.sendspin.tv.demo.DemoAudioEngine
import com.sendspin.tv.demo.DemoStateMachine
import com.sendspin.tv.nav.BrowserLayout
import com.sendspin.tv.nav.BrowserSlot
import com.sendspin.tv.nav.PresetEntry
import com.sendspin.tv.nav.RemoteNavModel
import com.sendspin.tv.nav.VibeBrowserState
import com.sendspin.tv.theme.SpinVizTheme
import com.sendspin.visualizer.FFTAnalyzer
import com.sendspin.visualizer.BeatDetector
import com.sendspin.visualizer.CalibrationConfig
import com.sendspin.visualizer.CalibrationOverlay
import com.sendspin.visualizer.CalibrationState
import com.sendspin.visualizer.ShaderVisualizerRenderer
import com.sendspin.visualizer.VisualizerRenderer
import java.io.File

/**
 * Main visualizer activity.
 *
 * ## Remote button map (minimal remote: OK + DPAD + Back — no MENU required)
 * See [RemoteNavModel] for the canonical table. Summary:
 * - **OK short** → Play/Pause; while ADVERTISING start Demo; while demo active toggle pause
 *   (when transport expanded: activate focused control)
 * - **OK long (750 ms)** → mode-aware Menu, including while transport is expanded
 * - **MENU** → same as long OK (regardless of expanded state)
 * - **UP** → now-playing / controls; long-UP → multiroom (if HA configured)
 * - **DOWN** → hide card; long-DOWN (DEBUG) → diagnostics
 * - **LEFT/RIGHT** → prev/next preset (or transport focus when expanded)
 * - **BACK** → close overlay / exit Demo / exit confirm
 */
class MainActivity : ComponentActivity() {

    companion object {
        private const val TAG = "MainActivity"
        // Standard TV long-press feel is ~500-750ms (see RemoteNavModel).
        private const val LONG_PRESS_MS = RemoteNavModel.LONG_PRESS_MS
        // Delay before the hold-to-menu ring appears, so a quick tap (play/pause)
        // doesn't flash it.
        private const val HOLD_FEEDBACK_DELAY_MS = 150L
        // Favorites is Mood.entries[0]; it's the first browsable vibe.
        private const val FAVORITES_VIBE_INDEX = 0
        // Diagnostics overlay re-reads audio state at this rate; the
        // underlying FFT/beat analyzers still run at full audio-callback rate.
        private const val DIAG_UPDATE_INTERVAL_MS = 250L
        /**
         * Headless/CI activation — force + persist a display mode at launch:
         *   adb shell am start -n co.ecohash.spinviz/com.sendspin.tv.MainActivity \
         *       --es displayMode ambient
         * Accepts [com.sendspin.tv.display.DisplayMode] names case-insensitively.
         */
        const val EXTRA_DISPLAY_MODE = "displayMode"
        /**
         * Debug-only latency calibration mode launch extra:
         *   adb shell am start -n co.ecohash.spinviz/com.sendspin.tv.MainActivity \
         *       --ez calibration true
         * Ignored unless BuildConfig.DEBUG (see [consumeCalibrationExtra]).
         */
        const val EXTRA_CALIBRATION = "calibration"
    }

    // client is observable so the first composition (before the service binds)
    // and the post-bind state both drive Compose correctly (audit P2-5).
    private var client by mutableStateOf<SendspinClient?>(null)
    // Hoisted out of composition so onResume can re-request focus after another
    // activity/window (Settings, system dialog) stole it — the root Box is the
    // ONLY key-event target, so losing focus means a fully dead D-pad.
    private val rootFocusRequester = FocusRequester()
    private lateinit var renderer: VisualizerRenderer
    // GLSL cinematic renderer (visualizer-core). Created lazily on the MAIN
    // thread the first time cinematic activates (DisplayMode.AMBIENT or Ambient
    // vibe + pref), so its GL surface never exists (nor contends for the GPU)
    // while unused. Its view is Compose state because it can appear after first
    // composition.
    private var ambientRenderer: ShaderVisualizerRenderer? = null
    private var ambientSurfaceView by mutableStateOf<android.view.View?>(null)
    // Gen-5 Aurora Drift fluid engine: a stateful multipass ES3 sim with its
    // own surface. Created lazily when the ambient catalog's `fluid` row is
    // selected; [fluidActive] tracks whether that row is the current ambient
    // preset (the surface only shows when cinematic is also showing).
    private var fluidRenderer: com.sendspin.visualizer.fluid.FluidVisualizerRenderer? = null
    private var fluidSurfaceView by mutableStateOf<android.view.View?>(null)
    private var fluidActive by mutableStateOf(false)
    // Activity foreground gate for syncRendererLifecycles (both GL surfaces
    // must be paused while backgrounded).
    private var activityResumed = false
    // Rebuilt on stream/start at the negotiated sample rate (see onStreamStart).
    private var fftAnalyzer = FFTAnalyzer(sampleRate = 48000)
    private val beatDetector = BeatDetector()
    private var playbackService: PlaybackService? = null
    private var serviceBound = false

    // Demo Mode: bundled track + PCM tap. A real Sendspin stream always wins.
    private val demoLock = Any()
    private val demoMachine = DemoStateMachine()
    private lateinit var demoEngine: DemoAudioEngine
    private var demoActive by mutableStateOf(false)
    private var demoPlaying by mutableStateOf(false)
    private lateinit var favoritesManager: FavoritesManager
    private val vizPrefs by lazy { com.sendspin.tv.prefs.VizPrefs(this) }
    private val haPrefs by lazy { HaPrefs(this) }
    private val doorbellPrefs by lazy { DoorbellPrefs(this) }
    // User-set player name (Settings → Player name), falling back to the
    // historical "SpinViz <MODEL>" default. Must match what PlaybackService
    // advertises — the HA multiroom backend identifies this player by name.
    private val deviceName: String get() = vizPrefs.effectivePlayerName()

    // HA-mediated multiroom backend. Built lazily when the panel opens (only if
    // the user has opted in + supplied URL+token); null otherwise so core
    // zero-config playback never touches HA.
    private var haBackend: HaMediatedBackend? = null
    private var haConfigSig: String = ""
    // Live collector on haBackend.players — cancelled + replaced when the
    // backend is rebuilt (URL/token change) so collectors don't accumulate.
    private var playersCollectJob: kotlinx.coroutines.Job? = null

    // Issue 7 — doorbell overlay (opt-in; no socket when disabled/unpaired).
    // Coordinator is always created (cheap StateFlow); HaEventBus only when armed.
    private lateinit var doorbellCoordinator: DoorbellOverlayCoordinator
    private var haEventBus: HaEventBus? = null
    private val doorbellPrefsListener =
        android.content.SharedPreferences.OnSharedPreferenceChangeListener { _, _ ->
            syncDoorbellBus()
        }
    private val haPrefsForDoorbellListener =
        android.content.SharedPreferences.OnSharedPreferenceChangeListener { _, _ ->
            syncDoorbellBus()
        }

    private fun pmRenderer(): ProjectMVisualizerRenderer? =
        renderer as? ProjectMVisualizerRenderer

    /**
     * Map the latest server visualizer@v1 frame into normalized
     * [com.sendspin.visualizer.ServerAudioFeatures] using the negotiated
     * spectrum config, or null when the server has sent no frame (→ local FFT
     * fallback). Bridges sendspin-core's wire frame to visualizer-core's merge.
     */
    private fun latestServerFeatures(): com.sendspin.visualizer.ServerAudioFeatures? {
        val vf = client?.visualizerFrame?.value ?: return null
        val spec = com.sendspin.core.SendspinProtocol.ADVERTISED_VISUALIZER_STATE.spectrum
        return com.sendspin.visualizer.ServerVisualizerMapping.features(
            loudness = vf.loudness,
            isDownbeat = vf.isDownbeat,
            peakStrength = vf.peakStrength,
            spectrum = vf.spectrum,
            scale = spec?.scale ?: "log",
            fMin = spec?.fMin ?: 40,
            fMax = spec?.fMax ?: 16_000,
        )
    }

    // React to VizPrefs changes (e.g. user nudged animation speed via
    // SettingsActivity) — push the new value to the running renderer without
    // requiring a restart.
    private val vizPrefsListener = android.content.SharedPreferences.OnSharedPreferenceChangeListener { _, key ->
        if (key == "animation_fps") {
            val fps = vizPrefs.animationFps
            pmRenderer()?.let {
                it.setAnimationFps(fps)
                SpinLog.i(TAG, "animation fps live-updated to $fps")
            }
            fluidRenderer?.setSpeed(fluidSpeedScale(fps))
        }
        if (key == com.sendspin.tv.prefs.VizPrefs.KEY_VISUAL_INTENSITY) {
            val intensity = vizPrefs.visualIntensity
            val comfort = vizPrefs.comfortSettings()
            val effective = if (comfort.projectmCalm) VizPrefs.Intensity.CALM else intensity
            pmRenderer()?.let {
                it.setIntensity(effective.beatSensitivity, effective.pcmGain)
                SpinLog.i(TAG, "visual intensity live-updated to ${intensity.label} (effective ${effective.label})")
            }
            fluidRenderer?.setIntensity(intensity.pcmGain)
        }
        if (key == com.sendspin.tv.prefs.VizPrefs.KEY_COMFORT_REDUCE_FLASHES ||
            key == com.sendspin.tv.prefs.VizPrefs.KEY_COMFORT_REDUCE_MOTION
        ) {
            val comfort = vizPrefs.comfortSettings()
            applyComfortToRenderers(comfort)
            SpinLog.i(
                TAG,
                "comfort live-updated reduceFlashes=${comfort.reduceFlashes} reduceMotion=${comfort.reduceMotion}",
            )
        }
        if (key == com.sendspin.tv.prefs.VizPrefs.KEY_TRANSITION_DURATION) {
            applyTransitionPrefs()
            transitionDurationMs = vizPrefs.transitionDuration.millis
        }
        if (key == com.sendspin.tv.prefs.VizPrefs.KEY_DISPLAY_MODE ||
            key == com.sendspin.tv.prefs.VizPrefs.KEY_RUSTFRAME_BASE_URL ||
            key == com.sendspin.tv.prefs.VizPrefs.KEY_RUSTFRAME_CHANNEL
        ) {
            applyDisplayMode(vizPrefs.displayMode, persist = false)
            rustFrameBaseUrl = vizPrefs.rustFrameBaseUrl
            rustFrameChannelId = vizPrefs.rustFrameChannelId
            SpinLog.i(TAG, "display mode live-updated to $displayMode channel=$rustFrameChannelId")
        }
        if (key == com.sendspin.tv.prefs.VizPrefs.KEY_CINEMATIC_AMBIENT) {
            cinematicAmbientPref = vizPrefs.cinematicAmbient
            applyCinematicEngine(refreshOverlay = true)
            if (vibeBrowserVisible) refreshBrowserListStructural()
            SpinLog.i(TAG, "cinematic ambient live-updated to $cinematicAmbientPref showing=${showingCinematic()}")
        }
    }

    // Compose state
    private var displayMode by mutableStateOf(com.sendspin.tv.display.DisplayMode.VISUALIZER)
    // Ambient-vibe cinematic engine (GLSL). Default true; live-updated from VizPrefs.
    private var cinematicAmbientPref by mutableStateOf(true)
    // MoodPresetManager.Mood.dirName. Pre-load placeholder is Ambient (also the
    // fallback when no projectM renderer exists, keeping cinematic available);
    // onCreate overwrites it from pm.currentMood — first-run default is the
    // Signature vibe (gen-5 rotation), so first-run shows projectM, not
    // cinematic ambient.
    private var moodDirName by mutableStateOf(CinematicAmbientPolicy.AMBIENT_DIR)
    private var rustFrameBaseUrl by mutableStateOf(com.sendspin.tv.display.RustFrameClient.DEFAULT_BASE_URL)
    private var rustFrameChannelId by mutableStateOf(com.sendspin.tv.display.RustFrameClient.DEFAULT_CHANNEL_ID)
    private var transitionDurationMs by mutableIntStateOf(650)
    private var presetName by mutableStateOf("Gradient Flow")
    private var presetIndex by mutableIntStateOf(0)
    private var presetCount by mutableIntStateOf(4)
    private var showDiagnostics by mutableStateOf(false)
    private var nowPlayingVisible by mutableStateOf(true)
    private var controlsExpanded by mutableStateOf(false)
    private var focusedControl by mutableIntStateOf(1) // default to play/pause
    private var codec by mutableStateOf("unknown")
    private var sampleRate by mutableIntStateOf(0)
    private var channels by mutableIntStateOf(0)
    private var offsetMs by mutableLongStateOf(0L)
    private var rttMs by mutableLongStateOf(0L)
    private var timeSynchronized by mutableStateOf(false)
    private var driftPpm by mutableStateOf(0.0)
    private var offsetStddevUs by mutableLongStateOf(0L)
    private var chunksPlayed by mutableLongStateOf(0L)
    private var chunksDropped by mutableLongStateOf(0L)
    private var chunksDroppedBackpressure by mutableLongStateOf(0L)
    private var bass by mutableFloatStateOf(0f)
    private var mid by mutableFloatStateOf(0f)
    private var treble by mutableFloatStateOf(0f)
    private var energy by mutableFloatStateOf(0f)
    private var bpm by mutableFloatStateOf(0f)
    private var moodName by mutableStateOf<String?>(null)
    private var tierName by mutableStateOf<String?>(null)
    private var renderResolution by mutableStateOf<String?>(null)

    // Favorited preset display names — source of truth for the ♥ indicator and
    // the "Favorites (N)" browser entry. Kept in sync with FavoritesManager.
    private var favoriteNames by mutableStateOf<Set<String>>(emptySet())

    // "Press BACK again to exit" confirmation pill.
    private var showExitHint by mutableStateOf(false)
    // Long-press CENTER hold-to-menu ring (was hold-to-favorite).
    private var menuHoldActive by mutableStateOf(false)
    // Discoverable remote hint until the user opens a menu once.
    private var showNavHint by mutableStateOf(true)

    // Auto-collapse timer for expanded controls
    private var controlsAutoHideRunnable: Runnable? = null
    private val autoHideHandler = android.os.Handler(android.os.Looper.getMainLooper())

    // Developer diagnostics gate: long-press DOWN (DEBUG builds only). Moved off
    // CENTER now that CENTER opens the vibe browser.

    // Long-press tracking for mood switching and favorites
    private var leftDownTime = 0L
    private var rightDownTime = 0L
    private var centerDownTime = 0L
    private var downDownTime = 0L
    private var centerHoldRunnable: Runnable? = null

    // Preset name toast (centered on screen)
    private val presetToastHandler = Handler(Looper.getMainLooper())
    private var presetToastRunnable: Runnable? = null
    private var currentPresetToastName by mutableStateOf("")
    private var presetToastAuto by mutableStateOf(false)
    // User-initiated preset changes get a big centered toast; auto-shuffle
    // advances get a small corner one. We tell them apart by a recent-action
    // timestamp rather than plumbing a flag through the async GL callback.
    private var lastUserPresetActionMs = 0L

    // Back-button state: BACK exits with a two-press confirm (never opens the
    // browser now — CENTER does that, audit P0-4). Reset on browser close so a
    // stray earlier BACK can't chain into an accidental exit (audit P0-1).
    private var lastBackPressTime = 0L
    private val BACK_EXIT_WINDOW_MS = 3000L
    private var exitHintRunnable: Runnable? = null

    // Vibe browser state (VISUALIZER mode menu). All cursor / slot / revision /
    // alignment / favorites-fallback decisions live in the pure reducer
    // [com.sendspin.tv.nav.VibeBrowserState]; this activity only dispatches
    // remote keys and side effects.
    private var vibeBrowserVisible by mutableStateOf(false)
    private var browserState by mutableStateOf(VibeBrowserState())
    private var browserNotice by mutableStateOf("")
    private var browserNoticeRunnable: Runnable? = null
    private var browserCenterDown = false
    private var browserHoldPresetId by mutableStateOf<String?>(null)
    private var browserHoldCommitted by mutableStateOf(false)
    private var browserHoldRunnable: Runnable? = null
    private var currentPresetId by mutableStateOf("")
    // Favorites in-memory snapshot + mirror generation (serialized worker).
    private var favoritePaths by mutableStateOf<Set<String>>(emptySet())
    private var favoriteEntries by mutableStateOf<List<PresetEntry>>(emptyList())
    private var favoriteMarkers by mutableStateOf<Set<String>>(emptySet())
    private var favoritesGeneration = 0L
    // Browsable vibes map directly onto Mood.entries (index 0 = Favorites) —
    // derived from the enum so a new category can never skew the index mapping.
    private val vibeNames = MoodPresetManager.Mood.entries.map { it.displayName }

    // Ambient shader menu state (AMBIENT mode menu)
    private var ambientMenuVisible by mutableStateOf(false)
    private var ambientMenuFocusedRow by mutableIntStateOf(0)

    // Photos / rustFrame menu state (PHOTOS mode menu)
    private var photosMenuVisible by mutableStateOf(false)
    private var photosMenuFocusedRow by mutableIntStateOf(0)
    private var photosChannels by mutableStateOf<List<com.sendspin.tv.display.RustFrameClient.Channel>>(emptyList())
    private var photosChannelsLoading by mutableStateOf(false)
    private var photosChannelsError by mutableStateOf<String?>(null)

    // --- Multiroom (HA-mediated speaker group + queue) panel state ---
    // Row taxonomy: row 0 = tab bar (Speakers | Queue), rows 1..N = list items.
    private var multiroomVisible by mutableStateOf(false)
    private var multiroomTab by mutableIntStateOf(0)        // 0 = Speakers, 1 = Queue
    private var multiroomFocusedRow by mutableIntStateOf(0)
    private var multiroomConfigured by mutableStateOf(false)
    private var multiroomPlayers by mutableStateOf<List<MultiroomPlayer>>(emptyList())
    private var queueSnapshot by mutableStateOf<QueueSnapshot?>(null)
    private var queueLoading by mutableStateOf(false)
    // Long-press UP opens the multiroom panel (short UP keeps card/controls).
    private var upDownTime = 0L

    private val serviceConnection = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName?, binder: IBinder?) {
            SpinLog.i(TAG, "onServiceConnected: binder=${binder?.javaClass?.name}")
            val service = (binder as PlaybackService.LocalBinder).getService()
            playbackService = service
            serviceBound = true
            client = service.client
            SpinLog.i(TAG, "client set: ${client != null}")
            wireClientCallbacks()
        }

        override fun onServiceDisconnected(name: ComponentName?) {
            playbackService = null
            serviceBound = false
            unwireClientCallbacks()
            client = null
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        // Headless/CI activation (adb intent extra) — must land before we read
        // vizPrefs.displayMode below, and before the prefs listener registers.
        consumeDisplayModeExtra(intent)
        consumeCalibrationExtra(intent)

        // Listen for live preference changes (animation speed, display mode, etc).
        vizPrefs.registerListener(vizPrefsListener)
        doorbellPrefs.registerListener(doorbellPrefsListener)
        haPrefs.registerListener(haPrefsForDoorbellListener)
        displayMode = vizPrefs.displayMode
        cinematicAmbientPref = vizPrefs.cinematicAmbient
        rustFrameBaseUrl = vizPrefs.rustFrameBaseUrl
        rustFrameChannelId = vizPrefs.rustFrameChannelId
        showNavHint = !vizPrefs.navHintDismissed
        transitionDurationMs = vizPrefs.transitionDuration.millis

        doorbellCoordinator = DoorbellOverlayCoordinator(
            scope = lifecycleScope,
            duck = { factor -> client?.setLocalDuckFactor(factor) },
            unduck = { client?.clearLocalDuck() },
            duckFactor = { doorbellPrefs.duck.factor },
            showDurationMs = { doorbellPrefs.duration.millis },
        )
        syncDoorbellBus()

        // Create renderer — try ProjectM first, fall back to shader renderer
        renderer = createRenderer()
        applyTransitionPrefs()

        demoEngine = DemoAudioEngine(this) { pcm, ch -> feedVisualizerPcm(pcm, ch) }

        val preset = renderer.currentPreset
        presetName = preset.name
        presetIndex = preset.index
        presetCount = preset.total
        currentPresetId = preset.id

        // Load vibe settings and apply to renderer
        val vibeSettings = VibeSettings.load(this)
        var initialVibeIndex = FAVORITES_VIBE_INDEX
        pmRenderer()?.let { pm ->
            initialVibeIndex = MoodPresetManager.Mood.entries.indexOf(pm.currentMood).coerceAtLeast(0)
            moodDirName = pm.currentMood.dirName
            moodName = pm.currentMood.displayName
            pm.applyShuffleSettings(vibeSettings)
        }
        browserState = browserState.copy(
            vibeIndex = initialVibeIndex,
            vibeCount = vibeNames.size,
            shuffleModeIndex = vibeSettings.shuffleMode.ordinal,
            shuffleDuration = vibeSettings.shuffleDuration,
            visiblePresetRows = (BrowserLayout.listViewportDp() / BrowserLayout.PresetRowHeightDp).coerceAtLeast(1),
        )

        // First-run Ambient vibe + cinematic pref (or persisted DisplayMode.AMBIENT):
        // build the shader renderer now and point the preset overlay at it.
        if (showingCinematic()) {
            val ap = ensureAmbientRenderer().currentPreset
            presetName = ap.name
            presetIndex = ap.index
            presetCount = ap.total
        }

        // Initialize favorites manager + the in-memory favorites snapshot.
        favoritesManager = FavoritesManager(this)
        refreshFavoritesSnapshot()

        // Start and bind to PlaybackService
        val serviceIntent = Intent(this, PlaybackService::class.java)
        startForegroundService(serviceIntent)
        bindService(serviceIntent, serviceConnection, Context.BIND_AUTO_CREATE)

        setContent {
            SpinVizTheme {
                val status = client?.status?.collectAsState()
                val metadataState = client?.metadata?.collectAsState()
                val controller = client?.controllerState?.collectAsState()
                // Binary artwork@v1 (album JPEG bytes) — the now-playing card art
                // source once artwork@v1 is negotiated (MA sends no artwork_url).
                val artworkState = client?.artwork?.collectAsState()
                val focusRequester = rootFocusRequester
                val md = if (demoActive) {
                    SendspinClient.MetadataState(
                        title = DemoAudioEngine.TRACK_TITLE,
                        artist = DemoAudioEngine.TRACK_ARTIST,
                        isPlaying = demoPlaying,
                    )
                } else {
                    metadataState?.value ?: SendspinClient.MetadataState()
                }

                // First-launch preset extraction progress.
                val extractionState = remember { pmRenderer()?.extractionState }
                val ext = extractionState?.collectAsState()?.value
                val inProgress = ext as? ExtractionState.InProgress
                val extractionFailed = ext is ExtractionState.Failed

                // Mirror favorites into the on-disk favorites/ dir once the
                // preset library is available, so Mood.FAVORITES can load them.
                LaunchedEffect(ext) {
                    if (ext is ExtractionState.Complete) syncFavoritesDir()
                }

                val doorbellState by doorbellCoordinator.state.collectAsState()

                Box(
                    modifier = Modifier
                        .fillMaxSize()
                        .focusRequester(focusRequester)
                        .focusable()
                        .onPreviewKeyEvent { keyEvent ->
                            val native = keyEvent.nativeKeyEvent
                            when (native.action) {
                                KeyEvent.ACTION_DOWN -> handleKeyDown(native.keyCode)
                                KeyEvent.ACTION_UP -> handleKeyUp(native.keyCode)
                                else -> false
                            }
                        }
                ) {
                    VisualizerScreen(
                        surfaceView = renderer.surfaceView,
                        ambientSurfaceView = ambientSurfaceView,
                        fluidSurfaceView = fluidSurfaceView,
                        displayMode = displayMode,
                        showingCinematic = showingCinematic(),
                        showingFluid = showingCinematic() && fluidActive,
                        rustFrameBaseUrl = rustFrameBaseUrl,
                        rustFrameChannelId = rustFrameChannelId,
                        transitionDurationMs = transitionDurationMs,
                        presetName = presetName,
                        presetIndex = presetIndex,
                        presetCount = presetCount,
                        showDiagnostics = showDiagnostics,
                        nowPlayingVisible = nowPlayingVisible,
                        metadata = md,
                        artwork = artworkState?.value,
                        controlsExpanded = controlsExpanded,
                        focusedControl = focusedControl,
                        volume = controller?.value?.volume ?: 100,
                        deviceName = deviceName,
                        onPlayPause = { handleIdlePlayPause() },
                        onNext = { client?.sendCommand("next") },
                        onPrevious = { client?.sendCommand("previous") },
                        supportedCommands = if (demoActive) {
                            listOf("play", "pause")
                        } else {
                            controller?.value?.supportedCommands ?: emptyList()
                        },
                        connectionState = status?.value?.state?.name ?: "STOPPED",
                        serverId = status?.value?.serverId,
                        host = status?.value?.host,
                        lastError = status?.value?.lastError,
                        demoActive = demoActive,
                        codec = codec,
                        sampleRate = sampleRate,
                        channels = channels,
                        offsetMs = offsetMs,
                        rttMs = rttMs,
                        timeSynchronized = timeSynchronized,
                        driftPpm = driftPpm,
                        offsetStddevUs = offsetStddevUs,
                        chunksPlayed = chunksPlayed,
                        chunksDropped = chunksDropped,
                        chunksDroppedBackpressure = chunksDroppedBackpressure,
                        bass = bass,
                        mid = mid,
                        treble = treble,
                        energy = energy,
                        bpm = bpm,
                        moodName = moodName,
                        tierName = tierName,
                        renderResolution = renderResolution,
                        extractionActive = inProgress != null,
                        extractionCopied = inProgress?.copied ?: 0,
                        extractionTotal = inProgress?.total ?: 0,
                        extractionFailed = extractionFailed,
                        showExitHint = showExitHint,
                        menuHoldActive = menuHoldActive,
                        showNavHint = showNavHint && !vibeBrowserVisible && !photosMenuVisible &&
                            !ambientMenuVisible && !multiroomVisible,
                        vibeBrowserVisible = vibeBrowserVisible &&
                            displayMode == com.sendspin.tv.display.DisplayMode.VISUALIZER,
                        vibeBrowserVibes = if (browserState.shuffleModeIndex == ShuffleMode.ALL.ordinal)
                            listOf("All Vibes") else vibeNames,
                        vibeBrowserVibeIndex = if (browserState.shuffleModeIndex == ShuffleMode.ALL.ordinal)
                            0 else browserState.vibeIndex,
                        vibeBrowserShuffleModeIndex = browserState.shuffleModeIndex,
                        vibeBrowserShuffleDuration = browserState.shuffleDuration,
                        vibeBrowserPresets = browserState.presets,
                        vibeBrowserCurrentPresetId = currentPresetId,
                        vibeBrowserFocused = browserState.focused,
                        vibeBrowserAlignment = browserState.alignment,
                        vibeBrowserFavorites = favoriteMarkers,
                        vibeBrowserNotice = browserNotice,
                        vibeBrowserHoldPresetId = browserHoldPresetId,
                        vibeBrowserHoldCommitted = browserHoldCommitted,
                        onVibeBrowserAlignmentConsumed = { gen -> browserState = browserState.consumeAlignment(gen) },
                        onVibeBrowserVisiblePresetRows = { rows ->
                            val next = browserState.withVisiblePresetRows(rows)
                            if (next !== browserState) browserState = next
                        },
                        photosMenuVisible = photosMenuVisible,
                        photosMenuFocusedRow = photosMenuFocusedRow,
                        ambientMenuVisible = ambientMenuVisible,
                        ambientMenuFocusedRow = ambientMenuFocusedRow,
                        photosChannelName = photosChannels.firstOrNull { it.id == rustFrameChannelId }?.name
                            ?: rustFrameChannelId,
                        photosChannelId = rustFrameChannelId,
                        photosChannelCount = photosChannels.size,
                        photosChannelsLoading = photosChannelsLoading,
                        photosChannelsError = photosChannelsError,
                        photosHostUrl = rustFrameBaseUrl,
                        currentPresetToastName = currentPresetToastName,
                        presetToastAuto = presetToastAuto,
                        isFavorite = presetName in favoriteNames,
                        multiroomVisible = multiroomVisible,
                        multiroomTab = multiroomTab,
                        multiroomFocusedRow = multiroomFocusedRow,
                        multiroomConfigured = multiroomConfigured,
                        multiroomPlayers = multiroomPlayers,
                        queueSnapshot = queueSnapshot,
                        queueLoading = queueLoading,
                        doorbellState = doorbellState,
                        doorbellHaBaseUrl = haPrefs.baseUrl,
                        doorbellHaToken = haPrefs.token,
                    )
                }

                LaunchedEffect(Unit) {
                    focusRequester.requestFocus()
                }
            }
        }
    }

    private fun applyTransitionPrefs() {
        val td = vizPrefs.transitionDuration
        pmRenderer()?.setTransition(td.seconds, td.hardCut)
        SpinLog.i(TAG, "transition live-updated to ${td.label} (${td.seconds}s hard=${td.hardCut})")
    }

    private fun createRenderer(): VisualizerRenderer {
        // Try ProjectM renderer first
        try {
            val profile = com.sendspin.projectm.HardwareProfile.detect()
            tierName = profile.tier.displayName
            renderResolution = "${profile.renderWidth}x${profile.renderHeight}"
            SpinLog.i(TAG, "Hardware profile: ${profile.tier.displayName} " +
                    "(${profile.renderWidth}x${profile.renderHeight}, " +
                    "fps=${profile.fpsTarget}, source=${profile.detectionSource})")

            val pmRenderer = ProjectMVisualizerRenderer(
                this,
                profile,
                preferredPack = { vizPrefs.preferredPresetPack },
            )
            SpinLog.i(TAG, "Using ProjectM renderer")

            // Apply persisted animation-speed preference ASAP so the first
            // frames render at the user's chosen pace.
            val initialFps = vizPrefs.animationFps
            pmRenderer.setAnimationFps(initialFps)
            SpinLog.i(TAG, "Animation fps preference applied: $initialFps")

            // Apply persisted visual-intensity preference (music reactivity,
            // independent of fps and switch-rate) before first frames.
            val comfort = vizPrefs.comfortSettings()
            val initialIntensity = if (comfort.projectmCalm) VizPrefs.Intensity.CALM else vizPrefs.visualIntensity
            pmRenderer.setIntensity(initialIntensity.beatSensitivity, initialIntensity.pcmGain)
            SpinLog.i(TAG, "Visual intensity preference applied: ${initialIntensity.label}")

            val td = vizPrefs.transitionDuration
            pmRenderer.setTransition(td.seconds, td.hardCut)
            SpinLog.i(TAG, "Transition preference applied: ${td.label}")

            // Wire up async preset change callback (preset switches happen on GL thread)
            pmRenderer.onPresetChanged = { info -> updatePresetState(info) }
            pmRenderer.onPlaylistLoaded = { generation -> syncBrowserPlaylistLoaded(generation) }

            return pmRenderer
        } catch (e: Exception) {
            SpinLog.i(TAG, "ProjectM not available (${e.message}), using shader renderer")
        }
        // Shader fallback: wire the same preset-change callback so next/previous
        // (which now return Unit) still update the overlay.
        return ShaderVisualizerRenderer(this).apply {
            onPresetChanged = { info -> updatePresetState(info) }
            setComfort(vizPrefs.comfortSettings())
        }
    }

    /** Push the comfort toggles to every live renderer (OFF = identity). */
    private fun applyComfortToRenderers(comfort: com.sendspin.visualizer.ComfortSettings = vizPrefs.comfortSettings()) {
        (renderer as? com.sendspin.visualizer.ShaderVisualizerRenderer)?.setComfort(comfort)
        ambientRenderer?.setComfort(comfort)
        fluidRenderer?.setComfort(comfort)
        val intensity = if (comfort.projectmCalm) VizPrefs.Intensity.CALM else vizPrefs.visualIntensity
        pmRenderer()?.setIntensity(intensity.beatSensitivity, intensity.pcmGain)
    }

    // Throttle Compose state updates from the audio callback. The renderer
    // still consumes PCM at the full audio rate, but propagating those values
    // into mutableStateOf every frame triggers a full Compose recomposition
    // just to refresh a diagnostic readout the user reads maybe 4×/sec.
    @Volatile private var lastDiagUpdateMs = 0L

    private fun wireClientCallbacks() {
        val c = client ?: return

        // Reconfigure the FFT analyzer to the negotiated sample rate on each
        // stream/start (MA may pick 44.1 / 48 / 96 kHz per track).
        c.onStreamStart = { sr, ch ->
            fftAnalyzer = FFTAnalyzer(sampleRate = sr)
            renderer.setSampleRate(sr)
            ambientRenderer?.setSampleRate(sr)
            fluidRenderer?.setSampleRate(sr)
            SpinLog.i(TAG, "FFT analyzer reconfigured for ${sr}Hz ${ch}ch")
            // Real Sendspin stream always wins — kill demo even if paused.
            applyDemoEffect(synchronized(demoLock) { demoMachine.serverStreamChanged(true) })
        }
        c.onStreamEnd = {
            // Must NOT auto-restart demo; just clear the stream-active flag.
            applyDemoEffect(synchronized(demoLock) { demoMachine.serverStreamChanged(false) })
        }
        // Debug-only latency calibration: platform output-latency estimate for the
        // `calib … audio_latency_ms=` field (read only on an accepted beat edge).
        if (CalibrationConfig.active) {
            CalibrationConfig.audioLatencyProvider = { c.audioOutputLatencyMs() }
        }

        // Feed the visualizer from PLAYBACK-time PCM (as chunks hit the
        // AudioTrack) so the visuals line up with the speakers instead of
        // leading by ~1s of decode/buffer occupancy.
        c.onPcmPlayback = { pcm ->
            val diag = c.diagnostics.value
            val ch = diag.channels.coerceAtLeast(1)
            feedVisualizerPcm(pcm, ch)

            val now = android.os.SystemClock.uptimeMillis()
            if (now - lastDiagUpdateMs >= DIAG_UPDATE_INTERVAL_MS) {
                lastDiagUpdateMs = now
                codec = diag.codec
                sampleRate = diag.sampleRate
                channels = diag.channels
                offsetMs = diag.offsetUs / 1000
                rttMs = diag.rttUs / 1000
                timeSynchronized = diag.synchronized
                driftPpm = diag.driftPpm
                offsetStddevUs = diag.offsetStddevUs
                chunksPlayed = diag.chunksPlayed
                chunksDropped = diag.chunksDropped
                chunksDroppedBackpressure = diag.chunksDroppedBackpressure
            }
        }
    }

    /**
     * Shared visualizer ingest for live MA PCM and the demo AudioTrack tap.
     * Same renderer.feedPcm / ambient.feedPcm path either way.
     */
    private fun feedVisualizerPcm(pcm: ByteArray, ch: Int) {
        val channels = ch.coerceAtLeast(1)
        val ambient = ambientRenderer
        val fluid = fluidRenderer
        if (showingCinematic() && fluidActive && fluid != null) {
            fluid.feedPcm(pcm, channels)
        } else if (showingCinematic() && ambient != null) {
            ambient.feedPcm(pcm, channels)
        } else {
            renderer.feedPcm(pcm, channels)
        }

        // Our own FFT + beat detector only back the developer diagnostics
        // overlay. In release (or with diagnostics off) they burn ~660KB/s
        // of allocations for a readout that never renders — so gate them
        // (audit 03/P2-2). Verified: the visualizer does NOT read this.
        val diagnosticsLive = BuildConfig.DEBUG && showDiagnostics
        if (diagnosticsLive) {
            fftAnalyzer.feedPcm(pcm, channels = channels)
            val frames = pcm.size / (2 * channels)
            val chunkDt = frames / fftAnalyzer.sampleRate.toFloat()
            beatDetector.process(fftAnalyzer.currentUniforms.bass, chunkDt)
            val now = android.os.SystemClock.uptimeMillis()
            if (now - lastDiagUpdateMs >= DIAG_UPDATE_INTERVAL_MS) {
                lastDiagUpdateMs = now
                val fftResult = fftAnalyzer.currentUniforms.mergeServer(latestServerFeatures())
                bass = fftResult.bass
                mid = fftResult.mid
                treble = fftResult.treble
                energy = fftResult.energy
                bpm = beatDetector.bpm
            }
        }
    }

    private fun handleIdlePlayPause() {
        val conn = client?.status?.value?.state ?: SendspinClient.ConnectionState.ADVERTISING
        val action = synchronized(demoLock) {
            RemoteNavModel.idleOkAction(conn, demoMachine.isActive)
        }
        when (action) {
            RemoteNavModel.IdleOkAction.START_DEMO -> startDemo()
            RemoteNavModel.IdleOkAction.TOGGLE_DEMO_PAUSE -> toggleDemoPause()
            RemoteNavModel.IdleOkAction.PLAY_PAUSE -> {
                val playing = client?.metadata?.value?.isPlaying == true
                client?.sendCommand(if (playing) "pause" else "play")
            }
        }
    }

    private fun startDemo() {
        val effect = synchronized(demoLock) {
            val streaming = client?.status?.value?.state == SendspinClient.ConnectionState.PLAYING
            demoMachine.serverStreamChanged(streaming)
            demoMachine.requestStart()
        }
        applyDemoEffect(effect)
    }

    private fun toggleDemoPause() {
        applyDemoEffect(synchronized(demoLock) { demoMachine.togglePause() })
    }

    private fun exitDemo() {
        applyDemoEffect(synchronized(demoLock) { demoMachine.requestExit() })
    }

    private fun applyDemoEffect(effect: DemoStateMachine.Effect?) {
        when (effect) {
            null -> return
            DemoStateMachine.Effect.StartEngine -> {
                // Decode is a multi-second MediaCodec pass (~7 MB AAC). Do it
                // off the main thread so the first OK cannot ANR.
                Thread({
                    try {
                        demoEngine.start()
                        runOnUiThread {
                            fftAnalyzer = FFTAnalyzer(sampleRate = demoEngine.sampleRate)
                            SpinLog.i(TAG, "demo mode started — bundled track playing")
                            syncDemoUi()
                        }
                    } catch (t: Throwable) {
                        SpinLog.e(TAG, "demo engine failed to start: ${t.message}")
                        runOnUiThread {
                            val fail = synchronized(demoLock) { demoMachine.engineFailed() }
                            applyDemoEffect(fail)
                        }
                    }
                }, "demo-start").apply { isDaemon = true; start() }
                return
            }
            DemoStateMachine.Effect.PauseEngine -> demoEngine.pause()
            DemoStateMachine.Effect.ResumeEngine -> demoEngine.resume()
            is DemoStateMachine.Effect.StopEngine -> {
                demoEngine.stop()
                SpinLog.i(TAG, "demo mode stopped — reason=${effect.reason}")
            }
        }
        syncDemoUi()
    }

    private fun syncDemoUi() {
        val active: Boolean
        val playing: Boolean
        synchronized(demoLock) {
            active = demoMachine.isActive
            playing = demoMachine.state == DemoStateMachine.State.PLAYING
        }
        val apply = {
            demoActive = active
            demoPlaying = playing
            if (active) {
                sampleRate = demoEngine.sampleRate
                channels = demoEngine.channelCount
                codec = "aac"
            }
        }
        if (android.os.Looper.myLooper() == android.os.Looper.getMainLooper()) apply()
        else runOnUiThread(apply)
    }

    /**
     * Detach this activity's lambdas from the SERVICE-owned, long-lived client.
     * The service (deliberately) outlives the activity; leaving these wired
     * kept delivering playback-time PCM into a destroyed GL renderer (use-
     * after-destroy) and retained the whole Activity + renderer for the life
     * of the service — one full leak per relaunch.
     */
    private fun unwireClientCallbacks() {
        val c = client ?: return
        c.onPcmPlayback = null
        c.onStreamStart = null
        c.onStreamEnd = null
        if (CalibrationConfig.active) CalibrationConfig.audioLatencyProvider = null
    }

    private fun resetControlsAutoHide() {
        controlsAutoHideRunnable?.let { autoHideHandler.removeCallbacks(it) }
        controlsAutoHideRunnable = Runnable {
            controlsExpanded = false
        }
        autoHideHandler.postDelayed(controlsAutoHideRunnable!!, 8000)
    }

    private fun collapseControls() {
        controlsAutoHideRunnable?.let { autoHideHandler.removeCallbacks(it) }
        controlsExpanded = false
    }

    private fun activateFocusedControl() {
        when (focusedControl) {
            0 -> client?.sendCommand("previous")
            1 -> handleIdlePlayPause()
            2 -> client?.sendCommand("next")
        }
    }

    private fun updatePresetState(info: com.sendspin.visualizer.PresetInfo) {
        presetName = info.name
        presetIndex = info.index
        presetCount = info.total
        currentPresetId = info.id.ifEmpty { info.name }

        // Metadata-only browser update: moves the now-playing glyph, never
        // rebuilds the list, never scrolls, never moves the cursor.
        browserState = browserState.withCurrentPreset(currentPresetId)

        val display = if (info.name.contains("SpinViz -")) {
            info.name.removePrefix("SpinViz - ").replace("_", " ")
        } else {
            info.name.replace("_", " ").replace(" - ", " — ")
        }
        // User-initiated change (manual next/prev, mood cycle, jump) within the
        // last ~1.5s → big centered toast. Otherwise it's an auto-shuffle
        // advance → small corner toast (audit P2-1).
        val userInitiated = System.currentTimeMillis() - lastUserPresetActionMs < 1500L
        showPresetToast(display, auto = !userInitiated)
    }

    private fun showPresetToast(name: String, auto: Boolean) {
        presetToastRunnable?.let { presetToastHandler.removeCallbacks(it) }
        presetToastAuto = auto
        currentPresetToastName = name
        val runnable = Runnable { currentPresetToastName = "" }
        presetToastRunnable = runnable
        presetToastHandler.postDelayed(runnable, if (auto) 1800 else 2500)
    }

    private fun handleKeyDown(keyCode: Int): Boolean {
        SpinLog.d(TAG, "handleKeyDown: keyCode=$keyCode (${KeyEvent.keyCodeToString(keyCode)})")

        // BACK: closes overlays first; otherwise exit-with-confirm.
        if (keyCode == KeyEvent.KEYCODE_BACK) {
            if (doorbellCoordinator.isVisible) {
                doorbellCoordinator.dismiss()
            } else if (multiroomVisible) {
                closeMultiroom()
            } else if (photosMenuVisible) {
                closePhotosMenu()
            } else if (ambientMenuVisible) {
                closeAmbientMenu()
            } else if (vibeBrowserVisible) {
                closeVibeBrowser()
            } else if (synchronized(demoLock) { demoMachine.isActive }) {
                // Exit demo first; don't show the exit-app hint on this press.
                exitDemo()
            } else {
                val now = System.currentTimeMillis()
                if (showExitHint && now - lastBackPressTime < BACK_EXIT_WINDOW_MS) {
                    finish()
                } else {
                    lastBackPressTime = now
                    showExitHint = true
                    scheduleExitHintHide()
                }
            }
            return true
        }

        // MENU key opens the mode-aware menu (same as long-OK).
        if (keyCode == KeyEvent.KEYCODE_MENU) {
            if (photosMenuVisible) closePhotosMenu()
            else if (ambientMenuVisible) closeAmbientMenu()
            else if (vibeBrowserVisible) closeVibeBrowser()
            else openModeAwareMenu()
            return true
        }

        // When the multiroom panel is open, route all D-pad keys to it.
        if (multiroomVisible) {
            return handleMultiroomKey(keyCode)
        }

        // Photos menu (rustFrame mode)
        if (photosMenuVisible) {
            return handlePhotosMenuKey(keyCode)
        }

        // Ambient shader menu (AMBIENT mode)
        if (ambientMenuVisible) {
            return handleAmbientMenuKey(keyCode)
        }

        // When browser is open, route all D-pad keys to browser
        if (vibeBrowserVisible) {
            return handleBrowserKey(keyCode)
        }

        return when (keyCode) {
            KeyEvent.KEYCODE_DPAD_UP -> {
                // Track for the long-press-UP → multiroom gesture (decided on
                // key-up). Only stamp on the first press so D-pad auto-repeat
                // doesn't keep resetting the hold clock.
                if (upDownTime == 0L) upDownTime = System.currentTimeMillis()
                if (!nowPlayingVisible) {
                    nowPlayingVisible = true
                } else if (!controlsExpanded) {
                    controlsExpanded = true
                    focusedControl = 1
                    resetControlsAutoHide()
                }
                // At the expanded-controls tier UP is a no-op (audit P1-4) — it
                // used to collapse, which fought DOWN's collapse.
                true
            }
            KeyEvent.KEYCODE_DPAD_DOWN -> {
                // Only record on the first press — D-pad auto-repeat resends
                // ACTION_DOWN, and resetting the stamp would make every hold
                // read as instantaneous (breaking long-press detection).
                if (downDownTime == 0L) downDownTime = System.currentTimeMillis()
                true
            }
            KeyEvent.KEYCODE_DPAD_RIGHT -> {
                if (controlsExpanded) {
                    focusedControl = (focusedControl + 1).coerceAtMost(2)
                    resetControlsAutoHide()
                } else if (rightDownTime == 0L) {
                    rightDownTime = System.currentTimeMillis()
                }
                true
            }
            KeyEvent.KEYCODE_DPAD_LEFT -> {
                if (controlsExpanded) {
                    focusedControl = (focusedControl - 1).coerceAtLeast(0)
                    resetControlsAutoHide()
                } else if (leftDownTime == 0L) {
                    leftDownTime = System.currentTimeMillis()
                }
                true
            }
            KeyEvent.KEYCODE_DPAD_CENTER, KeyEvent.KEYCODE_ENTER -> {
                // Start the hold timer even when transport is expanded: short-OK
                // activates the focused control on release; long-OK opens the
                // mode-aware menu and must not also activate.
                if (centerDownTime == 0L) {
                    centerDownTime = System.currentTimeMillis()
                    // Reveal the hold-to-menu ring shortly into the press so
                    // a quick tap (play/pause / activate) doesn't flash it.
                    centerHoldRunnable?.let { autoHideHandler.removeCallbacks(it) }
                    centerHoldRunnable = Runnable { menuHoldActive = true }
                    autoHideHandler.postDelayed(centerHoldRunnable!!, HOLD_FEEDBACK_DELAY_MS)
                }
                true
            }
            // Media keys always work directly
            KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE -> {
                handleIdlePlayPause()
                true
            }
            KeyEvent.KEYCODE_MEDIA_PLAY -> {
                val demoState = synchronized(demoLock) { demoMachine.state }
                when (demoState) {
                    DemoStateMachine.State.PAUSED -> toggleDemoPause()
                    DemoStateMachine.State.PLAYING -> { /* already playing */ }
                    DemoStateMachine.State.INACTIVE -> {
                        val conn = client?.status?.value?.state
                            ?: SendspinClient.ConnectionState.ADVERTISING
                        if (conn == SendspinClient.ConnectionState.ADVERTISING) startDemo()
                        else client?.sendCommand("play")
                    }
                }
                true
            }
            KeyEvent.KEYCODE_MEDIA_PAUSE -> {
                val demoState = synchronized(demoLock) { demoMachine.state }
                when (demoState) {
                    DemoStateMachine.State.PLAYING -> toggleDemoPause()
                    DemoStateMachine.State.PAUSED -> { /* already paused */ }
                    DemoStateMachine.State.INACTIVE -> client?.sendCommand("pause")
                }
                true
            }
            KeyEvent.KEYCODE_MEDIA_NEXT, KeyEvent.KEYCODE_MEDIA_FAST_FORWARD -> {
                client?.sendCommand("next"); true
            }
            KeyEvent.KEYCODE_MEDIA_PREVIOUS, KeyEvent.KEYCODE_MEDIA_REWIND -> {
                client?.sendCommand("previous"); true
            }
            KeyEvent.KEYCODE_VOLUME_UP, KeyEvent.KEYCODE_VOLUME_DOWN -> {
                val state = client?.status?.value?.state
                if (state == null || !RemoteNavModel.shouldConsumeVolumeKeys(state)) {
                    false
                } else {
                    val currentVol = client?.controllerState?.value?.volume ?: 100
                    val next = if (keyCode == KeyEvent.KEYCODE_VOLUME_UP) {
                        (currentVol + 5).coerceAtMost(100)
                    } else {
                        (currentVol - 5).coerceAtLeast(0)
                    }
                    client?.sendCommand("volume", volume = next)
                    true
                }
            }
            else -> false
        }
    }

    private fun handleKeyUp(keyCode: Int): Boolean {
        SpinLog.d(TAG, "handleKeyUp: keyCode=$keyCode (${KeyEvent.keyCodeToString(keyCode)})")

        // When the multiroom panel is open, consume D-pad key-ups.
        if (multiroomVisible) {
            return when (keyCode) {
                KeyEvent.KEYCODE_DPAD_UP, KeyEvent.KEYCODE_DPAD_DOWN,
                KeyEvent.KEYCODE_DPAD_LEFT, KeyEvent.KEYCODE_DPAD_RIGHT,
                KeyEvent.KEYCODE_DPAD_CENTER, KeyEvent.KEYCODE_ENTER,
                KeyEvent.KEYCODE_MENU, KeyEvent.KEYCODE_BACK -> true
                else -> false
            }
        }

        // Photos + ambient menus: consume key-ups (actions fire on key-down).
        if (photosMenuVisible || ambientMenuVisible) {
            return when (keyCode) {
                KeyEvent.KEYCODE_DPAD_UP, KeyEvent.KEYCODE_DPAD_DOWN,
                KeyEvent.KEYCODE_DPAD_LEFT, KeyEvent.KEYCODE_DPAD_RIGHT,
                KeyEvent.KEYCODE_DPAD_CENTER, KeyEvent.KEYCODE_ENTER,
                KeyEvent.KEYCODE_MENU, KeyEvent.KEYCODE_BACK -> true
                else -> false
            }
        }

        // Vibe browser: favorite commits at the 750 ms threshold while held.
        // Release after a committed hold must not also play; a short release
        // activates the focused row exactly once.
        if (vibeBrowserVisible) {
            if (keyCode == KeyEvent.KEYCODE_DPAD_CENTER || keyCode == KeyEvent.KEYCODE_ENTER) {
                if (browserCenterDown) {
                    val committed = browserHoldCommitted
                    cancelBrowserHold()
                    if (!committed) activateBrowserFocusedRow()
                }
                return true
            }
            return when (keyCode) {
                KeyEvent.KEYCODE_DPAD_UP, KeyEvent.KEYCODE_DPAD_DOWN,
                KeyEvent.KEYCODE_DPAD_LEFT, KeyEvent.KEYCODE_DPAD_RIGHT,
                KeyEvent.KEYCODE_CHANNEL_UP, KeyEvent.KEYCODE_CHANNEL_DOWN,
                KeyEvent.KEYCODE_MENU, KeyEvent.KEYCODE_BACK -> true
                else -> false
            }
        }

        return when (keyCode) {
            KeyEvent.KEYCODE_DPAD_UP -> {
                // Long-press UP opens the multiroom panel (when the user has
                // enabled it in Settings). Short UP already did its work on the
                // key-down (reveal card / expand controls).
                if (upDownTime > 0) {
                    val held = System.currentTimeMillis() - upDownTime
                    upDownTime = 0
                    if (held >= LONG_PRESS_MS && haPrefs.enabled) openMultiroom()
                }
                true
            }
            KeyEvent.KEYCODE_DPAD_RIGHT -> {
                if (!controlsExpanded && rightDownTime > 0) {
                    val held = System.currentTimeMillis() - rightDownTime
                    rightDownTime = 0
                    if (held >= LONG_PRESS_MS) {
                        cycleMood(forward = true)
                    } else {
                        lastUserPresetActionMs = System.currentTimeMillis()
                        presetRenderer().nextPreset()
                    }
                }
                true
            }
            KeyEvent.KEYCODE_DPAD_LEFT -> {
                if (!controlsExpanded && leftDownTime > 0) {
                    val held = System.currentTimeMillis() - leftDownTime
                    leftDownTime = 0
                    if (held >= LONG_PRESS_MS) {
                        cycleMood(forward = false)
                    } else {
                        lastUserPresetActionMs = System.currentTimeMillis()
                        presetRenderer().previousPreset()
                    }
                }
                true
            }
            KeyEvent.KEYCODE_DPAD_DOWN -> {
                if (downDownTime > 0) {
                    val held = System.currentTimeMillis() - downDownTime
                    downDownTime = 0
                    if (held >= LONG_PRESS_MS && BuildConfig.DEBUG) {
                        // Developer diagnostics overlay (dev builds only).
                        showDiagnostics = !showDiagnostics
                        SpinLog.i(TAG, "Diagnostics toggled: $showDiagnostics")
                    } else {
                        // Short press: collapse controls, else hide the card.
                        if (controlsExpanded) collapseControls()
                        else if (nowPlayingVisible) nowPlayingVisible = false
                    }
                }
                true
            }
            KeyEvent.KEYCODE_DPAD_CENTER, KeyEvent.KEYCODE_ENTER -> {
                centerHoldRunnable?.let { autoHideHandler.removeCallbacks(it) }
                menuHoldActive = false
                if (centerDownTime > 0) {
                    val held = System.currentTimeMillis() - centerDownTime
                    centerDownTime = 0
                    when (RemoteNavModel.centerReleaseAction(held, controlsExpanded)) {
                        RemoteNavModel.CenterReleaseAction.OPEN_MENU -> openModeAwareMenu()
                        RemoteNavModel.CenterReleaseAction.PLAY_PAUSE -> {
                            handleIdlePlayPause()
                        }
                        RemoteNavModel.CenterReleaseAction.ACTIVATE_FOCUSED -> {
                            activateFocusedControl()
                            resetControlsAutoHide()
                        }
                        RemoteNavModel.CenterReleaseAction.TOGGLE_FAVORITE -> {
                            // Idle surface no longer favorites on long-OK.
                        }
                    }
                }
                true
            }
            KeyEvent.KEYCODE_VOLUME_UP, KeyEvent.KEYCODE_VOLUME_DOWN -> {
                val state = client?.status?.value?.state
                state != null && RemoteNavModel.shouldConsumeVolumeKeys(state)
            }
            else -> false
        }
    }

    /** Dismiss the first-run nav hint permanently once the user finds the menu. */
    private fun dismissNavHint() {
        if (!showNavHint) return
        showNavHint = false
        vizPrefs.navHintDismissed = true
    }

    /**
     * Open the mode-aware menu: Vibe Browser in Live Visualizer mode, Photos
     * Menu in Art & Photos mode. Never shows vibe/preset UI over rustFrame.
     */
    private fun openModeAwareMenu() {
        dismissNavHint()
        when (RemoteNavModel.menuKindForDisplayMode(displayMode.name)) {
            RemoteNavModel.MenuKind.PHOTOS_MENU -> openPhotosMenu()
            RemoteNavModel.MenuKind.AMBIENT_MENU -> openAmbientMenu()
            RemoteNavModel.MenuKind.VIBE_BROWSER -> openVibeBrowser()
        }
    }

    // --- Favorites ---

    /** Clean a preset path/name the same way the renderer does, for matching. */
    private fun cleanName(nameOrPath: String): String =
        File(nameOrPath).nameWithoutExtension
            .replace("_", " ")
            .replace(" - ", " — ")
            .trim()

    /** Locate the source .milk file for a preset display name under the tree. */
    private fun resolvePresetFile(displayName: String, preferMoodDir: String?): File? {
        val pm = pmRenderer() ?: return null
        val base = File(pm.presetsBasePath)
        val dirs = buildList {
            preferMoodDir?.let { add(File(base, it)) }
            base.listFiles()?.filter { it.isDirectory && it.name != "favorites" }?.let { addAll(it) }
        }
        for (dir in dirs) {
            val match = dir.listFiles { f -> f.extension == "milk" }
                ?.firstOrNull { cleanName(it.name) == displayName }
            if (match != null) return match
        }
        return null
    }

    // Serializes favorites-dir mutation: every mirror write is posted to this
    // single worker with a generation token, so rapid toggles / vibe switches
    // can never interleave delete+copy and stale generations are skipped.
    private val favoritesWorker = java.util.concurrent.Executors.newSingleThreadExecutor { r ->
        Thread(r, "FavoritesSync").apply { isDaemon = true }
    }
    // Guards the mirror generation check shared between the main thread and
    // the serialized favorites worker.
    private val favoritesGenerationLock = Any()

    /** Rebuild the in-memory favorites snapshot from the persisted list. */
    private fun refreshFavoritesSnapshot() {
        val paths = favoritesManager.getFavorites()
            .filter { File(it).exists() }
            .toSet()
        favoritePaths = paths
        val entries = paths.map { p ->
            val cleaned = cleanName(p)
            PresetEntry(id = p, name = cleaned)
        }.sortedBy { it.name }
        favoriteEntries = entries
        favoriteNames = entries.map { it.name }.toSet()
        // Row heart markers accept either canonical source path id or display name.
        favoriteMarkers = entries.flatMap { listOf(it.id, it.name) }.toSet()
    }

    /**
     * Mirror the current favorites snapshot into <presets>/favorites (serialized)
     * and run [afterMirror] on the same worker so a playlist load that needs the
     * mirror can never race the copy.
     */
    private fun syncFavoritesDir(afterMirror: (() -> Unit)? = null) {
        val pm = pmRenderer() ?: return
        val favDir = File(pm.presetsBasePath, "favorites")
        val gen = synchronized(favoritesGenerationLock) { ++favoritesGeneration }
        val snapshot = favoritePaths.toList()
        favoritesWorker.execute {
            if (synchronized(favoritesGenerationLock) { gen == favoritesGeneration }) {
                try {
                    favDir.mkdirs()
                    val wanted = snapshot.map { File(it) }.filter { it.exists() }
                    val wantedNames = wanted.map { it.name }.toSet()
                    favDir.listFiles()?.forEach { f ->
                        if (f.isFile && f.name !in wantedNames) f.delete()
                    }
                    wanted.forEach { src ->
                        val dest = File(favDir, src.name)
                        if (!dest.exists()) runCatching { src.copyTo(dest, overwrite = false) }
                    }
                } catch (e: Exception) {
                    SpinLog.w(TAG, "syncFavoritesDir failed: ${e.message}")
                }
            }
            afterMirror?.invoke()
        }
    }

    /**
     * Toggle a favorite by its stable id (source path when known, else display
     * name). Updates the in-memory snapshot immediately, mirrors on the
     * serialized worker, refreshes Favorites membership live when browsing
     * Favorites, and shows an in-panel notice.
     */
    private fun toggleFavoriteById(presetId: String, displayName: String) {
        val pm = pmRenderer() ?: return
        val existingPath = favoritePaths.firstOrNull {
            it == presetId || File(it).name == File(presetId).name
        }
        val srcFile = existingPath?.let { File(it) }
            ?: resolvePresetFile(displayName, pm.currentMood.dirName)
        val nowFav: Boolean
        var canonicalPath: String? = null
        if (srcFile != null && srcFile.exists()) {
            nowFav = favoritesManager.toggleFavorite(srcFile.absolutePath)
            canonicalPath = srcFile.absolutePath
        } else {
            // No source file resolvable: still record by display name id so
            // the heart toggles, but the mirror cannot copy a missing file.
            nowFav = displayName !in favoriteNames
        }
        refreshFavoritesSnapshot()
        if (canonicalPath != null) {
            val favDir = File(pm.presetsBasePath, "favorites").apply { mkdirs() }
            val dest = File(favDir, File(canonicalPath).name)
            val gen = synchronized(favoritesGenerationLock) { ++favoritesGeneration }
            favoritesWorker.execute {
                // Stale mirror writes are superseded by the newer generation's
                // own write (FIFO on this worker keeps add/remove ordered).
                if (synchronized(favoritesGenerationLock) { gen != favoritesGeneration }) return@execute
                if (nowFav) {
                    runCatching { File(canonicalPath).copyTo(dest, overwrite = true) }
                } else {
                    dest.delete()
                }
            }
        }

        // Live Favorites list refresh (membership-only structural change).
        if (browserState.shuffleModeIndex != ShuffleMode.ALL.ordinal &&
            browserState.vibeIndex == FAVORITES_VIBE_INDEX
        ) {
            browserState = browserState.favoritesChanged(favoriteEntries, currentPresetId)
        } else {
            browserState = browserState.withFavoritesMetadata()
        }
        showBrowserNotice(if (nowFav) "Added to Favorites" else "Removed from Favorites")
        SpinLog.i(TAG, "Favorite ${if (nowFav) "added" else "removed"}: $displayName")
    }

    private fun toggleFavoriteCurrent() {
        val preset = renderer.currentPreset
        toggleFavoriteById(preset.id.ifEmpty { preset.name }, preset.name)
    }

    // --- Vibe Browser ---

    private fun openVibeBrowser() {
        // Never open vibe/preset browser over rustFrame photos.
        if (displayMode == com.sendspin.tv.display.DisplayMode.PHOTOS) {
            openPhotosMenu()
            return
        }
        // …nor over ambient shaders (projectM is paused there — its queued GL
        // work would never execute).
        if (displayMode == com.sendspin.tv.display.DisplayMode.AMBIENT) {
            openAmbientMenu()
            return
        }
        val pm = pmRenderer() ?: run {
            // Shader fallback has no mood/preset library — open Settings instead.
            SpinLog.i(TAG, "openVibeBrowser: no ProjectM renderer, opening Settings")
            startActivity(Intent(this, SettingsActivity::class.java))
            return
        }
        if (photosMenuVisible) closePhotosMenu()
        val vibeIndex = MoodPresetManager.Mood.entries.indexOf(pm.currentMood).coerceAtLeast(0)
        val entries = buildBrowserEntries(vibeIndex, browserState.shuffleModeIndex)
        // Fresh open: focus the currently playing preset (centered), else the
        // first preset, else the Vibe control.
        browserState = browserState.open(
            presetEntries = entries,
            currentId = currentPresetId,
            vibeIndex = vibeIndex,
            vibeCount = vibeNames.size,
            shuffleModeIndex = browserState.shuffleModeIndex,
            shuffleDuration = browserState.shuffleDuration,
        )
        vibeBrowserVisible = true
        browserNotice = ""
        cancelBrowserHold()
        // Opening the browser also clears any pending exit confirmation.
        showExitHint = false
        dismissNavHint()
        SpinLog.i(TAG, "Vibe browser opened: vibe=$vibeIndex presets=${entries.size} focused=${browserState.focused}")
    }

    private fun closeVibeBrowser() {
        vibeBrowserVisible = false
        browserCenterDown = false
        browserHoldPresetId = null
        browserHoldCommitted = false
        browserNotice = ""
        browserNoticeRunnable?.let { autoHideHandler.removeCallbacks(it) }
        browserNoticeRunnable = null
        cancelBrowserHold()
        // Reset back-exit state so a BACK that closed the browser can't chain
        // into an accidental finish() (audit P0-1).
        showExitHint = false
        lastBackPressTime = 0L
        exitHintRunnable?.let { autoHideHandler.removeCallbacks(it) }
        // Save settings on close
        val settings = VibeSettings(
            shuffleMode = ShuffleMode.entries[browserState.shuffleModeIndex],
            shuffleDuration = browserState.shuffleDuration,
        )
        VibeSettings.save(this, settings)
        SpinLog.i(TAG, "Vibe browser closed, saved: mode=${settings.shuffleMode}, dur=${settings.shuffleDuration}")
    }

    // --- Photos / rustFrame menu ---

    private fun openPhotosMenu() {
        if (vibeBrowserVisible) closeVibeBrowser()
        if (ambientMenuVisible) closeAmbientMenu()
        photosMenuFocusedRow = 0
        photosMenuVisible = true
        showExitHint = false
        dismissNavHint()
        loadPhotosChannels()
        SpinLog.i(TAG, "Photos menu opened (channel=$rustFrameChannelId)")
    }

    private fun closePhotosMenu() {
        photosMenuVisible = false
        showExitHint = false
        lastBackPressTime = 0L
        SpinLog.i(TAG, "Photos menu closed")
    }

    private fun loadPhotosChannels() {
        if (rustFrameBaseUrl.isBlank()) {
            photosChannelsLoading = false
            photosChannels = emptyList()
            photosChannelsError = null
            return
        }
        photosChannelsLoading = true
        photosChannelsError = null
        lifecycleScope.launch {
            val result = runCatching {
                withContext(kotlinx.coroutines.Dispatchers.IO) {
                    com.sendspin.tv.display.RustFrameClient(rustFrameBaseUrl).fetchChannels()
                }
            }
            photosChannelsLoading = false
            result.onSuccess { list ->
                photosChannels = list
                // Keep selection valid if channel list changed.
                if (list.none { it.id == rustFrameChannelId } && list.isNotEmpty()) {
                    // Prefer "all" if present, else first.
                    val fallback = list.firstOrNull { it.id == "all" } ?: list.first()
                    rustFrameChannelId = fallback.id
                    vizPrefs.rustFrameChannelId = fallback.id
                }
            }.onFailure { e ->
                photosChannelsError = com.sendspin.tv.display.PhotoLibraryCopy.UNREACHABLE
                SpinLog.w(TAG, "Failed to load photo channels: ${e.message}")
            }
        }
    }

    private fun cyclePhotosChannel(delta: Int) {
        if (photosChannels.isEmpty()) return
        val idx = photosChannels.indexOfFirst { it.id == rustFrameChannelId }.let {
            if (it < 0) 0 else it
        }
        val next = RemoteNavModel.cycleChannelIndex(idx, photosChannels.size, delta)
        val ch = photosChannels[next]
        rustFrameChannelId = ch.id
        vizPrefs.rustFrameChannelId = ch.id
        SpinLog.i(TAG, "rustFrame channel → ${ch.id} (${ch.name})")
    }

    /** Cycle Live Visualizer → Art & Photos → Ambient from a menu's mode row. */
    private fun cycleDisplayModeFromMenu(delta: Int) {
        val entries = com.sendspin.tv.display.DisplayMode.entries
        val idx = entries.indexOf(displayMode)
        val next = entries[RemoteNavModel.cycleChannelIndex(idx, entries.size, delta)]
        applyDisplayMode(next, persist = true)
        // Close any menu that no longer matches the on-screen mode.
        if (next != com.sendspin.tv.display.DisplayMode.VISUALIZER && vibeBrowserVisible) closeVibeBrowser()
        if (next != com.sendspin.tv.display.DisplayMode.PHOTOS && photosMenuVisible) closePhotosMenu()
        if (next != com.sendspin.tv.display.DisplayMode.AMBIENT && ambientMenuVisible) closeAmbientMenu()
    }

    private fun handlePhotosMenuKey(keyCode: Int): Boolean {
        return when (keyCode) {
            KeyEvent.KEYCODE_MENU, KeyEvent.KEYCODE_BACK -> {
                closePhotosMenu(); true
            }
            KeyEvent.KEYCODE_DPAD_UP -> {
                photosMenuFocusedRow = RemoteNavModel.prevPhotosMenuRow(photosMenuFocusedRow)
                true
            }
            KeyEvent.KEYCODE_DPAD_DOWN -> {
                photosMenuFocusedRow = RemoteNavModel.nextPhotosMenuRow(photosMenuFocusedRow)
                true
            }
            KeyEvent.KEYCODE_DPAD_LEFT -> {
                when (photosMenuFocusedRow) {
                    RemoteNavModel.PHOTOS_ROW_CHANNEL -> cyclePhotosChannel(-1)
                    RemoteNavModel.PHOTOS_ROW_MODE -> cycleDisplayModeFromMenu(-1)
                }
                true
            }
            KeyEvent.KEYCODE_DPAD_RIGHT -> {
                when (photosMenuFocusedRow) {
                    RemoteNavModel.PHOTOS_ROW_CHANNEL -> cyclePhotosChannel(+1)
                    RemoteNavModel.PHOTOS_ROW_MODE -> cycleDisplayModeFromMenu(+1)
                }
                true
            }
            KeyEvent.KEYCODE_DPAD_CENTER, KeyEvent.KEYCODE_ENTER -> {
                when (photosMenuFocusedRow) {
                    RemoteNavModel.PHOTOS_ROW_CHANNEL -> cyclePhotosChannel(+1)
                    RemoteNavModel.PHOTOS_ROW_MODE -> cycleDisplayModeFromMenu(+1)
                    RemoteNavModel.PHOTOS_ROW_URL -> {
                        // URL is display-only; jump to full settings for edit.
                        startActivity(Intent(this, SettingsActivity::class.java))
                    }
                    RemoteNavModel.PHOTOS_ROW_SETTINGS -> {
                        startActivity(Intent(this, SettingsActivity::class.java))
                    }
                }
                true
            }
            else -> false
        }
    }

    // --- Ambient shader mode (AMBIENT) ---

    /**
     * Build the GLSL shader renderer on first cinematic activation (main thread —
     * it owns a GLSurfaceView). Wired to the same preset-change callback as the
     * projectM path so the overlay/toast shows shader names.
     */
    private fun ensureAmbientRenderer(): ShaderVisualizerRenderer {
        ambientRenderer?.let { return it }
        val ambient = ShaderVisualizerRenderer(this).apply {
            setComfort(vizPrefs.comfortSettings())
            onPresetChanged = { info -> updatePresetState(info) }
            // Catalog rows carry an engine discriminator: `scene` rows render
            // on the shader surface, the `fluid` row (Aurora Drift) swaps in
            // the fluid engine's own ES3 surface.
            onEngineChanged = { engine, material ->
                // ONE authoritative update: both activators re-sync GL
                // lifecycles, so set the flag first and sync once at the end.
                val wantFluid = engine == com.sendspin.visualizer.ShaderPreset.ENGINE_FLUID
                if (wantFluid) ensureFluidRenderer(material)
                fluidActive = wantFluid
                if (wantFluid) SpinLog.i(TAG, "Fluid engine on screen")
                syncRendererLifecycles()
            }
        }
        ambientRenderer = ambient
        ambientSurfaceView = ambient.surfaceView
        SpinLog.i(TAG, "Ambient shader renderer created (${ambient.presetCount} shaders)")
        return ambient
    }

    // --- Gen-5 fluid engine (Aurora Drift) ---

    /** Map the animation-fps preference to the fluid dt scale (60 = real-time). */
    private fun fluidSpeedScale(fps: Int): Float = 60f / fps.coerceIn(30, 240)

    /**
     * Build (or rebuild) the fluid renderer for [materialId]. One material per
     * renderer: the overlay is baked in at construction and the display pass is
     * compiled from the material's variant, so switching materials swaps the
     * whole surface. VisualizerScreen keys the AndroidView on the view's
     * identity, so the swap is a clean replace.
     */
    private fun ensureFluidRenderer(
        materialId: String,
    ): com.sendspin.visualizer.fluid.FluidVisualizerRenderer {
        val want = com.sendspin.visualizer.fluid.FluidMaterials.byId(materialId)
            ?: com.sendspin.visualizer.fluid.FluidMaterials.aurora
        fluidRenderer?.let { existing ->
            if (existing.material.id == want.id) return existing
            // Same GL surface, new display pass — do not tear down (blank BRAVIA).
            existing.setMaterial(want)
            SpinLog.i(TAG, "Fluid material → ${want.id}")
            return existing
        }
        val fluid = com.sendspin.visualizer.fluid.FluidVisualizerRenderer(this, want).apply {
            onUnavailable = { runOnUiThread { onFluidUnavailable() } }
            setSpeed(fluidSpeedScale(vizPrefs.animationFps))
            setIntensity(vizPrefs.visualIntensity.pcmGain)
            setComfort(vizPrefs.comfortSettings())
        }
        fluidRenderer = fluid
        fluidSurfaceView = fluid.surfaceView
        SpinLog.i(TAG, "Fluid renderer created (tier=${fluid.tierName} material=${want.id})")
        return fluid
    }

    /**
     * Capability probe failed on the GL thread (no renderable format rung /
     * compile failure): self-hide the Aurora Drift row and fall back to the
     * cinematic scene catalog — never a crash, never a black screen.
     */
    private fun onFluidUnavailable() {
        val fluid = fluidRenderer
        if (fluid != null && fluid.materialFailure) {
            // Engine is fine; only this material's display pass failed. Hide
            // that one row and leave the rest of the family selectable.
            val id = fluid.failedMaterialId ?: fluid.material.id
            SpinLog.w(TAG, "Fluid material '$id' unavailable on this GPU — hiding its row")
            fluidActive = false
            ambientRenderer?.hideFluidMaterial(id)
        } else {
            SpinLog.w(TAG, "Fluid engine unavailable on this GPU — hiding all fluid rows")
            fluidActive = false
            ambientRenderer?.hideFluidRow()
        }
        syncRendererLifecycles()
    }

    /** The ambient catalog selection moved onto / off a fluid row. */
    private fun applyFluidEngineActive(active: Boolean, materialId: String = "aurora") {
        if (active) ensureFluidRenderer(materialId)
        if (fluidActive != active) {
            fluidActive = active
            SpinLog.i(TAG, "Fluid engine ${if (active) "on screen" else "off screen"}")
        }
        syncRendererLifecycles()
    }

    /**
     * GLSL cinematic on screen: persisted [DisplayMode.AMBIENT], or Live
     * Visualizer + Ambient vibe + cinematic pref. Never true over Photos.
     */
    private fun showingCinematic(): Boolean = CinematicAmbientPolicy.showingCinematic(
        displayMode = displayMode,
        moodDirName = moodDirName,
        cinematicAmbient = cinematicAmbientPref,
    )

    /**
     * Ensure shader GL exists when cinematic, pause the off-screen engine,
     * and optionally retarget the preset overlay / vibe-browser list.
     */
    private fun applyCinematicEngine(refreshOverlay: Boolean) {
        if (showingCinematic()) {
            // Re-sync fluidActive with the ambient catalog's current row (the
            // user may re-enter Ambient while Aurora Drift is still selected).
            val ambient = ensureAmbientRenderer()
            applyFluidEngineActive(
                ambient.currentEngine == com.sendspin.visualizer.ShaderPreset.ENGINE_FLUID,
                ambient.currentMaterial,
            )
            if (refreshOverlay) {
                val ambientInfo = ambient.currentPreset
                currentPresetId = ambientInfo.id.ifEmpty { ambientInfo.name }
            }
        }
        syncRendererLifecycles()
        if (refreshOverlay && ::renderer.isInitialized) {
            val info = presetRenderer().currentPreset
            presetName = info.name
            presetIndex = info.index
            presetCount = info.total
            currentPresetId = info.id.ifEmpty { info.name }
        }
    }

    /** The renderer whose presets LEFT/RIGHT cycle for the engine on screen. */
    private fun presetRenderer(): VisualizerRenderer =
        if (showingCinematic()) {
            ambientRenderer ?: renderer
        } else {
            renderer
        }

    /**
     * Single writer for display-mode changes (menus, Settings prefs listener,
     * adb intent extra). Guarantees the shader renderer exists before cinematic
     * composes, then re-syncs GL lifecycles so exactly one surface animates.
     * Does not persist [DisplayMode.AMBIENT] just because the vibe is Ambient.
     */
    private fun applyDisplayMode(mode: com.sendspin.tv.display.DisplayMode, persist: Boolean) {
        val changed = displayMode != mode
        displayMode = mode
        if (showingCinematic()) ensureAmbientRenderer()
        if (persist && vizPrefs.displayMode != mode) vizPrefs.displayMode = mode
        syncRendererLifecycles()
        if (changed) {
            // Point the preset overlay at the renderer now on screen (no toast).
            val info = presetRenderer().currentPreset
            presetName = info.name
            presetIndex = info.index
            presetCount = info.total
            currentPresetId = info.id.ifEmpty { info.name }
            if (vibeBrowserVisible) refreshBrowserListStructural()
            SpinLog.i(TAG, "Display mode → $mode")
        }
        // Never leave the Vibe Browser over Photos/Ambient when the display
        // mode is changed from Settings (prefs listener) or anywhere else.
        if (mode != com.sendspin.tv.display.DisplayMode.VISUALIZER && vibeBrowserVisible) {
            closeVibeBrowser()
        }
    }

    /**
     * Enforce the one-active-GL-surface invariant: two live GLSurfaceViews
     * contend for the GPU, and queueEvent work on a paused one never executes —
     * so projectM is paused whenever cinematic shaders own the screen and vice
     * versa, and everything is paused while the activity is backgrounded.
     */
    private fun syncRendererLifecycles() {
        if (!::renderer.isInitialized) return
        if (!activityResumed) {
            renderer.onPause()
            ambientRenderer?.onPause()
            fluidRenderer?.onPause()
            return
        }
        when {
            showingCinematic() && fluidActive -> {
                renderer.onPause()
                ambientRenderer?.onPause()
                fluidRenderer?.onResume()
            }
            showingCinematic() -> {
                renderer.onPause()
                fluidRenderer?.onPause()
                ambientRenderer?.onResume()
            }
            else -> {
                ambientRenderer?.onPause()
                fluidRenderer?.onPause()
                renderer.onResume()
            }
        }
    }

    /**
     * Headless/CI activation: apply a [EXTRA_DISPLAY_MODE] string extra (a
     * [com.sendspin.tv.display.DisplayMode] name, case-insensitive) by
     * persisting it — onCreate / the prefs listener pick it up from there.
     * Unknown values are ignored.
     */
    private fun consumeDisplayModeExtra(intent: Intent?) {
        val raw = intent?.getStringExtra(EXTRA_DISPLAY_MODE)?.trim().orEmpty()
        if (raw.isEmpty()) return
        val mode = com.sendspin.tv.display.DisplayMode.entries
            .firstOrNull { it.name.equals(raw, ignoreCase = true) }
        if (mode == null) {
            SpinLog.w(TAG, "Ignoring unknown $EXTRA_DISPLAY_MODE extra: $raw")
            return
        }
        SpinLog.i(TAG, "Display mode forced via intent extra: $mode")
        vizPrefs.displayMode = mode
    }

    /**
     * Debug-only latency calibration mode: `--ez calibration true` (see [EXTRA_CALIBRATION]).
     * Release builds ignore the extra (BuildConfig.DEBUG false → [CalibrationState.enabled]
     * false): no overlay, no log. Debug builds enable the small-area marker overlay and
     * `calib …` logcat lines until the process is restarted without the extra.
     */
    private fun consumeCalibrationExtra(intent: Intent?) {
        val requested = intent?.getBooleanExtra(EXTRA_CALIBRATION, false) == true
        if (!CalibrationState.enabled(debug = BuildConfig.DEBUG, requested = requested)) return
        if (CalibrationConfig.active) return
        CalibrationConfig.active = true
        CalibrationOverlay.resetCounter()
        client?.let { c -> CalibrationConfig.audioLatencyProvider = { c.audioOutputLatencyMs() } }
        SpinLog.i(CalibrationState.LOG_TAG, "calibration mode enabled (debug build)")
    }

    private fun openAmbientMenu() {
        if (vibeBrowserVisible) closeVibeBrowser()
        if (photosMenuVisible) closePhotosMenu()
        ambientMenuFocusedRow = 0
        ambientMenuVisible = true
        showExitHint = false
        dismissNavHint()
        SpinLog.i(TAG, "Ambient menu opened (preset=$presetName)")
    }

    private fun closeAmbientMenu() {
        ambientMenuVisible = false
        showExitHint = false
        lastBackPressTime = 0L
        SpinLog.i(TAG, "Ambient menu closed")
    }

    private fun cycleAmbientShader(delta: Int) {
        val ambient = ambientRenderer ?: return
        lastUserPresetActionMs = System.currentTimeMillis()
        if (delta >= 0) ambient.nextPreset() else ambient.previousPreset()
    }

    private fun handleAmbientMenuKey(keyCode: Int): Boolean {
        return when (keyCode) {
            KeyEvent.KEYCODE_MENU, KeyEvent.KEYCODE_BACK -> {
                closeAmbientMenu(); true
            }
            KeyEvent.KEYCODE_DPAD_UP -> {
                ambientMenuFocusedRow = RemoteNavModel.prevAmbientMenuRow(ambientMenuFocusedRow)
                true
            }
            KeyEvent.KEYCODE_DPAD_DOWN -> {
                ambientMenuFocusedRow = RemoteNavModel.nextAmbientMenuRow(ambientMenuFocusedRow)
                true
            }
            KeyEvent.KEYCODE_DPAD_LEFT -> {
                when (ambientMenuFocusedRow) {
                    RemoteNavModel.AMBIENT_ROW_SHADER -> cycleAmbientShader(-1)
                    RemoteNavModel.AMBIENT_ROW_MODE -> cycleDisplayModeFromMenu(-1)
                }
                true
            }
            KeyEvent.KEYCODE_DPAD_RIGHT -> {
                when (ambientMenuFocusedRow) {
                    RemoteNavModel.AMBIENT_ROW_SHADER -> cycleAmbientShader(+1)
                    RemoteNavModel.AMBIENT_ROW_MODE -> cycleDisplayModeFromMenu(+1)
                }
                true
            }
            KeyEvent.KEYCODE_DPAD_CENTER, KeyEvent.KEYCODE_ENTER -> {
                when (ambientMenuFocusedRow) {
                    RemoteNavModel.AMBIENT_ROW_SHADER -> cycleAmbientShader(+1)
                    RemoteNavModel.AMBIENT_ROW_MODE -> cycleDisplayModeFromMenu(+1)
                    RemoteNavModel.AMBIENT_ROW_SETTINGS -> {
                        startActivity(Intent(this, SettingsActivity::class.java))
                    }
                }
                true
            }
            else -> false
        }
    }

    private fun scheduleExitHintHide() {
        exitHintRunnable?.let { autoHideHandler.removeCallbacks(it) }
        exitHintRunnable = Runnable { showExitHint = false }
        autoHideHandler.postDelayed(exitHintRunnable!!, BACK_EXIT_WINDOW_MS)
    }

    /**
     * Vibe-browser Ambient row lists the cinematic catalog (11 scenes + the
     * 5 fluid materials + particle natives, not the 28 milks) when cinematic is showing and
     * the browsed vibe is Ambient — not Favorites or Shuffle:All.
     */
    private fun browsingCinematicAmbientPresetsFor(vibeIndex: Int, shuffleModeIndex: Int): Boolean =
        showingCinematic() &&
            moodDirName == CinematicAmbientPolicy.AMBIENT_DIR &&
            vibeIndex != FAVORITES_VIBE_INDEX &&
            shuffleModeIndex != ShuffleMode.ALL.ordinal

    /**
     * Immutable preset snapshot for the selected vibe/shuffle. Favorites comes
     * from the in-memory snapshot (never the asynchronously mirrored playlist);
     * other vibes come from the renderer's immutable loaded-playlist snapshot
     * (no JNI enumeration on the main thread).
     */
    private fun buildBrowserEntries(vibeIndex: Int, shuffleModeIndex: Int): List<PresetEntry> {
        if (shuffleModeIndex != ShuffleMode.ALL.ordinal && vibeIndex == FAVORITES_VIBE_INDEX) {
            return favoriteEntries
        }
        if (browsingCinematicAmbientPresetsFor(vibeIndex, shuffleModeIndex)) {
            val ambient = ensureAmbientRenderer()
            val names = ambient.getPresetNames()
            val ids = ambient.getPresetIds()
            return names.indices.map { i ->
                PresetEntry(id = ids.getOrElse(i) { names[i] }, name = names[i])
            }
        }
        val pm = pmRenderer() ?: return emptyList()
        val names = if (shuffleModeIndex == ShuffleMode.ALL.ordinal) {
            pm.getAllPresetNames()
        } else {
            pm.getPresetNames()
        }
        val ids = if (shuffleModeIndex == ShuffleMode.ALL.ordinal) {
            pm.getAllPresetIds()
        } else {
            pm.getPresetIds()
        }
        return names.indices.map { i ->
            PresetEntry(
                id = ids.getOrElse(i) { names[i] }.ifEmpty { names[i] },
                name = names[i],
            )
        }
    }

    private fun currentVibeSettings(): VibeSettings = VibeSettings(
        shuffleMode = ShuffleMode.entries[browserState.shuffleModeIndex],
        shuffleDuration = browserState.shuffleDuration,
    )

    /**
     * A real playlist load completed on the GL thread (snapshot is already
     * built there). Stale completions are dropped so an older directory load
     * can never overwrite the list for a newer vibe/shuffle revision.
     */
    private fun syncBrowserPlaylistLoaded(generation: Long) {
        val pm = pmRenderer()
        if (pm != null && generation != pm.loadGeneration) return
        browserState = browserState.withCurrentPreset(currentPresetId)
        // Only the open browser needs structural reconciliation; a closed
        // browser takes a fresh snapshot on the next open.
        if (vibeBrowserVisible) reconcileBrowserList(browserState.structuralRevision)
    }

    /** Re-read the list for a structural change and reconcile focus by identity. */
    private fun reconcileBrowserList(requestRevision: Long) {
        val oldFocusIndex = browserState.focusedPresetIndex
        val entries = buildBrowserEntries(browserState.vibeIndex, browserState.shuffleModeIndex)
        browserState = browserState.applyStructuralList(
            requestRevision = requestRevision,
            newPresets = entries,
            currentId = currentPresetId,
            oldFocusedPresetIndex = oldFocusIndex,
        )
    }

    /** Re-read the list after an external structural change (cinematic pref). */
    private fun refreshBrowserListStructural() {
        val next = browserState.beginStructuralChange()
        browserState = next
        reconcileBrowserList(next.structuralRevision)
    }

    private fun applyCurrentShuffleSettings() {
        val pm = pmRenderer() ?: return
        pm.setMoodWithSettings(pm.currentMood, currentVibeSettings())
    }

    private fun showBrowserNotice(text: String) {
        browserNoticeRunnable?.let { autoHideHandler.removeCallbacks(it) }
        browserNotice = text
        val runnable = Runnable { browserNotice = "" }
        browserNoticeRunnable = runnable
        autoHideHandler.postDelayed(runnable, 1800L)
    }

    private fun cancelBrowserHold() {
        browserHoldRunnable?.let { autoHideHandler.removeCallbacks(it) }
        browserHoldRunnable = null
        browserCenterDown = false
        browserHoldPresetId = null
        browserHoldCommitted = false
    }

    private fun startBrowserHold() {
        val preset = browserState.focusedPreset ?: return
        cancelBrowserHold()
        browserCenterDown = true
        browserHoldPresetId = preset.id
        browserHoldCommitted = false
        val runnable = Runnable {
            // Commit once at the 750 ms threshold while the same row is still
            // focused; release after commit must not also play.
            if (browserState.focusedPreset?.id == preset.id) {
                browserHoldCommitted = true
                toggleFavoriteById(preset.id, preset.name)
            }
        }
        browserHoldRunnable = runnable
        autoHideHandler.postDelayed(runnable, LONG_PRESS_MS)
    }

    private fun moveBrowserCursor(next: VibeBrowserState) {
        if (next.focused != browserState.focused) cancelBrowserHold()
        browserState = next
    }

    /** Select a browsable vibe (Favorites at index 0, or a real mood). */
    private fun selectVibe(index: Int) {
        val pm = pmRenderer() ?: return
        val next = browserState.withVibeChanged(index, vibeNames.size)
        if (next === browserState) return
        browserState = next
        cancelBrowserHold()
        val mood = MoodPresetManager.Mood.entries[browserState.vibeIndex]
        moodName = vibeNames[browserState.vibeIndex]
        moodDirName = mood.dirName
        val cinematic = showingCinematic()
        if (cinematic && browserState.shuffleModeIndex != ShuffleMode.ALL.ordinal) {
            // The shader catalog (not projectM) is on screen for the Ambient
            // vibe: select the mood without loading projectM's directory.
            pm.setSelectedMood(mood)
            applyCinematicEngine(refreshOverlay = true)
        } else {
            // One directory load applying both the new mood and shuffle
            // settings. Favorites loads after the mirror sync on the same
            // serialized worker so the scan can never beat the copy.
            val isFavorites = browserState.vibeIndex == FAVORITES_VIBE_INDEX &&
                browserState.shuffleModeIndex != ShuffleMode.ALL.ordinal
            if (isFavorites) {
                syncFavoritesDir { pm.setMoodWithSettings(mood, currentVibeSettings()) }
            } else {
                pm.setMoodWithSettings(mood, currentVibeSettings())
            }
            applyCinematicEngine(refreshOverlay = true)
        }
        val requestRevision = browserState.structuralRevision
        if (vibeBrowserVisible) reconcileBrowserList(requestRevision)
    }

    private fun selectShuffleMode(newMode: Int) {
        val next = browserState.withShuffleMode(newMode)
        if (next === browserState) return
        browserState = next
        cancelBrowserHold()
        applyCurrentShuffleSettings()
        val requestRevision = browserState.structuralRevision
        reconcileBrowserList(requestRevision)
    }

    private fun handleBrowserKey(keyCode: Int): Boolean {
        return when (keyCode) {
            KeyEvent.KEYCODE_MENU, KeyEvent.KEYCODE_BACK -> {
                closeVibeBrowser()
                true
            }
            // CHANNEL Up/Down jumps exactly 20 presets, clamped at the ends.
            KeyEvent.KEYCODE_CHANNEL_UP -> {
                cancelBrowserHold()
                moveBrowserCursor(browserState.channelJump(-VibeBrowserState.CHANNEL_STEP)); true
            }
            KeyEvent.KEYCODE_CHANNEL_DOWN -> {
                cancelBrowserHold()
                moveBrowserCursor(browserState.channelJump(VibeBrowserState.CHANNEL_STEP)); true
            }
            KeyEvent.KEYCODE_DPAD_UP -> {
                cancelBrowserHold()
                moveBrowserCursor(browserState.moveUp()); true
            }
            KeyEvent.KEYCODE_DPAD_DOWN -> {
                cancelBrowserHold()
                moveBrowserCursor(browserState.moveDown()); true
            }
            KeyEvent.KEYCODE_DPAD_LEFT -> {
                cancelBrowserHold()
                when (browserState.focusedSlot) {
                    BrowserSlot.VIBE -> {
                        if (browserState.shuffleModeIndex != ShuffleMode.ALL.ordinal) {
                            selectVibe(browserState.vibeIndex - 1)
                        }
                    }
                    BrowserSlot.SHUFFLE -> {
                        if (browserState.shuffleModeIndex > 0) {
                            selectShuffleMode(browserState.shuffleModeIndex - 1)
                        }
                    }
                    BrowserSlot.SETTINGS -> {}
                    BrowserSlot.DURATION -> {
                        cancelBrowserHold()
                        val next = browserState.withDurationDelta(-1)
                        if (next.shuffleDuration != browserState.shuffleDuration) {
                            browserState = next
                            pmRenderer()?.setShuffleDuration(next.shuffleDuration)
                        }
                    }
                    null -> moveBrowserCursor(browserState.pagePresets(-1))
                }
                true
            }
            KeyEvent.KEYCODE_DPAD_RIGHT -> {
                cancelBrowserHold()
                when (browserState.focusedSlot) {
                    BrowserSlot.VIBE -> {
                        if (browserState.shuffleModeIndex != ShuffleMode.ALL.ordinal) {
                            selectVibe(browserState.vibeIndex + 1)
                        }
                    }
                    BrowserSlot.SHUFFLE -> {
                        if (browserState.shuffleModeIndex < ShuffleMode.entries.size - 1) {
                            selectShuffleMode(browserState.shuffleModeIndex + 1)
                        }
                    }
                    BrowserSlot.SETTINGS -> {}
                    BrowserSlot.DURATION -> {
                        cancelBrowserHold()
                        val next = browserState.withDurationDelta(+1)
                        if (next.shuffleDuration != browserState.shuffleDuration) {
                            browserState = next
                            pmRenderer()?.setShuffleDuration(next.shuffleDuration)
                        }
                    }
                    null -> moveBrowserCursor(browserState.pagePresets(+1))
                }
                true
            }
            KeyEvent.KEYCODE_DPAD_CENTER, KeyEvent.KEYCODE_ENTER -> {
                // First press starts the hold timer; release activates, or the
                // 750 ms threshold commits favorite once (see startBrowserHold).
                if (!browserCenterDown) {
                    if (browserState.focusedSlot == null) startBrowserHold() else browserCenterDown = true
                }
                true
            }
            else -> false
        }
    }

    /** Activate the focused vibe-browser row (settings or play preset by id). */
    private fun activateBrowserFocusedRow() {
        when (browserState.focusedSlot) {
            BrowserSlot.VIBE, BrowserSlot.SHUFFLE, BrowserSlot.DURATION -> {}
            BrowserSlot.SETTINGS -> {
                startActivity(Intent(this, SettingsActivity::class.java))
            }
            null -> {
                val preset = browserState.focusedPreset ?: return
                val indexInList = browserState.focusedPresetIndex ?: return
                lastUserPresetActionMs = System.currentTimeMillis()
                if (browsingCinematicAmbientPresetsFor(browserState.vibeIndex, browserState.shuffleModeIndex)) {
                    val ambient = ensureAmbientRenderer()
                    val ids = ambient.getPresetIds()
                    val jump = ids.indexOfFirst { it == preset.id }.takeIf { it >= 0 } ?: indexInList
                    ambient.jumpToPreset(jump)
                } else {
                    val pm = pmRenderer()
                    if (pm != null) {
                        // Resolve by stable id against the loaded playlist at
                        // execution time (O(1)); fall back to list index.
                        val resolved = pm.playlistIndexOfId(preset.id)
                        if (resolved >= 0) {
                            pm.jumpToPreset(resolved)
                        } else if (browserState.vibeIndex == FAVORITES_VIBE_INDEX) {
                            // Mirror copy not in the playlist yet: reload after
                            // the mirror write, targeting the id on the GL
                            // thread (never scan the playlist on the main thread).
                            syncFavoritesDir {
                                pm.setMoodWithSettings(
                                    MoodPresetManager.Mood.FAVORITES,
                                    currentVibeSettings(),
                                    preset.id,
                                )
                            }
                        } else {
                            pm.jumpToPreset(indexInList)
                        }
                    }
                }
                SpinLog.i(TAG, "Play preset: ${preset.name}")
            }
        }
    }

    // --- Doorbell overlay (Issue 7) ---

    /**
     * Start/stop [HaEventBus] based on opt-in prefs + HA readiness.
     * When not armed: no websocket is opened (zero-config playback unchanged).
     */
    private fun syncDoorbellBus() {
        val armed = doorbellPrefs.isFeatureArmed(haPrefs.isReady)
        if (!armed) {
            val wasRunning = haEventBus != null
            haEventBus?.stop()
            haEventBus = null
            // Only reset overlay when tearing down a live bus (avoid clobbering
            // mid-animation on a no-op re-sync while feature is off).
            if (wasRunning && ::doorbellCoordinator.isInitialized) {
                doorbellCoordinator.reset()
            }
            if (wasRunning) SpinLog.i(TAG, "doorbell bus stopped (not armed)")
            return
        }
        val bus = haEventBus ?: HaEventBus(
            onDoorbell = { event ->
                // Post to main so Compose/coordinator timing stays on UI thread.
                runOnUiThread {
                    doorbellCoordinator.onDoorbellEvent(
                        event = event,
                        title = doorbellPrefs.announcementTitle,
                        cameraEntity = doorbellPrefs.cameraEntity,
                    )
                }
            },
            watchedEntities = { doorbellPrefs.watchedEntitySet() },
        ).also { haEventBus = it }
        bus.start(haPrefs.baseUrl, haPrefs.token)
        SpinLog.i(TAG, "doorbell bus started entities=${doorbellPrefs.watchedEntitySet().size}")
    }

    // --- Multiroom (HA-mediated speaker group + queue) ---

    /**
     * Build (or reuse) the HA backend from the current prefs. Returns null when
     * the user hasn't opted in / supplied URL+token, so multiroom stays fully
     * dormant for zero-config installs. Rebuilds when the URL/token change.
     */
    private fun ensureBackend(): HaMediatedBackend? {
        if (!haPrefs.isReady) {
            haBackend = null
            haConfigSig = ""
            return null
        }
        // deviceName is part of the signature: the backend matches the MA player
        // by name, so a player rename must rebuild the backend too.
        val sig = "${haPrefs.baseUrl}|${haPrefs.token}|$deviceName"
        val existing = haBackend
        if (existing != null && sig == haConfigSig) return existing

        val client = HaClient(haPrefs.baseUrl, haPrefs.token)
        val backend = HaMediatedBackend(client, deviceName)
        haBackend = backend
        haConfigSig = sig
        // Mirror the backend's canonical player list into Compose state.
        // Cancel the previous backend's collector first — each URL/token change
        // otherwise stacked another permanently-hot collect on the dead backend.
        playersCollectJob?.cancel()
        playersCollectJob = lifecycleScope.launch {
            backend.players.collect { multiroomPlayers = it }
        }
        return backend
    }

    private fun openMultiroom() {
        // Opening multiroom supersedes other left-side panels (mutually exclusive).
        if (vibeBrowserVisible) closeVibeBrowser()
        if (photosMenuVisible) closePhotosMenu()
        if (ambientMenuVisible) closeAmbientMenu()
        multiroomConfigured = haPrefs.isReady
        multiroomTab = 0
        multiroomFocusedRow = 0
        multiroomVisible = true
        showExitHint = false
        val backend = ensureBackend()
        if (backend != null) {
            lifecycleScope.launch { backend.refresh() }
        }
        SpinLog.i(TAG, "Multiroom panel opened (configured=$multiroomConfigured)")
    }

    private fun closeMultiroom() {
        multiroomVisible = false
        showExitHint = false
        lastBackPressTime = 0L
        SpinLog.i(TAG, "Multiroom panel closed")
    }

    private fun switchMultiroomTab(tab: Int) {
        if (tab == multiroomTab) return
        multiroomTab = tab
        multiroomFocusedRow = 0
        if (tab == 1) loadQueue()
    }

    /** Fetch the active queue for this TV (or the playing/first player). */
    private fun loadQueue() {
        val backend = haBackend ?: return
        val entity = backend.selfEntityId.value
            ?: multiroomPlayers.firstOrNull { it.isPlaying }?.entityId
            ?: multiroomPlayers.firstOrNull()?.entityId
            ?: return
        queueLoading = true
        lifecycleScope.launch {
            queueSnapshot = backend.getQueue(entity)
            queueLoading = false
        }
    }

    private fun toggleGroupMembership(index: Int) {
        val player = multiroomPlayers.getOrNull(index) ?: return
        val backend = haBackend ?: return
        val self = backend.selfEntityId.value
        lifecycleScope.launch {
            if (player.isInGroup) {
                backend.unjoin(player.entityId)
            } else if (self != null) {
                backend.join(self, listOf(player.entityId))
            } else {
                SpinLog.w(TAG, "Cannot join ${player.entityId}: this TV's entity not resolved")
            }
        }
    }

    private fun adjustPlayerVolume(index: Int, delta: Float) {
        val player = multiroomPlayers.getOrNull(index) ?: return
        val backend = haBackend ?: return
        val nv = (player.volume + delta).coerceIn(0f, 1f)
        lifecycleScope.launch { backend.setGroupVolume(player.entityId, nv) }
    }

    private fun multiroomMaxRow(): Int =
        if (multiroomTab == 0) multiroomPlayers.size
        else (queueSnapshot?.items?.size ?: 0)

    private fun handleMultiroomKey(keyCode: Int): Boolean {
        return when (keyCode) {
            KeyEvent.KEYCODE_MENU, KeyEvent.KEYCODE_BACK -> {
                closeMultiroom(); true
            }
            KeyEvent.KEYCODE_DPAD_UP -> {
                if (multiroomFocusedRow > 0) multiroomFocusedRow--
                true
            }
            KeyEvent.KEYCODE_DPAD_DOWN -> {
                if (multiroomFocusedRow < multiroomMaxRow()) multiroomFocusedRow++
                true
            }
            KeyEvent.KEYCODE_DPAD_LEFT -> {
                if (multiroomFocusedRow == 0) switchMultiroomTab(0)
                else if (multiroomTab == 0) adjustPlayerVolume(multiroomFocusedRow - 1, -0.05f)
                true
            }
            KeyEvent.KEYCODE_DPAD_RIGHT -> {
                if (multiroomFocusedRow == 0) switchMultiroomTab(1)
                else if (multiroomTab == 0) adjustPlayerVolume(multiroomFocusedRow - 1, +0.05f)
                true
            }
            KeyEvent.KEYCODE_DPAD_CENTER, KeyEvent.KEYCODE_ENTER -> {
                if (multiroomFocusedRow == 0) {
                    switchMultiroomTab(if (multiroomTab == 0) 1 else 0)
                } else if (multiroomTab == 0) {
                    toggleGroupMembership(multiroomFocusedRow - 1)
                }
                // Queue rows are view-only: MA exposes no play-queue-index
                // service over HA REST, so CENTER on a track is a no-op for now.
                true
            }
            else -> false
        }
    }

    private fun cycleMood(forward: Boolean) {
        // Mood cycling is only supported by ProjectM renderer, and disabled when shuffle=ALL
        if (browserState.shuffleModeIndex == ShuffleMode.ALL.ordinal) return
        // Persisted DisplayMode.AMBIENT keeps projectM paused — its queueEvent'd
        // mood switch would never execute. Vibe-driven cinematic still cycles
        // so the user can leave Ambient into other projectM vibes.
        if (displayMode == com.sendspin.tv.display.DisplayMode.AMBIENT) return
        val pm = pmRenderer() ?: return
        lastUserPresetActionMs = System.currentTimeMillis()
        // One directory load for mood + shuffle settings.
        val mood = pm.cycleMood(forward, currentVibeSettings())
        moodName = mood
        moodDirName = pm.currentMood.dirName
        val vibeIdx = MoodPresetManager.Mood.entries
            .indexOfFirst { it.displayName == mood }
            .coerceAtLeast(0)
        val next = browserState.withVibeChanged(vibeIdx, vibeNames.size)
        browserState = next
        applyCinematicEngine(refreshOverlay = false)
        if (vibeBrowserVisible) reconcileBrowserList(next.structuralRevision)
        updatePresetState(presetRenderer().currentPreset)
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        // Headless/CI re-activation of a running instance: persisting the mode
        // fires the prefs listener, which applies it.
        consumeDisplayModeExtra(intent)
        consumeCalibrationExtra(intent)
    }

    override fun onResume() {
        super.onResume()
        activityResumed = true
        // Resume ONLY the on-screen GL surface (projectM vs ambient shader).
        syncRendererLifecycles()
        // Prefs may have changed in Settings while we were paused.
        syncDoorbellBus()
        // The service rebuilds its SendspinClient when the player is renamed
        // (Settings). If our reference went stale while we were paused, adopt
        // the new instance and re-wire the PCM/stream callbacks onto it.
        playbackService?.let { svc ->
            if (client !== svc.client) {
                SpinLog.i(TAG, "Service client instance changed (rename) — re-wiring callbacks")
                client = svc.client
                wireClientCallbacks()
            }
        }
        // Keep the screen on for the whole resumed activity (including idle
        // "Searching for Music Assistant"). Cleared in onPause so DreamService
        // can still run when we are not in front.
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        // Re-claim D-pad focus for the root key-handler Box. requestFocus on a
        // not-yet-attached FocusRequester throws — post it and swallow the
        // (first-launch) race with initial composition, whose own
        // LaunchedEffect(Unit) handles that case.
        window.decorView.post {
            runCatching { rootFocusRequester.requestFocus() }
        }
        if (::demoEngine.isInitialized &&
            synchronized(demoLock) { demoMachine.state == DemoStateMachine.State.PLAYING }
        ) {
            demoEngine.resume()
        }
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        // Losing window focus cancels any in-progress long-press favorite.
        if (!hasFocus && vibeBrowserVisible) cancelBrowserHold()
    }

    override fun onPause() {
        activityResumed = false
        if (vibeBrowserVisible) cancelBrowserHold()
        // Pause BOTH GL surfaces while backgrounded.
        syncRendererLifecycles()
        if (::demoEngine.isInitialized &&
            synchronized(demoLock) { demoMachine.state == DemoStateMachine.State.PLAYING }
        ) {
            demoEngine.pause()
        }
        window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        super.onPause()
    }

    override fun onDestroy() {
        // Drop every pending UI runnable (auto-hide, preset toast, exit hint,
        // hold-to-favorite) — they otherwise fire after destroy and briefly
        // retain the dead activity.
        autoHideHandler.removeCallbacksAndMessages(null)
        presetToastHandler.removeCallbacksAndMessages(null)
        // Detach our lambdas from the service-owned client BEFORE destroying
        // the renderer: the service keeps streaming after we're gone, and the
        // playback PCM tap must not reach a destroyed GL renderer.
        unwireClientCallbacks()
        if (::demoEngine.isInitialized) demoEngine.stop()
        if (serviceBound) {
            unbindService(serviceConnection)
            serviceBound = false
        }
        // Deliberately DO NOT stopService here: the TV must remain a Music
        // Assistant speaker target even when the visualizer activity is gone
        // (audit P0-1). PlaybackService is a foreground media service and is
        // torn down by the system / BootReceiver policy, not by us.
        renderer.destroy()
        ambientRenderer?.destroy()
        fluidRenderer?.destroy()
        vizPrefs.unregisterListener(vizPrefsListener)
        doorbellPrefs.unregisterListener(doorbellPrefsListener)
        haPrefs.unregisterListener(haPrefsForDoorbellListener)
        haEventBus?.destroy()
        haEventBus = null
        if (::doorbellCoordinator.isInitialized) {
            doorbellCoordinator.reset()
        }
        super.onDestroy()
    }
}
