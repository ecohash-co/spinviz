package com.sendspin.tv

import android.app.ForegroundServiceStartNotAllowedException
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.os.Binder
import android.os.Build
import android.os.Bundle
import android.os.IBinder
import android.support.v4.media.MediaBrowserCompat
import android.support.v4.media.MediaMetadataCompat
import android.support.v4.media.session.MediaSessionCompat
import android.support.v4.media.session.PlaybackStateCompat
import com.sendspin.logging.SpinLog
import androidx.media.MediaBrowserServiceCompat
import androidx.media.VolumeProviderCompat
import com.sendspin.core.SendspinClient
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.net.HttpURLConnection
import java.net.URL
import kotlin.math.max

class PlaybackService : MediaBrowserServiceCompat() {

    inner class LocalBinder : Binder() {
        fun getService(): PlaybackService = this@PlaybackService
    }

    private val binder = LocalBinder()
    lateinit var client: SendspinClient
        private set
    private var mediaSession: MediaSessionCompat? = null
    private val scope = CoroutineScope(Dispatchers.Main + Job())
    // Per-client collector scope: cancelled + recreated when the client is
    // rebuilt (player rename), so collectors never outlive their client.
    private var clientScope = CoroutineScope(Dispatchers.Main + Job())
    private val vizPrefs by lazy { com.sendspin.tv.prefs.VizPrefs(this) }
    // Player-name pref listener: rebuild the client so MA re-learns the name
    // via a fresh hello (same persisted client_id → rename in place).
    private val prefsListener = android.content.SharedPreferences.OnSharedPreferenceChangeListener { _, key ->
        if (key == com.sendspin.tv.prefs.VizPrefs.KEY_PLAYER_NAME) {
            val newName = vizPrefs.effectivePlayerName()
            SpinLog.i(TAG, "Player name changed → restarting client as \"$newName\"")
            restartClient(newName)
        }
    }
    private var cachedArtwork: Bitmap? = null
    private var cachedArtworkUrl: String? = null
    // True once the binary artwork@v1 channel has supplied cover art. When set,
    // the legacy HTTP artwork_url fetch stands down so it can't clobber the
    // higher-fidelity binary art (both write cachedArtwork).
    @Volatile private var artworkFromBinary: Boolean = false

    // Keep the Wi-Fi radio out of power-save for the whole Sendspin session so
    // the Kalman clock filter can converge (see LowLatencyWifiLock kdoc +
    // companion-app SENDSPIN_SYNC_DIAGNOSIS_2026-08-03). Wired Ethernet is a no-op
    // path; WifiManager simply has nothing to lock.
    private val wifiLock = LowLatencyWifiLock(this)

    override fun onCreate() {
        super.onCreate()
        createNotificationChannel()

        // Hold low-latency Wi-Fi *before* the client starts exchanging client/time
        // so cold-start samples already see the lower RTT. Harmless on Ethernet.
        wifiLock.acquire()

        // Set up MediaSession. Two bits matter for Google TV's ambient-mode
        // "now playing" chip (the one Spotify gets into): the session needs a
        // tap-target (sessionActivity) AND its position updates need a valid
        // elapsedRealtime stamp so the system can extrapolate the progress
        // bar while we're not actively emitting updates. See updateMediaSession
        // for the second half.
        mediaSession = MediaSessionCompat(this, "SendSpinTV").apply {
            setCallback(mediaSessionCallback)

            // Tap-target: opens MainActivity. Without this the chip either
            // doesn't render or renders but does nothing on click.
            val tapIntent = PendingIntent.getActivity(
                this@PlaybackService, 0,
                Intent(this@PlaybackService, MainActivity::class.java)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP),
                PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
            )
            setSessionActivity(tapIntent)

            // Legacy flags — redundant on API 28+ but defensive for older
            // TV firmware that's still out in the wild.
            @Suppress("DEPRECATION")
            setFlags(
                MediaSessionCompat.FLAG_HANDLES_MEDIA_BUTTONS
                    or MediaSessionCompat.FLAG_HANDLES_TRANSPORT_CONTROLS
            )

            // Tell the system this is a REMOTE music session (MA controls
            // the physical audio out; we only visualize + pass through
            // transport commands). Two effects worth flagging:
            //   a) AudioAttributes on the session become
            //      usage=USAGE_MEDIA, content=CONTENT_TYPE_MUSIC — Google TV's
            //      ambient-mode filter uses this to decide "this is a music
            //      session worth surfacing."
            //   b) The VolumeProvider gives ambient UIs a rendered volume
            //      slider and a target for remote-volume key events;
            //      sessions with max=0 are often filtered out as "not
            //      really playing anything controllable."
            setPlaybackToRemote(volumeProvider)

            isActive = false
        }

        // Expose session token for TV launcher discovery
        sessionToken = mediaSession!!.sessionToken

        // Start foreground with initial notification. Defensive on API 31+:
        // the platform refuses an FGS start from a background context (and on
        // Android 15 from BOOT_COMPLETED — BootReceiver already skips that
        // path) with ForegroundServiceStartNotAllowedException. Crashing the
        // process there buys nothing; log it and stop cleanly instead. The
        // player registers next time the app is opened in the foreground.
        try {
            startForeground(NOTIFICATION_ID, buildNotification(SendspinClient.MetadataState()))
        } catch (e: IllegalStateException) {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S &&
                e is ForegroundServiceStartNotAllowedException
            ) {
                SpinLog.w(TAG, "Foreground start not allowed from this context — stopping service", e)
                stopSelf()
                return
            }
            throw e
        }

        // Create and start the SendSpin client under the user-set (or default)
        // player name, and watch for renames from Settings.
        startClient(vizPrefs.effectivePlayerName())
        vizPrefs.registerListener(prefsListener)

        // Keep the PlaybackState fresh independent of server/state arrival.
        // Music Assistant only pushes server/state on track change, so
        // metadata.isPlaying can be stuck at whatever the initial value
        // was for minutes while audio is actually flowing. Re-pushing the
        // state on a ~1.5s cadence lets the Google TV ambient chip and
        // the TV launcher's "Now Playing" row both stay accurate. Source
        // of truth for playing/paused: binary audio frames arriving.
        scope.launch {
            while (true) {
                kotlinx.coroutines.delay(1_500)
                refreshPlaybackStateFromLiveAudio()
            }
        }
    }

    /**
     * Build + start a SendspinClient advertising [deviceName], and attach the
     * per-client flow collectors in a fresh [clientScope].
     */
    private fun startClient(deviceName: String) {
        val c = SendspinClient(applicationContext, deviceName = deviceName, softwareVersion = BuildConfig.VERSION_NAME)
        client = c
        if (BuildConfig.SENDSPIN_HOST.isNotBlank()) {
            // Compile-time dev override: dial a fixed host instead of advertising
            // (spec forbids mixing client-initiated discovery with advertising).
            c.startForOutboundOverride(BuildConfig.SENDSPIN_HOST, BuildConfig.SENDSPIN_PORT)
        } else {
            // Server-initiated only: advertise `_sendspin._tcp` and accept MA's dial.
            c.start()
        }
        launchClientCollectors(c)
    }

    /**
     * Tear down the current client and rebuild it under [deviceName]. The
     * client_id (persisted, SendspinClientId) is unchanged, so the fresh hello renames
     * the existing MA player in place rather than creating a duplicate.
     * MainActivity re-wires its callbacks onto the new instance in onResume.
     */
    private fun restartClient(deviceName: String) {
        clientScope.cancel()
        clientScope = CoroutineScope(Dispatchers.Main + Job())
        try {
            client.stop()
        } catch (e: Exception) {
            SpinLog.w(TAG, "Error stopping client for rename: ${e.message}")
        }
        startClient(deviceName)
    }

    /** Collectors bound to one client instance; cancelled on [restartClient]. */
    private fun launchClientCollectors(c: SendspinClient) {
        // Observe metadata changes
        clientScope.launch {
            c.metadata.collectLatest { metadata ->
                updateMediaSession(metadata)
                updateNotification(metadata)
            }
        }

        // Observe binary artwork@v1 (album art). Once artwork@v1 is negotiated MA
        // sends the cover as binary frames, not artwork_url — decode those bytes
        // into cachedArtwork (downsampled) for the MediaSession + notification,
        // replacing the HTTP fetch. Empty/cleared frame → null → drop the art.
        clientScope.launch {
            c.artwork.collectLatest { bytes ->
                val bitmap = if (bytes != null) {
                    withContext(Dispatchers.IO) { decodeDownsampledBitmap(bytes, maxDim = ARTWORK_MAX_PX) }
                } else null
                // Mark that binary art now owns the cache so the artwork_url path
                // doesn't fight it (see updateNotification).
                artworkFromBinary = bytes != null
                cachedArtwork = bitmap
                // Deliberately NO recycle() of the old bitmap: it has been handed
                // to MediaMetadata/Notification, whose binder serialization can
                // still be reading it on another thread — recycling here was a
                // live SIGABRT ("cannot access an invalid/free'd bitmap").
                // Since API 26 bitmap pixels are heap-allocated and reclaimed by
                // GC, so dropping the reference is both safe and sufficient.
                val metadata = c.metadata.value
                updateMediaSession(metadata)
                notifySafely(metadata)
            }
        }

        // Mirror MA's controller state (volume) into the VolumeProvider so
        // the system UI's volume slider stays accurate even when volume is
        // changed from the MA side (another client, app, or physical knob).
        clientScope.launch {
            c.controllerState.collectLatest { ctl ->
                val v = ctl.volume.coerceIn(0, 100)
                if (v != volumeProvider.currentVolume) {
                    volumeProvider.currentVolume = v
                }
            }
        }
    }

    private fun refreshPlaybackStateFromLiveAudio() {
        val session = mediaSession ?: return
        val metadata = client.metadata.value

        // Authoritative: are we actually receiving audio right now?
        val audioFlowing = client.isReceivingAudio()
        val isPlaying = audioFlowing || metadata.isPlaying
        val state = when {
            isPlaying -> PlaybackStateCompat.STATE_PLAYING
            metadata.title != null -> PlaybackStateCompat.STATE_PAUSED
            else -> PlaybackStateCompat.STATE_NONE
        }

        // Only push if the active flag + state would change — avoid churn.
        session.isActive = metadata.title != null || audioFlowing

        // Extrapolate position locally: MA gave us progressMs at some point;
        // if we're playing, assume it advanced by the time since then.
        val position = metadata.progressMs + if (isPlaying && metadata.progressMs > 0) {
            // rough — MA doesn't ship deltas, but ambient UIs only need a
            // plausible moving number. The 4-arg setState's updateTime lets
            // the system do proper extrapolation from here forward.
            0L
        } else 0L

        session.setPlaybackState(
            PlaybackStateCompat.Builder()
                .setState(
                    state,
                    position,
                    if (isPlaying) 1f else 0f,
                    android.os.SystemClock.elapsedRealtime(),
                )
                .setActions(
                    PlaybackStateCompat.ACTION_PLAY or
                    PlaybackStateCompat.ACTION_PAUSE or
                    PlaybackStateCompat.ACTION_PLAY_PAUSE or
                    PlaybackStateCompat.ACTION_SKIP_TO_NEXT or
                    PlaybackStateCompat.ACTION_SKIP_TO_PREVIOUS or
                    PlaybackStateCompat.ACTION_STOP
                )
                .build()
        )
    }

    override fun onGetRoot(
        clientPackageName: String,
        clientUid: Int,
        rootHints: Bundle?
    ): BrowserRoot {
        return BrowserRoot("sendspin_root", null)
    }

    override fun onLoadChildren(
        parentId: String,
        result: Result<MutableList<MediaBrowserCompat.MediaItem>>
    ) {
        result.sendResult(mutableListOf())
    }

    override fun onBind(intent: Intent?): IBinder? {
        // MediaBrowserService binding for TV launcher / external clients
        val superBinder = super.onBind(intent)
        if (superBinder != null) return superBinder
        // Local binding for our activity
        return binder
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        // onCreate bailed out (foreground start refused) — no client exists.
        if (!::client.isInitialized) return START_NOT_STICKY
        when (intent?.action) {
            ACTION_PLAY -> client.sendCommand("play")
            ACTION_PAUSE -> client.sendCommand("pause")
            ACTION_NEXT -> client.sendCommand("next")
            ACTION_PREVIOUS -> client.sendCommand("previous")
        }
        return START_STICKY
    }

    override fun onDestroy() {
        vizPrefs.unregisterListener(prefsListener)
        clientScope.cancel()
        scope.cancel()
        mediaSession?.release()
        if (::client.isInitialized) client.stop()
        wifiLock.release()
        super.onDestroy()
    }

    private fun createNotificationChannel() {
        val channel = NotificationChannel(
            CHANNEL_ID,
            "SpinViz Playback",
            NotificationManager.IMPORTANCE_LOW
        ).apply {
            description = "Music playback controls"
            setShowBadge(false)
        }
        val notificationManager = getSystemService(NotificationManager::class.java)
        notificationManager.createNotificationChannel(channel)
    }

    /**
     * Volume provider that forwards MA volume changes via the existing
     * "volume" command + reflects MA's reported volume back to the system.
     * MA uses a 0-100 scale natively.
     */
    private val volumeProvider = object : VolumeProviderCompat(
        VOLUME_CONTROL_ABSOLUTE, /* maxVolume = */ 100, /* currentVolume = */ 50,
    ) {
        override fun onSetVolumeTo(volume: Int) {
            val clamped = volume.coerceIn(0, 100)
            client.sendCommand("volume", volume = clamped)
            currentVolume = clamped
        }
        override fun onAdjustVolume(direction: Int) {
            // direction: -1, 0, +1. Step by 5 for snappier remote vol keys.
            val step = 5 * direction
            val target = (currentVolume + step).coerceIn(0, 100)
            client.sendCommand("volume", volume = target)
            currentVolume = target
        }
    }

    private val mediaSessionCallback = object : MediaSessionCompat.Callback() {
        override fun onPlay() { client.sendCommand("play") }
        override fun onPause() { client.sendCommand("pause") }
        override fun onStop() { client.sendCommand("stop") }
        override fun onSkipToNext() { client.sendCommand("next") }
        override fun onSkipToPrevious() { client.sendCommand("previous") }
    }

    /**
     * Stable per-track identifier derived from title + artist. Falls back to
     * a static id when nothing is playing so the session still has a non-null
     * MEDIA_ID (some Google TV firmware requires it to surface the chip).
     */
    private fun mediaIdFor(metadata: SendspinClient.MetadataState): String {
        val seed = "${metadata.title ?: ""}|${metadata.artist ?: ""}|${metadata.album ?: ""}"
        return if (seed.length > 2) "spinviz:" + seed.hashCode().toUInt().toString(16)
        else "spinviz:idle"
    }

    private fun updateMediaSession(metadata: SendspinClient.MetadataState) {
        val session = mediaSession ?: return

        // MA only sends full metadata at track boundaries — progress-only
        // server/state updates during a track carry no title. If we join
        // mid-track (fresh app install, service restart), we may never
        // see the title for the current track. In that case show an
        // intentional "Playing…" placeholder rather than our app name
        // ("SpinViz" in a track card reads like the app is stuck).
        val displayTitle = metadata.title ?: if (client.isReceivingAudio()) "Playing…" else "SpinViz"
        val displayArtist = metadata.artist ?: ""

        session.isActive = metadata.title != null || client.isReceivingAudio()

        val builder = MediaMetadataCompat.Builder()
            .putString(MediaMetadataCompat.METADATA_KEY_TITLE, displayTitle)
            .putString(MediaMetadataCompat.METADATA_KEY_ARTIST, displayArtist)
            .putString(MediaMetadataCompat.METADATA_KEY_ALBUM, metadata.album ?: "")
            .putString(MediaMetadataCompat.METADATA_KEY_DISPLAY_TITLE, displayTitle)
            .putString(MediaMetadataCompat.METADATA_KEY_DISPLAY_SUBTITLE, displayArtist)
            .putLong(MediaMetadataCompat.METADATA_KEY_DURATION, metadata.durationMs)
            // Stable per-track id lets the system dedupe updates and detect
            // track changes. Google TV uses this to animate the chip's
            // transitions between tracks rather than replacing wholesale.
            .putString(
                MediaMetadataCompat.METADATA_KEY_MEDIA_ID,
                mediaIdFor(metadata),
            )

        metadata.artworkUrl?.let { url ->
            builder.putString(MediaMetadataCompat.METADATA_KEY_ALBUM_ART_URI, url)
            builder.putString(MediaMetadataCompat.METADATA_KEY_ART_URI, url)
            builder.putString(MediaMetadataCompat.METADATA_KEY_DISPLAY_ICON_URI, url)
        }
        val safeArt = cachedArtwork?.takeIf { !it.isRecycled && it.width > 0 && it.height > 0 }
        safeArt?.let {
            builder.putBitmap(MediaMetadataCompat.METADATA_KEY_ALBUM_ART, it)
            builder.putBitmap(MediaMetadataCompat.METADATA_KEY_ART, it)
        }
        // Platform MediaMetadata.Builder.scaleBitmap throws
        // IllegalArgumentException("width and height must be > 0") on a
        // zero-dimension bitmap (observed live: artwork frame mis-parse → crash
        // on main). A bad image must never take the app down: retry once
        // without the bitmap, and log.
        try {
            session.setMetadata(builder.build())
        } catch (e: Exception) {
            SpinLog.w(TAG, "MediaSession.setMetadata failed with artwork (${e.message}) — retrying without art")
            if (safeArt != null) {
                cachedArtwork = null
                val plain = MediaMetadataCompat.Builder(builder.build())
                    .putBitmap(MediaMetadataCompat.METADATA_KEY_ALBUM_ART, null)
                    .putBitmap(MediaMetadataCompat.METADATA_KEY_ART, null)
                try {
                    session.setMetadata(plain.build())
                } catch (e2: Exception) {
                    SpinLog.w(TAG, "MediaSession.setMetadata failed without artwork: ${e2.message}")
                }
            }
        }

        // Update playback state
        val state = if (metadata.isPlaying) {
            PlaybackStateCompat.STATE_PLAYING
        } else {
            PlaybackStateCompat.STATE_PAUSED
        }
        session.setPlaybackState(
            PlaybackStateCompat.Builder()
                // 4-arg setState includes the update-time. Without it the
                // system assumes the position was last valid at time zero,
                // and the progress bar on Google TV ambient either sits
                // frozen or doesn't render at all.
                .setState(
                    state,
                    metadata.progressMs,
                    if (metadata.isPlaying) 1f else 0f,
                    android.os.SystemClock.elapsedRealtime(),
                )
                .setActions(
                    PlaybackStateCompat.ACTION_PLAY or
                    PlaybackStateCompat.ACTION_PAUSE or
                    PlaybackStateCompat.ACTION_PLAY_PAUSE or
                    PlaybackStateCompat.ACTION_SKIP_TO_NEXT or
                    PlaybackStateCompat.ACTION_SKIP_TO_PREVIOUS or
                    PlaybackStateCompat.ACTION_STOP
                )
                .build()
        )
    }

    private fun updateNotification(metadata: SendspinClient.MetadataState) {
        // Load artwork in background if URL changed — but only when the binary
        // artwork@v1 channel hasn't already supplied art (it's preferred).
        val artworkUrl = metadata.artworkUrl
        if (!artworkFromBinary && artworkUrl != null && artworkUrl != cachedArtworkUrl) {
            cachedArtworkUrl = artworkUrl
            scope.launch(Dispatchers.IO) {
                val bitmap = fetchDownsampledBitmap(artworkUrl, maxDim = ARTWORK_MAX_PX)
                if (bitmap != null) {
                    // No recycle() of the old bitmap — it may still be referenced
                    // by an in-flight MediaSession/notification binder write (the
                    // live use-after-recycle SIGABRT). API 26+ bitmaps are
                    // GC-managed heap allocations; dropping the reference is enough,
                    // and these are downsampled to ARTWORK_MAX_PX anyway.
                    cachedArtwork = bitmap

                    notifySafely(metadata)
                    updateMediaSession(metadata)
                }
            }
        }

        notifySafely(metadata)
    }

    /**
     * Post the media notification; a bad/corrupt artwork bitmap in the
     * notification extras must never crash the service.
     */
    private fun notifySafely(metadata: SendspinClient.MetadataState) {
        val nm = getSystemService(NotificationManager::class.java)
        try {
            nm.notify(NOTIFICATION_ID, buildNotification(metadata))
        } catch (e: Exception) {
            SpinLog.w(TAG, "Notification update with artwork failed (${e.message}) — dropping art")
            cachedArtwork = null
            try {
                nm.notify(NOTIFICATION_ID, buildNotification(metadata))
            } catch (_: Exception) {}
        }
    }

    /**
     * Fetch artwork with a hard timeout and downsample to [maxDim] on each side.
     *
     * Music-service artwork is often >2000px — storing that at full resolution in
     * a MediaSession and notification is both wasteful and a real OOM vector on
     * low-memory TV hardware (Kitchen BRAVIA has 4GB total).
     */
    private fun fetchDownsampledBitmap(url: String, maxDim: Int): Bitmap? {
        return try {
            val raw = (URL(url).openConnection() as HttpURLConnection).run {
                connectTimeout = 5_000
                readTimeout = 10_000
                requestMethod = "GET"
                inputStream.use { it.readBytes() }
            }

            // First pass: read bounds only to compute inSampleSize.
            val boundsOpts = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            BitmapFactory.decodeByteArray(raw, 0, raw.size, boundsOpts)
            if (boundsOpts.outWidth <= 0 || boundsOpts.outHeight <= 0) {
                SpinLog.w(TAG, "Artwork fetch: undecodable image (${raw.size} bytes)")
                null
            } else {
                val srcMax = max(boundsOpts.outWidth, boundsOpts.outHeight)
                val sample = if (srcMax > maxDim) {
                    var s = 1
                    while (srcMax / (s * 2) >= maxDim) s *= 2
                    s
                } else 1

                val opts = BitmapFactory.Options().apply {
                    inSampleSize = sample
                    inPreferredConfig = Bitmap.Config.RGB_565 // notification icon, alpha not needed
                }
                BitmapFactory.decodeByteArray(raw, 0, raw.size, opts)
                    ?.takeIf { it.width > 0 && it.height > 0 }
            }
        } catch (e: Exception) {
            SpinLog.w(TAG, "Artwork fetch/decode failed: ${e.message}")
            null
        }
    }

    /**
     * Decode raw image bytes (binary artwork@v1) and downsample to [maxDim] per
     * side — same OOM-safety discipline as the HTTP path (TV hardware is memory
     * constrained and music-service art is often >2000px).
     */
    private fun decodeDownsampledBitmap(raw: ByteArray, maxDim: Int): Bitmap? {
        return try {
            val boundsOpts = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            BitmapFactory.decodeByteArray(raw, 0, raw.size, boundsOpts)
            val w = boundsOpts.outWidth
            val h = boundsOpts.outHeight
            if (w <= 0 || h <= 0) {
                SpinLog.w(TAG, "Binary artwork: undecodable image (${raw.size} bytes)")
                null
            } else {
                val srcMax = max(w, h)
                val sample = if (srcMax > maxDim) {
                    var s = 1
                    while (srcMax / (s * 2) >= maxDim) s *= 2
                    s
                } else 1
                val opts = BitmapFactory.Options().apply {
                    inSampleSize = sample
                    inPreferredConfig = Bitmap.Config.RGB_565
                }
                BitmapFactory.decodeByteArray(raw, 0, raw.size, opts)
                    ?.takeIf { it.width > 0 && it.height > 0 }
            }
        } catch (e: Exception) {
            SpinLog.w(TAG, "Binary artwork decode failed: ${e.message}")
            null
        }
    }

    private fun buildNotification(metadata: SendspinClient.MetadataState): Notification {
        val contentIntent = PendingIntent.getActivity(
            this, 0,
            Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )

        val prevIntent = PendingIntent.getService(
            this, 1,
            Intent(this, PlaybackService::class.java).setAction(ACTION_PREVIOUS),
            PendingIntent.FLAG_IMMUTABLE
        )
        val playPauseIntent = PendingIntent.getService(
            this, 2,
            Intent(this, PlaybackService::class.java).setAction(
                if (metadata.isPlaying) ACTION_PAUSE else ACTION_PLAY
            ),
            PendingIntent.FLAG_IMMUTABLE
        )
        val nextIntent = PendingIntent.getService(
            this, 3,
            Intent(this, PlaybackService::class.java).setAction(ACTION_NEXT),
            PendingIntent.FLAG_IMMUTABLE
        )

        val playPauseIcon = if (metadata.isPlaying) {
            android.R.drawable.ic_media_pause
        } else {
            android.R.drawable.ic_media_play
        }

        val style = androidx.media.app.NotificationCompat.MediaStyle()
            .setMediaSession(mediaSession?.sessionToken)
            .setShowActionsInCompactView(0, 1, 2)

        return androidx.core.app.NotificationCompat.Builder(this, CHANNEL_ID)
            .setContentTitle(metadata.title ?: "SpinViz")
            .setContentText(metadata.artist ?: "Waiting for music...")
            .setSubText(metadata.album)
            .setSmallIcon(android.R.drawable.ic_media_play)
            .setLargeIcon(cachedArtwork)
            .setContentIntent(contentIntent)
            .addAction(android.R.drawable.ic_media_previous, "Previous", prevIntent)
            .addAction(playPauseIcon, if (metadata.isPlaying) "Pause" else "Play", playPauseIntent)
            .addAction(android.R.drawable.ic_media_next, "Next", nextIntent)
            .setStyle(style)
            .setOngoing(metadata.isPlaying)
            .setSilent(true)
            .setVisibility(androidx.core.app.NotificationCompat.VISIBILITY_PUBLIC)
            .build()
    }

    companion object {
        private const val TAG = "PlaybackService"
        private const val CHANNEL_ID = "sendspin_playback"
        private const val NOTIFICATION_ID = 1
        // Cap artwork at 512px per side — matches recommended notification icon
        // size and keeps the bitmap under ~500KB even at RGB_565.
        private const val ARTWORK_MAX_PX = 512
        private const val ACTION_PLAY = "com.sendspin.tv.PLAY"
        private const val ACTION_PAUSE = "com.sendspin.tv.PAUSE"
        private const val ACTION_NEXT = "com.sendspin.tv.NEXT"
        private const val ACTION_PREVIOUS = "com.sendspin.tv.PREVIOUS"
    }
}
