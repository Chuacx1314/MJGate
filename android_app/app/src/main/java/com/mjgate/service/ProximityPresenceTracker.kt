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
     * When [gpsConfirmedFar] && [immediateFarHide], hides immediately with zero debounce
     * (used only when no local Wi-Fi/BLE signal overrides GPS=FAR).
     */
    fun update(
        sample: ProximitySample,
        nowMs: Long,
        gpsConfirmedFar: Boolean = false,
        immediateFarHide: Boolean = false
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

        if (gpsConfirmedFar && immediateFarHide) {
            graceUntilMs = 0L
            consecutiveMisses = 0
            visible = false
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

enum class FunnelGeoState {
    NEAR,
    FAR,
    UNKNOWN
}

data class FunnelDecision(
    val sample: ProximitySample,
    val gpsConfirmedFar: Boolean,
    val immediateFarHide: Boolean,
    val runLocalRadios: Boolean,
    val nudgeHomeWifi: Boolean,
    val triggerEdgeWifiScan: Boolean
)

/**
 * Pure-Kotlin dual-layer proximity funnel policy (unit-testable):
 * - TRIGGER_GPS: pure GPS behavior (GPS=NEAR shows immediately; GPS=FAR hides immediately).
 * - TRIGGER_BLE_WIFI: ignores GPS; Wi-Fi/BLE decide directly.
 * - TRIGGER_ALL (dual-layer funnel):
 *     * Local physical hit (connected home Wi-Fi / passive scan / continuous BLE) ALWAYS wins,
 *       even if GPS reports FAR (stale/drifting fix).
 *     * GPS=FAR (with no local hit): stops active Wi-Fi/BLE scans and hides immediately (0 debounce).
 *     * GPS=NEAR (with no local hit): wakes Wi-Fi scan (on edge) + continuous BLE listener + optional
 *       Wi-Fi nudge; does NOT show the floating overlay until Wi-Fi or BLE confirms.
 *     * GPS=UNKNOWN (no GPS hardware / garage): never blocks; Wi-Fi + BLE run normally.
 */
object ProximityFunnelPolicy {
    fun evaluate(
        triggerSource: String,
        geoState: FunnelGeoState,
        prevGeoState: FunnelGeoState,
        localWifiConnectedHit: Boolean,
        localWifiScanHit: Boolean,
        localBleHit: Boolean
    ): FunnelDecision {
        val localConfirmed = localWifiConnectedHit || localWifiScanHit || localBleHit

        return when (triggerSource) {
            "GPS" -> when (geoState) {
                FunnelGeoState.NEAR -> FunnelDecision(
                    sample = ProximitySample.IN_RANGE,
                    gpsConfirmedFar = false,
                    immediateFarHide = false,
                    runLocalRadios = false,
                    nudgeHomeWifi = false,
                    triggerEdgeWifiScan = false
                )
                FunnelGeoState.FAR -> FunnelDecision(
                    sample = ProximitySample.OUT_OF_RANGE,
                    gpsConfirmedFar = true,
                    immediateFarHide = true,
                    runLocalRadios = false,
                    nudgeHomeWifi = false,
                    triggerEdgeWifiScan = false
                )
                FunnelGeoState.UNKNOWN -> FunnelDecision(
                    sample = ProximitySample.UNKNOWN,
                    gpsConfirmedFar = false,
                    immediateFarHide = false,
                    runLocalRadios = false,
                    nudgeHomeWifi = false,
                    triggerEdgeWifiScan = false
                )
            }
            "BLE_WIFI" -> FunnelDecision(
                sample = if (localConfirmed) ProximitySample.IN_RANGE else ProximitySample.OUT_OF_RANGE,
                gpsConfirmedFar = false,
                immediateFarHide = false,
                runLocalRadios = true,
                // Only nudge when home Wi-Fi is actually visible in fresh scans and not yet connected
                nudgeHomeWifi = !localWifiConnectedHit && localWifiScanHit,
                triggerEdgeWifiScan = false
            )
            else -> {
                // TRIGGER_ALL: GPS coarse geofence + Wi-Fi/BLE near-field confirmation (local hit wins over GPS=FAR)
                when {
                    localConfirmed -> FunnelDecision(
                        sample = ProximitySample.IN_RANGE,
                        gpsConfirmedFar = false,
                        immediateFarHide = false,
                        runLocalRadios = true,
                        // If home Wi-Fi is seen in fresh scan but NOT connected yet, allow backoff-gated nudge
                        // so LAN comes up quickly instead of staying stuck on slow BLE.
                        nudgeHomeWifi = !localWifiConnectedHit && localWifiScanHit,
                        triggerEdgeWifiScan = false
                    )
                    geoState == FunnelGeoState.FAR -> FunnelDecision(
                        sample = ProximitySample.OUT_OF_RANGE,
                        gpsConfirmedFar = true,
                        immediateFarHide = true,
                        runLocalRadios = false,
                        nudgeHomeWifi = false,
                        triggerEdgeWifiScan = false
                    )
                    geoState == FunnelGeoState.NEAR -> FunnelDecision(
                        sample = ProximitySample.OUT_OF_RANGE,
                        gpsConfirmedFar = false,
                        immediateFarHide = false,
                        runLocalRadios = true,
                        nudgeHomeWifi = !localWifiConnectedHit && localWifiScanHit,
                        triggerEdgeWifiScan = (prevGeoState != FunnelGeoState.NEAR)
                    )
                    else -> FunnelDecision(
                        // No GPS hardware / garage / expired fix: keep Wi-Fi + BLE running normally,
                        // but NEVER blindly nudge saved home Wi-Fi when not detected nearby.
                        sample = ProximitySample.UNKNOWN,
                        gpsConfirmedFar = false,
                        immediateFarHide = false,
                        runLocalRadios = true,
                        nudgeHomeWifi = !localWifiConnectedHit && localWifiScanHit,
                        triggerEdgeWifiScan = false
                    )
                }
            }
        }
    }
}
