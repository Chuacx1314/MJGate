package com.mjgate.service

import java.util.concurrent.atomic.AtomicLong

enum class ScanSlot {
    WIFI,
    BLE
}

/**
 * Coordinates 2.4GHz background scanning on car head units:
 * - Pauses background BLE/Wi-Fi scans briefly while an interactive gate command is executing.
 * - Staggers BLE active scan and Wi-Fi startScan() so they never overlap on the same radio beat.
 * - Enforces a 30s sliding-window quota on background BLE scans so Android 12+ (5 scans / 30s)
 *   always keeps at least 3 slots free for foreground gate open / diagnostics / key sharing.
 */
object RfScanCoordinator {
    const val DEFAULT_COMMAND_PAUSE_MS = 2_500L
    const val MIN_INTER_RADIO_GAP_MS = 800L
    const val SCAN_WINDOW_MS = 30_000L
    const val BG_BLE_MAX_SCANS_PER_WINDOW = 2
    const val BG_BLE_MIN_GAP_MS = 12_000L

    private val pausedUntilMs = AtomicLong(0L)
    private val lastBleScanMs = AtomicLong(Long.MIN_VALUE / 4)
    private val lastWifiScanMs = AtomicLong(Long.MIN_VALUE / 4)
    private val bleScanHistoryLock = Any()
    private val bleScanHistoryMs = ArrayDeque<Long>()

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

    private fun pruneBleHistoryLocked(nowMs: Long) {
        val cutoff = nowMs - SCAN_WINDOW_MS
        while (bleScanHistoryMs.isNotEmpty() && bleScanHistoryMs.first() <= cutoff) {
            bleScanHistoryMs.removeFirst()
        }
    }

    /** Records ANY BLE startScan() (foreground or background) into the 30s sliding window. */
    fun recordBleScanStarted(nowMs: Long = clockMs()) {
        lastBleScanMs.set(nowMs)
        synchronized(bleScanHistoryLock) {
            pruneBleHistoryLocked(nowMs)
            bleScanHistoryMs.addLast(nowMs)
        }
    }

    fun markBleScanStarted(nowMs: Long = clockMs()) {
        recordBleScanStarted(nowMs)
    }

    fun markWifiScanStarted(nowMs: Long = clockMs()) {
        lastWifiScanMs.set(nowMs)
    }

    fun recentBleScanCount(nowMs: Long = clockMs()): Int = synchronized(bleScanHistoryLock) {
        pruneBleHistoryLocked(nowMs)
        bleScanHistoryMs.size
    }

    fun canStartBleScan(nowMs: Long = clockMs()): Boolean =
        !isScanPaused(nowMs) && (nowMs - lastWifiScanMs.get()) >= MIN_INTER_RADIO_GAP_MS

    /** Strictly rate-limited background check leaving >= 3 of 5 Android 12 scan slots for foreground. */
    fun canStartBackgroundBleScan(nowMs: Long = clockMs()): Boolean {
        if (!canStartBleScan(nowMs)) return false
        if ((nowMs - lastBleScanMs.get()) < BG_BLE_MIN_GAP_MS) return false
        return recentBleScanCount(nowMs) < BG_BLE_MAX_SCANS_PER_WINDOW
    }

    fun canStartWifiScan(nowMs: Long = clockMs()): Boolean =
        !isScanPaused(nowMs) && (nowMs - lastBleScanMs.get()) >= MIN_INTER_RADIO_GAP_MS

    fun pickSlot(tickIndex: Int): ScanSlot = if ((tickIndex and 1) == 0) ScanSlot.WIFI else ScanSlot.BLE

    fun resetForTest() {
        pausedUntilMs.set(0L)
        lastBleScanMs.set(Long.MIN_VALUE / 4)
        lastWifiScanMs.set(Long.MIN_VALUE / 4)
        synchronized(bleScanHistoryLock) {
            bleScanHistoryMs.clear()
        }
    }
}
