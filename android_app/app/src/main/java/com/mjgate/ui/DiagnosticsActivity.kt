package com.mjgate.ui

import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.provider.Settings
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.lifecycle.lifecycleScope
import com.mjgate.MJGateApp
import com.mjgate.R
import com.mjgate.databinding.ActivityDiagnosticsBinding
import com.mjgate.model.GateApiException
import com.mjgate.transport.BleGattTransport
import com.mjgate.transport.GeoZone
import com.mjgate.transport.TlsCompat
import com.mjgate.transport.WifiSsidStatusHelper
import com.mjgate.util.FeedbackKind
import com.mjgate.util.UiHelpers
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

class DiagnosticsActivity : AppCompatActivity() {
    private lateinit var binding: ActivityDiagnosticsBinding
    private val app by lazy { application as MJGateApp }

    private var gpsWarmJob: Job? = null

    private val softApListener: (Boolean, String?) -> Unit = { _, _ ->
        runOnUiThread { renderPhoneNetwork() }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityDiagnosticsBinding.inflate(layoutInflater)
        setContentView(binding.root)
        UiHelpers.applySystemBarInsets(this, binding.root)

        binding.btnBack.setOnClickListener { finish() }
        UiHelpers.styleSwipeRefresh(binding.swipeDiag) {
            UiHelpers.hapticTap(binding.swipeDiag)
            app.router.invalidateProbes()
            runDiagnostics(fromPull = true)
        }
        binding.btnRunDiag.setOnClickListener {
            UiHelpers.hapticTap(it)
            app.router.invalidateProbes()
            runDiagnostics(fromPull = false)
        }
        binding.btnTestBle.setOnClickListener {
            UiHelpers.hapticTap(it)
            runBlePingTest()
        }
        binding.btnViewLog.setOnClickListener {
            UiHelpers.hapticTap(it)
            showLocalLogDialog()
        }
        binding.btnCopyLog.setOnClickListener {
            UiHelpers.hapticTap(it)
            copyLocalLog()
        }
        binding.btnClearLog.setOnClickListener {
            UiHelpers.hapticTap(it)
            com.mjgate.util.AppEventLog.clear()
            renderLocalLogSummary()
            UiHelpers.showFeedback(this, "已清空本地运行日志", FeedbackKind.INFO)
        }
        binding.rowSoftApState.setOnClickListener {
            if (app.router.softAp.isActive()) {
                UiHelpers.hapticTap(it)
                app.router.softAp.disconnectActive()
                renderPhoneNetwork()
                UiHelpers.showFeedback(this, "已断开临时热点", FeedbackKind.INFO)
            }
        }
        binding.rowPhoneWifiSsid.setOnClickListener {
            when (binding.tvPhoneWifiSsid.text?.toString()) {
                WifiSsidStatusHelper.MSG_NEED_LOCATION_SWITCH -> {
                    UiHelpers.hapticTap(it)
                    try {
                        startActivity(Intent(Settings.ACTION_LOCATION_SOURCE_SETTINGS))
                    } catch (_: Exception) {
                        UiHelpers.showFeedback(this, "请在系统下拉栏开启「位置信息 / GPS」开关", FeedbackKind.WARN)
                    }
                }
                WifiSsidStatusHelper.MSG_MISSING_PERM -> {
                    UiHelpers.hapticTap(it)
                    try {
                        startActivity(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:$packageName")))
                    } catch (_: Exception) {
                    }
                }
            }
        }

        runDiagnostics(fromPull = false)
    }

    override fun onResume() {
        super.onResume()
        app.router.softAp.addSessionListener(softApListener)
        renderPhoneNetwork()
        renderLocalLogSummary()
    }

    private fun renderLocalLogSummary() {
        val count = com.mjgate.util.AppEventLog.entryCount()
        val kb = String.format(java.util.Locale.US, "%.1f", com.mjgate.util.AppEventLog.byteSize() / 1024.0)
        binding.tvLocalLogSummary.text = "共 $count / ${com.mjgate.util.AppEventLog.MAX_ENTRIES} 条（约 ${kb} KB / 128 KB）· 仅存本机"
    }

    private fun copyLocalLog() {
        val text = com.mjgate.util.AppEventLog.snapshotText()
        val cm = getSystemService(android.content.Context.CLIPBOARD_SERVICE) as? android.content.ClipboardManager
        cm?.setPrimaryClip(android.content.ClipData.newPlainText("MJGate Log", text))
        UiHelpers.hapticConfirm(binding.btnCopyLog)
        UiHelpers.showFeedback(this, "已复制本地日志（已自动脱敏）", FeedbackKind.SUCCESS)
    }

    private fun showLocalLogDialog() {
        val tv = android.widget.TextView(this).apply {
            text = com.mjgate.util.AppEventLog.snapshotText()
            typeface = android.graphics.Typeface.MONOSPACE
            textSize = 11f
            setTextColor(ContextCompat.getColor(this@DiagnosticsActivity, R.color.mj_text_primary))
            setTextIsSelectable(true)
            setPadding(
                UiHelpers.dp(this@DiagnosticsActivity, 18),
                UiHelpers.dp(this@DiagnosticsActivity, 12),
                UiHelpers.dp(this@DiagnosticsActivity, 18),
                UiHelpers.dp(this@DiagnosticsActivity, 12)
            )
        }
        val scroll = android.widget.ScrollView(this).apply { addView(tv) }
        com.google.android.material.dialog.MaterialAlertDialogBuilder(this)
            .setTitle("本地运行日志（最新在上）")
            .setView(scroll)
            .setPositiveButton("复制全部") { _, _ -> copyLocalLog() }
            .setNeutralButton("清空") { _, _ ->
                com.mjgate.util.AppEventLog.clear()
                renderLocalLogSummary()
                UiHelpers.showFeedback(this, "已清空本地运行日志", FeedbackKind.INFO)
            }
            .setNegativeButton("关闭", null)
            .show()
    }

    override fun onPause() {
        super.onPause()
        gpsWarmJob?.cancel()
        gpsWarmJob = null
        app.router.softAp.removeSessionListener(softApListener)
    }

    private fun renderPhoneNetwork() {
        val net = app.router.softAp.getPhoneNetworkSummary()
        binding.tvPhoneNetType.text = net.networkType
        binding.tvPhoneWifiSsid.text = net.wifiSsid
        val ssidIssue = net.wifiSsid == WifiSsidStatusHelper.MSG_NEED_LOCATION_SWITCH ||
            net.wifiSsid == WifiSsidStatusHelper.MSG_MISSING_PERM
        binding.tvPhoneWifiSsid.setTextColor(
            ContextCompat.getColor(
                this,
                if (ssidIssue) R.color.mj_warn_amber else R.color.mj_text_primary
            )
        )
        binding.tvPhoneLocalIp.text = net.localIpv4
        binding.tvSoftApState.text = if (net.softApActive) {
            "● 已保持 ${net.softApSsid.orEmpty()}（点此断开）"
        } else {
            "未连接"
        }
        binding.tvSoftApState.setTextColor(
            ContextCompat.getColor(
                this,
                if (net.softApActive) R.color.mj_warn_amber else R.color.mj_text_primary
            )
        )

        val dev = app.repo.getActiveDevice()
        if (dev != null) {
            val geo = app.router.getLastGeoCheck(dev)
            val provSummary = app.router.geo.getProviderSummary()
            binding.tvDiagGeo.text = when (geo.zone) {
                GeoZone.NEAR -> "● 近场 · ${geo.note}（半径 ${geo.radiusMeters}m）"
                GeoZone.FAR -> "● 远距 · ${geo.note}（半径 ${geo.radiusMeters}m）"
                GeoZone.UNKNOWN -> "${geo.note.ifBlank { "未知" }} · $provSummary（半径 ${geo.radiusMeters}m）"
            }
            binding.tvDiagGeo.setTextColor(
                ContextCompat.getColor(
                    this,
                    when (geo.zone) {
                        GeoZone.NEAR -> R.color.mj_dot_online
                        GeoZone.FAR -> R.color.mj_ha_blue
                        GeoZone.UNKNOWN -> R.color.mj_text_secondary
                    }
                )
            )
            // Wake car head unit / phone GPS HAL once if location is configured & enabled but idle
            if (geo.zone == GeoZone.UNKNOWN && dev.hasGateLocation() &&
                app.router.geo.hasLocationPermission() && app.router.geo.hasAnyProviderEnabled() &&
                gpsWarmJob?.isActive != true
            ) {
                gpsWarmJob = lifecycleScope.launch {
                    try {
                        val fix = app.router.geo.captureGateLocation(10_000L)
                        if (fix != null && !isFinishing && !isDestroyed) {
                            val updated = app.router.getLastGeoCheck(dev)
                            if (updated.zone != GeoZone.UNKNOWN) {
                                binding.tvDiagGeo.text = when (updated.zone) {
                                    GeoZone.NEAR -> "● 近场 · ${updated.note}（半径 ${updated.radiusMeters}m）"
                                    GeoZone.FAR -> "● 远距 · ${updated.note}（半径 ${updated.radiusMeters}m）"
                                    GeoZone.UNKNOWN -> "${updated.note} · $provSummary"
                                }
                                binding.tvDiagGeo.setTextColor(
                                    ContextCompat.getColor(
                                        this@DiagnosticsActivity,
                                        if (updated.zone == GeoZone.NEAR) R.color.mj_dot_online else R.color.mj_ha_blue
                                    )
                                )
                            } else {
                                binding.tvDiagGeo.text = "● 已获取 GPS（精度 ±${fix.third}m）· $provSummary"
                                binding.tvDiagGeo.setTextColor(ContextCompat.getColor(this@DiagnosticsActivity, R.color.mj_dot_online))
                            }
                        }
                    } catch (e: CancellationException) {
                        throw e
                    } catch (_: Exception) {
                    }
                }
            }
        } else {
            binding.tvDiagGeo.text = "—"
        }
    }

    private fun runBlePingTest() {
        val dev = app.repo.getActiveDevice()
        if (dev == null) {
            binding.tvDiagBlePing.text = "请先绑定或导入设备"
            return
        }
        binding.btnTestBle.isEnabled = false
        binding.tvDiagBlePing.text = "正在强制走 BLE 执行加密 Ping（绕开 Wi-Fi/LAN）..."
        binding.tvDiagBlePing.setTextColor(ContextCompat.getColor(this, R.color.mj_text_secondary))

        lifecycleScope.launch {
            val res = app.router.testBlePing(dev)
            binding.btnTestBle.isEnabled = true
            if (res.ok) {
                UiHelpers.hapticConfirm(binding.btnTestBle)
                val rssiStr = res.rssi?.let { "$it dBm" } ?: "直连缓存"
                val flagStr = res.statusFlags?.let { BleGattTransport.formatFlagsShort(it) } ?: "正常"
                val upStr = res.uptimeS?.let { UiHelpers.formatUptime(it) } ?: "—"
                binding.tvDiagBlePing.text = "● 成功 · ${res.totalMs}ms · MTU ${res.mtu} · $rssiStr · $flagStr · 运行 $upStr"
                binding.tvDiagBlePing.setTextColor(ContextCompat.getColor(this@DiagnosticsActivity, R.color.mj_dot_online))
                UiHelpers.showFeedback(this@DiagnosticsActivity, "蓝牙加密 Ping 成功 (${res.totalMs}ms)", FeedbackKind.SUCCESS)
            } else {
                UiHelpers.hapticReject(binding.btnTestBle)
                binding.tvDiagBlePing.text = "● 失败（${res.stage}）：${res.error.orEmpty()}"
                binding.tvDiagBlePing.setTextColor(ContextCompat.getColor(this@DiagnosticsActivity, R.color.mj_danger_coral))
                UiHelpers.showFeedback(this@DiagnosticsActivity, "蓝牙测试失败：${res.error ?: res.stage}", FeedbackKind.ERROR)
            }
        }
    }

    private fun runDiagnostics(fromPull: Boolean) {
        val dev = app.repo.getActiveDevice()
        val mode = app.prefs.transportMode
        binding.tvDiagSummaryTitle.text = "正在并发检测..."
        binding.tvDiagSummarySub.text = "当前模式：${mode.fullLabel}"

        renderPhoneNetwork()

        val bleDiag = app.router.ble.diagnose()
        val capsSuffix = bleDiag.controllerCaps?.let { " · $it" }.orEmpty()
        binding.tvDiagBle.text = when {
            !bleDiag.hardwareSupported -> "无蓝牙适配器"
            !bleDiag.permissionsGranted -> "缺权限"
            !bleDiag.adapterEnabled -> "未开启"
            !bleDiag.hasLeScanner -> "仅经典蓝牙（配对 ${bleDiag.bondedCount} 台 · 无 LE 扫描）"
            !bleDiag.hasBleFeatureFlag -> "● 可尝试 BLE（缺 XML 标记 · LE 扫描可用$capsSuffix）"
            else -> "● 就绪（LE 扫描可用 · 已配对 ${bleDiag.bondedCount} 台$capsSuffix）"
        }
        binding.tvDiagSoftAp.text = "● ${app.router.softAp.capabilityLabel()}"
        val caCount = TlsCompat.bundledCertCount(this)
        binding.tvDiagTls.text = if (caCount >= 6) "● $caCount 组根证书 (ISRG/GTS/SSL)" else "异常 ($caCount)"
        binding.tvDiagRemote.text = if (dev != null && dev.hasRemoteConfig()) "检测中..." else "未配置"
        binding.tvDiagBleScan.text = if (bleDiag.hardwareSupported && bleDiag.permissionsGranted && bleDiag.adapterEnabled) {
            "扫描中..."
        } else {
            bleDiag.note
        }
        binding.tvDiagMdns.text = "扫描中..."
        binding.tvDiagStaticIp.text = if (dev != null && dev.staticIp.isNotBlank()) "检测中..." else "未配置"

        lifecycleScope.launch {
            val tStart = System.currentTimeMillis()

            // Run Remote HTTPS, BLE passive scan, mDNS discovery, and Static IP probe concurrently (~2s total)
            val remoteDef = async(Dispatchers.IO) {
                if (dev != null && dev.hasRemoteConfig()) app.router.remote.probeInfo(dev) else null
            }
            val bleDef = async(Dispatchers.IO) {
                app.router.ble.probeDevice(dev?.deviceId, 1800L)
            }
            val mdnsDef = async(Dispatchers.IO) {
                app.router.mdns.discoverFirst(dev?.deviceId, 1500L)
            }
            val staticDef = async(Dispatchers.IO) {
                if (dev != null && dev.staticIp.isNotBlank()) {
                    val t0 = System.currentTimeMillis()
                    val info = try { app.router.lan.getInfoProbe(dev.staticIp) } catch (_: Exception) { null }
                    info to (System.currentTimeMillis() - t0)
                } else {
                    null
                }
            }

            val remoteRes = remoteDef.await()
            val bleProbe = bleDef.await()
            val mdnsHit = mdnsDef.await()
            val staticPair = staticDef.await()

            if (remoteRes != null) {
                binding.tvDiagRemote.text = if (remoteRes.ok) "● ${remoteRes.detail}" else remoteRes.detail
                binding.tvDiagRemote.setTextColor(
                    ContextCompat.getColor(
                        this@DiagnosticsActivity,
                        if (remoteRes.ok) R.color.mj_ha_blue else R.color.mj_danger_coral
                    )
                )
                if (remoteRes.ok && remoteRes.info != null && dev != null && remoteRes.info.fw.isNotBlank() && remoteRes.info.fw != "?") {
                    app.repo.updateCachedFwVersion(dev.id, remoteRes.info.fw)
                }
            }

            binding.tvDiagBleScan.text = if (bleProbe.found) "● ${bleProbe.detail}" else bleProbe.detail
            binding.tvDiagBleScan.setTextColor(
                ContextCompat.getColor(
                    this@DiagnosticsActivity,
                    if (bleProbe.found) R.color.mj_dot_online else R.color.mj_text_secondary
                )
            )

            binding.tvDiagMdns.text = if (mdnsHit != null) "● ${mdnsHit.hostIp}" else "未发现"

            var infoPair = Pair<com.mjgate.model.DeviceInfo?, String?>(null, null)
            if (staticPair != null && dev != null) {
                val (sInfo, dt) = staticPair
                binding.tvDiagStaticIp.text = if (sInfo != null) "● ${dev.staticIp} (${dt}ms)" else "不可达"
                if (sInfo != null) infoPair = sInfo to dev.staticIp
            }

            if (infoPair.first == null && remoteRes?.ok == true && remoteRes.info != null) {
                infoPair = remoteRes.info to "远程隧道"
            } else if (infoPair.first == null && mdnsHit != null) {
                val info = withContext(Dispatchers.IO) {
                    try { app.router.lan.getInfoProbe(mdnsHit.hostIp) } catch (_: Exception) { null }
                }
                infoPair = info to mdnsHit.hostIp
            } else if (infoPair.first == null && dev != null) {
                val fallback = app.router.getInfoPreferLan(dev)
                if (fallback != null) infoPair = fallback.first to fallback.second
            }

            var liveStatus: com.mjgate.model.DeviceStatus? = null
            var liveLinkLabel = ""
            var statusLockedOut = false
            if (dev != null) {
                try {
                    val stRes = app.router.executeCommand(
                        dev, "status", null,
                        allowSoftAp = false,
                        allowRemote = true
                    )
                    liveStatus = app.router.parseStatus(stRes.json)
                    app.repo.updateCachedFwVersion(dev.id, liveStatus.fw)
                    liveLinkLabel = stRes.link.shortCode
                } catch (e: GateApiException) {
                    if (e.code == "ERR_LOCKED_OUT") statusLockedOut = true
                } catch (_: Exception) {
                }
            }

            val totalMs = System.currentTimeMillis() - tStart
            val info = infoPair.first
            if (dev != null) binding.tvInfoId.text = info?.deviceId?.ifBlank { dev.deviceId } ?: dev.deviceId
            else if (info != null) binding.tvInfoId.text = info.deviceId

            if (liveStatus != null) {
                val staText = if (liveStatus.staOk && liveStatus.staIp.isNotBlank() && liveStatus.staIp != "0.0.0.0") {
                    "${liveStatus.staIp} (${liveStatus.rssi} dBm)"
                } else {
                    "未连路由器"
                }
                binding.tvInfoStaIp.text = staText
                binding.tvInfoAp.text = if (liveStatus.apOn) "开启 · ${liveStatus.apIp.ifBlank { "192.168.4.1" }}" else "未开启"
                binding.tvInfoFw.text = "v${liveStatus.fw} / p${liveStatus.proto} / ${UiHelpers.formatUptime(liveStatus.uptimeS)}"
                val mqttTxt = if (liveStatus.mqttOk) "MQTT在线" else "MQTT离线"
                binding.tvInfoLinkBind.text = "$liveLinkLabel · ${if (info?.slot0Bound == false) "未绑定" else "已绑定"} · $mqttTxt"
                binding.tvInfoLock.text = if (info?.lockedOut == true || statusLockedOut) "安全退避中" else "正常"
                binding.tvDiagSummaryTitle.text = "设备通信正常"
                binding.tvDiagSummarySub.text = "经 $liveLinkLabel 实测 · 总耗时 ${totalMs}ms · 三路并行竞速"
            } else if (info != null) {
                binding.tvInfoStaIp.text = infoPair.second ?: "—"
                binding.tvInfoAp.text = if (info.link.contains("AP")) "开启 · 192.168.4.1" else "未开启"
                binding.tvInfoFw.text = "v${info.fw} / proto ${info.proto}"
                binding.tvInfoLinkBind.text = "${info.link} · ${if (info.slot0Bound) "Slot 0 已绑定" else "Slot 0 未绑定"}"
                binding.tvInfoLock.text = if (info.lockedOut || statusLockedOut) "安全退避中" else "正常"
                binding.tvDiagSummaryTitle.text = "已发现门控设备"
                binding.tvDiagSummarySub.text = "通过 ${infoPair.second} 响应 · 总耗时 ${totalMs}ms"
            } else if (bleProbe.found) {
                binding.tvInfoLock.text = if (statusLockedOut) "安全退避中" else "可尝试蓝牙实测"
                binding.tvDiagSummaryTitle.text = "已发现蓝牙门控"
                binding.tvDiagSummarySub.text = "BLE 信号 ${bleProbe.rssi} dBm · 可点「实测蓝牙通信」验证"
            } else {
                binding.tvDiagSummaryTitle.text = "暂未连上门控设备"
                binding.tvDiagSummarySub.text = "请确认蓝牙/Wi-Fi/远程通道配置后重试"
            }
            if (fromPull) {
                binding.swipeDiag.isRefreshing = false
                UiHelpers.hapticConfirm(binding.swipeDiag)
                UiHelpers.showFeedback(this@DiagnosticsActivity, "诊断已完成 (${totalMs}ms)", FeedbackKind.INFO)
            }
        }
    }
}
