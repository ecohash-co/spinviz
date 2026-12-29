package com.sendspin.projectm

import android.content.Context
import android.os.StatFs
import android.util.Log
import com.sendspin.visualizer.PresetExcludeList
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.io.File
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Observable state of the one-time asset extraction. Surfaced as a [StateFlow]
 * so the UI can show a loading indicator on first launch / after a version bump
 * (extraction copies starter ~200 or full ~9.8k .milk files + textures).
 */
sealed interface ExtractionState {
    /** Not started yet. */
    data object Idle : ExtractionState

    /** Copying assets. [copied]/[total] counts .milk + texture files. */
    data class InProgress(val copied: Int, val total: Int) : ExtractionState

    /** Finished. [presetCount] = playable presets after dead-preset exclusion. */
    data class Complete(
        val presetCount: Int,
        val excludedCount: Int,
        val pack: PresetPack = PresetPack.STARTER,
    ) : ExtractionState

    /** Extraction failed; [message] is the exception summary. */
    data class Failed(val message: String) : ExtractionState
}

class PresetExtractor(
    private val context: Context,
    /** Preferred pack for new extracts. Defaults to starter (disk-friendly). */
    private val preferredPack: () -> PresetPack = { PresetPack.STARTER },
) {

    companion object {
        private const val TAG = "PresetExtractor"
        // Bump whenever bundled presets OR textures change so cache is rebuilt.
        // NOTE: also bump when the exclude list changes so dead presets already
        // copied by an older version get pruned on upgrade.
        // v8: dead_presets.txt populated (29 Shield-confirmed dead, 2026-07-18).
        // v9: SpinViz Ink family added (new ink/ category, 7 presets).
        // v10: (prior full-library extract)
        // v11: starter pack default + pack_type marker; full is opt-in.
        // v12: ambient presets rewritten (feedback warps + EEL) — but the
        //      migration shortcut stamped v12 without re-extracting (bug).
        // v13: same content as v12 (migration-stamp heal).
        // v14: ambient presets REPAIRED — the v12/v13 rewrites had fatal EEL/HLSL
        //      errors (frac/saturate not in EEL, macro shadowing, PSVERSION_COMP=0)
        //      and mostly fell back to projectM idle. Gated 28/28 on the gpu-rig
        //      headless projectM harness before this bump.
        // v15: semantic repair — q-reset-per-frame broke all smoothing accumulators
        //      (now persistent pv vars + q exports), shader audio uniforms are /100
        //      (rescaled), vol/rand_preset absent in EEL (proxied). 28/28 + zero
        //      stderr on the gate.
        // (v13 note: bump re-extracts caches poisoned by the
        //      v12 stamp now that migration is pinned to pre-v11.
        // v18: gen-5 curation — starter pack v2 (210 entries) + new signature/
        //      category (7 SpinViz heroes + 20 best-of-pack copies); starter/
        //      exclude matching trims stems (trailing-space filenames).
        const val VERSION = 19
        private const val VERSION_FILE = "preset_version"
        private const val PACK_FILE = "pack_type"
        private const val STARTER_ASSET = "starter_presets.txt"

        // Bundled dead-preset exclude list (see PresetExcludeList). Optional —
        // if absent, nothing is excluded and the full library is extracted.
        private val EXCLUDE_ASSETS = listOf("dead_presets.txt", "dead_presets.jsonl")

        // Progress is published at most this often (in copied-file units) to
        // avoid hammering the StateFlow on the extraction thread.
        private const val PROGRESS_STRIDE = 100
    }

    val presetsDir: File
        get() = File(context.cacheDir, "presets")

    val texturesDir: File
        get() = File(context.cacheDir, "textures")

    private val _state = MutableStateFlow<ExtractionState>(ExtractionState.Idle)
    val state: StateFlow<ExtractionState> = _state.asStateFlow()

    private val started = AtomicBoolean(false)

    /** Currently extracted pack, or null if not yet known. */
    fun currentPack(): PresetPack? {
        val packFile = File(presetsDir, PACK_FILE)
        if (!packFile.exists()) {
            val count = countExtractedPresets()
            return when {
                count <= 0 -> null
                PresetPackPolicy.isFullLibraryCount(count) -> PresetPack.FULL
                else -> PresetPack.STARTER
            }
        }
        return PresetPack.fromKey(packFile.readText().trim())
    }

    /**
     * Start extraction on a dedicated background thread if not already running.
     * [onComplete] is invoked (on that background thread) with `true` on success
     * or `false` on failure. If extraction already finished, [onComplete] fires
     * immediately with the cached result. Safe to call once from the main thread.
     */
    fun extractIfNeededAsync(onComplete: (Boolean) -> Unit) {
        if (!started.compareAndSet(false, true)) {
            // Already started/finished — replay terminal state to the caller.
            when (_state.value) {
                is ExtractionState.Complete -> onComplete(true)
                is ExtractionState.Failed -> onComplete(false)
                else -> { /* still running; the original caller owns completion */ }
            }
            return
        }
        val worker = Executors.newSingleThreadExecutor { r ->
            Thread(r, "PresetExtractor").apply {
                priority = Thread.NORM_PRIORITY - 1
            }
        }
        worker.execute {
            val ok = try {
                extractIfNeeded()
            } catch (t: Throwable) {
                Log.e(TAG, "Extraction crashed", t)
                _state.value = ExtractionState.Failed(t.message ?: t.javaClass.simpleName)
                false
            }
            try {
                onComplete(ok)
            } finally {
                worker.shutdown()
            }
        }
    }

    /**
     * Force re-extraction of the given pack (e.g. user upgrades to FULL in Settings).
     * Resets the started gate so a second async extract can run.
     */
    fun requestPackUpgrade(pack: PresetPack, onComplete: (Boolean) -> Unit) {
        started.set(false)
        // Invalidate version so extractIfNeeded re-runs.
        File(presetsDir, VERSION_FILE).delete()
        // Temporarily prefer the requested pack via a one-shot override file.
        File(presetsDir, "pack_request").writeText(pack.name)
        extractIfNeededAsync(onComplete)
    }

    /**
     * Synchronous extraction. Skips work when the cache already matches [VERSION]
     * and the desired pack. Publishes [ExtractionState] transitions as it goes.
     */
    fun extractIfNeeded(): Boolean {
        val freeBytes = usableFreeBytes()
        val versionFile = File(presetsDir, VERSION_FILE)
        val packFile = File(presetsDir, PACK_FILE)
        val count = countExtractedPresets()

        // Migration: pre-v11 caches with a full library keep FULL, stamp markers.
        // PINNED to pre-v11 (not `until VERSION`): this shortcut only exists for
        // the v11 pack-marker transition. Later bumps mean bundled content
        // changed and MUST fall through to real re-extraction — `until VERSION`
        // silently stamped v12 over stale presets (caught 2026-08-15).
        if (versionFile.exists()) {
            val ver = versionFile.readText().trim().toIntOrNull() ?: -1
            if (ver in 1 until 11 && PresetPackPolicy.isFullLibraryCount(count)) {
                versionFile.writeText(VERSION.toString())
                packFile.writeText(PresetPack.FULL.name)
                Log.i(TAG, "Migrated pre-v$VERSION full library ($count presets) → pack=FULL")
                _state.value = ExtractionState.Complete(
                    presetCount = count,
                    excludedCount = 0,
                    pack = PresetPack.FULL,
                )
                return true
            }
            if (ver in 1 until 11 && count > 0) {
                // Smaller cache (unlikely) — treat as starter and stamp.
                versionFile.writeText(VERSION.toString())
                packFile.writeText(PresetPack.STARTER.name)
                Log.i(TAG, "Migrated pre-v$VERSION partial library ($count presets) → pack=STARTER")
                _state.value = ExtractionState.Complete(
                    presetCount = count,
                    excludedCount = 0,
                    pack = PresetPack.STARTER,
                )
                return true
            }
        }

        val requestFile = File(presetsDir, "pack_request")
        val requested = if (requestFile.exists()) {
            PresetPack.fromKey(requestFile.readText().trim()).also {
                requestFile.delete()
            }
        } else {
            preferredPack()
        }

        val alreadyPack = currentPack()
        val alreadyHasFull = alreadyPack == PresetPack.FULL
        val desired = PresetPackPolicy.resolve(
            preferred = requested,
            freeBytes = freeBytes,
            alreadyHasFull = alreadyHasFull,
            reExtracting = false,
        )

        if (versionFile.exists() && versionFile.readText().trim() == VERSION.toString()) {
            val have = alreadyPack ?: PresetPack.STARTER
            // Warm path: correct version + pack matches (or FULL already and
            // desired is STARTER — never auto-downgrade).
            if (have == desired || (have == PresetPack.FULL && desired == PresetPack.STARTER)) {
                Log.i(TAG, "Presets already extracted (v$VERSION, pack=$have, $count playable, free=${freeBytes / (1024 * 1024)}MB)")
                _state.value = ExtractionState.Complete(
                    presetCount = count,
                    excludedCount = 0,
                    pack = have,
                )
                return true
            }
            // Upgrade path: starter → full
            if (have == PresetPack.STARTER && desired == PresetPack.FULL) {
                val reDesired = PresetPackPolicy.resolve(
                    preferred = PresetPack.FULL,
                    freeBytes = freeBytes,
                    alreadyHasFull = false,
                    reExtracting = true,
                )
                if (reDesired != PresetPack.FULL) {
                    Log.w(TAG, "Cannot upgrade to FULL: only ${freeBytes / (1024 * 1024)}MB free " +
                            "(need ${PresetPackPolicy.FULL_MIN_FREE_BYTES / (1024 * 1024)}MB)")
                    _state.value = ExtractionState.Complete(
                        presetCount = count,
                        excludedCount = 0,
                        pack = PresetPack.STARTER,
                    )
                    return true
                }
                Log.i(TAG, "Upgrading starter → full library")
                return extract(PresetPack.FULL, freeBytes)
            }
        }

        if (freeBytes < PresetPackPolicy.STARTER_MIN_FREE_BYTES) {
            Log.w(TAG, "Low free space (${freeBytes / (1024 * 1024)}MB) — extracting starter pack only")
        }
        return extract(desired, freeBytes)
    }

    private fun extract(pack: PresetPack, freeBytes: Long): Boolean {
        val startTime = System.currentTimeMillis()
        try {
            // Clean old presets + textures
            presetsDir.deleteRecursively()
            texturesDir.deleteRecursively()
            presetsDir.mkdirs()
            texturesDir.mkdirs()

            val exclude = loadExcludeList()
            val starterAllow = if (pack == PresetPack.STARTER) loadStarterAllowList() else null
            if (pack == PresetPack.STARTER && starterAllow.isNullOrEmpty()) {
                Log.w(TAG, "starter_presets.txt missing/empty — falling back to FULL if space allows")
                if (freeBytes >= PresetPackPolicy.FULL_MIN_FREE_BYTES) {
                    return extract(PresetPack.FULL, freeBytes)
                }
            }

            // Discover all preset categories dynamically from assets, and count
            // total files up front so progress has a denominator.
            val categories = context.assets.list("presets") ?: emptyArray()
            val categoryFiles = LinkedHashMap<String, Array<String>>()
            var totalFiles = 0
            for (category in categories) {
                val files = (context.assets.list("presets/$category") ?: emptyArray())
                    .filter { it.endsWith(".milk") }
                    .filter { filename ->
                        if (starterAllow == null) true
                        else {
                            // Trim the stem: a few library filenames end in a
                            // space before ".milk", but parseStarterList (and
                            // PresetExcludeList.normalize) trim entries — an
                            // untrimmed stem silently drops those presets.
                            val stem = filename.removeSuffix(".milk").trim()
                            starterAllow.contains("$category/$stem")
                        }
                    }
                    .toTypedArray()
                categoryFiles[category] = files
                totalFiles += files.size
            }
            val textureFiles = context.assets.list("textures") ?: emptyArray()
            totalFiles += textureFiles.size
            _state.value = ExtractionState.InProgress(copied = 0, total = totalFiles)

            var totalCount = 0
            var excludedCount = 0
            var copied = 0
            for ((category, files) in categoryFiles) {
                val categoryDir = File(presetsDir, category)
                categoryDir.mkdirs()

                var milkCount = 0
                for (filename in files) {
                    // Match against the classifier id format: category/stem
                    // (trimmed — PresetExcludeList.normalize trims ids, and
                    // some library filenames have a trailing space).
                    val stem = filename.removeSuffix(".milk").trim()
                    if (exclude.contains("$category/$stem")) {
                        excludedCount++
                        continue
                    }
                    context.assets.open("presets/$category/$filename").use { input ->
                        File(categoryDir, filename).outputStream().use { output ->
                            input.copyTo(output)
                        }
                    }
                    totalCount++
                    milkCount++
                    if (++copied % PROGRESS_STRIDE == 0) {
                        _state.value = ExtractionState.InProgress(copied, totalFiles)
                    }
                }
                if (milkCount > 0) Log.i(TAG, "  $category: $milkCount presets")
            }

            // Ensure every vibe category directory exists even if empty in the
            // starter pack — MoodPresetManager / browser must not crash on
            // missing dirs.
            for (category in categories) {
                File(presetsDir, category).mkdirs()
            }

            // Extract Milkdrop texture pack (required by many presets).
            var textureCount = 0
            for (filename in textureFiles) {
                context.assets.open("textures/$filename").use { input ->
                    File(texturesDir, filename).outputStream().use { output ->
                        input.copyTo(output)
                    }
                }
                textureCount++
                if (++copied % PROGRESS_STRIDE == 0) {
                    _state.value = ExtractionState.InProgress(copied, totalFiles)
                }
            }
            Log.i(TAG, "  textures: $textureCount files → ${texturesDir.absolutePath}")

            // Write version + pack markers
            File(presetsDir, VERSION_FILE).writeText(VERSION.toString())
            File(presetsDir, PACK_FILE).writeText(pack.name)

            val elapsed = System.currentTimeMillis() - startTime
            Log.i(TAG, "Extracted $totalCount presets pack=$pack (excluded $excludedCount dead) " +
                    "+ $textureCount textures in ${elapsed}ms free=${freeBytes / (1024 * 1024)}MB")
            _state.value = ExtractionState.Complete(
                presetCount = totalCount,
                excludedCount = excludedCount,
                pack = pack,
            )
            return true
        } catch (e: Exception) {
            Log.e(TAG, "Failed to extract presets", e)
            _state.value = ExtractionState.Failed(e.message ?: e.javaClass.simpleName)
            return false
        }
    }

    private fun loadStarterAllowList(): Set<String> {
        return try {
            context.assets.open(STARTER_ASSET).bufferedReader().use { reader ->
                val set = PresetPackPolicy.parseStarterList(reader.readText())
                Log.i(TAG, "Loaded starter allow-list: ${set.size} presets")
                set
            }
        } catch (e: Exception) {
            Log.w(TAG, "Failed to read $STARTER_ASSET: ${e.message}")
            emptySet()
        }
    }

    private fun usableFreeBytes(): Long {
        return try {
            val path = context.cacheDir ?: return Long.MAX_VALUE
            path.mkdirs()
            val stat = StatFs(path.absolutePath)
            stat.availableBlocksLong * stat.blockSizeLong
        } catch (e: Exception) {
            Log.w(TAG, "StatFs failed: ${e.message}")
            Long.MAX_VALUE
        }
    }

    /**
     * Load + parse the dead-preset exclude list: the bundled asset (if one
     * ships) unioned with the runtime blacklist accumulated by the black-frame
     * detector ([RuntimeDeadPresets]), so a VERSION-bump re-extraction prunes
     * runtime-discovered dead presets from disk too.
     */
    private fun loadExcludeList(): Set<String> {
        var bundled: Set<String> = emptySet()
        val assetNames = context.assets.list("") ?: emptyArray()
        for (name in EXCLUDE_ASSETS) {
            if (!assetNames.contains(name)) continue
            bundled = try {
                context.assets.open(name).bufferedReader().use { reader ->
                    val set = PresetExcludeList.parse(reader.readText())
                    Log.i(TAG, "Loaded dead-preset exclude list '$name': ${set.size} entries")
                    set
                }
            } catch (e: Exception) {
                Log.w(TAG, "Failed to read exclude list '$name'; extracting full library", e)
                emptySet()
            }
            break
        }
        val runtimeFile = RuntimeDeadPresets.file(context)
        if (!runtimeFile.exists()) return bundled
        val runtime = try {
            PresetExcludeList.parse(runtimeFile.readText())
        } catch (e: Exception) {
            Log.w(TAG, "Failed to read runtime dead-preset list", e)
            emptySet()
        }
        if (runtime.isNotEmpty()) {
            Log.i(TAG, "Unioned ${runtime.size} runtime-blacklisted presets into exclude list")
        }
        return bundled + runtime
    }

    /** Count already-extracted .milk files (used on warm start). */
    private fun countExtractedPresets(): Int {
        val root = presetsDir
        if (!root.isDirectory) return 0
        var count = 0
        root.listFiles()?.forEach { categoryDir ->
            // favorites/ holds runtime mirror copies of favorited presets —
            // counting them would double-count their originals.
            if (categoryDir.isDirectory && categoryDir.name != "favorites") {
                count += categoryDir.listFiles { f -> f.extension == "milk" }?.size ?: 0
            }
        }
        return count
    }
}
