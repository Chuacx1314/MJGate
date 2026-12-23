package com.mjgate.transport

import com.mjgate.model.HomeWifiEntry

data class WifiObservation(
    val ssid: String,
    val bssid: String,
    val rssiDbm: Int,
    val timestampUs: Long
)

data class WifiScanPolicy(
    val minScanIntervalMs: Long,
    val maxResultAgeMs: Long,
    val minRssiDbm: Int
)

/**
 * Pure-Kotlin matcher & API-adaptive scan policy for dual connected + nearby Wi-Fi proximity.
 * - Android 6.0.1–8.1 (API 23~27, no OS scan throttling): 6s scan / 12s freshness window.
 * - Android 9+ (API 28+, OS cap 4 scans / 2 min): 31s scan / 36s freshness window (+ wake burst).
 */
object WifiProximityMatcher {
    const val DEFAULT_MIN_RSSI_DBM = -80

    fun scanPolicyForSdk(sdkInt: Int): WifiScanPolicy = if (sdkInt < 28) {
        WifiScanPolicy(
            minScanIntervalMs = 6_000L,
            maxResultAgeMs = 12_000L,
            minRssiDbm = DEFAULT_MIN_RSSI_DBM
        )
    } else {
        WifiScanPolicy(
            minScanIntervalMs = 31_000L,
            maxResultAgeMs = 36_000L,
            minRssiDbm = DEFAULT_MIN_RSSI_DBM
        )
    }

    fun matchesEntry(entry: HomeWifiEntry, ssid: String?, bssid: String?): Boolean {
        if (!entry.isValid()) return false
        val normBssid = HomeWifiEntry.normalizeBssid(bssid)
        val normSsid = HomeWifiEntry.normalizeSsid(ssid)
        return if (entry.bssid.isNotEmpty()) {
            // Locked router or hidden pure-BSSID rule: exact BSSID match required (zero spoofing/collision)
            normBssid.isNotEmpty() && normBssid == entry.bssid
        } else {
            // Mesh / SSID-only rule
            normSsid.isNotEmpty() && normSsid == entry.ssid
        }
    }

    fun matchesConnected(
        rules: List<HomeWifiEntry>,
        apSsid: String,
        connectedSsid: String?,
        connectedBssid: String?
    ): Boolean {
        val cleanSsid = HomeWifiEntry.normalizeSsid(connectedSsid)
        val cleanBssid = HomeWifiEntry.normalizeBssid(connectedBssid)
        if (cleanSsid.isEmpty() && cleanBssid.isEmpty()) return false
        if (apSsid.isNotBlank() && cleanSsid == apSsid.trim()) return true
        return rules.any { matchesEntry(it, cleanSsid, cleanBssid) }
    }

    /**
     * Checks nearby Wi-Fi scan results enforcing BOTH elapsed-realtime freshness and RSSI floor.
     */
    fun matchesFreshScan(
        rules: List<HomeWifiEntry>,
        apSsid: String,
        observations: List<WifiObservation>,
        nowElapsedMs: Long,
        maxAgeMs: Long,
        minRssiDbm: Int = DEFAULT_MIN_RSSI_DBM
    ): Boolean {
        val cleanAp = apSsid.trim()
        if (cleanAp.isEmpty() && rules.isEmpty()) return false
        for (obs in observations) {
            if (obs.rssiDbm < minRssiDbm) continue
            if (obs.timestampUs <= 0L) continue
            val obsMs = obs.timestampUs / 1000L
            val ageMs = nowElapsedMs - obsMs
            // Reject stale caches and absurd future timestamps (allow slight 5s clock jitter)
            if (ageMs < -5_000L || ageMs > maxAgeMs) continue
            val cleanSsid = HomeWifiEntry.normalizeSsid(obs.ssid)
            val cleanBssid = HomeWifiEntry.normalizeBssid(obs.bssid)
            if (cleanAp.isNotEmpty() && cleanSsid == cleanAp) return true
            if (rules.any { matchesEntry(it, cleanSsid, cleanBssid) }) return true
        }
        return false
    }
}
