package com.mjgate.ui

import android.annotation.SuppressLint
import android.content.Intent
import android.content.res.ColorStateList
import android.os.Bundle
import android.view.MotionEvent
import android.view.View
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.lifecycle.lifecycleScope
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.mjgate.MJGateApp
import com.mjgate.R
import com.mjgate.databinding.ActivityCarDashboardBinding
import com.mjgate.model.GateDeviceProfile
import com.mjgate.model.GateIconCatalog
import com.mjgate.model.RelayMode
import com.mjgate.model.TransportLink
import com.mjgate.model.TransportMode
import com.mjgate.service.ProximityService
import com.mjgate.util.FeedbackKind
import com.mjgate.util.GateButtonFeedback
import com.mjgate.util.UiHelpers
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import org.json.JSONObject

class CarDashboardActivity : AppCompatActivity() {
    private lateinit var binding: ActivityCarDashboardBinding
    private val app by lazy { application as MJGateApp }
    private var holdJob: Job? = null
    private var feedbackResetJob: Job? = null
    private val inFlightChannels = HashSet<Int>()

    private val softApListener: (Boolean, String?) -> Unit = { _, _ ->
        runOnUiThread { updateDisconnectApButton() }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityCarDashboardBinding.inflate(layoutInflater)
        setContentView(binding.root)
        UiHelpers.applySystemBarInsets(this, binding.root)

        binding.btnCarSettings.setOnClickListener {
            startActivity(Intent(this, SettingsHubActivity::class.java))
        }
        binding.btnCarDiag.setOnClickListener {
            startActivity(Intent(this, DiagnosticsActivity::class.java))
        }
        binding.btnCarTransportMode.setOnClickListener { showTransportModePicker() }
        binding.btnCarDisconnectAp.setOnClickListener {
            UiHelpers.hapticTap(it)
            app.router.softAp.disconnectActive()
            updateDisconnectApButton()
            UiHelpers.showFeedback(this, "已断开临时热点", FeedbackKind.INFO)
        }
    }

    override fun onResume() {
        super.onResume()
        val dev = app.repo.getActiveDevice()
        if (dev == null) {
            startActivity(Intent(this, OnboardingActivity::class.java))
            finish()
            return
        }
        if (!app.prefs.carModeEnabled) {
            startActivity(
                Intent(this, MainActivity::class.java)
                    .addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP)
            )
            finish()
            return
        }

        renderTransportModePill()
        app.router.softAp.addSessionListener(softApListener)
        updateDisconnectApButton()
        ProximityService.refreshIfActive(this)

        app.router.warmUp(dev)
        binding.tvCarDeviceName.text = dev.displayName
        binding.tvCarCh1Title.text = dev.ch1Label
        binding.tvCarCh2Title.text = dev.ch2Label
        binding.ivCarCh1Icon.setImageResource(GateIconCatalog.resolveResId(dev.ch1Icon, 1))
        binding.ivCarCh2Icon.setImageResource(GateIconCatalog.resolveResId(dev.ch2Icon, 2))
        UiHelpers.applyChannelCircleStyle(binding.bgCarCh1Circle, binding.ivCarCh1Icon, dev.ch1Style)
        UiHelpers.applyChannelCircleStyle(binding.bgCarCh2Circle, binding.ivCarCh2Icon, dev.ch2Style)

        // Keep car panels calm and minimal when idle (no redundant mode/duration labels)
        binding.tvCarCh1Sub.visibility = View.GONE
        binding.tvCarCh2Sub.visibility = View.GONE

        val mode = app.prefs.transportMode
        val cached = app.repo.getLastLinkLabel()
        val ready = if (mode == TransportMode.AUTO) {
            app.router.probeManager.getFreshReadyLinks(dev, allowRemote = true).firstOrNull()
        } else {
            null
        }
        binding.tvCarLink.text = when {
            mode != TransportMode.AUTO -> "已锁定 ${mode.shortLabel}"
            app.router.softAp.isActive() -> "AP 保持中"
            ready != null -> "${ready.link.shortCode} 就绪"
            cached.isNotBlank() -> cached
            else -> "并行探测中"
        }
        binding.vCarDot.backgroundTintList = ColorStateList.valueOf(
            ContextCompat.getColor(
                this,
                when {
                    app.router.softAp.isActive() -> R.color.mj_warn_amber
                    ready?.link == TransportLink.REMOTE -> R.color.mj_ha_blue
                    ready != null -> R.color.mj_dot_online
                    else -> R.color.mj_text_muted
                }
            )
        )

        bindPanel(dev, 1, binding.panelCarCh1)
        bindPanel(dev, 2, binding.panelCarCh2)
    }

    override fun onPause() {
        super.onPause()
        app.router.softAp.removeSessionListener(softApListener)
        holdJob?.cancel()
        feedbackResetJob?.cancel()
        app.repo.getActiveDevice()?.let { dev ->
            GateButtonFeedback.restore(binding.bgCarCh1Circle, binding.ivCarCh1Icon, dev.ch1Style, animated = false)
            GateButtonFeedback.restore(binding.bgCarCh2Circle, binding.ivCarCh2Icon, dev.ch2Style, animated = false)
        }
    }

    override fun onDestroy() {
        holdJob?.cancel()
        feedbackResetJob?.cancel()
        GateButtonFeedback.cancelAll(binding.bgCarCh1Circle, binding.bgCarCh2Circle)
        super.onDestroy()
    }

    private fun channelCirclePair(ch: Int) =
        if (ch == 1) binding.bgCarCh1Circle to binding.ivCarCh1Icon
        else binding.bgCarCh2Circle to binding.ivCarCh2Icon

    private fun updateDisconnectApButton() {
        binding.btnCarDisconnectAp.visibility = if (app.router.softAp.isActive()) View.VISIBLE else View.GONE
    }

    private fun renderTransportModePill() {
        val mode = app.prefs.transportMode
        binding.btnCarTransportMode.text = mode.shortLabel
        binding.btnCarTransportMode.setTextColor(
            ContextCompat.getColor(
                this,
                if (mode == TransportMode.AUTO) R.color.mj_text_secondary else R.color.mj_text_primary
            )
        )
    }

    private fun showTransportModePicker() {
        val modes = TransportMode.values()
        val current = app.prefs.transportMode
        val labels = modes.map { m ->
            if (m == current) "${m.fullLabel}  (当前)" else m.fullLabel
        }.toTypedArray()
        MaterialAlertDialogBuilder(this)
            .setTitle("选择连接模式")
            .setItems(labels) { _, which ->
                val picked = modes[which]
                app.prefs.transportMode = picked
                if (picked != TransportMode.AUTO && picked != TransportMode.AP && app.router.softAp.isActive()) {
                    app.router.softAp.disconnectActive()
                }
                renderTransportModePill()
                updateDisconnectApButton()
                binding.tvCarLink.text = if (picked == TransportMode.AUTO) "自动调度" else "已锁定 ${picked.shortLabel}"
            }
            .show()
    }

    @SuppressLint("ClickableViewAccessibility")
    private fun bindPanel(dev: GateDeviceProfile, ch: Int, panel: View) {
        panel.setOnTouchListener(null)
        panel.setOnClickListener(null)
        val mode = if (ch == 1) dev.ch1Mode else dev.ch2Mode
        val label = if (ch == 1) dev.ch1Label else dev.ch2Label
        val style = if (ch == 1) dev.ch1Style else dev.ch2Style
        val (circle, icon) = channelCirclePair(ch)
        val subTv = if (ch == 1) binding.tvCarCh1Sub else binding.tvCarCh2Sub
        panel.setOnTouchListener { v, ev ->
            when (ev.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    UiHelpers.animatePress(v, true)
                    UiHelpers.hapticTap(v)
                    if (mode == RelayMode.MOMENTARY_HOLD) {
                        v.isPressed = true
                        holdJob?.cancel()
                        feedbackResetJob?.cancel()
                        GateButtonFeedback.showSending(circle, icon, style)
                        subTv.text = "长按吸合中"
                        subTv.visibility = View.VISIBLE
                        UiHelpers.crossfadeText(binding.tvCarFeedback, "$label · 长按吸合中...", R.color.mj_text_secondary)
                        holdJob = lifecycleScope.launch {
                            try {
                                app.router.executeCommand(dev, "relay_hold_start", JSONObject().put("ch", ch), allowSoftAp = false)
                                while (isActive) {
                                    delay(300L)
                                    app.router.executeCommand(dev, "relay_hold_ping", JSONObject().put("ch", ch), allowSoftAp = false)
                                }
                            } catch (e: CancellationException) {
                                throw e
                            } catch (_: Exception) {
                                GateButtonFeedback.showError(circle, icon, style)
                                subTv.visibility = View.GONE
                                UiHelpers.crossfadeText(binding.tvCarFeedback, "$label · 按住吸合已中断", R.color.mj_danger_coral)
                                scheduleCarFeedbackClear(2500L)
                            }
                        }
                        true
                    } else {
                        false
                    }
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    UiHelpers.animatePress(v, false)
                    if (mode == RelayMode.MOMENTARY_HOLD) {
                        v.isPressed = false
                        holdJob?.cancel()
                        GateButtonFeedback.restore(circle, icon, style)
                        subTv.visibility = View.GONE
                        lifecycleScope.launch {
                            try {
                                app.router.executeCommand(dev, "relay_hold_stop", JSONObject().put("ch", ch), allowSoftAp = false)
                            } catch (e: CancellationException) {
                                throw e
                            } catch (_: Exception) {
                            }
                        }
                        UiHelpers.crossfadeText(binding.tvCarFeedback, "$label · 已释放", R.color.mj_text_secondary)
                        scheduleCarFeedbackClear(1500L)
                        true
                    } else {
                        false
                    }
                }
                else -> mode == RelayMode.MOMENTARY_HOLD
            }
        }
        if (mode != RelayMode.MOMENTARY_HOLD) {
            panel.setOnClickListener { trigger(dev, ch, panel) }
        }
    }

    private fun scheduleCarFeedbackClear(delayMs: Long) {
        feedbackResetJob?.cancel()
        feedbackResetJob = lifecycleScope.launch {
            delay(delayMs)
            UiHelpers.crossfadeText(binding.tvCarFeedback, "", R.color.mj_text_secondary)
        }
    }

    private fun trigger(dev: GateDeviceProfile, ch: Int, panel: View) {
        if (!inFlightChannels.add(ch)) return
        feedbackResetJob?.cancel()
        val label = if (ch == 1) dev.ch1Label else dev.ch2Label
        val style = if (ch == 1) dev.ch1Style else dev.ch2Style
        val (circle, icon) = channelCirclePair(ch)
        GateButtonFeedback.showSending(circle, icon, style)
        UiHelpers.crossfadeText(binding.tvCarFeedback, "$label · 发送中...", R.color.mj_text_secondary)
        lifecycleScope.launch {
            try {
                val res = app.router.executeCommand(
                    profile = dev,
                    cmd = "relay_trigger",
                    args = JSONObject().put("ch", ch),
                    allowSoftAp = true,
                    allowRemote = true
                )
                updateDisconnectApButton()
                UiHelpers.hapticConfirm(panel)
                val rssiPart = if (res.link == TransportLink.BLE && res.rssi != null) " · ${res.rssi} dBm" else ""
                val apPart = if (res.link == TransportLink.AP && app.router.softAp.isActive()) " · 保持中" else ""
                binding.tvCarLink.text = "${res.link.shortCode}$rssiPart$apPart"
                val linkColorRes = when (res.link) {
                    TransportLink.LAN -> R.color.mj_dot_online
                    TransportLink.BLE -> R.color.mj_ha_blue
                    TransportLink.AP -> R.color.mj_ap_cyan
                    TransportLink.REMOTE -> R.color.mj_remote_lavender
                    TransportLink.OFFLINE -> R.color.mj_text_muted
                }
                binding.vCarDot.backgroundTintList = ColorStateList.valueOf(
                    ContextCompat.getColor(this@CarDashboardActivity, linkColorRes)
                )
                GateButtonFeedback.showSuccess(circle, icon, style, link = res.link)
                UiHelpers.crossfadeText(
                    binding.tvCarFeedback,
                    "✓ $label · ${res.link.shortCode} ${res.latencyMs}ms",
                    linkColorRes
                )
                scheduleCarFeedbackClear(1500L)
                com.mjgate.util.AppEventLog.record("CMD", "车机看板 CH$ch 成功 link=${res.link.shortCode} rtt=${res.latencyMs}ms")
                app.repo.setLastEventText("最近：${dev.keyLabel} · $label · ${res.link.shortCode} · ${res.latencyMs}ms")
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                val fe = com.mjgate.util.ErrorMessageFormatter.format(e)
                com.mjgate.util.AppEventLog.record("CMD", "车机看板 CH$ch 失败 code=${fe.code} raw=${e.message.orEmpty()}")
                UiHelpers.hapticReject(panel)
                if (fe.code == "ERR_COOLDOWN") {
                    GateButtonFeedback.showCooldownShake(circle, icon, style)
                    UiHelpers.crossfadeText(binding.tvCarFeedback, "$label · 冷却中，请稍候", R.color.mj_warn_amber)
                    scheduleCarFeedbackClear(1800L)
                } else {
                    GateButtonFeedback.showError(circle, icon, style)
                    UiHelpers.crossfadeText(binding.tvCarFeedback, fe.shortLine, R.color.mj_danger_coral)
                    scheduleCarFeedbackClear(3600L)
                }
            } finally {
                inFlightChannels.remove(ch)
            }
        }
    }
}
