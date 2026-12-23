package com.mjgate.receiver

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import com.mjgate.data.AppPreferences
import com.mjgate.service.ProximityService

/**
 * Silently restores the system floating button / proximity service after boot or
 * car head unit ACC wake (FYT/Joying & Topway TS10S).
 * Disabled by default (AppPreferences.autoStartOnBoot == false).
 * Never launches a foreground Activity or hijacks car navigation.
 */
class BootAutoStartReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val action = intent.action ?: return
        if (action !in SUPPORTED_ACTIONS) return
        try {
            val prefs = AppPreferences.get(context)
            if (!prefs.autoStartOnBoot) return
            if (prefs.floatingOverlayMode == AppPreferences.OVERLAY_OFF) return
            ProximityService.start(context, fromBoot = true)
        } catch (_: Exception) {
            // Safely ignore background FGS start restrictions on Android 14/15;
            // service will resume next time the user opens MJGate.
        }
    }

    companion object {
        private val SUPPORTED_ACTIONS = setOf(
            Intent.ACTION_BOOT_COMPLETED,
            "android.intent.action.QUICKBOOT_POWERON",
            "com.htc.intent.action.QUICKBOOT_POWERON",
            "com.fyt.boot.ACCON",
            "com.unisound.intent.action.ACC_ON"
        )
    }
}
