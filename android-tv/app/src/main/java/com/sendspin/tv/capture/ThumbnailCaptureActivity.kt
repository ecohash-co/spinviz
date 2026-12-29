package com.sendspin.tv.capture

import android.app.Activity
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Rect
import org.json.JSONArray
import android.opengl.GLSurfaceView
import android.os.Bundle
import android.os.Handler
import android.os.HandlerThread
import android.os.Looper
import android.util.Log
import android.view.PixelCopy
import android.view.View
import android.view.WindowManager
import android.widget.FrameLayout
import android.widget.TextView
import com.sendspin.logging.SpinLog
import com.sendspin.projectm.HardwareProfile
import com.sendspin.projectm.MoodPresetManager
import com.sendspin.projectm.ProjectMVisualizerRenderer
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.GlobalScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import kotlin.coroutines.resume

/**
 * Renders every preset under projectm-renderer's assets, captures a 3x3 frame
 * grid + hero thumbnail, persists to the app's external files dir.
 *
 * This activity is NOT reachable from the launcher. Start it via ADB:
 *
 *     adb -s <tv>:5555 shell am start -n com.sendspin.tv/.capture.ThumbnailCaptureActivity
 *
 * Progress can be tailed with:
 *
 *     adb -s <tv>:5555 logcat -s ThumbCapture:I
 *
 * Results land in:
 *
 *     /sdcard/Android/data/com.sendspin.tv/files/thumbs/{category}/{stem}_grid.jpg
 *     /sdcard/Android/data/com.sendspin.tv/files/thumbs/{category}/{stem}.webp
 *     /sdcard/Android/data/com.sendspin.tv/files/thumbs/index.jsonl
 *
 * Resumable — on restart, already-captured ids in index.jsonl are skipped.
 */
@Suppress("OPT_IN_USAGE")
class ThumbnailCaptureActivity : Activity() {

    private lateinit var renderer: ProjectMVisualizerRenderer
    private lateinit var glSurfaceView: GLSurfaceView
    private lateinit var statusView: TextView
    private val captureHandlerThread = HandlerThread("ThumbCapturePixelCopy").apply { start() }
    private val captureHandler by lazy { Handler(captureHandlerThread.looper) }
    private val pcmHandlerThread = HandlerThread("ThumbCapturePcm").apply { start() }
    private val pcmHandler by lazy { Handler(pcmHandlerThread.looper) }
    private val pcm = SyntheticPcmFeeder()
    private val pcmBuffer = ByteArray(pcm.chunkBytes)
    private var pcmRunning = true

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)

        renderer = ProjectMVisualizerRenderer(this, HardwareProfile.detect())
        glSurfaceView = renderer.surfaceView as GLSurfaceView

        // Captures should match what the user will actually see when playing
        // music — so read their chosen animation speed from VizPrefs and
        // apply it to the capture renderer. Defaults to 90 (gentle 67%)
        // until the user changes it.
        val prefs = com.sendspin.tv.prefs.VizPrefs(this)
        renderer.setAnimationFps(prefs.animationFps)
        SpinLog.i(TAG, "capture using animation fps = ${prefs.animationFps}")

        val root = FrameLayout(this).apply {
            setBackgroundColor(Color.BLACK)
        }
        // Let the GLSurfaceView fill — constraining it to 512x288 on some
        // TV boxes (Mi Box 4, Mali G31) causes eglChooseConfig to fail during
        // surface creation. We'll downscale the captured bitmap ourselves
        // inside [writeGridJpeg]/[writeWebP] to CAPTURE_WIDTH × CAPTURE_HEIGHT.
        val lp = FrameLayout.LayoutParams(
            FrameLayout.LayoutParams.MATCH_PARENT,
            FrameLayout.LayoutParams.MATCH_PARENT,
        )
        root.addView(glSurfaceView, lp)

        statusView = TextView(this).apply {
            setTextColor(Color.WHITE)
            setBackgroundColor(Color.argb(160, 0, 0, 0))
            textSize = 14f
            setPadding(24, 16, 24, 16)
            text = "Thumbnail capture starting…"
        }
        val statusLp = FrameLayout.LayoutParams(
            FrameLayout.LayoutParams.MATCH_PARENT,
            FrameLayout.LayoutParams.WRAP_CONTENT,
        ).apply { gravity = android.view.Gravity.TOP }
        root.addView(statusView, statusLp)

        setContentView(root)

        renderer.onResume()
        startPcmPump()

        // Kick off capture on a background coroutine once the GL surface is up.
        glSurfaceView.postDelayed({ startCaptureLoop() }, 2_000)
    }

    override fun onDestroy() {
        pcmRunning = false
        captureHandlerThread.quitSafely()
        pcmHandlerThread.quitSafely()
        renderer.destroy()
        super.onDestroy()
    }

    // ------------------------------------------------------------------ PCM

    private fun startPcmPump() {
        pcmHandler.post(object : Runnable {
            override fun run() {
                if (!pcmRunning) return
                pcm.fillChunk(pcmBuffer)
                try {
                    renderer.feedPcm(pcmBuffer, channels = 2)
                } catch (_: Throwable) { /* GL not ready yet */ }
                // ~46ms cadence (2048 samples at 44.1kHz = 46.44ms).
                pcmHandler.postDelayed(this, 46)
            }
        })
    }

    // -------------------------------------------------------- Capture loop

    private fun startCaptureLoop() {
        val outDir = File(getExternalFilesDir(null), "thumbs")
        outDir.mkdirs()
        val indexFile = File(outDir, "index.jsonl")
        val doneIds = loadDoneIds(indexFile)
        val limit = intent?.getIntExtra(EXTRA_LIMIT, 0) ?: 0
        // Feedback-buffer presets (e.g. the ink/ family) inherit the previous
        // preset's framebuffer and can take many seconds to establish their
        // own look — allow a longer per-preset warmup for those runs.
        val warmupMs = (intent?.getIntExtra(EXTRA_WARMUP_MS, WARMUP_MS.toInt())
            ?: WARMUP_MS.toInt()).toLong().coerceIn(WARMUP_MS, 60_000L)

        // Optional whitelist — when set, only preset ids present in the file
        // are captured. Lets us do targeted recaptures (e.g. just the presets
        // whose visuals changed after bundling textures). One id per line.
        val whitelistPath = intent?.getStringExtra(EXTRA_WHITELIST_FILE)
        val whitelist: Set<String>? = whitelistPath?.let { path ->
            val f = File(path)
            if (!f.exists()) {
                SpinLog.w(TAG, "whitelist file not found: $path")
                null
            } else {
                // NOTE: scoped storage (API 30+) — the file must be readable by
                // this app. Push it to the app's external-files dir, e.g.
                // /sdcard/Android/data/<pkg>/files/whitelist.txt, NOT bare /sdcard.
                runCatching {
                    f.useLines { lines -> lines.map { it.trim() }.filter { it.isNotEmpty() }.toSet() }
                }.onFailure {
                    SpinLog.w(TAG, "whitelist unreadable ($it): $path")
                }.getOrNull()
                    ?.also { SpinLog.i(TAG, "whitelist loaded: ${it.size} ids from $path") }
            }
        }

        updateStatus("Starting. ${doneIds.size} already done." +
                (if (limit > 0) " limit=$limit" else "") +
                (if (whitelist != null) " whitelist=${whitelist.size}" else ""))
        if (limit > 0) SpinLog.i(TAG, "Capture limited to $limit new presets")

        GlobalScope.launch(Dispatchers.Default) {
            // Wait for asset extraction before iterating categories. On a cold
            // install the capture loop otherwise races the extractor and sees
            // empty (or partially-populated) category directories — with a
            // whitelist that skips straight to a late category, this happened
            // reliably ("Category INK has 0 presets").
            while (renderer.extractionState.value !is com.sendspin.projectm.ExtractionState.Complete) {
                if (renderer.extractionState.value is com.sendspin.projectm.ExtractionState.Failed) {
                    updateStatus("ABORT: preset extraction failed")
                    return@launch
                }
                updateStatus("Waiting for preset extraction: ${renderer.extractionState.value}")
                delay(2_000)
            }
            // Iterate each category folder.
            val allMoods = MoodPresetManager.Mood.entries.filter { it != MoodPresetManager.Mood.FAVORITES }
            var totalProcessed = 0
            var totalSkipped = 0

            for (mood in allMoods) {
                // With a whitelist, skip whole categories that contain no
                // whitelisted ids BEFORE loading them — the per-preset skip
                // below still costs a jump + settle each, which across the
                // ~9.8k non-target presets turns a 7-preset recapture into
                // a multi-hour crawl.
                if (whitelist != null && whitelist.none { it.startsWith("${mood.dirName}/") }) {
                    SpinLog.i(TAG, "Skipping category ${mood.name} (no whitelisted ids)")
                    continue
                }
                // Point the renderer at this category's directory.
                val categoryDir = File(renderer.presetsBasePath, mood.dirName).absolutePath
                SpinLog.i(TAG, "Loading category $categoryDir")
                // Must cross to GL thread to switch playlist.
                loadDirectoryAwait(categoryDir)
                delay(500) // let the loader settle

                val size = renderer.presetCount
                SpinLog.i(TAG, "Category ${mood.name} has $size presets")

                // Names are readable by playlist index WITHOUT switching
                // presets — use them to decide skips up front. Jumping to a
                // preset costs a shader compile (~1s each on a Mali-G52),
                // which for whitelist runs against a large category turns
                // "skip everything but 2 ids" into a half-hour crawl.
                val namesByIndex = renderer.getPresetNames()

                for (i in 0 until size) {
                    val expectedStem = namesByIndex.getOrNull(i)
                    if (expectedStem != null) {
                        val expectedId = "${mood.dirName}/$expectedStem"
                        if (expectedId in doneIds || (whitelist != null && expectedId !in whitelist)) {
                            totalSkipped++
                            continue
                        }
                    }
                    // jumpToPreset queues its own GL event, so reading
                    // currentPreset inside the same queueEvent races it and
                    // reports the PREVIOUS preset's name (labels shift by one).
                    // Jump first, let the queued position change apply, then
                    // read the name.
                    val jumped = runCatching { jumpAwait(i) }.isSuccess
                    if (!jumped) {
                        SpinLog.w(TAG, "Could not jump to preset $i in ${mood.name}")
                        continue
                    }
                    delay(JUMP_SETTLE_MS)
                    val presetInfo = runCatching { renderer.currentPreset }.getOrNull()
                    if (presetInfo == null || presetInfo.index != i) {
                        SpinLog.w(TAG, "Preset name race at $i in ${mood.name} " +
                                "(reported index ${presetInfo?.index}) — skipping")
                        continue
                    }
                    val stem = presetInfo.name
                    val id = "${mood.dirName}/$stem"
                    if (id in doneIds) {
                        totalSkipped++
                        continue
                    }
                    if (whitelist != null && id !in whitelist) {
                        totalSkipped++
                        continue
                    }

                    // Clear any logs that accumulated during the jump/load
                    // itself — we only want this preset's render errors.
                    renderer.drainProjectMLogs()

                    // Give shader time to compile + warm up (longer for
                    // feedback-buffer presets via EXTRA_WARMUP_MS).
                    delay(warmupMs)

                    val frames = captureFrames()
                    // Drain whatever libprojectM logged while this preset was
                    // active. This is the authoritative "why didn't it work"
                    // signal — HLSL parsing failures, GLSL transpile errors,
                    // EEL compile errors all flow through here.
                    val renderErrors = renderer.drainProjectMLogs()

                    if (frames.isEmpty()) {
                        appendIndex(indexFile, JSONObject().apply {
                            put("id", id); put("category", mood.dirName); put("stem", stem)
                            put("ok", false); put("error", "pixelcopy_failed")
                            put("render_errors", JSONArray(renderErrors))
                        })
                        continue
                    }

                    // Deadness check: if the first and last frames of the
                    // 9-frame grid are near-identical pixel-wise, the shader
                    // isn't advancing time, which means it failed to compile
                    // or is deliberately static. Better signal than file-size
                    // because it works even for presets with sparse-but-valid
                    // motion (single orb drifting slowly, etc).
                    val renderDead = framesAreStatic(frames)

                    val catDir = File(outDir, mood.dirName).also { it.mkdirs() }
                    val safeStem = safeName(stem)
                    val heroFile = File(catDir, "$safeStem.webp")
                    val gridFile = File(catDir, "${safeStem}_grid.jpg")

                    writeWebP(heroFile, frames[frames.size / 2])
                    writeGridJpeg(gridFile, frames)

                    appendIndex(indexFile, JSONObject().apply {
                        put("id", id)
                        put("category", mood.dirName)
                        put("stem", stem)
                        put("ok", true)
                        put("hero", heroFile.absolutePath)
                        put("grid", gridFile.absolutePath)
                        put("frames", frames.size)
                        put("render_dead", renderDead)
                        put("render_errors", JSONArray(renderErrors))
                    })
                    totalProcessed++

                    if (totalProcessed % 10 == 0) {
                        updateStatus("${mood.name} [$i/$size]  captured=$totalProcessed  skipped=$totalSkipped")
                    }

                    // Recycle frame bitmaps now.
                    frames.forEach { it.recycle() }

                    if (limit > 0 && totalProcessed >= limit) {
                        updateStatus("LIMIT HIT. captured=$totalProcessed skipped=$totalSkipped")
                        SpinLog.i(TAG, "Capture limit reached: captured=$totalProcessed skipped=$totalSkipped")
                        return@launch
                    }
                }
            }
            updateStatus("DONE. captured=$totalProcessed skipped=$totalSkipped")
            SpinLog.i(TAG, "Capture run complete: captured=$totalProcessed skipped=$totalSkipped")
        }
    }

    private suspend fun loadDirectoryAwait(path: String) {
        // The renderer exposes setMood() but we want arbitrary dirs; reuse the
        // raw loadPresetDirectory via the mood manager convention (loadPresetDirectory
        // is internal; use the public applyShuffleSettings path instead).
        withContext(Dispatchers.Main) {
            // Synthesize a "mood" by setting the matching enum, if the path
            // corresponds to one of the known moods.
            val name = File(path).name
            val mood = MoodPresetManager.Mood.entries.firstOrNull { it.dirName == name }
            if (mood != null) renderer.setMood(mood)
        }
    }

    private suspend fun jumpAwait(index: Int): Unit =
        suspendCancellableCoroutine { cont ->
            glSurfaceView.queueEvent {
                try {
                    renderer.jumpToPreset(index)
                } finally {
                    if (cont.isActive) cont.resume(Unit)
                }
            }
        }

    private suspend fun captureFrames(): List<Bitmap> {
        val out = ArrayList<Bitmap>(FRAMES_PER_PRESET)
        for (i in 0 until FRAMES_PER_PRESET) {
            val bmp = pixelCopyOnce() ?: continue
            out.add(bmp)
            delay(FRAME_INTERVAL_MS)
        }
        return out
    }

    private suspend fun pixelCopyOnce(): Bitmap? = suspendCancellableCoroutine { cont ->
        // Capture at the actual surface size, then downscale — cheaper and safer
        // than trying to force a non-screen-sized GL surface (see note above).
        val srcW = glSurfaceView.width.takeIf { it > 0 } ?: CAPTURE_WIDTH
        val srcH = glSurfaceView.height.takeIf { it > 0 } ?: CAPTURE_HEIGHT
        val raw = Bitmap.createBitmap(srcW, srcH, Bitmap.Config.ARGB_8888)
        PixelCopy.request(glSurfaceView, raw, { result ->
            if (result != PixelCopy.SUCCESS) {
                raw.recycle()
                if (cont.isActive) cont.resume(null)
                return@request
            }
            // Downscale to thumbnail resolution. Lanczos isn't available in
            // the platform so we rely on Bitmap.createScaledBitmap's bilinear.
            val scaled = if (srcW != CAPTURE_WIDTH || srcH != CAPTURE_HEIGHT) {
                val s = Bitmap.createScaledBitmap(raw, CAPTURE_WIDTH, CAPTURE_HEIGHT, true)
                raw.recycle()
                s
            } else raw
            if (cont.isActive) cont.resume(scaled)
        }, captureHandler)
    }

    // -------------------------------------------------- Persistence helpers

    private fun writeWebP(target: File, bmp: Bitmap) {
        FileOutputStream(target).use { out ->
            bmp.compress(Bitmap.CompressFormat.WEBP_LOSSY, 80, out)
        }
    }

    private fun writeGridJpeg(target: File, frames: List<Bitmap>) {
        val cellW = GRID_CELL_W
        val cellH = GRID_CELL_H
        val grid = Bitmap.createBitmap(cellW * 3, cellH * 3, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(grid)
        canvas.drawColor(Color.BLACK)
        val paint = Paint(Paint.FILTER_BITMAP_FLAG)
        for ((idx, frame) in frames.take(9).withIndex()) {
            val row = idx / 3
            val col = idx % 3
            val dst = Rect(col * cellW, row * cellH, (col + 1) * cellW, (row + 1) * cellH)
            canvas.drawBitmap(frame, null, dst, paint)
        }
        FileOutputStream(target).use { out ->
            grid.compress(Bitmap.CompressFormat.JPEG, 82, out)
        }
        grid.recycle()
    }

    private fun appendIndex(indexFile: File, record: JSONObject) {
        synchronized(indexFile) {
            FileOutputStream(indexFile, true).use { out ->
                out.write((record.toString() + "\n").toByteArray())
            }
        }
    }

    private fun loadDoneIds(indexFile: File): Set<String> {
        if (!indexFile.exists()) return emptySet()
        // Treat a record as "done" if ok AND not render_dead. This lets us
        // re-run the activity after a diagnostic upgrade (e.g. the log-bridge
        // fix) and automatically re-capture just the dead presets — they'll
        // be missing from doneIds and the main loop will process them.
        //
        // Launch this activity with the EXTRA_RETRY_DEAD flag to trigger
        // this behaviour. Without the flag, the old semantic applies (any
        // record with ok=true is skipped).
        val retryDead = intent?.getBooleanExtra(EXTRA_RETRY_DEAD, false) ?: false
        val seen = HashSet<String>()
        indexFile.forEachLine { line ->
            try {
                val j = JSONObject(line)
                if (j.optBoolean("ok")) {
                    val isDead = retryDead && j.optBoolean("render_dead", false)
                    if (!isDead) seen.add(j.optString("id"))
                }
            } catch (_: Throwable) { /* ignore malformed */ }
        }
        return seen
    }

    private fun updateStatus(text: String) {
        SpinLog.i(TAG, text)
        runOnUiThread { statusView.text = text }
    }

    private fun safeName(stem: String): String =
        stem.replace(Regex("[^A-Za-z0-9._-]+"), "_").take(120)

    /**
     * Sample a sparse grid of pixels from the first and last captured frames
     * and return true if they're within noise threshold of each other. A live
     * shader would have evolved across the ~4s capture window (projectM's
     * time variable advances each rendered frame); identical-looking first
     * and last frames indicate the shader never actually ran.
     *
     * Done with a stride-16 sample (256×144 → ~144 sample points) to keep
     * this cheap (<1ms per preset). Threshold of 4 per channel accounts for
     * compression noise in the WebP round-trip.
     */
    private fun framesAreStatic(frames: List<Bitmap>): Boolean {
        if (frames.size < 2) return false
        val first = frames.first()
        val last = frames.last()
        if (first.width != last.width || first.height != last.height) return false
        val stride = 16
        var totalDelta = 0L
        var samples = 0
        for (y in 0 until first.height step stride) {
            for (x in 0 until first.width step stride) {
                val a = first.getPixel(x, y)
                val b = last.getPixel(x, y)
                val dr = kotlin.math.abs(((a shr 16) and 0xFF) - ((b shr 16) and 0xFF))
                val dg = kotlin.math.abs(((a shr 8) and 0xFF) - ((b shr 8) and 0xFF))
                val db = kotlin.math.abs((a and 0xFF) - (b and 0xFF))
                totalDelta += (dr + dg + db)
                samples++
            }
        }
        if (samples == 0) return false
        val meanDelta = totalDelta.toDouble() / samples
        return meanDelta < 4.0
    }

    companion object {
        private const val TAG = "ThumbCapture"
        private const val CAPTURE_WIDTH = 512
        private const val CAPTURE_HEIGHT = 288
        private const val GRID_CELL_W = 256
        private const val GRID_CELL_H = 144
        private const val WARMUP_MS = 1500L
        private const val JUMP_SETTLE_MS = 400L
        private const val FRAMES_PER_PRESET = 9
        private const val FRAME_INTERVAL_MS = 400L

        /**
         * Activity intent extra: when true, re-capture any preset previously
         * flagged as render_dead (skip only the genuinely-good ones). Launch:
         *   adb shell am start -n com.sendspin.tv/.capture.ThumbnailCaptureActivity \
         *     --ez retry_dead true
         */
        const val EXTRA_RETRY_DEAD = "retry_dead"

        /**
         * Activity intent extra: stop the capture loop after this many
         * NEW presets have been written (skips don't count). Useful for
         * smoke-testing a new binary. 0 or unset = no limit. Launch:
         *   adb shell am start -n com.sendspin.tv/.capture.ThumbnailCaptureActivity \
         *     --ei limit 100
         */
        const val EXTRA_LIMIT = "limit"

        /**
         * Activity intent extra: only process preset ids listed (one per line)
         * in the file at this path. Useful for targeted recaptures after
         * changing the binary, textures, or preset bundle. Launch:
         *   adb shell am start -n com.sendspin.tv/.capture.ThumbnailCaptureActivity \
         *     --es whitelist_file /sdcard/spinviz-recap-whitelist.txt
         */
        const val EXTRA_WHITELIST_FILE = "whitelist_file"

        /**
         * Activity intent extra: per-preset warmup in ms before frames are
         * captured (default 1500, clamped to [1500, 60000]). Use a longer
         * warmup for feedback-buffer presets that need time to bloom and to
         * flush the previous preset's framebuffer. Launch:
         *   adb shell am start -n com.sendspin.tv/.capture.ThumbnailCaptureActivity \
         *     --ei warmup_ms 15000
         */
        const val EXTRA_WARMUP_MS = "warmup_ms"
    }
}
