package com.sendspin.projectm

import android.content.Context
import android.os.Handler
import android.os.Looper
import android.util.Log
import android.view.View
import com.sendspin.visualizer.PresetInfo
import com.sendspin.visualizer.VisualizerRenderer
import kotlinx.coroutines.flow.StateFlow
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder

class ProjectMVisualizerRenderer(
    context: Context,
    private val profile: HardwareProfile,
    /** Preferred pack for first extract / upgrades. Default starter. */
    preferredPack: () -> PresetPack = { PresetPack.STARTER },
) : VisualizerRenderer {

    companion object {
        private const val TAG = "ProjectMVizRenderer"
    }

    private val glSurfaceView: ProjectMSurfaceView
    private val pmRenderer: ProjectMRenderer
    private val presetExtractor: PresetExtractor
    private val moodManager: MoodPresetManager
    private val mainHandler = Handler(Looper.getMainLooper())

    // Callback for UI updates after preset changes on GL thread
    override var onPresetChanged: ((PresetInfo) -> Unit)? = null

    /**
     * Invoked on the main thread after a real playlist/directory load finishes
     * (not on ordinary preset changes / auto-advance). The browser uses this to
     * reconcile its structural list against the freshly loaded playlist.
     */
    var onPlaylistLoaded: ((Long) -> Unit)? = null

    /**
     * Observable asset-extraction state. On first launch (or after a preset
     * VERSION bump) extraction copies ~9.8k files off the main thread and this
     * flow reports progress; the UI can render a loading indicator until it
     * reaches [ExtractionState.Complete]. Warm starts flip to Complete almost
     * immediately.
     */
    val extractionState: StateFlow<ExtractionState> get() = presetExtractor.state

    // Gate for deferring GL work until asset extraction has finished. Public
    // methods that load a playlist funnel through [whenReady]; if extraction is
    // still running the action is stored and replayed on completion. This makes
    // the renderer tolerate being constructed + driven before extraction ends.
    private val readyLock = Any()
    private var presetsReady = false
    private var pendingAction: (() -> Unit)? = null

    // Track preset render failures (rapid unintended switches indicate shader compile failure)
    private var lastPresetSwitchTime = 0L
    private var lastPresetName = ""
    private val RAPID_SWITCH_THRESHOLD_MS = 500L

    // Runtime dead-preset blacklist (persisted in filesDir). Fed by the
    // renderer's black-frame sampler; consumed as a post-load playlist filter
    // and unioned into PresetExtractor's exclude list on re-extraction.
    private val runtimeDeadPresets = RuntimeDeadPresets(context)
    private val deadPresetWorker = java.util.concurrent.Executors.newSingleThreadExecutor { r ->
        Thread(r, "DeadPresetWriter").apply { isDaemon = true }
    }

    init {
        presetExtractor = PresetExtractor(context, preferredPack = preferredPack)
        moodManager = MoodPresetManager(presetExtractor.presetsDir)

        // Create GL surface. Texture path is a deterministic cache dir and is
        // registered lazily by libprojectM, so it's safe to set now even before
        // extraction populates it. presetPath is intentionally left null so the
        // GL thread does NOT scan an empty directory at surface creation — the
        // initial playlist load is deferred until extraction completes (see below).
        glSurfaceView = ProjectMSurfaceView(context, profile)
        pmRenderer = glSurfaceView.renderer
        pmRenderer.texturesPath = presetExtractor.texturesDir.absolutePath

        // Refresh UI preset state whenever the surface finishes (re)initializing
        // with a populated playlist — covers the deferred initial load landing in
        // onSurfaceCreated and playlist restore after a GL context loss.
        pmRenderer.onInitialized = {
            if (pmRenderer.playlistSize > 0) {
                // A GL context-loss reload rebuilds the playlist in place; the
                // cached snapshot may be stale.
                markPlaylistChange()
                clearPlaylistSnapshot()
                notifyPresetChanged()
                notifyPlaylistLoaded(playlistGeneration)
            }
        }

        // Runtime dead-preset filter: seed the renderer's exclude set from the
        // persisted blacklist and handle new detections (GL thread → persist on
        // a worker, refresh the exclude set, update the UI preset state — the
        // renderer already removed the entry + advanced past the black screen).
        pmRenderer.excludedPresetIds = runtimeDeadPresets.ids
        pmRenderer.onDeadPresetDetected = { path ->
            deadPresetWorker.execute {
                val file = File(path)
                val id = "${file.parentFile?.name ?: ""}/${file.nameWithoutExtension}"
                pmRenderer.excludedPresetIds = runtimeDeadPresets.record(id)
            }
            notifyPresetChanged()
        }

        // Extract preset assets on a background thread; replay any deferred load
        // (e.g. the initial applyShuffleSettings) once the cache is ready.
        presetExtractor.extractIfNeededAsync { success ->
            val pending: (() -> Unit)?
            synchronized(readyLock) {
                presetsReady = success
                pending = pendingAction
                pendingAction = null
            }
            if (success) {
                Log.i(TAG, "Preset extraction complete; running deferred load")
                pending?.invoke()
            } else {
                Log.e(TAG, "Preset extraction failed; visualizer will have no presets")
            }
        }

        Log.i(TAG, "ProjectM renderer initialized, mood=${moodManager.currentMood.displayName}")
    }

    /**
     * Run [action] now if extraction has completed, otherwise stash it to run
     * when extraction finishes. Only the most recent pending action is kept —
     * that's exactly the desired semantics for "load the current playlist".
     */
    private fun whenReady(action: () -> Unit) {
        synchronized(readyLock) {
            if (!presetsReady) {
                pendingAction = action
                return
            }
        }
        action()
    }

    override val surfaceView: View get() = glSurfaceView

    /**
     * Adjust how fast preset animations evolve. See [ProjectMRenderer.setAnimationFps].
     * Expect values between 60 (real-time) and 180 (1/3 speed). The app always
     * applies the persisted VizPrefs value (default 60 = full speed); the
     * renderer-level fallback [ProjectMRenderer.DEFAULT_ANIMATION_FPS] of 90
     * only applies if no preference is ever pushed.
     */
    fun setAnimationFps(fps: Int) {
        glSurfaceView.queueEvent { pmRenderer.setAnimationFps(fps) }
    }

    /**
     * Set visual intensity (music reactivity) — independent of animation speed
     * and preset switch-rate, and never changes the render frame rate. See
     * [ProjectMRenderer.setIntensity].
     */
    fun setIntensity(beatSensitivity: Float, pcmGain: Float) {
        glSurfaceView.queueEvent { pmRenderer.setIntensity(beatSensitivity, pcmGain) }
    }

    /**
     * Drain and return the libprojectM WARN+ log messages that accumulated
     * since the last drain. Used by the thumbnail-capture activity to attach
     * "why did this preset fail" context to each index.jsonl record.
     */
    fun drainProjectMLogs(): List<String> {
        val bridge = com.sendspin.projectm.ProjectMBridge()
        return bridge.nativeDrainLogs().toList()
    }

    override fun setSampleRate(sampleRate: Int) {
        pmRenderer.setSampleRate(sampleRate)
    }

    override fun feedPcm(pcmBytes: ByteArray, channels: Int) {
        // Convert ByteArray (16-bit LE) to ShortArray for projectM via a bulk
        // ShortBuffer.get() instead of a per-sample loop (this runs on the WS thread).
        val sampleCount = pcmBytes.size / 2
        val shorts = ShortArray(sampleCount)
        ByteBuffer.wrap(pcmBytes).order(ByteOrder.LITTLE_ENDIAN).asShortBuffer().get(shorts)
        pmRenderer.feedPcm(shorts, channels)
    }

    /**
     * Soft-cut / hard-cut policy for preset transitions (Issue 5).
     * [seconds] = projectM soft-cut duration; [hardCut] forces instant switches.
     */
    fun setTransition(seconds: Double, hardCut: Boolean) {
        glSurfaceView.queueEvent {
            pmRenderer.setSoftCutDuration(seconds, hardCut)
        }
    }

    override fun nextPreset() {
        // Queue preset switch on GL thread (projectM needs GL context for shader compilation).
        // Returns Unit — observe onPresetChanged for the post-switch state.
        glSurfaceView.queueEvent {
            pmRenderer.nextPreset()
            notifyPresetChanged()
        }
    }

    override fun previousPreset() {
        glSurfaceView.queueEvent {
            pmRenderer.previousPreset()
            notifyPresetChanged()
        }
    }

    override val currentPreset: PresetInfo
        get() {
            val pos = pmRenderer.currentPosition
            val size = pmRenderer.playlistSize
            val rawName = pmRenderer.getPresetName(pos)
            val name = cleanPresetName(rawName)
            // Canonical identity = the preset's source file path (what the
            // playlist stores). Stable across display-name collisions.
            return PresetInfo(name = name, index = pos, total = size, id = rawName ?: "")
        }

    override val presetCount: Int
        get() = pmRenderer.playlistSize

    override fun onResume() {
        glSurfaceView.onResume()
    }

    override fun onPause() {
        glSurfaceView.onPause()
    }

    override fun destroy() {
        pmRenderer.destroy()
    }

    fun nextMood(): String {
        val mood = moodManager.nextMood()
        whenReady {
            markPlaylistChange()
            glSurfaceView.queueEvent {
                clearPlaylistSnapshot()
                pmRenderer.loadPresetDirectory(moodManager.currentMoodPath)
                currentPlaylist()
                notifyPresetChanged()
            }
        }
        Log.i(TAG, "Mood switched to: ${mood.displayName}")
        return mood.displayName
    }

    fun previousMood(): String {
        val mood = moodManager.previousMood()
        whenReady {
            markPlaylistChange()
            glSurfaceView.queueEvent {
                clearPlaylistSnapshot()
                pmRenderer.loadPresetDirectory(moodManager.currentMoodPath)
                currentPlaylist()
                notifyPresetChanged()
            }
        }
        Log.i(TAG, "Mood switched to: ${mood.displayName}")
        return mood.displayName
    }

    /**
     * Cycle mood and apply [settings] in ONE directory load (the UI used to
     * call nextMood() then applyShuffleSettings(), loading the directory twice).
     */
    fun cycleMood(forward: Boolean, settings: VibeSettings): String {
        val mood = if (forward) moodManager.nextMood() else moodManager.previousMood()
        loadCurrentMoodWith(settings)
        Log.i(TAG, "Mood cycled to: ${mood.displayName}")
        return mood.displayName
    }

    val currentMoodName: String
        get() = moodManager.currentMood.displayName

    val currentMood: MoodPresetManager.Mood
        get() = moodManager.currentMood

    val hardwareProfile: HardwareProfile
        get() = pmRenderer.confirmedProfile

    val presetsBasePath: String
        get() = presetExtractor.presetsDir.absolutePath

    fun setMood(mood: MoodPresetManager.Mood) {
        moodManager.setMood(mood)
        whenReady {
            markPlaylistChange()
            glSurfaceView.queueEvent {
                clearPlaylistSnapshot()
                pmRenderer.loadPresetDirectory(moodManager.currentMoodPath)
                currentPlaylist()
                notifyPresetChanged()
            }
        }
        Log.i(TAG, "Mood set to: ${mood.displayName}")
    }

    /** Select the mood without loading its playlist (e.g. while cinematic ambient is showing). */
    fun setSelectedMood(mood: MoodPresetManager.Mood) {
        moodManager.setMood(mood)
    }

    fun applyShuffleSettings(settings: VibeSettings) {
        loadCurrentMoodWith(settings)
    }

    /**
     * Set mood + apply shuffle settings in ONE directory load. Eliminates the
     * double scan MainActivity's selectVibe used to trigger.
     */
    fun setMoodWithSettings(
        mood: MoodPresetManager.Mood,
        settings: VibeSettings,
        targetPresetId: String? = null,
    ) {
        moodManager.setMood(mood)
        loadCurrentMoodWith(settings, targetPresetId)
        Log.i(TAG, "Mood set: ${mood.displayName} (${settings.shuffleMode.displayName})")
    }

    /** Duration-only change: no directory reload, no structural revision. */
    fun setShuffleDuration(seconds: Int) = whenReady {
        glSurfaceView.queueEvent { pmRenderer.setPresetDuration(seconds.toDouble()) }
    }

    private fun loadCurrentMoodWith(settings: VibeSettings, targetPresetId: String? = null) = whenReady {
        markPlaylistChange()
        val generation = playlistGeneration
        glSurfaceView.queueEvent {
            clearPlaylistSnapshot()
            // BEFORE today's fix, preset_locked was pinned to true at init and
            // never cleared — so setPresetDuration() had no effect and
            // "shuffle" modes loaded a playlist but silently held the first
            // preset forever. The lock state is now mode-dependent.
            when (settings.shuffleMode) {
                ShuffleMode.OFF -> {
                    pmRenderer.loadPresetDirectory(moodManager.currentMoodPath)
                    pmRenderer.setPresetDuration(86400.0)
                    pmRenderer.setPresetLocked(true) // stay on whatever is selected
                    pmRenderer.setShuffle(false)
                }
                ShuffleMode.VIBE -> {
                    pmRenderer.loadPresetDirectory(moodManager.currentMoodPath)
                    pmRenderer.setPresetDuration(settings.shuffleDuration.toDouble())
                    pmRenderer.setPresetLocked(false) // auto-advance within vibe
                    pmRenderer.setShuffle(true)      // random order within vibe
                }
                ShuffleMode.ALL -> {
                    // Per-category load: skips the favorites/ mirror so
                    // favorited presets don't appear twice in the shuffle pool.
                    pmRenderer.loadPresetDirectories(moodManager.allPresetDirPaths)
                    pmRenderer.setPresetDuration(settings.shuffleDuration.toDouble())
                    pmRenderer.setPresetLocked(false) // auto-advance across library
                    pmRenderer.setShuffle(true)      // random walk through 9.8k
                }
            }
            if (!targetPresetId.isNullOrEmpty()) {
                // GL-thread scan (never the main thread) so a freshly added
                // Favorites mirror row can be played by stable id right away.
                val wantedBase = File(targetPresetId).name
                val size = pmRenderer.playlistSize
                var found = -1
                for (i in 0 until size) {
                    val item = pmRenderer.getPresetName(i) ?: continue
                    if (item == targetPresetId || File(item).name == wantedBase) {
                        found = i
                        break
                    }
                }
                if (found >= 0) pmRenderer.setPlaylistPosition(found)
            }
            // Build the immutable playlist snapshot HERE on the GL thread so
            // the UI callback finds it ready and never runs N JNI calls on the
            // main thread.
            currentPlaylist()
            notifyPresetChanged()
            notifyPlaylistLoaded(generation)
        }
    }

    private fun notifyPlaylistLoaded(generation: Long) {
        mainHandler.post { onPlaylistLoaded?.invoke(generation) }
    }

    // Immutable snapshot of the loaded playlist (cleaned names + canonical
    // source-path ids + O(1) lookup maps). Built ONCE per playlist load, never
    // per preset change / auto-advance / cursor move. Prior code invalidated
    // this in notifyPresetChanged(), forcing N JNI calls on the main thread
    // every time the preset changed while the browser was open.
    data class PlaylistSnapshot(
        val names: List<String>,
        val ids: List<String>,
        val idToIndex: Map<String, Int>,
        val basenameToIndex: Map<String, Int>,
        val nameToIndex: Map<String, Int>,
    )

    @Volatile private var cachedPlaylist: PlaylistSnapshot? = null
    @Volatile private var playlistGeneration: Long = 0L

    /** Bump on every real playlist load request; async consumers can compare. */
    val loadGeneration: Long get() = playlistGeneration

    private fun markPlaylistChange() {
        playlistGeneration += 1
    }

    /**
     * Called on the GL thread after a real load — never from the UI thread, so
     * UI callers never run N JNI calls while a load is in flight (they see the
     * previous immutable snapshot until the freshly built one is published).
     */
    private fun clearPlaylistSnapshot() {
        cachedPlaylist = null
    }

    private fun buildPlaylistSnapshot(): PlaylistSnapshot {
        val size = pmRenderer.playlistSize
        if (size == 0) {
            return PlaylistSnapshot(emptyList(), emptyList(), emptyMap(), emptyMap(), emptyMap())
        }
        val names = ArrayList<String>(size)
        val ids = ArrayList<String>(size)
        val idToIndex = HashMap<String, Int>(size * 2)
        val basenameToIndex = HashMap<String, Int>(size * 2)
        val nameToIndex = HashMap<String, Int>(size * 2)
        for (i in 0 until size) {
            val raw = pmRenderer.getPresetName(i)
            val name = cleanPresetName(raw)
            val id = raw ?: ""
            names.add(name)
            ids.add(id)
            if (id.isNotEmpty()) {
                idToIndex.putIfAbsent(id, i)
                basenameToIndex.putIfAbsent(File(id).name, i)
            }
            nameToIndex.putIfAbsent(name, i)
        }
        return PlaylistSnapshot(
            names = names,
            ids = ids,
            idToIndex = idToIndex,
            basenameToIndex = basenameToIndex,
            nameToIndex = nameToIndex,
        )
    }

    private fun currentPlaylist(): PlaylistSnapshot {
        cachedPlaylist?.let { return it }
        val fresh = buildPlaylistSnapshot()
        cachedPlaylist = fresh
        return fresh
    }

    fun getPresetNames(): List<String> {
        val names = currentPlaylist().names
        if (names.isNotEmpty()) return names
        // Playlist not loaded yet → filesystem fallback.
        return moodManager.presetNamesForMood(moodManager.currentMood)
    }

    fun getAllPresetNames(): List<String> {
        val names = currentPlaylist().names
        if (names.isNotEmpty()) return names
        return moodManager.allPresetNames()
    }

    /** Stable preset ids parallel to [getPresetNames]. */
    fun getPresetIds(): List<String> = currentPlaylist().ids

    /** Stable preset ids parallel to [getAllPresetNames]. */
    fun getAllPresetIds(): List<String> = currentPlaylist().ids

    /**
     * Resolve a canonical preset id (source path) to the loaded playlist index.
     * Exact path first, then basename (Favorites mirror copies keep the source
     * filename), then trimmed path. O(1) via the cached snapshot maps.
     */
    fun playlistIndexOfId(id: String): Int {
        if (id.isEmpty()) return -1
        val snap = currentPlaylist()
        snap.idToIndex[id]?.let { return it }
        snap.basenameToIndex[File(id).name]?.let { return it }
        snap.nameToIndex[cleanPresetName(id)]?.let { return it }
        return -1
    }

    fun jumpToPreset(index: Int) = whenReady {
        glSurfaceView.queueEvent {
            pmRenderer.setPlaylistPosition(index)
            notifyPresetChanged()
        }
    }

    /** Force the next preset-name/id snapshot lookup to rebuild (UI-side). */
    fun invalidatePresetNameCache() {
        markPlaylistChange()
        cachedPlaylist = null
    }

    /** Play by stable id; falls back to [fallbackIndex] when unresolved. */
    fun jumpToPresetById(id: String, fallbackIndex: Int) {
        val resolved = playlistIndexOfId(id)
        jumpToPreset(if (resolved >= 0) resolved else fallbackIndex)
    }

    private fun notifyPresetChanged() {
        // NOTE: do NOT invalidate the playlist snapshot here. The cache is
        // invalidated only when a playlist/directory load is requested
        // (markPlaylistChange), so preset changes / auto-advance are O(1).

        val info = currentPreset
        val now = System.currentTimeMillis()
        val elapsed = now - lastPresetSwitchTime

        // Detect probable render failure: if the previous preset was active for < 500ms
        // and we didn't explicitly request a switch, it likely failed to compile
        if (lastPresetSwitchTime > 0 && elapsed < RAPID_SWITCH_THRESHOLD_MS && lastPresetName.isNotEmpty()) {
            Log.w(TAG, "PRESET RENDER FAILURE (probable): '$lastPresetName' lasted only ${elapsed}ms — shader compile likely failed")
        }

        lastPresetSwitchTime = now
        lastPresetName = info.name
        Log.i(TAG, "Preset changed: ${info.name} (${info.index + 1}/${info.total})")
        mainHandler.post {
            onPresetChanged?.invoke(info)
        }
    }

    private fun cleanPresetName(rawPath: String?): String {
        if (rawPath == null) return "Unknown"
        return File(rawPath).nameWithoutExtension
            .replace("_", " ")
            .replace(" - ", " — ")
            .trim()
    }
}
