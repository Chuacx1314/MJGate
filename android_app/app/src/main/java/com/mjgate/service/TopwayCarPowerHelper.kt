package com.mjgate.service

import android.content.Context
import android.content.Intent

enum class ReverseEdge {
    NONE,
    ENTERED,
    EXITED
}

/**
 * Pure-Kotlin dual-edge detector for Topway reverse camera broadcasts (DO_MUTE / DO_UNMUTE).
 * Reports ENTERED on 0 -> non-zero and EXITED on non-zero -> 0 transitions so the overlay
 * collapses once when entering reverse and restores its prior state when exiting reverse.
 */
class ReverseStateEdgeTracker {
    var isReverseActive: Boolean = false
        private set

    fun transition(reverseActive: Boolean): ReverseEdge = when {
        !isReverseActive && reverseActive -> {
            isReverseActive = true
            ReverseEdge.ENTERED
        }
        isReverseActive && !reverseActive -> {
            isReverseActive = false
            ReverseEdge.EXITED
        }
        else -> ReverseEdge.NONE
    }

    fun update(reverseActive: Boolean): Boolean = transition(reverseActive) == ReverseEdge.ENTERED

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
    const val REVERSE_RESTORE_DELAY_MS = 250L
    const val BLE_STATE_ON_DELAY_MS = 800L

    /**
     * Parses the optional "reverse" extra on DO_MUTE / DO_UNMUTE:
     * - Explicit extra always wins (non-zero = in reverse).
     * - DO_UNMUTE without "reverse" is treated as exiting reverse (false).
     * - DO_MUTE without "reverse" (e.g. pure phone call mute) returns null (ignored).
     */
    fun parseReverseExtra(action: String?, hasReverseExtra: Boolean, reverseValue: Int): Boolean? = when {
        hasReverseExtra -> reverseValue != 0
        action == ACTION_DO_UNMUTE -> false
        else -> null
    }

    fun isTopwayServiceInstalled(context: Context): Boolean = try {
        context.packageManager.getPackageInfo(TOPWAY_SERVICE_PACKAGE, 0)
        true
    } catch (_: Exception) {
        false
    }

    /** Asks TWService to immediately echo current sleep/ACC state (DO_SLEEP/DO_WAKEUP + ACC_ON/ACC_OFF). */
    fun requestPowerSync(context: Context) {
        try {
            context.sendBroadcast(Intent(ACTION_GET_POWER))
        } catch (_: Exception) {
        }
    }

    /** Asks TWService to immediately echo current sleep/ACC and mute/reverse states. */
    fun requestInitialSync(context: Context) {
        requestPowerSync(context)
        try {
            context.sendBroadcast(Intent(ACTION_GET_MUTE))
        } catch (_: Exception) {
        }
    }
}
