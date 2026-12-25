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
     * Android 6.0.1 (API < 24) Bluedroid BluetoothLeScanner frequently stalls with code=2 or
     * silently returns 0 advertising packets; prefer legacy startLeScan directly on API < 24.
     */
    fun shouldPreferLegacyForSdk(sdkInt: Int, nowMs: Long = clockMs()): Boolean =
        sdkInt < 24 || shouldPreferLegacy(nowMs)

    fun reset() {
        preferLegacyUntilMs = 0L
    }
}
