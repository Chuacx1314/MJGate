package com.mjgate.service

enum class ProximitySample {
    IN_RANGE,
    OUT_OF_RANGE,
    UNKNOWN
}

/**
 * Pure-Kotlin presence debouncer with persisted "last parked at home" wake grace:
 * - Immediately shows when in range (first match).
 * - Stays continuously visible while in range.
 * - After wake / cold start, if last parked at home, stays visible for [wakeGraceMs] (default 45s)
 *   so disconnected Wi-Fi, phone hotspot connections in the garage, or missing GPS never cause flicker.
 * - Fresh GPS=FAR (for [hideAfterMisses] consecutive evaluations) exits grace early.
 * - Works seamlessly on no-GPS head units (GPS stays UNKNOWN; Wi-Fi/BLE decide after grace expires).
 */
class ProximityPresenceTracker(
    private val hideAfterMisses: Int = 2,
    private val wakeGraceMs: Long = DEFAULT_WAKE_GRACE_MS
) {
    private var visible: Boolean = false
    private var consecutiveMisses: Int = 0
    private var graceUntilMs: Long = 0L

    fun isVisible(): Boolean = visible

    fun isInWakeGrace(nowMs: Long): Boolean = visible && nowMs < graceUntilMs

    fun initFromPersistedHome(wasAtHome: Boolean, nowMs: Long, startGrace: Boolean = true) {
        consecutiveMisses = 0
        if (wasAtHome) {
            visible = true
            graceUntilMs = if (startGrace) nowMs + wakeGraceMs else 0L
        } else {
            visible = false
            graceUntilMs = 0L
        }
    }

    fun beginWakeGrace(nowMs: Long) {
        if (!visible) return
        consecutiveMisses = 0
        graceUntilMs = nowMs + wakeGraceMs
    }

    /**
     * Backward-compatible boolean overload (no wake grace).
     */
    fun update(inRange: Boolean): Boolean =
        update(
            sample = if (inRange) ProximitySample.IN_RANGE else ProximitySample.OUT_OF_RANGE,
            nowMs = Long.MAX_VALUE / 2,
            gpsConfirmedFar = false
        )

    /**
     * Returns updated visibility state after one tri-state proximity evaluation.
     */
    fun update(
        sample: ProximitySample,
        nowMs: Long,
        gpsConfirmedFar: Boolean = false
    ): Boolean {
        if (sample == ProximitySample.IN_RANGE) {
            consecutiveMisses = 0
            graceUntilMs = 0L
            visible = true
            return true
        }

        if (!visible) {
            return false
        }

        // Fresh valid GPS=FAR breaks wake grace early (still debounced by hideAfterMisses).
        if (gpsConfirmedFar) {
            graceUntilMs = 0L
        } else if (nowMs < graceUntilMs) {
            return true
        }

        consecutiveMisses++
        if (consecutiveMisses >= hideAfterMisses.coerceAtLeast(1)) {
            visible = false
            consecutiveMisses = 0
            graceUntilMs = 0L
        }
        return visible
    }

    fun reset() {
        visible = false
        consecutiveMisses = 0
        graceUntilMs = 0L
    }

    companion object {
        const val DEFAULT_WAKE_GRACE_MS = 45_000L
    }
}
