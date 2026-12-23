package com.mjgate.ui

import android.content.Intent
import android.os.Bundle
import android.view.View
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.lifecycleScope
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.mjgate.MJGateApp
import com.mjgate.data.AppPreferences
import com.mjgate.databinding.ActivitySettingsHubBinding
import com.mjgate.model.GateDeviceProfile
import com.mjgate.model.KeyRole
import com.mjgate.model.TransportMode
import com.mjgate.service.ProximityService
import com.mjgate.transport.GeoMath
import com.mjgate.util.BackupUiHelper
import com.mjgate.util.FeedbackKind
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
    private var pendingExportPassword: String? = null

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
        binding.rowLocalDevices.setOnClickListener { showLocalDeviceDialog() }
        binding.rowBackupRestore.setOnClickListener { showBackupRestoreDialog() }

        binding.swConfirmTrigger.setOnCheckedChangeListener { _, checked ->
            app.prefs.confirmBeforeTrigger = checked
        }
    }

    override fun onResume() {
        super.onResume()
        refreshSummary()
        syncLiveStatus(fromPull = false)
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
        binding.tvRowKeyLabel.text = dev.keyLabel
        binding.tvRowBackupVal.text = "共 ${app.repo.getDevices().size} 台"

        binding.swConfirmTrigger.isChecked = app.prefs.confirmBeforeTrigger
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

    private fun showBackupRestoreDialog() {
        val options = arrayOf(
            "导出加密备份 (.mjgbak)",
            "从备份文件 (.mjgbak) 恢复"
        )
        MaterialAlertDialogBuilder(this)
            .setTitle("本地加密备份与恢复")
            .setItems(options) { _, which ->
                if (which == 0) {
                    BackupUiHelper.promptExportPassword(this) { pw ->
                        pendingExportPassword = pw
                        exportBackupLauncher.launch(BackupUiHelper.suggestBackupFileName())
                    }
                } else {
                    importBackupLauncher.launch(arrayOf("*/*"))
                }
            }
            .show()
    }

    private fun showLocalDeviceDialog() {
        val devices = app.repo.getDevices()
        val dev = app.repo.getActiveDevice() ?: return
        val actions = arrayOf("重命名当前设备卡片", "添加新设备 / 导入钥匙", "移除本机保存的当前钥匙")
        MaterialAlertDialogBuilder(this)
            .setTitle("本机钥匙与设备（共 ${devices.size} 台）")
            .setItems(actions) { _, which ->
                when (which) {
                    0 -> UiHelpers.showTextInputDialog(this, "重命名设备卡片", dev.displayName) { newName ->
                        if (newName.isNotBlank()) {
                            val latest = app.repo.getActiveDevice() ?: dev
                            app.repo.upsertDevice(latest.copy(displayName = newName))
                            GateWidgetProvider.refreshAll(this)
                            binding.tvHubDeviceName.text = newName
                            UiHelpers.hapticConfirm(binding.rowLocalDevices)
                            UiHelpers.showFeedback(this, "设备卡片已重命名", FeedbackKind.SUCCESS)
                        }
                    }
                    1 -> startActivity(Intent(this, OnboardingActivity::class.java))
                    2 -> MaterialAlertDialogBuilder(this)
                        .setTitle("移除本机钥匙")
                        .setMessage("仅移除本手机保存的「${dev.displayName} (Slot ${dev.slotId})」钥匙，不影响门控板其他设备。")
                        .setNegativeButton("取消", null)
                        .setPositiveButton("移除") { _, _ ->
                            app.repo.deleteDevice(dev.id)
                            finish()
                        }
                        .show()
                }
            }
            .show()
    }
}
