package io.github.jqssun.airplay

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.util.Log
import androidx.core.content.ContextCompat
import io.github.jqssun.airplay.service.AirPlayService

class BootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != Intent.ACTION_BOOT_COMPLETED &&
            intent.action != "android.intent.action.QUICKBOOT_POWERON") return

        val prefs = context.getSharedPreferences(Prefs.NAME, Context.MODE_PRIVATE)
        if (!prefs[Prefs.BOOT_AUTO_START]) return
        // PSD: on an empty /data the image copy gets BOOT_COMPLETED before psd-firstboot.sh installs the /data copy,
        // and its library does not link from /system (T-105), so it skips the start instead of crashing (T-038)
        if (!PsdBoot.nativeLoads()) {
            Log.w("PsdBoot", "libairplay_native does not link from ${context.applicationInfo.sourceDir}, not starting at boot")
            return
        }

        val serviceIntent = Intent(context, AirPlayService::class.java)
            .setAction(AirPlayService.ACTION_START_SERVER)
        ContextCompat.startForegroundService(context, serviceIntent)
    }
}
