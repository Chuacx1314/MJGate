package com.mjgate.receiver

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import com.mjgate.data.AppPreferences
import com.mjgate.service.CarKeepAliveJobService
import com.mjgate.service.FytKeepAliveController
import com.mjgate.service.ProximityService
import com.mjgate.service.SyuCarPowerBridge
import com.mjgate.service.TopwayCarPowerHelper
import com.mjgate.util.AppEventLog

enum class BootActionDecision {
    IGNORE,
    RESTORE_UPGRADE,
    RESTORE_BOOT_OR_WAKE,
    NOTIFY_SLEEP
}

/**
 * Pure-Kotlin decision policy for [BootAutoStartReceiver] (unit-testable).
 * - MY_PACKAGE_REPLACED restores active floating overlay on both phone and car.
 * - Sleep/ACC-OFF notifies the running service ONLY in car mode (never cold-starts on sleep).
 * - Boot/ACC-ON/Wake restores only when autoStartOnBoot is enabled and overlay != OFF.
 */
object BootAutoStartPolicy {
    const val ACTION_MY_PACKAGE_REPLACED = "android.intent.action.MY_PACKAGE_REPLACED"
    const val ACTION_BOOT_COMPLETED = "android.intent.action.BOOT_COMPLETED"

    val WAKE_OR_BOOT_ACTIONS = setOf(
        ACTION_BOOT_COMPLETED,
        "android.intent.action.QUICKBOOT_POWERON",
        "com.htc.intent.action.QUICKBOOT_POWERON",
        SyuCarPowerBridge.ACTION_FYT_ACCON,
        SyuCarPowerBridge.ACTION_GLSX_ACCON,
        SyuCarPowerBridge.ACTION_SLEEP_OUT,
        TopwayCarPowerHelper.ACTION_ACC_ON,
        TopwayCarPowerHelper.ACTION_DO_WAKEUP
    )

    val SLEEP_ACTIONS = setOf(
        SyuCarPowerBridge.ACTION_FYT_ACCOFF,
        SyuCarPowerBridge.ACTION_GLSX_ACCOFF,
        SyuCarPowerBridge.ACTION_SLEEP_IN,
        TopwayCarPowerHelper.ACTION_ACC_OFF,
        TopwayCarPowerHelper.ACTION_DO_SLEEP,
        TopwayCarPowerHelper.ACTION_DO_SHUTDOWN,
        TopwayCarPowerHelper.ACTION_ZLINK_POWER_OFF
    )

    fun decide(
        action: String?,
        carModeEnabled: Boolean,
        autoStartOnBoot: Boolean,
        overlayMode: String
    ): BootActionDecision {
        if (action.isNullOrBlank()) return BootActionDecision.IGNORE
        if (overlayMode == AppPreferences.OVERLAY_OFF) return BootActionDecision.IGNORE
        return when {
            action == ACTION_MY_PACKAGE_REPLACED -> BootActionDecision.RESTORE_UPGRADE
            action in SLEEP_ACTIONS -> if (carModeEnabled) BootActionDecision.NOTIFY_SLEEP else BootActionDecision.IGNORE
            action in WAKE_OR_BOOT_ACTIONS -> if (autoStartOnBoot) BootActionDecision.RESTORE_BOOT_OR_WAKE else BootActionDecision.IGNORE
            else -> BootActionDecision.IGNORE
        }
    }
}

/**
 * Silently restores the system floating button / proximity service after app upgrade,
 * boot, or car head unit ACC wake (FYT/Joying & Topway TS10S), and signals sleep on ACC OFF.
 * Never launches a foreground Activity or hijacks car navigation.
 */
class BootAutoStartReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val action = intent.action ?: return
        try {
            val prefs = AppPreferences.get(context)
            FytKeepAliveController.sync(context, prefs)
            when (
                BootAutoStartPolicy.decide(
                    action = action,
                    carModeEnabled = prefs.carModeEnabled,
                    autoStartOnBoot = prefs.autoStartOnBoot,
                    overlayMode = prefs.floatingOverlayMode
                )
            ) {
                BootActionDecision.RESTORE_UPGRADE -> {
                    AppEventLog.init(context)
                    AppEventLog.record("BOOT", "RESTORE_UPGRADE action=$action")
                    if (prefs.carModeEnabled) CarKeepAliveJobService.schedule(context)
                    ProximityService.start(context, fromBoot = true)
                }
                BootActionDecision.RESTORE_BOOT_OR_WAKE -> {
                    AppEventLog.init(context)
                    AppEventLog.record("BOOT", "RESTORE_WAKE action=$action")
                    if (prefs.carModeEnabled) CarKeepAliveJobService.schedule(context)
                    ProximityService.start(context, fromBoot = true)
                }
                BootActionDecision.NOTIFY_SLEEP -> {
                    AppEventLog.init(context)
                    AppEventLog.record("PWR", "BootReceiver sleep action=$action")
                    ProximityService.notifyExternalSleep(action)
                }
                BootActionDecision.IGNORE -> Unit
            }
        } catch (_: Exception) {
            // Safely ignore background FGS start restrictions on Android 14/15;
            // service will resume next time the user opens MJGate.
        }
    }
}
