package com.mjgate.transport

import android.content.ContentResolver
import android.content.Context
import android.net.Uri
import com.mjgate.crypto.GateCrypto
import com.mjgate.data.AppPreferences
import com.mjgate.data.DeviceRepository
import com.mjgate.model.AuditLogEntry
import com.mjgate.model.DeviceInfo
import com.mjgate.model.DeviceStatus
import com.mjgate.model.GateApiException
import com.mjgate.model.GateDeviceProfile
import com.mjgate.model.IssuedKeyResult
import com.mjgate.model.KeyRole
import com.mjgate.model.KeySlotInfo
import com.mjgate.model.LinkageConfig
import com.mjgate.model.MqttConfigModel
import com.mjgate.model.NetConfigModel
import com.mjgate.model.OtaStatusModel
import com.mjgate.model.PeriphConfigModel
import com.mjgate.model.PowerPolicy
import com.mjgate.model.RbacGuard
import com.mjgate.model.RelayAllConfig
import com.mjgate.model.RelayChannelConfig
import com.mjgate.model.RelayMode
import com.mjgate.model.TransportLink
import com.mjgate.model.TransportMode
import com.mjgate.service.RfScanCoordinator
import com.mjgate.util.AppEventLog
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONObject
import javax.net.SocketFactory

data class CommandResult(
    val json: JSONObject,
    val link: TransportLink,
    val rssi: Int? = null,
    val latencyMs: Long = 0L,
    val endpoint: String = ""
)

/**
 * MJGate v1.3 Parallel Pre-Probe Racing Router:
 *   - AUTO:
 *       0. Reuse active persistent SoftAP session (0ms)
 *       1. Check GPS geofence (FAR skips BLE/SoftAP and non-VPN LAN in 0ms)
 *       2. Use freshest READY link from parallel pre-probe table (LAN / BLE / Remote HTTPS)
 *       3. If cold-start, race read-only probes in parallel and dispatch strictly ONCE to winner
 *       4. On pre-send failure, relay instantly to next READY link; never double-send mutating cmds
 *       5. Last resort: smart SoftAP fallback (skipped when GPS=FAR or target SSID CONFIRMED_ABSENT)
 *   - Manual modes (BLE / LAN / AP / REMOTE): strict single-link execution for testing
 */
class TransportRouter(context: Context) {
    private val appContext = context.applicationContext
    val repo = DeviceRepository.get(appContext)
    val prefs = AppPreferences.get(appContext)
    val lan = LanHttpTransport()
    val mdns = MdnsDiscovery(appContext)
    val ble = BleGattTransport(appContext)
    val softAp = SoftApHelper(appContext)
    val remote = RemoteTunnelTransport(appContext)
    val geo = GateLocationHelper(appContext)
    val go2rtc = Go2RtcClient(appContext, softAp, geo) { deviceId ->
        prefs.getLocalCamAdminToken(deviceId)
    }
    val probeManager = LinkProbeManager(appContext, lan, mdns, ble, softAp, remote, geo, repo)

    fun warmUp(profile: GateDeviceProfile) = probeManager.warmUp(profile)

    fun invalidateProbes(profileId: String? = null) = probeManager.invalidate(profileId)

    fun getLastGeoCheck(profile: GateDeviceProfile): GeoCheckResult = geo.evaluateCurrentZone(profile)

    private fun isTerminalDeviceError(code: String): Boolean = when (code) {
        "ERR_LOCKED_OUT",
        "ERR_FORBIDDEN",
        "ERR_COOLDOWN",
        "ERR_REPLAY",
        "ERR_AUTH_FAILED",
        "ERR_NONCE_INVALID",
        "ERR_BAD_PARAM",
        "ERR_PAIR_CLOSED",
        "ERR_OTA_FAILED",
        "ERR_REMOTE_ACCESS",
        "ERR_REMOTE_FORBIDDEN",
        "ERR_REMOTE_HDR_TOO_LARGE",
        "ERR_REMOTE_CHUNKED" -> true
        else -> false
    }

    private fun isMutatingCommand(cmd: String): Boolean = when (cmd) {
        "relay_trigger", "relay_set", "relay_countdown", "factory_reset", "reboot" -> true
        else -> false
    }

    suspend fun testBlePing(profile: GateDeviceProfile): BlePingResult = withContext(Dispatchers.IO) {
        val t0 = System.currentTimeMillis()
        if (!ble.isHardwareSupported()) {
            return@withContext BlePingResult(false, null, ble.lastMtu, null, null, 0L, "硬件检测", "设备不支持 BLE")
        }
        if (!ble.hasBlePermissions()) {
            return@withContext BlePingResult(false, null, ble.lastMtu, null, null, 0L, "权限检测", "缺少蓝牙扫描/连接权限")
        }
        if (!ble.isAdapterEnabled()) {
            return@withContext BlePingResult(false, null, ble.lastMtu, null, null, 0L, "蓝牙开关", "手机蓝牙未开启")
        }
        return@withContext try {
            val pt = JSONObject().put("cmd", "ping").toString().toByteArray(Charsets.UTF_8)
            val key = profile.keyBytes()
            var sentCounter = 0L
            var sentNonce = ByteArray(12)
            val ex = ble.exchangeEncryptedDetailed(profile.deviceId) { nonce ->
                sentNonce = nonce
                sentCounter = repo.allocateNextCounter(profile.id)
                GateCrypto.sealFrame(key, GateCrypto.DIR_CLIENT_CMD, profile.slotId, sentCounter, nonce, pt)
            }
            val respStr = GateCrypto.openVerifiedResponse(
                key, ex.responseBytes, GateCrypto.DIR_ESP_RESP, profile.slotId, sentCounter, sentNonce
            )
            val j = JSONObject(respStr)
            throwIfErr(j)
            BlePingResult(
                ok = true,
                rssi = ex.rssi,
                mtu = ex.mtu,
                statusFlags = ex.statusFlags,
                uptimeS = j.optLong("uptime_s", 0L),
                totalMs = System.currentTimeMillis() - t0,
                stage = "加密通信成功"
            )
        } catch (e: GateApiException) {
            BlePingResult(
                ok = false,
                rssi = ble.lastRssi,
                mtu = ble.lastMtu,
                statusFlags = ble.lastStatusFlags,
                uptimeS = null,
                totalMs = System.currentTimeMillis() - t0,
                stage = e.code,
                error = e.detail
            )
        } catch (e: Exception) {
            BlePingResult(
                ok = false,
                rssi = ble.lastRssi,
                mtu = ble.lastMtu,
                statusFlags = ble.lastStatusFlags,
                uptimeS = null,
                totalMs = System.currentTimeMillis() - t0,
                stage = "连接/校验",
                error = e.message ?: "BLE 测试失败"
            )
        }
    }

    suspend fun executeCommand(
        profile: GateDeviceProfile,
        cmd: String,
        args: JSONObject? = null,
        allowSoftAp: Boolean = true,
        allowRemote: Boolean = true,
        modeOverride: TransportMode? = null,
        onProgress: ((String) -> Unit)? = null
    ): CommandResult = withContext(Dispatchers.IO) {
        RbacGuard.requireAdmin(profile.role, cmd)

        val mode = modeOverride ?: prefs.transportMode
        val carMode = prefs.carModeEnabled
        val mutating = isMutatingCommand(cmd)
        // Briefly pause background BLE/Wi-Fi scans so 6.0.1 single-chip 2.4GHz gives TX priority.
        RfScanCoordinator.pauseBackgroundScans(RfScanCoordinator.DEFAULT_COMMAND_PAUSE_MS)
        val payloadJson = JSONObject().apply {
            put("cmd", cmd)
            if (args != null) put("args", args)
        }.toString()
        val plaintext = payloadJson.toByteArray(Charsets.UTF_8)
        val key = profile.keyBytes()
        val errors = ArrayList<String>()
        val chPart = args?.takeIf { it.has("ch") }?.let { " CH${it.optInt("ch")}" }.orEmpty()
        val cmdTag = "$cmd$chPart (mode=${mode.shortLabel})"

        fun logCmdSuccess(res: CommandResult): CommandResult {
            if (mutating) {
                val triedPart = if (errors.isNotEmpty()) " prevErr=[${errors.joinToString(" | ")}]" else ""
                com.mjgate.util.AppEventLog.record(
                    "CMD",
                    "成功 $cmdTag link=${res.link.shortCode} rtt=${res.latencyMs}ms$triedPart"
                )
            }
            return res
        }

        fun logCmdFailure(err: Throwable) {
            if (mutating) {
                val raw = "${err.javaClass.simpleName}: ${err.message.orEmpty()}"
                val detailPart = if (errors.isNotEmpty() && !raw.contains(errors.first())) {
                    " links=[${errors.joinToString(" | ")}]"
                } else {
                    ""
                }
                com.mjgate.util.AppEventLog.record("CMD", "失败 $cmdTag raw=$raw$detailPart")
            }
        }

        fun cacheFwIfPresent(res: CommandResult) {
            if (cmd == "status" || cmd == "ota_status") {
                val fw = res.json.optString("fw", "").trim()
                if (fw.isNotBlank()) repo.updateCachedFwVersion(profile.id, fw)
            }
            logCmdSuccess(res)
        }

        suspend fun tryBle(): CommandResult? {
            if (!ble.isHardwareSupported()) {
                errors.add("BLE: 无硬件")
                return null
            }
            if (!ble.hasBlePermissions()) {
                errors.add("BLE: 缺权限")
                return null
            }
            if (!ble.isAdapterEnabled()) {
                errors.add("BLE: 未开启")
                return null
            }
            var frameSent = false
            return try {
                var sentCounter = 0L
                var sentNonce = ByteArray(12)
                val ex = ble.exchangeEncryptedDetailed(
                    targetDeviceId = profile.deviceId,
                    allowWarmReuse = carMode && prefs.carBleWarmReuse,
                    onBeforeSend = { frameSent = true }
                ) { nonce ->
                    sentNonce = nonce
                    sentCounter = repo.allocateNextCounter(profile.id)
                    GateCrypto.sealFrame(key, GateCrypto.DIR_CLIENT_CMD, profile.slotId, sentCounter, nonce, plaintext)
                }
                val respStr = GateCrypto.openVerifiedResponse(
                    key, ex.responseBytes, GateCrypto.DIR_ESP_RESP, profile.slotId, sentCounter, sentNonce
                )
                val respJson = JSONObject(respStr)
                throwIfErr(respJson)
                repo.setLastLinkLabel("BLE")
                CommandResult(
                    json = respJson,
                    link = TransportLink.BLE,
                    rssi = ex.rssi,
                    latencyMs = ex.totalMs,
                    endpoint = profile.deviceId
                ).also { cacheFwIfPresent(it) }
            } catch (e: GateApiException) {
                if (isTerminalDeviceError(e.code)) {
                    logCmdFailure(e)
                    throw e
                }
                if (mutating && frameSent) {
                    val ex = GateApiException("ERR_DELIVERY_UNKNOWN", "蓝牙指令已发出但未收到回执，为防双触发已停止重试")
                    logCmdFailure(ex)
                    throw ex
                }
                errors.add("BLE: ${e.message ?: e.code}")
                probeManager.markFailed(profile.id, TransportLink.BLE, e.code)
                null
            } catch (e: Exception) {
                if (mutating && frameSent) {
                    val ex = GateApiException("ERR_DELIVERY_UNKNOWN", "蓝牙指令已发出但回执中断，为防双触发已停止重试")
                    logCmdFailure(ex)
                    throw ex
                }
                errors.add("BLE: ${e.javaClass.simpleName}: ${e.message}")
                probeManager.markFailed(profile.id, TransportLink.BLE, e.message ?: "失败")
                null
            }
        }

        fun tryLanHost(host: String): CommandResult? {
            var frameSent = false
            return try {
                val res = sendHttpCommand(profile, host, key, plaintext, TransportLink.LAN, null) { frameSent = true }
                repo.setLastLinkLabel("${res.link.shortCode} · $host")
                cacheFwIfPresent(res)
                res
            } catch (e: GateApiException) {
                if (isTerminalDeviceError(e.code)) {
                    logCmdFailure(e)
                    throw e
                }
                if (mutating && frameSent) {
                    val ex = GateApiException("ERR_DELIVERY_UNKNOWN", "局域网指令已发出但未收到回执，为防双触发已停止重试")
                    logCmdFailure(ex)
                    throw ex
                }
                errors.add("LAN($host): ${e.message ?: e.code}")
                null
            } catch (e: Exception) {
                if (mutating && frameSent) {
                    val ex = GateApiException("ERR_DELIVERY_UNKNOWN", "局域网指令已发出但回执中断，为防双触发已停止重试")
                    logCmdFailure(ex)
                    throw ex
                }
                errors.add("LAN($host): ${e.javaClass.simpleName}: ${e.message}")
                null
            }
        }

        suspend fun tryLanManual(): CommandResult? {
            val lanCandidates = buildList {
                if (profile.staticIp.isNotBlank()) add(profile.staticIp.trim())
                mdns.getCachedIp()?.let { if (!contains(it)) add(it) }
            }
            for (host in lanCandidates) {
                tryLanHost(host)?.let { return it }
            }
            val discovered = mdns.discoverFirst(profile.deviceId, 1400L)
            if (discovered != null && discovered.hostIp !in lanCandidates) {
                tryLanHost(discovered.hostIp)?.let { return it }
            }
            if (profile.mdnsHost.isNotBlank() && profile.mdnsHost.trim() !in lanCandidates) {
                tryLanHost(profile.mdnsHost.trim())?.let { return it }
            }
            return null
        }

        fun tryRemote(strictMode: Boolean): CommandResult? {
            if (!profile.hasRemoteConfig()) {
                val msg = "未配置远程加密通道地址"
                errors.add("REM: $msg")
                if (strictMode) throw GateApiException("ERR_REMOTE_UNCONFIGURED", msg)
                return null
            }
            var frameSent = false
            return try {
                val t0 = System.currentTimeMillis()
                val nonce = remote.getChallenge(profile)
                val counter = repo.allocateNextCounter(profile.id)
                val frame = GateCrypto.sealFrame(key, GateCrypto.DIR_CLIENT_CMD, profile.slotId, counter, nonce, plaintext)
                val respBytes = remote.postEncryptedFrame(profile, "/api/cmd", frame) { frameSent = true }
                val respStr = GateCrypto.openVerifiedResponse(
                    key, respBytes, GateCrypto.DIR_ESP_RESP, profile.slotId, counter, nonce
                )
                val respJson = JSONObject(respStr)
                throwIfErr(respJson)
                repo.setLastLinkLabel("REM")
                CommandResult(
                    json = respJson,
                    link = TransportLink.REMOTE,
                    latencyMs = System.currentTimeMillis() - t0,
                    endpoint = RemoteTunnelTransport.extractHostDisplay(profile.remoteUrl)
                ).also { cacheFwIfPresent(it) }
            } catch (e: GateApiException) {
                if (isTerminalDeviceError(e.code)) {
                    logCmdFailure(e)
                    throw e
                }
                if (mutating && frameSent) {
                    val ex = GateApiException("ERR_DELIVERY_UNKNOWN", "远程指令已发出但未收到回执，为防双触发已停止重试")
                    logCmdFailure(ex)
                    throw ex
                }
                errors.add("REM: ${e.message ?: e.detail}")
                probeManager.markFailed(profile.id, TransportLink.REMOTE, e.detail)
                if (strictMode) {
                    logCmdFailure(e)
                    throw e
                }
                null
            } catch (e: Exception) {
                if (mutating && frameSent) {
                    val ex = GateApiException("ERR_DELIVERY_UNKNOWN", "远程指令已发出但回执中断，为防双触发已停止重试")
                    logCmdFailure(ex)
                    throw ex
                }
                errors.add("REM: ${e.javaClass.simpleName}: ${e.message}")
                probeManager.markFailed(profile.id, TransportLink.REMOTE, e.message ?: "失败")
                if (strictMode) {
                    val ex = GateApiException("ERR_REMOTE_UNREACHABLE", e.message ?: "远程通道连接失败")
                    logCmdFailure(ex)
                    throw ex
                }
                null
            }
        }

        suspend fun trySoftAp(allowConnectDialog: Boolean): CommandResult? {
            // 1. Live persistent session reuse
            softAp.getActiveSession(profile.apSsid.ifBlank { null })?.let { liveAp ->
                var frameSent = false
                try {
                    val res = sendHttpCommand(profile, liveAp.gatewayIp, key, plaintext, TransportLink.AP, liveAp.socketFactory) {
                        frameSent = true
                    }
                    repo.setLastLinkLabel("AP")
                    cacheFwIfPresent(res)
                    return res
                } catch (e: GateApiException) {
                    if (isTerminalDeviceError(e.code)) throw e
                    if (mutating && frameSent) throw GateApiException("ERR_DELIVERY_UNKNOWN", "热点指令已发出但未收到回执，为防双触发已停止重试")
                    errors.add("AP(session): ${e.code}")
                    softAp.disconnectActive()
                } catch (e: Exception) {
                    if (mutating && frameSent) throw GateApiException("ERR_DELIVERY_UNKNOWN", "热点指令已发出但回执中断，为防双触发已停止重试")
                    errors.add("AP(session): ${e.message}")
                    softAp.disconnectActive()
                }
            }

            // 2. OS already connected to target SoftAP
            if (profile.apSsid.isNotBlank() && softAp.currentSsid() == profile.apSsid) {
                var frameSent = false
                try {
                    val res = sendHttpCommand(profile, SoftApHelper.DEFAULT_AP_IP, key, plaintext, TransportLink.AP, null) {
                        frameSent = true
                    }
                    repo.setLastLinkLabel("AP")
                    cacheFwIfPresent(res)
                    return res
                } catch (e: GateApiException) {
                    if (isTerminalDeviceError(e.code)) throw e
                    if (mutating && frameSent) throw GateApiException("ERR_DELIVERY_UNKNOWN", "热点指令已发出但未收到回执，为防双触发已停止重试")
                    errors.add("AP(active): ${e.code}")
                } catch (e: Exception) {
                    if (mutating && frameSent) throw GateApiException("ERR_DELIVERY_UNKNOWN", "热点指令已发出但回执中断，为防双触发已停止重试")
                    errors.add("AP(active): ${e.message}")
                }
            }

            // 3. Initiate persistent SoftAP switch (interactive calls only)
            if (allowConnectDialog && profile.apSsid.isNotBlank() && profile.apPass.length >= 8) {
                if (!softAp.isWifiEnabled()) {
                    errors.add("AP: 手机 Wi-Fi 未开启")
                    return null
                }
                val session = softAp.connectPersistent(profile.apSsid, profile.apPass)
                if (session != null) {
                    var frameSent = false
                    try {
                        val res = sendHttpCommand(profile, session.gatewayIp, key, plaintext, TransportLink.AP, session.socketFactory) {
                            frameSent = true
                        }
                        repo.setLastLinkLabel("AP")
                        cacheFwIfPresent(res)
                        return res
                    } catch (e: GateApiException) {
                        if (isTerminalDeviceError(e.code)) throw e
                        if (mutating && frameSent) throw GateApiException("ERR_DELIVERY_UNKNOWN", "热点指令已发出但未收到回执，为防双触发已停止重试")
                        errors.add("AP: ${e.code}")
                        softAp.disconnectActive()
                    } catch (e: Exception) {
                        if (mutating && frameSent) throw GateApiException("ERR_DELIVERY_UNKNOWN", "热点指令已发出但回执中断，为防双触发已停止重试")
                        errors.add("AP: ${e.message}")
                        softAp.disconnectActive()
                    }
                } else {
                    errors.add("AP: 连接热点失败或已取消")
                }
            }
            return null
        }

        suspend fun dispatchProbed(probed: ProbedLink): CommandResult? = when (probed.link) {
            TransportLink.LAN -> {
                val res = if (probed.endpoint.isNotBlank()) tryLanHost(probed.endpoint) else tryLanManual()
                if (res == null) probeManager.markFailed(profile.id, TransportLink.LAN)
                res
            }
            TransportLink.BLE -> tryBle()
            TransportLink.REMOTE -> if (allowRemote) tryRemote(strictMode = false) else null
            else -> null
        }

        // Manual locked modes (strict single-link testing, unaffected by GPS geofence or probe cache)
        when (mode) {
            TransportMode.BLE -> {
                tryBle()?.let { return@withContext it }
                val ex = GateApiException("ERR_UNREACHABLE", errors.joinToString("; ").ifBlank { "仅蓝牙模式：无法连接" })
                logCmdFailure(ex)
                throw ex
            }
            TransportMode.LAN -> {
                tryLanManual()?.let { return@withContext it }
                val ex = GateApiException("ERR_UNREACHABLE", errors.joinToString("; ").ifBlank { "仅 LAN 模式：无法连接" })
                logCmdFailure(ex)
                throw ex
            }
            TransportMode.AP -> {
                trySoftAp(allowConnectDialog = allowSoftAp)?.let { return@withContext it }
                val fallbackMsg = if (!allowSoftAp) "当前锁定 AP 模式，请点击按钮发起连接" else "仅 AP 模式：无法连接"
                val ex = GateApiException("ERR_UNREACHABLE", errors.joinToString("; ").ifBlank { fallbackMsg })
                logCmdFailure(ex)
                throw ex
            }
            TransportMode.REMOTE -> {
                tryRemote(strictMode = true)?.let { return@withContext it }
                val ex = GateApiException("ERR_UNREACHABLE", errors.joinToString("; ").ifBlank { "仅远程模式：无法连接" })
                logCmdFailure(ex)
                throw ex
            }
            TransportMode.AUTO -> {
                // 0. Fast reuse of active persistent SoftAP session
                if (softAp.getActiveSession(profile.apSsid.ifBlank { null }) != null) {
                    trySoftAp(allowConnectDialog = false)?.let { return@withContext it }
                }

                // 0b. OS already connected directly to the gate SoftAP
                if (profile.apSsid.isNotBlank() && softAp.currentSsid() == profile.apSsid) {
                    trySoftAp(allowConnectDialog = false)?.let { return@withContext it }
                }

                val tried = HashSet<TransportLink>()

                // 0c. Car-mode transitional Wi-Fi reconnect race:
                // Prepare Wi-Fi/LAN and BLE concurrently; PreSendArbiter strictly ensures at most ONE sends.
                if (TransitionalRacePolicy.shouldUseTransitionalWifiBleRace(
                        carMode = carMode,
                        wifiEnabled = softAp.isWifiEnabled(),
                        wifiOrEthActive = softAp.isWifiOrEthernetActive(),
                        hasInternet = softAp.hasInternetCapability(),
                        hasRemoteConfig = allowRemote && profile.hasRemoteConfig()
                    )
                ) {
                    val raced = runTransitionalWifiBleRace(
                        profile = profile,
                        key = key,
                        plaintext = plaintext,
                        mutating = mutating,
                        errors = errors,
                        onProgress = onProgress
                    )
                    if (raced != null) {
                        cacheFwIfPresent(raced)
                        return@withContext raced
                    }
                    tried.add(TransportLink.BLE)
                    // Only mark LAN already tried if Wi-Fi wasn't still coming up; if Wi-Fi just hit
                    // HAS_IP/ACTIVE_LAN right as the race ended, allow an immediate fresh probe below!
                    if (!TransitionalRacePolicy.isReadyForLanProbe(softAp.getWifiConnectStage())) {
                        tried.add(TransportLink.LAN)
                    } else {
                        probeManager.invalidate(profile.id)
                    }
                }

                // 1. Instant dispatch using fresh READY links (unified LAN > REMOTE > BLE > AP)
                val cachedReady = probeManager.getFreshReadyLinks(profile, allowRemote, preferHttp = true)
                for (candidate in cachedReady) {
                    if (!tried.add(candidate.link)) continue
                    dispatchProbed(candidate)?.let { return@withContext it }
                }

                // 2. Parallel Happy-Eyeballs race (900ms HTTP grace when BLE wins first and HTTP is pending)
                while (true) {
                    val next = probeManager.awaitNextReadyLink(profile, allowRemote, tried, preferHttp = true) ?: break
                    if (!tried.add(next.link)) continue
                    dispatchProbed(next)?.let { return@withContext it }
                }

                // 3. Smart SoftAP fallback (last resort, gated by GPS geofence & nearby SSID visibility)
                if (allowSoftAp && profile.apSsid.isNotBlank() && profile.apPass.length >= 8) {
                    val geoZone = geo.evaluateCurrentZone(profile).zone
                    when (softAp.checkTargetApVisibility(profile.apSsid)) {
                        ApVisibility.CONFIRMED_ABSENT -> errors.add("AP: 附近未见门控热点")
                        ApVisibility.UNKNOWN -> errors.add("AP: 未扫到门控热点（如需强制连热点请切至 AP 模式）")
                        ApVisibility.VISIBLE -> {
                            when {
                                geoZone == GeoZone.FAR -> errors.add("AP: GPS 远距已跳过")
                                !softAp.isWifiEnabled() -> errors.add("AP: 手机 Wi-Fi 未开启")
                                else -> trySoftAp(allowConnectDialog = true)?.let { return@withContext it }
                            }
                        }
                    }
                }

                val missingProbes = probeManager.getMissingErrorSummaries(profile.id, errors, allowRemote)
                errors.addAll(missingProbes)
                val ex = GateApiException("ERR_UNREACHABLE", errors.joinToString("; ").ifBlank { "无法连接门控设备" })
                logCmdFailure(ex)
                throw ex
            }
        }
    }

    private suspend fun runTransitionalWifiBleRace(
        profile: GateDeviceProfile,
        key: ByteArray,
        plaintext: ByteArray,
        mutating: Boolean,
        errors: MutableList<String>,
        onProgress: ((String) -> Unit)?
    ): CommandResult? = coroutineScope {
        val arbiter = PreSendArbiter()
        val winnerResult = CompletableDeferred<CommandResult>()
        val terminalError = CompletableDeferred<Throwable>()
        var bleJob: Job? = null
        var wifiJob: Job? = null

        onProgress?.invoke("Wi-Fi 连接中 · 蓝牙并行尝试...")

        wifiJob = launch(Dispatchers.IO) {
            val waitStartMs = System.currentTimeMillis()
            var lastLoggedStage: WifiConnectStage? = null
            val reachedStage = softAp.awaitWifiReadyOrHasIp { stage ->
                if (stage != lastLoggedStage) {
                    lastLoggedStage = stage
                    AppEventLog.record("WIFI", "过渡等待阶段=${stage.name} (+${System.currentTimeMillis() - waitStartMs}ms)")
                }
                if (!arbiter.isClaimed()) {
                    val label = if (TransitionalRacePolicy.isReadyForLanProbe(stage)) {
                        TransitionalRacePolicy.stageLabel(stage)
                    } else {
                        "${TransitionalRacePolicy.stageLabel(stage)} · 蓝牙并行尝试..."
                    }
                    onProgress?.invoke(label)
                }
            }
            val waitedMs = System.currentTimeMillis() - waitStartMs
            AppEventLog.record("WIFI", "过渡等待结束 stage=${reachedStage.name} elapsed=${waitedMs}ms")
            if (!TransitionalRacePolicy.isReadyForLanProbe(reachedStage) || arbiter.isClaimed()) return@launch

            val candidates = buildList {
                if (profile.staticIp.isNotBlank()) add(profile.staticIp.trim())
                mdns.getCachedIp()?.let { if (!contains(it)) add(it) }
            }
            var readyHost: String? = null
            for (host in candidates) {
                try {
                    val info = lan.getInfoProbe(host)
                    if (profile.deviceId.isBlank() || info.deviceId.isBlank() ||
                        info.deviceId.equals(profile.deviceId, ignoreCase = true)
                    ) {
                        readyHost = host
                        break
                    }
                } catch (_: Exception) {
                }
            }
            if (readyHost == null && profile.mdnsHost.isNotBlank()) {
                val mh = profile.mdnsHost.trim()
                if (mh !in candidates) {
                    try {
                        val info = lan.getInfoProbe(mh)
                        if (profile.deviceId.isBlank() || info.deviceId.isBlank() ||
                            info.deviceId.equals(profile.deviceId, ignoreCase = true)
                        ) {
                            readyHost = mh
                        }
                    } catch (_: Exception) {
                    }
                }
            }
            val host = readyHost ?: run {
                val hit = mdns.discoverFirst(profile.deviceId, 1200L)
                hit?.hostIp
            } ?: return@launch

            if (!arbiter.claim(TransportLink.LAN)) return@launch
            bleJob?.cancel()
            onProgress?.invoke("Wi-Fi 已连，改走局域网...")

            var frameSent = false
            try {
                val res = sendHttpCommand(profile, host, key, plaintext, TransportLink.LAN, null) {
                    frameSent = true
                }
                repo.setLastLinkLabel("${res.link.shortCode} · $host")
                if (!winnerResult.isCompleted) winnerResult.complete(res)
            } catch (e: CancellationException) {
                throw e
            } catch (e: GateApiException) {
                if (isTerminalDeviceError(e.code)) {
                    if (!terminalError.isCompleted) terminalError.complete(e)
                } else if (mutating && frameSent) {
                    val ex = GateApiException("ERR_DELIVERY_UNKNOWN", "局域网指令已发出但未收到回执，为防双触发已停止重试")
                    if (!terminalError.isCompleted) terminalError.complete(ex)
                } else {
                    errors.add("LAN($host): ${e.code}")
                }
            } catch (e: Exception) {
                if (mutating && frameSent) {
                    val ex = GateApiException("ERR_DELIVERY_UNKNOWN", "局域网指令已发出但回执中断，为防双触发已停止重试")
                    if (!terminalError.isCompleted) terminalError.complete(ex)
                } else {
                    errors.add("LAN($host): ${e.message}")
                }
            }
        }

        bleJob = launch(Dispatchers.IO) {
            if (arbiter.isClaimed()) return@launch
            if (!ble.isHardwareSupported() || !ble.hasBlePermissions() || !ble.isAdapterEnabled()) {
                return@launch
            }
            // If OS Wi-Fi is actively finishing WPA handshake, give LAN a short head start
            // before spinning up the slow 6.0.1 BLE GATT connect sequence.
            if (softAp.isWifiActivelyConnecting()) {
                delay(TransitionalRacePolicy.WIFI_HANDSHAKE_HEADSTART_MS)
                if (arbiter.isClaimed()) return@launch
            }
            var frameSent = false
            try {
                var sentCounter = 0L
                var sentNonce = ByteArray(12)
                val ex = ble.exchangeEncryptedDetailed(
                    targetDeviceId = profile.deviceId,
                    allowWarmReuse = prefs.carModeEnabled && prefs.carBleWarmReuse,
                    onBeforeSend = {
                        if (!arbiter.claim(TransportLink.BLE)) {
                            throw CancellationException("Preempted by LAN")
                        }
                        wifiJob?.cancel()
                        onProgress?.invoke("蓝牙已就绪，正在发送...")
                        frameSent = true
                    }
                ) { nonce ->
                    sentNonce = nonce
                    sentCounter = repo.allocateNextCounter(profile.id)
                    GateCrypto.sealFrame(key, GateCrypto.DIR_CLIENT_CMD, profile.slotId, sentCounter, nonce, plaintext)
                }
                val respStr = GateCrypto.openVerifiedResponse(
                    key, ex.responseBytes, GateCrypto.DIR_ESP_RESP, profile.slotId, sentCounter, sentNonce
                )
                val respJson = JSONObject(respStr)
                throwIfErr(respJson)
                repo.setLastLinkLabel("BLE")
                val res = CommandResult(
                    json = respJson,
                    link = TransportLink.BLE,
                    rssi = ex.rssi,
                    latencyMs = ex.totalMs,
                    endpoint = profile.deviceId
                )
                if (!winnerResult.isCompleted) winnerResult.complete(res)
            } catch (e: CancellationException) {
                throw e
            } catch (e: GateApiException) {
                if (isTerminalDeviceError(e.code)) {
                    wifiJob?.cancel()
                    if (!terminalError.isCompleted) terminalError.complete(e)
                } else if (mutating && frameSent) {
                    wifiJob?.cancel()
                    val ex = GateApiException("ERR_DELIVERY_UNKNOWN", "蓝牙指令已发出但未收到回执，为防双触发已停止重试")
                    if (!terminalError.isCompleted) terminalError.complete(ex)
                } else {
                    errors.add("BLE: ${e.code}")
                    if (!arbiter.isClaimed() && wifiJob?.isActive == true) {
                        onProgress?.invoke("蓝牙未响应，继续等待 Wi-Fi...")
                    }
                }
            } catch (e: Exception) {
                if (mutating && frameSent) {
                    wifiJob?.cancel()
                    val ex = GateApiException("ERR_DELIVERY_UNKNOWN", "蓝牙指令已发出但回执中断，为防双触发已停止重试")
                    if (!terminalError.isCompleted) terminalError.complete(ex)
                } else {
                    errors.add("BLE: ${e.message}")
                    if (!arbiter.isClaimed() && wifiJob?.isActive == true) {
                        onProgress?.invoke("蓝牙未响应，继续等待 Wi-Fi...")
                    }
                }
            }
        }

        try {
            while (!winnerResult.isCompleted && !terminalError.isCompleted && (wifiJob.isActive || bleJob.isActive)) {
                delay(25L)
            }
            if (terminalError.isCompleted) {
                throw terminalError.await()
            }
            if (winnerResult.isCompleted) {
                return@coroutineScope winnerResult.await()
            }
            null
        } finally {
            wifiJob.cancel()
            bleJob.cancel()
        }
    }

    private fun sendHttpCommand(
        profile: GateDeviceProfile,
        host: String,
        key: ByteArray,
        plaintext: ByteArray,
        link: TransportLink,
        socketFactory: SocketFactory?,
        onBeforeSend: () -> Unit = {}
    ): CommandResult {
        val t0 = System.currentTimeMillis()
        val nonce = lan.getChallenge(host, socketFactory)
        val counter = repo.allocateNextCounter(profile.id)
        val frame = GateCrypto.sealFrame(key, GateCrypto.DIR_CLIENT_CMD, profile.slotId, counter, nonce, plaintext)
        val respBytes = lan.postEncryptedFrame(host, "/api/cmd", frame, socketFactory, onBeforeSend)
        val respStr = GateCrypto.openVerifiedResponse(
            key, respBytes, GateCrypto.DIR_ESP_RESP, profile.slotId, counter, nonce
        )
        val respJson = JSONObject(respStr)
        throwIfErr(respJson)
        return CommandResult(
            json = respJson,
            link = link,
            latencyMs = System.currentTimeMillis() - t0,
            endpoint = host
        )
    }

    suspend fun pairBindOwner(
        hostHint: String,
        setupPin: String,
        deviceName: String,
        apSsidHint: String = "",
        apPassHint: String = "",
        deviceCardName: String = ""
    ): GateDeviceProfile = withContext(Dispatchers.IO) {
        val payload = JSONObject()
            .put("cmd", "pair_bind")
            .put("args", JSONObject().put("name", deviceName.ifBlank { "OwnerPhone" }))
            .toString()
            .toByteArray(Charsets.UTF_8)

        val cleanHint = hostHint.trim()
        val candidates = buildList {
            if (cleanHint.isNotBlank()) add(cleanHint)
            add("mjgate.local")
            add("192.168.4.1")
        }.distinct()

        var respJson: JSONObject? = null
        var usedStaticIp = ""
        var lastErr: Exception? = null
        var bleDiag: String? = null
        val httpErrors = ArrayList<String>(candidates.size)

        fun tryPairHttp(host: String): Boolean {
            return try {
                val nonce = lan.getChallenge(host)
                val pairKey = GateCrypto.derivePairKey(setupPin, nonce)
                val frame = GateCrypto.sealFrame(pairKey, GateCrypto.DIR_PAIR_BIND, 0, 1L, nonce, payload)
                val respBytes = lan.postEncryptedFrame(host, "/api/pair/bind", frame)
                val str = GateCrypto.openVerifiedResponse(pairKey, respBytes, GateCrypto.DIR_PAIR_RESP, 0, 1L, nonce)
                val j = JSONObject(str)
                throwIfErr(j)
                respJson = j
                if (host != "192.168.4.1" && host != "mjgate.local") usedStaticIp = host
                true
            } catch (e: GateApiException) {
                lastErr = e
                if (e.code == "ERR_LOCKED_OUT" || e.code == "ERR_PAIR_CLOSED" ||
                    e.code == "ERR_AUTH_FAILED" || e.code == "ERR_NONCE_INVALID"
                ) {
                    throw e
                }
                httpErrors.add("$host(${e.code})")
                false
            } catch (e: Exception) {
                lastErr = e
                val shortMsg = e.message?.take(36)?.ifBlank { "连接超时" } ?: "连接超时"
                httpErrors.add("$host($shortMsg)")
                false
            }
        }

        suspend fun tryPairBle(): Boolean {
            if (!ble.isHardwareSupported()) {
                bleDiag = "本机不支持 BLE 硬件"
                return false
            }
            if (!ble.hasBlePermissions()) {
                bleDiag = "缺少蓝牙/定位权限"
                return false
            }
            if (!ble.isAdapterEnabled()) {
                bleDiag = "系统蓝牙未开启"
                return false
            }
            return try {
                var pairKey = ByteArray(16)
                var reqNonce = ByteArray(12)
                val ex = ble.exchangeEncryptedDetailed(null) { nonce ->
                    reqNonce = nonce
                    pairKey = GateCrypto.derivePairKey(setupPin, nonce)
                    GateCrypto.sealFrame(pairKey, GateCrypto.DIR_PAIR_BIND, 0, 1L, nonce, payload)
                }
                val str = GateCrypto.openVerifiedResponse(pairKey, ex.responseBytes, GateCrypto.DIR_PAIR_RESP, 0, 1L, reqNonce)
                val j = JSONObject(str)
                throwIfErr(j)
                respJson = j
                true
            } catch (e: GateApiException) {
                lastErr = e
                if (e.code == "ERR_LOCKED_OUT" || e.code == "ERR_PAIR_CLOSED" ||
                    e.code == "ERR_AUTH_FAILED" || e.code == "ERR_NONCE_INVALID"
                ) {
                    throw e
                }
                val flags = ble.lastStatusFlags
                bleDiag = if (flags != null && (flags and BleGattTransport.BLE_FLAG_PAIR_OPEN) == 0) {
                    "门控未开启配对窗（请先长按板载 K1 键 3 秒）"
                } else {
                    e.detail
                }
                false
            } catch (e: Exception) {
                lastErr = e
                bleDiag = e.message ?: "BLE 配对失败"
                false
            }
        }

        if (cleanHint.isNotBlank()) {
            for (host in candidates) {
                if (tryPairHttp(host)) break
            }
            if (respJson == null) tryPairBle()
        } else {
            if (!tryPairBle()) {
                for (host in candidates) {
                    if (tryPairHttp(host)) break
                }
            }
        }

        val j = respJson ?: run {
            val parts = ArrayList<String>(2)
            bleDiag?.let { parts.add("蓝牙：$it") }
            if (httpErrors.isNotEmpty()) {
                parts.add("网络：未连上（${httpErrors.joinToString("、")}）")
            }
            val msg = if (parts.isNotEmpty()) {
                parts.joinToString("；") + "。请确认已长按板载 K1 键 3 秒开启 60 秒配对窗"
            } else {
                lastErr?.message ?: "绑定失败，请确认长按 K1 已开启配对窗"
            }
            throw GateApiException("ERR_PAIR_FAILED", msg)
        }
        val devId = j.getString("device_id").uppercase()
        val nextCounter = j.optLong("next_counter", 2L)
        val profile = GateDeviceProfile(
            id = "${devId}_0",
            displayName = deviceCardName.trim().ifBlank { "MJGate" },
            deviceId = devId,
            slotId = j.optInt("slot_id", 0),
            role = KeyRole.parse(j.optString("role", "ADMIN")),
            keyB64 = j.getString("key_b64"),
            lastSentCounter = (nextCounter - 1L).coerceAtLeast(1L),
            staticIp = usedStaticIp,
            mdnsHost = "mjgate.local",
            apSsid = j.optString("ap_ssid", apSsidHint),
            apPass = j.optString("ap_pass", apPassHint),
            keyLabel = j.optString("name", deviceName.ifBlank { "OwnerPhone" })
        )
        repo.upsertDevice(profile, setActive = true)
        profile
    }

    suspend fun uploadOtaFile(
        profile: GateDeviceProfile,
        uri: Uri,
        contentResolver: ContentResolver,
        onStage: (String) -> Unit,
        onProgress: (Int) -> Unit
    ): JSONObject = withContext(Dispatchers.IO) {
        RbacGuard.requireAdmin(profile.role, "ota_upload")
        onStage("正在计算 SHA-256 校验值...")

        val bytes = contentResolver.openInputStream(uri)?.use { it.readBytes() }
            ?: throw GateApiException("ERR_BAD_PARAM", "无法读取所选固件文件")
        if (bytes.isEmpty()) throw GateApiException("ERR_BAD_PARAM", "固件文件为空")
        val sha256 = GateCrypto.sha256Hex(bytes)
        val key = profile.keyBytes()
        val pt = JSONObject()
            .put("cmd", "ota_upload")
            .put("args", JSONObject().put("size", bytes.size).put("sha256", sha256))
            .toString()
            .toByteArray(Charsets.UTF_8)

        fun tryRemoteOta(): JSONObject {
            val hostLabel = RemoteTunnelTransport.extractHostDisplay(profile.remoteUrl)
            onStage("正在连接远程通道 $hostLabel...")
            val nonce = remote.getChallenge(profile)
            val counter = repo.allocateNextCounter(profile.id)
            val authFrame = GateCrypto.sealFrame(key, GateCrypto.DIR_CLIENT_CMD, profile.slotId, counter, nonce, pt)
            onStage("正在经远程通道写入固件...")
            val respRaw = remote.uploadOtaBinary(
                profile = profile,
                authFrameBytes = authFrame,
                fileLength = bytes.size.toLong(),
                streamProvider = { bytes.inputStream() },
                onProgress = onProgress
            )
            val respStr = GateCrypto.openVerifiedResponse(
                key, respRaw, GateCrypto.DIR_ESP_RESP, profile.slotId, counter, nonce
            )
            val j = JSONObject(respStr)
            throwIfErr(j)
            return j
        }

        val mode = prefs.transportMode
        if (mode == TransportMode.REMOTE) {
            return@withContext tryRemoteOta()
        }

        val geoFarNoVpn = (geo.evaluateCurrentZone(profile).zone == GeoZone.FAR) && !softAp.isVpnActive()
        var lastErr: Exception? = null
        if (geoFarNoVpn && profile.hasRemoteConfig() && mode == TransportMode.AUTO) {
            try {
                return@withContext tryRemoteOta()
            } catch (e: GateApiException) {
                lastErr = e
                if (isTerminalDeviceError(e.code)) throw e
            } catch (e: Exception) {
                lastErr = e
            }
        }

        val candidates = buildList<Pair<String, SocketFactory?>> {
            softAp.getActiveSession(profile.apSsid.ifBlank { null })?.let {
                add(it.gatewayIp to it.socketFactory)
            }
            if (profile.staticIp.isNotBlank()) add(profile.staticIp.trim() to null)
            mdns.getCachedIp()?.let { ip -> if (none { it.first == ip }) add(ip to null) }
            if (profile.mdnsHost.isNotBlank() && none { it.first == profile.mdnsHost.trim() }) {
                add(profile.mdnsHost.trim() to null)
            }
            if (none { it.first == SoftApHelper.DEFAULT_AP_IP }) add(SoftApHelper.DEFAULT_AP_IP to null)
        }

        for ((host, sf) in candidates) {
            try {
                onStage("正在连接 $host...")
                val nonce = lan.getChallenge(host, sf)
                val counter = repo.allocateNextCounter(profile.id)
                val authFrame = GateCrypto.sealFrame(key, GateCrypto.DIR_CLIENT_CMD, profile.slotId, counter, nonce, pt)
                onStage("正在写入固件至 $host...")
                val respRaw = lan.uploadOtaBinary(
                    host = host,
                    authFrameBytes = authFrame,
                    fileLength = bytes.size.toLong(),
                    streamProvider = { bytes.inputStream() },
                    onProgress = onProgress,
                    socketFactory = sf
                )
                val respStr = GateCrypto.openVerifiedResponse(
                    key, respRaw, GateCrypto.DIR_ESP_RESP, profile.slotId, counter, nonce
                )
                val j = JSONObject(respStr)
                throwIfErr(j)
                return@withContext j
            } catch (e: GateApiException) {
                lastErr = e
                if (e.code == "ERR_FORBIDDEN" || e.code == "ERR_LOCKED_OUT" || e.code == "ERR_OTA_FAILED") throw e
            } catch (e: Exception) {
                lastErr = e
            }
        }

        if (!geoFarNoVpn && profile.hasRemoteConfig() && mode == TransportMode.AUTO) {
            try {
                return@withContext tryRemoteOta()
            } catch (e: GateApiException) {
                lastErr = e
                if (isTerminalDeviceError(e.code)) throw e
            } catch (e: Exception) {
                lastErr = e
            }
        }

        throw (lastErr ?: GateApiException("ERR_OTA_FAILED", "OTA 直传失败"))
    }

    suspend fun getInfoPreferLan(profile: GateDeviceProfile): Pair<DeviceInfo, String>? = withContext(Dispatchers.IO) {
        softAp.getActiveSession(profile.apSsid.ifBlank { null })?.let { liveAp ->
            try {
                val info = lan.getInfoProbe(liveAp.gatewayIp, liveAp.socketFactory)
                if (info.fw.isNotBlank()) repo.updateCachedFwVersion(profile.id, info.fw)
                return@withContext info to liveAp.gatewayIp
            } catch (_: Exception) {
            }
        }
        val candidates = buildList {
            if (profile.staticIp.isNotBlank()) add(profile.staticIp.trim())
            mdns.getCachedIp()?.let { add(it) }
            if (softAp.currentSsid() == profile.apSsid && profile.apSsid.isNotBlank()) add(SoftApHelper.DEFAULT_AP_IP)
        }.distinct()
        for (host in candidates) {
            try {
                val info = lan.getInfoProbe(host)
                if (info.fw.isNotBlank()) repo.updateCachedFwVersion(profile.id, info.fw)
                return@withContext info to host
            } catch (_: Exception) {
            }
        }
        if (profile.hasRemoteConfig()) {
            val pr = remote.probeInfo(profile)
            if (pr.ok && pr.info != null) {
                if (pr.info.fw.isNotBlank()) repo.updateCachedFwVersion(profile.id, pr.info.fw)
                return@withContext pr.info to RemoteTunnelTransport.extractHostDisplay(profile.remoteUrl)
            }
        }
        null
    }

    private fun throwIfErr(j: JSONObject) {
        if (!j.optBoolean("ok", true)) {
            throw GateApiException(
                code = j.optString("err", "ERR_INTERNAL"),
                detail = j.optString("msg", j.optString("err", "操作失败")),
                retryMs = j.optLong("retry_ms", 0L)
            )
        }
    }

    // ---- Typed helpers for protocol commands ----

    fun parseStatus(j: JSONObject): DeviceStatus = DeviceStatus(
        fw = j.optString("fw", "1.0.0"),
        proto = j.optInt("proto", 1),
        uptimeS = j.optLong("uptime_s", 0L),
        ch1 = j.optBoolean("ch1", false),
        ch2 = j.optBoolean("ch2", false),
        ch1RemMs = j.optLong("ch1_rem_ms", 0L),
        ch2RemMs = j.optLong("ch2_rem_ms", 0L),
        link = j.optString("link", "LAN"),
        staOk = j.optBoolean("sta_ok", false),
        staIp = j.optString("sta_ip", ""),
        rssi = j.optInt("rssi", 0),
        apOn = j.optBoolean("ap_on", false),
        apIp = j.optString("ap_ip", ""),
        pairOpen = j.optBoolean("pair_open", false),
        mqttOk = j.optBoolean("mqtt_ok", false),
        otaPart = j.optString("ota_part", "ota_0"),
        otaPending = j.optBoolean("ota_pending", false)
    )

    fun parseRelayConfig(j: JSONObject): RelayAllConfig {
        val arr = j.getJSONArray("channels")
        val channels = ArrayList<RelayChannelConfig>(2)
        for (i in 0 until arr.length()) {
            val o = arr.getJSONObject(i)
            channels.add(
                RelayChannelConfig(
                    ch = o.optInt("ch", i + 1),
                    label = o.optString("label", if (i == 0) "大门" else "单扇门"),
                    mode = RelayMode.parse(o.optString("mode", "INCHING")),
                    inchingMs = o.optInt("inching_ms", 500),
                    cooldownMs = o.optInt("cooldown_ms", 800),
                    maxOnSec = o.optInt("max_on_sec", 0),
                    interlockDeadMs = o.optInt("interlock_dead_ms", 250),
                    countdownSec = o.optInt("countdown_sec", 60),
                    powerPolicy = PowerPolicy.parse(o.optString("power_policy", "FORCE_OFF"))
                )
            )
        }
        val lk = j.optJSONObject("linkage")
        val linkage = LinkageConfig(
            enabled = lk?.optBoolean("enabled", false) ?: false,
            triggerCh = lk?.optInt("trigger_ch", 1) ?: 1,
            targetCh = lk?.optInt("target_ch", 2) ?: 2,
            delayMs = lk?.optInt("delay_ms", 1500) ?: 1500,
            targetOffSec = lk?.optInt("target_off_sec", 30) ?: 30
        )
        return RelayAllConfig(channels, linkage)
    }

    fun parseKeys(j: JSONObject): List<KeySlotInfo> {
        val arr = j.optJSONArray("keys") ?: return emptyList()
        val out = ArrayList<KeySlotInfo>(arr.length())
        for (i in 0 until arr.length()) {
            val o = arr.getJSONObject(i)
            out.add(
                KeySlotInfo(
                    slotId = o.optInt("slot_id", 0),
                    role = KeyRole.parse(o.optString("role", "USER")),
                    name = o.optString("name", "User"),
                    lastCounter = o.optLong("last_counter", 0L),
                    useCount = o.optLong("use_count", 0L)
                )
            )
        }
        return out
    }

    fun parseIssuedKey(j: JSONObject): IssuedKeyResult = IssuedKeyResult(
        slotId = j.getInt("slot_id"),
        role = KeyRole.parse(j.optString("role", "USER")),
        name = j.optString("name", "User"),
        keyB64 = j.getString("key_b64")
    )

    fun parseNetConfig(j: JSONObject): NetConfigModel = NetConfigModel(
        wifiEnabled = j.optBoolean("wifi_enabled", true),
        staSsid = j.optString("sta_ssid", ""),
        staIp = j.optString("sta_ip", ""),
        useStaticIp = j.optBoolean("use_static_ip", false),
        staticIp = j.optString("static_ip", ""),
        staticGw = j.optString("static_gw", ""),
        staticMask = j.optString("static_mask", "255.255.255.0"),
        staticDns = j.optString("static_dns", ""),
        apSsid = j.optString("ap_ssid", "MJGate"),
        apAlwaysOn = j.optBoolean("ap_always_on", false),
        apOfflineDelaySec = j.optInt("ap_offline_delay_sec", 20),
        mdnsHost = j.optString("mdns_host", "mjgate"),
        bleName = j.optString("ble_name", "")
    )

    fun parseMqttConfig(j: JSONObject): MqttConfigModel = MqttConfigModel(
        enabled = j.optBoolean("enabled", false),
        connected = j.optBoolean("connected", false),
        host = j.optString("host", ""),
        port = j.optInt("port", 1883),
        user = j.optString("user", ""),
        topicPrefix = j.optString("topic_prefix", "mjgate")
    )

    fun parsePeriphConfig(j: JSONObject): PeriphConfigModel = PeriphConfigModel(
        buttonLock = j.optBoolean("button_lock", false),
        ttlLocked = j.optBoolean("ttl_locked", false),
        rf433Enabled = j.optBoolean("rf433_enabled", false),
        ledEnabled = j.optBoolean("led_enabled", true)
    )

    fun parseAuditLogs(j: JSONObject): List<AuditLogEntry> {
        val arr = j.optJSONArray("logs") ?: return emptyList()
        val out = ArrayList<AuditLogEntry>(arr.length())
        for (i in 0 until arr.length()) {
            val o = arr.getJSONObject(i)
            out.add(
                AuditLogEntry(
                    seq = o.optLong("seq", 0L),
                    uptimeS = o.optLong("uptime_s", 0L),
                    src = o.optString("src", "SYS"),
                    ch = o.optInt("ch", 0),
                    slotId = if (o.has("slot_id")) o.optInt("slot_id") else null,
                    actor = o.optString("actor", ""),
                    action = o.optString("action", ""),
                    detail = o.optString("detail", "")
                )
            )
        }
        return out
    }

    fun parseOtaStatus(j: JSONObject): OtaStatusModel = OtaStatusModel(
        fw = j.optString("fw", "1.0.0"),
        part = j.optString("part", "ota_0"),
        pendingVerify = j.optBoolean("pending_verify", false),
        state = j.optString("state", "IDLE"),
        progress = j.optInt("progress", 0),
        err = j.optString("err", "")
    )
}
