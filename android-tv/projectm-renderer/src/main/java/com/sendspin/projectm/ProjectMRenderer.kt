package com.sendspin.projectm

import android.opengl.GLES30
import android.opengl.GLSurfaceView
import android.util.Log
import com.sendspin.logging.FrameStats
import com.sendspin.logging.SpinLog
import com.sendspin.visualizer.BlackFrameDetector
import com.sendspin.visualizer.CalibrationConfig
import com.sendspin.visualizer.CalibrationOverlay
import com.sendspin.visualizer.CalibrationState
import com.sendspin.visualizer.PresetExcludeList
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.atomic.AtomicInteger
import javax.microedition.khronos.egl.EGLConfig
import javax.microedition.khronos.opengles.GL10

class ProjectMRenderer(private val profile: HardwareProfile) : GLSurfaceView.Renderer {

    companion object {
        private const val TAG = "ProjectMRenderer"
        /**
         * Default value for [projectm_set_fps]. Tells libprojectM that each
         * rendered frame represents 1/90 seconds of preset time. At an actual
         * render rate of 60fps this means time-based animations evolve at
         * 60/90 ≈ 67% of real-time — enough to calm down legacy 30fps-authored
         * presets without making modern work feel sluggish.
         */
        const val DEFAULT_ANIMATION_FPS = 90

        // Bound on the PCM hand-off queue. Bursty WebSocket delivery can hand us
        // several chunks between two GL frames; we drain them all per frame, but
        // if the GL thread stalls we cap backlog so we never grow unbounded or
        // feed projectM ancient audio. ~8 chunks ≈ 370ms at 46ms cadence.
        private const val MAX_PCM_QUEUE = 8

        // ---- Runtime dead-preset detection (black-frame sampler) ----
        // Sample cadence for the framebuffer readback. Combined with
        // BlackFrameDetector defaults (3s warmup + 6 consecutive black samples)
        // a dead preset is confirmed after ~7s of solid black WITH music playing.
        private const val BLACK_SAMPLE_INTERVAL_MS = 700L
        // Patch edge length (px) read at each of the three sample points.
        private const val BLACK_PATCH = 8
        // A pixel channel value above this (0-255) counts as "lit".
        private const val BLACK_CHANNEL_MAX = 2
        // PCM peak (out of 32767) above which audio counts as active (~-30dBFS).
        private const val AUDIO_ACTIVE_PEAK = 1000
        /** Calibration trigger: PCM-tap chunk peak above ~-20 dBFS (16-bit) counts as a click. */
        private const val CALIB_TRIGGER_PEAK = 3277
        // Audio is "active" if a loud-enough sample arrived within this window.
        private const val AUDIO_ACTIVE_WINDOW_NS = 2_000_000_000L
    }

    /**
     * If non-null, use this instead of [DEFAULT_ANIMATION_FPS] when initializing
     * projectM. Set by [ProjectMVisualizerRenderer.setAnimationFps] before
     * surface creation if a user preference is present.
     */
    @Volatile
    var animationFpsOverride: Int? = null

    /**
     * Tracks the "intended" preset lock state across the session. True means
     * the engine should stay on whatever preset is currently loaded and never
     * auto-advance; false means the engine cycles every `presetDuration` seconds.
     *
     * We unlock briefly around manual switches (setPlaylistPosition, nextPreset,
     * previousPreset) and then return to whatever this says — not always to
     * locked=true, or we'd silently break Shuffle modes every time the user
     * hand-picked a preset.
     *
     * These "desired*" fields are ALSO the source of truth we re-apply after a
     * GL context loss (onSurfaceCreated re-entry) so shuffle/lock/duration/
     * playlist survive the surface being torn down and recreated.
     */
    @Volatile
    private var desiredLocked = true
    @Volatile
    private var desiredShuffle = false
    @Volatile
    private var desiredPresetDuration = 86400.0
    /** Soft-cut blend seconds (projectM dual-render). */
    @Volatile private var desiredSoftCutSeconds = 0.65
    /** When true, playlist jumps use hardCut (instant switch). */
    @Volatile private var desiredHardCut = false
    // Visual intensity — how strongly the visuals react to the music. Kept
    // independent of animation speed (fps) and preset switch-rate (duration).
    // beatSensitivity feeds projectM's onset response; pcmGain scales the PCM
    // amplitude before it reaches the engine (a second, finer reactivity dial).
    private var desiredBeatSensitivity = 1.0f
    @Volatile private var pcmGain = 1.0f

    // Last playlist directories + position, retained so onSurfaceCreated can
    // restore state after a context loss instead of resetting to the top.
    // A list because Shuffle:All loads each category directory individually,
    // skipping the favorites/ mirror (whose copies otherwise appear as dupes).
    @Volatile
    private var lastLoadedPaths: List<String>? = null
    @Volatile
    private var lastPosition = 0

    /**
     * Normalized `category/stem` ids that must never appear in a playlist —
     * the union of runtime-detected dead presets. Applied as a post-load
     * filter in [doLoad] (the native add is a recursive directory scan and
     * cannot filter). Set/updated by ProjectMVisualizerRenderer from
     * [RuntimeDeadPresets]; safe to swap at any time (next load applies it).
     */
    @Volatile
    var excludedPresetIds: Set<String> = emptySet()

    /**
     * Invoked on the GL thread when the black-frame sampler confirms the
     * current preset renders solid black while music is playing. Receives the
     * playlist item's absolute file path. The renderer has already removed
     * the item from the live playlist and advanced to the next preset when
     * this fires; the wrapper persists the blacklist entry + notifies the UI.
     */
    @Volatile
    var onDeadPresetDetected: ((String) -> Unit)? = null

    // Black-frame sampler state (GL thread only, except lastAudioActiveNs).
    private val blackFrameDetector = BlackFrameDetector()
    private var lastBlackSampleMs = 0L
    private val blackPatchBuf: ByteBuffer =
        ByteBuffer.allocateDirect(BLACK_PATCH * BLACK_PATCH * 4).order(ByteOrder.nativeOrder())
    @Volatile
    private var lastAudioActiveNs = 0L

    private val bridge = ProjectMBridge()

    /** Debug-only latency calibration: overlay state (no-op unless CalibrationConfig.active). */
    private val calibration = CalibrationState { CalibrationConfig.active }
    @Volatile private var lastCalibTapMs = -1e9
    /** Negotiated stream sample rate for calibration chunk-duration math. */
    @Volatile private var streamSampleRate = 48_000

    // Guards pmHandle/plHandle against use-after-free: onDrawFrame holds it per
    // frame while dereferencing the handles, and destroy()/context-loss teardown
    // acquire it before freeing + nulling. This makes destroy() callable from
    // MainActivity.onDestroy (main thread) without racing the GL render loop.
    private val renderLock = Any()

    @Volatile private var pmHandle: Long = 0
    @Volatile private var plHandle: Long = 0
    private var viewportWidth = 0
    private var viewportHeight = 0
    @Volatile var initialized = false
        private set

    // Confirmed profile after GL thread verification
    @Volatile
    var confirmedProfile: HardwareProfile = profile
        private set

    // PCM hand-off: audio/WebSocket thread offers chunks, GL thread drains fully
    // each frame. Bounded so a GL stall can't grow it without limit.
    private class PcmChunk(val samples: ShortArray, val channels: Int)
    private val pcmQueue = ConcurrentLinkedQueue<PcmChunk>()
    private val pcmQueueDepth = AtomicInteger(0)

    // Preset path to load (set before GL init or via reload). Legacy hook; the
    // primary load path today is [loadPresetDirectory] driven by applyShuffleSettings.
    @Volatile
    var presetPath: String? = null

    /**
     * Invoked on the GL thread at the end of [onSurfaceCreated], after any
     * playlist reload. Lets the wrapper refresh UI preset state once the surface
     * (and, on a context-loss re-entry, the restored playlist) is ready — even
     * when the initial load was deferred into surface creation.
     */
    @Volatile
    var onInitialized: (() -> Unit)? = null

    /**
     * Filesystem directory where Milkdrop textures live (jpg/tga). Set this
     * before the GL surface is created so the path is passed to libprojectM
     * right after [nativeCreate]. Presets referencing `sampler_worms`, etc.
     * will resolve here instead of falling back to the default noise sampler.
     */
    var texturesPath: String? = null

    private var lastRenderTime = 0L

    // FPS tracking (informational only, no adaptive scaling)
    private var frameCount = 0
    private var lastFpsTime = 0L
    private var fpsLogCounter = 0
    private val perf = FrameStats(budgetMs = 1000.0 / profile.fpsTarget)
    var currentFps = 0
        private set

    /**
     * Change the projectM time-step divisor at runtime. Larger = slower
     * animation (same smooth paint rate). 60 = real-time for 60fps-authored
     * presets, 90 = ~67% speed (default), 120 = 50% speed (matches legacy
     * 30fps authorial intent). Called from the UI thread; the actual
     * [nativeSetFps] invocation is queued onto the GL thread.
     */
    fun setAnimationFps(fps: Int) {
        animationFpsOverride = fps
        val handle = pmHandle
        if (handle != 0L) {
            bridge.nativeSetFps(handle, fps)
            Log.i(TAG, "animation fps set to $fps (actual render rate unchanged)")
        }
    }

    /**
     * Enable random preset traversal on auto-advance. When false the engine
     * cycles through the playlist in index order, which for our ~9.8k library
     * means you see the same 3 presets over and over because they all live at
     * the top of the sorted file list. Enable for Shuffle VIBE / ALL.
     */
    /**
     * Set visual intensity — how hard the visuals react to the music. This is
     * orthogonal to animation speed ([setAnimationFps]) and preset switch-rate
     * (preset duration), and never touches the render frame rate.
     *
     * @param beatSensitivity projectM onset gain, ~0.3 (calm) .. 1.0 (energetic).
     * @param pcmGain amplitude multiplier applied to PCM before the engine sees
     *   it, ~0.5 (calm) .. 1.0 (full). Applied per-drain on the GL thread.
     */
    fun setIntensity(beatSensitivity: Float, pcmGain: Float) {
        desiredBeatSensitivity = beatSensitivity
        this.pcmGain = pcmGain
        val handle = pmHandle
        if (handle != 0L) {
            bridge.nativeSetBeatSensitivity(handle, beatSensitivity)
        }
        Log.i(TAG, "visual intensity: beatSensitivity=$beatSensitivity pcmGain=$pcmGain")
    }

    fun setShuffle(shuffle: Boolean) {
        desiredShuffle = shuffle
        if (plHandle != 0L) {
            bridge.nativePlaylistSetShuffle(plHandle, shuffle)
            Log.i(TAG, "playlist shuffle = $shuffle")
        }
    }

    fun setPresetLocked(locked: Boolean) {
        desiredLocked = locked
        if (pmHandle != 0L) {
            bridge.nativeSetPresetLocked(pmHandle, locked)
            Log.i(TAG, "preset locked = $locked (auto-advance ${if (locked) "disabled" else "enabled"})")
        }
    }

    /**
     * Scale PCM amplitude in place by [gain] with saturation to Short range.
     * The chunk is consumed exactly once in the drain loop, so mutating its
     * backing array avoids a per-frame allocation on the GL thread.
     */
    private fun applyGain(samples: ShortArray, gain: Float): ShortArray {
        for (i in samples.indices) {
            val v = (samples[i] * gain).toInt()
            samples[i] = when {
                v > Short.MAX_VALUE -> Short.MAX_VALUE
                v < Short.MIN_VALUE -> Short.MIN_VALUE
                else -> v.toShort()
            }
        }
        return samples
    }

    /** Set the negotiated stream sample rate (from onStreamStart). */
    fun setSampleRate(sampleRate: Int) {
        if (sampleRate > 0) streamSampleRate = sampleRate
    }

    fun feedPcm(samples: ShortArray, channels: Int) {
        // Cheap audio-activity probe for the dead-preset sampler: scan a stride
        // of samples for an audible peak. Scans the full chunk (no early break)
        // so a calibration click anywhere in the chunk is seen.
        var peak = 0
        var i = 0
        while (i < samples.size) {
            val v = samples[i].toInt()
            val a = if (v < 0) -v else v
            if (a > peak) peak = a
            if (v > AUDIO_ACTIVE_PEAK || v < -AUDIO_ACTIVE_PEAK) {
                lastAudioActiveNs = System.nanoTime()
                // Keep scanning: peak above is also used by calibration.
            }
            i += 16
        }
        // Debug-only calibration: a PCM-tap click/impulse (above ~-20 dBFS) triggers
        // the projectM overlay on the next GL frame, tapping t_tap here.
        if (CalibrationConfig.active && peak > CALIB_TRIGGER_PEAK && samples.size > 0) {
            val chunkMs = samples.size / channels.coerceAtLeast(1) * 1000.0 / streamSampleRate
            val nowMs = System.nanoTime() / 1_000_000.0
            if (nowMs - lastCalibTapMs > 150.0) {
                lastCalibTapMs = nowMs
                CalibrationConfig.noteTap(nowMs - chunkMs, triggerForNextFrame = true)
            }
        }
        pcmQueue.offer(PcmChunk(samples, channels))
        pcmQueueDepth.incrementAndGet()
        // Trim backlog: drop oldest chunks beyond the cap (GL thread stalled).
        while (pcmQueueDepth.get() > MAX_PCM_QUEUE) {
            if (pcmQueue.poll() != null) {
                pcmQueueDepth.decrementAndGet()
            } else {
                break
            }
        }
    }

    override fun onSurfaceCreated(gl: GL10?, config: EGLConfig?) {
        GLES30.glClearColor(0f, 0f, 0f, 1f)

        // Route libprojectM's internal warnings + errors into Android logcat
        // (tag "ProjectMLib") and into an in-process buffer our capture tool
        // can drain per-preset. WARN and above (level 4+) only.
        bridge.nativeInstallLogCallback(/*minLevel=*/4)
        Log.i(TAG, "libprojectM version: ${bridge.nativeGetProjectMVersion()}")

        // GL-thread confirmation of hardware profile
        confirmedProfile = HardwareProfile.confirmFromGl(profile)
        Log.i(TAG, "Using tier: ${confirmedProfile.tier.displayName} " +
                "(mesh=${confirmedProfile.meshWidth}x${confirmedProfile.meshHeight}, " +
                "render=${confirmedProfile.renderWidth}x${confirmedProfile.renderHeight}, " +
                "fps=${confirmedProfile.fpsTarget})")

        synchronized(renderLock) {
            // Context-loss re-entry: destroy any stale handles before recreating
            // so we don't leak the old projectM instance + playlist. On first
            // creation these are already 0 (no-op).
            if (plHandle != 0L) {
                bridge.nativePlaylistDestroy(plHandle)
                plHandle = 0
                Log.i(TAG, "onSurfaceCreated: destroyed stale playlist before recreate")
            }
            if (pmHandle != 0L) {
                bridge.nativeDestroy(pmHandle)
                pmHandle = 0
                Log.i(TAG, "onSurfaceCreated: destroyed stale projectM before recreate")
            }

            // Create projectM instance (requires active GL context)
            pmHandle = bridge.nativeCreate()
            if (pmHandle == 0L) {
                Log.e(TAG, "Failed to create projectM instance")
                return
            }
            Log.i(TAG, "projectM instance created")

            // Configure parameters from the "desired" state (NOT hardcoded), so a
            // context loss restores shuffle/lock/duration instead of silently
            // resetting the session to locked=true / no-shuffle.
            bridge.nativeSetPresetDuration(pmHandle, desiredPresetDuration)
            bridge.nativeSetSoftCutDuration(pmHandle, desiredSoftCutSeconds)
            bridge.nativeSetHardCutEnabled(pmHandle, false) // beat-driven hard cuts off
            bridge.nativeSetBeatSensitivity(pmHandle, desiredBeatSensitivity)
            bridge.nativeSetPresetLocked(pmHandle, desiredLocked)
            bridge.nativeSetMeshSize(pmHandle, confirmedProfile.meshWidth, confirmedProfile.meshHeight)
            bridge.nativeSetFps(pmHandle, animationFpsOverride ?: DEFAULT_ANIMATION_FPS)

            // Register bundled Milkdrop texture pack (lazily resolved by presets).
            texturesPath?.let { path ->
                bridge.nativeSetTextureSearchPaths(pmHandle, arrayOf(path))
                Log.i(TAG, "texture search path: $path")
            }

            // Create playlist and restore shuffle.
            plHandle = bridge.nativePlaylistCreate(pmHandle)
            bridge.nativePlaylistSetShuffle(plHandle, desiredShuffle)

            // Load presets only if a directory has already been requested. On the
            // very first surface creation this is null (extraction may still be
            // running) — ProjectMVisualizerRenderer defers the initial load until
            // extraction completes, then calls loadPresetDirectory. On a context
            // loss re-entry lastLoadedPath is set, so we reload + restore position.
            val restorePos = lastPosition
            val paths = lastLoadedPaths ?: presetPath?.let { listOf(it) }
            if (paths != null) {
                lastLoadedPaths = paths
                doLoad(paths, restorePos)
            }

            // Set window size (corrected in onSurfaceChanged with real dimensions)
            if (viewportWidth > 0 && viewportHeight > 0) {
                bridge.nativeSetWindowSize(pmHandle, viewportWidth, viewportHeight)
            }
            initialized = true
        }
        lastFpsTime = System.nanoTime()
        lastRenderTime = System.nanoTime()
        perf.reset()
        Log.i(TAG, "projectM initialized")
        onInitialized?.invoke()
    }

    override fun onSurfaceChanged(gl: GL10?, width: Int, height: Int) {
        viewportWidth = width
        viewportHeight = height
        GLES30.glViewport(0, 0, width, height)
        synchronized(renderLock) {
            if (pmHandle != 0L) {
                bridge.nativeSetWindowSize(pmHandle, width, height)
                Log.i(TAG, "Window size set: ${width}x${height}")
            }
        }
    }

    override fun onDrawFrame(gl: GL10?) {
        synchronized(renderLock) {
            val handle = pmHandle
            if (handle == 0L) {
                GLES30.glClear(GLES30.GL_COLOR_BUFFER_BIT)
                return
            }

            val now = System.nanoTime()

            // Drain the entire PCM backlog into projectM so no chunk is dropped
            // between frames (bursty WS delivery previously overwrote a single slot).
            val gain = pcmGain
            var chunk = pcmQueue.poll()
            while (chunk != null) {
                pcmQueueDepth.decrementAndGet()
                val samples = if (gain != 1.0f) applyGain(chunk.samples, gain) else chunk.samples
                bridge.nativeAddPcmInt16(handle, samples, samples.size / chunk.channels, chunk.channels)
                chunk = pcmQueue.poll()
            }

            // Render
            bridge.nativeRenderFrame(handle)

            // Debug-only latency calibration overlay into the default FBO, after
            // projectM's frame and before the implicit swap (release: active=false).
            // projectM owns beat detection internally (no exposed beat scalar), so the
            // overlay is driven by the PCM-tap clap/click trigger recorded in feedPcm.
            if (CalibrationConfig.active) {
                CalibrationOverlay.drawIfActive(
                    calibration, viewportWidth, viewportHeight,
                    System.nanoTime() / 1_000_000.0,
                )
            }

            // 5 s frame-time histogram (docs/BLACK-SCREEN-TRIAGE-2026-12-28.md §5).
            // Wall time between onDrawFrame entries: vsync wait + submit.
            val perfSnap = perf.onFrame(now / 1_000_000.0)
            if (perfSnap != null) {
                val pos = if (plHandle != 0L) bridge.nativePlaylistGetPosition(plHandle) else -1
                val rawPath = if (plHandle != 0L && pos >= 0) bridge.nativePlaylistGetItem(plHandle, pos) else null
                SpinLog.i(
                    FrameStats.TAG,
                    perfSnap.line(
                        engine = "projectm",
                        scene = FrameStats.sanitizeScene(rawPath ?: "none", stripExtension = false),
                        drawable = "${viewportWidth}x$viewportHeight",
                        // projectM has its own built-in render pipeline; no ShaderPost graph.
                        post = false,
                    ),
                )
            }

            // Runtime dead-preset detection (only while shuffle auto-advance is
            // on — a hand-picked, locked preset is never auto-skipped).
            maybeDetectDeadPreset()

            // FPS tracking (informational)
            frameCount++
            val elapsed = (now - lastFpsTime) / 1_000_000_000.0
            if (elapsed >= 1.0) {
                currentFps = (frameCount / elapsed).toInt()
                frameCount = 0
                lastFpsTime = now
                // Periodic render-rate telemetry (every 5s) so sustained fps is
                // measurable from logcat during on-device perf runs.
                fpsLogCounter++
                if (fpsLogCounter >= 5) {
                    fpsLogCounter = 0
                    Log.i(TAG, "render fps=$currentFps " +
                            "(surface=${viewportWidth}x${viewportHeight}, tier=${confirmedProfile.tier.displayName})")
                }
            }
        }
    }

    /**
     * Black-frame sampler (GL thread, called from [onDrawFrame] with
     * [renderLock] held, right after the frame was rendered into the default
     * framebuffer). Every [BLACK_SAMPLE_INTERVAL_MS] it reads three tiny
     * pixel patches; if the current preset stays pure black across enough
     * consecutive samples WITH music playing (see [BlackFrameDetector]), the
     * preset is confirmed dead: it is removed from the live playlist, the
     * engine advances to the next preset, and [onDeadPresetDetected] fires so
     * the wrapper can persist the blacklist entry.
     *
     * Cost when idle: three 8×8 glReadPixels every 700ms — negligible next to
     * a full projectM frame, and skipped entirely while audio is silent or a
     * preset is locked.
     */
    private fun maybeDetectDeadPreset() {
        if (desiredLocked) return // shuffle off / user-picked preset: never auto-skip
        if (plHandle == 0L || viewportWidth <= 0 || viewportHeight <= 0) return
        val nowMs = System.nanoTime() / 1_000_000L
        if (nowMs - lastBlackSampleMs < BLACK_SAMPLE_INTERVAL_MS) return
        lastBlackSampleMs = nowMs

        val audioActive = (System.nanoTime() - lastAudioActiveNs) < AUDIO_ACTIVE_WINDOW_NS
        if (!audioActive) {
            // No evidence can accumulate in silence — feed the detector so it
            // resets its count, but skip the GPU readback entirely.
            val pos = bridge.nativePlaylistGetPosition(plHandle)
            val path = bridge.nativePlaylistGetItem(plHandle, pos) ?: return
            blackFrameDetector.sample(path, nowMs, isBlack = false, audioActive = false)
            return
        }

        val pos = bridge.nativePlaylistGetPosition(plHandle)
        val path = bridge.nativePlaylistGetItem(plHandle, pos) ?: return
        val isBlack = samplePatchesAllBlack()
        if (!blackFrameDetector.sample(path, nowMs, isBlack = isBlack, audioActive = true)) return

        Log.w(TAG, "DEAD PRESET: solid black with music playing — skipping + blacklisting: $path")
        // Remove the dead entry from the live playlist so this session's
        // shuffle can't revisit it, then advance (hard cut — we're leaving a
        // black screen; there is nothing to crossfade from).
        bridge.nativePlaylistRemove(plHandle, pos)
        if (bridge.nativePlaylistSize(plHandle) > 0) {
            bridge.nativeSetPresetLocked(pmHandle, false)
            lastPosition = bridge.nativePlaylistNext(plHandle, true)
            bridge.nativeSetPresetLocked(pmHandle, desiredLocked)
        }
        onDeadPresetDetected?.invoke(path)
    }

    /** Read three small framebuffer patches; true if every pixel is near-black. */
    private fun samplePatchesAllBlack(): Boolean {
        val w = viewportWidth
        val h = viewportHeight
        val patch = BLACK_PATCH
        // Center, upper-left third, lower-right third — cheap spatial spread
        // that catches presets rendering only in a corner or an edge band.
        val points = intArrayOf(
            w / 2, h / 2,
            w / 4, h / 4,
            (w * 3) / 4, (h * 3) / 4,
        )
        var p = 0
        while (p < points.size) {
            val x = (points[p] - patch / 2).coerceIn(0, maxOf(0, w - patch))
            val y = (points[p + 1] - patch / 2).coerceIn(0, maxOf(0, h - patch))
            blackPatchBuf.clear()
            GLES30.glReadPixels(x, y, patch, patch, GLES30.GL_RGBA, GLES30.GL_UNSIGNED_BYTE, blackPatchBuf)
            val n = patch * patch * 4
            var i = 0
            while (i < n) {
                // Check R, G, B; skip A.
                if ((blackPatchBuf.get(i).toInt() and 0xFF) > BLACK_CHANNEL_MAX ||
                    (blackPatchBuf.get(i + 1).toInt() and 0xFF) > BLACK_CHANNEL_MAX ||
                    (blackPatchBuf.get(i + 2).toInt() and 0xFF) > BLACK_CHANNEL_MAX
                ) {
                    return false
                }
                i += 4
            }
            p += 2
        }
        return true
    }

    fun loadPresetDirectory(path: String) = loadPresetDirectories(listOf(path))

    /**
     * Load a playlist from multiple directories (each scanned recursively).
     * Used by Shuffle:All to add every category directory EXCEPT the
     * favorites/ mirror, whose copies otherwise show up as duplicates of
     * their originals in the shuffle pool and the browser list.
     */
    fun loadPresetDirectories(paths: List<String>) {
        // A user-driven directory change starts at the top of the new list.
        lastLoadedPaths = paths
        lastPosition = 0
        synchronized(renderLock) {
            if (plHandle == 0L) {
                // Surface not up yet — onSurfaceCreated will load lastLoadedPaths.
                Log.i(TAG, "loadPresetDirectories deferred (surface not ready): $paths")
                return
            }
            doLoad(paths, 0)
        }
    }

    /** Clear + repopulate the playlist and seek. Caller must hold [renderLock]. */
    private fun doLoad(paths: List<String>, position: Int) {
        bridge.nativePlaylistClear(plHandle)
        var count = 0
        for (path in paths) {
            count += bridge.nativePlaylistAddPath(plHandle, path, true, false)
        }
        val removed = removeExcludedPresets()
        count = bridge.nativePlaylistSize(plHandle)
        if (count == 0) {
            Log.w(TAG, "loadPresetDirectories: 0 presets loaded from $paths")
            lastPosition = 0
            return
        }
        Log.i(TAG, "Loaded $count presets from ${paths.size} dir(s)" +
                (if (removed > 0) " ($removed dead excluded)" else ""))
        val pos = position.coerceIn(0, count - 1)
        bridge.nativePlaylistSetPosition(plHandle, pos, false)
        lastPosition = pos
        blackFrameDetector.reset()
    }

    /**
     * Strip runtime-blacklisted presets from the freshly-loaded playlist.
     * The native add is a recursive scan with no filter hook, so we walk the
     * playlist once right after loading (before playback references any
     * position) and remove matches back-to-front to keep indices valid.
     * Caller must hold [renderLock]. Returns the number removed.
     */
    private fun removeExcludedPresets(): Int {
        val excluded = excludedPresetIds
        if (excluded.isEmpty()) return 0
        var removed = 0
        val size = bridge.nativePlaylistSize(plHandle)
        for (i in size - 1 downTo 0) {
            val item = bridge.nativePlaylistGetItem(plHandle, i) ?: continue
            if (presetIdForPath(item) in excluded) {
                if (bridge.nativePlaylistRemove(plHandle, i)) removed++
            }
        }
        return removed
    }

    /**
     * Convert a playlist item's absolute path to the `category/stem` id format
     * used by the exclude lists (parent directory name + filename sans .milk).
     */
    private fun presetIdForPath(path: String): String {
        val file = File(path)
        val category = file.parentFile?.name ?: ""
        return PresetExcludeList.normalize("$category/${file.nameWithoutExtension}")
    }

    fun nextPreset() {
        synchronized(renderLock) {
            if (plHandle == 0L) {
                Log.w(TAG, "nextPreset: playlist not initialized")
                return
            }
            bridge.nativeSetPresetLocked(pmHandle, false)
            val pos = bridge.nativePlaylistNext(plHandle, desiredHardCut)
            // Restore the caller-desired lock state, not always true.
            bridge.nativeSetPresetLocked(pmHandle, desiredLocked)
            lastPosition = pos
            Log.i(TAG, "nextPreset hardCut=$desiredHardCut -> position $pos / ${bridge.nativePlaylistSize(plHandle)}")
        }
    }

    fun previousPreset() {
        synchronized(renderLock) {
            if (plHandle == 0L) {
                Log.w(TAG, "previousPreset: playlist not initialized")
                return
            }
            bridge.nativeSetPresetLocked(pmHandle, false)
            val pos = bridge.nativePlaylistPrevious(plHandle, desiredHardCut)
            bridge.nativeSetPresetLocked(pmHandle, desiredLocked)
            lastPosition = pos
            Log.i(TAG, "previousPreset hardCut=$desiredHardCut -> position $pos / ${bridge.nativePlaylistSize(plHandle)}")
        }
    }

    val playlistSize: Int
        get() = if (plHandle != 0L) bridge.nativePlaylistSize(plHandle) else 0

    val currentPosition: Int
        get() = if (plHandle != 0L) bridge.nativePlaylistGetPosition(plHandle) else 0

    fun getPresetName(index: Int): String? {
        if (plHandle == 0L) return null
        return bridge.nativePlaylistGetItem(plHandle, index)
    }

    fun setPresetDuration(seconds: Double) {
        desiredPresetDuration = seconds
        if (pmHandle == 0L) return
        bridge.nativeSetPresetDuration(pmHandle, seconds)
    }

    /**
     * Soft-cut duration for blended preset transitions. When [hardCut] is true
     * (or [seconds] ≤ 0), jumps use an instant switch; otherwise both presets
     * are rendered and blended over [seconds].
     */
    fun setSoftCutDuration(seconds: Double, hardCut: Boolean = false) {
        desiredSoftCutSeconds = seconds.coerceIn(0.0, 5.0)
        desiredHardCut = hardCut || seconds <= 0.0
        if (pmHandle == 0L) return
        // projectM still wants a positive soft-cut duration even when we hard-cut
        // individual jumps — keep a small floor so automatic soft cuts work if enabled.
        val applied = if (desiredHardCut) 0.01 else desiredSoftCutSeconds.coerceAtLeast(0.05)
        bridge.nativeSetSoftCutDuration(pmHandle, applied)
        Log.i(TAG, "softCut=${desiredSoftCutSeconds}s hardCut=$desiredHardCut")
    }

    fun setPlaylistPosition(index: Int) {
        synchronized(renderLock) {
            if (plHandle == 0L) return
            bridge.nativeSetPresetLocked(pmHandle, false) // unlock to allow switch
            // Soft cut by default — hardCut was the abrupt black-frame feel.
            val result = bridge.nativePlaylistSetPosition(plHandle, index, desiredHardCut)
            // Return to the caller's desired lock state — NOT always true.
            bridge.nativeSetPresetLocked(pmHandle, desiredLocked)
            lastPosition = bridge.nativePlaylistGetPosition(plHandle)
            Log.i(TAG, "setPlaylistPosition($index) hardCut=$desiredHardCut -> result=$result, size=$playlistSize")
        }
    }

    /**
     * Free native handles. Safe to call from any thread: [renderLock] serializes
     * with the GL render loop so onDrawFrame can never dereference a freed handle.
     *
     * NOTE: when invoked from the main thread during Activity teardown the GL
     * context is not current, so libprojectM's GL objects leak — but the process
     * is exiting/recreating anyway and the EGL context teardown reclaims them.
     * The win is eliminating the use-after-free crash on exit.
     */
    fun destroy() {
        synchronized(renderLock) {
            if (plHandle != 0L) {
                bridge.nativePlaylistDestroy(plHandle)
                plHandle = 0
            }
            if (pmHandle != 0L) {
                bridge.nativeDestroy(pmHandle)
                pmHandle = 0
            }
            initialized = false
        }
        pcmQueue.clear()
        pcmQueueDepth.set(0)
    }
}
