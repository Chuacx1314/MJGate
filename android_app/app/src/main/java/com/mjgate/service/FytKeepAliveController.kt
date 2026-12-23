package com.mjgate.service

import android.content.ComponentName
import android.content.Context
import android.content.pm.PackageManager
import com.mjgate.data.AppPreferences

/**
 * Pure policy helper deciding whether the dormant FYT WallpaperService exemption should be enabled.
 */
object FytKeepAlivePolicy {
    fun shouldEnableWallpaper(
        carModeEnabled: Boolean,
        featureEnabled: Boolean,
        syuMsInstalled: Boolean
    ): Boolean = carModeEnabled && featureEnabled && syuMsInstalled
}

/**
 * Dynamically enables/disables [CarKeepAliveWallpaperService] so regular Android phones
 * and non-FYT head units (e.g., Topway TS10S) never even see an entry in their wallpaper picker.
 */
object FytKeepAliveController {
    const val SYU_MS_PACKAGE = "com.syu.ms"

    fun isSyuMsInstalled(context: Context): Boolean = try {
        context.packageManager.getPackageInfo(SYU_MS_PACKAGE, 0)
        true
    } catch (_: Exception) {
        false
    }

    fun sync(context: Context, prefs: AppPreferences = AppPreferences.get(context)): Boolean {
        val shouldEnable = FytKeepAlivePolicy.shouldEnableWallpaper(
            carModeEnabled = prefs.carModeEnabled,
            featureEnabled = prefs.carFytWallpaperKeepAlive,
            syuMsInstalled = isSyuMsInstalled(context)
        )
        val pm = context.packageManager
        val cn = ComponentName(context, CarKeepAliveWallpaperService::class.java)
        val desired = if (shouldEnable) {
            PackageManager.COMPONENT_ENABLED_STATE_ENABLED
        } else {
            PackageManager.COMPONENT_ENABLED_STATE_DISABLED
        }
        return try {
            val current = pm.getComponentEnabledSetting(cn)
            if (current != desired) {
                pm.setComponentEnabledSetting(cn, desired, PackageManager.DONT_KILL_APP)
            }
            shouldEnable
        } catch (_: Exception) {
            false
        }
    }
}
