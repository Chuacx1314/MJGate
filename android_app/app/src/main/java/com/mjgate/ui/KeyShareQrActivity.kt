package com.mjgate.ui

import android.Manifest
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.os.Build
import android.os.Bundle
import android.os.Environment
import android.provider.MediaStore
import android.view.Gravity
import android.view.View
import android.widget.LinearLayout
import android.widget.TextView
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.lifecycle.lifecycleScope
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import kotlinx.coroutines.launch
import com.mjgate.R
import com.mjgate.databinding.ActivityKeyShareQrBinding
import com.mjgate.model.BleShareProtocol
import com.mjgate.model.ButtonCircleStyle
import com.mjgate.model.GateDeviceProfile
import com.mjgate.model.GateIconCatalog
import com.mjgate.model.HomeWifiEntry
import com.mjgate.model.KeyRole
import com.mjgate.model.RelayMode
import com.mjgate.model.ShareToken
import com.mjgate.transport.KeyShareBleTransport
import com.mjgate.transport.KeyShareClassicBtTransport
import com.mjgate.transport.RemoteTunnelTransport
import com.mjgate.util.ClipboardSecurityHelper
import com.mjgate.util.FeedbackKind
import com.mjgate.util.QrUtils
import com.mjgate.util.SensitiveAuthHelper
import com.mjgate.util.UiHelpers
import java.util.concurrent.atomic.AtomicInteger

class KeyShareQrActivity : AppCompatActivity() {
    private lateinit var binding: ActivityKeyShareQrBinding

    private var deviceId = ""
    private var slotId = 1
    private var role = KeyRole.USER
    private var keyName = "MJGate User"
    private var keyB64 = ""
    private var staticIp = ""
    private var mdnsHost = "mjgate.local"
    private var apSsid = ""
    private var apPass = ""
    private var displayName: String? = null
    private var ch1Label: String? = null
    private var ch2Label: String? = null
    private var ch1Icon: String? = null
    private var ch2Icon: String? = null
    private var ch1Style: ButtonCircleStyle? = null
    private var ch2Style: ButtonCircleStyle? = null
    private var ch1Mode: RelayMode? = null
    private var ch2Mode: RelayMode? = null
    private var ch1InchingMs: Int? = null
    private var ch2InchingMs: Int? = null
    private var remoteUrl = ""
    private var remoteHeaderName = GateDeviceProfile.DEFAULT_REMOTE_HEADER
    private var remoteHeaderValue = ""
    private var cfAccessClientId = ""
    private var cfAccessClientSecret = ""
    private var gateLat: Double? = null
    private var gateLng: Double? = null
    private var geofenceRadiusM: Int = GateDeviceProfile.DEFAULT_GEOFENCE_RADIUS_M
    private var camLanUrl = ""
    private var camRemoteUrl = ""
    private var camStreamSd = ""
    private var camStreamHd = ""
    private var camHeaderName = GateDeviceProfile.DEFAULT_REMOTE_HEADER
    private var camHeaderValue = ""
    private var camReuseGateAuth = true
    private var camBasicUser = ""
    private var camBasicPass = ""
    private var issuedViewerCamToken = ""
    private var homeWifis: List<HomeWifiEntry> = emptyList()
    private var updateUrl: String? = null
    private var isOwnKey = false
    private var rescueExpanded = false
    private var rescueKeyRevealed = false
    private var currentToken = ""
    private var currentBitmap: Bitmap? = null
    private var bleSenderSession: KeyShareBleTransport.SenderSession? = null
    private var classicSenderSession: KeyShareClassicBtTransport.SenderSession? = null
    private var bleDialog: AlertDialog? = null
    private val bleShareTransport by lazy { KeyShareBleTransport(this) }
    private val classicBtShareTransport by lazy { KeyShareClassicBtTransport(this) }

    private val bleAdvPermLauncher = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) {
        startBleShareSession()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityKeyShareQrBinding.inflate(layoutInflater)
        setContentView(binding.root)
        UiHelpers.applySystemBarInsets(this, binding.root)

        deviceId = intent.getStringExtra("device_id").orEmpty()
        slotId = intent.getIntExtra("slot_id", 1)
        role = KeyRole.parse(intent.getStringExtra("role"))
        keyName = intent.getStringExtra("name").orEmpty().ifBlank { "MJGate User" }
        keyB64 = intent.getStringExtra("key_b64").orEmpty()
        staticIp = intent.getStringExtra("static_ip").orEmpty()
        mdnsHost = intent.getStringExtra("mdns_host").orEmpty().ifBlank { "mjgate.local" }
        apSsid = intent.getStringExtra("ap_ssid").orEmpty()
        apPass = intent.getStringExtra("ap_pass").orEmpty()
        displayName = intent.getStringExtra("display_name")?.takeIf { it.isNotBlank() }
        ch1Label = intent.getStringExtra("ch1_label")?.takeIf { it.isNotBlank() }
        ch2Label = intent.getStringExtra("ch2_label")?.takeIf { it.isNotBlank() }
        ch1Icon = intent.getStringExtra("ch1_icon")?.let { GateIconCatalog.normalize(it, 1) }
        ch2Icon = intent.getStringExtra("ch2_icon")?.let { GateIconCatalog.normalize(it, 2) }
        ch1Style = intent.getStringExtra("ch1_style")?.let { ButtonCircleStyle.parse(it) }
        ch2Style = intent.getStringExtra("ch2_style")?.let { ButtonCircleStyle.parse(it) }
        ch1Mode = intent.getStringExtra("ch1_mode")?.let { RelayMode.parse(it) }
        ch2Mode = intent.getStringExtra("ch2_mode")?.let { RelayMode.parse(it) }
        ch1InchingMs = if (intent.hasExtra("ch1_inching_ms")) intent.getIntExtra("ch1_inching_ms", 500) else null
        ch2InchingMs = if (intent.hasExtra("ch2_inching_ms")) intent.getIntExtra("ch2_inching_ms", 500) else null
        remoteUrl = intent.getStringExtra("remote_url").orEmpty()
        remoteHeaderName = intent.getStringExtra("remote_header_name").orEmpty()
            .ifBlank { GateDeviceProfile.DEFAULT_REMOTE_HEADER }
        remoteHeaderValue = intent.getStringExtra("remote_header_value").orEmpty()
        cfAccessClientId = intent.getStringExtra("cf_access_id").orEmpty()
        cfAccessClientSecret = intent.getStringExtra("cf_access_secret").orEmpty()
        if (intent.hasExtra("gate_lat") && intent.hasExtra("gate_lng")) {
            gateLat = intent.getDoubleExtra("gate_lat", Double.NaN).takeIf { !it.isNaN() && it in -90.0..90.0 }
            gateLng = intent.getDoubleExtra("gate_lng", Double.NaN).takeIf { !it.isNaN() && it in -180.0..180.0 }
            geofenceRadiusM = GateDeviceProfile.clampGeofenceRadius(
                intent.getIntExtra("geofence_radius_m", GateDeviceProfile.DEFAULT_GEOFENCE_RADIUS_M)
            )
        }
        camLanUrl = intent.getStringExtra("cam_lan_url").orEmpty()
        camRemoteUrl = intent.getStringExtra("cam_remote_url").orEmpty()
        camStreamSd = intent.getStringExtra("cam_stream_sd").orEmpty()
        camStreamHd = intent.getStringExtra("cam_stream_hd").orEmpty()
        camHeaderName = intent.getStringExtra("cam_header_name").orEmpty()
            .ifBlank { GateDeviceProfile.DEFAULT_REMOTE_HEADER }
        camHeaderValue = intent.getStringExtra("cam_header_value").orEmpty()
        camReuseGateAuth = intent.getBooleanExtra("cam_reuse_gate_auth", true)
        camBasicUser = intent.getStringExtra("cam_basic_user").orEmpty()
        camBasicPass = intent.getStringExtra("cam_basic_pass").orEmpty()
        homeWifis = intent.getStringExtra("home_wifis_json")?.let { raw ->
            try {
                val arr = org.json.JSONArray(raw)
                val list = ArrayList<HomeWifiEntry>(arr.length())
                for (i in 0 until arr.length()) {
                    HomeWifiEntry.fromCompactWire(arr.optString(i, ""))?.let { list.add(it) }
                }
                HomeWifiEntry.mergeDedupe(list)
            } catch (_: Exception) {
                emptyList()
            }
        }.orEmpty()
        updateUrl = intent.getStringExtra("update_url")?.takeIf { it.isNotBlank() }
        isOwnKey = intent.getBooleanExtra(EXTRA_IS_OWN_KEY, false)

        binding.btnBack.setOnClickListener { finish() }
        binding.btnDone.setOnClickListener { finish() }

        if (isOwnKey) {
            binding.tvSharePageTitle.text = "分享本机钥匙"
            binding.cardOwnKeyWarning.visibility = View.VISIBLE
            binding.tvShareKeyOnceHint.text = "请妥善保管；如怀疑泄露请立即由管理员吊销该槽位"
        }

        binding.tvShareKeyName.text = keyName
        binding.tvShareRolePill.text = "${role.displayName()} · Slot $slotId"
        binding.tvRescueMeta.text = "设备 ID：$deviceId · 槽位：$slotId · 角色：${if (role == KeyRole.ADMIN) "A (ADMIN)" else "U (USER)"}"
        updateRescueKeyUi()
        val hasRemote = remoteUrl.isNotBlank()
        val hasGeo = gateLat != null && gateLng != null
        val hasCam = (camLanUrl.isNotBlank() || camRemoteUrl.isNotBlank()) &&
            (camStreamSd.isNotBlank() || camStreamHd.isNotBlank())
        binding.tvBundleIp.text = if (staticIp.isNotBlank()) "$staticIp（支持 Cloudflare One 直连）" else "当前未配置静态 IP"
        binding.tvBundleAp.text = apSsid.ifBlank { "当前未保存 SoftAP 名称" }
        binding.tvBundleRemote.text = if (hasRemote) {
            "${RemoteTunnelTransport.extractHostDisplay(remoteUrl)}（密钥已隐藏，访客可关）"
        } else {
            "当前未配置远程加密通道"
        }
        binding.tvBundleGeo.text = if (hasGeo) {
            "已记录（围栏 ${geofenceRadiusM}m，坐标明文已隐藏）"
        } else {
            "当前未采集门控 GPS 位置"
        }
        binding.tvBundleCam.text = if (hasCam) {
            "已配置 · 流畅/高清（密钥已隐藏，默认不自启）"
        } else {
            "当前未配置摄像头"
        }
        val hasHomeWifi = homeWifis.isNotEmpty()
        binding.tvBundleHomeWifi.text = if (hasHomeWifi) {
            homeWifis.take(3).joinToString("、") { it.toDisplayLabel() } +
                if (homeWifis.size > 3) " 等 ${homeWifis.size} 项" else ""
        } else {
            "当前未设置家庭 Wi-Fi"
        }

        binding.swIncludeIp.isChecked = staticIp.isNotBlank()
        binding.swIncludeIp.isEnabled = staticIp.isNotBlank()
        binding.swIncludeAp.isChecked = apSsid.isNotBlank() && apPass.isNotBlank()
        binding.swIncludeAp.isEnabled = apSsid.isNotBlank() && apPass.isNotBlank()
        binding.swIncludeRemote.isChecked = hasRemote
        binding.swIncludeRemote.isEnabled = hasRemote
        binding.swIncludeGeo.isChecked = hasGeo
        binding.swIncludeGeo.isEnabled = hasGeo
        binding.swIncludeCam.isChecked = hasCam
        binding.swIncludeCam.isEnabled = hasCam
        binding.swIncludeHomeWifi.isChecked = hasHomeWifi
        binding.swIncludeHomeWifi.isEnabled = hasHomeWifi

        binding.swIncludeIp.setOnCheckedChangeListener { _, _ -> rebuildToken() }
        binding.swIncludeAp.setOnCheckedChangeListener { _, _ -> rebuildToken() }
        binding.swIncludeRemote.setOnCheckedChangeListener { _, _ -> rebuildToken() }
        binding.swIncludeGeo.setOnCheckedChangeListener { _, _ -> rebuildToken() }
        binding.swIncludeCam.setOnCheckedChangeListener { _, _ ->
            updateCamViewerMintUi()
            rebuildToken()
        }
        binding.swIncludeHomeWifi.setOnCheckedChangeListener { _, _ -> rebuildToken() }
        binding.btnMintCamViewer.setOnClickListener {
            UiHelpers.hapticTap(it)
            mintViewerCamToken()
        }
        binding.btnPasteCamViewer.setOnClickListener {
            UiHelpers.hapticTap(it)
            UiHelpers.showTextInputDialog(
                context = this,
                title = "填写 viewer 监控令牌",
                initial = "",
                hint = "粘贴从 :1986 签发的独立 viewer cam_token",
                password = true
            ) { raw ->
                issuedViewerCamToken = raw.trim()
                updateCamViewerMintUi()
                rebuildToken()
            }
        }
        updateCamViewerMintUi()

        binding.btnCopyToken.setOnClickListener {
            SensitiveAuthHelper.requireAuth(
                activity = this,
                reason = "复制 MJG1 钥匙分享口令"
            ) {
                ClipboardSecurityHelper.copySensitive(this, "MJGate Key", currentToken)
                UiHelpers.toast(this, "已复制加密分享口令")
            }
        }

        binding.btnSaveQr.setOnClickListener {
            SensitiveAuthHelper.requireAuth(
                activity = this,
                reason = "保存钥匙二维码到相册"
            ) { saveQrToGallery() }
        }
        binding.qrShareFrame.setOnClickListener {
            val bmp = currentBitmap ?: return@setOnClickListener
            UiHelpers.hapticTap(it)
            QrUtils.showFullscreenQr(
                activity = this,
                bitmap = bmp,
                title = keyName,
                subtitle = "${role.displayName()} · Slot $slotId · 请保持 20–30cm 扫码"
            )
        }
        binding.btnSendReverseQr.setOnClickListener {
            UiHelpers.hapticTap(it)
            if (currentToken.isBlank()) return@setOnClickListener
            SensitiveAuthHelper.requireAuth(
                activity = this,
                reason = "通过局域网直传钥匙"
            ) {
                startActivity(
                    Intent(this, ReverseQrScanActivity::class.java).apply {
                        putExtra("share_token", currentToken)
                    }
                )
            }
        }
        binding.btnSendBleShare.setOnClickListener {
            UiHelpers.hapticTap(it)
            SensitiveAuthHelper.requireAuth(
                activity = this,
                reason = "通过蓝牙近场发送钥匙"
            ) {
                if (bleShareTransport.hasAdvertisePermissions()) {
                    startBleShareSession()
                } else {
                    val perms = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                        arrayOf(Manifest.permission.BLUETOOTH_ADVERTISE, Manifest.permission.BLUETOOTH_CONNECT)
                    } else {
                        arrayOf(Manifest.permission.ACCESS_FINE_LOCATION)
                    }
                    bleAdvPermLauncher.launch(perms)
                }
            }
        }

        binding.rowRescueToggle.setOnClickListener {
            UiHelpers.hapticTap(it)
            rescueExpanded = !rescueExpanded
            binding.groupRescueContent.visibility = if (rescueExpanded) View.VISIBLE else View.GONE
            binding.tvRescueToggleState.text = if (rescueExpanded) "收起" else "展开"
            if (!rescueExpanded) {
                rescueKeyRevealed = false
                updateRescueKeyUi()
            }
        }
        binding.btnToggleRescueKey.setOnClickListener {
            UiHelpers.hapticTap(it)
            if (rescueKeyRevealed) {
                rescueKeyRevealed = false
                updateRescueKeyUi()
            } else {
                SensitiveAuthHelper.requireAuth(
                    activity = this,
                    reason = "查看 Base64 原始密钥"
                ) {
                    rescueKeyRevealed = true
                    updateRescueKeyUi()
                }
            }
        }
        binding.btnCopyRescueKey.setOnClickListener {
            UiHelpers.hapticTap(it)
            SensitiveAuthHelper.requireAuth(
                activity = this,
                reason = "复制 Base64 原始密钥"
            ) {
                ClipboardSecurityHelper.copySensitive(this, "MJGate Key Base64", keyB64)
                UiHelpers.showFeedback(this, "已复制 Base64 密钥（敏感内容）", FeedbackKind.SUCCESS)
            }
        }
        binding.btnCopyRescueDeviceId.setOnClickListener {
            UiHelpers.hapticTap(it)
            ClipboardSecurityHelper.copySensitive(this, "MJGate Device ID", deviceId)
            UiHelpers.showFeedback(this, "已复制设备 ID", FeedbackKind.SUCCESS)
        }

        rebuildToken()
    }

    override fun onDestroy() {
        stopBtShareSessions()
        bleDialog?.dismiss()
        bleDialog = null
        super.onDestroy()
    }

    private fun stopBtShareSessions() {
        bleSenderSession?.stop()
        bleSenderSession = null
        classicSenderSession?.stop()
        classicSenderSession = null
    }

    private fun startBleShareSession() {
        if (currentToken.isBlank()) return
        stopBtShareSessions()

        val statusView = TextView(this).apply {
            text = "正在启动蓝牙通道..."
            setTextColor(ContextCompat.getColor(context, R.color.mj_text_secondary))
            textSize = 13f
            gravity = Gravity.CENTER
        }
        val pinView = TextView(this).apply {
            text = "—— ——"
            setTextColor(ContextCompat.getColor(context, R.color.mj_white))
            textSize = 36f
            typeface = android.graphics.Typeface.MONOSPACE
            letterSpacing = 0.14f
            gravity = Gravity.CENTER
            setPadding(0, UiHelpers.dp(context, 14), 0, UiHelpers.dp(context, 12))
        }
        val noteView = TextView(this).apply {
            text = "支持 BLE 与经典蓝牙双模（老车机可先在系统蓝牙配对）\n关闭即销毁，输错 5 次自动终止"
            setTextColor(ContextCompat.getColor(context, R.color.mj_text_muted))
            textSize = 12f
            gravity = Gravity.CENTER
            setLineSpacing(UiHelpers.dp(context, 3).toFloat(), 1f)
        }
        val body = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            setPadding(
                UiHelpers.dp(context, 24),
                UiHelpers.dp(context, 10),
                UiHelpers.dp(context, 24),
                UiHelpers.dp(context, 6)
            )
            addView(pinView)
            addView(statusView)
            addView(noteView)
        }

        val sharedPin = BleShareProtocol.generateSessionPin()
        val sharedAttempts = AtomicInteger(0)
        val onStatusUi: (String) -> Unit = { msg ->
            runOnUiThread {
                statusView.text = msg
                statusView.setTextColor(ContextCompat.getColor(this, R.color.mj_text_secondary))
            }
        }
        val onSuccessUi: () -> Unit = {
            runOnUiThread {
                stopBtShareSessions()
                UiHelpers.hapticConfirm(binding.btnSendBleShare)
                statusView.text = "✓ 已安全发送至车机"
                statusView.setTextColor(ContextCompat.getColor(this, R.color.mj_dot_online))
                pinView.text = "完成"
                UiHelpers.showFeedback(this, "车机已安全接收钥匙", FeedbackKind.SUCCESS)
            }
        }
        val onErrorUi: (String) -> Unit = { errMsg ->
            runOnUiThread {
                UiHelpers.hapticReject(binding.btnSendBleShare)
                statusView.text = errMsg
                statusView.setTextColor(ContextCompat.getColor(this, R.color.mj_danger_coral))
            }
        }

        val (bleSession, bleErr) = bleShareTransport.startSender(
            shareToken = currentToken,
            sharedPin = sharedPin,
            failedAttempts = sharedAttempts,
            onStatus = onStatusUi,
            onSuccess = onSuccessUi,
            onError = onErrorUi
        )
        val (classicSession, classicErr) = classicBtShareTransport.startSender(
            shareToken = currentToken,
            sharedPin = sharedPin,
            failedAttempts = sharedAttempts,
            onStatus = onStatusUi,
            onSuccess = onSuccessUi,
            onError = onErrorUi
        )

        if (bleSession == null && classicSession == null) {
            UiHelpers.hapticReject(binding.btnSendBleShare)
            val combined = listOfNotNull(classicErr, bleErr).distinct().joinToString("；")
            UiHelpers.showFeedback(this, combined.ifBlank { "无法启动蓝牙发送" }, FeedbackKind.ERROR)
            return
        }

        bleSenderSession = bleSession
        classicSenderSession = classicSession
        val readyLabel = when {
            bleSession != null && classicSession != null -> "BLE + 经典蓝牙已就绪 · 等待车机连接"
            classicSession != null -> "经典蓝牙已就绪（请先在系统蓝牙配对车机）"
            else -> "BLE 广播已就绪 · 等待车机连接"
        }
        statusView.text = readyLabel
        // Transient one-time pairing code shown strictly during active session only
        pinView.text = "${sharedPin.substring(0, 3)} ${sharedPin.substring(3)}"

        bleDialog?.dismiss()
        bleDialog = MaterialAlertDialogBuilder(this)
            .setTitle("蓝牙发送给车机")
            .setView(body)
            .setPositiveButton("关闭", null)
            .setOnDismissListener {
                stopBtShareSessions()
            }
            .show()
    }

    private fun rebuildToken() {
        val tok = ShareToken(
            v = 1,
            deviceId = deviceId,
            slotId = slotId,
            role = role,
            name = keyName,
            keyB64 = keyB64,
            ip = if (binding.swIncludeIp.isChecked) staticIp.ifBlank { null } else null,
            host = mdnsHost,
            apSsid = if (binding.swIncludeAp.isChecked) apSsid.ifBlank { null } else null,
            apPass = if (binding.swIncludeAp.isChecked) apPass.ifBlank { null } else null,
            displayName = displayName,
            ch1Label = ch1Label,
            ch2Label = ch2Label,
            ch1Icon = ch1Icon,
            ch2Icon = ch2Icon,
            ch1Style = ch1Style,
            ch2Style = ch2Style,
            ch1Mode = ch1Mode,
            ch2Mode = ch2Mode,
            ch1InchingMs = ch1InchingMs,
            ch2InchingMs = ch2InchingMs,
            remoteUrl = if (binding.swIncludeRemote.isChecked) remoteUrl.ifBlank { null } else null,
            remoteHeaderName = if (binding.swIncludeRemote.isChecked) remoteHeaderName.ifBlank { null } else null,
            remoteHeaderValue = if (binding.swIncludeRemote.isChecked) remoteHeaderValue.ifBlank { null } else null,
            cfAccessClientId = if (binding.swIncludeRemote.isChecked) cfAccessClientId.ifBlank { null } else null,
            cfAccessClientSecret = if (binding.swIncludeRemote.isChecked) cfAccessClientSecret.ifBlank { null } else null,
            gateLat = if (binding.swIncludeGeo.isChecked) gateLat else null,
            gateLng = if (binding.swIncludeGeo.isChecked) gateLng else null,
            geofenceRadiusM = if (binding.swIncludeGeo.isChecked) geofenceRadiusM else null,
            camLanUrl = if (binding.swIncludeCam.isChecked) camLanUrl.ifBlank { null } else null,
            camRemoteUrl = if (binding.swIncludeCam.isChecked) camRemoteUrl.ifBlank { null } else null,
            camStreamSd = if (binding.swIncludeCam.isChecked) camStreamSd.ifBlank { null } else null,
            camStreamHd = if (binding.swIncludeCam.isChecked) camStreamHd.ifBlank { null } else null,
            camHeaderName = if (binding.swIncludeCam.isChecked) {
                if (issuedViewerCamToken.isNotBlank()) com.mjgate.transport.CamProxyAdminClient.HEADER_CAM_TOKEN
                else camHeaderName.ifBlank { null }
            } else null,
            camHeaderValue = if (binding.swIncludeCam.isChecked) {
                if (issuedViewerCamToken.isNotBlank()) issuedViewerCamToken
                else camHeaderValue.ifBlank { null }
            } else null,
            camReuseGateAuth = if (binding.swIncludeCam.isChecked) {
                if (issuedViewerCamToken.isNotBlank()) false else camReuseGateAuth
            } else true,
            camBasicUser = if (binding.swIncludeCam.isChecked) camBasicUser.ifBlank { null } else null,
            camBasicPass = if (binding.swIncludeCam.isChecked) camBasicPass.ifBlank { null } else null,
            homeWifis = if (binding.swIncludeHomeWifi.isChecked && homeWifis.isNotEmpty()) homeWifis else null,
            updateUrl = updateUrl
        )
        currentToken = tok.encode()
        // Never expose raw key token plaintext on screen
        binding.tvTokenPreview.text = "离线分享口令已生成（明文已隐藏，请扫码或复制）"
        val bmp = QrUtils.encodeQrBitmap(currentToken, 1024)
        currentBitmap = bmp
        QrUtils.bindCrispQr(binding.ivShareQr, bmp)
        binding.tvQrTapHint.text = if (currentToken.length > QrUtils.LONG_TOKEN_THRESHOLD) {
            "内容较长，建议点击放大高亮或改用蓝牙/扫车机码直传"
        } else {
            "点击二维码可全屏高亮放大（便于 20–30cm 对焦）"
        }
    }

    private fun updateCamViewerMintUi() {
        val show = binding.swIncludeCam.isChecked
        binding.rowCamProxyViewerMint.visibility = if (show) View.VISIBLE else View.GONE
        if (!show) return
        binding.tvCamViewerTokenState.text = when {
            issuedViewerCamToken.isNotBlank() -> "● 已绑定独立 viewer 令牌（cra=false · X-Cam-Token）"
            camLanUrl.contains(":1986") && camReuseGateAuth -> "建议点「自动签发」独立 viewer 令牌（:1986）"
            !camReuseGateAuth && camHeaderValue.isNotBlank() -> "将复用当前配置的独立监控令牌（建议重新签发）"
            else -> "独立监控令牌：可选（:1986 代理需签发 viewer）"
        }
    }

    private fun mintViewerCamToken() {
        val app = application as com.mjgate.MJGateApp
        val adminToken = app.prefs.getLocalCamAdminToken(deviceId)
        val lanUrl = if (camLanUrl.isNotBlank()) {
            com.mjgate.transport.CamProxyAdminClient.replacePortWith1986(camLanUrl)
        } else {
            com.mjgate.transport.CamProxyAdminClient.replacePortWith1986("")
        }
        if (adminToken.isBlank()) {
            UiHelpers.showFeedback(
                this,
                "请先在「门控摄像头 → MJCamProxy (:1986)」填写本机 Admin 令牌",
                com.mjgate.util.FeedbackKind.WARN
            )
            return
        }
        binding.btnMintCamViewer.isEnabled = false
        lifecycleScope.launch {
            try {
                val issued = com.mjgate.transport.CamProxyAdminClient(this@KeyShareQrActivity).issueToken(
                    lanBaseUrl = lanUrl,
                    adminToken = adminToken,
                    name = keyName,
                    role = "viewer",
                    slotHint = slotId
                )
                issuedViewerCamToken = issued.token
                updateCamViewerMintUi()
                rebuildToken()
                UiHelpers.hapticConfirm(binding.btnMintCamViewer)
                UiHelpers.showFeedback(
                    this@KeyShareQrActivity,
                    "已签发并写入独立 viewer 监控令牌",
                    com.mjgate.util.FeedbackKind.SUCCESS
                )
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Exception) {
                UiHelpers.hapticReject(binding.btnMintCamViewer)
                UiHelpers.showFeedback(
                    this@KeyShareQrActivity,
                    "签发失败（需家庭内网直连 :1986）：${e.message}",
                    com.mjgate.util.FeedbackKind.ERROR
                )
            } finally {
                binding.btnMintCamViewer.isEnabled = true
            }
        }
    }

    private fun updateRescueKeyUi() {
        binding.tvRescueKeyB64.text = if (rescueKeyRevealed) keyB64 else "••••••••••••••••••••••••"
        binding.btnToggleRescueKey.text = if (rescueKeyRevealed) "隐藏密钥" else "显示密钥"
    }

    private fun saveQrToGallery() {
        val bmp = currentBitmap ?: return
        try {
            val fileName = "MJGate_Slot${slotId}_${System.currentTimeMillis()}.png"
            val values = ContentValues().apply {
                put(MediaStore.Images.Media.DISPLAY_NAME, fileName)
                put(MediaStore.Images.Media.MIME_TYPE, "image/png")
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    put(MediaStore.Images.Media.RELATIVE_PATH, Environment.DIRECTORY_PICTURES + "/MJGate")
                }
            }
            val uri = contentResolver.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, values)
                ?: throw IllegalStateException("无法创建图片文件")
            contentResolver.openOutputStream(uri)?.use { out ->
                bmp.compress(Bitmap.CompressFormat.PNG, 100, out)
            }
            UiHelpers.toast(this, "已保存二维码至相册")
        } catch (e: Exception) {
            UiHelpers.toast(this, "保存失败：${e.message}")
        }
    }

    companion object {
        const val EXTRA_IS_OWN_KEY = "is_own_key"

        fun createIntent(
            context: Context,
            profile: GateDeviceProfile,
            slotId: Int,
            role: KeyRole,
            keyName: String,
            keyB64: String,
            updateUrl: String?,
            isOwnKey: Boolean
        ): Intent = Intent(context, KeyShareQrActivity::class.java).apply {
            putExtra(EXTRA_IS_OWN_KEY, isOwnKey)
            putExtra("device_id", profile.deviceId)
            putExtra("slot_id", slotId)
            putExtra("role", role.wireName())
            putExtra("name", keyName)
            putExtra("key_b64", keyB64)
            putExtra("static_ip", profile.staticIp)
            putExtra("mdns_host", profile.mdnsHost)
            putExtra("ap_ssid", profile.apSsid)
            putExtra("ap_pass", profile.apPass)
            putExtra("display_name", profile.displayName)
            putExtra("ch1_label", profile.ch1Label)
            putExtra("ch2_label", profile.ch2Label)
            putExtra("ch1_icon", profile.ch1Icon)
            putExtra("ch2_icon", profile.ch2Icon)
            putExtra("ch1_style", profile.ch1Style.wireCode)
            putExtra("ch2_style", profile.ch2Style.wireCode)
            putExtra("ch1_mode", profile.ch1Mode.wireName)
            putExtra("ch2_mode", profile.ch2Mode.wireName)
            putExtra("ch1_inching_ms", profile.ch1InchingMs)
            putExtra("ch2_inching_ms", profile.ch2InchingMs)
            putExtra("remote_url", profile.remoteUrl)
            putExtra("remote_header_name", profile.remoteHeaderName)
            putExtra("remote_header_value", profile.remoteHeaderValue)
            putExtra("cf_access_id", profile.cfAccessClientId)
            putExtra("cf_access_secret", profile.cfAccessClientSecret)
            if (profile.hasGateLocation()) {
                putExtra("gate_lat", profile.gateLat!!)
                putExtra("gate_lng", profile.gateLng!!)
                putExtra("geofence_radius_m", profile.geofenceRadiusM)
            }
            putExtra("cam_lan_url", profile.camLanUrl)
            putExtra("cam_remote_url", profile.camRemoteUrl)
            putExtra("cam_stream_sd", profile.camStreamSd)
            putExtra("cam_stream_hd", profile.camStreamHd)
            putExtra("cam_header_name", profile.camHeaderName)
            putExtra("cam_header_value", profile.camHeaderValue)
            putExtra("cam_reuse_gate_auth", profile.camReuseGateAuth)
            putExtra("cam_basic_user", profile.camBasicUser)
            putExtra("cam_basic_pass", profile.camBasicPass)
            if (profile.homeWifis.isNotEmpty()) {
                val hwArr = org.json.JSONArray()
                for (hw in profile.homeWifis) hwArr.put(hw.toCompactWire())
                putExtra("home_wifis_json", hwArr.toString())
            }
            if (!updateUrl.isNullOrBlank()) {
                putExtra("update_url", updateUrl)
            }
        }
    }
}
