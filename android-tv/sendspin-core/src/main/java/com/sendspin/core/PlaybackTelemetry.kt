package com.sendspin.core

import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.atomic.AtomicLong

/**
 * Playback health snapshot + rate-limited logging helpers.
 *
 * Grep logcat: `SYNC depth=` or `PLAYBACK_HEALTH`
 * Pull file (when [healthLogFile] is set by the client):
 *   adb shell run-as co.ecohash.spinviz cat files/playback_health.log
 *   (or adb pull of the app filesDir path on debuggable builds)
 */
data class PlaybackHealth(
    val bufferedMs: Long,
    val targetMs: Long,
    val floorMs: Long,
    val deltaMs: Long,
    val rebuffers: Int,
    val dropped: Long,
    val played: Long,
    val queueMs: Int,
    val playState: Int,
    val head: Long,
    val underrunCount: Int,
    val synchronized: Boolean,
    val headStalled: Boolean = false,
    val consecutiveDrops: Long = 0,
    // ---- Sync v6 cross-fleet contract (docs/SYNC-V6-SPEC.md §Telemetry) ----
    /** Raw sync error (µs, + = this device renders late). */
    val syncErrUs: Long = -deltaMs * 1000L,
    /** [co.ecohash.sendspin.playout.SyncCorrector.filteredErrUs]; null = filter not ready ("NA"). */
    val syncErrFilteredUs: Long? = null,
    /** Signed micro-correction rate (+ = dropping frames, device late). */
    val corrPpm: Int = 0,
    /** Signed cumulative frames inserted (+) / dropped (−) by micro-correction. */
    val adjFrames: Long = 0,
    val hardSkips: Long = 0,
    val primeStaleDrops: Long = 0,
    /** Measured device output latency (ms), -1 = not measured. */
    val outLatMs: Long = -1,
) {
    val dropRatePercent: Long
        get() {
            val total = played + dropped
            return if (total > 0) dropped * 100 / total else 0
        }

    /** the companion app Grafana `sync_err_us` sign: positive = this device plays late. */
    val syncErrMs: Long get() = -deltaMs
}

object PlaybackTelemetry {
    /** Default interval between rich SYNC lines (ms). */
    const val SYNC_INTERVAL_MS = 2_000L

    /** How often to append a line to the optional health file (ms). */
    const val FILE_INTERVAL_MS = 5_000L

    /** Max health file size before truncate-rotate (bytes). */
    const val MAX_FILE_BYTES = 256 * 1024

    private val lastFileWriteMs = AtomicLong(0L)

    /**
     * The Sync v6 cross-fleet SYNC line (docs/SYNC-V6-SPEC.md §Telemetry). The
     * leading keys — `depth` … `queue` — are the contract shared with the companion app
     * and tvOS, in spec order with bare integer values (ms / µs / counts); the
     * acceptance query is the inter-device spread of `sync_err_f_us`. The
     * Android-specific diagnostics follow after `queue=` and may change.
     */
    fun formatSyncLine(h: PlaybackHealth): String =
        "SYNC depth=${h.bufferedMs} target=${h.targetMs} floor=${h.floorMs} " +
            "sync_err_us=${h.syncErrUs} sync_err_f_us=${h.syncErrFilteredUs?.toString() ?: "NA"} " +
            "corr_ppm=${h.corrPpm} adj_frames=${h.adjFrames} hard_skips=${h.hardSkips} " +
            "prime_stale_drops=${h.primeStaleDrops} out_lat_ms=${h.outLatMs} " +
            "rebuffers=${h.rebuffers} queue=${h.queueMs} " +
            "delta=${h.deltaMs}ms dropped=${h.dropped} played=${h.played} " +
            "ps=${h.playState} head=${h.head} " +
            "ur=${h.underrunCount} sync=${if (h.synchronized) 1 else 0} " +
            "drop%=${h.dropRatePercent} stall=${if (h.headStalled) 1 else 0} " +
            "cdrops=${h.consecutiveDrops}"

    fun formatHealthLine(h: PlaybackHealth): String =
        "PLAYBACK_HEALTH ${formatSyncLine(h)}"

    fun shouldEmit(nowMs: Long, lastEmitMs: Long, intervalMs: Long = SYNC_INTERVAL_MS): Boolean =
        nowMs - lastEmitMs >= intervalMs

    /**
     * Append one health line to [file], rotating if oversized. Thread-safe enough
     * for a single playback thread; swallows I/O errors.
     */
    fun appendToFile(file: File?, h: PlaybackHealth, nowMs: Long = System.currentTimeMillis()) {
        if (file == null) return
        val last = lastFileWriteMs.get()
        if (nowMs - last < FILE_INTERVAL_MS) return
        if (!lastFileWriteMs.compareAndSet(last, nowMs)) return
        try {
            file.parentFile?.mkdirs()
            if (file.exists() && file.length() > MAX_FILE_BYTES) {
                // Keep the tail half so recent history survives.
                val text = file.readText()
                file.writeText(text.takeLast(MAX_FILE_BYTES / 2))
            }
            val ts = SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss.SSSZ", Locale.US).format(Date(nowMs))
            file.appendText("$ts ${formatHealthLine(h)}\n")
        } catch (_: Exception) {
            // Best-effort operator diagnostics — never break playback.
        }
    }

    /**
     * Detect the classic AudioTrack start-threshold stall:
     * frames written, play state PLAYING, head still 0.
     */
    fun isHeadStalled(head: Long, framesWritten: Long, playState: Int, playStatePlaying: Int = 3): Boolean =
        framesWritten > 0L && head == 0L && playState == playStatePlaying
}
