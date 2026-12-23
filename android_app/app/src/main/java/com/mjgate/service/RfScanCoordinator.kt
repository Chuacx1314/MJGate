package com.mjgate.service

import java.util.concurrent.atomic.AtomicLong

enum class ScanSlot {
    WIFI,
    BLE
}

/**
 * Coordinates 2.4GHz background scanning on older single-chip car head units (e.g., Android 6.0.1 Sofia):
 * - Pauses background BLE/Wi-Fi scans briefly while an interactive gate command is executing.
 * - Staggers BLE active scan and Wi-Fi startScan() so they never overlap on the same radio beat.
 */
object RfScanCoordinator {
    const val DEFAULT_COMMAND_PAUSE_MS = 2_500L
    const val MIN_INTER_RADIO_GAP_MS = 800L

    private val pausedUntilMs = AtomicLong(0L)
    private val lastBleScanMs = AtomicLong(Long.MIN_VALUE / 4)
    private val lastWifiScanMs = AtomicLong(Long.MIN_VALUE / 4)

    @Volatile
    var clockMs: () -> Long = { System.currentTimeMillis() }

    fun pauseBackgroundScans(durationMs: Long = DEFAULT_COMMAND_PAUSE_MS) {
        if (durationMs <= 0L) return
        val until = clockMs() + durationMs
        while (true) {
            val prev = pausedUntilMs.get()
            if (until <= prev) return
            if (pausedUntilMs.compareAndSet(prev, until)) return
        }
    }

    fun isScanPaused(nowMs: Long = clockMs()): Boolean = nowMs < pausedUntilMs.get()

    fun markBleScanStarted(nowMs: Long = clockMs()) {
        lastBleScanMs.set(nowMs)
    }

    fun markWifiScanStarted(nowMs: Long = clockMs()) {
        lastWifiScanMs.set(nowMs)
    }

    fun canStartBleScan(nowMs: Long = clockMs()): Boolean =
        !isScanPaused(nowMs) && (nowMs - lastWifiScanMs.get()) >= MIN_INTER_RADIO_GAP_MS

    fun canStartWifiScan(nowMs: Long = clockMs()): Boolean =
        !isScanPaused(nowMs) && (nowMs - lastBleScanMs.get()) >= MIN_INTER_RADIO_GAP_MS

    fun pickSlot(tickIndex: Int): ScanSlot = if ((tickIndex and 1) == 0) ScanSlot.WIFI else ScanSlot.BLE

    fun resetForTest() {
        pausedUntilMs.set(0L)
        lastBleScanMs.set(Long.MIN_VALUE / 4)
        lastWifiScanMs.set(Long.MIN_VALUE / 4)
    }
}
