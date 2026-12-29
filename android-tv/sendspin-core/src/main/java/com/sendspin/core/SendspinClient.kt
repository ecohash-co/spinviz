package com.sendspin.core

import android.content.Context
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import android.net.wifi.WifiManager
import co.ecohash.sendspin.CoreLog
import co.ecohash.sendspin.noise.Base64Url
import co.ecohash.sendspin.noise.NoiseConstants
import co.ecohash.sendspin.noise.NoiseHandshakeJson
import co.ecohash.sendspin.noise.NoiseKKpsk2
import co.ecohash.sendspin.noise.NoiseTransport
import co.ecohash.sendspin.noise.X25519Identity
import co.ecohash.sendspin.protocol.CommandGating
import co.ecohash.sendspin.protocol.DualWire
import co.ecohash.sendspin.protocol.PlaybackFlags
import co.ecohash.sendspin.protocol.TransportAntiWedge
import co.ecohash.sendspin.state.ClientSyncState
import co.ecohash.sendspin.state.StaticDelay
import co.ecohash.sendspin.state.UnderrunStateMachine
import co.ecohash.sendspin.sync.TimeSample
import co.ecohash.sendspin.sync.TimeSyncManager
import com.sendspin.logging.SpinLog
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okio.ByteString
import org.json.JSONObject
import java.net.ServerSocket
import java.net.Socket
import java.security.MessageDigest
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference
import java.util.concurrent.locks.ReentrantLock

// NOTE (Wave 4): the pure I-5 underrun→error state machine moved to the
// shared core as co.ecohash.sendspin.state.UnderrunStateMachine (one canonical
// implementation for both Kotlin clients). This client constructs it with
// armedOnReset = true — AudioPlayer only raises onUnderrun during active
// playout, so the startup guard lives upstream of the machine. The coroutine
// hysteresis delay + the actual client/state emit / mute toggle stay here.

/**
 * Minimal Sendspin client stub for Android TV.
 *
 * Responsibilities (to be filled in):
 * - Advertise via mDNS as a Sendspin player/controller
 * - Accept WebSocket connection on /sendspin
 * - Perform client/hello handshake and time sync
 * - Receive stream/start + audio frames
 *
 * This stub focuses on handshake plumbing; audio decode/visualizer hooks are added later.
 */
class SendspinClient(
    private val context: Context,
    private val deviceName: String,
    // Client listener port. Spec/MA manual-IP default is 8928; falls back to
    // LEGACY_PORT (8927) if 8928 is already bound locally.
    private val port: Int = DEFAULT_PORT,
    private val qualityPreference: SendspinProtocol.QualityPreference = SendspinProtocol.QualityPreference.AUTO,
    private val softwareVersion: String = "1.0"
) {

    enum class ConnectionState { STOPPED, ADVERTISING, CONNECTING, CONNECTED, PLAYING, ERROR }

    data class Status(
        val state: ConnectionState = ConnectionState.STOPPED,
        val lastError: String? = null,
        val serverId: String? = null,
        val serverRoles: List<String> = emptyList(),
        val host: String? = null
    )

    data class MetadataState(
        val title: String? = null,
        val artist: String? = null,
        val album: String? = null,
        val artworkUrl: String? = null,
        val progressMs: Long = 0,
        val durationMs: Long = 0,
        val isPlaying: Boolean = false
    )

    data class Diagnostics(
        val codec: String = "unknown",
        val sampleRate: Int = 0,
        val channels: Int = 0,
        val offsetUs: Long = 0,
        val rttUs: Long = 0,
        val lastPcmBytes: Int = 0,
        val amplitude: Int = 0,
        val droppedLate: Int = 0,
        val synchronized: Boolean = false,
        val driftPpm: Double = 0.0,
        val offsetStddevUs: Long = 0,
        val chunksPlayed: Long = 0,
        val chunksDropped: Long = 0,
        val chunksDroppedBackpressure: Long = 0
    )

    private val scope = CoroutineScope(Dispatchers.IO)
    private val _status = MutableStateFlow(Status())
    val status: StateFlow<Status> = _status
    private val _diagnostics = MutableStateFlow(Diagnostics())
    val diagnostics: StateFlow<Diagnostics> = _diagnostics
    private val _metadata = MutableStateFlow(MetadataState())
    val metadata: StateFlow<MetadataState> = _metadata
    private val _controllerState = MutableStateFlow(SendspinProtocol.ControllerInfo())
    val controllerState: StateFlow<SendspinProtocol.ControllerInfo> = _controllerState

    // Binary artwork@v1 (album channel). Raw JPEG bytes, or null when cleared
    // (empty image / stream/end / stopped stream) / no art yet. Replaces the
    // HTTP artwork_url fetch: once artwork@v1 is negotiated MA sends no
    // artwork_url, only binary announce/part frames (reassembled by
    // [artworkAssembler]).
    private val _artwork = MutableStateFlow<ByteArray?>(null)
    val artwork: StateFlow<ByteArray?> = _artwork

    // Spec 1.0.0-rc2 artwork@v1 announce/part reassembly. Only album channel 0
    // drives the now-playing card / MediaSession art today; all four channels
    // are assembled so the shared transfer state stays spec-correct.
    private val artworkAssembler = ArtworkAssembler(
        onArtwork = { channel, data ->
            if (channel == 0) {
                _artwork.value = if (data.isEmpty()) null else data
            }
        },
        log = { line -> SpinLog.i(TAG, "artwork@v1 $line") },
        serverToLocalUs = { serverTsUs ->
            // Spec: translate with the current best estimate, no waiting for
            // convergence. Before any sync sample the offset is meaningless
            // (server µs vs monotonic µs), so treat the image as due now.
            val hasEstimate = timeSync.isSynchronized.value || timeSync.offsetUs.value != 0L
            if (hasEstimate) timeSync.serverToLocalTime(serverTsUs) else Long.MIN_VALUE
        },
    )

    // Latest server-computed visualizer@v1 frame (beat/spectrum/loudness/etc).
    // The renderer merges this with local FFT (server data wins when present).
    private val _visualizerFrame = MutableStateFlow<SendspinProtocol.VisualizerFrame?>(null)
    val visualizerFrame: StateFlow<SendspinProtocol.VisualizerFrame?> = _visualizerFrame

    // Active WebSocket for sending commands (outbound or bridge) - thread-safe via AtomicReference
    private val activeWebSocket = AtomicReference<WebSocket?>(null)
    
    // Lock to guard clearConnection() operations for atomic cleanup
    private val clearConnectionLock = ReentrantLock()

    // Handshake bookkeeping for whichever socket owns the active slot: who it
    // is (inbound/outbound + peer), when its client/hello went out, and whether
    // server/hello has come back. Drives the server/hello deadline
    // ([HelloDeadline]) and the inbound-503 diagnostic line. A socket that
    // opened but never got server/hello held the slot forever in the
    // 2026-10-18 kitchen incident (MA restart → "connecting" until force-stop).
    private class SlotInfo(
        val ws: WebSocket,
        val direction: String,
        val peer: String,
        val sinceMs: Long
    ) {
        @Volatile var helloReceived: Boolean = false
    }
    @Volatile private var slotInfo: SlotInfo? = null
    @Volatile private var helloDeadlineJob: kotlinx.coroutines.Job? = null

    // ---- Noise_KKpsk2 handshake state (one connection at a time) ----------
    // The TV is always the Noise RESPONDER; the server (aiosendspin) is the
    // initiator even when it dialed us. Every socket starts in NONE and only
    // reaches TRANSPORT through a completed handshake. LEGACY exists solely for
    // a peer that answered client/init with a combined `server/hello`
    // (pre-7.0 / non-spec server) — never as a recovery from a failed
    // handshake: a Noise auth failure closes the socket instead.
    private enum class HandshakeKind { NONE, SENT_INIT, TRANSPORT, LEGACY }
    @Volatile private var handshakeKind = HandshakeKind.NONE
    /** Exact client/init text frame we sent — the first half of the Noise prologue. */
    @Volatile private var sentInitJson: String? = null
    /** Exact server/init text frame received — the second half of the prologue. */
    @Volatile private var rawServerInit: String? = null
    @Volatile private var noiseSession: NoiseKKpsk2? = null
    @Volatile private var noiseTransport: NoiseTransport? = null
    @Volatile private var handshakeServerId: String? = null
    @Volatile private var encryptedHelloSent = false
    /** Serializes outbound writes against handshake-state transitions. */
    private val outboundLock = Any()
    // Persistent X25519 identity → the encrypted path's client identity.
    private val noiseIdentity = NoiseIdentityStore.load(context)

    // Networking
    private val httpClient = OkHttpClient.Builder()
        .pingInterval(30, TimeUnit.SECONDS)
        .readTimeout(0, TimeUnit.MILLISECONDS)
        .build()
    private var webSocket: WebSocket? = null
    private var serverSocket: ServerSocket? = null
    // Actual listener port (8928, or the 8927 fallback). mDNS advertises this.
    @Volatile private var boundPort: Int = -1
    private var serverThread: Thread? = null
    private var nsdManager: NsdManager? = null
    private var registrationListener: NsdManager.RegistrationListener? = null
    private var timeSyncThread: Thread? = null
    private var multicastLock: WifiManager.MulticastLock? = null

    // Persisted core prefs (static delay survives restarts, I-6; client id).
    private val corePrefs = context.applicationContext
        .getSharedPreferences(CORE_PREFS, Context.MODE_PRIVATE)
    // Stable client id: adopt-persisted → random-UUID-mint (SendspinClientId).
    // Deliberately NOT derived from ANDROID_ID or any hardware identifier —
    // the Play listing declares "No data collected".
    private val clientId: String = SendspinClientId.resolve(context)
    // Server-calibrated fixed output delay (server/command set_output_delay / output_delay_ms; legacy set_static_delay tolerated).
    // Loaded from prefs so it's re-advertised in the initial client/state and
    // re-applied to the AudioPlayer scheduler on every stream/start.
    // spec #176 ("Clamp out-of-range output_delay_ms"): clamp on load, not just on
    // receipt. A value persisted by an older build (or written out-of-band) would
    // otherwise be re-advertised verbatim in the initial client/state, and the live
    // server validates the same 0-5000 range by RAISING, not clamping
    // (aiosendspin 9.1.1 models/player.py:112) — a rejected client/state, not a
    // clamped one. In-range values are unaffected, so the pinned snapshot bytes
    // do not move.
    @Volatile private var staticDelayMs: Int =
        StaticDelay.clamp(corePrefs.getInt(PREF_STATIC_DELAY_MS, 0))
    // Canonical Kalman clock filter from the shared core (Wave 4). The local
    // com.sendspin.core.TimeSyncManager was retired in its favor.
    private val timeSync = TimeSyncManager()
    // Cold-start clock survival (the companion app 2026-08-05 diagnosis): without this,
    // a restart re-learns from nothing and the next stream starts in immediate
    // mode ~1+ s off group peers. Boot-id + suspend accounting in the store.
    private val clockSnapshotStore = ClockSnapshotStore(context)

    init {
        // Route shared-core logs through SpinLog (idempotent; last writer wins).
        CoreLog.sink = { level, tag, message ->
            when (level) {
                CoreLog.Level.DEBUG -> SpinLog.d(tag, message)
                CoreLog.Level.INFO -> SpinLog.i(tag, message)
                CoreLog.Level.WARN -> SpinLog.w(tag, message)
            }
        }
        // Restore a same-boot snapshot before any stream starts.
        clockSnapshotStore.load()?.let { restorable ->
            val ok = timeSync.restore(restorable.snapshot, restorable.monotonicFrozenUs)
            SpinLog.i(TAG, "Clock snapshot restore ${if (ok) "applied" else "rejected"} " +
                    "(frozen=${restorable.monotonicFrozenUs / 1000}ms)")
        }
    }
    private var audioPlayer: AudioPlayer? = null

    /** Debug-only latency calibration: platform AudioTrack output-latency estimate (ms). */
    fun audioOutputLatencyMs(): Double = audioPlayer?.outputLatencyMs() ?: Double.NaN
    private var currentFormat: SendspinProtocol.Message.StreamStart? = null
    private var decoder: com.sendspin.core.decoder.AudioDecoder? = null

    // ---- Decode worker (Wave 5 iteration #3) ----
    // FLAC decode (MediaCodec, synchronous) is far too slow to run inline on
    // the WS reader thread: at 96 kHz the reader must also drain ~180 msg/s of
    // visualizer frames, and any decode backlog stalls the whole socket. The
    // server's per-role send queue then overflows ("Role queue full for
    // visualizer (4096/4096), client too slow") and it disconnects us mid-track
    // every ~15-20 s. The reader now only parses and hands audio frames to this
    // bounded queue; a single dedicated worker does decode + enqueue, which
    // also preserves frame order. Drop-oldest on overflow (player backpressure
    // semantics — the freshest audio is the most valuable).
    private val decodeQueue =
        java.util.concurrent.ArrayBlockingQueue<SendspinProtocol.AudioFrame>(DECODE_QUEUE_CAPACITY)
    @Volatile private var decodeWorker: Thread? = null
    @Volatile private var decodeDropped = 0L

    // Reader-side binary-frame stats. Logging every frame (~200 lines/s at
    // 96 kHz + visualizer) was itself a measurable reader-thread cost — keep a
    // counter and log a throttled summary instead.
    private var binaryFrameLogCount = 0L

    // Optional sink for visualizer, tapped at DECODE time. Leads the speakers
    // by the AudioTrack occupancy. Kept for backward compatibility.
    var onPcmFrame: ((ByteArray) -> Unit)? = null

    // Preferred visualizer sink: tapped at PLAYBACK time (from AudioPlayer as
    // each chunk is written to the AudioTrack), so FFT/beat line up with what's
    // actually coming out of the speakers. The UI agent wires this in place of
    // onPcmFrame for the renderer.
    var onPcmPlayback: ((ByteArray) -> Unit)? = null

    // Invoked on stream/start with the negotiated (sampleRate, channels) so the
    // FFT analyzer can be reconfigured — MA may pick 44.1/48/96 kHz per track.
    var onStreamStart: ((sampleRate: Int, channels: Int) -> Unit)? = null

    // Invoked on stream/end. Demo Mode uses this to clear serverStreamActive
    // (a stream ending must NOT auto-restart the demo).
    var onStreamEnd: (() -> Unit)? = null

    // Local PCM duck multiplier (Issue 7 doorbell). Multiplies the logical
    // player volume on this device only — does NOT send a volume command to MA,
    // so multiroom peers keep full volume. 1.0 = no duck.
    @Volatile private var localDuckFactor: Float = 1.0f

    // Last player volume/mute we echoed to the server. Seeded to the hello
    // defaults; updated when a server/command volume/mute arrives so the
    // incremental client/state echoes carry the correct paired value.
    @Volatile private var playerVolume: Int = 100
    @Volatile private var playerMuted: Boolean = false

    // Bumped on stream/start to request a short burst of fast time-sync sends
    // (re-sync), matching the reference client which re-syncs on start.
    @Volatile private var resyncBurst: Int = 0

    // Reconnect/backoff state for the configured-host (outbound) path.
    @Volatile private var configuredHost: String? = null
    @Volatile private var configuredPort: Int = SERVER_DEFAULT_PORT
    @Volatile private var reconnectAttempt: Int = 0
    @Volatile private var stopped: Boolean = false

    // --- Anti-wedge transport (Invariant I-1, ported from tvOS
    // ConnectionModel.performTransport) --------------------------------------
    // The transport command currently in flight and not yet reconciled by a
    // real server event (server/state, group/update, stream/start, stream/end).
    // While non-null, further transport toggles are dropped (debounce) so a
    // HA/remote double-press or a redundant MediaSession callback can't send a
    // duplicate play to an already-playing queue and trip MA's unrecoverable
    // stream-restart wedge (#5259/#5771).
    @Volatile private var pendingTransportCommand: String? = null
    private var pendingClearJob: kotlinx.coroutines.Job? = null

    // --- I-5 underrun → client/state{error}+mute state machine ---------------
    // The last operational sync state we reported to the server. A buffer
    // underrun (AudioPlayer.onUnderrun) drives this to ERROR + mutes output and
    // emits client/state{error}; recovery (AudioPlayer.onRecovered) drives it
    // back to SYNCHRONIZED + unmutes, but only after a hysteresis window with no
    // fresh underrun — so a flapping buffer doesn't spam the server or the
    // speaker with error/synchronized churn. Shared machine (Wave 4); armed on
    // reset because AudioPlayer only signals underrun during active playout.
    private val syncStateMachine = UnderrunStateMachine(armedOnReset = true)
    private var underrunRecoveryJob: kotlinx.coroutines.Job? = null
    private val syncStateLock = Any()
    // Spec rc2 `available`: "available: false" means the client is in use by an
    // external system (server stops playback + does not auto-rejoin). It is NOT
    // the underrun/sync state — a buffer underrun stays available:true and only
    // mutes/drops/rebuffers locally. Defaults true; flipped false only when the
    // app genuinely yields playback (external source / demo). No such path exists
    // in this client today, so every state it emits carries available:true.
    @Volatile private var available: Boolean = true
    // Small ring of recent commands (for the stall-watchdog diagnostic line).
    private val commandHistory = ArrayDeque<String>()
    // Monotonic count of received audio frames; the stall-watchdog watches it.
    private val audioFrameCount = java.util.concurrent.atomic.AtomicLong(0)
    @Volatile private var stallWatchdogJob: kotlinx.coroutines.Job? = null

    /**
     * Wall-clock ms of the last audio frame we received from the server.
     * This is the authoritative "is music playing" signal — MA only
     * refreshes `server/state` on track change, so `metadata.isPlaying`
     * can be stale for minutes while audio is clearly flowing. Used by
     * PlaybackService to keep the MediaSession's PlaybackState honest.
     */
    @Volatile
    var lastAudioFrameMs: Long = 0L
        private set

    /** True if we've received an audio frame within [windowMs]. */
    fun isReceivingAudio(windowMs: Long = 3_000L): Boolean {
        val last = lastAudioFrameMs
        return last > 0L && (System.currentTimeMillis() - last) < windowMs
    }

    fun start() {
        stopped = false
        _status.value = _status.value.copy(state = ConnectionState.ADVERTISING)
        acquireMulticastLock()
        // Server-initiated only (spec connection.md: clients MUST use exactly one
        // discovery method at a time and MUST NOT dial while advertising
        // `_sendspin._tcp`). Advertise + accept MA's inbound dial. Outbound dial
        // exists only for the compile-time dev override (BuildConfig.SENDSPIN_HOST,
        // which calls connectToHost() and skips mDNS advertising — see
        // startForOutboundOverride()).
        startWebSocketServer()
        startMdns()
    }

    /**
     * Dev-only: dial a fixed host instead of advertising. Used for the compile-time
     * BuildConfig.SENDSPIN_HOST override. Per spec a client must not browse/dial
     * `_sendspin-server._tcp` while advertising `_sendspin._tcp`, so this starts the
     * outbound socket without registering mDNS.
     */
    fun startForOutboundOverride(host: String, port: Int = SERVER_DEFAULT_PORT) {
        stopped = false
        _status.value = _status.value.copy(state = ConnectionState.CONNECTING, host = host)
        acquireMulticastLock()
        connectToHost(host, port)
    }

    fun stop() {
        stopped = true
        helloDeadlineJob?.cancel()
        helloDeadlineJob = null
        slotInfo = null
        // Tell the server we're leaving on purpose so it stops re-dialing /
        // retrying a player that deliberately shut down.
        try {
            sendJson(activeWebSocket.get(), SendspinProtocol.buildClientGoodbye("shutdown"))
        } catch (e: Exception) {
            SpinLog.w(TAG, "Failed to send client/goodbye: ${e.message}")
        }
        webSocket?.close(1000, "client stop")
        webSocket = null
        activeWebSocket.get()?.close(1000, "client stop")
        activeWebSocket.set(null)
        stopWebSocketServer()
        stopMdns()
        stopTimeSync()
        decodeWorker?.interrupt()
        decodeWorker = null
        decodeQueue.clear()
        artworkAssembler.reset()
        _status.value = Status(state = ConnectionState.STOPPED)
        decoder?.release()
        decoder = null
        audioPlayer?.stop()
        audioPlayer = null
        releaseMulticastLock()
    }

    /**
     * Clear active connection state so a new connection can be accepted.
     * Called when the current WebSocket dies (onFailure, onClosed, loop exit).
     * Uses ReentrantLock to ensure atomic cleanup across thread boundaries.
     */
    private fun clearConnection() {
        clearConnectionLock.lock()
        try {
            SpinLog.i(TAG, "clearConnection: clearing active WebSocket")
            activeWebSocket.set(null)
            // Handshake deadline is per-connection — a dead socket must not
            // leave a timer that could fire against the next one.
            helloDeadlineJob?.cancel()
            helloDeadlineJob = null
            slotInfo = null
            // Noise handshake state is per-connection too: a dead socket must
            // not leave a half-finished session or a stale timeout behind.
            synchronized(outboundLock) { resetHandshakeStateLocked() }
            webSocket = null
            stopTimeSync()
            decodeQueue.clear()
            audioPlayer?.stop()
            decoder?.release()
            decoder = null
            currentFormat = null
            _metadata.value = MetadataState()
            // Anti-wedge state is per-connection — clear it so a reconnect
            // starts with a fresh gate and no stale watchdog.
            stallWatchdogJob?.cancel()
            stallWatchdogJob = null
            // I-5 sync-state is per-connection — reset the machine so a reconnect
            // starts SYNCHRONIZED without a stale recovery job pending.
            synchronized(syncStateLock) {
                underrunRecoveryJob?.cancel()
                underrunRecoveryJob = null
                syncStateMachine.reset()
            }
            // Drop artwork/visualizer state so a reconnect doesn't show stale art.
            artworkAssembler.reset()
            _artwork.value = null
            _visualizerFrame.value = null
            reconcilePending()
        } finally {
            clearConnectionLock.unlock()
        }
    }

    /**
     * Single entry point for every outbound command (D-pad, on-screen buttons,
     * media keys, MediaSession callbacks all route here). Transport toggles
     * (play/pause/stop) go through [performTransport] — the anti-wedge choke
     * point. next/previous/volume/mute pass straight to [rawSend]: they don't
     * cause the redundant-`play` restart storm and MA handles rapid skips fine.
     */
    /**
     * Temporary local PCM duck (0.0–1.0). Multiplies logical player volume on
     * **this device only** — does not change Music Assistant group volume.
     * Used by the doorbell overlay (Issue 7). Call with 1.0f to restore.
     */
    fun setLocalDuckFactor(factor: Float) {
        localDuckFactor = factor.coerceIn(0f, 1f)
        applyOutputVolume()
        SpinLog.i(TAG, "localDuckFactor=$localDuckFactor")
    }

    fun clearLocalDuck() = setLocalDuckFactor(1.0f)

    /** Effective linear gain: mute → 0; else (playerVolume/100) * localDuckFactor. */
    private fun applyOutputVolume() {
        val base = if (playerMuted) 0f else playerVolume / 100f
        audioPlayer?.setVolume(base * localDuckFactor)
    }

    fun sendCommand(command: String, volume: Int? = null, mute: Boolean? = null) {
        // Capability gate (Invariant I-4): never put a command on the wire the
        // controller hasn't advertised in server/state.controller.supported_commands.
        // This is the choke point that keeps an un-advertised `seek` (which
        // aiosendspin < 6.1.0 hard-rejects and disconnects on) off the wire, and
        // the mechanism that lights seek up automatically once MA advertises it.
        if (!isCommandSupported(command, _controllerState.value.supportedCommands)) {
            SpinLog.i(TAG, "sendCommand($command) dropped — not in controller " +
                "supported_commands=${_controllerState.value.supportedCommands} (I-4 gate)")
            return
        }
        when (command.lowercase()) {
            "play", "pause", "stop" -> performTransport(command.lowercase())
            else -> rawSend(command, volume, mute)
        }
    }

    /** Actually put a command on the wire, bypassing the anti-wedge gate. */
    private fun rawSend(command: String, volume: Int? = null, mute: Boolean? = null) {
        val ws = activeWebSocket.get()
        val wsType = when (ws) {
            is BridgeWebSocket -> "bridge(inbound)"
            null -> "null"
            else -> "okhttp(outbound)"
        }
        val msg = SendspinProtocol.buildClientCommand(command, volume, mute)
        if (ws == null) {
            SpinLog.w(TAG, "sendCommand($command) — no active WebSocket")
            return
        }
        SpinLog.i(TAG, "sendCommand($command) ws=$wsType")
        scope.launch {
            val sent = sendJson(ws, msg)
            SpinLog.i(TAG, "sendCommand($command) sent=$sent")
        }
    }

    /**
     * Anti-wedge choke point for transport toggles (Invariant I-1). Ported from
     * tvOS `ConnectionModel.performTransport`. Two guards:
     *  (a) never-send-redundant — drop `play` when already playing, `pause`
     *      when not playing, `stop` when already stopped, compared against the
     *      authoritative state ([MetadataState.isPlaying], which is
     *      `playback_speed>0`, plus the live audio-frame signal); and
     *  (b) debounce — while a toggle is in flight (not yet reconciled by the
     *      next server/state / group/update / stream event) drop further
     *      toggles, with a ~2s backstop expiry so the gate never sticks.
     * This is what stops a double-press from tripping MA's stream-restart wedge.
     */
    private fun performTransport(command: String) {
        if (activeWebSocket.get() == null) {
            SpinLog.w(TAG, "performTransport($command) — no active WebSocket")
            return
        }
        // `isPlaying` from metadata can be stale (MA only refreshes server/state
        // on track change), so treat a live audio frame as "playing" too.
        val playing = _metadata.value.isPlaying || isReceivingAudio()
        val hasTrack = _metadata.value.title != null
        if (isTransportRedundant(command, playing, hasTrack)) {
            val state = if (playing) "playing" else if (hasTrack) "paused" else "stopped"
            SpinLog.i(TAG, "transport $command ignored — already $state (anti-wedge)")
            return
        }
        val pending = pendingTransportCommand
        if (pending != null) {
            SpinLog.i(TAG, "transport $command ignored — $pending still pending (debounce)")
            return
        }
        recordCommand(command)
        SpinLog.i(TAG, "transport -> $command (playing=$playing hasTrack=$hasTrack)")
        setPending(command)
        rawSend(command)
    }

    /**
     * Optimistically mark [command] in flight and arm a backstop expiry so the
     * gate lifts even if the server never sends a reconciling event.
     */
    private fun setPending(command: String) {
        pendingTransportCommand = command
        pendingClearJob?.cancel()
        pendingClearJob = scope.launch {
            kotlinx.coroutines.delay(TRANSPORT_DEBOUNCE_MS)
            if (pendingTransportCommand == command) {
                pendingTransportCommand = null
                SpinLog.d(TAG, "transport debounce expired for $command (no reconciling event in ${TRANSPORT_DEBOUNCE_MS}ms)")
            }
        }
    }

    /** A real server event arrived — lift the transport debounce. */
    private fun reconcilePending() {
        if (pendingTransportCommand == null) return
        pendingTransportCommand = null
        pendingClearJob?.cancel()
        pendingClearJob = null
    }

    private fun recordCommand(command: String) {
        synchronized(commandHistory) {
            val stamp = System.currentTimeMillis() / 1000L
            commandHistory.addLast("$stamp:$command@${if (_metadata.value.isPlaying) "playing" else "paused"}")
            while (commandHistory.size > 12) commandHistory.removeFirst()
        }
    }

    /**
     * Arm the stall watchdog on stream/start: audio frames must follow. If none
     * arrive within [STALL_WATCHDOG_MS] the stream is wedged (MA's silent
     * audio-drop) — log loudly with recent command history and force-reconnect.
     */
    private fun startStallWatchdog() {
        stallWatchdogJob?.cancel()
        val baseline = audioFrameCount.get()
        stallWatchdogJob = scope.launch {
            kotlinx.coroutines.delay(STALL_WATCHDOG_MS)
            if (audioFrameCount.get() != baseline) return@launch // frames flowed — healthy
            val history = synchronized(commandHistory) {
                if (commandHistory.isEmpty()) "none" else commandHistory.joinToString(" | ")
            }
            SpinLog.e(TAG, "STALL WATCHDOG — streamStarted but 0 audio frames in ${STALL_WATCHDOG_MS}ms " +
                "(isPlaying=${_metadata.value.isPlaying}); recent commands=[$history]; auto-reconnecting")
            forceReconnect()
        }
    }

    /**
     * Recover from a wedged stream by closing the active WebSocket — the
     * control channel is still up (only the audio stream silently dropped), so
     * close() fires onClosed → clearConnection() + scheduleReconnect() and we
     * re-dial. If close() throws, drive the recovery path directly.
     */
    private fun forceReconnect() {
        val ws = activeWebSocket.get()
        if (ws == null) {
            scheduleReconnect()
            return
        }
        SpinLog.w(TAG, "forceReconnect: closing active WebSocket to recover from stall")
        try {
            ws.close(4001, "stall watchdog")
        } catch (e: Exception) {
            SpinLog.w(TAG, "forceReconnect close failed: ${e.message}")
            clearConnection()
            scheduleReconnect()
        }
    }

    private fun nowMs(): Long = System.nanoTime() / 1_000_000L

    /**
     * Arm the server/hello deadline for [ws] right after its client/hello went
     * out (both outbound onOpen and the inbound bridge). If server/hello hasn't
     * arrived within [HelloDeadline.HELLO_TIMEOUT_MS] and [ws] still owns the
     * active slot, drop it so the normal teardown + reconnect path frees the
     * slot. Why: protocol-level pings (OkHttp 30 s, answered by aiohttp itself)
     * keep a never-handshaken socket looking alive indefinitely — see the
     * 2026-10-18 kitchen incident note on [SlotInfo].
     */
    private fun armHelloDeadline(ws: WebSocket, direction: String, peer: String) {
        val info = SlotInfo(ws, direction, peer, nowMs())
        slotInfo = info
        helloDeadlineJob?.cancel()
        helloDeadlineJob = HelloDeadline.arm(
            scope,
            stillPending = {
                slotInfo === info &&
                    HelloDeadline.shouldDrop(ws, activeWebSocket.get(), info.helloReceived)
            }
        ) {
            SpinLog.w(TAG, "no server/hello within ${HelloDeadline.HELLO_TIMEOUT_MS}ms from $peer " +
                "($direction) — dropping connection")
            dropForHelloTimeout(ws, direction)
        }
    }

    /** server/hello arrived on [ws]: the handshake completed, disarm its deadline. */
    private fun markHelloReceived(ws: WebSocket) {
        val info = slotInfo ?: return
        if (info.ws !== ws) return
        info.helloReceived = true
        helloDeadlineJob?.cancel()
        helloDeadlineJob = null
    }

    /**
     * Close a socket whose handshake timed out. close() is the polite path
     * (OkHttp: sends a close frame, onClosed → teardown once echoed; bridge:
     * close frame + socket close, the reader loop exits → teardown). A peer
     * that ignored our hello may ignore the close too — OkHttp would then wait
     * 60 s for the echo — so after a short grace we cancel() hard, and as a
     * last resort drive teardown directly. Every step re-checks that [ws] is
     * still the active socket so a newer connection is never torn down.
     */
    private fun dropForHelloTimeout(ws: WebSocket, direction: String) {
        try {
            ws.close(HelloDeadline.CLOSE_CODE, HelloDeadline.CLOSE_REASON)
        } catch (e: Exception) {
            SpinLog.w(TAG, "hello-timeout close failed: ${e.message}")
        }
        scope.launch {
            kotlinx.coroutines.delay(HelloDeadline.CLOSE_GRACE_MS)
            if (activeWebSocket.get() !== ws) return@launch // normal teardown ran
            SpinLog.w(TAG, "hello-timeout close not completed in ${HelloDeadline.CLOSE_GRACE_MS}ms — " +
                "cancelling $direction socket")
            try { ws.cancel() } catch (_: Exception) {}
            kotlinx.coroutines.delay(HelloDeadline.CLOSE_GRACE_MS)
            if (activeWebSocket.get() !== ws) return@launch
            SpinLog.w(TAG, "hello-timeout: $direction socket still holds the slot after cancel — forcing teardown")
            clearConnection()
            _status.value = _status.value.copy(state = ConnectionState.ADVERTISING)
            scheduleReconnect()
        }
    }

    /**
     * Apply a server/command (player volume/mute) to the AudioTrack and echo the
     * resulting state back via an incremental client/state, as the server expects
     * (it reconciles player.volume / player.muted from the echo).
     */
    private fun handleServerCommand(ws: WebSocket, cmd: SendspinProtocol.Message.ServerCommand) {
        var changed = false
        if (DualWire.isSetDelay(cmd.command.lowercase())) {
            // I-6: apply + persist the server-calibrated fixed output delay,
            // push it into the live scheduler, and echo an incremental
            // client/state confirming the applied output_delay_ms.
            val d = StaticDelay.resolve(cmd.staticDelayMs, fallbackMs = staticDelayMs)
            if (d != staticDelayMs) {
                staticDelayMs = d
                corePrefs.edit().putInt(PREF_STATIC_DELAY_MS, d).apply()
            }
            audioPlayer?.setStaticDelayMs(staticDelayMs)
            SpinLog.i(TAG, "server/command ${cmd.command}: output_delay_ms=$staticDelayMs")
            scope.launch {
                sendJson(
                    ws,
                    SendspinProtocol.buildClientState(
                        volume = playerVolume,
                        muted = playerMuted,
                        outputDelayMs = staticDelayMs,
                        available = available
                    )
                )
            }
            return
        }
        when (cmd.command.lowercase()) {
            "volume" -> cmd.volume?.let { v ->
                val clamped = v.coerceIn(0, 100)
                if (clamped != playerVolume) { playerVolume = clamped; changed = true }
            }
            "mute" -> cmd.mute?.let { m ->
                if (m != playerMuted) { playerMuted = m; changed = true }
            }
            else -> {
                SpinLog.d(TAG, "server/command: unhandled command '${cmd.command}'")
                return
            }
        }
        // Apply to the live track (mute = gain 0), preserving local duck factor.
        applyOutputVolume()
        SpinLog.i(TAG, "server/command ${cmd.command}: volume=$playerVolume muted=$playerMuted (changed=$changed)")
        // Echo an incremental client/state. The player object must always carry
        // the current output_delay_ms (aiosendspin requires the field on every
        // player object; omitting it/or sending 0 resets server-calibrated delay).
        scope.launch {
            sendJson(
                ws,
                incrementalClientState(volume = playerVolume, muted = playerMuted, staticDelayMs = staticDelayMs)
            )
        }
    }

    /**
     * I-5: a buffer underrun was detected in the AudioPlayer. Immediately go to
     * client/state{error} + mute output so the underrun glitch/static isn't
     * heard, and cancel any in-flight recovery. Idempotent while already in
     * ERROR (only the first underrun emits — this is the hysteresis that stops
     * a rapid rebuffer loop from spamming state churn).
     */
    private fun onAudioUnderrun() {
        val emit = synchronized(syncStateLock) {
            underrunRecoveryJob?.cancel()
            underrunRecoveryJob = null
            syncStateMachine.onStarved()
        } ?: return  // already in error — idempotent (hysteresis, no spam)
        // Gate audio output during the underrun without clobbering retained
        // pcmVolume (recovery unmutes to volume × duck).
        audioPlayer?.setUnderrunMute(true)
        SpinLog.w(TAG, "I-5: underrun → local mute/rebuffer (available stays true; no client/state{error})")
        emitSyncState(emit)
    }

    /**
     * I-5: playback resumed after a rebuffer. Schedule a return to
     * client/state{synchronized} + unmute, but only after a stable window
     * ([UNDERRUN_RECOVERY_HYSTERESIS_MS]) with no fresh underrun — hysteresis so
     * a marginal buffer doesn't flap error/synchronized every few hundred ms.
     */
    private fun onAudioRecovered() {
        synchronized(syncStateLock) {
            if (!syncStateMachine.isError) return
            underrunRecoveryJob?.cancel()
            underrunRecoveryJob = scope.launch {
                kotlinx.coroutines.delay(UNDERRUN_RECOVERY_HYSTERESIS_MS)
                val emit = synchronized(syncStateLock) { syncStateMachine.onRecovered() }
                if (emit != null) {
                    // Restore output to the logical player volume/mute (+ any local duck).
                    audioPlayer?.setUnderrunMute(false)
                    applyOutputVolume()
                    SpinLog.i(TAG, "I-5: recovered → unmute (available stays true)")
                    emitSyncState(emit)
                }
            }
        }
    }

    /**
     * Emit an incremental client/state for a local I-5 underrun transition. The
     * spec dropped the old sync-error signal: `available` stays true and the
     * sync state is NOT wired onto the wire (player.state is deprecated and
     * aiosendspin flags it); the underrun is handled locally (mute + rebuffer).
     */
    private fun emitSyncState(@Suppress("UNUSED_PARAMETER") state: ClientSyncState) {
        val ws = activeWebSocket.get() ?: return
        scope.launch {
            sendJson(
                ws,
                incrementalClientState(
                    volume = playerVolume,
                    muted = playerMuted,
                    staticDelayMs = staticDelayMs,
                    syncState = state,
                    available = available
                )
            )
        }
    }

    /**
     * Connect to a known server host (manual override for development).
     */
    fun connectToHost(host: String, port: Int = SERVER_DEFAULT_PORT) {
        // Remember the target so scheduleReconnect() can re-dial after a drop.
        configuredHost = host
        configuredPort = port
        // Don't create a second connection if we already have one
        val existingWs = activeWebSocket.get()
        if (existingWs != null) {
            SpinLog.i(TAG, "connectToHost($host:$port) skipped — already connected via ${
                if (existingWs is BridgeWebSocket) "inbound" else "outbound"
            }")
            return
        }
        scope.launch {
            try {
                val url = "ws://$host:$port/sendspin"
                SpinLog.i(TAG, "connectToHost: connecting to $url")
                _status.value = _status.value.copy(state = ConnectionState.CONNECTING, host = host)
                val request = Request.Builder()
                    .url(url)
                    .build()
                val ws = httpClient.newWebSocket(request, listener)
                // CAS, not set(): an inbound connection (MA dials us) can claim
                // the slot between our null-check and here. The old set()
                // clobbered that claim, leaving TWO live sockets — the server
                // then streamed to one while we read the other (the post-drop
                // artwork-only zombie state). Loser closes itself.
                if (!activeWebSocket.compareAndSet(null, ws)) {
                    SpinLog.i(TAG, "connectToHost: lost race to inbound connection — closing outbound dial")
                    try { ws.close(1000, "duplicate connection") } catch (_: Exception) {}
                    return@launch
                }
                webSocket = ws
            } catch (e: Exception) {
                _status.value = _status.value.copy(state = ConnectionState.ERROR, lastError = e.message)
            }
        }
    }

    /**
     * Schedule a reconnect after an outbound drop. Configured-host path retries
     * with capped exponential backoff (1s → 30s); the mDNS path re-arms
     * discovery so a fresh SRV resolve re-dials. No-op once stop()ed.
     */
    private fun scheduleReconnect() {
        if (stopped) return
        val host = configuredHost
        if (host == null) {
            // Server-initiated only: we advertise `_sendspin._tcp` and MA dials us.
            // Nothing to re-dial; the listener is still up and accepts the next
            // inbound connection. (No client browsing/dialing while advertising.)
            SpinLog.i(TAG, "scheduleReconnect: server-initiated mode — waiting for MA inbound dial")
            return
        }
        val attempt = reconnectAttempt++
        val delayMs = minOf(RECONNECT_MAX_MS, RECONNECT_BASE_MS * (1L shl minOf(attempt, 5)))
        SpinLog.i(TAG, "scheduleReconnect: retry #$attempt to $host:$configuredPort in ${delayMs}ms")
        scope.launch {
            try {
                kotlinx.coroutines.delay(delayMs)
                if (stopped) return@launch
                if (activeWebSocket.get() == null) {
                    connectToHost(host, configuredPort)
                }
            } catch (e: Exception) {
                SpinLog.w(TAG, "scheduleReconnect launch failed: ${e.message}")
            }
        }
    }

    // ---- Noise_KKpsk2 handshake plumbing ----------------------------------

    /**
     * A peer answered `client/init` with a combined `server/hello` instead of
     * starting Noise — a genuinely legacy (pre-7.0 / non-spec) server. This is
     * the ONLY downgrade signal, and it is never set from a handshake failure:
     * a started Noise handshake that fails closes the socket and stays
     * encrypted. Not persisted — each new process re-probes the server.
     */
    @Volatile private var legacyServerSeen = false

    /**
     * Begin the handshake for a freshly-opened socket (both paths call this
     * instead of sending client/hello). Sends `client/init` and arms the
     * handshake deadline ([HelloDeadline.HELLO_TIMEOUT_MS], the same 10 s
     * window the companion app uses) which drops the socket if no `server/hello`
     * follows. A known legacy server gets the plaintext hello instead.
     */
    private fun startHandshake(ws: WebSocket, direction: String, peer: String) {
        if (legacyServerSeen) {
            SpinLog.w(TAG, "$direction $peer previously answered client/init with legacy server/hello — sending plaintext client/hello")
            synchronized(outboundLock) { handshakeKind = HandshakeKind.LEGACY }
            ws.send(SendspinProtocol.buildClientHello(clientId, deviceName, qualityPreference = qualityPreference, softwareVersion = softwareVersion))
            armHelloDeadline(ws, direction, peer)
            return
        }
        val init = NoiseHandshakeJson.clientInit(noiseIdentity.peerId)
        synchronized(outboundLock) {
            resetHandshakeStateLocked()
            sentInitJson = init
            handshakeKind = HandshakeKind.SENT_INIT
        }
        ws.send(init)
        armHelloDeadline(ws, direction, peer)
        SpinLog.i(TAG, "Sent client/init (peer_id=${noiseIdentity.peerId}, $direction $peer)")
    }

    /** Caller must hold [outboundLock]. */
    private fun resetHandshakeStateLocked() {
        handshakeKind = HandshakeKind.NONE
        sentInitJson = null
        rawServerInit = null
        noiseSession = null
        noiseTransport = null
        handshakeServerId = null
        encryptedHelloSent = false
    }

    /**
     * Application JSON outbound. Encrypts once the Noise transport is up
     * (type-0 body inside AEAD, WS binary frames) and drops application
     * traffic while a handshake is in flight — the server would abort on a
     * cleartext frame mid-handshake.
     */
    private fun sendJson(ws: WebSocket?, message: String): Boolean {
        if (ws == null) return false
        return synchronized(outboundLock) {
            val kind = handshakeKind
            val transport = noiseTransport
            when {
                kind == HandshakeKind.TRANSPORT && transport != null -> {
                    val frames = transport.fragmentAndEncrypt(
                        byteArrayOf(NoiseConstants.MSG_TYPE_JSON_BODY.toByte()) +
                            message.toByteArray(Charsets.UTF_8)
                    )
                    frames.all { ws.send(ByteString.of(*it)) }
                }
                kind == HandshakeKind.SENT_INIT -> {
                    SpinLog.d(TAG, "Dropping application send during handshake: ${message.take(80)}")
                    false
                }
                else -> ws.send(message)
            }
        }
    }

    /**
     * Cleartext handshake frame received (only while SENT_INIT). Mirrors the
     * the companion app state machine, minus its silent downgrade: every failure path
     * here closes the socket and logs an error.
     */
    private fun handleCleartextHandshake(ws: WebSocket, text: String) {
        when (NoiseHandshakeJson.extractType(text)) {
            "server/init" -> {
                rawServerInit = text
                val version = NoiseHandshakeJson
                    .extractPayloadInt(text, "version")
                if (version != NoiseConstants.PROTOCOL_VERSION) {
                    failHandshake(ws, "bad server/init version=$version")
                    return
                }
                val serverId = NoiseHandshakeJson
                    .extractPayloadString(text, "server_id")
                if (serverId.isNullOrBlank()) {
                    failHandshake(ws, "server/init missing server_id")
                    return
                }
                val init = sentInitJson
                if (init == null) {
                    failHandshake(ws, "server/init before client/init was recorded")
                    return
                }
                handshakeServerId = serverId
                // Prologue = the exact UTF-8 bytes we sent ‖ the exact bytes we
                // received. Never a reserialized object (aiosendspin hashes the
                // frames it saw).
                val prologue = init.toByteArray(Charsets.UTF_8) +
                    text.toByteArray(Charsets.UTF_8)
                try {
                    noiseSession = NoiseKKpsk2.responder(
                        noiseIdentity,
                        X25519Identity.publicFromPeerId(serverId),
                        prologue
                    )
                } catch (e: Exception) {
                    failHandshake(ws, "cannot build Noise responder from server_id=$serverId (${e.message})")
                    return
                }
                SpinLog.d(TAG, "server/init server_id=$serverId version=$version")
            }
            "noise/handshake" -> completeNoiseHandshake(ws, text)
            "server/hello" -> {
                // Real legacy server: it skipped Noise entirely and replied
                // with the combined hello. Record it, then drop this socket —
                // the next connection takes the plaintext hello path from the
                // start (same as the reference client). This is the ONLY
                // downgrade; a failed Noise handshake never reaches here.
                SpinLog.w(TAG, "server/hello before server/init — legacy plaintext server; reconnecting with client/hello")
                legacyServerSeen = true
                synchronized(outboundLock) { resetHandshakeStateLocked() }
                try { ws.close(1000, "legacy server") } catch (_: Exception) {}
            }
            else -> SpinLog.w(TAG, "Unexpected cleartext during handshake: ${text.take(80)}")
        }
    }

    private fun completeNoiseHandshake(ws: WebSocket, handshakeJson: String) {
        val session = noiseSession
        val serverInit = rawServerInit
        if (session == null || serverInit == null) {
            failHandshake(ws, "noise/handshake before server/init")
            return
        }
        val dataB64 = NoiseHandshakeJson
            .extractPayloadString(handshakeJson, "data")
        if (dataB64.isNullOrBlank()) {
            failHandshake(ws, "noise/handshake missing data")
            return
        }
        try {
            val inner = session.readMessage1(Base64Url.decode(dataB64))
            val pskId = NoiseHandshakeJson
                .extractPayloadString(String(inner, Charsets.UTF_8), "psk_id")
            if (pskId != NoiseConstants.SENTINEL_PSK_ID) {
                // aiosendspin 9.1.1 has no pairing PSK for this identity, so
                // the sentinel is the only PSK we can answer with. Anything
                // else means we cannot authenticate: close, never downgrade.
                failHandshake(ws, "unknown psk_id=$pskId (no pairing record)")
                return
            }
            session.mixPsk(NoiseConstants.SENTINEL_PSK)
            val msg2 = session.writeMessage2(
                NoiseHandshakeJson.msg2Payload()
            )
            val packed = NoiseHandshakeJson.noiseHandshake(
                Base64Url.encode(msg2)
            )
            synchronized(outboundLock) {
                ws.send(packed)
                noiseTransport = NoiseTransport(session)
                handshakeKind = HandshakeKind.TRANSPORT
            }
            SpinLog.i(TAG, "Noise handshake complete (Sentinel PSK, unpaired) — transport up")
        } catch (e: Exception) {
            // Includes AEAD tag failure (wrong key/prologue = authentication
            // failure). This must NEVER fall back to plaintext.
            SpinLog.e(TAG, "Noise handshake failed: ${e::class.simpleName}: ${e.message}", e)
            failHandshake(ws, "noise handshake failed")
        }
    }

    /**
     * Abort a started Noise handshake: log loudly and close the socket. The
     * normal close path tears the connection down and the reconnect starts a
     * fresh handshake; plaintext is never attempted after this.
     */
    /**
     * Close the connection on a protocol error (spec: malformed artwork
     * message/sequence MUST close the connection). WS close code 1002.
     */
    private fun failProtocol(ws: WebSocket, reason: String) {
        SpinLog.e(TAG, "Protocol error: $reason — closing connection")
        artworkAssembler.reset()
        try { ws.close(1002, reason.take(100)) } catch (_: Exception) {}
    }

    private fun failHandshake(ws: WebSocket, reason: String) {
        SpinLog.e(TAG, "Noise handshake aborted: $reason — closing (no plaintext fallback)")
        // Deliberately does NOT reset the handshake kind to NONE: sendJson
        // treats NONE as the legacy path, so a queued command between this
        // close and the teardown would go out in cleartext. Leaving it at
        // SENT_INIT (or clearing the transport) makes those sends drop, and
        // clearConnection() resets everything once the socket is gone.
        synchronized(outboundLock) {
            noiseSession = null
            noiseTransport = null
            if (handshakeKind == HandshakeKind.TRANSPORT) handshakeKind = HandshakeKind.SENT_INIT
        }
        try { ws.close(1000, reason.take(100)) } catch (_: Exception) {}
    }

    /**
     * `server/activate` on the encrypted path. Only after playback is activated
     * may the initial client/state go out; a pairing-only activate is answered
     * with pair/abort (we have no pairing UX) and the socket stays up, silently
     * not playing — never a legacy reconnect.
     */
    private fun handleServerActivate(ws: WebSocket, activate: SendspinProtocol.ServerActivate) {
        SpinLog.i(TAG, "server/activate activities=${activate.activities} roles=${activate.activeRoles} pairing=${activate.pairingMethod}")
        if ("pairing" in activate.activities && "playback" !in activate.activities) {
            SpinLog.i(TAG, "Pairing-only activate (${activate.pairingMethod}) — no pairing UX, sending pair/abort")
            sendJson(ws, SendspinProtocol.buildPairAbort())
            return
        }
        val playbackCapable = "playback" in activate.activities || activate.activeRoles.isNotEmpty()
        if (!playbackCapable) {
            SpinLog.i(TAG, "Idle activate (no playback) — staying encrypted, waiting for trust/playback")
            return
        }
        val serverId = handshakeServerId ?: _status.value.serverId.orEmpty()
        val roles = activate.activeRoles
        _status.value = _status.value.copy(
            state = ConnectionState.CONNECTED,
            serverId = serverId,
            serverRoles = roles
        )
        sendJson(
            ws,
            SendspinProtocol.buildClientState(
                volume = playerVolume,
                muted = playerMuted,
                initial = true,
                outputDelayMs = staticDelayMs,
                available = available
            )
        )
        SpinLog.i(TAG, "Sent initial client/state after activate (output_delay=${staticDelayMs}ms)")
        startTimeSyncLoop(ws)
    }

    private val listener = object : WebSocketListener() {
        override fun onOpen(webSocket: WebSocket, response: okhttp3.Response) {
                // A duplicate socket that lost the active-slot race must not
                // handshake — the server would adopt it and orphan the winner.
                val active = activeWebSocket.get()
                if (active != null && active !== webSocket) {
                    SpinLog.i(TAG, "onOpen for non-active socket — closing duplicate")
                    try { webSocket.close(1000, "duplicate connection") } catch (_: Exception) {}
                    return
                }
                reconnectAttempt = 0
                _status.value = _status.value.copy(state = ConnectionState.CONNECTING)
                // Noise handshake instead of a plaintext hello. Time sync starts
                // only once the server is actually talking application JSON —
                // a cleartext client/time mid-handshake aborts it.
                startHandshake(webSocket, "outbound", webSocket.request().url.host)
            }

        override fun onMessage(webSocket: WebSocket, text: String) {
            SpinLog.d(TAG, "WS text (${text.length} chars): ${text.take(200)}")
            // During a Noise handshake every cleartext frame belongs to the
            // handshake, not to the application protocol.
            if (handshakeKind == HandshakeKind.SENT_INIT) {
                handleCleartextHandshake(webSocket, text)
                return
            }
            if (handshakeKind == HandshakeKind.TRANSPORT) {
                SpinLog.w(TAG, "Ignoring plaintext TEXT after Noise transport is up")
                return
            }
            dispatchApplicationMessage(webSocket, text)
        }

        /**
         * Application-protocol JSON — either legacy cleartext TEXT or the
         * decrypted type-0 body of a Noise transport frame. One code path, so
         * the encrypted and legacy servers produce identical client behaviour.
         */
        private fun dispatchApplicationMessage(webSocket: WebSocket, text: String) {
            // server/activate carries the encrypted path's playback go-ahead. It
            // is not part of the sealed Message hierarchy (that would ripple
            // through every consumer's `when`), so it is handled here.
            SendspinProtocol.parseServerActivate(text)?.let { activate ->
                handleServerActivate(webSocket, activate)
                return
            }
            val message = SendspinProtocol.parse(text)
            when (message) {
                is SendspinProtocol.Message.ServerHello -> {
                    markHelloReceived(webSocket)
                    val hasController = message.activeRoles.any { it.startsWith("controller") }
                    SpinLog.i(TAG, "ServerHello: serverId=${message.serverId} activeRoles=${message.activeRoles} controller=$hasController")
                    if (handshakeKind == HandshakeKind.TRANSPORT) {
                        // Encrypted path: server/hello is SLIM ({name} only —
                        // the negotiated server_id came from server/init). Send
                        // the encrypted client/hello and wait for
                        // server/activate — client/state before activate
                        // violates the spec and MA waits for activate anyway.
                        _status.value = _status.value.copy(
                            serverId = handshakeServerId ?: message.serverId,
                            serverRoles = message.activeRoles
                        )
                        if (!encryptedHelloSent) {
                            sendJson(
                                webSocket,
                                SendspinProtocol.buildEncryptedClientHello(
                                    deviceName = deviceName,
                                    qualityPreference = qualityPreference,
                                    softwareVersion = softwareVersion
                                )
                            )
                            encryptedHelloSent = true
                            SpinLog.i(TAG, "Sent encrypted client/hello (unpaired_access=true)")
                        }
                    } else {
                        // Legacy combined hello: it carries the negotiated
                        // roles and there is no server/activate. Spec requires
                        // client/state within 5s; the INITIAL state must carry
                        // output_delay_ms/lead_time/min_buffer so the server
                        // doesn't fall back to its 250/250 defaults.
                        _status.value = _status.value.copy(
                            state = ConnectionState.CONNECTED,
                            serverId = message.serverId,
                            serverRoles = message.activeRoles
                        )
                        sendJson(
                            webSocket,
                            SendspinProtocol.buildClientState(
                                volume = playerVolume,
                                muted = playerMuted,
                                initial = true,
                                outputDelayMs = staticDelayMs,
                                available = available
                            )
                        )
                        SpinLog.i(TAG, "Sent initial client/state (legacy, output_delay=${staticDelayMs}ms lead=2000ms min_buffer=500ms)")
                        startTimeSyncLoop(webSocket)
                    }
                }
                is SendspinProtocol.Message.ArtworkStreamStart -> {
                    try {
                        artworkAssembler.onStreamStart(message.channels)
                    } catch (e: SendspinProtocol.ArtworkProtocolException) {
                        failProtocol(webSocket, e.message ?: "artwork stream/start failed")
                    }
                }
                is SendspinProtocol.Message.StreamStart -> {
                    // A combined stream/start may carry the artwork channel
                    // config alongside the player object.
                    message.artworkChannels?.let { channels ->
                        try {
                            artworkAssembler.onStreamStart(channels)
                        } catch (e: SendspinProtocol.ArtworkProtocolException) {
                            failProtocol(webSocket, e.message ?: "artwork stream/start failed")
                        }
                    }
                    // Guard the shared pipeline mutation — the play thread and a
                    // concurrent clearConnection() both touch these fields.
                    clearConnectionLock.lock()
                    try {
                        _status.value = _status.value.copy(state = ConnectionState.PLAYING)
                        // Un-decoded frames from the previous stream must not
                        // feed the new decoder (fresh codec header/format).
                        decodeQueue.clear()
                        currentFormat = message
                        decoder?.release()
                        decoder = com.sendspin.core.decoder.DecoderFactory.create(message.codec)
                        val mediaFormat = com.sendspin.core.decoder.DecoderFactory.mediaFormatFromStreamStart(message)
                        val configured = decoder?.configure(mediaFormat) ?: false
                        audioPlayer?.stop()
                        // FLAC at 96kHz needs more buffer headroom than Opus
                        val playerBufferMs = if (message.codec.equals("flac", ignoreCase = true) && message.sampleRate > 48000) 1500 else 1000
                        audioPlayer = AudioPlayer(
                            sampleRate = message.sampleRate,
                            channels = message.channels,
                            bufferMs = playerBufferMs
                        ).also {
                            // Lazy timestamp conversion: frames are enqueued with
                            // their SERVER timestamps; the playout scheduler
                            // converts per-tick so a clock re-lock re-times the
                            // whole queue (96 kHz flood starves sync at stream
                            // start — enqueue-time conversion froze the garbage).
                            it.serverToLocalUs = { ts -> timeSync.serverToLocalTime(ts) }
                            // Forwarding lambda, NOT a snapshot of the current
                            // callback: the UI nulls [onPcmPlayback] on Activity
                            // destroy (the service + this AudioPlayer outlive
                            // it), and a snapshot would keep feeding PCM into
                            // the destroyed activity's GL renderer.
                            it.onPcmPlayback = { pcm -> onPcmPlayback?.invoke(pcm) }
                            // I-5: hook the EXISTING underrun-detection/recovery
                            // points to the client/state{error/synchronized} signal.
                            it.onUnderrun = { onAudioUnderrun() }
                            it.onRecovered = { onAudioRecovered() }
                            it.setVolume(
                                (if (playerMuted) 0f else playerVolume / 100f) * localDuckFactor
                            )
                            it.setStaticDelayMs(staticDelayMs)
                            it.updateSyncState(timeSync.isSynchronized.value)
                            // Operator-pullable playback health (Issue 3):
                            //   adb exec-out run-as co.ecohash.spinviz \
                            //     cat files/playback_health.log
                            it.healthLogFile = java.io.File(context.filesDir, "playback_health.log")
                            it.start()
                        }
                        if (!configured) {
                            _status.value = _status.value.copy(lastError = "Unsupported codec ${message.codec}")
                        }
                        _diagnostics.value = _diagnostics.value.copy(
                            codec = message.codec,
                            sampleRate = message.sampleRate,
                            channels = message.channels
                        )
                    } finally {
                        clearConnectionLock.unlock()
                    }
                    // Reconfigure the FFT analyzer for the negotiated rate.
                    onStreamStart?.invoke(message.sampleRate, message.channels)
                    // Re-sync burst: tighten the clock right when playback starts.
                    // The sync loop polls this flag between its short sleep slices.
                    resyncBurst = RESYNC_BURST_SAMPLES
                    // Anti-wedge (I-1): a real stream event lifts the debounce,
                    // and audio frames must now follow — arm the stall watchdog.
                    reconcilePending()
                    startStallWatchdog()
                }
                is SendspinProtocol.Message.ServerTime -> {
                    timeSync.update(
                        TimeSample(
                            clientTransmitted = message.clientTransmitted,
                            serverReceived = message.serverReceived,
                            serverTransmitted = message.serverTransmitted
                        )
                    )
                    // Feed convergence state to the player so it can switch from
                    // immediate-write to timestamp-gated sync playback.
                    audioPlayer?.updateSyncState(timeSync.isSynchronized.value)
                    // Persist a same-boot clock snapshot after every accepted sample
                    // so a crash/OTA mid-session can reseed (the companion app cold-clock fix).
                    timeSync.snapshot()?.let { clockSnapshotStore.save(it) }
                    _diagnostics.value = _diagnostics.value.copy(
                        offsetUs = timeSync.offsetUs.value,
                        rttUs = timeSync.rttUs.value,
                        synchronized = timeSync.isSynchronized.value,
                        driftPpm = timeSync.driftPpm(),
                        offsetStddevUs = timeSync.offsetStddevUs()
                    )
                }
                is SendspinProtocol.Message.ServerCommand -> {
                    handleServerCommand(webSocket, message)
                }
                is SendspinProtocol.Message.StreamClear -> {
                    // Seek: drop queued + hardware-buffered audio AND flush the
                    // decoder so pre-seek codec state doesn't leak into playback.
                    decodeQueue.clear()
                    audioPlayer?.clear()
                    decoder?.flush()
                    // The watchdog armed for the prior stream-start is moot after
                    // a flush; the next stream/start re-arms it.
                    stallWatchdogJob?.cancel()
                    stallWatchdogJob = null
                }
                is SendspinProtocol.Message.ServerState -> {
                    SpinLog.i(TAG, "ServerState received: metadata=${message.metadata != null} controller=${message.controller != null}")
                    message.metadata?.let { md ->
                        SpinLog.d(TAG, "Metadata: title=${md.title} artist=${md.artist} artwork=${md.artworkUrl} speed=${md.playbackSpeed} clearAll=${md.clearAll}")
                        _metadata.value = mergeMetadata(_metadata.value, md)
                    }
                    message.controller?.let { ctl ->
                        _controllerState.value = ctl
                    }
                    // A real state event has arrived — lift the transport debounce.
                    reconcilePending()
                }
                is SendspinProtocol.Message.StreamEnd -> {
                    // Spec artwork@v1: stream/end for artwork clears every
                    // channel's current image; roles omitted ends all streams.
                    if (message.roles == null || "artwork" in message.roles) {
                        artworkAssembler.onStreamEnd()
                    }
                    decodeQueue.clear()
                    // Tear down decode pipeline but DON'T wipe track metadata.
                    // MA sends stream/end at every track boundary followed
                    // immediately (<100ms) by stream/start for the next
                    // track, and the ensuing server/state carries progress
                    // only — no title/artist. If we reset metadata here, the
                    // launcher's "Now Playing" card + ambient chip show
                    // "Playing…" for the entire next track. Only an explicit
                    // GroupUpdate(playback_state=stopped) should clear.
                    audioPlayer?.stop()
                    decoder?.release()
                    decoder = null
                    currentFormat = null
                    _status.value = _status.value.copy(state = ConnectionState.CONNECTED)
                    // stream/end also carries pause — a real event, lift the gate.
                    // The watchdog for this (now-ended) stream is moot.
                    stallWatchdogJob?.cancel()
                    stallWatchdogJob = null
                    reconcilePending()
                    onStreamEnd?.invoke()
                }
                is SendspinProtocol.Message.GroupUpdate -> {
                    SpinLog.i(TAG, "GroupUpdate: playbackState=${message.playbackState} groupId=${message.groupId}")
                    if (message.playbackState == "stopped") {
                        // UI/metadata teardown ONLY — do NOT destroy the decode
                        // pipeline here. MA emits a transient group/update
                        // (stopped, old group_id) followed immediately by
                        // (playing, new group_id) during group re-shuffles
                        // (media_player.join/unjoin) while the flow stream to
                        // this client KEEPS RUNNING. Destroying the player on
                        // the transient left audio permanently dead: no new
                        // stream/start ever comes mid-stream. stream/end is the
                        // authoritative pipeline-teardown signal (and a truly
                        // stopped group stops sending frames — the idle player
                        // just parks in its buffering phase).
                        _metadata.value = MetadataState()
                        _status.value = _status.value.copy(state = ConnectionState.CONNECTED)
                    }
                    // A real state event has arrived — lift the transport debounce.
                    reconcilePending()
                }
                else -> {
                    SpinLog.d(TAG, "Unhandled message type")
                }
            }
        }

        override fun onMessage(webSocket: WebSocket, bytes: ByteString) {
            val raw = bytes.toByteArray()
            // Post-handshake every inbound frame is Noise ciphertext carrying
            // ONE plaintext unit: a type-0 JSON body (dispatching it as text
            // gives the encrypted server the exact legacy code path) or a role
            // payload (audio/artwork/visualizer) that decrypts to the same
            // `>Bq` header the parsers already expect.
            val transport = noiseTransport
            if (handshakeKind == HandshakeKind.TRANSPORT) {
                if (transport == null) {
                    SpinLog.w(TAG, "Binary frame in TRANSPORT with no Noise session — dropping")
                    return
                }
                try {
                    when (val dec = transport.decryptFrame(raw)) {
                        null -> return  // non-final fragment; wait for the rest
                        is NoiseTransport.Decrypted.Json -> dispatchApplicationMessage(webSocket, dec.text)
                        is NoiseTransport.Decrypted.Binary -> dispatchBinaryPayload(webSocket, dec.data)
                    }
                } catch (e: Exception) {
                    SpinLog.e(TAG, "Noise transport decrypt failed: ${e::class.simpleName}: ${e.message}", e)
                    // AEAD failure = the peer is no longer who we handshaked
                    // with. Drop the socket; never carry on frame-skipping.
                    failHandshake(webSocket, "noise decrypt failed")
                }
                return
            }
            if (handshakeKind == HandshakeKind.SENT_INIT) {
                SpinLog.w(TAG, "Ignoring binary frame during Noise handshake (${raw.size} bytes)")
                return
            }
            dispatchBinaryPayload(webSocket, raw)
        }

        /** Binary role payload (type tag + body), already decrypted if needed. */
        private fun dispatchBinaryPayload(webSocket: WebSocket, raw: ByteArray) {
            // Route by binary role tag: 8-11 = artwork, 16-21 = visualizer,
            // 4 = audio (falls through). Non-audio roles don't need currentFormat.
            if (SendspinProtocol.isArtworkBinary(raw)) {
                try {
                    artworkAssembler.onMessage(SendspinProtocol.parseArtworkMessage(raw))
                } catch (e: SendspinProtocol.ArtworkProtocolException) {
                    failProtocol(webSocket, e.message ?: "malformed artwork message")
                }
                return
            }
            if (SendspinProtocol.isVisualizerBinary(raw)) {
                SendspinProtocol.parseVisualizerBinary(raw)?.let { vf ->
                    _visualizerFrame.value = vf
                }
                return
            }
            val frame = SendspinProtocol.parseAudioBinary(raw)
            if (frame != null) {
                // Stamp regardless of whether we have a decoder yet — this
                // flag drives the MediaSession's "is playing" signal, which
                // needs to be true even before decode catches up.
                lastAudioFrameMs = System.currentTimeMillis()
                // Feed the anti-wedge stall watchdog: frames are flowing, so the
                // stream is healthy — disarm any pending stall check.
                audioFrameCount.incrementAndGet()
                stallWatchdogJob?.let { it.cancel(); stallWatchdogJob = null }
                // Hand off to the decode worker — the reader must never decode
                // (see decodeQueue). Drop-oldest if the worker is behind.
                ensureDecodeWorker()
                while (!decodeQueue.offer(frame)) {
                    decodeQueue.poll()
                    decodeDropped++
                    if (decodeDropped == 1L || decodeDropped % 100 == 0L) {
                        SpinLog.w(TAG, "Decode queue overflow: dropped $decodeDropped compressed frames " +
                                "(worker not keeping up)")
                    }
                }
            }
        }

        // ---- Decode worker internals (see decodeQueue docs) ----

        private fun ensureDecodeWorker() {
            if (decodeWorker?.isAlive == true) return
            synchronized(decodeQueue) {
                if (decodeWorker?.isAlive == true) return
                decodeWorker = Thread({
                    try {
                        while (!Thread.currentThread().isInterrupted) {
                            val frame = decodeQueue.take()
                            processAudioFrame(frame)
                        }
                    } catch (_: InterruptedException) {
                        SpinLog.d(TAG, "Decode worker interrupted")
                    } catch (e: Exception) {
                        SpinLog.w(TAG, "Decode worker died: ${e.message}")
                    }
                }, "sendspin-decode").also {
                    it.isDaemon = true
                    it.start()
                }
            }
        }

        private fun processAudioFrame(frame: SendspinProtocol.AudioFrame) {
            // Convert the server timestamp into our local monotonic clock,
            // drift-corrected. Everything here is System.nanoTime()/1000 so
            // the comparison is clock-consistent (mixing wall-clock and
            // monotonic domains was the old silent-audio bug).
            val targetLocalUs = timeSync.serverToLocalTime(frame.timestampUs)
            val nowUs = System.nanoTime() / 1000L
            // Only gate on lateness once the clock is actually synchronized —
            // before that offset is untrustworthy and dropping would silence
            // audio on a fresh/mid-stream connection.
            if (timeSync.isSynchronized.value && targetLocalUs - nowUs < -MAX_LATE_US) {
                _diagnostics.value = _diagnostics.value.copy(droppedLate = _diagnostics.value.droppedLate + 1)
                return
            }

            // Decode under the pipeline lock: stream/start (WS thread) swaps
            // decoder/currentFormat/audioPlayer, and MediaCodec must never be
            // released mid-decode. Inline decode used to be implicitly
            // serialized by running on the WS thread; the worker makes the
            // race real, so take the same lock the swappers take.
            clearConnectionLock.lock()
            val pcm: ByteArray?
            val player: AudioPlayer?
            try {
                val fmt = currentFormat ?: return
                val dec = decoder
                pcm = if (dec != null) {
                    dec.decode(frame.data)
                } else if (fmt.codec.equals("pcm", ignoreCase = true)) {
                    frame.data
                } else null
                player = audioPlayer
            } finally {
                clearConnectionLock.unlock()
            }

            if (pcm != null) {
                onPcmFrame?.invoke(pcm)
                // Enqueue with the SERVER-domain timestamp — the player
                // converts lazily at scheduling time (see serverToLocalUs).
                // targetLocalUs above is only the arrival-time lateness gate.
                player?.enqueue(AudioPlayer.QueuedFrame(pcm, frame.timestampUs))
                _diagnostics.value = _diagnostics.value.copy(
                    lastPcmBytes = pcm.size,
                    amplitude = rms16(pcm),
                    chunksPlayed = player?.chunksPlayed ?: 0,
                    chunksDropped = player?.chunksDropped ?: 0,
                    chunksDroppedBackpressure = player?.chunksDroppedBackpressure ?: 0
                )
            }
        }

        override fun onFailure(webSocket: WebSocket, t: Throwable, response: okhttp3.Response?) {
            // Death of a non-active (duplicate/loser) socket must not tear
            // down the healthy active connection.
            val active = activeWebSocket.get()
            if (active != null && active !== webSocket) {
                SpinLog.d(TAG, "onFailure for non-active socket — ignoring (${t.message})")
                return
            }
            SpinLog.w(TAG, "WebSocket failure: ${t.message}")
            clearConnection()
            // Return to ADVERTISING, not ERROR: the mDNS listener + server socket
            // are still alive and can accept the next connection. Wedging in ERROR
            // made the UI look permanently broken after a transient drop.
            _status.value = _status.value.copy(state = ConnectionState.ADVERTISING, lastError = t.message)
            scheduleReconnect()
        }

        override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
            val active = activeWebSocket.get()
            if (active != null && active !== webSocket) {
                SpinLog.d(TAG, "onClosed for non-active socket — ignoring (code=$code)")
                return
            }
            SpinLog.i(TAG, "WebSocket closed: code=$code reason=$reason")
            clearConnection()
            _status.value = _status.value.copy(state = ConnectionState.ADVERTISING)
            scheduleReconnect()
        }
    }

    /**
     * Bind the client listener on [port] (8928 by default), falling back to
     * [FALLBACK_PORT] (8927) when 8928 is already taken locally (e.g. companion-app
     * or another local client). Sets [boundPort] to the actual bound port so
     * mDNS advertises the port that is really listening.
     */
    private fun bindListenerPort(): ServerSocket? {
        val candidates = listOf(port, FALLBACK_PORT).distinct()
        for (candidate in candidates) {
            try {
                val s = ServerSocket(candidate)
                boundPort = s.localPort
                return s
            } catch (e: Exception) {
                SpinLog.w(TAG, "WebSocket bind port $candidate failed: ${e.message}")
            }
        }
        SpinLog.w(TAG, "WebSocket server could not bind any port in $candidates")
        return null
    }

    private fun startWebSocketServer() {
        // Bind synchronously so boundPort is known before startMdns() advertises.
        val s = bindListenerPort() ?: return
        serverSocket = s
        SpinLog.i(TAG, "Sendspin WebSocket server listening on ${s.localPort}")
        serverThread = Thread {
            try {
                while (!Thread.currentThread().isInterrupted) {
                    val socket = serverSocket?.accept() ?: break
                    handleIncomingSocket(socket)
                }
            } catch (e: Exception) {
                SpinLog.w(TAG, "WebSocket server error: ${e.message}")
            }
        }.also { it.start() }
    }

    private fun stopWebSocketServer() {
        try {
            serverThread?.interrupt()
            serverSocket?.close()
        } catch (e: Exception) {
            SpinLog.w(TAG, "Error stopping WebSocket server: ${e.message}")
        } finally {
            serverThread = null
            serverSocket = null
        }
    }

    private fun handleIncomingSocket(socket: Socket) {
        Thread {
            socket.use { sock ->
                val input = sock.getInputStream().bufferedReader()
                val output = sock.getOutputStream().bufferedWriter()
                val requestLine = input.readLine() ?: return@Thread
                val headers = mutableMapOf<String, String>()
                var line: String?
                while (input.readLine().also { line = it } != null && line!!.isNotEmpty()) {
                    val parts = line!!.split(": ", limit = 2)
                    if (parts.size == 2) headers[parts[0].lowercase()] = parts[1]
                }
                val wsKey = headers["sec-websocket-key"]
                // spec 1.0.0-rc2 connection.md:19 (MUST): reject a WebSocket upgrade
                // to the Sendspin endpoint that carries an Origin header. Checked
                // before the Noise handshake and the active-slot CAS so a browser
                // page on the LAN cannot even contend for the slot.
                val rejection = incomingRequestRejection(requestLine, headers)
                if (rejection != null) {
                    SpinLog.w(TAG, "Inbound request from ${sock.inetAddress.hostAddress} rejected: ${rejection.second}")
                    output.write("HTTP/1.1 ${rejection.first}\r\n\r\n")
                    output.flush()
                    return@Thread
                }
                // Build the bridge first, then claim the active-connection slot
                // atomically. The old get()-then-set() had a TOCTOU race where
                // two simultaneous inbound sockets could both pass the null check.
                var bridgeWs: BridgeWebSocket? = null
                val ws = SimpleSocketWebSocket(sock) { message ->
                    val bws = bridgeWs ?: return@SimpleSocketWebSocket
                    when (message) {
                        is SimpleSocketWebSocket.Message.Text -> listener.onMessage(bws, message.text)
                        is SimpleSocketWebSocket.Message.Binary -> listener.onMessage(bws, ByteString.of(*message.bytes))
                    }
                }
                val bridge = BridgeWebSocket(ws)
                bridgeWs = bridge
                if (!activeWebSocket.compareAndSet(null, bridge)) {
                    // INFO, not DEBUG: in the 2026-10-18 incident this 503 was
                    // the only symptom and release builds hide DEBUG. Say who
                    // holds the slot, for how long, and whether its handshake
                    // ever completed — a long-held slot with hello=false is a
                    // wedge the hello deadline should be clearing.
                    val holder = activeWebSocket.get()
                    val info = slotInfo?.takeIf { it.ws === holder }
                    val desc = when {
                        info != null -> HelloDeadline.describeHolder(
                            info.direction, nowMs() - info.sinceMs, info.helloReceived
                        )
                        holder is BridgeWebSocket -> HelloDeadline.describeHolder("inbound (pre-hello)", null, false)
                        holder != null -> HelloDeadline.describeHolder("outbound (not yet open)", null, false)
                        else -> HelloDeadline.describeHolder(null, null, null)
                    }
                    SpinLog.i(TAG, "Inbound WebSocket from ${sock.inetAddress.hostAddress} rejected (503) — " +
                        "already connected: $desc")
                    output.write("HTTP/1.1 503 Service Unavailable\r\n\r\n")
                    output.flush()
                    return@Thread
                }

                // Detect a silently-dead peer: without a read timeout a half-open
                // socket would hold the active slot forever and 503 every retry.
                try { sock.soTimeout = 90_000 } catch (_: Exception) {}

                // wsKey is non-null here: incomingRequestRejection() rejects a missing key.
                val acceptKey = generateAccept(wsKey ?: "")
                output.write("HTTP/1.1 101 Switching Protocols\r\n")
                output.write("Upgrade: websocket\r\n")
                output.write("Connection: Upgrade\r\n")
                output.write("Sec-WebSocket-Accept: $acceptKey\r\n")
                if (headers["sec-websocket-protocol"]?.contains("sendspin", true) == true) {
                    output.write("Sec-WebSocket-Protocol: sendspin\r\n")
                }
                output.write("\r\n")
                output.flush()
                SpinLog.i(TAG, "Inbound WebSocket connected from ${sock.inetAddress.hostAddress}")
                _status.value = _status.value.copy(
                    state = ConnectionState.CONNECTED,
                    host = sock.inetAddress.hostAddress
                )

                // Same Noise handshake as the outbound path. Time sync waits
                // for the transport — a cleartext client/time mid-handshake
                // aborts it.
                startHandshake(bridge, "inbound", sock.inetAddress.hostAddress ?: "?")

                ws.loop()

                // Loop exited — socket closed by server. Only tear down if this
                // bridge still owns the active slot: a newer connection may have
                // replaced it while this loop was draining.
                SpinLog.i(TAG, "Inbound WebSocket loop ended")
                val activeNow = activeWebSocket.get()
                if (activeNow == null || activeNow === bridge) {
                    clearConnection()
                    _status.value = _status.value.copy(state = ConnectionState.ADVERTISING)
                    scheduleReconnect()
                } else {
                    SpinLog.d(TAG, "Inbound loop ended for non-active bridge — skipping teardown")
                }
            }
        }.start()
    }

    private fun generateAccept(key: String): String {
        val magic = "258EAFA5-E914-47DA-95CA-C5AB0DC85B11"
        val sha1 = MessageDigest.getInstance("SHA-1").digest((key + magic).toByteArray())
        return android.util.Base64.encodeToString(sha1, android.util.Base64.NO_WRAP)
    }

    private fun acquireMulticastLock() {
        try {
            val wifiManager = context.applicationContext.getSystemService(Context.WIFI_SERVICE) as WifiManager
            multicastLock = wifiManager.createMulticastLock("sendspin-mdns").apply {
                setReferenceCounted(true)
                acquire()
            }
            SpinLog.i(TAG, "Multicast lock acquired")
        } catch (e: Exception) {
            SpinLog.w(TAG, "Failed to acquire multicast lock: ${e.message}")
        }
    }

    private fun releaseMulticastLock() {
        try {
            multicastLock?.let {
                if (it.isHeld) it.release()
            }
            multicastLock = null
            SpinLog.i(TAG, "Multicast lock released")
        } catch (e: Exception) {
            SpinLog.w(TAG, "Failed to release multicast lock: ${e.message}")
        }
    }

    private fun startMdns() {
        nsdManager = context.getSystemService(Context.NSD_SERVICE) as NsdManager
        val advertisePort = if (boundPort > 0) boundPort else port
        val serviceInfo = NsdServiceInfo().apply {
            serviceName = sanitizeServiceName(deviceName)
            serviceType = SERVICE_TYPE
            port = advertisePort
            setAttribute("path", "/sendspin")
            // spec connection.md:21: TXT `name` SHOULD match the hello `name`.
            // NsdServiceInfo.setAttribute(String, String) stores UTF-8 bytes;
            // the wire TXT key is `name` = the player name (hello name =
            // VizPrefs.effectivePlayerName()).
            setAttribute("name", deviceName)
        }
        SpinLog.i(TAG, "mDNS advertising _sendspin._tcp on port $advertisePort name=\"$deviceName\"")
        registrationListener = object : NsdManager.RegistrationListener {
            override fun onServiceRegistered(serviceInfo: NsdServiceInfo) {
                SpinLog.i(TAG, "mDNS registered: ${serviceInfo.serviceName}")
            }

            override fun onRegistrationFailed(serviceInfo: NsdServiceInfo, errorCode: Int) {
                SpinLog.w(TAG, "mDNS registration failed: $errorCode")
                _status.value = _status.value.copy(state = ConnectionState.ERROR, lastError = "mDNS fail $errorCode")
            }

            override fun onServiceUnregistered(serviceInfo: NsdServiceInfo) {
                SpinLog.d(TAG, "mDNS unregistered")
            }

            override fun onUnregistrationFailed(serviceInfo: NsdServiceInfo, errorCode: Int) {
                SpinLog.w(TAG, "mDNS unregistration failed: $errorCode")
            }
        }
        try {
            nsdManager?.registerService(serviceInfo, NsdManager.PROTOCOL_DNS_SD, registrationListener)
        } catch (e: Exception) {
            SpinLog.w(TAG, "Failed to register mDNS: ${e.message}")
        }
    }

    private fun stopMdns() {
        registrationListener?.let { listener ->
            try {
                nsdManager?.unregisterService(listener)
            } catch (e: Exception) {
                SpinLog.w(TAG, "Error unregistering mDNS: ${e.message}")
            }
        }
        registrationListener = null
        nsdManager = null
    }

    private fun rms16(pcm: ByteArray): Int {
        if (pcm.size < 2) return 0
        var sum = 0L
        var count = 0
        var i = 0
        while (i + 1 < pcm.size) {
            val sample = (pcm[i].toInt() or (pcm[i + 1].toInt() shl 8))
            sum += (sample * sample).toLong()
            count++
            i += 2
        }
        if (count == 0) return 0
        val mean = sum / count
        val rms = kotlin.math.sqrt(mean.toDouble())
        return rms.toInt()
    }

    private fun startTimeSyncLoop(ws: WebSocket) {
        stopTimeSync()
        timeSyncThread = Thread {
            try {
                var consecutiveFailures = 0
                while (!Thread.currentThread().isInterrupted) {
                    // Guard against sending on closed WebSocket
                    if (activeWebSocket.get() == null) {
                        SpinLog.w(TAG, "Time sync loop: WebSocket closed, exiting")
                        break
                    }
                    val sent = sendJson(ws, SendspinProtocol.buildClientTime())
                    if (!sent) {
                        // A single failed send must NOT permanently kill the loop
                        // (the old `break` did) — that left client/time as the
                        // only steady-state traffic, so the server's ws_receive
                        // timeout dropped us ~60s later. Only give up after a run
                        // of failures, which indicates the socket is truly dead.
                        consecutiveFailures++
                        SpinLog.w(TAG, "Time sync send failed (#$consecutiveFailures)")
                        if (consecutiveFailures >= TIME_SYNC_MAX_FAILURES) {
                            SpinLog.w(TAG, "Time sync loop: too many failures, exiting")
                            break
                        }
                        Thread.sleep(500)
                        continue
                    }
                    consecutiveFailures = 0

                    // Adaptive cadence: 200ms until synchronized, then widen as
                    // the offset estimate tightens. A stream/start bumps
                    // resyncBurst to force a short fast burst.
                    val intervalMs = if (resyncBurst > 0) {
                        resyncBurst--
                        RESYNC_BURST_INTERVAL_MS
                    } else {
                        timeSync.syncIntervalMs()
                    }
                    // Sleep in slices so a resync burst set mid-sleep is picked up
                    // promptly and activeWebSocket death is noticed within ~200ms.
                    var slept = 0L
                    while (slept < intervalMs && !Thread.currentThread().isInterrupted) {
                        if (resyncBurst > 0 && slept > 0) break
                        val slice = minOf(200L, intervalMs - slept)
                        Thread.sleep(slice)
                        slept += slice
                    }
                }
            } catch (_: InterruptedException) {
                SpinLog.d(TAG, "Time sync loop interrupted")
            } catch (e: Exception) {
                SpinLog.w(TAG, "Time sync loop error: ${e.message}")
            }
        }.also { it.start() }
    }

    private fun stopTimeSync() {
        try { timeSyncThread?.interrupt() } catch (e: Exception) { SpinLog.w(TAG, "Error stopping time sync: ${e.message}") }
        timeSyncThread = null
    }

    companion object {
        // Spec connection.md:13 / MA manual-IP discovery default (8928) for the
        // client listener. 8927 is the server's default port and is only used
        // as a local fallback if 8928 is already bound on this device.
        const val DEFAULT_PORT = 8928
        const val FALLBACK_PORT = 8927
        // MA's Sendspin server default (for the dev-only outbound override).
        const val SERVER_DEFAULT_PORT = 8927
        private const val SERVICE_TYPE = "_sendspin._tcp."
        private const val TAG = "SendspinClient"
        // Drop threshold: frames arriving more than 1500ms late are dropped.
        // FLAC 96kHz decode (~200ms) + WiFi jitter means the old 50ms was way too aggressive.
        private const val MAX_LATE_US = 1_500_000L
        // Compressed-frame handoff between the WS reader and the decode worker.
        // 256 FLAC frames ≈ 20+ s at 96 kHz (~12 frames/s, ~12 KB each ≈ 3 MB
        // worst-case) — sized to the server's full write-ahead so drop-oldest
        // only fires if the decoder genuinely can't keep up.
        private const val DECODE_QUEUE_CAPACITY = 256
        // Re-sync burst: on stream/start, send this many fast time samples.
        private const val RESYNC_BURST_SAMPLES = 5
        private const val RESYNC_BURST_INTERVAL_MS = 200L
        // Time-sync loop tolerates a short run of send failures before giving up.
        private const val TIME_SYNC_MAX_FAILURES = 5
        // Outbound reconnect backoff bounds.
        private const val RECONNECT_BASE_MS = 1_000L
        private const val RECONNECT_MAX_MS = 30_000L
        // Anti-wedge (I-1): backstop expiry for the transport debounce and the
        // stall-watchdog window (streamStarted with 0 audio frames = wedged).
        private const val TRANSPORT_DEBOUNCE_MS = 2_000L
        private const val STALL_WATCHDOG_MS = 5_000L
        // I-5: after a rebuffer recovery, wait this long with no fresh underrun
        // before reporting client/state{synchronized} again (anti-flap).
        private const val UNDERRUN_RECOVERY_HYSTERESIS_MS = 1_500L
        // Persisted-prefs store for core state that must survive restarts.
        private const val CORE_PREFS = "sendspin_core"
        private const val PREF_STATIC_DELAY_MS = "static_delay_ms"
        /**
         * Capability-gate decision (Invariant I-4) — canonical predicate lives
         * in the shared core ([CommandGating], Wave 4). This client represents
         * "no server/state yet" as an EMPTY list, which maps to the shared
         * predicate's null/unknown case (permissive for basic transport,
         * strictly gated for seek/shuffle/repeat).
         */
        internal fun isCommandSupported(command: String, supportedCommands: List<String>): Boolean =
            CommandGating.isAllowed(command, supportedCommands.ifEmpty { null })

        /**
         * Build an incremental client/state (volume/mute echo, underrun/recovery).
         * Always carries the current output delay: aiosendspin requires the
         * player object fields on every state, and sending 0 would reset a
         * server-calibrated delay.
         */
        internal fun incrementalClientState(
            volume: Int,
            muted: Boolean,
            staticDelayMs: Int,
            syncState: ClientSyncState = ClientSyncState.SYNCHRONIZED,
            available: Boolean = true,
        ): String = SendspinProtocol.buildClientState(
            volume = volume,
            muted = muted,
            outputDelayMs = staticDelayMs,
            syncState = syncState,
            available = available,
        )

        /**
         * Inbound WebSocket upgrade validation. Returns (HTTP status line,
         * reason) when the request must be refused BEFORE the Noise handshake
         * and the active-slot CAS, or null when it may proceed.
         *
         * Spec 1.0.0-rc2 connection.md:19 (MUST): reject an upgrade to the
         * Sendspin endpoint that carries an `Origin` header (a browser page on
         * the LAN) with 403. The regular MA path is `/sendspin` with
         * `Upgrade: websocket`, a `Sec-WebSocket-Key`, and no `Origin`; any
         * other malformed upgrade keeps the original 400 response.
         */
        internal fun incomingRequestRejection(
            requestLine: String,
            headers: Map<String, String>
        ): Pair<String, String>? {
            // Normalise header names to lowercase so callers can pass raw keys.
            val h = headers.entries.associate { it.key.lowercase() to it.value }
            if (h.containsKey("origin")) {
                return "403 Forbidden" to "Origin header present (spec MUST reject)"
            }
            val path = requestLine.split(" ").getOrNull(1) ?: "/"
            val wsKey = h["sec-websocket-key"]
            val upgradeHeader = h["upgrade"]
            if (upgradeHeader == null ||
                !upgradeHeader.equals("websocket", ignoreCase = true) ||
                !path.equals("/sendspin", ignoreCase = true) ||
                wsKey == null
            ) {
                return "400 Bad Request" to "not a Sendspin WebSocket upgrade"
            }
            return null
        }

        /**
         * Apply inbound metadata tri-state onto the last [MetadataState].
         * CLEAR_ALL (object JSON null) resets; per-field Cleared writes null;
         * Absent keeps previous; Set writes the value.
         */
        internal fun mergeMetadata(
            prev: MetadataState,
            md: SendspinProtocol.MetadataInfo,
        ): MetadataState {
            if (md.clearAll) return MetadataState()
            return MetadataState(
                title = md.title.merge(prev.title),
                artist = md.artist.merge(prev.artist),
                album = md.album.merge(prev.album),
                artworkUrl = md.artworkUrl.merge(prev.artworkUrl),
                progressMs = if (md.trackProgressMs > 0) md.trackProgressMs else prev.progressMs,
                durationMs = if (md.trackDurationMs > 0) md.trackDurationMs else prev.durationMs,
                // Lesson d via the shared core: MA has no "paused"
                // wire state — playing means speed > 0. This
                // client's server/state carries no playback_state
                // string, so "playing" is implied for the check.
                isPlaying = PlaybackFlags.isActivelyPlaying(
                    "playing", md.playbackSpeed.toDouble()
                )
            )
        }

        /**
         * Anti-wedge redundancy decision (Invariant I-1) — canonical predicate
         * lives in the shared core ([TransportAntiWedge], Wave 4).
         */
        internal fun isTransportRedundant(command: String, playing: Boolean, hasTrack: Boolean): Boolean =
            TransportAntiWedge.isRedundant(command, playing, hasTrack)
        // NOTE (2026-07-20): getStableDeviceId (ANDROID_ID → pseudo-MAC) was
        // removed for Play data-safety compliance. Client identity now comes
        // from [SendspinClientId]: adopt-persisted → random-UUID-mint, with
        // reinstall stability via Android Auto Backup of the sendspin_core
        // prefs file rather than a hardware id.

        fun sanitizeServiceName(name: String): String =
            name.trim()
                .replace("[^A-Za-z0-9-]".toRegex(), "-")
                .replace("-+".toRegex(), "-")
                .trim('-')
    }
}
