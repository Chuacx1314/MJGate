package com.mjgate.service

import android.content.Context
import android.content.Intent

/**
 * Pure-Kotlin rising-edge detector for Topway reverse camera broadcasts (DO_MUTE / DO_UNMUTE).
 * Returns true ONLY on 0 -> non-zero transitions so the 2038 overlay re-pins once per gear shift
 * instead of flickering on repeated mute updates.
 */
class ReverseStateEdgeTracker {
    var isReverseActive: Boolean = false
        private set

    fun update(reverseActive: Boolean): Boolean {
        val entered = !isReverseActive && reverseActive
        isReverseActive = reverseActive
        return entered
    }

    fun reset() {
        isReverseActive = false
    }
}

/**
 * Constants and safe system probes for Topway head units (com.tw.service v85 / com.tw.reverse).
 * Strictly isolated from FYT (com.syu.ms) and regular Android phones.
 */
object TopwayCarPowerHelper {
    const val TOPWAY_SERVICE_PACKAGE = "com.tw.service"

    const val ACTION_ACC_ON = "com.unisound.intent.action.ACC_ON"
    const val ACTION_ACC_OFF = "com.unisound.intent.action.ACC_OFF"
    const val ACTION_DO_SLEEP = "com.unisound.intent.action.DO_SLEEP"
    const val ACTION_DO_WAKEUP = "com.unisound.intent.action.DO_WAKEUP"
    const val ACTION_DO_SHUTDOWN = "com.unisound.intent.action.DO_SHUTDOWN"
    const val ACTION_ZLINK_POWER_OFF = "com.zjinnova.zlink.action.POWER_OFF"
    const val ACTION_GET_POWER = "com.unisound.intent.action.GET_POWER"
    const val ACTION_DO_MUTE = "com.unisound.intent.action.DO_MUTE"
    const val ACTION_DO_UNMUTE = "com.unisound.intent.action.DO_UNMUTE"
    const val ACTION_GET_MUTE = "com.unisound.intent.action.GET_MUTE"
    const val ACTION_NET_WK = "com.unisound.intent.action.NET_WK"
    const val EXTRA_REVERSE = "reverse"

    const val REVERSE_REPIN_DELAY_MS = 400L
    const val BLE_STATE_ON_DELAY_MS = 800L

    fun isTopwayServiceInstalled(context: Context): Boolean = try {
        context.packageManager.getPackageInfo(TOPWAY_SERVICE_PACKAGE, 0)
        true
    } catch (_: Exception) {
        false
    }

    /** Asks TWService to immediately echo current sleep/ACC and mute/reverse states. */
    fun requestInitialSync(context: Context) {
        try {
            context.sendBroadcast(Intent(ACTION_GET_POWER))
        } catch (_: Exception) {
        }
        try {
            context.sendBroadcast(Intent(ACTION_GET_MUTE))
        } catch (_: Exception) {
        }
    }
}
