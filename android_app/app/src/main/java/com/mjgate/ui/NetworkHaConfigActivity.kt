package com.mjgate.ui

import android.content.ClipData
import android.content.ClipDescription
import android.content.ClipboardManager
import android.content.Context
import android.os.Build
import android.os.Bundle
import android.os.PersistableBundle
import android.view.View
import androidx.activity.OnBackPressedCallback
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.lifecycleScope
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.mjgate.MJGateApp
import com.mjgate.databinding.ActivityNetworkHaBinding
import com.mjgate.model.BleNameValidator
import com.mjgate.model.GateDeviceProfile
import com.mjgate.model.MqttConfigModel
import com.mjgate.model.NetConfigModel
import com.mjgate.model.NetworkDirtyChecker
import com.mjgate.model.NetworkFormState
import com.mjgate.transport.RemoteTunnelTransport
import com.mjgate.util.ClipboardSecurityHelper
import com.mjgate.util.FeedbackKind
import com.mjgate.util.SaveButtonState
import com.mjgate.util.SensitiveAuthHelper
import com.mjgate.util.SyncBannerController
import com.mjgate.util.UiHelpers
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import org.json.JSONObject

class NetworkHaConfigActivity : AppCompatActivity() {
    private lateinit var binding: ActivityNetworkHaBinding
    private lateinit var syncBanner: SyncBannerController
    private val app by lazy { application as MJGateApp }

    private var initialProfile: GateDeviceProfile? = null
    private var loadedNet: NetConfigModel? = null
    private var loadedMqtt: MqttConfigModel? = null
    private var initialFormSnapshot: NetworkFormState = NetworkFormState()
    private var loadedStaticDns = ""
    private var cfAccessExpanded = false
    private var saveResetJob: Job? = null
    private var loadJob: Job? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityNetworkHaBinding.inflate(layoutInflater)
        setContentView(binding.root)
        UiHelpers.applySystemBarInsets(this, binding.root)

        syncBanner = SyncBannerController(binding.syncBannerInclude.root) {
            loadRemote(fromPull = true)
        }
        UiHelpers.styleSwipeRefresh(binding.swipeNetwork) {
            UiHelpers.hapticTap(binding.swipeNetwork)
            loadRemote(fromPull = true)
        }

        binding.btnBack.setOnClickListener { handleBack() }
        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() = handleBack()
        })

        binding.btnSave.setOnClickListener { saveAll() }
        binding.btnScanStaWifi.setOnClickListener { showWifiPicker() }
        binding.btnGenRemoteKey.setOnClickListener { generateAndCopyEdgeKey() }
        binding.rowCfAccessToggle.setOnClickListener {
            UiHelpers.hapticTap(it)
            cfAccessExpanded = !cfAccessExpanded
            binding.groupCfAccess.visibility = if (cfAccessExpanded) View.VISIBLE else View.GONE
            binding.tvCfAccessState.text = if (cfAccessExpanded) "收起" else cfAccessSummary()
        }
        binding.btnRemoteSetupGuide.setOnClickListener { showSetupGuideDialog() }

        val dev = app.repo.getActiveDevice()
        if (dev != null) {
            initialProfile = dev
            binding.etStaticIp.setText(dev.staticIp)
            binding.etApSsid.setText(dev.apSsid)
            binding.etRemoteUrl.setText(dev.remoteUrl)
            binding.etRemoteHeaderName.setText(dev.remoteHeaderName.ifBlank { GateDeviceProfile.DEFAULT_REMOTE_HEADER })
            applySecretHints(dev)
            binding.tvCfAccessState.text = cfAccessSummary()
            initialFormSnapshot = captureFormState(dev)
        }
        loadRemote(fromPull = false)
    }

    private fun applySecretHints(dev: GateDeviceProfile) {
        // Never pre-fill secret values in plaintext; show saved indicator in hint only
        binding.etRemoteHeaderValue.setText("")
        binding.etRemoteHeaderValue.hint = if (dev.remoteHeaderValue.isNotBlank()) "已保存（留空则不修改）" else "输入或点右侧生成"
        binding.etCfAccessId.setText("")
        binding.etCfAccessId.hint = if (dev.cfAccessClientId.isNotBlank()) "已保存（留空则不修改）" else "可选"
        binding.etCfAccessSecret.setText("")
        binding.etCfAccessSecret.hint = if (dev.cfAccessClientSecret.isNotBlank()) "已保存（留空则不修改）" else "可选"
    }

    private fun captureFormState(baseProfile: GateDeviceProfile): NetworkFormState {
        val rawUrl = binding.etRemoteUrl.text.toString().trim()
        val cleanUrl = if (rawUrl.isNotBlank()) RemoteTunnelTransport.cleanBaseUrl(rawUrl) else ""
        val hdrValInput = binding.etRemoteHeaderValue.text.toString().trim()
        val cfIdInput = binding.etCfAccessId.text.toString().trim()
        val cfSecInput = binding.etCfAccessSecret.text.toString().trim()

        val resolvedHdrVal = when {
            cleanUrl.isBlank() -> ""
            hdrValInput.isNotBlank() -> hdrValInput
            else -> baseProfile.remoteHeaderValue
        }
        val resolvedCfId = when {
            cleanUrl.isBlank() -> ""
            cfIdInput.isNotBlank() -> cfIdInput
            else -> baseProfile.cfAccessClientId
        }
        val resolvedCfSec = when {
            cleanUrl.isBlank() -> ""
            cfSecInput.isNotBlank() -> cfSecInput
            else -> baseProfile.cfAccessClientSecret
        }

        return NetworkFormState(
            wifiEnabled = binding.swWifiEnabled.isChecked,
            wifiSsid = binding.etStaSsid.text.toString().trim(),
            wifiPass = binding.etStaPass.text.toString(),
            dhcp = !binding.swStaticIp.isChecked,
            ip = binding.etStaticIp.text.toString().trim(),
            gw = binding.etStaticGw.text.toString().trim(),
            mask = binding.etStaticMask.text.toString().trim(),
            mdns = loadedNet?.mdnsHost?.ifBlank { baseProfile.mdnsHost } ?: baseProfile.mdnsHost,
            apSsid = binding.etApSsid.text.toString().trim(),
            apPass = binding.etApPass.text.toString(),
            apAlwaysOn = binding.swApAlwaysOn.isChecked,
            apOfflineDelaySec = binding.etApDelaySec.text.toString().toIntOrNull()
                ?: (loadedNet?.apOfflineDelaySec ?: 60),
            bleName = binding.etBleName.text.toString().trim(),
            mqttEnabled = binding.swMqttEnabled.isChecked,
            mqttHost = binding.etMqttHost.text.toString().trim(),
            mqttPort = binding.etMqttPort.text.toString().toIntOrNull() ?: 1883,
            mqttUser = binding.etMqttUser.text.toString().trim(),
            mqttPass = binding.etMqttPass.text.toString(),
            mqttPrefix = binding.etMqttPrefix.text.toString().trim().ifBlank { "mjgate" },
            remoteUrl = cleanUrl,
            remoteHeaderName = binding.etRemoteHeaderName.text.toString().trim()
                .ifBlank { GateDeviceProfile.DEFAULT_REMOTE_HEADER },
            remoteHeaderValue = resolvedHdrVal,
            cfAccessClientId = resolvedCfId,
            cfAccessClientSecret = resolvedCfSec
        )
    }

    private fun handleBack() {
        val base = initialProfile
        if (base == null) {
            finish()
            return
        }
        val diff = NetworkDirtyChecker.compute(
            initialProfile = base,
            loadedNet = loadedNet,
            loadedMqtt = loadedMqtt,
            initialFormSnapshot = initialFormSnapshot,
            current = captureFormState(base)
        )
        if (!diff.hasAnyChange) {
            finish()
            return
        }
        MaterialAlertDialogBuilder(this)
            .setTitle("放弃未保存的修改？")
            .setMessage("有未保存的修改，确认放弃并返回？")
            .setNegativeButton("继续编辑", null)
            .setPositiveButton("放弃并返回") { _, _ -> finish() }
            .show()
    }

    private fun cfAccessSummary(): String {
        val dev = app.repo.getActiveDevice()
        return if (dev != null && dev.cfAccessClientId.isNotBlank() && dev.cfAccessClientSecret.isNotBlank()) {
            "已配置"
        } else {
            "未启用"
        }
    }

    private fun generateAndCopyEdgeKey() {
        SensitiveAuthHelper.requireAuth(
            activity = this,
            reason = "生成并复制远程通道密钥"
        ) {
            val secret = RemoteTunnelTransport.generateEdgeSecret(32)
            binding.etRemoteHeaderValue.setText(secret)
            ClipboardSecurityHelper.copySensitive(this, "MJGate Edge Key", secret)
            UiHelpers.hapticConfirm(binding.btnGenRemoteKey)
            UiHelpers.showFeedback(this, "已生成 32 位随机码并复制，请粘贴至 Cloudflare WAF 规则", FeedbackKind.SUCCESS)
        }
    }

    private fun showSetupGuideDialog() {
        val dev = app.repo.getActiveDevice()
        val ip = dev?.staticIp?.takeIf { it.isNotBlank() } ?: "192.168.0.19"
        val host = RemoteTunnelTransport.extractHostDisplay(binding.etRemoteUrl.text.toString())
            .ifBlank { "gate.你的域名" }
        val hdr = binding.etRemoteHeaderName.text.toString().trim()
            .ifBlank { GateDeviceProfile.DEFAULT_REMOTE_HEADER }
            .lowercase()

        val text = buildString {
            appendLine("1. Cloudflare Tunnel (PAR)：")
            appendLine("   · Service Type：HTTP")
            appendLine("   · URL：$ip:80（直连 ESP32，零 Nginx）")
            appendLine("   · Disable Chunked Encoding：开启 (ON)")
            appendLine("   · HTTP2 origin：关闭 (OFF)")
            appendLine("   · Connect Timeout：10s")
            appendLine()
            appendLine("2. WAF 免费 Custom Rule（Action: Block）：")
            appendLine("   (http.host eq \"$host\") and (")
            appendLine("     not any(http.request.headers[\"$hdr\"][*] eq \"<你的32位随机码>\")")
            appendLine("     or not (http.request.uri.path in {\"/api/info\" \"/api/challenge\" \"/api/cmd\" \"/api/ota/upload\"})")
            appendLine("   )")
            appendLine()
            appendLine("3. 建议配套：")
            appendLine("   · 限流规则：/api/cmd、/api/challenge、/api/ota/upload 每 10s > 15 次 Block")
            appendLine("   · Cache Rule：对 $host 设置 Bypass cache")
            appendLine("   · Access Service Token 为可选项，启用时 Strategy 须选 Service Auth")
        }
        MaterialAlertDialogBuilder(this)
            .setTitle("Cloudflare Tunnel / WAF 配置指引")
            .setMessage(text)
            .setPositiveButton("知道了", null)
            .show()
    }

    private fun showWifiPicker() {
        val list = app.router.softAp.scanNearby24GhzSsids()
        if (list.isEmpty()) {
            UiHelpers.showFeedback(this, "未扫描到附近 2.4G Wi-Fi，请检查定位权限或手动输入", FeedbackKind.WARN)
            return
        }
        val labels = list.map { "${it.first}  (${it.second} dBm)" }.toTypedArray()
        MaterialAlertDialogBuilder(this)
            .setTitle("选择 2.4GHz Wi-Fi")
            .setItems(labels) { _, which ->
                binding.etStaSsid.setText(list[which].first)
            }
            .show()
    }

    private fun loadRemote(fromPull: Boolean) {
        val dev = app.repo.getActiveDevice() ?: run {
            if (fromPull) binding.swipeNetwork.isRefreshing = false
            return
        }
        loadJob?.cancel()
        syncBanner.showLoading("正在从门控同步网络配置...")
        if (fromPull) app.router.invalidateProbes(dev.id)

        loadJob = lifecycleScope.launch {
            try {
                val netRes = app.router.executeCommand(dev, "net_get", allowSoftAp = false)
                val n = app.router.parseNetConfig(netRes.json)
                loadedNet = n
                binding.swWifiEnabled.isChecked = n.wifiEnabled
                binding.etStaSsid.setText(n.staSsid)
                if (n.staSsid.isNotBlank()) {
                    com.mjgate.model.HomeWifiEntry.create(n.staSsid, null)?.let {
                        app.repo.addHomeWifiEntry(dev.id, it)
                    }
                }
                binding.tvCurrentStaIp.text = if (n.staIp.isNotBlank() && n.staIp != "0.0.0.0") n.staIp else "未获取"
                binding.swStaticIp.isChecked = n.useStaticIp
                binding.etStaticIp.setText(n.staticIp.ifBlank { dev.staticIp })
                binding.etStaticGw.setText(n.staticGw)
                binding.etStaticMask.setText(n.staticMask)
                loadedStaticDns = n.staticDns
                binding.etApSsid.setText(n.apSsid)
                binding.swApAlwaysOn.isChecked = n.apAlwaysOn
                binding.etApDelaySec.setText(n.apOfflineDelaySec.toString())
                binding.etBleName.setText(n.bleName)

                val curDev = app.repo.getActiveDevice() ?: dev
                val mqttRes = app.router.executeCommand(curDev, "mqtt_get", allowSoftAp = false)
                val m = app.router.parseMqttConfig(mqttRes.json)
                loadedMqtt = m
                binding.swMqttEnabled.isChecked = m.enabled
                binding.etMqttHost.setText(m.host)
                binding.etMqttPort.setText(m.port.toString())
                binding.etMqttUser.setText(m.user)
                binding.etMqttPrefix.setText(m.topicPrefix)

                val latest = app.repo.getActiveDevice() ?: curDev
                initialProfile = latest
                initialFormSnapshot = captureFormState(latest)
                syncBanner.showSynced(mqttRes.link.shortCode, mqttRes.latencyMs)
                if (fromPull) {
                    UiHelpers.hapticConfirm(binding.swipeNetwork)
                    UiHelpers.showFeedback(this@NetworkHaConfigActivity, "已同步最新网络配置", FeedbackKind.SUCCESS)
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                syncBanner.showCachedError(e.message ?: "未连接")
                if (fromPull) {
                    UiHelpers.hapticReject(binding.swipeNetwork)
                    UiHelpers.showFeedback(this@NetworkHaConfigActivity, "读取网络配置失败：${e.message}", FeedbackKind.ERROR)
                }
            } finally {
                if (fromPull) binding.swipeNetwork.isRefreshing = false
            }
        }
    }

    private fun saveAll() {
        val dev = app.repo.getActiveDevice() ?: return
        val base = initialProfile ?: dev
        val form = captureFormState(base)

        if (form.apPass.isNotEmpty() && form.apPass.length < 8) {
            UiHelpers.hapticReject(binding.btnSave)
            UiHelpers.showFeedback(this, "SoftAP 热点密码至少 8 位", FeedbackKind.WARN)
            return
        }
        BleNameValidator.validate(form.bleName)?.let { err ->
            UiHelpers.hapticReject(binding.btnSave)
            UiHelpers.showFeedback(this, err, FeedbackKind.WARN)
            return
        }

        val diff = NetworkDirtyChecker.compute(
            initialProfile = base,
            loadedNet = loadedNet,
            loadedMqtt = loadedMqtt,
            initialFormSnapshot = initialFormSnapshot,
            current = form
        )

        if (!diff.hasAnyChange) {
            UiHelpers.showFeedback(this, "未检测到修改", FeedbackKind.INFO)
            return
        }

        if (diff.deviceAttemptedWhileUnsynced) {
            UiHelpers.hapticReject(binding.btnSave)
            UiHelpers.showFeedback(this, "尚未从门控同步最新配置，为防覆盖请先下拉刷新", FeedbackKind.WARN)
            return
        }

        val remoteSecretChanged = binding.etRemoteHeaderValue.text.toString().trim().isNotEmpty() ||
            binding.etCfAccessId.text.toString().trim().isNotEmpty() ||
            binding.etCfAccessSecret.text.toString().trim().isNotEmpty() ||
            (form.remoteHeaderValue != base.remoteHeaderValue) ||
            (form.cfAccessClientId != base.cfAccessClientId) ||
            (form.cfAccessClientSecret != base.cfAccessClientSecret)

        if (remoteSecretChanged) {
            SensitiveAuthHelper.requireAuth(
                activity = this,
                reason = "修改远程通道与 Access 密钥"
            ) { performSaveAll(dev, base, form, diff) }
        } else {
            performSaveAll(dev, base, form, diff)
        }
    }

    private fun performSaveAll(
        dev: GateDeviceProfile,
        base: GateDeviceProfile,
        form: NetworkFormState,
        diff: com.mjgate.model.NetworkDirtyDiff
    ) {

        saveResetJob?.cancel()
        UiHelpers.hapticTap(binding.btnSave)
        UiHelpers.setSaveButtonState(binding.btnSave, SaveButtonState.SAVING, lifecycleScope)

        if (diff.localChanged) {
            if (form.wifiSsid.isNotBlank()) app.prefs.homeWifiSsid = form.wifiSsid
            val latestBefore = app.repo.getActiveDevice() ?: dev
            val updatedLocal = latestBefore.copy(
                staticIp = if (!form.dhcp && form.ip.isNotBlank()) form.ip else latestBefore.staticIp,
                mdnsHost = form.mdns.ifBlank { latestBefore.mdnsHost },
                apSsid = form.apSsid.ifBlank { latestBefore.apSsid },
                apPass = if (form.apPass.length >= 8) form.apPass else latestBefore.apPass,
                remoteUrl = form.remoteUrl,
                remoteHeaderName = form.remoteHeaderName,
                remoteHeaderValue = form.remoteHeaderValue,
                cfAccessClientId = form.cfAccessClientId,
                cfAccessClientSecret = form.cfAccessClientSecret
            )
            app.repo.upsertDevice(updatedLocal)
            app.router.invalidateProbes(updatedLocal.id)
            initialProfile = updatedLocal

            // Mask secrets immediately after saving
            binding.etRemoteUrl.setText(form.remoteUrl)
            applySecretHints(updatedLocal)
            binding.tvCfAccessState.text = if (cfAccessExpanded) "收起" else cfAccessSummary()
        }

        if (!diff.netDeviceChanged && !diff.mqttDeviceChanged) {
            initialProfile?.let { initialFormSnapshot = captureFormState(it) }
            saveResetJob = UiHelpers.setSaveButtonState(binding.btnSave, SaveButtonState.SAVED, lifecycleScope)
            UiHelpers.hapticConfirm(binding.btnSave)
            syncBanner.showLocalSaved("已仅保存本机远程配置（未重启设备网络）")
            UiHelpers.showFeedback(this, "已仅保存本机远程配置（未重启设备网络）", FeedbackKind.SUCCESS)
            return
        }

        lifecycleScope.launch {
            try {
                var lastLink = ""
                var lastMs = 0L

                if (diff.netDeviceChanged) {
                    val netArgs = JSONObject().apply {
                        put("wifi_enabled", form.wifiEnabled)
                        if (form.wifiSsid.isNotEmpty()) put("sta_ssid", form.wifiSsid)
                        if (form.wifiPass.isNotEmpty()) put("sta_pass", form.wifiPass)
                        if (form.apSsid.isNotEmpty()) put("ap_ssid", form.apSsid)
                        if (form.apPass.isNotEmpty()) put("ap_pass", form.apPass)
                        put("ap_always_on", form.apAlwaysOn)
                        if (form.apOfflineDelaySec >= 5) put("ap_offline_delay_sec", form.apOfflineDelaySec)
                        put("use_static_ip", !form.dhcp)
                        put("static_ip", form.ip)
                        put("static_gw", form.gw)
                        put("static_mask", form.mask)
                        val dnsToKeep = loadedStaticDns.ifBlank { form.gw }
                        if (dnsToKeep.isNotBlank()) put("static_dns", dnsToKeep)
                        if (form.bleName != loadedNet?.bleName.orEmpty()) {
                            put("ble_name", form.bleName)
                        }
                    }
                    val cur1 = app.repo.getActiveDevice() ?: dev
                    val res1 = app.router.executeCommand(cur1, "net_set", netArgs, allowSoftAp = false)
                    val effectiveBleName = res1.json.optString("ble_name", form.bleName)
                    if (form.wifiSsid.isNotBlank()) {
                        com.mjgate.model.HomeWifiEntry.create(form.wifiSsid, null)?.let {
                            app.repo.addHomeWifiEntry(cur1.id, it)
                        }
                        app.prefs.homeWifiSsid = form.wifiSsid
                    }
                    lastLink = res1.link.shortCode
                    lastMs = res1.latencyMs
                    loadedNet = loadedNet?.copy(
                        wifiEnabled = form.wifiEnabled,
                        staSsid = form.wifiSsid.ifBlank { loadedNet?.staSsid.orEmpty() },
                        useStaticIp = !form.dhcp,
                        staticIp = form.ip,
                        staticGw = form.gw,
                        staticMask = form.mask,
                        apSsid = form.apSsid.ifBlank { loadedNet?.apSsid.orEmpty() },
                        apAlwaysOn = form.apAlwaysOn,
                        apOfflineDelaySec = form.apOfflineDelaySec,
                        bleName = effectiveBleName
                    )
                    binding.etBleName.setText(effectiveBleName)
                    binding.etStaPass.setText("")
                    binding.etApPass.setText("")
                }

                if (diff.mqttDeviceChanged) {
                    val mqttArgs = JSONObject().apply {
                        put("enabled", form.mqttEnabled)
                        put("host", form.mqttHost)
                        put("port", form.mqttPort)
                        put("user", form.mqttUser)
                        if (form.mqttPass.isNotEmpty()) put("pass", form.mqttPass)
                        put("topic_prefix", form.mqttPrefix)
                    }
                    val cur2 = app.repo.getActiveDevice() ?: dev
                    val res2 = app.router.executeCommand(cur2, "mqtt_set", mqttArgs, allowSoftAp = false)
                    lastLink = res2.link.shortCode
                    lastMs = res2.latencyMs
                    loadedMqtt = loadedMqtt?.copy(
                        enabled = form.mqttEnabled,
                        host = form.mqttHost,
                        port = form.mqttPort,
                        user = form.mqttUser,
                        topicPrefix = form.mqttPrefix
                    )
                    binding.etMqttPass.setText("")
                }

                val latest = app.repo.getActiveDevice() ?: base
                initialProfile = latest
                initialFormSnapshot = captureFormState(latest)
                saveResetJob = UiHelpers.setSaveButtonState(binding.btnSave, SaveButtonState.SAVED, lifecycleScope)
                UiHelpers.hapticConfirm(binding.btnSave)
                syncBanner.showSynced(lastLink, lastMs)
                UiHelpers.showFeedback(
                    this@NetworkHaConfigActivity,
                    "已同步至门控设备 · $lastLink ${lastMs}ms",
                    FeedbackKind.SUCCESS
                )
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                UiHelpers.setSaveButtonState(binding.btnSave, SaveButtonState.RETRY, lifecycleScope)
                UiHelpers.hapticReject(binding.btnSave)
                val suffix = if (diff.localChanged) "（本机远程配置已保存）" else ""
                UiHelpers.showFeedback(
                    this@NetworkHaConfigActivity,
                    "保存失败$suffix：${e.message}",
                    FeedbackKind.ERROR
                )
            }
        }
    }
}
