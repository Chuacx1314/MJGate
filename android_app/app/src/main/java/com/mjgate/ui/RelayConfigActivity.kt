package com.mjgate.ui

import android.content.res.ColorStateList
import android.os.Bundle
import android.view.Gravity
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import androidx.activity.OnBackPressedCallback
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.lifecycle.lifecycleScope
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.mjgate.MJGateApp
import com.mjgate.R
import com.mjgate.databinding.ActivityRelayConfigBinding
import com.mjgate.model.ButtonCircleStyle
import com.mjgate.model.GateIconCatalog
import com.mjgate.model.LinkageConfig
import com.mjgate.model.PowerPolicy
import com.mjgate.model.RelayAllConfig
import com.mjgate.model.RelayChannelConfig
import com.mjgate.model.RelayConfigValidator
import com.mjgate.model.RelayDirtyChecker
import com.mjgate.model.RelayMode
import com.mjgate.service.ProximityService
import com.mjgate.util.FeedbackKind
import com.mjgate.util.SaveButtonState
import com.mjgate.util.SyncBannerController
import com.mjgate.util.UiHelpers
import com.mjgate.widget.GateWidgetProvider
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import org.json.JSONObject

class RelayConfigActivity : AppCompatActivity() {
    private lateinit var binding: ActivityRelayConfigBinding
    private lateinit var syncBanner: SyncBannerController
    private val app by lazy { application as MJGateApp }

    private var selectedCh = 1
    private val channels = mutableListOf(
        RelayChannelConfig(1, "大门", RelayMode.INCHING, 500, 800, 0, 250, 60, PowerPolicy.FORCE_OFF),
        RelayChannelConfig(2, "单扇门", RelayMode.INCHING, 500, 800, 0, 250, 60, PowerPolicy.FORCE_OFF)
    )
    private val chIcons = mutableListOf(
        GateIconCatalog.DEFAULT_CH1_ICON,
        GateIconCatalog.DEFAULT_CH2_ICON
    )
    private val chStyles = mutableListOf(
        ButtonCircleStyle.WHITE,
        ButtonCircleStyle.WHITE
    )
    private var linkage = LinkageConfig(false, 1, 2, 1500, 30)

    private var loadedConfig: RelayAllConfig? = null
    private var loadedIcons: Pair<String, String> = GateIconCatalog.DEFAULT_CH1_ICON to GateIconCatalog.DEFAULT_CH2_ICON
    private var loadedStyles: Pair<ButtonCircleStyle, ButtonCircleStyle> = ButtonCircleStyle.WHITE to ButtonCircleStyle.WHITE
    private var initialFormChannels: List<RelayChannelConfig> = emptyList()
    private var initialFormLinkage: LinkageConfig = linkage
    private var suppressLinkageSwitch = false
    private var saveResetJob: Job? = null
    private var loadJob: Job? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityRelayConfigBinding.inflate(layoutInflater)
        setContentView(binding.root)
        UiHelpers.applySystemBarInsets(this, binding.root)

        app.repo.getActiveDevice()?.let { dev ->
            channels[0] = channels[0].copy(
                label = dev.ch1Label,
                mode = dev.ch1Mode,
                inchingMs = dev.ch1InchingMs,
                cooldownMs = dev.ch1CooldownMs,
                countdownSec = dev.ch1CountdownSec
            )
            channels[1] = channels[1].copy(
                label = dev.ch2Label,
                mode = dev.ch2Mode,
                inchingMs = dev.ch2InchingMs,
                cooldownMs = dev.ch2CooldownMs,
                countdownSec = dev.ch2CountdownSec
            )
            chIcons[0] = GateIconCatalog.normalize(dev.ch1Icon, 1)
            chIcons[1] = GateIconCatalog.normalize(dev.ch2Icon, 2)
            chStyles[0] = dev.ch1Style
            chStyles[1] = dev.ch2Style
        }

        syncBanner = SyncBannerController(binding.syncBannerInclude.root) {
            loadRemote(fromPull = true)
        }
        UiHelpers.styleSwipeRefresh(binding.swipeRelay) {
            UiHelpers.hapticTap(binding.swipeRelay)
            loadRemote(fromPull = true)
        }

        loadedIcons = chIcons[0] to chIcons[1]
        loadedStyles = chStyles[0] to chStyles[1]
        initialFormChannels = channels.toList()
        initialFormLinkage = linkage

        binding.btnBack.setOnClickListener { handleBack() }
        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() = handleBack()
        })
        binding.btnSave.setOnClickListener { saveCurrentConfig() }

        binding.tabCh1.setOnClickListener {
            stashLabel()
            selectedCh = 1
            render()
        }
        binding.tabCh2.setOnClickListener {
            stashLabel()
            selectedCh = 2
            render()
        }

        binding.btnStyleWhite.setOnClickListener {
            UiHelpers.hapticTap(it)
            chStyles[selectedCh - 1] = ButtonCircleStyle.WHITE
            renderIconGrid()
        }
        binding.btnStyleDark.setOnClickListener {
            UiHelpers.hapticTap(it)
            chStyles[selectedCh - 1] = ButtonCircleStyle.DARK
            renderIconGrid()
        }

        modeViews().forEach { (mode, pair) ->
            pair.first.setOnClickListener {
                updateCurrent { it.copy(mode = mode) }
                renderModeGrid(mode)
            }
        }

        binding.polForceOff.setOnClickListener { updatePolicy(PowerPolicy.FORCE_OFF) }
        binding.polRestore.setOnClickListener { updatePolicy(PowerPolicy.RESTORE) }
        binding.polOn.setOnClickListener { updatePolicy(PowerPolicy.ON) }

        binding.rowInchingMs.setOnClickListener {
            editNumber("点动时长 (100~60000 ms)", current().inchingMs) { v ->
                updateCurrent { it.copy(inchingMs = v.coerceIn(100, 60000)) }; render()
            }
        }
        binding.rowCooldownMs.setOnClickListener {
            editNumber("防连击冷却 (0~10000 ms)", current().cooldownMs) { v ->
                updateCurrent { it.copy(cooldownMs = v.coerceIn(0, 10000)) }; render()
            }
        }
        binding.rowMaxOnSec.setOnClickListener {
            editNumber("最长通电保护 (秒, 0=不限)", current().maxOnSec) { v ->
                updateCurrent { it.copy(maxOnSec = v.coerceAtLeast(0)) }; render()
            }
        }
        binding.rowInterlockDead.setOnClickListener {
            editNumber("互锁死区延时 (50~5000 ms)", current().interlockDeadMs) { v ->
                updateCurrent { it.copy(interlockDeadMs = v.coerceIn(50, 5000)) }; render()
            }
        }
        binding.rowCountdownSec.setOnClickListener {
            editNumber("倒计时时长 (1~86400 秒)", current().countdownSec) { v ->
                updateCurrent { it.copy(countdownSec = v.coerceIn(1, 86400)) }; render()
            }
        }

        binding.swLinkage.setOnCheckedChangeListener { _, checked ->
            if (!suppressLinkageSwitch) {
                linkage = linkage.copy(enabled = checked)
            }
        }
        binding.rowLinkDir.setOnClickListener {
            val opts = arrayOf("CH1 → CH2", "CH2 → CH1")
            MaterialAlertDialogBuilder(this)
                .setTitle("联动方向")
                .setItems(opts) { _, which ->
                    linkage = if (which == 0) linkage.copy(triggerCh = 1, targetCh = 2)
                    else linkage.copy(triggerCh = 2, targetCh = 1)
                    render()
                }
                .show()
        }
        binding.rowLinkDelay.setOnClickListener {
            editNumber("联动触发延时 (0~60000 ms)", linkage.delayMs) { v ->
                linkage = linkage.copy(delayMs = v.coerceIn(0, 60000)); render()
            }
        }
        binding.rowLinkAutoOff.setOnClickListener {
            editNumber("目标自动关闭 (秒, 0=按目标模式)", linkage.targetOffSec) { v ->
                linkage = linkage.copy(targetOffSec = v.coerceIn(0, 86400)); render()
            }
        }

        render()
        loadRemote(fromPull = false)
    }

    private fun handleBack() {
        stashLabel()
        val diff = RelayDirtyChecker.compute(
            loadedConfig = loadedConfig,
            loadedIcons = loadedIcons,
            loadedStyles = loadedStyles,
            initialFormChannels = initialFormChannels,
            initialFormLinkage = initialFormLinkage,
            currentChannels = channels.toList(),
            currentLinkage = linkage,
            currentIcons = chIcons[0] to chIcons[1],
            currentStyles = chStyles[0] to chStyles[1]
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

    private fun current(): RelayChannelConfig = channels[selectedCh - 1]

    private fun updateCurrent(transform: (RelayChannelConfig) -> RelayChannelConfig) {
        channels[selectedCh - 1] = transform(channels[selectedCh - 1])
    }

    private fun stashLabel() {
        val text = binding.etChannelLabel.text.toString().trim()
        if (text.isNotEmpty()) updateCurrent { it.copy(label = text) }
    }

    private fun updatePolicy(p: PowerPolicy) {
        updateCurrent { it.copy(powerPolicy = p) }
        renderPolicy(p)
    }

    private fun editNumber(title: String, initial: Int, onDone: (Int) -> Unit) {
        UiHelpers.showTextInputDialog(this, title, initial.toString(), numericOnly = true) { s ->
            val v = s.toIntOrNull()
            if (v != null) onDone(v)
        }
    }

    private fun renderIconGrid() {
        val container = binding.iconGridContainer
        container.removeAllViews()
        val selectedId = GateIconCatalog.normalize(chIcons[selectedCh - 1], selectedCh)
        val selectedStyle = chStyles[selectedCh - 1]
        val darkTint = ContextCompat.getColor(this, R.color.mj_on_white)
        val lightTint = ContextCompat.getColor(this, R.color.mj_text_primary)
        val labelColor = ContextCompat.getColor(this, R.color.mj_text_secondary)

        val wActive = selectedStyle == ButtonCircleStyle.WHITE
        binding.btnStyleWhite.setBackgroundResource(if (wActive) R.drawable.bg_pill_white else 0)
        binding.btnStyleWhite.setTextColor(if (wActive) darkTint else labelColor)
        binding.btnStyleDark.setBackgroundResource(if (!wActive) R.drawable.bg_pill_tonal else 0)
        binding.btnStyleDark.setTextColor(if (!wActive) lightTint else labelColor)

        GateIconCatalog.items.chunked(4).forEachIndexed { rIdx, rowItems ->
            val row = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                ).apply {
                    if (rIdx > 0) topMargin = UiHelpers.dp(context, 10)
                }
            }
            rowItems.forEach { item ->
                val active = item.id == selectedId
                val col = LinearLayout(this).apply {
                    layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
                    orientation = LinearLayout.VERTICAL
                    gravity = Gravity.CENTER_HORIZONTAL
                    isClickable = true
                    isFocusable = true
                    setOnClickListener {
                        UiHelpers.hapticTap(it)
                        chIcons[selectedCh - 1] = item.id
                        renderIconGrid()
                    }
                }
                val sz = UiHelpers.dp(this, 44)
                val circle = FrameLayout(this).apply {
                    layoutParams = LinearLayout.LayoutParams(sz, sz)
                    val iconV = ImageView(context).apply {
                        val isz = UiHelpers.dp(context, 20)
                        layoutParams = FrameLayout.LayoutParams(isz, isz, Gravity.CENTER)
                        setImageResource(item.resId)
                    }
                    if (active) {
                        UiHelpers.applyChannelCircleStyle(this, iconV, selectedStyle)
                    } else {
                        setBackgroundResource(R.drawable.bg_circle_tonal)
                        iconV.imageTintList = ColorStateList.valueOf(labelColor)
                    }
                    addView(iconV)
                }
                col.addView(circle)
                col.addView(TextView(this).apply {
                    text = item.label
                    textSize = 10f
                    setTextColor(if (active) lightTint else labelColor)
                    gravity = Gravity.CENTER
                    layoutParams = LinearLayout.LayoutParams(
                        LinearLayout.LayoutParams.WRAP_CONTENT,
                        LinearLayout.LayoutParams.WRAP_CONTENT
                    ).apply { topMargin = UiHelpers.dp(context, 4) }
                })
                row.addView(col)
            }
            if (rowItems.size < 4) {
                repeat(4 - rowItems.size) {
                    row.addView(android.view.View(this).apply {
                        layoutParams = LinearLayout.LayoutParams(0, 1, 1f)
                    })
                }
            }
            container.addView(row)
        }
    }

    private fun modeViews(): List<Pair<RelayMode, Triple<LinearLayout, TextView, TextView>>> = listOf(
        RelayMode.INCHING to Triple(binding.modeInching, binding.tvModeInchingTitle, binding.tvModeInchingSub),
        RelayMode.LATCH to Triple(binding.modeLatch, binding.tvModeLatchTitle, binding.tvModeLatchSub),
        RelayMode.MOMENTARY_HOLD to Triple(binding.modeHold, binding.tvModeHoldTitle, binding.tvModeHoldSub),
        RelayMode.INTERLOCK to Triple(binding.modeInterlock, binding.tvModeInterlockTitle, binding.tvModeInterlockSub),
        RelayMode.LINKAGE to Triple(binding.modeLinkage, binding.tvModeLinkageTitle, binding.tvModeLinkageSub),
        RelayMode.COUNTDOWN to Triple(binding.modeCountdown, binding.tvModeCountdownTitle, binding.tvModeCountdownSub)
    )

    private fun renderModeGrid(selected: RelayMode) {
        val dark = ContextCompat.getColor(this, R.color.mj_on_white)
        val light = ContextCompat.getColor(this, R.color.mj_text_primary)
        val subLight = ContextCompat.getColor(this, R.color.mj_text_secondary)
        val subDark = ContextCompat.getColor(this, R.color.mj_text_muted)
        modeViews().forEach { (m, triple) ->
            val active = (m == selected)
            triple.first.setBackgroundResource(if (active) R.drawable.bg_tile_white else R.drawable.bg_tile_tonal)
            triple.second.setTextColor(if (active) dark else light)
            triple.third.setTextColor(if (active) subDark else subLight)
        }
    }

    private fun renderPolicy(policy: PowerPolicy) {
        val items = listOf(
            PowerPolicy.FORCE_OFF to binding.polForceOff,
            PowerPolicy.RESTORE to binding.polRestore,
            PowerPolicy.ON to binding.polOn
        )
        items.forEach { (p, tv) ->
            val on = p == policy
            tv.setBackgroundResource(if (on) R.drawable.bg_pill_white else 0)
            tv.setTextColor(ContextCompat.getColor(this, if (on) R.color.mj_on_white else R.color.mj_text_secondary))
        }
    }

    private fun render() {
        binding.tabCh1.text = "CH1 ${channels[0].label}"
        binding.tabCh2.text = "CH2 ${channels[1].label}"
        binding.tabCh1.setBackgroundResource(if (selectedCh == 1) R.drawable.bg_pill_tonal else 0)
        binding.tabCh1.setTextColor(ContextCompat.getColor(this, if (selectedCh == 1) R.color.mj_text_primary else R.color.mj_text_secondary))
        binding.tabCh2.setBackgroundResource(if (selectedCh == 2) R.drawable.bg_pill_tonal else 0)
        binding.tabCh2.setTextColor(ContextCompat.getColor(this, if (selectedCh == 2) R.color.mj_text_primary else R.color.mj_text_secondary))

        val c = current()
        binding.etChannelLabel.setText(c.label)
        renderIconGrid()
        renderModeGrid(c.mode)
        binding.tvInchingMs.text = "${c.inchingMs} ms"
        binding.tvCooldownMs.text = "${c.cooldownMs} ms"
        binding.tvMaxOnSec.text = if (c.maxOnSec == 0) "不限" else "${c.maxOnSec} 秒"
        binding.tvInterlockDead.text = "${c.interlockDeadMs} ms"
        binding.tvCountdownSec.text = "${c.countdownSec} 秒"
        renderPolicy(c.powerPolicy)

        suppressLinkageSwitch = true
        binding.swLinkage.isChecked = linkage.enabled
        suppressLinkageSwitch = false
        binding.tvLinkDir.text = "CH${linkage.triggerCh} → CH${linkage.targetCh}"
        binding.tvLinkDelay.text = "${linkage.delayMs} ms"
        binding.tvLinkAutoOff.text = if (linkage.targetOffSec == 0) "按目标模式" else "${linkage.targetOffSec} 秒"
    }

    private fun loadRemote(fromPull: Boolean) {
        val dev = app.repo.getActiveDevice() ?: run {
            if (fromPull) binding.swipeRelay.isRefreshing = false
            return
        }
        loadJob?.cancel()
        syncBanner.showLoading("正在从门控同步继电器配置...")
        if (fromPull) app.router.invalidateProbes(dev.id)

        loadJob = lifecycleScope.launch {
            try {
                val res = app.router.executeCommand(dev, "relay_config_get", allowSoftAp = false)
                val cfg = app.router.parseRelayConfig(res.json)
                if (cfg.channels.size >= 2) {
                    channels[0] = cfg.channels[0]
                    channels[1] = cfg.channels[1]
                }
                linkage = cfg.linkage
                loadedConfig = RelayAllConfig(channels.toList(), linkage)
                initialFormChannels = channels.toList()
                initialFormLinkage = linkage
                render()
                syncBanner.showSynced(res.link.shortCode, res.latencyMs)
                if (fromPull) {
                    UiHelpers.hapticConfirm(binding.swipeRelay)
                    UiHelpers.showFeedback(this@RelayConfigActivity, "已同步最新继电器配置", FeedbackKind.SUCCESS)
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                syncBanner.showCachedError(e.message ?: "未连接")
                if (fromPull) {
                    UiHelpers.hapticReject(binding.swipeRelay)
                    UiHelpers.showFeedback(this@RelayConfigActivity, "读取配置失败：${e.message}", FeedbackKind.ERROR)
                }
            } finally {
                if (fromPull) binding.swipeRelay.isRefreshing = false
            }
        }
    }

    private fun buildChannelArgs(c: RelayChannelConfig, includeLinkage: Boolean): JSONObject = JSONObject().apply {
        put("ch", c.ch)
        put("label", c.label)
        put("mode", c.mode.wireName)
        put("inching_ms", c.inchingMs)
        put("cooldown_ms", c.cooldownMs)
        put("max_on_sec", c.maxOnSec)
        put("interlock_dead_ms", c.interlockDeadMs)
        put("countdown_sec", c.countdownSec)
        put("power_policy", c.powerPolicy.wireName)
        if (includeLinkage) {
            put("linkage", JSONObject().apply {
                put("enabled", linkage.enabled)
                put("trigger_ch", linkage.triggerCh)
                put("target_ch", linkage.targetCh)
                put("delay_ms", linkage.delayMs)
                put("target_off_sec", linkage.targetOffSec)
            })
        }
    }

    private fun saveCurrentConfig() {
        stashLabel()
        val dev = app.repo.getActiveDevice() ?: return
        RelayConfigValidator.validate(channels[0])?.let {
            UiHelpers.hapticReject(binding.btnSave)
            UiHelpers.showFeedback(this, "CH1：$it", FeedbackKind.WARN)
            return
        }
        RelayConfigValidator.validate(channels[1])?.let {
            UiHelpers.hapticReject(binding.btnSave)
            UiHelpers.showFeedback(this, "CH2：$it", FeedbackKind.WARN)
            return
        }
        RelayConfigValidator.validate(linkage)?.let {
            UiHelpers.hapticReject(binding.btnSave)
            UiHelpers.showFeedback(this, it, FeedbackKind.WARN)
            return
        }

        val diff = RelayDirtyChecker.compute(
            loadedConfig = loadedConfig,
            loadedIcons = loadedIcons,
            loadedStyles = loadedStyles,
            initialFormChannels = initialFormChannels,
            initialFormLinkage = initialFormLinkage,
            currentChannels = channels.toList(),
            currentLinkage = linkage,
            currentIcons = chIcons[0] to chIcons[1],
            currentStyles = chStyles[0] to chStyles[1]
        )

        if (!diff.hasAnyChange) {
            UiHelpers.showFeedback(this, "未检测到修改", FeedbackKind.INFO)
            return
        }

        if (diff.deviceAttemptedWhileUnsynced) {
            UiHelpers.hapticReject(binding.btnSave)
            UiHelpers.showFeedback(this, "尚未从门控同步最新继电器配置，为防覆盖请先下拉刷新", FeedbackKind.WARN)
            return
        }

        saveResetJob?.cancel()
        UiHelpers.hapticTap(binding.btnSave)
        UiHelpers.setSaveButtonState(binding.btnSave, SaveButtonState.SAVING, lifecycleScope)

        if (diff.iconChanged) {
            val latestLocal = app.repo.getActiveDevice() ?: dev
            app.repo.upsertDevice(
                latestLocal.copy(
                    ch1Icon = chIcons[0],
                    ch2Icon = chIcons[1],
                    ch1Style = chStyles[0],
                    ch2Style = chStyles[1]
                )
            )
            loadedIcons = chIcons[0] to chIcons[1]
            loadedStyles = chStyles[0] to chStyles[1]
            GateWidgetProvider.refreshAll(this)
            ProximityService.refreshIfActive(this)
        }

        val needHardwarePush = diff.ch1Changed || diff.ch2Changed || diff.linkageChanged
        if (!needHardwarePush) {
            saveResetJob = UiHelpers.setSaveButtonState(binding.btnSave, SaveButtonState.SAVED, lifecycleScope)
            UiHelpers.hapticConfirm(binding.btnSave)
            syncBanner.showLocalSaved("已仅保存本机按钮样式")
            UiHelpers.showFeedback(this, "已仅保存本机按钮样式", FeedbackKind.SUCCESS)
            return
        }

        lifecycleScope.launch {
            try {
                var lastLink = ""
                var lastMs = 0L

                if (diff.ch1Changed) {
                    val res1 = app.router.executeCommand(
                        dev,
                        "relay_config_set",
                        buildChannelArgs(channels[0], includeLinkage = false),
                        allowSoftAp = false
                    )
                    lastLink = res1.link.shortCode
                    lastMs = res1.latencyMs
                }

                if (diff.ch2Changed || diff.linkageChanged) {
                    val latestMid = app.repo.getActiveDevice() ?: dev
                    val res2 = app.router.executeCommand(
                        latestMid,
                        "relay_config_set",
                        buildChannelArgs(channels[1], includeLinkage = diff.linkageChanged),
                        allowSoftAp = false
                    )
                    lastLink = res2.link.shortCode
                    lastMs = res2.latencyMs
                }

                // Re-fetch latest profile AFTER commands so lastSentCounter is never rolled back
                val latest = app.repo.getActiveDevice() ?: dev
                app.repo.upsertDevice(
                    latest.copy(
                        ch1Label = channels[0].label,
                        ch2Label = channels[1].label,
                        ch1Icon = chIcons[0],
                        ch2Icon = chIcons[1],
                        ch1Style = chStyles[0],
                        ch2Style = chStyles[1],
                        ch1Mode = channels[0].mode,
                        ch2Mode = channels[1].mode,
                        ch1InchingMs = channels[0].inchingMs,
                        ch2InchingMs = channels[1].inchingMs,
                        ch1CooldownMs = channels[0].cooldownMs,
                        ch2CooldownMs = channels[1].cooldownMs,
                        ch1CountdownSec = channels[0].countdownSec,
                        ch2CountdownSec = channels[1].countdownSec
                    )
                )
                loadedConfig = RelayAllConfig(channels.toList(), linkage)
                initialFormChannels = channels.toList()
                initialFormLinkage = linkage
                GateWidgetProvider.refreshAll(this@RelayConfigActivity)
                ProximityService.refreshIfActive(this@RelayConfigActivity)

                saveResetJob = UiHelpers.setSaveButtonState(binding.btnSave, SaveButtonState.SAVED, lifecycleScope)
                UiHelpers.hapticConfirm(binding.btnSave)
                syncBanner.showSynced(lastLink, lastMs)
                UiHelpers.showFeedback(
                    this@RelayConfigActivity,
                    "已保存至门控设备 · $lastLink ${lastMs}ms",
                    FeedbackKind.SUCCESS
                )
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                UiHelpers.setSaveButtonState(binding.btnSave, SaveButtonState.RETRY, lifecycleScope)
                UiHelpers.hapticReject(binding.btnSave)
                UiHelpers.showFeedback(this@RelayConfigActivity, "保存失败：${e.message}", FeedbackKind.ERROR)
            }
        }
    }
}
