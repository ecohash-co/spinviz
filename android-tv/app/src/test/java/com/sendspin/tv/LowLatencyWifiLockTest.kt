package com.sendspin.tv

import android.net.wifi.WifiManager
import android.os.Build
import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * Guards the API-level mode selection that makes the lock effective.
 *
 * [WifiManager.WIFI_MODE_FULL_HIGH_PERF] is a no-op on API 29+; the SpinViz
 * Sonys are API 29 and 31, so selecting HIGH_PERF there would silently do
 * nothing (the exact footgun that left the companion app's clock filter starved).
 */
class LowLatencyWifiLockTest {

    @Test
    fun `API 29 and above use WIFI_MODE_FULL_LOW_LATENCY`() {
        assertEquals(
            WifiManager.WIFI_MODE_FULL_LOW_LATENCY,
            LowLatencyWifiLock.lockModeForSdk(Build.VERSION_CODES.Q),
        )
        assertEquals(
            WifiManager.WIFI_MODE_FULL_LOW_LATENCY,
            LowLatencyWifiLock.lockModeForSdk(31),
        )
        assertEquals(
            WifiManager.WIFI_MODE_FULL_LOW_LATENCY,
            LowLatencyWifiLock.lockModeForSdk(35),
        )
    }

    @Test
    fun `API below 29 uses WIFI_MODE_FULL_HIGH_PERF`() {
        @Suppress("DEPRECATION")
        val expected = WifiManager.WIFI_MODE_FULL_HIGH_PERF
        assertEquals(expected, LowLatencyWifiLock.lockModeForSdk(Build.VERSION_CODES.P))
        assertEquals(expected, LowLatencyWifiLock.lockModeForSdk(28))
        assertEquals(expected, LowLatencyWifiLock.lockModeForSdk(21))
    }
}
