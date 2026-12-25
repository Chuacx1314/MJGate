package com.mjgate.transport

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.content.pm.PackageManager
import android.location.LocationManager
import android.net.ConnectivityManager
import android.net.MacAddress
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.net.wifi.SupplicantState
import android.net.wifi.WifiConfiguration
import android.net.wifi.WifiInfo
import android.net.wifi.WifiManager
import android.net.wifi.WifiNetworkSpecifier
import android.net.wifi.WifiNetworkSuggestion
import android.os.Build
import android.os.SystemClock
import androidx.annotation.RequiresApi
import androidx.core.content.ContextCompat
import androidx.core.location.LocationManagerCompat
import com.mjgate.model.HomeWifiEntry
import com.mjgate.util.AppEventLog
import kotlinx.coroutines.delay
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull
import java.io.Closeable
import java.net.Inet4Address
import java.util.concurrent.CopyOnWriteArraySet
import java.util.concurrent.atomic.AtomicBoolean
import javax.net.SocketFactory
import kotlin.coroutines.resume

data class SoftApSession(
    val ssid: String,
    val gatewayIp: String,
    val socketFactory: SocketFactory,
    private val releaser: () -> Unit = {}
) : Closeable {
    override fun close() = releaser()
}

enum class ApVisibility {
    VISIBLE,
    CONFIRMED_ABSENT,
    UNKNOWN
}

data class PhoneNetworkInfo(
    val networkType: String,
    val wifiSsid: String,
    val localIpv4: String,
    val softApActive: Boolean,
    val softApSsid: String?,
    val vpnActive: Boolean = false
)

data class NearbyWifiCandidate(
    val ssid: String,
    val bssid: String,
    val rssiDbm: Int,
    val freqMhz: Int
) {
    fun bandLabel(): String = when {
        freqMhz in 2400..2500 -> "2.4G"
        freqMhz in 4900..5900 -> "5G"
        freqMhz in 5925..7125 -> "6G"
        else -> ""
    }

    fun toDisplayLabel(): String {
        val name = ssid.ifBlank { "隐藏 Wi-Fi" }
        val band = bandLabel().takeIf { it.isNotEmpty() }?.let { " · $it" }.orEmpty()
        val macTail = if (bssid.isNotEmpty()) " · ..:${bssid.takeLast(5)}" else ""
        return "$name$band$macTail (${rssiDbm} dBm)"
    }
}

object WifiSsidStatusHelper {
    const val MSG_DISCONNECTED = "未连接"
    const val MSG_MISSING_PERM = "缺少定位权限"
    const val MSG_NEED_LOCATION_SWITCH = "需开系统定位"
    const val MSG_HIDDEN_OR_BLOCKED = "系统隐藏/未读取"

    fun resolveDisplayText(
        isWifiConnected: Boolean,
        ssid: String,
        hasFineLocationPerm: Boolean,
        isLocationEnabled: Boolean
    ): String {
        if (ssid.isNotBlank()) return ssid
        if (!isWifiConnected) return MSG_DISCONNECTED
        return when {
            !hasFineLocationPerm -> MSG_MISSING_PERM
            !isLocationEnabled -> MSG_NEED_LOCATION_SWITCH
            else -> MSG_HIDDEN_OR_BLOCKED
        }
    }
}

/**
 * Pure-Kotlin backoff policy for disconnected-only home Wi-Fi nudges.
 * Allows up to 2 attempts at 30s spacing when the home Wi-Fi is actually visible in scans,
 * then backs off exponentially (2m -> 5m -> 15m) until Wi-Fi connects or wake/screen-on resets it.
 */
class HomeWifiNudgePolicy(
    private val baseIntervalMs: Long = 30_000L,
    private val maxFastAttempts: Int = 2,
    private val backoffScheduleMs: LongArray = longArrayOf(120_000L, 300_000L, 900_000L)
) {
    private var consecutiveAttempts = 0
    private var lastAttemptElapsedMs = Long.MIN_VALUE / 4

    fun requiredCooldownMs(): Long {
        if (consecutiveAttempts < maxFastAttempts) return baseIntervalMs
        val idx = (consecutiveAttempts - maxFastAttempts).coerceIn(0, backoffScheduleMs.lastIndex)
        return backoffScheduleMs[idx]
    }

    fun canAttempt(nowElapsedMs: Long): Boolean {
        if (lastAttemptElapsedMs <= 0L && consecutiveAttempts == 0) return true
        return (nowElapsedMs - lastAttemptElapsedMs) >= requiredCooldownMs()
    }

    fun recordAttempt(nowElapsedMs: Long) {
        lastAttemptElapsedMs = nowElapsedMs
        consecutiveAttempts++
    }

    fun reset() {
        consecutiveAttempts = 0
        lastAttemptElapsedMs = Long.MIN_VALUE / 4
    }

    fun attemptCount(): Int = consecutiveAttempts
}

/**
 * Dual-track persistent encrypted SoftAP connector:
 * - Android 6.0.1–9 (API 23–28): silent WifiManager WPA2 connect + bind Wi-Fi Network
 * - Android 10+ (API 29+): WifiNetworkSpecifier + ConnectivityManager.requestNetwork bound SocketFactory
 *
 * Connected SoftAP sessions stay alive across button taps until explicitly disconnected
 * or when the app exits, giving instant subsequent responses without repeated OS dialogs.
 */
class SoftApHelper(context: Context) {
    private val appContext = context.applicationContext
    private val wifiManager = appContext.getSystemService(Context.WIFI_SERVICE) as? WifiManager
    private val cm = appContext.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager

    private val sessionLock = Any()
    private val connectMutex = Mutex()

    @Volatile
    private var activeSession: ActiveSoftAp? = null
    private val homeWifiNudgePolicy = HomeWifiNudgePolicy()
    private var registeredSuggestionHash: Int = 0
    private var registeredSuggestions: List<WifiNetworkSuggestion> = emptyList()

    @Volatile
    private var cachedLiveWifiInfo: WifiInfo? = null

    private val sessionListeners = CopyOnWriteArraySet<(Boolean, String?) -> Unit>()

    init {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            registerLocationAwareWifiCallback()
        }
    }

    @RequiresApi(Build.VERSION_CODES.S)
    private fun registerLocationAwareWifiCallback() {
        val manager = cm ?: return
        try {
            val req = NetworkRequest.Builder()
                .addTransportType(NetworkCapabilities.TRANSPORT_WIFI)
                .build()
            val cb = object : ConnectivityManager.NetworkCallback(FLAG_INCLUDE_LOCATION_INFO) {
                override fun onCapabilitiesChanged(network: Network, networkCapabilities: NetworkCapabilities) {
                    (networkCapabilities.transportInfo as? WifiInfo)?.let {
                        cachedLiveWifiInfo = it
                    }
                }

                override fun onLost(network: Network) {
                    cachedLiveWifiInfo = null
                }
            }
            manager.registerNetworkCallback(req, cb)
        } catch (_: Exception) {
        }
    }

    fun hasFineLocationPermission(): Boolean =
        ContextCompat.checkSelfPermission(
            appContext,
            Manifest.permission.ACCESS_FINE_LOCATION
        ) == PackageManager.PERMISSION_GRANTED

    fun isLocationServiceEnabled(): Boolean {
        val lm = appContext.getSystemService(Context.LOCATION_SERVICE) as? LocationManager ?: return false
        return try {
            LocationManagerCompat.isLocationEnabled(lm)
        } catch (_: Exception) {
            false
        }
    }

    fun addSessionListener(listener: (Boolean, String?) -> Unit) {
        sessionListeners.add(listener)
    }

    fun removeSessionListener(listener: (Boolean, String?) -> Unit) {
        sessionListeners.remove(listener)
    }

    private class ActiveSoftAp(
        val ssid: String,
        val gatewayIp: String,
        val socketFactory: SocketFactory,
        val release: () -> Unit
    )

    fun isActive(): Boolean = activeSession != null

    fun activeSsid(): String? = activeSession?.ssid

    /**
     * Returns a non-closing handle to the live persistent session so callers can reuse it
     * without tearing down the temporary Wi-Fi after each request.
     */
    fun getActiveSession(expectedSsid: String? = null): SoftApSession? {
        val current = activeSession ?: return null
        if (!expectedSsid.isNullOrBlank() && current.ssid != expectedSsid) return null
        return SoftApSession(current.ssid, current.gatewayIp, current.socketFactory)
    }

    fun disconnectActive() {
        val old = synchronized(sessionLock) {
            val prev = activeSession
            activeSession = null
            prev
        }
        if (old != null) {
            try {
                old.release()
            } catch (_: Exception) {
            }
            notifyState(false, null)
        }
    }

    private fun installActiveSession(next: ActiveSoftAp) {
        val old = synchronized(sessionLock) {
            val prev = activeSession
            activeSession = next
            prev
        }
        if (old != null && old !== next) {
            try {
                old.release()
            } catch (_: Exception) {
            }
        }
        notifyState(true, next.ssid)
    }

    private fun clearIfSame(target: ActiveSoftAp) {
        val removed = synchronized(sessionLock) {
            if (activeSession === target) {
                activeSession = null
                true
            } else {
                false
            }
        }
        if (removed) notifyState(false, null)
    }

    private fun notifyState(active: Boolean, ssid: String?) {
        for (listener in sessionListeners) {
            try {
                listener.invoke(active, ssid)
            } catch (_: Exception) {
            }
        }
    }

    fun isWifiEnabled(): Boolean = try {
        wifiManager?.isWifiEnabled == true
    } catch (_: Exception) {
        false
    }

    /**
     * Accurately classifies current OS Wi-Fi sub-stage across Android 6.0.1–15:
     * DISCONNECTED -> HANDSHAKING (WPA) -> DHCP (COMPLETED, ip==0) -> HAS_IP -> ACTIVE_LAN.
     */
    @Suppress("DEPRECATION")
    fun getWifiConnectStage(): WifiConnectStage {
        if (isWifiOrEthernetActive()) return WifiConnectStage.ACTIVE_LAN
        val manager = cm
        if (manager != null) {
            try {
                val anyWifiNet = manager.allNetworks.firstOrNull { net ->
                    manager.getNetworkCapabilities(net)?.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) == true
                }
                if (anyWifiNet != null) {
                    val hasIpv4 = manager.getLinkProperties(anyWifiNet)?.linkAddresses
                        ?.any { la -> la.address is Inet4Address && !la.address.isLoopbackAddress } == true
                    if (hasIpv4) return WifiConnectStage.HAS_IP
                }
            } catch (_: Exception) {
            }
        }
        val wm = wifiManager ?: return WifiConnectStage.DISCONNECTED
        return try {
            val info = wm.connectionInfo ?: return WifiConnectStage.DISCONNECTED
            when (info.supplicantState) {
                SupplicantState.COMPLETED -> if (info.ipAddress != 0) WifiConnectStage.HAS_IP else WifiConnectStage.DHCP
                SupplicantState.AUTHENTICATING,
                SupplicantState.ASSOCIATING,
                SupplicantState.ASSOCIATED,
                SupplicantState.FOUR_WAY_HANDSHAKE,
                SupplicantState.GROUP_HANDSHAKE -> WifiConnectStage.HANDSHAKING
                else -> WifiConnectStage.DISCONNECTED
            }
        } catch (_: Exception) {
            WifiConnectStage.DISCONNECTED
        }
    }

    /**
     * Returns true when the OS Wi-Fi radio is actively authenticating / associating / completing
     * the WPA handshake OR obtaining a DHCP lease (meaning LAN is likely ~1-3s away).
     */
    fun isWifiActivelyConnecting(): Boolean =
        TransitionalRacePolicy.isActivelyConnecting(getWifiConnectStage())

    /**
     * Stage-aware wait for Wi-Fi readiness:
     * - Returns immediately on HAS_IP or ACTIVE_LAN (never stalls waiting for activeNetwork switch).
     * - Dynamically extends wait deadline from 4.5s to 8.0s while in HANDSHAKING or DHCP.
     * - Combines NetworkCallback.onAvailable with a lightweight 250ms stage poll for API 23 reliability.
     */
    suspend fun awaitWifiReadyOrHasIp(
        onStageChanged: ((WifiConnectStage) -> Unit)? = null
    ): WifiConnectStage {
        var lastStage = getWifiConnectStage()
        onStageChanged?.invoke(lastStage)
        if (TransitionalRacePolicy.isReadyForLanProbe(lastStage)) return lastStage

        val startMs = SystemClock.elapsedRealtime()
        var deadlineMs = startMs + TransitionalRacePolicy.waitTimeoutForStage(lastStage)
        val callbackReady = AtomicBoolean(false)
        val manager = cm
        val cb = object : ConnectivityManager.NetworkCallback() {
            override fun onAvailable(network: Network) {
                callbackReady.set(true)
            }
        }
        if (manager != null) {
            try {
                val request = NetworkRequest.Builder()
                    .addTransportType(NetworkCapabilities.TRANSPORT_WIFI)
                    .build()
                manager.registerNetworkCallback(request, cb)
            } catch (_: Exception) {
            }
        }
        try {
            while (true) {
                val cur = getWifiConnectStage()
                if (cur != lastStage) {
                    lastStage = cur
                    onStageChanged?.invoke(cur)
                }
                if (callbackReady.get()) {
                    return WifiConnectStage.ACTIVE_LAN
                }
                if (TransitionalRacePolicy.isReadyForLanProbe(cur)) {
                    return cur
                }
                val wantedDeadline = startMs + TransitionalRacePolicy.waitTimeoutForStage(cur)
                if (wantedDeadline > deadlineMs) deadlineMs = wantedDeadline
                val now = SystemClock.elapsedRealtime()
                if (now >= deadlineMs) return cur
                kotlinx.coroutines.delay(minOf(250L, deadlineMs - now))
            }
        } finally {
            if (manager != null) {
                try {
                    manager.unregisterNetworkCallback(cb)
                } catch (_: Exception) {
                }
            }
        }
    }

    /**
     * Suspends until a TRANSPORT_WIFI network becomes available or [timeoutMs] expires.
     * Unregisters callback automatically on completion or cancellation.
     */
    suspend fun awaitWifiAvailable(timeoutMs: Long): Boolean {
        if (isWifiOrEthernetActive()) return true
        val manager = cm ?: return false
        val request = NetworkRequest.Builder()
            .addTransportType(NetworkCapabilities.TRANSPORT_WIFI)
            .build()
        return withTimeoutOrNull(timeoutMs) {
            suspendCancellableCoroutine { cont ->
                val done = AtomicBoolean(false)
                val cb = object : ConnectivityManager.NetworkCallback() {
                    override fun onAvailable(network: Network) {
                        if (done.compareAndSet(false, true)) {
                            try {
                                manager.unregisterNetworkCallback(this)
                            } catch (_: Exception) {
                            }
                            if (cont.isActive) cont.resume(true)
                        }
                    }
                }
                try {
                    manager.registerNetworkCallback(request, cb)
                    // Re-check after registration to close the check-then-register race.
                    if (isWifiOrEthernetActive() && done.compareAndSet(false, true)) {
                        try {
                            manager.unregisterNetworkCallback(cb)
                        } catch (_: Exception) {
                        }
                        if (cont.isActive) cont.resume(true)
                    }
                } catch (_: Exception) {
                    if (done.compareAndSet(false, true) && cont.isActive) cont.resume(false)
                }
                cont.invokeOnCancellation {
                    if (done.compareAndSet(false, true)) {
                        try {
                            manager.unregisterNetworkCallback(cb)
                        } catch (_: Exception) {
                        }
                    }
                }
            }
        } ?: false
    }

    fun isWifiOrEthernetActive(): Boolean {
        val manager = cm ?: return false
        return try {
            val activeNet = manager.activeNetwork ?: return false
            val caps = manager.getNetworkCapabilities(activeNet) ?: return false
            caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) ||
                caps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET)
        } catch (_: Exception) {
            false
        }
    }

    fun isVpnActive(): Boolean {
        val manager = cm ?: return false
        return try {
            val active = manager.activeNetwork
            if (active != null && manager.getNetworkCapabilities(active)?.hasTransport(NetworkCapabilities.TRANSPORT_VPN) == true) {
                return true
            }
            @Suppress("DEPRECATION")
            manager.allNetworks.any { net ->
                manager.getNetworkCapabilities(net)?.hasTransport(NetworkCapabilities.TRANSPORT_VPN) == true
            }
        } catch (_: Exception) {
            false
        }
    }

    fun hasInternetCapability(): Boolean {
        val manager = cm ?: return false
        return try {
            val activeNet = manager.activeNetwork ?: return false
            val caps = manager.getNetworkCapabilities(activeNet) ?: return false
            caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
        } catch (_: Exception) {
            false
        }
    }

    fun networkFingerprint(): String {
        val manager = cm
        val activeNet = try { manager?.activeNetwork } catch (_: Exception) { null }
        val caps = try { activeNet?.let { manager?.getNetworkCapabilities(it) } } catch (_: Exception) { null }
        val wifi = caps?.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) == true
        val eth = caps?.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET) == true
        val cell = caps?.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) == true
        val vpn = isVpnActive()
        val ssid = if (wifi) currentSsid().orEmpty() else ""
        return "${activeNet?.toString().orEmpty()}|w=$wifi|e=$eth|c=$cell|v=$vpn|s=$ssid"
    }

    @SuppressLint("MissingPermission")
    fun checkTargetApVisibility(targetSsid: String): ApVisibility {
        if (targetSsid.isBlank() || !isWifiEnabled()) return ApVisibility.UNKNOWN
        val wm = wifiManager ?: return ApVisibility.UNKNOWN
        val hasFineLoc = ContextCompat.checkSelfPermission(
            appContext,
            Manifest.permission.ACCESS_FINE_LOCATION
        ) == PackageManager.PERMISSION_GRANTED
        if (!hasFineLoc) return ApVisibility.UNKNOWN
        return try {
            val results = wm.scanResults
            if (results.isEmpty()) {
                ApVisibility.UNKNOWN
            } else if (results.any { res ->
                    @Suppress("DEPRECATION")
                    res.SSID?.equals(targetSsid, ignoreCase = false) == true
                }
            ) {
                ApVisibility.VISIBLE
            } else {
                ApVisibility.CONFIRMED_ABSENT
            }
        } catch (_: Exception) {
            ApVisibility.UNKNOWN
        }
    }

    @Volatile
    private var lastScanRequestMs: Long = 0L

    fun isTargetApVisibleNearby(targetSsid: String): Boolean =
        checkTargetApVisibility(targetSsid) == ApVisibility.VISIBLE

    /**
     * Returns current connected (ssid, bssid), preferring API 29+ NetworkCapabilities.transportInfo
     * and falling back to WifiManager.connectionInfo for Android 6.0.1–9.
     */
    fun currentWifiIdentity(): Pair<String, String>? {
        val info: WifiInfo? = try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                val active = cm?.activeNetwork
                val caps = active?.let { cm?.getNetworkCapabilities(it) }
                val fromActive = caps?.transportInfo as? WifiInfo
                val live = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) cachedLiveWifiInfo else null
                val candidate = sequenceOf(fromActive, live, @Suppress("DEPRECATION") wifiManager?.connectionInfo)
                    .filterNotNull()
                    .firstOrNull { wi ->
                        HomeWifiEntry.normalizeSsid(wi.ssid).isNotEmpty() ||
                            HomeWifiEntry.normalizeBssid(wi.bssid).isNotEmpty()
                    }
                candidate ?: fromActive ?: @Suppress("DEPRECATION") wifiManager?.connectionInfo
            } else {
                @Suppress("DEPRECATION")
                wifiManager?.connectionInfo
            }
        } catch (_: Exception) {
            null
        }
        val ssid = HomeWifiEntry.normalizeSsid(info?.ssid)
        val bssid = HomeWifiEntry.normalizeBssid(info?.bssid)
        return if (ssid.isEmpty() && bssid.isEmpty()) null else ssid to bssid
    }

    fun currentSsid(): String? = currentWifiIdentity()?.first?.takeIf { it.isNotBlank() }

    /**
     * Reads cached Wi-Fi scan results filtered by elapsed-realtime freshness and RSSI floor.
     */
    @SuppressLint("MissingPermission")
    fun getNearbyWifiObservations(): List<WifiObservation> {
        if (!isWifiEnabled()) return emptyList()
        val wm = wifiManager ?: return emptyList()
        val hasFine = ContextCompat.checkSelfPermission(
            appContext,
            Manifest.permission.ACCESS_FINE_LOCATION
        ) == PackageManager.PERMISSION_GRANTED
        if (!hasFine) return emptyList()
        return try {
            val results = wm.scanResults ?: return emptyList()
            results.mapNotNull { res ->
                val ssidRaw = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                    res.wifiSsid?.toString()
                } else {
                    @Suppress("DEPRECATION")
                    res.SSID
                }
                val ssid = HomeWifiEntry.normalizeSsid(ssidRaw)
                val bssid = HomeWifiEntry.normalizeBssid(res.BSSID)
                if (ssid.isEmpty() && bssid.isEmpty()) null
                else WifiObservation(ssid = ssid, bssid = bssid, rssiDbm = res.level, timestampUs = res.timestamp)
            }
        } catch (_: Exception) {
            emptyList()
        }
    }

    /**
     * Rate-limited startScan() respecting API-adaptive cadence:
     * - API 23~27 (FYT/Joying 6.0.1–8.1): every 6s
     * - API 28+ (TS10S / modern phones): every 31s (respects OS 4 scans / 2 min cap)
     */
    @SuppressLint("MissingPermission")
    fun requestProximityScanIfDue(forceWakeBurst: Boolean = false) {
        if (!isWifiEnabled()) return
        val wm = wifiManager ?: return
        val hasFine = ContextCompat.checkSelfPermission(
            appContext,
            Manifest.permission.ACCESS_FINE_LOCATION
        ) == PackageManager.PERMISSION_GRANTED
        if (!hasFine) return
        val policy = WifiProximityMatcher.scanPolicyForSdk(Build.VERSION.SDK_INT)
        val now = SystemClock.elapsedRealtime()
        if (!forceWakeBurst && (now - lastScanRequestMs) < policy.minScanIntervalMs) return
        lastScanRequestMs = now
        try {
            @Suppress("DEPRECATION")
            wm.startScan()
        } catch (_: Exception) {
        }
    }

    fun hasFreshNearbyHomeWifi(rules: List<HomeWifiEntry>, apSsid: String): Boolean {
        val policy = WifiProximityMatcher.scanPolicyForSdk(Build.VERSION.SDK_INT)
        val obs = getNearbyWifiObservations()
        return WifiProximityMatcher.matchesFreshScan(
            rules = rules,
            apSsid = apSsid,
            observations = obs,
            nowElapsedMs = SystemClock.elapsedRealtime(),
            maxAgeMs = policy.maxResultAgeMs,
            minRssiDbm = policy.minRssiDbm
        )
    }

    fun resetHomeWifiNudgeBackoff() {
        homeWifiNudgePolicy.reset()
    }

    /**
     * Disconnected-only nudge toward saved home Wi-Fi (NEVER fights an active phone hotspot or Wi-Fi).
     * Requires fresh scan visibility ([hasFreshNearbyHomeWifi]) AND obeys [HomeWifiNudgePolicy] backoff.
     * - API < 29 (Android 6.0.1): matches configuredNetworks strictly against actually-scanned rules
     *   and calls enableNetwork + reconnect.
     * - API 29+ (Android 12 TS10S): registers high-priority WifiNetworkSuggestion ONLY for rules with a
     *   local-only password (never synced or logged).
     */
    @SuppressLint("MissingPermission")
    fun nudgeHomeWifiIfDisconnected(
        rules: List<HomeWifiEntry>,
        apSsid: String = "",
        passwordLookup: (HomeWifiEntry) -> String
    ): String? {
        if (rules.isEmpty() || !isWifiEnabled()) return null
        if (currentWifiIdentity() != null) {
            homeWifiNudgePolicy.reset()
            return null
        }
        val policy = WifiProximityMatcher.scanPolicyForSdk(Build.VERSION.SDK_INT)
        val now = SystemClock.elapsedRealtime()
        val obs = getNearbyWifiObservations()
        val visibleRules = rules.filter { rule ->
            WifiProximityMatcher.matchesFreshScan(
                rules = listOf(rule),
                apSsid = "",
                observations = obs,
                nowElapsedMs = now,
                maxAgeMs = policy.maxResultAgeMs,
                minRssiDbm = policy.minRssiDbm
            )
        }
        if (visibleRules.isEmpty()) return null
        if (!homeWifiNudgePolicy.canAttempt(now)) return null
        val wm = wifiManager ?: return null

        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            nudgeApi29Suggestions(wm, rules, passwordLookup, now)
        } else {
            nudgeLegacyConfigured(wm, visibleRules, now)
        }
    }

    @Suppress("DEPRECATION")
    @SuppressLint("MissingPermission")
    private fun nudgeLegacyConfigured(
        wm: WifiManager,
        visibleRules: List<HomeWifiEntry>,
        nowElapsed: Long
    ): String? {
        val configured = try { wm.configuredNetworks.orEmpty() } catch (_: Exception) { return null }
        val match = configured.firstOrNull { cfg ->
            val ssid = HomeWifiEntry.normalizeSsid(cfg.SSID)
            val bssid = HomeWifiEntry.normalizeBssid(cfg.BSSID)
            visibleRules.any { r ->
                (r.bssid.isNotEmpty() && bssid == r.bssid) ||
                    (r.ssid.isNotEmpty() && ssid == r.ssid)
            }
        } ?: return null
        homeWifiNudgePolicy.recordAttempt(nowElapsed)
        return try {
            wm.enableNetwork(match.networkId, false)
            wm.reconnect()
            val label = HomeWifiEntry.normalizeSsid(match.SSID).ifBlank { "id=${match.networkId}" }
            val nextSec = homeWifiNudgePolicy.requiredCooldownMs() / 1000L
            AppEventLog.record("WIFI", "催连已存家庭网络: $label (#${homeWifiNudgePolicy.attemptCount()}, 下次间隔 ${nextSec}s)")
            label
        } catch (_: Exception) {
            null
        }
    }

    @RequiresApi(Build.VERSION_CODES.Q)
    private fun nudgeApi29Suggestions(
        wm: WifiManager,
        rules: List<HomeWifiEntry>,
        passwordLookup: (HomeWifiEntry) -> String,
        nowElapsed: Long
    ): String? {
        val candidates = rules.mapNotNull { entry ->
            val pass = passwordLookup(entry)
            if (entry.ssid.isBlank() || pass.length < 8) null else entry to pass
        }
        if (candidates.isEmpty()) return null
        val digest = candidates.joinToString(";") { (e, p) -> "${e.ssid}|${e.bssid}|${p.hashCode()}" }.hashCode()
        if (digest == registeredSuggestionHash && registeredSuggestions.isNotEmpty()) {
            return null
        }
        homeWifiNudgePolicy.recordAttempt(nowElapsed)
        clearHomeWifiSuggestions()
        val built = candidates.mapNotNull { (e, pass) ->
            try {
                WifiNetworkSuggestion.Builder()
                    .setSsid(e.ssid)
                    .setWpa2Passphrase(pass)
                    .setPriority(100)
                    .setIsAppInteractionRequired(false)
                    .apply {
                        if (e.bssid.isNotEmpty()) {
                            setBssid(MacAddress.fromString(e.bssid))
                        }
                    }
                    .build()
            } catch (_: Exception) {
                null
            }
        }
        if (built.isEmpty()) return null
        return try {
            val status = wm.addNetworkSuggestions(built)
            if (status == WifiManager.STATUS_NETWORK_SUGGESTIONS_SUCCESS) {
                registeredSuggestions = built
                registeredSuggestionHash = digest
                val note = "注册 ${built.size} 条家庭 Wi-Fi 建议"
                AppEventLog.record("WIFI", note)
                note
            } else {
                AppEventLog.record("WIFI", "注册 Wi-Fi 建议返回 status=$status")
                null
            }
        } catch (_: Exception) {
            null
        }
    }

    fun clearHomeWifiSuggestions() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) return
        val wm = wifiManager ?: return
        val old = registeredSuggestions
        registeredSuggestions = emptyList()
        registeredSuggestionHash = 0
        if (old.isNotEmpty()) {
            try {
                wm.removeNetworkSuggestions(old)
            } catch (_: Exception) {
            }
        }
    }

    /**
     * Scans and returns all nearby Wi-Fi APs (2.4G/5G/6G, including hidden SSIDs with valid BSSID),
     * deduplicated by BSSID (or SSID if BSSID missing) and sorted strongest RSSI first.
     */
    @SuppressLint("MissingPermission")
    fun getNearbyWifiCandidates(): List<NearbyWifiCandidate> {
        if (!isWifiEnabled()) return emptyList()
        val wm = wifiManager ?: return emptyList()
        val hasFine = ContextCompat.checkSelfPermission(
            appContext,
            Manifest.permission.ACCESS_FINE_LOCATION
        ) == PackageManager.PERMISSION_GRANTED
        if (!hasFine) return emptyList()
        return try {
            val results = wm.scanResults ?: return emptyList()
            val bestByKey = LinkedHashMap<String, NearbyWifiCandidate>()
            for (res in results) {
                val ssidRaw = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                    res.wifiSsid?.toString()
                } else {
                    @Suppress("DEPRECATION")
                    res.SSID
                }
                val ssid = HomeWifiEntry.normalizeSsid(ssidRaw)
                val bssid = HomeWifiEntry.normalizeBssid(res.BSSID)
                if (ssid.isEmpty() && bssid.isEmpty()) continue
                val key = if (bssid.isNotEmpty()) "B:$bssid" else "S:$ssid"
                val candidate = NearbyWifiCandidate(ssid, bssid, res.level, res.frequency)
                val prev = bestByKey[key]
                if (prev == null || candidate.rssiDbm > prev.rssiDbm) {
                    bestByKey[key] = candidate
                }
            }
            bestByKey.values.sortedByDescending { it.rssiDbm }.take(30)
        } catch (_: Exception) {
            emptyList()
        }
    }

    fun getPhoneNetworkSummary(): PhoneNetworkInfo {
        val manager = cm
        val activeNet = try { manager?.activeNetwork } catch (_: Exception) { null }
        val caps = try { activeNet?.let { manager?.getNetworkCapabilities(it) } } catch (_: Exception) { null }
        val vpn = isVpnActive()
        val baseType = when {
            caps == null -> "离线"
            caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) -> "Wi-Fi"
            caps.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) -> "移动数据"
            caps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET) -> "以太网"
            caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN) -> "VPN 隧道"
            else -> "其他网络"
        }
        val netType = if (vpn && baseType != "离线" && !baseType.contains("VPN")) "$baseType (VPN)" else baseType
        val ipv4 = try {
            val lp = activeNet?.let { manager?.getLinkProperties(it) }
            lp?.linkAddresses
                ?.mapNotNull { it.address as? Inet4Address }
                ?.firstOrNull { !it.isLoopbackAddress }
                ?.hostAddress
                ?: ""
        } catch (_: Exception) {
            ""
        }
        val ssid = currentSsid().orEmpty()
        val isWifiConnected = caps?.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) == true
        val wifiLabel = WifiSsidStatusHelper.resolveDisplayText(
            isWifiConnected = isWifiConnected,
            ssid = ssid,
            hasFineLocationPerm = hasFineLocationPermission(),
            isLocationEnabled = isLocationServiceEnabled()
        )
        val activeAp = activeSession
        return PhoneNetworkInfo(
            networkType = netType,
            wifiSsid = wifiLabel,
            localIpv4 = ipv4.ifBlank { "无" },
            softApActive = activeAp != null,
            softApSsid = activeAp?.ssid,
            vpnActive = vpn
        )
    }

    @SuppressLint("MissingPermission")
    fun scanNearby24GhzSsids(): List<Pair<String, Int>> {
        val wm = wifiManager ?: return emptyList()
        val hasFineLoc = ContextCompat.checkSelfPermission(
            appContext,
            Manifest.permission.ACCESS_FINE_LOCATION
        ) == PackageManager.PERMISSION_GRANTED
        if (!hasFineLoc) return emptyList()

        return try {
            @Suppress("DEPRECATION")
            wm.startScan()
            val best = HashMap<String, Int>()
            for (res in wm.scanResults) {
                @Suppress("DEPRECATION")
                val ssid = res.SSID?.trim().orEmpty()
                if (ssid.isBlank() || ssid.startsWith("MJGate-", ignoreCase = true)) continue
                if (res.frequency !in 2400..2500) continue
                val prev = best[ssid]
                if (prev == null || res.level > prev) best[ssid] = res.level
            }
            best.entries.map { it.key to it.value }.sortedByDescending { it.second }
        } catch (_: Exception) {
            emptyList()
        }
    }

    fun capabilityLabel(): String = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
        "持久会话 · API 29+"
    } else {
        "持久会话 · API 23+"
    }

    suspend fun connectPersistent(ssid: String, pass: String): SoftApSession? = connectMutex.withLock {
        if (ssid.isBlank() || pass.length < 8) return@withLock null
        getActiveSession(ssid)?.let { return@withLock it }

        val created = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            connectApi29PlusPersistent(ssid, pass)
        } else {
            connectLegacyPersistent(ssid, pass)
        } ?: return@withLock null

        installActiveSession(created)
        SoftApSession(created.ssid, created.gatewayIp, created.socketFactory)
    }

    private suspend fun connectApi29PlusPersistent(ssid: String, pass: String): ActiveSoftAp? {
        val manager = cm ?: return null
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) return null
        if (!isWifiEnabled()) return null

        val specifier = WifiNetworkSpecifier.Builder()
            .setSsid(ssid)
            .setWpa2Passphrase(pass)
            .build()

        val request = NetworkRequest.Builder()
            .addTransportType(NetworkCapabilities.TRANSPORT_WIFI)
            .removeCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
            .setNetworkSpecifier(specifier)
            .build()

        return withTimeoutOrNull(60_000L) {
            suspendCancellableCoroutine { cont ->
                val done = AtomicBoolean(false)
                var holder: ActiveSoftAp? = null
                val cb = object : ConnectivityManager.NetworkCallback() {
                    override fun onAvailable(network: Network) {
                        if (done.compareAndSet(false, true)) {
                            val active = ActiveSoftAp(ssid, DEFAULT_AP_IP, network.socketFactory) {
                                try {
                                    manager.unregisterNetworkCallback(this)
                                } catch (_: Exception) {
                                }
                            }
                            holder = active
                            if (cont.isActive) {
                                cont.resume(active)
                            } else {
                                active.release()
                            }
                        }
                    }

                    override fun onLost(network: Network) {
                        holder?.let { clearIfSame(it) }
                    }

                    override fun onUnavailable() {
                        if (done.compareAndSet(false, true) && cont.isActive) {
                            cont.resume(null)
                        }
                    }
                }
                try {
                    manager.requestNetwork(request, cb)
                } catch (_: Exception) {
                    if (done.compareAndSet(false, true) && cont.isActive) cont.resume(null)
                }
                cont.invokeOnCancellation {
                    if (done.compareAndSet(false, true)) {
                        try {
                            manager.unregisterNetworkCallback(cb)
                        } catch (_: Exception) {
                        }
                    }
                }
            }
        }
    }

    @Suppress("DEPRECATION")
    private suspend fun connectLegacyPersistent(ssid: String, pass: String): ActiveSoftAp? {
        val wm = wifiManager ?: return null
        val manager = cm ?: return null
        val prevNetId = try {
            wm.connectionInfo?.networkId ?: -1
        } catch (_: Exception) {
            -1
        }

        val addedNetId = try {
            if (!wm.isWifiEnabled) {
                wm.isWifiEnabled = true
                delay(1500L)
            }
            val cfg = WifiConfiguration().apply {
                SSID = "\"$ssid\""
                preSharedKey = "\"$pass\""
                allowedKeyManagement.set(WifiConfiguration.KeyMgmt.WPA_PSK)
                priority = 9999
            }
            val netId = wm.addNetwork(cfg)
            if (netId == -1) return null
            wm.disconnect()
            wm.enableNetwork(netId, true)
            wm.reconnect()
            netId
        } catch (_: Exception) {
            return null
        }

        var wifiNetwork: Network? = null
        val deadline = System.currentTimeMillis() + 10_000L
        while (System.currentTimeMillis() < deadline) {
            val activeSsid = currentSsid()
            if (activeSsid == ssid) {
                wifiNetwork = findWifiNetwork(manager)
                if (wifiNetwork != null) break
            }
            delay(350L)
        }

        val targetNetwork = wifiNetwork ?: findWifiNetwork(manager)
        if (targetNetwork == null) {
            restoreLegacy(wm, addedNetId, prevNetId)
            return null
        }

        val prevBound = try {
            manager.boundNetworkForProcess
        } catch (_: Exception) {
            null
        }
        try {
            manager.bindProcessToNetwork(targetNetwork)
        } catch (_: Exception) {
        }

        return ActiveSoftAp(ssid, DEFAULT_AP_IP, targetNetwork.socketFactory) {
            try {
                manager.bindProcessToNetwork(prevBound)
            } catch (_: Exception) {
            }
            restoreLegacy(wm, addedNetId, prevNetId)
        }
    }

    @Suppress("DEPRECATION")
    private fun findWifiNetwork(manager: ConnectivityManager): Network? {
        return manager.allNetworks.firstOrNull { net ->
            val caps = manager.getNetworkCapabilities(net)
            caps?.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) == true
        }
    }

    @Suppress("DEPRECATION")
    private fun restoreLegacy(wm: WifiManager, addedNetId: Int, prevNetId: Int) {
        try {
            wm.removeNetwork(addedNetId)
            if (prevNetId != -1 && prevNetId != addedNetId) {
                wm.enableNetwork(prevNetId, true)
                wm.reconnect()
            }
        } catch (_: Exception) {
        }
    }

    companion object {
        const val DEFAULT_AP_IP = "192.168.4.1"
    }
}
