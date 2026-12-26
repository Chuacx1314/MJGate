package com.mjgate.ui

import android.Manifest
import android.annotation.SuppressLint
import android.app.AppOpsManager
import android.app.PendingIntent
import android.appwidget.AppWidgetManager
import android.content.ClipData
import android.content.ClipDescription
import android.content.ClipboardManager
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.PersistableBundle
import android.os.PowerManager
import android.os.Process
import android.provider.Settings
import android.view.View
import android.widget.LinearLayout
import android.widget.RemoteViews
import android.widget.SeekBar
import android.widget.TextView
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import com.mjgate.MJGateApp
import com.mjgate.R
import com.mjgate.data.AppPreferences
import com.mjgate.databinding.ActivityQuickAccessBinding
import com.mjgate.model.ButtonCircleStyle
import com.mjgate.model.GateIconCatalog
import com.mjgate.model.HomeWifiEntry
import com.mjgate.receiver.GateBroadcastAuth
import com.mjgate.receiver.GateIntentReceiver
import com.mjgate.receiver.GateInternalTriggerReceiver
import com.mjgate.service.CarKeepAliveJobService
import com.mjgate.service.FytKeepAliveController
import com.mjgate.service.ProximityService
import com.mjgate.service.TopwayCarPowerHelper
import com.mjgate.util.ClipboardSecurityHelper
import com.mjgate.util.FeedbackKind
import com.mjgate.util.SensitiveAuthHelper
import com.mjgate.util.UiHelpers
import com.mjgate.widget.GateWidgetProvider

class QuickAccessActivity : AppCompatActivity() {
    private lateinit var binding: ActivityQuickAccessBinding
    private val app by lazy { application as MJGateApp }
    private var pendingModeToApply: String? = null
    private var suppressAutoStartSwitch = false
    private var suppressKeepExpandedSwitch = false
    private var suppressFytKeepAliveSwitch = false
    private var suppressCollapseOnReverseSwitch = false
    private var suppressCarBleWarmSwitch = false

    private val permLauncher = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) {
        val pending = pendingModeToApply
        pendingModeToApply = null
        if (pending != null) {
            finalizeFloatingMode(pending)
        }
        refreshUi()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityQuickAccessBinding.inflate(layoutInflater)
        setContentView(binding.root)
        UiHelpers.applySystemBarInsets(this, binding.root)

        binding.btnBack.setOnClickListener { finish() }

        binding.tabFloatOff.setOnClickListener {
            UiHelpers.hapticTap(it)
            finalizeFloatingMode(AppPreferences.OVERLAY_OFF)
        }
        binding.tabFloatProximity.setOnClickListener {
            UiHelpers.hapticTap(it)
            requestAndApplyFloatingMode(AppPreferences.OVERLAY_PROXIMITY)
        }
        binding.tabFloatAlways.setOnClickListener {
            UiHelpers.hapticTap(it)
            requestAndApplyFloatingMode(AppPreferences.OVERLAY_ALWAYS)
        }

        binding.swKeepExpanded.setOnCheckedChangeListener { _, checked ->
            if (suppressKeepExpandedSwitch) return@setOnCheckedChangeListener
            app.prefs.floatingKeepExpanded = checked
            UiHelpers.hapticConfirm(binding.swKeepExpanded)
            ProximityService.refreshIfActive(this)
            UiHelpers.showFeedback(
                this,
                if (checked) "已设为默认保持展开（手动点箭头收起）" else "已恢复 5 秒自动收起为悬浮球",
                FeedbackKind.INFO
            )
        }

        binding.rowExpandStyle.setOnClickListener { showExpandStylePicker() }
        binding.rowFloatingSizing.setOnClickListener { showFloatingSizingDialog() }

        binding.rowTriggerSource.setOnClickListener {
            val labels = arrayOf(
                "综合（GPS 围栏 + BLE + 家庭 Wi-Fi，推荐）",
                "仅 GPS 围栏",
                "仅 BLE + 家庭 Wi-Fi / SoftAP"
            )
            val keys = arrayOf(
                AppPreferences.TRIGGER_ALL,
                AppPreferences.TRIGGER_GPS,
                AppPreferences.TRIGGER_BLE_WIFI
            )
            MaterialAlertDialogBuilder(this)
                .setTitle("靠近触发条件（车机高频 5s 检测）")
                .setItems(labels) { _, which ->
                    app.prefs.floatingTriggerSource = keys[which]
                    if (app.prefs.floatingOverlayMode == AppPreferences.OVERLAY_PROXIMITY) {
                        requestAndApplyFloatingMode(AppPreferences.OVERLAY_PROXIMITY)
                    } else {
                        refreshUi()
                    }
                }
                .show()
        }

        binding.rowHomeWifis.setOnClickListener { showHomeWifiListDialog() }

        binding.rowOverlayPerm.setOnClickListener { openOverlayPermissionSettings() }

        binding.swAutoStart.setOnCheckedChangeListener { _, checked ->
            if (suppressAutoStartSwitch) return@setOnCheckedChangeListener
            app.prefs.autoStartOnBoot = checked
            UiHelpers.hapticConfirm(binding.swAutoStart)
            if (checked && app.prefs.floatingOverlayMode == AppPreferences.OVERLAY_OFF) {
                UiHelpers.showFeedback(this, "已开启开机自启；请同时选择「靠近浮现」或「始终显示」", FeedbackKind.WARN)
            } else {
                UiHelpers.showFeedback(
                    this,
                    if (checked) "已开启开机与车机唤醒自启" else "已关闭开机自启",
                    FeedbackKind.INFO
                )
            }
        }

        binding.btnPinWidget.setOnClickListener {
            UiHelpers.hapticTap(it)
            requestPinWidget()
        }

        binding.rowBroadcastConfig.setOnClickListener { showBroadcastDialog() }

        binding.swFytKeepAlive.setOnCheckedChangeListener { _, checked ->
            if (suppressFytKeepAliveSwitch) return@setOnCheckedChangeListener
            app.prefs.carFytWallpaperKeepAlive = checked
            val enabled = FytKeepAliveController.sync(this, app.prefs)
            UiHelpers.hapticConfirm(binding.swFytKeepAlive)
            UiHelpers.showFeedback(
                this,
                if (enabled) "已启用 FYT 休眠免杀豁免（无需设为壁纸）" else "已关闭 FYT 休眠免杀豁免",
                FeedbackKind.INFO
            )
            refreshCarKeepAliveCard()
        }

        binding.swCollapseOnReverse.setOnCheckedChangeListener { _, checked ->
            if (suppressCollapseOnReverseSwitch) return@setOnCheckedChangeListener
            app.prefs.floatingCollapseOnReverse = checked
            UiHelpers.hapticConfirm(binding.swCollapseOnReverse)
            UiHelpers.showFeedback(
                this,
                if (checked) "倒车置顶时将自动收起为小球" else "倒车置顶时保持当前展开或小球状态",
                FeedbackKind.INFO
            )
        }

        binding.rowBatteryOpt.setOnClickListener {
            UiHelpers.hapticTap(it)
            requestIgnoreBatteryOptimizations()
        }

        binding.rowBgLocation.setOnClickListener {
            UiHelpers.hapticTap(it)
            openAppDetailsSettings("请将定位权限设为「始终允许」，确保车机开机/唤醒后台定位可用")
        }

        binding.btnCopyPkg.setOnClickListener {
            UiHelpers.hapticConfirm(it)
            val cm = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
            cm.setPrimaryClip(ClipData.newPlainText("MJGate Package", packageName))
            UiHelpers.showFeedback(this, "已复制包名：$packageName", FeedbackKind.SUCCESS)
        }

        binding.rowVendorWhitelist.setOnClickListener {
            UiHelpers.hapticTap(it)
            openVendorCarSettings()
        }

        binding.swCarBleWarmReuse.setOnCheckedChangeListener { _, checked ->
            if (suppressCarBleWarmSwitch) return@setOnCheckedChangeListener
            app.prefs.carBleWarmReuse = checked
            app.router.ble.setWarmReuseEnabled(app.prefs.carModeEnabled && checked)
            UiHelpers.hapticConfirm(binding.swCarBleWarmReuse)
            UiHelpers.showFeedback(
                this,
                if (checked) "已开启车机 BLE 12s 热复用（熄火或闲置自动断开）" else "已关闭 BLE 热复用",
                FeedbackKind.INFO
            )
        }
    }

    override fun onResume() {
        super.onResume()
        GateInternalTriggerReceiver.onWidgetPinnedListener = {
            runOnUiThread {
                UiHelpers.hapticConfirm(binding.btnPinWidget)
                UiHelpers.showFeedback(this, "✓ 小组件已添加到桌面", FeedbackKind.SUCCESS)
            }
        }
        refreshUi()
    }

    override fun onPause() {
        super.onPause()
        GateInternalTriggerReceiver.onWidgetPinnedListener = null
    }

    private fun requestAndApplyFloatingMode(targetMode: String) {
        if (!canDrawOverlays()) {
            MaterialAlertDialogBuilder(this)
                .setTitle("需要悬浮窗权限")
                .setMessage("系统级悬浮球需要「显示在其他应用上层」权限才能在导航或音乐画面上显示。前往授权？")
                .setNegativeButton("暂不", null)
                .setPositiveButton("去授权") { _, _ -> openOverlayPermissionSettings() }
                .show()
            // Still allow proximity notification fallback if user prefers or already set later
            if (targetMode != AppPreferences.OVERLAY_PROXIMITY) {
                return
            }
        }

        val missingPerms = collectMissingRuntimePermissions(targetMode)
        if (missingPerms.isNotEmpty()) {
            pendingModeToApply = targetMode
            permLauncher.launch(missingPerms)
            return
        }
        finalizeFloatingMode(targetMode)
    }

    private fun collectMissingRuntimePermissions(mode: String): Array<String> {
        val list = ArrayList<String>(4)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            if (ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) {
                list.add(Manifest.permission.POST_NOTIFICATIONS)
            }
        }
        if (mode == AppPreferences.OVERLAY_PROXIMITY) {
            val source = app.prefs.floatingTriggerSource
            val needsLoc = source == AppPreferences.TRIGGER_ALL || source == AppPreferences.TRIGGER_GPS ||
                Build.VERSION.SDK_INT < Build.VERSION_CODES.S
            if (needsLoc) {
                if (ContextCompat.checkSelfPermission(this, Manifest.permission.ACCESS_FINE_LOCATION) != PackageManager.PERMISSION_GRANTED) {
                    list.add(Manifest.permission.ACCESS_FINE_LOCATION)
                }
            }
            if ((source == AppPreferences.TRIGGER_ALL || source == AppPreferences.TRIGGER_BLE_WIFI) &&
                Build.VERSION.SDK_INT >= Build.VERSION_CODES.S
            ) {
                if (ContextCompat.checkSelfPermission(this, Manifest.permission.BLUETOOTH_SCAN) != PackageManager.PERMISSION_GRANTED) {
                    list.add(Manifest.permission.BLUETOOTH_SCAN)
                }
                if (ContextCompat.checkSelfPermission(this, Manifest.permission.BLUETOOTH_CONNECT) != PackageManager.PERMISSION_GRANTED) {
                    list.add(Manifest.permission.BLUETOOTH_CONNECT)
                }
            }
        }
        return list.toTypedArray()
    }

    private fun finalizeFloatingMode(mode: String) {
        app.prefs.floatingOverlayMode = mode
        FytKeepAliveController.sync(this, app.prefs)
        if (mode == AppPreferences.OVERLAY_OFF) {
            ProximityService.stop(this)
            UiHelpers.showFeedback(this, "已关闭系统悬浮按钮", FeedbackKind.INFO)
        } else {
            if (app.prefs.carModeEnabled) {
                CarKeepAliveJobService.schedule(this)
            }
            try {
                ProximityService.start(this, fromBoot = false)
                val msg = if (mode == AppPreferences.OVERLAY_ALWAYS) {
                    "悬浮按钮已常驻显示（零后台扫描）"
                } else {
                    "靠近自动浮现已开启（车机 5s 高频检测）"
                }
                UiHelpers.showFeedback(this, msg, FeedbackKind.SUCCESS)
            } catch (e: Exception) {
                UiHelpers.showFeedback(this, "启动服务失败：${e.message}", FeedbackKind.ERROR)
            }
        }
        refreshUi()
    }

    private fun showExpandStylePicker() {
        val labels = arrayOf(
            "顶部居中灵动岛（推荐，大按钮盲操 + 点外部收起）",
            "贴边小胶囊（紧凑停靠左侧/右侧边缘）"
        )
        val keys = arrayOf(AppPreferences.EXPAND_ISLAND, AppPreferences.EXPAND_CAPSULE)
        MaterialAlertDialogBuilder(this)
            .setTitle("悬浮窗展开样式")
            .setItems(labels) { _, which ->
                app.prefs.floatingExpandStyle = keys[which]
                ProximityService.previewExpandedIfActive(this)
                refreshUi()
            }
            .show()
    }

    private fun showFloatingSizingDialog() {
        val padH = UiHelpers.dp(this, 20)
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(padH, UiHelpers.dp(this@QuickAccessActivity, 8), padH, 0)
        }

        fun addSlider(
            label: String,
            min: Int,
            max: Int,
            initial: Int,
            unit: String,
            onChange: (Int) -> Unit
        ): Pair<SeekBar, TextView> {
            val header = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                ).apply { topMargin = UiHelpers.dp(this@QuickAccessActivity, 12) }
            }
            val tvTitle = TextView(this).apply {
                text = label
                setTextColor(ContextCompat.getColor(context, R.color.mj_text_primary))
                textSize = 14f
                layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
            }
            val tvVal = TextView(this).apply {
                text = "$initial$unit"
                setTextColor(ContextCompat.getColor(context, R.color.mj_text_secondary))
                textSize = 13f
            }
            header.addView(tvTitle)
            header.addView(tvVal)
            root.addView(header)

            val sb = SeekBar(this).apply {
                this.max = (max - min).coerceAtLeast(1)
                progress = (initial - min).coerceIn(0, this.max)
                var lastPushMs = 0L
                setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                    override fun onProgressChanged(seekBar: SeekBar?, p: Int, fromUser: Boolean) {
                        val v = min + p
                        tvVal.text = "$v$unit"
                        if (fromUser) {
                            onChange(v)
                            val now = System.currentTimeMillis()
                            if (now - lastPushMs >= 90L) {
                                lastPushMs = now
                                ProximityService.refreshIfActive(this@QuickAccessActivity)
                                refreshUi()
                            }
                        }
                    }

                    override fun onStartTrackingTouch(seekBar: SeekBar?) {}
                    override fun onStopTrackingTouch(seekBar: SeekBar?) {
                        ProximityService.refreshIfActive(this@QuickAccessActivity)
                        refreshUi()
                    }
                })
            }
            root.addView(sb)
            return sb to tvVal
        }

        addSlider(
            "小球大小",
            AppPreferences.MIN_BALL_SIZE_DP,
            AppPreferences.MAX_BALL_SIZE_DP,
            app.prefs.floatingBallSizeDp,
            " dp"
        ) { app.prefs.floatingBallSizeDp = it }

        addSlider(
            "展开面板缩放",
            AppPreferences.MIN_EXPANDED_SCALE_PCT,
            AppPreferences.MAX_EXPANDED_SCALE_PCT,
            app.prefs.floatingExpandedScalePct,
            "%"
        ) { app.prefs.floatingExpandedScalePct = it }

        addSlider(
            "门控按钮大小",
            AppPreferences.MIN_BUTTON_SIZE_DP,
            AppPreferences.MAX_BUTTON_SIZE_DP,
            app.prefs.floatingButtonSizeDp,
            " dp"
        ) { app.prefs.floatingButtonSizeDp = it }

        addSlider(
            "灵动岛距顶避让",
            AppPreferences.MIN_ISLAND_TOP_MARGIN_DP,
            AppPreferences.MAX_ISLAND_TOP_MARGIN_DP,
            app.prefs.floatingIslandTopMarginDp,
            " dp"
        ) { app.prefs.floatingIslandTopMarginDp = it }

        addSlider(
            "收起按钮高度",
            AppPreferences.MIN_COLLAPSE_HEIGHT_DP,
            AppPreferences.MAX_COLLAPSE_HEIGHT_DP,
            app.prefs.floatingCollapseHeightDp,
            " dp"
        ) { app.prefs.floatingCollapseHeightDp = it }

        addSlider(
            "与上方按钮间距",
            AppPreferences.MIN_COLLAPSE_GAP_DP,
            AppPreferences.MAX_COLLAPSE_GAP_DP,
            app.prefs.floatingCollapseGapDp,
            " dp"
        ) { app.prefs.floatingCollapseGapDp = it }

        val scroll = android.widget.ScrollView(this).apply {
            addView(root)
        }

        MaterialAlertDialogBuilder(this)
            .setTitle("悬浮尺寸与顶栏避让")
            .setView(scroll)
            .setNeutralButton("恢复默认") { _, _ ->
                app.prefs.resetFloatingSizingDefaults()
                ProximityService.refreshIfActive(this)
                refreshUi()
            }
            .setNegativeButton("展开预览") { _, _ ->
                ProximityService.previewExpandedIfActive(this)
            }
            .setPositiveButton("完成", null)
            .show()
    }

    private fun showHomeWifiListDialog() {
        val dev = app.repo.getActiveDevice() ?: return
        val rules = dev.homeWifis
        val items = ArrayList<String>(rules.size + 3)
        items.add("+ 扫描附近 Wi-Fi 点选")
        items.add("+ 添加当前已连 Wi-Fi")
        items.add("+ 手动输入 SSID 或 BSSID（支持隐藏 Wi-Fi）")
        for (rule in rules) {
            items.add("删除：${rule.toDisplayLabel()}")
        }
        MaterialAlertDialogBuilder(this)
            .setTitle("家庭 Wi-Fi 列表（${rules.size}/${HomeWifiEntry.MAX_ENTRIES}）")
            .setItems(items.toTypedArray()) { _, which ->
                when (which) {
                    0 -> scanAndPickNearbyWifi()
                    1 -> pickRuleModeForCurrentWifi()
                    2 -> UiHelpers.showTextInputDialog(
                        context = this,
                        title = "手动添加家庭 Wi-Fi",
                        initial = "",
                        hint = "输入 Wi-Fi 名，或路由器 BSSID (AA:BB:CC:DD:EE:FF)"
                    ) { raw ->
                        val entry = HomeWifiEntry.parseManualInput(raw)
                        if (entry == null) {
                            UiHelpers.showFeedback(this, "输入无效，请填写 SSID 或 BSSID", FeedbackKind.WARN)
                        } else {
                            app.repo.addHomeWifiEntry(dev.id, entry)
                            UiHelpers.showFeedback(this, "已添加：${entry.toDisplayLabel()}", FeedbackKind.SUCCESS)
                            refreshUi()
                        }
                    }
                    else -> {
                        val target = rules.getOrNull(which - 3) ?: return@setItems
                        showHomeWifiEntryActions(dev.id, target)
                    }
                }
            }
            .setNegativeButton("关闭", null)
            .show()
    }

    private fun showHomeWifiEntryActions(devId: String, target: HomeWifiEntry) {
        val hasPass = app.prefs.getLocalHomeWifiPassword(target).isNotEmpty()
        val options = buildList {
            if (target.ssid.isNotEmpty()) {
                add(if (hasPass) "修改本机自动重连密码（已设置）" else "设置本机自动重连密码（可选 · 仅本机）")
            }
            if (hasPass) add("清除本机自动重连密码")
            add("移除该家庭 Wi-Fi 规则")
        }
        MaterialAlertDialogBuilder(this)
            .setTitle(target.toDisplayLabel())
            .setItems(options.toTypedArray()) { _, idx ->
                val chosen = options[idx]
                when {
                    chosen.startsWith("修改") || chosen.startsWith("设置") -> {
                        UiHelpers.showTextInputDialog(
                            context = this,
                            title = "本机自动重连密码（可选）",
                            initial = "",
                            hint = "仅本机保存用于未连 Wi-Fi 时催连（不进分享口令/日志）",
                            password = true
                        ) { pass ->
                            val clean = pass.trim()
                            if (clean.length in 1..7) {
                                UiHelpers.showFeedback(this, "WPA2 密码至少 8 位", FeedbackKind.WARN)
                            } else {
                                app.prefs.setLocalHomeWifiPassword(target, clean)
                                app.router.softAp.clearHomeWifiSuggestions()
                                UiHelpers.showFeedback(
                                    this,
                                    if (clean.isEmpty()) "已清除本机密码" else "已保存到本机（不外传）",
                                    FeedbackKind.SUCCESS
                                )
                                ProximityService.refreshIfActive(this)
                                refreshUi()
                            }
                        }
                    }
                    chosen.startsWith("清除") -> {
                        app.prefs.removeLocalHomeWifiPassword(target)
                        app.router.softAp.clearHomeWifiSuggestions()
                        UiHelpers.showFeedback(this, "已清除本机密码", FeedbackKind.INFO)
                        refreshUi()
                    }
                    else -> {
                        app.prefs.removeLocalHomeWifiPassword(target)
                        app.router.softAp.clearHomeWifiSuggestions()
                        app.repo.removeHomeWifiEntry(devId, target)
                        UiHelpers.showFeedback(this, "已移除：${target.toDisplayLabel()}", FeedbackKind.INFO)
                        ProximityService.refreshIfActive(this)
                        refreshUi()
                    }
                }
            }
            .setNegativeButton("取消", null)
            .show()
    }

    private fun scanAndPickNearbyWifi() {
        val hasFine = ContextCompat.checkSelfPermission(
            this,
            Manifest.permission.ACCESS_FINE_LOCATION
        ) == PackageManager.PERMISSION_GRANTED
        if (!hasFine) {
            permLauncher.launch(arrayOf(Manifest.permission.ACCESS_FINE_LOCATION))
            UiHelpers.showFeedback(this, "请先授予精确定位权限以扫描附近 Wi-Fi", FeedbackKind.WARN)
            return
        }
        if (!app.router.softAp.isWifiEnabled()) {
            UiHelpers.showFeedback(this, "请先开启手机/车机 Wi-Fi 开关", FeedbackKind.WARN)
            return
        }
        UiHelpers.showFeedback(this, "正在扫描附近 Wi-Fi...", FeedbackKind.INFO)
        app.router.softAp.requestProximityScanIfDue(forceWakeBurst = true)
        lifecycleScope.launch {
            delay(1200L)
            val list = app.router.softAp.getNearbyWifiCandidates()
            if (isFinishing || isDestroyed) return@launch
            if (list.isEmpty()) {
                UiHelpers.showFeedback(this@QuickAccessActivity, "未扫描到附近 Wi-Fi，请确认系统定位总开关已开启", FeedbackKind.WARN)
                return@launch
            }
            val labels = list.map { it.toDisplayLabel() }.toTypedArray()
            MaterialAlertDialogBuilder(this@QuickAccessActivity)
                .setTitle("选择附近 Wi-Fi（共 ${list.size} 个）")
                .setItems(labels) { _, which ->
                    val picked = list[which]
                    showMatchModePicker(picked.ssid, picked.bssid)
                }
                .setNeutralButton("重新扫描") { _, _ -> scanAndPickNearbyWifi() }
                .setNegativeButton("取消", null)
                .show()
        }
    }

    private fun pickRuleModeForCurrentWifi() {
        val identity = app.router.softAp.currentWifiIdentity()
        if (identity == null) {
            UiHelpers.showFeedback(this, "未读取到当前 Wi-Fi，请确认已连接 Wi-Fi 并授予定位权限", FeedbackKind.WARN)
            return
        }
        showMatchModePicker(identity.first, identity.second)
    }

    /**
     * Lets user choose how to save the selected AP:
     * SSID + BSSID (anti-collision), SSID only (Mesh), or pure BSSID (hidden / MAC-locked).
     */
    private fun showMatchModePicker(ssid: String, bssid: String) {
        val dev = app.repo.getActiveDevice() ?: return
        val choices = ArrayList<Pair<String, HomeWifiEntry>>(3)
        if (ssid.isNotEmpty() && bssid.isNotEmpty()) {
            choices.add(
                "SSID + BSSID（锁名称+路由，推荐防撞名）\n$ssid · ..:${bssid.takeLast(5)}" to
                    HomeWifiEntry(ssid = ssid, bssid = bssid)
            )
        }
        if (ssid.isNotEmpty()) {
            choices.add(
                "仅 SSID（仅按名称，适合 Mesh 多节点）\n$ssid" to
                    HomeWifiEntry(ssid = ssid, bssid = "")
            )
        }
        if (bssid.isNotEmpty()) {
            choices.add(
                "仅 BSSID（纯路由器 MAC，隐藏/防撞名）\n..:${bssid.takeLast(5)}" to
                    HomeWifiEntry(ssid = "", bssid = bssid)
            )
        }
        if (choices.isEmpty()) {
            UiHelpers.showFeedback(this, "未读取到有效 SSID 或 BSSID", FeedbackKind.WARN)
            return
        }
        val title = ssid.ifBlank { "隐藏 Wi-Fi" }
        MaterialAlertDialogBuilder(this)
            .setTitle("添加方式：$title")
            .setItems(choices.map { it.first }.toTypedArray()) { _, which ->
                val entry = choices[which].second
                app.repo.addHomeWifiEntry(dev.id, entry)
                UiHelpers.hapticConfirm(binding.rowHomeWifis)
                UiHelpers.showFeedback(this, "已添加：${entry.toDisplayLabel()}", FeedbackKind.SUCCESS)
                refreshUi()
            }
            .setNegativeButton("取消", null)
            .show()
    }

    private fun openOverlayPermissionSettings() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
            try {
                startActivity(
                    Intent(
                        Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                        Uri.parse("package:$packageName")
                    )
                )
            } catch (_: Exception) {
                UiHelpers.showFeedback(this, "当前系统未提供悬浮窗设置页，请在系统应用权限中手动允许", FeedbackKind.WARN)
            }
        }
    }

    private fun requestPinWidget() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val mgr = AppWidgetManager.getInstance(this)
            val provider = ComponentName(this, GateWidgetProvider::class.java)
            if (isXiaomiFamily() && isMiuiHomeShortcutDenied()) {
                showWidgetPermissionOrManualDialog(
                    "检测到系统已拒绝「桌面快捷方式」权限，导致无法一键添加。\n\n请前往权限页开启「桌面快捷方式」，或长按桌面空白处手动添加 MJGate 4×1 小组件。"
                )
                return
            }
            if (mgr.isRequestPinAppWidgetSupported) {
                val beforeCount = mgr.getAppWidgetIds(provider).size
                val reqAtMs = System.currentTimeMillis()
                val dev = app.repo.getActiveDevice()
                val preview = RemoteViews(packageName, R.layout.widget_gate).apply {
                    setTextViewText(R.id.tvWidgetTitle, dev?.displayName ?: "MJGate")
                    setTextViewText(R.id.tvWidgetCh1, (dev?.ch1Label ?: "大门").take(3))
                    setTextViewText(R.id.tvWidgetCh2, (dev?.ch2Label ?: "单扇").take(3))
                }
                val extras = Bundle().apply {
                    putParcelable(AppWidgetManager.EXTRA_APPWIDGET_PREVIEW, preview)
                }
                val successCallback = PendingIntent.getBroadcast(
                    this,
                    3101,
                    Intent(this, GateInternalTriggerReceiver::class.java).apply {
                        action = GateInternalTriggerReceiver.ACTION_WIDGET_PINNED
                    },
                    PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
                )
                val accepted = try {
                    mgr.requestPinAppWidget(provider, extras, successCallback)
                } catch (_: Exception) {
                    false
                }
                if (accepted) {
                    lifecycleScope.launch {
                        delay(1500L)
                        if (isFinishing || isDestroyed) return@launch
                        // If a real system confirmation dialog popped up on top, Activity is paused — do not interrupt it.
                        if (!lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)) return@launch
                        val confirmed = GateInternalTriggerReceiver.lastPinnedAtMs >= reqAtMs ||
                            mgr.getAppWidgetIds(provider).size > beforeCount
                        if (!confirmed) {
                            showWidgetPermissionOrManualDialog(
                                "已发送添加请求，但系统未返回添加确认。\n\n在小米 / OnePlus 上常见原因为「桌面快捷方式」权限被拦截或桌面布局已锁定。"
                            )
                        }
                    }
                    return
                }
            }
        }
        showManualWidgetDialog()
    }

    private fun isXiaomiFamily(): Boolean {
        val m = Build.MANUFACTURER.lowercase(java.util.Locale.US)
        val b = Build.BRAND.lowercase(java.util.Locale.US)
        return m.contains("xiaomi") || m.contains("redmi") || m.contains("poco") ||
            b.contains("xiaomi") || b.contains("redmi") || b.contains("poco")
    }

    private fun isMiuiHomeShortcutDenied(): Boolean = try {
        val ops = getSystemService(Context.APP_OPS_SERVICE) as AppOpsManager
        val method = ops.javaClass.getMethod(
            "checkOpNoThrow",
            Int::class.javaPrimitiveType,
            Int::class.javaPrimitiveType,
            String::class.java
        )
        val mode = method.invoke(ops, 10017 /* OP_INSTALL_SHORTCUT */, Process.myUid(), packageName) as Int
        mode != AppOpsManager.MODE_ALLOWED
    } catch (_: Exception) {
        false
    }

    private fun showWidgetPermissionOrManualDialog(message: String) {
        MaterialAlertDialogBuilder(this)
            .setTitle("未能确认添加小组件")
            .setMessage(message)
            .setNegativeButton("手动添加步骤") { _, _ -> showManualWidgetDialog() }
            .setPositiveButton("去检查权限") { _, _ -> openShortcutOrAppPermissionSettings() }
            .show()
    }

    private fun openShortcutOrAppPermissionSettings() {
        if (isXiaomiFamily()) {
            val miuiIntent = Intent("miui.intent.action.APP_PERM_EDITOR").apply {
                putExtra("extra_pkgname", packageName)
            }
            try {
                startActivity(miuiIntent)
                return
            } catch (_: Exception) {
            }
        }
        openAppDetailsSettings("请检查「桌面快捷方式 / 创建桌面图标」相关权限")
    }

    private fun showManualWidgetDialog() {
        MaterialAlertDialogBuilder(this)
            .setTitle("手动添加桌面小组件")
            .setMessage("1. 返回桌面，长按空白处\n2. 选择「小组件 / 窗口小工具」\n3. 找到「MJGate」4×1 组件并拖到桌面")
            .setPositiveButton("知道了", null)
            .show()
    }

    private fun showBroadcastDialog() {
        val hasToken = app.prefs.intentBroadcastToken.isNotBlank()
        val actions = arrayOf(
            "一键随机生成 24 位 Token 并复制",
            "自定义设置 Token（当前：${if (hasToken) "已开启" else "未设置"}）",
            "清空 Token（立即禁用外部广播）",
            "发送内部测试触发广播 (CH1)"
        )
        MaterialAlertDialogBuilder(this)
            .setTitle("外部广播安全控制")
            .setItems(actions) { _, which ->
                when (which) {
                    0 -> SensitiveAuthHelper.requireAuth(
                        activity = this,
                        reason = "生成并复制外部广播 Token"
                    ) {
                        val tok = GateBroadcastAuth.generateRandomToken(24)
                        app.prefs.intentBroadcastToken = tok
                        copySensitive("MJGate Broadcast Token", tok)
                        UiHelpers.hapticConfirm(binding.rowBroadcastConfig)
                        UiHelpers.showFeedback(this, "已生成新 Token 并复制到剪贴板", FeedbackKind.SUCCESS)
                        refreshUi()
                    }
                    1 -> SensitiveAuthHelper.requireAuth(
                        activity = this,
                        reason = "修改外部广播校验 Token"
                    ) {
                        UiHelpers.showTextInputDialog(
                            this,
                            "设置广播校验 Token",
                            initial = "",
                            hint = "输入新 Token（留空并确定则禁用外部广播）",
                            password = true
                        ) { tok ->
                            app.prefs.intentBroadcastToken = tok
                            refreshUi()
                        }
                    }
                    2 -> SensitiveAuthHelper.requireAuth(
                        activity = this,
                        reason = "清空外部广播 Token"
                    ) {
                        app.prefs.intentBroadcastToken = ""
                        UiHelpers.showFeedback(this, "已清空 Token，所有外部广播将被拒绝", FeedbackKind.INFO)
                        refreshUi()
                    }
                    3 -> {
                        val cur = app.prefs.intentBroadcastToken
                        if (cur.isBlank()) {
                            UiHelpers.showFeedback(this, "请先生成或设置 Token（空 Token 已默认拒绝外部广播）", FeedbackKind.WARN)
                        } else {
                            sendBroadcast(
                                Intent(GateIntentReceiver.ACTION_TRIGGER)
                                    .setPackage(packageName)
                                    .putExtra("channel", 1)
                                    .putExtra("token", cur)
                            )
                            UiHelpers.showFeedback(this, "已发送带 Token 测试广播", FeedbackKind.SUCCESS)
                        }
                    }
                }
            }
            .show()
    }

    private fun copySensitive(label: String, text: String) {
        ClipboardSecurityHelper.copySensitive(this, label, text)
    }

    private fun canDrawOverlays(): Boolean = try {
        Build.VERSION.SDK_INT < Build.VERSION_CODES.M || Settings.canDrawOverlays(this)
    } catch (_: Exception) {
        false
    }

    private fun refreshUi() {
        val mode = app.prefs.floatingOverlayMode
        val darkText = ContextCompat.getColor(this, R.color.mj_on_white)
        val lightText = ContextCompat.getColor(this, R.color.mj_text_primary)
        val mutedText = ContextCompat.getColor(this, R.color.mj_text_secondary)

        val tabs = listOf(
            AppPreferences.OVERLAY_OFF to binding.tabFloatOff,
            AppPreferences.OVERLAY_PROXIMITY to binding.tabFloatProximity,
            AppPreferences.OVERLAY_ALWAYS to binding.tabFloatAlways
        )
        tabs.forEach { (key, tv) ->
            val active = (key == mode)
            tv.setBackgroundResource(if (active) R.drawable.bg_pill_white else 0)
            tv.setTextColor(if (active) darkText else mutedText)
        }

        when (mode) {
            AppPreferences.OVERLAY_PROXIMITY -> {
                binding.tvFloatModeDesc.text = "范围外隐藏，进入即浮现"
                binding.tvFloatModeDesc.visibility = View.VISIBLE
            }
            AppPreferences.OVERLAY_ALWAYS -> {
                binding.tvFloatModeDesc.text = "常驻屏幕，不运行后台扫描"
                binding.tvFloatModeDesc.visibility = View.VISIBLE
            }
            else -> {
                binding.tvFloatModeDesc.text = ""
                binding.tvFloatModeDesc.visibility = View.GONE
            }
        }

        binding.tvTriggerSource.text = when (app.prefs.floatingTriggerSource) {
            AppPreferences.TRIGGER_GPS -> "仅 GPS 围栏"
            AppPreferences.TRIGGER_BLE_WIFI -> "仅 BLE + Wi-Fi"
            else -> "综合 (GPS+BLE+Wi-Fi)"
        }
        binding.rowTriggerSource.alpha = if (mode == AppPreferences.OVERLAY_ALWAYS) 0.45f else 1f
        suppressKeepExpandedSwitch = true
        binding.swKeepExpanded.isChecked = app.prefs.floatingKeepExpanded
        suppressKeepExpandedSwitch = false
        binding.rowKeepExpanded.alpha = if (mode == AppPreferences.OVERLAY_OFF) 0.45f else 1f
        binding.tvExpandStyle.text = if (app.prefs.floatingExpandStyle == AppPreferences.EXPAND_ISLAND) {
            "顶部居中灵动岛"
        } else {
            "贴边小胶囊"
        }
        binding.rowExpandStyle.alpha = if (mode == AppPreferences.OVERLAY_OFF) 0.45f else 1f
        binding.tvFloatingSizing.text =
            "球${app.prefs.floatingBallSizeDp} · 面板${app.prefs.floatingExpandedScalePct}% · 钮${app.prefs.floatingButtonSizeDp} · 收${app.prefs.floatingCollapseHeightDp}/${app.prefs.floatingCollapseGapDp}"
        binding.rowFloatingSizing.alpha = if (mode == AppPreferences.OVERLAY_OFF) 0.45f else 1f

        val overlayOk = canDrawOverlays()
        binding.tvOverlayStatus.text = if (overlayOk) "已授权（可显示系统悬浮球）" else "未授权 · 点击前往系统设置开启"
        binding.tvOverlayStatus.setTextColor(
            ContextCompat.getColor(this, if (overlayOk) R.color.mj_dot_online else R.color.mj_warn_amber)
        )

        suppressAutoStartSwitch = true
        binding.swAutoStart.isChecked = app.prefs.autoStartOnBoot
        suppressAutoStartSwitch = false

        val dev = app.repo.getActiveDevice()
        val hwList = dev?.homeWifis.orEmpty()
        binding.tvHomeWifisSummary.text = when {
            hwList.isEmpty() -> "未设置"
            hwList.size == 1 -> hwList.first().toDisplayLabel()
            else -> "${hwList.first().toDisplayLabel()} 等 ${hwList.size} 项"
        }
        binding.rowHomeWifis.alpha = if (mode == AppPreferences.OVERLAY_ALWAYS) 0.45f else 1f
        binding.tvPreviewDevName.text = dev?.displayName ?: "MJGate"
        binding.tvPreviewCh1.text = dev?.ch1Label ?: "大门"
        binding.tvPreviewCh2.text = dev?.ch2Label ?: "单扇门"
        binding.ivPreviewCh1.setImageResource(GateIconCatalog.resolveResId(dev?.ch1Icon, 1))
        binding.ivPreviewCh2.setImageResource(GateIconCatalog.resolveResId(dev?.ch2Icon, 2))
        val s1 = dev?.ch1Style ?: ButtonCircleStyle.WHITE
        val s2 = dev?.ch2Style ?: ButtonCircleStyle.WHITE
        UiHelpers.applyChannelCircleStyle(binding.bgPreviewCh1, binding.ivPreviewCh1, s1)
        binding.tvPreviewCh1.setTextColor(if (s1 == ButtonCircleStyle.WHITE) darkText else lightText)
        UiHelpers.applyChannelCircleStyle(binding.bgPreviewCh2, binding.ivPreviewCh2, s2)
        binding.tvPreviewCh2.setTextColor(if (s2 == ButtonCircleStyle.WHITE) darkText else lightText)

        val tok = app.prefs.intentBroadcastToken
        if (tok.isNotBlank()) {
            binding.tvBroadcastSub.text = "已开启 Token 校验（长度 ${tok.length} 位）"
            binding.tvBroadcastSub.setTextColor(ContextCompat.getColor(this, R.color.mj_dot_online))
        } else {
            binding.tvBroadcastSub.text = "未设置 Token（已默认拒绝外部广播）"
            binding.tvBroadcastSub.setTextColor(ContextCompat.getColor(this, R.color.mj_warn_amber))
        }

        refreshCarKeepAliveCard()
    }

    private fun refreshCarKeepAliveCard() {
        val showCar = app.prefs.carModeEnabled
        binding.tvCarKeepAliveHeader.visibility = if (showCar) View.VISIBLE else View.GONE
        binding.cardCarKeepAlive.visibility = if (showCar) View.VISIBLE else View.GONE
        if (!showCar) return

        val hasSyuMs = FytKeepAliveController.isSyuMsInstalled(this)
        val hasTopway = !hasSyuMs && TopwayCarPowerHelper.isTopwayServiceInstalled(this)
        binding.rowFytKeepAlive.visibility = if (hasSyuMs) View.VISIBLE else View.GONE
        binding.dividerFytKeepAlive.visibility = if (hasSyuMs) View.VISIBLE else View.GONE
        if (hasSyuMs) {
            suppressFytKeepAliveSwitch = true
            binding.swFytKeepAlive.isChecked = app.prefs.carFytWallpaperKeepAlive
            suppressFytKeepAliveSwitch = false
            binding.tvFytKeepAliveSub.text = if (app.prefs.carFytWallpaperKeepAlive) {
                "已激活免杀豁免 · 无需设为壁纸，ACC 熄火停扫"
            } else {
                "已关闭 · 休眠时可能被 com.syu.ms 强停"
            }
            binding.tvFytKeepAliveSub.setTextColor(
                ContextCompat.getColor(
                    this,
                    if (app.prefs.carFytWallpaperKeepAlive) R.color.mj_dot_online else R.color.mj_warn_amber
                )
            )
        }

        binding.rowCollapseOnReverse.visibility = if (hasTopway) View.VISIBLE else View.GONE
        binding.dividerCollapseOnReverse.visibility = if (hasTopway) View.VISIBLE else View.GONE
        if (hasTopway) {
            suppressCollapseOnReverseSwitch = true
            binding.swCollapseOnReverse.isChecked = app.prefs.floatingCollapseOnReverse
            suppressCollapseOnReverseSwitch = false
        }

        val batteryOk = isIgnoringBatteryOptimizations()
        binding.tvBatteryOptStatus.text = if (batteryOk) "已放行（后台不受 Doze 限制）" else "未放行 · 点击一键加入白名单"
        binding.tvBatteryOptStatus.setTextColor(
            ContextCompat.getColor(this, if (batteryOk) R.color.mj_dot_online else R.color.mj_warn_amber)
        )

        val showBgLoc = Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q
        binding.rowBgLocation.visibility = if (showBgLoc) View.VISIBLE else View.GONE
        binding.dividerBgLocation.visibility = if (showBgLoc) View.VISIBLE else View.GONE
        if (showBgLoc) {
            val bgOk = ContextCompat.checkSelfPermission(
                this,
                Manifest.permission.ACCESS_BACKGROUND_LOCATION
            ) == PackageManager.PERMISSION_GRANTED
            binding.tvBgLocationStatus.text = if (bgOk) "始终允许" else "仅前台 · 点击设为始终允许"
            binding.tvBgLocationStatus.setTextColor(
                ContextCompat.getColor(this, if (bgOk) R.color.mj_dot_online else R.color.mj_warn_amber)
            )
        }

        val vendor = detectVendorSettingsPackage()
        binding.tvVendorWhitelistSub.text = when {
            hasSyuMs -> "FYT 静态白名单内置于系统，请优先保持上方免杀豁免开启"
            hasTopway -> "检测到 Topway 车机，请将 $packageName 加入 /sdcard/.Tcfg/sleepKillPackage.cfg"
            vendor != null -> "已检测到车机设置 (${vendor.first}) · 点击跳转"
            else -> "点击打开应用详情设置 · 可复制包名 $packageName"
        }

        suppressCarBleWarmSwitch = true
        binding.swCarBleWarmReuse.isChecked = app.prefs.carBleWarmReuse
        suppressCarBleWarmSwitch = false
    }

    private fun isIgnoringBatteryOptimizations(): Boolean {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.M) return true
        val pm = getSystemService(Context.POWER_SERVICE) as? PowerManager ?: return true
        return try {
            pm.isIgnoringBatteryOptimizations(packageName)
        } catch (_: Exception) {
            false
        }
    }

    @SuppressLint("BatteryLife")
    private fun requestIgnoreBatteryOptimizations() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.M) return
        if (isIgnoringBatteryOptimizations()) {
            UiHelpers.showFeedback(this, "已在电池优化白名单中", FeedbackKind.SUCCESS)
            return
        }
        try {
            startActivity(
                Intent(
                    Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS,
                    Uri.parse("package:$packageName")
                )
            )
        } catch (_: Exception) {
            try {
                startActivity(Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS))
            } catch (_: Exception) {
                openAppDetailsSettings("请在电池/省电设置中将 MJGate 设为无限制")
            }
        }
    }

    private fun openAppDetailsSettings(tip: String) {
        try {
            startActivity(
                Intent(
                    Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                    Uri.parse("package:$packageName")
                )
            )
            UiHelpers.showFeedback(this, tip, FeedbackKind.INFO)
        } catch (_: Exception) {
            UiHelpers.showFeedback(this, "无法打开系统应用设置，请手动前往设置授权", FeedbackKind.WARN)
        }
    }

    private fun detectVendorSettingsPackage(): Pair<String, String>? {
        val candidates = listOf(
            "com.syu.settings" to "FYT 设置",
            "com.syu.carsettings" to "FYT 车机设置",
            "com.tw.carsettings" to "TS10S 车机设置",
            "com.ts.settings" to "Topway 设置",
            "com.ts.MainUI" to "Topway 主界面"
        )
        for ((pkg, label) in candidates) {
            try {
                if (packageManager.getLaunchIntentForPackage(pkg) != null) {
                    return pkg to label
                }
            } catch (_: Exception) {
            }
        }
        return null
    }

    private fun openVendorCarSettings() {
        val vendor = detectVendorSettingsPackage()
        if (vendor != null) {
            val launch = try {
                packageManager.getLaunchIntentForPackage(vendor.first)
            } catch (_: Exception) {
                null
            }
            if (launch != null) {
                try {
                    startActivity(launch)
                    return
                } catch (_: Exception) {
                }
            }
        }
        openAppDetailsSettings("未检测到厂商设置入口，已打开系统应用详情")
    }
}
