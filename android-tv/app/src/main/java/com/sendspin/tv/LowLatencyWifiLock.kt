package com.sendspin.tv

import android.content.Context
import android.net.wifi.WifiManager
import android.os.Build
import com.sendspin.logging.SpinLog

/**
 * Holds a [WifiManager.WifiLock] that keeps the Wi-Fi radio out of power-save
 * while Sendspin is running.
 *
 * Measured on the companion app fleet 2026-08-05 (see
 * `companion-app/docs/SENDSPIN_SYNC_DIAGNOSIS_2026-08-03.md`): an idle link averaged
 * ~60 ms RTT at zero packet loss — the radio sleeps and the AP buffers.
 * The clock filter discards samples over a 100 ms RTT cap and weights the rest
 * by measurement noise derived from RTT, so at 60 ms σ_offset could never reach
 * the 2 ms convergence threshold. A low-latency lock cut the same measurement
 * to ~26 ms avg and unblocked convergence.
 *
 * [WifiManager.WIFI_MODE_FULL_HIGH_PERF] is a **no-op on API 29+**. The Sonys
 * in the SpinViz fleet are API 29 and 31, so the lock must use
 * [WifiManager.WIFI_MODE_FULL_LOW_LATENCY] on Q+; HIGH_PERF only on older APIs.
 *
 * Scoped to the lifetime of [PlaybackService] (the process that runs
 * [com.sendspin.core.SendspinClient]), not app-wide. TV is mains-powered so
 * the power cost is acceptable for the whole Sendspin session.
 */
class LowLatencyWifiLock(
    private val context: Context,
    private val lockTag: String = "SpinViz::Sendspin",
) {
    private var wifiLock: WifiManager.WifiLock? = null

    /** Acquire the lock if not already held. Safe to call repeatedly. */
    fun acquire() {
        if (wifiLock != null) return
        val appContext = context.applicationContext
        runCatching {
            val wm = appContext.getSystemService(Context.WIFI_SERVICE) as? WifiManager
                ?: run {
                    SpinLog.w(TAG, "wifi_low_latency_lock_skipped reason=no_WifiManager")
                    return
                }
            val mode = lockModeForSdk(Build.VERSION.SDK_INT)
            wifiLock = wm.createWifiLock(mode, lockTag).apply {
                setReferenceCounted(false)
                acquire()
            }
            SpinLog.i(TAG, "wifi_low_latency_lock acquired=${wifiLock?.isHeld} mode=$mode sdk=${Build.VERSION.SDK_INT}")
        }.onFailure {
            SpinLog.w(TAG, "wifi_low_latency_lock_failed reason=${it.message}")
            wifiLock = null
        }
    }

    /** Release the lock if held. Safe to call repeatedly. */
    fun release() {
        runCatching {
            wifiLock?.takeIf { it.isHeld }?.release()
        }.onFailure {
            SpinLog.w(TAG, "wifi_lock_release_failed reason=${it.message}")
        }
        wifiLock = null
    }

    /** Whether the underlying lock is currently held (for diagnostics). */
    val isHeld: Boolean
        get() = wifiLock?.isHeld == true

    companion object {
        private const val TAG = "LowLatencyWifiLock"

        /**
         * WifiManager lock mode for [sdkInt].
         *
         * - API 29+ (Q): [WifiManager.WIFI_MODE_FULL_LOW_LATENCY] — the only mode
         *   that actually disables power-save on modern Android.
         * - API < 29: [WifiManager.WIFI_MODE_FULL_HIGH_PERF] (deprecated; was the
         *   pre-Q equivalent).
         */
        fun lockModeForSdk(sdkInt: Int): Int {
            return if (sdkInt >= Build.VERSION_CODES.Q) {
                WifiManager.WIFI_MODE_FULL_LOW_LATENCY
            } else {
                @Suppress("DEPRECATION")
                WifiManager.WIFI_MODE_FULL_HIGH_PERF
            }
        }
    }
}
