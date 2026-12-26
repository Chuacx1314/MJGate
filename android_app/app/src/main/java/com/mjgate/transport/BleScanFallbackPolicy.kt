package com.mjgate.transport

/**
 * Pure-Kotlin global BLE scan fallback coordinator for Android 6.0.1 (Bluedroid) car head units.
 *
 * When BluetoothLeScanner.startScan fails with:
 * - code=2 (SCAN_FAILED_APPLICATION_REGISTRATION_FAILED)
 * - code=3 (SCAN_FAILED_INTERNAL_ERROR)
 * - code=5 (SCAN_FAILED_OUT_OF_HARDWARE_RESOURCES)
 * this process seamlessly falls back to legacy BluetoothAdapter.startLeScan() for 60s
 * before retrying the modern scanner (or immediately resets on Bluetooth STATE_ON).
 */
object BleScanFallbackPolicy {
    const val LEGACY_STICKY_MS = 60_000L

    @Volatile
    private var preferLegacyUntilMs: Long = 0L

    var clockMs: () -> Long = { System.currentTimeMillis() }

    fun shouldFallbackToLegacy(errorCode: Int): Boolean =
        errorCode == 2 || errorCode == 3 || errorCode == 5

    fun recordLegacyFallback(errorCode: Int, nowMs: Long = clockMs()) {
        if (!shouldFallbackToLegacy(errorCode)) return
        preferLegacyUntilMs = nowMs + LEGACY_STICKY_MS
    }

    /** Records a silent 0-packet BluetoothLeScanner result so subsequent scans use legacy startLeScan. */
    fun recordSilentEmptyFallback(nowMs: Long = clockMs()) {
        preferLegacyUntilMs = nowMs + LEGACY_STICKY_MS
    }

    fun shouldPreferLegacy(nowMs: Long = clockMs()): Boolean = nowMs < preferLegacyUntilMs

    /**
     * Always tries BluetoothLeScanner first when clean (including Android 6.0.1, where
     * adapter.startLeScan() can return false in 0ms while BluetoothLeScanner works),
     * falling back to legacy startLeScan only during the 60s cooldown after code=2/3/5 or 0 packets.
     */
    fun shouldPreferLegacyForSdk(@Suppress("UNUSED_PARAMETER") sdkInt: Int, nowMs: Long = clockMs()): Boolean =
        shouldPreferLegacy(nowMs)

    /** Clears sticky legacy cooldown immediately if adapter.startLeScan() returns false. */
    fun recordLegacyStartFailed() {
        reset()
    }

    fun reset() {
        preferLegacyUntilMs = 0L
    }
}
