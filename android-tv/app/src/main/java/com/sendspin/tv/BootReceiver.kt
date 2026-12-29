package com.sendspin.tv

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.os.Build
import com.sendspin.logging.SpinLog

class BootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != Intent.ACTION_BOOT_COMPLETED) return
        // Starting PlaybackService at boot is what makes the TV show up as a
        // Sendspin player in Music Assistant without anyone opening the app,
        // so we keep it wherever the platform allows it. Android 15 (API 35)
        // forbids launching a mediaPlayback foreground service from
        // BOOT_COMPLETED once targetSdk >= 35 — startForeground() would throw
        // ForegroundServiceStartNotAllowedException. On those devices we skip
        // the boot start; the player registers the first time the app opens.
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.VANILLA_ICE_CREAM) {
            SpinLog.i(
                TAG,
                "Boot completed — not starting PlaybackService: API ${Build.VERSION.SDK_INT} " +
                    "forbids mediaPlayback FGS from BOOT_COMPLETED; player registers on first app open",
            )
            return
        }
        SpinLog.i(TAG, "Boot completed — starting PlaybackService")
        val serviceIntent = Intent(context, PlaybackService::class.java)
        context.startForegroundService(serviceIntent)
    }

    companion object {
        private const val TAG = "BootReceiver"
    }
}
