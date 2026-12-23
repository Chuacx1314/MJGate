package com.mjgate.transport

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkRequest
import android.os.Build
import com.mjgate.data.DeviceRepository
import com.mjgate.model.GateDeviceProfile
import com.mjgate.model.TransportLink
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull
import java.util.concurrent.ConcurrentHashMap

/**
 * Pure-Kotlin dispatch planner for AUTO mode:
 * - Phone mode: sorts strictly by measured latency (lowest wins).
 * - Car mode: prioritizes LAN > REMOTE > BLE > AP so the head unit uses fast ~100-300ms HTTP
 *   and avoids holding the ESP32's single BLE connection slot.
 *   If BLE finishes its passive scan first while LAN/REMOTE are still probing, waits up to
 *   CAR_HTTP_GRACE_MS (900ms) for HTTP before falling back to BLE.
 */
object LinkDispatchPlanner {
    const val CAR_HTTP_GRACE_MS = 900L

    fun priorityOf(link: TransportLink, carMode: Boolean): Int {
        if (!carMode) return 0
        return when (link) {
            TransportLink.LAN -> 0
            TransportLink.REMOTE -> 1
            TransportLink.BLE -> 2
            TransportLink.AP -> 3
            TransportLink.OFFLINE -> 4
        }
    }

    fun sortReadyLinks(links: List<ProbedLink>, carMode: Boolean): List<ProbedLink> =
        if (!carMode) {
            links.sortedBy { it.latencyMs }
        } else {
            links.sortedWith(compareBy<ProbedLink>({ priorityOf(it.link, true) }, { it.latencyMs }))
        }

    fun shouldWaitForHttpGrace(
        winner: ProbedLink,
        carMode: Boolean,
        pendingLinks: Set<TransportLink>
    ): Boolean = carMode &&
        winner.link == TransportLink.BLE &&
        (TransportLink.LAN in pendingLinks || TransportLink.REMOTE in pendingLinks)
}

enum class LinkProbeState {
    READY,
    FAILED,
    SKIPPED
}

data class ProbedLink(
    val link: TransportLink,
    val state: LinkProbeState,
    val latencyMs: Long,
    val timestampMs: Long,
    val endpoint: String = "",
    val rssi: Int? = null,
    val detail: String = ""
)

/**
 * Parallel pre-probe & Happy-Eyeballs coordinator:
 * - Only runs read-only, side-effect-free probes (LAN /api/info, BLE passive scan, Remote /api/info).
 * - Deduplicates concurrent races per (profileId, networkFingerprint) so onResume warmUp and
 *   an immediate button tap share the exact same in-flight probes.
 * - Automatically invalidates cached readiness whenever Android reports a network switch.
 */
class LinkProbeManager(
    context: Context,
    private val lan: LanHttpTransport,
    private val mdns: MdnsDiscovery,
    private val ble: BleGattTransport,
    private val softAp: SoftApHelper,
    private val remote: RemoteTunnelTransport,
    private val geo: GateLocationHelper,
    private val repo: DeviceRepository
) {
    private val appContext = context.applicationContext
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val cacheLock = Any()
    private val results = ConcurrentHashMap<String, MutableMap<TransportLink, ProbedLink>>()
    private val resultFingerprints = ConcurrentHashMap<String, String>()
    private val activeRaces = ConcurrentHashMap<String, ActiveRace>()
    private val raceMutex = Mutex()

    private class ActiveRace(
        val key: String,
        val profileId: String,
        val fingerprint: String,
        val job: Job,
        expectedLinks: Set<TransportLink>,
        val lock: Any = Any(),
        val completed: MutableMap<TransportLink, ProbedLink> = HashMap(),
        val pending: MutableSet<TransportLink> = HashSet(expectedLinks),
        val waiters: MutableList<RaceWaiter> = ArrayList(),
        var finished: Boolean = false
    ) {
        data class RaceWaiter(
            val excluded: Set<TransportLink>,
            val allowedTargets: Set<TransportLink>?,
            val allowRemote: Boolean,
            val carMode: Boolean,
            val deferred: CompletableDeferred<ProbedLink?>
        )

        fun record(probe: ProbedLink) {
            synchronized(lock) {
                pending.remove(probe.link)
                completed[probe.link] = probe
                if (probe.state == LinkProbeState.READY) {
                    val it = waiters.iterator()
                    while (it.hasNext()) {
                        val w = it.next()
                        if (probe.link !in w.excluded &&
                            (w.allowRemote || probe.link != TransportLink.REMOTE) &&
                            (w.allowedTargets == null || probe.link in w.allowedTargets) &&
                            !w.deferred.isCompleted
                        ) {
                            w.deferred.complete(probe)
                            it.remove()
                        }
                    }
                }
            }
        }

        fun completeAll() {
            synchronized(lock) {
                finished = true
                pending.clear()
                for (w in waiters) {
                    if (!w.deferred.isCompleted) w.deferred.complete(null)
                }
                waiters.clear()
            }
        }

        fun pendingLinks(excluded: Set<TransportLink>, allowRemote: Boolean): Set<TransportLink> =
            synchronized(lock) {
                pending.filterTo(HashSet()) {
                    it !in excluded && (allowRemote || it != TransportLink.REMOTE)
                }
            }

        fun bestReady(
            excluded: Set<TransportLink>,
            allowRemote: Boolean,
            carMode: Boolean,
            allowedTargets: Set<TransportLink>? = null
        ): ProbedLink? = synchronized(lock) {
            val candidates = completed.values.filter {
                it.state == LinkProbeState.READY &&
                    it.link !in excluded &&
                    (allowRemote || it.link != TransportLink.REMOTE) &&
                    (allowedTargets == null || it.link in allowedTargets)
            }
            LinkDispatchPlanner.sortReadyLinks(candidates, carMode).firstOrNull()
        }

        fun registerWaiter(
            excluded: Set<TransportLink>,
            allowRemote: Boolean,
            carMode: Boolean = false,
            allowedTargets: Set<TransportLink>? = null
        ): CompletableDeferred<ProbedLink?> {
            val def = CompletableDeferred<ProbedLink?>()
            synchronized(lock) {
                val existing = completed.values.filter {
                    it.state == LinkProbeState.READY &&
                        it.link !in excluded &&
                        (allowRemote || it.link != TransportLink.REMOTE) &&
                        (allowedTargets == null || it.link in allowedTargets)
                }
                val best = LinkDispatchPlanner.sortReadyLinks(existing, carMode).firstOrNull()
                if (best != null) {
                    def.complete(best)
                } else if (finished || (allowedTargets != null && allowedTargets.none { it in pending })) {
                    def.complete(null)
                } else {
                    waiters.add(RaceWaiter(excluded, allowedTargets, allowRemote, carMode, def))
                }
            }
            return def
        }
    }

    init {
        registerNetworkInvalidator()
    }

    private fun registerNetworkInvalidator() {
        val cm = appContext.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager ?: return
        val cb = object : ConnectivityManager.NetworkCallback() {
            override fun onAvailable(network: Network) = invalidate()
            override fun onLost(network: Network) = invalidate()
        }
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
                cm.registerDefaultNetworkCallback(cb)
            } else {
                cm.registerNetworkCallback(NetworkRequest.Builder().build(), cb)
            }
        } catch (_: Exception) {
        }
    }

    fun invalidate(profileId: String? = null) {
        synchronized(cacheLock) {
            if (profileId == null) {
                results.clear()
                resultFingerprints.clear()
            } else {
                results.remove(profileId)
                resultFingerprints.remove(profileId)
            }
        }
    }

    fun markFailed(profileId: String, link: TransportLink, detail: String = "发送前不可达") {
        val now = System.currentTimeMillis()
        synchronized(cacheLock) {
            val map = results.getOrPut(profileId) { HashMap() }
            map[link] = ProbedLink(link, LinkProbeState.FAILED, Long.MAX_VALUE, now, detail = detail)
        }
    }

    fun ttlFor(link: TransportLink): Long = when (link) {
        TransportLink.BLE -> BLE_TTL_MS
        TransportLink.LAN, TransportLink.REMOTE -> NET_TTL_MS
        else -> NET_TTL_MS
    }

    fun getFreshReadyLinks(
        profile: GateDeviceProfile,
        allowRemote: Boolean,
        carMode: Boolean = false
    ): List<ProbedLink> {
        val fp = softAp.networkFingerprint()
        val now = System.currentTimeMillis()
        synchronized(cacheLock) {
            val savedFp = resultFingerprints[profile.id]
            if (savedFp != null && savedFp != fp) {
                results.remove(profile.id)
                resultFingerprints.remove(profile.id)
                return emptyList()
            }
            val map = results[profile.id] ?: return emptyList()
            val fresh = map.values.filter { p ->
                p.state == LinkProbeState.READY &&
                    (allowRemote || p.link != TransportLink.REMOTE) &&
                    (now - p.timestampMs) <= ttlFor(p.link)
            }
            return LinkDispatchPlanner.sortReadyLinks(fresh, carMode)
        }
    }

    fun getLastSnapshot(profileId: String): Map<TransportLink, ProbedLink> {
        synchronized(cacheLock) {
            return results[profileId]?.toMap().orEmpty()
        }
    }

    fun warmUp(profile: GateDeviceProfile) {
        scope.launch {
            try {
                getOrStartRace(profile, allowRemote = true)
            } catch (_: Exception) {
            }
        }
    }

    suspend fun awaitNextReadyLink(
        profile: GateDeviceProfile,
        allowRemote: Boolean,
        excluded: Set<TransportLink>,
        carMode: Boolean = false
    ): ProbedLink? {
        val race = getOrStartRace(profile, allowRemote)
        val filteredExcluded = if (allowRemote) excluded else (excluded + TransportLink.REMOTE)
        val first = race.registerWaiter(filteredExcluded, allowRemote, carMode).await() ?: return null
        if (!allowRemote && first.link == TransportLink.REMOTE) return null

        val pendingNow = race.pendingLinks(filteredExcluded, allowRemote)
        if (!LinkDispatchPlanner.shouldWaitForHttpGrace(first, carMode, pendingNow)) {
            return first
        }

        // Car-mode grace window: BLE passive scan won first, give LAN/REMOTE up to 900ms
        // so car head unit uses fast HTTP and avoids occupying the ESP32's single BLE slot.
        val deadlineMs = System.currentTimeMillis() + LinkDispatchPlanner.CAR_HTTP_GRACE_MS
        val httpTargets = buildSet {
            add(TransportLink.LAN)
            if (allowRemote) add(TransportLink.REMOTE)
        }
        val lanHit = race.bestReady(filteredExcluded, allowRemote, carMode = true, allowedTargets = setOf(TransportLink.LAN))
        if (lanHit != null) return lanHit

        while (true) {
            val rem = deadlineMs - System.currentTimeMillis()
            if (rem <= 0L) break
            val curPending = race.pendingLinks(filteredExcluded, allowRemote)
            val lanStillPending = TransportLink.LAN in curPending
            val remoteStillPending = allowRemote && (TransportLink.REMOTE in curPending)
            val remoteReady = race.bestReady(filteredExcluded, allowRemote, carMode = true, allowedTargets = setOf(TransportLink.REMOTE))
            if (remoteReady != null && !lanStillPending) {
                return remoteReady
            }
            if (!lanStillPending && !remoteStillPending) {
                break
            }
            val targetSet = if (remoteReady != null) setOf(TransportLink.LAN) else httpTargets
            val waiter = race.registerWaiter(filteredExcluded, allowRemote, carMode = true, allowedTargets = targetSet)
            val hit = withTimeoutOrNull(rem) { waiter.await() } ?: break
            if (hit.link == TransportLink.LAN) return hit
            if (hit.link == TransportLink.REMOTE && TransportLink.LAN !in race.pendingLinks(filteredExcluded, allowRemote)) {
                return hit
            }
        }
        return race.bestReady(filteredExcluded, allowRemote, carMode = true, allowedTargets = httpTargets) ?: first
    }

    private suspend fun getOrStartRace(profile: GateDeviceProfile, allowRemote: Boolean): ActiveRace {
        val fp = softAp.networkFingerprint()
        val key = "${profile.id}|$fp"
        return raceMutex.withLock {
            val existing = activeRaces[key]
            if (existing != null && existing.job.isActive) {
                return@withLock existing
            }

            // Prepare fresh map for this fingerprint
            synchronized(cacheLock) {
                if (resultFingerprints[profile.id] != fp) {
                    results[profile.id] = HashMap()
                    resultFingerprints[profile.id] = fp
                }
            }

            lateinit var holder: ActiveRace
            val job = scope.launch {
                try {
                    runParallelProbes(profile, fp, allowRemote) { probe ->
                        synchronized(cacheLock) {
                            if (resultFingerprints[profile.id] == fp) {
                                results.getOrPut(profile.id) { HashMap() }[probe.link] = probe
                            }
                        }
                        holder.record(probe)
                    }
                } finally {
                    holder.completeAll()
                    activeRaces.remove(key, holder)
                }
            }
            val expected = buildSet {
                add(TransportLink.BLE)
                add(TransportLink.LAN)
                if (allowRemote) add(TransportLink.REMOTE)
            }
            holder = ActiveRace(key, profile.id, fp, job, expectedLinks = expected)
            activeRaces[key] = holder
            holder
        }
    }

    private suspend fun runParallelProbes(
        profile: GateDeviceProfile,
        fingerprint: String,
        allowRemote: Boolean,
        onResult: (ProbedLink) -> Unit
    ) = coroutineScope {
        val now = System.currentTimeMillis()
        val geoCheck = geo.evaluateCurrentZone(profile)
        val isFar = (geoCheck.zone == GeoZone.FAR)
        val hasWifiOrEth = softAp.isWifiOrEthernetActive()
        val hasVpn = softAp.isVpnActive()
        val hasInternet = softAp.hasInternetCapability()

        val jobs = ArrayList<Job>(3)

        // 1. BLE passive broadcast scan (0 GATT connections used!)
        jobs += launch {
            val res = when {
                isFar -> ProbedLink(TransportLink.BLE, LinkProbeState.SKIPPED, Long.MAX_VALUE, now, detail = "GPS 远距已跳过")
                !ble.isHardwareSupported() -> ProbedLink(TransportLink.BLE, LinkProbeState.SKIPPED, Long.MAX_VALUE, now, detail = "无硬件")
                !ble.hasBlePermissions() -> ProbedLink(TransportLink.BLE, LinkProbeState.SKIPPED, Long.MAX_VALUE, now, detail = "缺权限")
                !ble.isAdapterEnabled() -> ProbedLink(TransportLink.BLE, LinkProbeState.SKIPPED, Long.MAX_VALUE, now, detail = "未开启")
                else -> {
                    val probe = ble.probeDevice(profile.deviceId, BLE_SCAN_MS)
                    val doneAt = System.currentTimeMillis()
                    if (probe.found) {
                        ProbedLink(
                            link = TransportLink.BLE,
                            state = LinkProbeState.READY,
                            latencyMs = probe.scanMs + BLE_HANDSHAKE_ESTIMATE_MS,
                            timestampMs = doneAt,
                            endpoint = profile.deviceId,
                            rssi = probe.rssi,
                            detail = probe.detail
                        )
                    } else {
                        ProbedLink(TransportLink.BLE, LinkProbeState.FAILED, Long.MAX_VALUE, doneAt, detail = probe.detail)
                    }
                }
            }
            onResult(res)
        }

        // 2. LAN parallel probe (staticIp + cached mDNS + NSD discovery; NO blocking mjgate.local DNS!)
        jobs += launch {
            val canLan = (hasWifiOrEth || hasVpn) && (!isFar || hasVpn)
            val res = when {
                isFar && !hasVpn -> ProbedLink(TransportLink.LAN, LinkProbeState.SKIPPED, Long.MAX_VALUE, now, detail = "GPS 远距已跳过")
                !canLan -> ProbedLink(TransportLink.LAN, LinkProbeState.SKIPPED, Long.MAX_VALUE, now, detail = "非局域网且无 VPN")
                else -> probeLanFast(profile, hasWifiOrEth)
            }
            onResult(res)
        }

        // 3. Remote HTTPS Encrypted Tunnel probe (GET /api/info + verify device_id)
        if (allowRemote) {
            jobs += launch {
                val res = when {
                    !profile.hasRemoteConfig() -> ProbedLink(TransportLink.REMOTE, LinkProbeState.SKIPPED, Long.MAX_VALUE, now, detail = "未配置")
                    !hasInternet -> ProbedLink(TransportLink.REMOTE, LinkProbeState.SKIPPED, Long.MAX_VALUE, now, detail = "无外网")
                    else -> {
                        val pr = remote.probeInfo(profile)
                        val doneAt = System.currentTimeMillis()
                        if (pr.ok && pr.info != null) {
                            if (pr.info.fw.isNotBlank() && pr.info.fw != "?") {
                                repo.updateCachedFwVersion(profile.id, pr.info.fw)
                            }
                            ProbedLink(
                                link = TransportLink.REMOTE,
                                state = LinkProbeState.READY,
                                latencyMs = pr.latencyMs,
                                timestampMs = doneAt,
                                endpoint = profile.remoteUrl,
                                detail = pr.detail
                            )
                        } else {
                            ProbedLink(TransportLink.REMOTE, LinkProbeState.FAILED, Long.MAX_VALUE, doneAt, detail = pr.detail)
                        }
                    }
                }
                onResult(res)
            }
        }

        jobs.forEach { it.join() }
        // Suppress unused lint warning for fingerprint parameter
        if (fingerprint.isEmpty()) return@coroutineScope
    }

    private suspend fun probeLanFast(profile: GateDeviceProfile, allowMdns: Boolean): ProbedLink = coroutineScope {
        val candidates = buildList {
            if (profile.staticIp.isNotBlank()) add(profile.staticIp.trim())
            if (allowMdns) {
                mdns.getCachedIp()?.let { if (!contains(it)) add(it) }
            }
        }

        val deferreds = candidates.map { ip ->
            async(Dispatchers.IO) { probeLanHost(profile, ip) }
        }
        val mdnsDef = if (allowMdns) {
            async(Dispatchers.IO) {
                val hit = mdns.discoverFirst(profile.deviceId, 1200L) ?: return@async null
                if (hit.hostIp in candidates) null else probeLanHost(profile, hit.hostIp)
            }
        } else {
            null
        }

        var best: ProbedLink? = null
        for (d in deferreds) {
            val r = d.await()
            if (r != null && (best == null || r.latencyMs < best.latencyMs)) {
                best = r
            }
        }
        if (best != null) {
            mdnsDef?.cancel()
            return@coroutineScope best
        }
        val fromMdns = mdnsDef?.await()
        if (fromMdns != null) return@coroutineScope fromMdns

        ProbedLink(
            TransportLink.LAN,
            LinkProbeState.FAILED,
            Long.MAX_VALUE,
            System.currentTimeMillis(),
            detail = "局域网未响应"
        )
    }

    private fun probeLanHost(profile: GateDeviceProfile, host: String): ProbedLink? {
        val t0 = System.currentTimeMillis()
        return try {
            val info = lan.getInfoProbe(host)
            val dt = System.currentTimeMillis() - t0
            if (profile.deviceId.isNotBlank() && info.deviceId.isNotBlank() &&
                !info.deviceId.equals(profile.deviceId, ignoreCase = true)
            ) {
                return null
            }
            if (info.fw.isNotBlank() && info.fw != "?") {
                repo.updateCachedFwVersion(profile.id, info.fw)
            }
            ProbedLink(
                link = TransportLink.LAN,
                state = LinkProbeState.READY,
                latencyMs = dt,
                timestampMs = System.currentTimeMillis(),
                endpoint = host,
                detail = "$host (${dt}ms)"
            )
        } catch (_: Exception) {
            null
        }
    }

    companion object {
        const val NET_TTL_MS = 25_000L
        const val BLE_TTL_MS = 12_000L
        private const val BLE_SCAN_MS = 1600L
        // Passive scan finds adv in ~200-300ms; add modest GATT handshake estimate so LAN (30ms) wins
        // when both are available, while fast remote HTTPS still competes fairly.
        private const val BLE_HANDSHAKE_ESTIMATE_MS = 280L
    }
}
