package com.sendspin.core

import android.content.Context
import android.os.SystemClock
import co.ecohash.sendspin.sync.TimeSyncManager
import com.sendspin.logging.SpinLog
import java.io.File

/**
 * Persists the Sendspin clock estimate across app restarts.
 *
 * Port of the companion app's ClockSnapshotStore (see
 * companion-app/docs/SENDSPIN_SYNC_DIAGNOSIS_2026-08-03.md addendum 2026-08-05):
 * a cold Kalman re-learn after restart puts the next stream in immediate mode
 * and can land >1 s off group peers. Snapshot/restore collapses that.
 *
 * Guards:
 *  - **Boot identity** via `/proc/sys/kernel/random/boot_id`
 *  - **Suspend accounting** via BOOTTIME − MONOTONIC gap
 */
class ClockSnapshotStore(context: Context) {

    companion object {
        private const val TAG = "ClockSnapshotStore"
        private const val PREFS = "sendspin_clock"
        private const val KEY_BOOT_ID = "boot_id"
        private const val KEY_OFFSET_US = "offset_us"
        private const val KEY_DRIFT_PPM = "drift_ppm"
        private const val KEY_P00 = "p00"
        private const val KEY_P01 = "p01"
        private const val KEY_P11 = "p11"
        private const val KEY_ANCHOR_MONO_US = "anchor_mono_us"
        private const val KEY_ANCHOR_BOOT_US = "anchor_boot_us"
        private const val BOOT_ID_PATH = "/proc/sys/kernel/random/boot_id"
    }

    private val prefs = context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    data class Restorable(
        val snapshot: TimeSyncManager.ClockSnapshot,
        val monotonicFrozenUs: Long,
    )

    private fun monotonicUs(): Long = System.nanoTime() / 1000L
    private fun bootUs(): Long = SystemClock.elapsedRealtimeNanos() / 1000L

    private fun bootId(): String = runCatching {
        File(BOOT_ID_PATH).readText().trim().takeIf { it.isNotEmpty() }
    }.getOrNull() ?: "fallback-${(System.currentTimeMillis() - SystemClock.elapsedRealtime()) / 10_000L}"

    private fun android.content.SharedPreferences.Editor.putDouble(key: String, value: Double) =
        putLong(key, java.lang.Double.doubleToRawLongBits(value))

    private fun getDouble(key: String): Double =
        java.lang.Double.longBitsToDouble(prefs.getLong(key, 0L))

    fun save(snapshot: TimeSyncManager.ClockSnapshot) {
        prefs.edit()
            .putString(KEY_BOOT_ID, bootId())
            .putLong(KEY_OFFSET_US, snapshot.offsetUs)
            .putDouble(KEY_DRIFT_PPM, snapshot.driftPpm)
            .putDouble(KEY_P00, snapshot.p00)
            .putDouble(KEY_P01, snapshot.p01)
            .putDouble(KEY_P11, snapshot.p11)
            .putLong(KEY_ANCHOR_MONO_US, snapshot.anchorMonotonicUs)
            .putLong(KEY_ANCHOR_BOOT_US, bootUs())
            .apply()
    }

    fun load(): Restorable? {
        val storedBootId = prefs.getString(KEY_BOOT_ID, null) ?: return null
        if (storedBootId != bootId()) {
            SpinLog.i(TAG, "clock_snapshot_discarded reason=different_boot")
            clear()
            return null
        }
        if (!prefs.contains(KEY_ANCHOR_MONO_US)) return null

        val anchorMonoUs = prefs.getLong(KEY_ANCHOR_MONO_US, 0L)
        val anchorBootUs = prefs.getLong(KEY_ANCHOR_BOOT_US, 0L)
        val frozenUs = ((bootUs() - anchorBootUs) - (monotonicUs() - anchorMonoUs))
            .coerceAtLeast(0L)

        return Restorable(
            snapshot = TimeSyncManager.ClockSnapshot(
                offsetUs = prefs.getLong(KEY_OFFSET_US, 0L),
                driftPpm = getDouble(KEY_DRIFT_PPM),
                p00 = getDouble(KEY_P00),
                p01 = getDouble(KEY_P01),
                p11 = getDouble(KEY_P11),
                anchorMonotonicUs = anchorMonoUs,
            ),
            monotonicFrozenUs = frozenUs,
        )
    }

    fun clear() {
        prefs.edit().clear().apply()
    }
}
