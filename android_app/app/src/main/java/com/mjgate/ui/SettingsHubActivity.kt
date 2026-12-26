package com.mjgate.ui

import android.content.DialogInterface
import android.content.Intent
import android.os.Bundle
import android.view.View
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.TextView
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.lifecycle.lifecycleScope
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.mjgate.BuildConfig
import com.mjgate.MJGateApp
import com.mjgate.R
import com.mjgate.data.AppPreferences
import com.mjgate.databinding.ActivitySettingsHubBinding
import com.mjgate.model.GateDeviceProfile
import com.mjgate.model.KeyRole
import com.mjgate.model.TransportMode
import com.mjgate.service.CarKeepAliveJobService
import com.mjgate.service.FytKeepAliveController
import com.mjgate.service.ProximityService
import com.mjgate.transport.GeoMath
import com.mjgate.update.AppReleaseInfo
import com.mjgate.update.AppUpdateManager
import com.mjgate.update.AppUpdateParser
import com.mjgate.util.AppEventLog
import com.mjgate.util.BackupUiHelper
import com.mjgate.util.FeedbackKind
import java.io.File
import com.mjgate.util.SensitiveAuthHelper
import com.mjgate.util.SyncBannerController
import com.mjgate.util.UiHelpers
import com.mjgate.widget.GateWidgetProvider
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch

class SettingsHubActivity : AppCompatActivity() {
    private lateinit var binding: ActivitySettingsHubBinding
    private lateinit var syncBanner: SyncBannerController
    private val app by lazy { application as MJGateApp }
    private var syncJob: Job? = null
    private var suppressCarSwitch = false
    private var suppressAppLockSwitch = false
    private var pendingExportPassword: String? = null
    private var pendingInstallApk: File? = null
    private val updateManager by lazy { AppUpdateManager(this) }

    private val exportBackupLauncher = registerForActivityResult(
        ActivityResultContracts.CreateDocument("application/octet-stream")
    ) { uri ->
        val pw = pendingExportPassword
        pendingExportPassword = null
        if (uri == null || pw.isNullOrEmpty()) return@registerForActivityResult
        BackupUiHelper.writeEncryptedBackup(this, app, uri, pw)
    }

    private val importBackupLauncher = registerForActivityResult(
        ActivityResultContracts.OpenDocument()
    ) { uri ->
        if (uri == null) return@registerForActivityResult
        BackupUiHelper.promptRestorePasswordAndApply(this, app, uri) { count ->
            GateWidgetProvider.refreshAll(this)
            ProximityService.refreshIfActive(this)
            refreshSummary()
            syncLiveStatus(fromPull = false)
            UiHelpers.showFeedback(this, "已恢复 $count 台门控设备", FeedbackKind.SUCCESS)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivitySettingsHubBinding.inflate(layoutInflater)
        setContentView(binding.root)
        UiHelpers.applySystemBarInsets(this, binding.root)

        binding.btnBack.setOnClickListener { finish() }

        syncBanner = SyncBannerController(binding.syncBannerInclude.root) {
            syncLiveStatus(fromPull = true)
        }
        UiHelpers.styleSwipeRefresh(binding.swipeSettings) {
            UiHelpers.hapticTap(binding.swipeSettings)
            syncLiveStatus(fromPull = true)
        }

        binding.cardHubDeviceHeader.setOnClickListener {
            val dev = app.repo.getActiveDevice() ?: return@setOnClickListener
            UiHelpers.showTextInputDialog(this, "重命名设备卡片", dev.displayName) { newName ->
                if (newName.isNotBlank()) {
                    val latest = app.repo.getActiveDevice() ?: dev
                    app.repo.upsertDevice(latest.copy(displayName = newName))
                    GateWidgetProvider.refreshAll(this)
                    ProximityService.refreshIfActive(this)
                    binding.tvHubDeviceName.text = newName
                    UiHelpers.hapticConfirm(binding.cardHubDeviceHeader)
                    UiHelpers.showFeedback(this, "已重命名：$newName", FeedbackKind.SUCCESS)
                }
            }
        }
        binding.rowShareOwnKey.setOnClickListener {
            UiHelpers.hapticTap(it)
            val dev = app.repo.getActiveDevice() ?: return@setOnClickListener
            SensitiveAuthHelper.requireAuth(
                activity = this,
                reason = "分享本机钥匙（MJG1:）"
            ) {
                val updUrl = app.prefs.appUpdateUrl.takeUnless {
                    it.equals(AppPreferences.DEFAULT_UPDATE_URL, ignoreCase = true)
                }
                startActivity(
                    KeyShareQrActivity.createIntent(
                        context = this,
                        profile = dev,
                        slotId = dev.slotId,
                        role = dev.role,
                        keyName = dev.keyLabel,
                        keyB64 = dev.keyB64,
                        updateUrl = updUrl,
                        isOwnKey = true
                    )
                )
            }
        }
        binding.rowRelay.setOnClickListener { startActivity(Intent(this, RelayConfigActivity::class.java)) }
        binding.rowKeys.setOnClickListener { startActivity(Intent(this, KeyManagementActivity::class.java)) }
        binding.rowNetwork.setOnClickListener { startActivity(Intent(this, NetworkHaConfigActivity::class.java)) }
        binding.rowOta.setOnClickListener { startActivity(Intent(this, OtaCenterActivity::class.java)) }
        binding.rowAudit.setOnClickListener { startActivity(Intent(this, AuditSecurityActivity::class.java)) }
        binding.rowSecurity.setOnClickListener {
            startActivity(Intent(this, AuditSecurityActivity::class.java).putExtra("scroll_security", true))
        }

        binding.rowButtonStyle.setOnClickListener { showButtonStylePicker() }
        binding.rowGateLocation.setOnClickListener {
            startActivity(Intent(this, GateMapPickerActivity::class.java))
        }
        binding.rowCameraConfig.setOnClickListener {
            startActivity(Intent(this, CameraConfigActivity::class.java))
        }
        binding.swCarMode.setOnCheckedChangeListener { _, checked ->
            if (suppressCarSwitch) return@setOnCheckedChangeListener
            app.prefs.carModeEnabled = checked
            FytKeepAliveController.sync(this, app.prefs)
            app.router.ble.setWarmReuseEnabled(checked && app.prefs.carBleWarmReuse)
            if (checked && app.prefs.floatingOverlayMode != AppPreferences.OVERLAY_OFF) {
                CarKeepAliveJobService.schedule(this)
            } else {
                CarKeepAliveJobService.cancel(this)
                ProximityService.cancelWatchdogAlarm(this)
            }
            ProximityService.refreshIfActive(this)
            UiHelpers.hapticConfirm(binding.swCarMode)
            val target = if (checked) CarDashboardActivity::class.java else MainActivity::class.java
            startActivity(
                Intent(this, target)
                    .addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK)
            )
            finish()
        }
        binding.rowQuickAccess.setOnClickListener { startActivity(Intent(this, QuickAccessActivity::class.java)) }
        binding.rowDiagnostics.setOnClickListener { startActivity(Intent(this, DiagnosticsActivity::class.java)) }
        binding.rowAddDevice.setOnClickListener { startActivity(Intent(this, OnboardingActivity::class.java)) }
        binding.rowBackupRestore.setOnClickListener { showBackupRestoreDialog() }
        binding.rowAppUpdate.setOnClickListener { showAppUpdateDialog() }
        binding.rowRemoveCurrentDevice.setOnClickListener {
            SensitiveAuthHelper.requireAuth(
                activity = this,
                reason = "移除当前设备钥匙"
            ) { confirmRemoveCurrentDevice() }
        }

        binding.swConfirmTrigger.setOnCheckedChangeListener { _, checked ->
            app.prefs.confirmBeforeTrigger = checked
        }
        binding.swAppLock.setOnCheckedChangeListener { _, checked ->
            if (suppressAppLockSwitch) return@setOnCheckedChangeListener
            if (checked) {
                if (!SensitiveAuthHelper.isDeviceProtected(this)) {
                    MaterialAlertDialogBuilder(this)
                        .setTitle("建议先设置系统锁屏")
                        .setMessage("当前设备未设置生物识别或系统锁屏密码，应用锁在无锁屏设备上仅会弹出风险确认提示。仍要开启吗？")
                        .setNegativeButton("取消") { _, _ ->
                            suppressAppLockSwitch = true
                            binding.swAppLock.isChecked = false
                            suppressAppLockSwitch = false
                        }
                        .setPositiveButton("仍要开启") { _, _ ->
                            app.prefs.appLockEnabled = true
                            app.authPolicy.unlockApp(android.os.SystemClock.elapsedRealtime())
                            UiHelpers.showFeedback(this, "已开启应用锁（仅锁 App 页面，不影响悬浮球）", FeedbackKind.SUCCESS)
                        }
                        .setOnCancelListener {
                            suppressAppLockSwitch = true
                            binding.swAppLock.isChecked = false
                            suppressAppLockSwitch = false
                        }
                        .show()
                } else {
                    app.prefs.appLockEnabled = true
                    app.authPolicy.unlockApp(android.os.SystemClock.elapsedRealtime())
                    UiHelpers.hapticConfirm(binding.swAppLock)
                    UiHelpers.showFeedback(this, "已开启应用锁（回到后台自动锁定）", FeedbackKind.SUCCESS)
                }
            } else {
                SensitiveAuthHelper.requireAuth(
                    activity = this,
                    reason = "关闭应用锁",
                    onDenied = {
                        suppressAppLockSwitch = true
                        binding.swAppLock.isChecked = true
                        suppressAppLockSwitch = false
                    },
                    onSuccess = {
                        app.prefs.appLockEnabled = false
                        app.authPolicy.unlockApp(android.os.SystemClock.elapsedRealtime())
                        UiHelpers.hapticConfirm(binding.swAppLock)
                        UiHelpers.showFeedback(this, "已关闭应用锁", FeedbackKind.INFO)
                    }
                )
            }
        }
    }

    override fun onResume() {
        super.onResume()
        refreshSummary()
        syncLiveStatus(fromPull = false)
        // If user just returned from granting "Install unknown apps", prompt pending APK install
        val apk = pendingInstallApk
        if (apk != null && apk.exists() && !updateManager.needsInstallPermission()) {
            pendingInstallApk = null
            try {
                updateManager.launchInstaller(this, apk)
            } catch (e: Exception) {
                UiHelpers.showFeedback(this, "拉起安装器失败：${e.message}", FeedbackKind.ERROR)
            }
        }
    }

    private fun syncLiveStatus(fromPull: Boolean) {
        val dev = app.repo.getActiveDevice() ?: run {
            if (fromPull) binding.swipeSettings.isRefreshing = false
            return
        }
        syncJob?.cancel()
        syncBanner.showLoading("正在同步门控状态...")
        if (fromPull) app.router.invalidateProbes(dev.id)
        syncJob = lifecycleScope.launch {
            try {
                val res = app.router.executeCommand(dev, "status", allowSoftAp = false)
                val st = app.router.parseStatus(res.json)
                if (st.fw.isNotBlank()) {
                    app.repo.updateCachedFwVersion(dev.id, st.fw)
                }
                refreshSummary()
                syncBanner.showSynced(res.link.shortCode, res.latencyMs)
                if (fromPull) {
                    UiHelpers.hapticConfirm(binding.swipeSettings)
                    UiHelpers.showFeedback(
                        this@SettingsHubActivity,
                        "已同步最新状态 · ${res.link.shortCode} ${res.latencyMs}ms",
                        FeedbackKind.SUCCESS
                    )
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                syncBanner.showCachedError(e.message ?: "未连接")
                if (fromPull) {
                    UiHelpers.hapticReject(binding.swipeSettings)
                    UiHelpers.showFeedback(
                        this@SettingsHubActivity,
                        "同步失败：${e.message ?: "无法连接门控"}",
                        FeedbackKind.ERROR
                    )
                }
            } finally {
                if (fromPull) binding.swipeSettings.isRefreshing = false
            }
        }
    }

    private fun refreshSummary() {
        val dev = app.repo.getActiveDevice()
        if (dev == null) {
            finish()
            return
        }
        binding.tvHubDeviceName.text = dev.displayName
        binding.tvHubRolePill.text = "${dev.role.displayName()} · Slot ${dev.slotId}"
        val ipLabel = dev.staticIp.ifBlank { dev.mdnsHost }
        val mode = app.prefs.transportMode
        val modeLabel = if (mode == TransportMode.AUTO) {
            app.repo.getLastLinkLabel().ifBlank { "自动" }
        } else {
            "已锁定 ${mode.shortLabel}"
        }
        binding.tvHubMeta.text = "$modeLabel · $ipLabel · ${dev.deviceId}"

        // RBAC UI Rule: Strictly hide ALL admin sections for USER role
        binding.groupAdminSection.visibility = if (dev.role == KeyRole.ADMIN) View.VISIBLE else View.GONE

        binding.tvRowRelayVal.text = "${dev.ch1Mode.title} / ${dev.ch2Mode.title}"
        binding.tvRowNetVal.text = if (dev.staticIp.isNotBlank()) dev.staticIp else "自动发现"
        binding.tvRowOtaVal.text = if (dev.lastFwVersion.isNotBlank()) "v${dev.lastFwVersion}" else "查看版本"
        binding.tvRowButtonStyleVal.text = "${dev.ch1Label} / ${dev.ch2Label}"
        binding.tvRowGeoVal.text = formatGeoRowSummary(dev)
        binding.tvRowCamVal.text = when {
            !dev.hasCameraConfig() -> "未配置"
            app.prefs.cameraPreviewEnabled -> "已开启"
            else -> "已配置 · 默认关"
        }
        suppressCarSwitch = true
        binding.swCarMode.isChecked = app.prefs.carModeEnabled
        suppressCarSwitch = false
        binding.tvRowProxVal.text = when (app.prefs.floatingOverlayMode) {
            AppPreferences.OVERLAY_ALWAYS -> "始终显示"
            AppPreferences.OVERLAY_PROXIMITY -> "靠近浮现"
            else -> "已关闭"
        }
        binding.tvRowDeviceCount.text = "共 ${app.repo.getDevices().size} 台"
        binding.tvRowBackupVal.text = "共 ${app.repo.getDevices().size} 台"
        binding.tvRowAppUpdateVal.text = "v${BuildConfig.VERSION_NAME}"

        binding.swConfirmTrigger.isChecked = app.prefs.confirmBeforeTrigger
        suppressAppLockSwitch = true
        binding.swAppLock.isChecked = app.prefs.appLockEnabled
        suppressAppLockSwitch = false
    }

    private fun formatGeoRowSummary(dev: GateDeviceProfile): String {
        if (!dev.hasGateLocation()) return "未设置"
        val check = app.router.getLastGeoCheck(dev)
        return if (check.distanceMeters != null) {
            "距 ${GeoMath.formatDistance(check.distanceMeters)} / ${dev.geofenceRadiusM}m"
        } else {
            "已设 · ${dev.geofenceRadiusM}m"
        }
    }

    private fun showButtonStylePicker() {
        val dev = app.repo.getActiveDevice() ?: return
        val opts = arrayOf(
            "CH1：${dev.ch1Label}",
            "CH2：${dev.ch2Label}"
        )
        MaterialAlertDialogBuilder(this)
            .setTitle("自定义本机按钮名称与图标")
            .setItems(opts) { _, which ->
                val ch = which + 1
                val curName = if (ch == 1) dev.ch1Label else dev.ch2Label
                val curIcon = if (ch == 1) dev.ch1Icon else dev.ch2Icon
                val curStyle = if (ch == 1) dev.ch1Style else dev.ch2Style
                UiHelpers.showChannelStyleDialog(
                    context = this,
                    title = "编辑 CH$ch 按钮",
                    initialName = curName,
                    initialIconId = curIcon,
                    defaultChannel = ch,
                    initialStyle = curStyle
                ) { newName, newIcon, newStyle ->
                    val latest = app.repo.getActiveDevice() ?: dev
                    val updated = if (ch == 1) {
                        latest.copy(ch1Label = newName, ch1Icon = newIcon, ch1Style = newStyle)
                    } else {
                        latest.copy(ch2Label = newName, ch2Icon = newIcon, ch2Style = newStyle)
                    }
                    app.repo.upsertDevice(updated)
                    GateWidgetProvider.refreshAll(this)
                    ProximityService.refreshIfActive(this)
                    refreshSummary()
                    UiHelpers.hapticConfirm(binding.rowButtonStyle)
                    UiHelpers.showFeedback(this, "已更新本机按钮样式", FeedbackKind.SUCCESS)
                }
            }
            .show()
    }

    private fun showAppUpdateDialog() {
        val curUrl = app.prefs.appUpdateUrl
        val isDefault = curUrl.equals(AppPreferences.DEFAULT_UPDATE_URL, ignoreCase = true)
        val sourceLabel = if (isDefault) "默认 GitHub（Chuacx1314/MJGate）" else curUrl
        val options = arrayOf(
            "立即检查更新",
            "设置自定义更新源（当前：${if (isDefault) "默认 GitHub" else "自定义"}）",
            "同源远程鉴权：${if (app.prefs.appUpdateUseRemoteAuth) "开" else "关"}（仅自建同域名生效）",
            "恢复默认 GitHub 更新源"
        )
        MaterialAlertDialogBuilder(this)
            .setTitle("应用更新（当前 v${BuildConfig.VERSION_NAME}）")
            .setItems(options) { _, which ->
                when (which) {
                    0 -> checkForAppUpdate(curUrl)
                    1 -> UiHelpers.showTextInputDialog(
                        context = this,
                        title = "设置更新源 URL",
                        initial = curUrl,
                        hint = "GitHub 仓库链接或 version.json 地址"
                    ) { raw ->
                        app.prefs.appUpdateUrl = raw.trim()
                        UiHelpers.showFeedback(
                            this,
                            if (raw.isBlank()) "已恢复默认 GitHub 更新源" else "已保存更新源",
                            FeedbackKind.SUCCESS
                        )
                    }
                    2 -> {
                        app.prefs.appUpdateUseRemoteAuth = !app.prefs.appUpdateUseRemoteAuth
                        UiHelpers.showFeedback(
                            this,
                            "同源鉴权已${if (app.prefs.appUpdateUseRemoteAuth) "开启（绝不发给 GitHub）" else "关闭"}",
                            FeedbackKind.INFO
                        )
                    }
                    3 -> {
                        app.prefs.appUpdateUrl = ""
                        UiHelpers.showFeedback(this, "已恢复默认：$sourceLabel", FeedbackKind.SUCCESS)
                    }
                }
            }
            .setNegativeButton("关闭", null)
            .show()
    }

    private fun checkForAppUpdate(rawUrl: String) {
        UiHelpers.showFeedback(this, "正在检查新版本...", FeedbackKind.INFO)
        val dev = app.repo.getActiveDevice()
        lifecycleScope.launch {
            try {
                val info = updateManager.checkLatest(rawUrl, app.prefs.appUpdateUseRemoteAuth, dev)
                val isNewer = AppUpdateParser.isNewerThan(info, BuildConfig.VERSION_CODE, BuildConfig.VERSION_NAME)
                if (!isNewer) {
                    UiHelpers.showFeedback(
                        this@SettingsHubActivity,
                        "已是最新版本 v${BuildConfig.VERSION_NAME}（线上 v${info.versionName}）",
                        FeedbackKind.SUCCESS
                    )
                    return@launch
                }
                val codeLine = info.versionCode?.let { "（Build $it）" }.orEmpty()
                val shaLine = if (!info.sha256.isNullOrBlank()) "\n校验：已附带 SHA-256" else "\n校验：未附带 SHA-256"
                val logText = info.changelog.ifBlank { "无更新说明" }
                MaterialAlertDialogBuilder(this@SettingsHubActivity)
                    .setTitle("发现新版本 v${info.versionName}$codeLine")
                    .setMessage("来源：${info.sourceKind}$shaLine\n\n$logText")
                    .setNegativeButton("稍后再说", null)
                    .setPositiveButton("立即下载安装") { _, _ ->
                        startApkDownloadAndInstall(info)
                    }
                    .show()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                UiHelpers.showFeedback(this@SettingsHubActivity, "检查更新失败：${e.message}", FeedbackKind.ERROR)
            }
        }
    }

    private fun startApkDownloadAndInstall(info: AppReleaseInfo) {
        val padH = UiHelpers.dp(this, 22)
        val container = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(padH, UiHelpers.dp(this@SettingsHubActivity, 14), padH, UiHelpers.dp(this@SettingsHubActivity, 8))
        }
        val tvMsg = TextView(this).apply {
            text = "正在连接下载..."
            setTextColor(ContextCompat.getColor(context, R.color.mj_text_primary))
            textSize = 14f
        }
        val pb = ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal).apply {
            max = 100
            progress = 0
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                UiHelpers.dp(this@SettingsHubActivity, 6)
            ).apply { topMargin = UiHelpers.dp(this@SettingsHubActivity, 12) }
        }
        container.addView(tvMsg)
        container.addView(pb)

        val dlJobHolder = arrayOfNulls<Job>(1)
        val dialog = MaterialAlertDialogBuilder(this)
            .setTitle("正在下载 v${info.versionName}")
            .setView(container)
            .setCancelable(false)
            .setNegativeButton("取消") { _, _ -> dlJobHolder[0]?.cancel() }
            .show()

        val dev = app.repo.getActiveDevice()
        dlJobHolder[0] = lifecycleScope.launch {
            try {
                val apkFile = updateManager.downloadAndVerifyApk(
                    info = info,
                    useRemoteAuth = app.prefs.appUpdateUseRemoteAuth,
                    activeProfile = dev
                ) { pct, written, total ->
                    runOnUiThread {
                        if (pct >= 0 && total > 0L) {
                            pb.isIndeterminate = false
                            pb.progress = pct
                            tvMsg.text = String.format(
                                java.util.Locale.US,
                                "已下载 %d%%（%.1f / %.1f MB）",
                                pct,
                                written / (1024.0 * 1024.0),
                                total / (1024.0 * 1024.0)
                            )
                        } else {
                            pb.isIndeterminate = true
                            tvMsg.text = String.format(
                                java.util.Locale.US,
                                "已下载 %.1f MB...",
                                written / (1024.0 * 1024.0)
                            )
                        }
                    }
                }
                dialog.dismiss()
                if (updateManager.needsInstallPermission()) {
                    pendingInstallApk = apkFile
                    MaterialAlertDialogBuilder(this@SettingsHubActivity)
                        .setTitle("需要允许安装未知应用")
                        .setMessage("下载并校验完成。请在系统设置中开启 MJGate 的「安装未知应用」权限，返回后将自动继续安装。")
                        .setNegativeButton("取消", null)
                        .setPositiveButton("去开启") { _, _ ->
                            updateManager.openInstallPermissionSettings(this@SettingsHubActivity)
                        }
                        .show()
                } else {
                    updateManager.launchInstaller(this@SettingsHubActivity, apkFile)
                }
            } catch (e: CancellationException) {
                dialog.dismiss()
                throw e
            } catch (e: Exception) {
                dialog.dismiss()
                UiHelpers.showFeedback(this@SettingsHubActivity, "更新失败：${e.message}", FeedbackKind.ERROR)
            }
        }
    }

    private fun showBackupRestoreDialog() {
        val options = arrayOf(
            "导出加密备份 (.mjgbak)",
            "从备份文件 (.mjgbak) 恢复"
        )
        MaterialAlertDialogBuilder(this)
            .setTitle("本地加密备份与恢复")
            .setItems(options) { _, which ->
                if (which == 0) {
                    SensitiveAuthHelper.requireAuth(
                        activity = this,
                        reason = "导出加密备份（.mjgbak）"
                    ) {
                        BackupUiHelper.promptExportPassword(this) { pw ->
                            pendingExportPassword = pw
                            exportBackupLauncher.launch(BackupUiHelper.suggestBackupFileName())
                        }
                    }
                } else {
                    importBackupLauncher.launch(arrayOf("*/*"))
                }
            }
            .show()
    }

    private fun confirmRemoveCurrentDevice() {
        val dev = app.repo.getActiveDevice() ?: run {
            finish()
            return
        }
        val otherSharesHardware = app.repo.getDevices().any {
            it.id != dev.id && it.deviceId.equals(dev.deviceId, ignoreCase = true)
        }
        val hasLocalAdminToken = app.prefs.getLocalCamAdminToken(dev.deviceId).isNotBlank()
        val clearAdminToken = !otherSharesHardware && hasLocalAdminToken
        val adminNote = if (clearAdminToken) {
            "\n\n将同时清除本机保存的 MJCamProxy Admin 令牌（保留界面开关与家庭 Wi-Fi 密码）。"
        } else {
            ""
        }
        val dialog = MaterialAlertDialogBuilder(this)
            .setTitle("移除当前设备")
            .setMessage("确定从本机移除「${dev.displayName} (Slot ${dev.slotId})」钥匙？\n\n移除前请确认已导出 .mjgbak 备份；本操作不会删除门控固件上的槽位。$adminNote")
            .setNegativeButton("取消", null)
            .setPositiveButton("移除设备") { _, _ ->
                app.repo.deleteDevice(dev.id)
                app.router.invalidateProbes(dev.id)
                if (clearAdminToken && !app.repo.hasDeviceWithHardwareId(dev.deviceId)) {
                    app.prefs.setLocalCamAdminToken(dev.deviceId, "")
                }
                val remaining = app.repo.getDevices()
                AppEventLog.record(
                    "DEVICE",
                    "removed id=${dev.deviceId} slot=${dev.slotId} remain=${remaining.size} clearedAdminTok=$clearAdminToken"
                )
                GateWidgetProvider.refreshAll(this)
                if (remaining.isNotEmpty()) {
                    ProximityService.refreshIfActive(this)
                    val nextName = app.repo.getActiveDevice()?.displayName ?: remaining.first().displayName
                    UiHelpers.toast(this, "已移除「${dev.displayName}」，已切换至「$nextName」")
                    finish()
                } else {
                    app.router.softAp.disconnectActive()
                    ProximityService.stop(this)
                    UiHelpers.toast(this, "已移除「${dev.displayName}」")
                    startActivity(
                        Intent(this, OnboardingActivity::class.java)
                            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK)
                    )
                    finish()
                }
            }
            .show()
        dialog.getButton(DialogInterface.BUTTON_POSITIVE)
            ?.setTextColor(ContextCompat.getColor(this, R.color.mj_danger_coral))
    }
}
