package com.mjgate.ui

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.graphics.Typeface
import android.net.Uri
import android.os.Bundle
import android.provider.Settings
import android.view.Gravity
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.lifecycle.lifecycleScope
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.mjgate.MJGateApp
import com.mjgate.R
import com.mjgate.databinding.ActivityDiagnosticsBinding
import com.mjgate.model.GateApiException
import com.mjgate.transport.BleGattTransport
import com.mjgate.transport.GeoZone
import com.mjgate.transport.LogShareBleTransport
import com.mjgate.transport.LogShareLanServer
import com.mjgate.transport.TlsCompat
import com.mjgate.transport.WifiSsidStatusHelper
import com.mjgate.util.AppEventLog
import com.mjgate.util.FeedbackKind
import com.mjgate.util.QrUtils
import com.mjgate.util.UiHelpers
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

class DiagnosticsActivity : AppCompatActivity() {
    private lateinit var binding: ActivityDiagnosticsBinding
    private val app by lazy { application as MJGateApp }

    private var gpsWarmJob: Job? = null
    private var logLanServer: LogShareLanServer? = null
    private var bleLogReceiver: LogShareBleTransport.ReceiverSession? = null
    private var pendingSaveLogText: String? = null
    private val bleLogTransport by lazy { LogShareBleTransport(this) }

    private val saveLogTxtLauncher = registerForActivityResult(
        ActivityResultContracts.CreateDocument("text/plain")
    ) { uri ->
        val content = pendingSaveLogText
        pendingSaveLogText = null
        if (uri == null || content == null) return@registerForActivityResult
        lifecycleScope.launch(Dispatchers.IO) {
            try {
                contentResolver.openOutputStream(uri)?.use { out ->
                    out.write(content.toByteArray(Charsets.UTF_8))
                } ?: throw IllegalStateException("无法写入目标文件")
                withContext(Dispatchers.Main) {
                    UiHelpers.showFeedback(this@DiagnosticsActivity, "已保存 .txt 日志", FeedbackKind.SUCCESS)
                }
            } catch (e: Exception) {
                withContext(Dispatchers.Main) {
                    UiHelpers.showFeedback(this@DiagnosticsActivity, "保存失败：${e.message}", FeedbackKind.ERROR)
                }
            }
        }
    }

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
        binding.btnQrExportLog.setOnClickListener {
            UiHelpers.hapticTap(it)
            showQrLogExportDialog()
        }
        binding.btnBleTransferLog.setOnClickListener {
            UiHelpers.hapticTap(it)
            showBleLogTransferMenu()
        }
        binding.btnShareLogTxt.setOnClickListener {
            UiHelpers.hapticTap(it)
            showShareOrSaveLogDialog(AppEventLog.snapshotText())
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

    override fun onDestroy() {
        logLanServer?.close()
        logLanServer = null
        bleLogReceiver?.stop()
        bleLogReceiver = null
        super.onDestroy()
    }

    private fun shareLogText(text: String, title: String = "导出 MJGate 日志") {
        try {
            val send = Intent(Intent.ACTION_SEND).apply {
                type = "text/plain"
                putExtra(Intent.EXTRA_SUBJECT, "MJGate 运行日志")
                putExtra(Intent.EXTRA_TEXT, text)
            }
            startActivity(Intent.createChooser(send, title))
        } catch (e: Exception) {
            UiHelpers.showFeedback(this, "无法调起系统分享：${e.message}", FeedbackKind.ERROR)
        }
    }

    private fun saveLogTextAsFile(text: String) {
        val stamp = SimpleDateFormat("yyyyMMdd-HHmm", Locale.US).format(Date())
        pendingSaveLogText = text
        try {
            saveLogTxtLauncher.launch("mjgate-log-$stamp.txt")
        } catch (e: Exception) {
            pendingSaveLogText = null
            UiHelpers.showFeedback(this, "无法打开文件选择器：${e.message}", FeedbackKind.ERROR)
        }
    }

    private fun showShareOrSaveLogDialog(text: String) {
        val options = arrayOf("系统分享文本 (.txt)", "保存到本地文件 (.txt)")
        MaterialAlertDialogBuilder(this)
            .setTitle("导出脱敏日志")
            .setItems(options) { _, which ->
                if (which == 0) shareLogText(text) else saveLogTextAsFile(text)
            }
            .show()
    }

    private fun showQrLogExportDialog() {
        logLanServer?.close()
        val logText = AppEventLog.snapshotText()
        val server = try {
            LogShareLanServer.startNew(logText)
        } catch (e: Exception) {
            UiHelpers.showFeedback(this, "启动局域网日志服务失败：${e.message}", FeedbackKind.ERROR)
            return
        }
        logLanServer = server
        val ips = server.candidateIps
        if (ips.isEmpty()) {
            server.close()
            logLanServer = null
            UiHelpers.showFeedback(this, "当前未连 Wi-Fi 或热点，可改用「蓝牙传日志」或「分享 .txt」", FeedbackKind.WARN)
            return
        }
        var ipIdx = 0
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            setPadding(UiHelpers.dp(context, 20), UiHelpers.dp(context, 12), UiHelpers.dp(context, 20), UiHelpers.dp(context, 4))
        }
        val ivQr = ImageView(this).apply {
            val sz = UiHelpers.dp(context, 220)
            layoutParams = LinearLayout.LayoutParams(sz, sz)
        }
        val tvUrl = TextView(this).apply {
            textSize = 12f
            typeface = Typeface.MONOSPACE
            gravity = Gravity.CENTER
            setTextIsSelectable(true)
            setTextColor(ContextCompat.getColor(context, R.color.mj_text_primary))
            setPadding(0, UiHelpers.dp(context, 12), 0, 0)
        }
        val tvHint = TextView(this).apply {
            this.text = "手机/电脑连同一 Wi-Fi（或手机开热点连车机）后扫码浏览与下载 .txt；关闭弹窗即停止服务。"
            textSize = 12f
            gravity = Gravity.CENTER
            setTextColor(ContextCompat.getColor(context, R.color.mj_text_secondary))
            setPadding(0, UiHelpers.dp(context, 8), 0, 0)
        }
        fun renderCurrentIp() {
            val url = server.buildUrl(ips[ipIdx])
            tvUrl.text = if (ips.size > 1) "$url\n（当前网卡 ${ipIdx + 1}/${ips.size}）" else url
            val bmp = QrUtils.encodeQrBitmap(url, 840)
            QrUtils.bindCrispQr(ivQr, bmp)
        }
        renderCurrentIp()
        root.addView(ivQr)
        root.addView(tvUrl)
        root.addView(tvHint)

        val builder = MaterialAlertDialogBuilder(this)
            .setTitle("扫码导出运行日志")
            .setView(root)
            .setNegativeButton("关闭", null)
            .setOnDismissListener {
                server.close()
                if (logLanServer === server) logLanServer = null
            }
        if (ips.size > 1) {
            builder.setNeutralButton("切换网卡") { _, _ ->
                // Re-open keeps server alive until explicit close; simpler: update via click listener after show
            }
        }
        val dlg = builder.show()
        if (ips.size > 1) {
            dlg.getButton(android.content.DialogInterface.BUTTON_NEUTRAL)?.setOnClickListener {
                ipIdx = (ipIdx + 1) % ips.size
                renderCurrentIp()
            }
        }
    }

    private fun showBleLogTransferMenu() {
        val options = arrayOf(
            "发送本机日志（车机 → 手机）",
            "接收车机日志（手机展示 6 位码）"
        )
        MaterialAlertDialogBuilder(this)
            .setTitle("蓝牙传日志（GZIP + 6 位配对码）")
            .setItems(options) { _, which ->
                if (which == 0) startBleLogSendFlow() else startBleLogReceiveFlow()
            }
            .show()
    }

    private fun startBleLogReceiveFlow() {
        bleLogReceiver?.stop()
        val tvPin = TextView(this).apply {
            textSize = 32f
            typeface = Typeface.MONOSPACE
            gravity = Gravity.CENTER
            setTextColor(ContextCompat.getColor(context, R.color.mj_text_primary))
            setPadding(0, UiHelpers.dp(context, 10), 0, UiHelpers.dp(context, 6))
        }
        val tvStatus = TextView(this).apply {
            this.text = "正在启动蓝牙接收..."
            textSize = 13f
            gravity = Gravity.CENTER
            setTextColor(ContextCompat.getColor(context, R.color.mj_text_secondary))
        }
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            setPadding(UiHelpers.dp(context, 20), UiHelpers.dp(context, 12), UiHelpers.dp(context, 20), UiHelpers.dp(context, 8))
            addView(tvPin)
            addView(tvStatus)
        }
        val dlg = MaterialAlertDialogBuilder(this)
            .setTitle("等待车机发送日志")
            .setMessage("请在车机打开「硬件连接诊断 → 蓝牙传日志 → 发送本机日志」，选择本手机并输入下方 6 位一次性配对码。")
            .setView(root)
            .setNegativeButton("停止", null)
            .setOnDismissListener {
                bleLogReceiver?.stop()
                bleLogReceiver = null
            }
            .show()

        val (session, err) = bleLogTransport.startReceiverSession(
            onStatus = { msg -> runOnUiThread { tvStatus.text = msg } },
            onLogReceived = { text ->
                runOnUiThread {
                    if (dlg.isShowing) dlg.dismiss()
                    showReceivedLogDialog(text)
                }
            },
            onError = { msg ->
                runOnUiThread {
                    tvStatus.text = msg
                    tvStatus.setTextColor(ContextCompat.getColor(this@DiagnosticsActivity, R.color.mj_danger_coral))
                }
            }
        )
        if (session == null) {
            dlg.dismiss()
            UiHelpers.showFeedback(this, err ?: "无法开启蓝牙接收", FeedbackKind.ERROR)
            return
        }
        bleLogReceiver = session
        tvPin.text = session.sessionPin
    }

    private fun showReceivedLogDialog(text: String) {
        val tv = TextView(this).apply {
            this.text = text
            typeface = Typeface.MONOSPACE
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
        val scroll = ScrollView(this).apply { addView(tv) }
        MaterialAlertDialogBuilder(this)
            .setTitle("已收到车机日志（${text.length} 字符）")
            .setView(scroll)
            .setPositiveButton("复制全部") { _, _ ->
                val cm = getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
                cm?.setPrimaryClip(ClipData.newPlainText("MJGate Car Log", text))
                UiHelpers.showFeedback(this, "已复制车机日志", FeedbackKind.SUCCESS)
            }
            .setNeutralButton("分享/保存") { _, _ -> showShareOrSaveLogDialog(text) }
            .setNegativeButton("关闭", null)
            .show()
    }

    private fun startBleLogSendFlow() {
        bleLogTransport.canSend()?.let { err ->
            UiHelpers.showFeedback(this, err, FeedbackKind.ERROR)
            return
        }
        UiHelpers.showFeedback(this, "正在扫描附近的接收手机...", FeedbackKind.INFO)
        lifecycleScope.launch {
            try {
                val receivers = bleLogTransport.scanForReceivers(7000L, bleGattForPause = app.router.ble)
                if (receivers.isEmpty()) {
                    UiHelpers.showFeedback(
                        this@DiagnosticsActivity,
                        "未扫描到接收手机（可点「查看」看 LOGTX 确认广播包），请保持手机亮屏停留在该弹窗或改用扫码导出",
                        FeedbackKind.WARN
                    )
                    return@launch
                }
                val labels = receivers.map { "${it.label} (${it.rssi} dBm)" }.toTypedArray()
                MaterialAlertDialogBuilder(this@DiagnosticsActivity)
                    .setTitle("选择接收手机")
                    .setItems(labels) { _, idx ->
                        val target = receivers[idx]
                        UiHelpers.showTextInputDialog(
                            context = this@DiagnosticsActivity,
                            title = "输入 6 位一次性配对码",
                            initial = "",
                            hint = "查看接收手机屏幕上的 6 位数字"
                        ) { pin ->
                            if (pin.trim().length != 6) {
                                UiHelpers.showFeedback(this@DiagnosticsActivity, "请输入 6 位数字配对码", FeedbackKind.WARN)
                                return@showTextInputDialog
                            }
                            pushLogOverBle(target.device, pin.trim())
                        }
                    }
                    .show()
            } catch (e: CancellationException) {
                throw e
            } catch (e: GateApiException) {
                if (e.code == "ERR_BLE_SCAN") {
                    showBleScanStuckDialog(e.message ?: "系统蓝牙扫描器暂不可用")
                } else {
                    UiHelpers.showFeedback(this@DiagnosticsActivity, "扫描失败：${e.message}", FeedbackKind.ERROR)
                }
            } catch (e: Exception) {
                UiHelpers.showFeedback(this@DiagnosticsActivity, "扫描失败：${e.message}", FeedbackKind.ERROR)
            }
        }
    }

    private fun showBleScanStuckDialog(detail: String) {
        val builder = MaterialAlertDialogBuilder(this)
            .setTitle("蓝牙扫描暂不可用")
            .setMessage("$detail\n\nAndroid 6.0.1 老栈在频繁扫描后偶尔会占满系统蓝牙注册槽位，重启一次系统蓝牙即可恢复，也可直接改用「扫码导出」。")
            .setNegativeButton("关闭", null)
            .setNeutralButton("改用扫码导出") { _, _ -> showQrLogExportDialog() }
        if (android.os.Build.VERSION.SDK_INT < android.os.Build.VERSION_CODES.TIRAMISU) {
            builder.setPositiveButton("重启系统蓝牙") { _, _ -> restartBluetoothForRecovery() }
        } else {
            builder.setPositiveButton("打开蓝牙设置") { _, _ ->
                try {
                    startActivity(Intent(Settings.ACTION_BLUETOOTH_SETTINGS))
                } catch (_: Exception) {
                }
            }
        }
        builder.show()
    }

    @Suppress("DEPRECATION")
    private fun restartBluetoothForRecovery() {
        val bm = getSystemService(Context.BLUETOOTH_SERVICE) as? android.bluetooth.BluetoothManager
        val adapter = bm?.adapter ?: android.bluetooth.BluetoothAdapter.getDefaultAdapter()
        if (adapter == null) {
            UiHelpers.showFeedback(this, "未找到蓝牙适配器", FeedbackKind.ERROR)
            return
        }
        com.mjgate.transport.BleScanFallbackPolicy.reset()
        UiHelpers.showFeedback(this, "正在重启系统蓝牙，约 3 秒后可重试扫描...", FeedbackKind.INFO)
        lifecycleScope.launch(Dispatchers.IO) {
            try {
                adapter.disable()
                kotlinx.coroutines.delay(1500L)
                adapter.enable()
                kotlinx.coroutines.delay(1500L)
                withContext(Dispatchers.Main) {
                    UiHelpers.showFeedback(this@DiagnosticsActivity, "已重新开启蓝牙，请重试「蓝牙传日志」", FeedbackKind.SUCCESS)
                }
            } catch (e: SecurityException) {
                withContext(Dispatchers.Main) {
                    UiHelpers.showFeedback(this@DiagnosticsActivity, "缺少蓝牙控制权限，请手动开关系统蓝牙", FeedbackKind.WARN)
                }
            }
        }
    }

    private fun pushLogOverBle(device: android.bluetooth.BluetoothDevice, pin: String) {
        val text = AppEventLog.snapshotText()
        val tv = TextView(this).apply {
            this.text = "正在准备推送..."
            setTextColor(ContextCompat.getColor(context, R.color.mj_text_primary))
            textSize = 13f
            setPadding(UiHelpers.dp(context, 22), UiHelpers.dp(context, 14), UiHelpers.dp(context, 22), UiHelpers.dp(context, 8))
        }
        val dlg = MaterialAlertDialogBuilder(this)
            .setTitle("蓝牙发送日志")
            .setView(tv)
            .setCancelable(false)
            .show()
        lifecycleScope.launch {
            try {
                val chars = bleLogTransport.pushLog(
                    device = device,
                    pin = pin,
                    logText = text,
                    bleGattForPause = app.router.ble,
                    onProgress = { msg -> runOnUiThread { tv.text = msg } }
                )
                dlg.dismiss()
                UiHelpers.showFeedback(this@DiagnosticsActivity, "已发送日志至手机（$chars 字符）", FeedbackKind.SUCCESS)
            } catch (e: CancellationException) {
                dlg.dismiss()
                throw e
            } catch (e: Exception) {
                dlg.dismiss()
                UiHelpers.showFeedback(this@DiagnosticsActivity, "发送失败：${e.message}", FeedbackKind.ERROR)
            }
        }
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
