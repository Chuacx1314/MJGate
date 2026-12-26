package com.mjgate.ui

import android.os.Bundle
import android.text.format.DateFormat
import android.view.Gravity
import android.view.View
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.lifecycle.lifecycleScope
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.mjgate.MJGateApp
import com.mjgate.R
import com.mjgate.databinding.ActivityAuditSecurityBinding
import com.mjgate.model.AuditLogEntry
import com.mjgate.util.AuditLogTimeFormatter
import com.mjgate.util.FeedbackKind
import com.mjgate.util.ResolvedAuditTime
import com.mjgate.util.SyncBannerController
import com.mjgate.util.UiHelpers
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import org.json.JSONObject

class AuditSecurityActivity : AppCompatActivity() {
    private lateinit var binding: ActivityAuditSecurityBinding
    private lateinit var syncBanner: SyncBannerController
    private val app by lazy { application as MJGateApp }

    private var allLogs: List<AuditLogEntry> = emptyList()
    private var resolvedTimes: List<ResolvedAuditTime> = emptyList()
    private var activeFilter = "ALL"
    private var suppressSwitch = false
    private var hasSyncedOnce = false
    private var loadJob: Job? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityAuditSecurityBinding.inflate(layoutInflater)
        setContentView(binding.root)
        UiHelpers.applySystemBarInsets(this, binding.root)

        syncBanner = SyncBannerController(binding.syncBannerInclude.root) {
            loadAll(fromPull = true)
        }
        UiHelpers.styleSwipeRefresh(binding.swipeAudit) {
            UiHelpers.hapticTap(binding.swipeAudit)
            loadAll(fromPull = true)
        }

        binding.btnBack.setOnClickListener { finish() }

        filterMap().forEach { (key, tv) ->
            tv.setOnClickListener {
                UiHelpers.hapticTap(it)
                activeFilter = key
                renderFilterBar()
                renderLogs()
            }
        }

        binding.swBtnLock.setOnCheckedChangeListener { _, checked ->
            if (!suppressSwitch) {
                pushPeriph(JSONObject().put("button_lock", checked)) {
                    suppressSwitch = true
                    binding.swBtnLock.isChecked = !checked
                    suppressSwitch = false
                }
            }
        }
        binding.swTtlLock.setOnCheckedChangeListener { _, checked ->
            if (!suppressSwitch) {
                pushPeriph(JSONObject().put("ttl_locked", checked)) {
                    suppressSwitch = true
                    binding.swTtlLock.isChecked = !checked
                    suppressSwitch = false
                }
            }
        }
        binding.swLedEnabled.setOnCheckedChangeListener { _, checked ->
            if (!suppressSwitch) {
                pushPeriph(JSONObject().put("led_enabled", checked)) {
                    suppressSwitch = true
                    binding.swLedEnabled.isChecked = !checked
                    suppressSwitch = false
                }
            }
        }
        binding.rowChangePin.setOnClickListener {
            UiHelpers.showTextInputDialog(
                this,
                "修改安装配对码",
                initial = "",
                hint = "输入 6~11 位数字",
                numericOnly = true,
                password = true
            ) { pin ->
                if (pin.length in 6..11) {
                    pushPeriph(JSONObject().put("setup_pin", pin))
                } else {
                    UiHelpers.hapticReject(binding.rowChangePin)
                    UiHelpers.showFeedback(this, "配对码长度须为 6~11 位", FeedbackKind.WARN)
                }
            }
        }
        binding.rowReboot.setOnClickListener {
            MaterialAlertDialogBuilder(this)
                .setTitle("重启门控设备")
                .setMessage("设备将在 800ms 后重启，期间短暂不可用。")
                .setNegativeButton("取消", null)
                .setPositiveButton("重启") { _, _ -> sendSimpleAdmin("reboot", "重启指令已发送") }
                .show()
        }
        binding.rowFactoryReset.setOnClickListener {
            MaterialAlertDialogBuilder(this)
                .setTitle("恢复出厂设置")
                .setMessage("警告：此操作将清空全部 16 槽位电子钥匙及网络配置并重启。")
                .setNegativeButton("取消", null)
                .setPositiveButton("确认清空") { _, _ ->
                    com.mjgate.util.SensitiveAuthHelper.requireAuth(
                        activity = this,
                        reason = "恢复门控出厂设置"
                    ) { sendSimpleAdmin("factory_reset", "已触发恢复出厂") }
                }
                .show()
        }

        renderFilterBar()
        loadAll(fromPull = false)

        if (intent.getBooleanExtra("scroll_security", false)) {
            binding.scrollAudit.post {
                binding.scrollAudit.smoothScrollTo(0, binding.tvSecurityHeader.top)
            }
        }
    }

    private fun filterMap(): List<Pair<String, TextView>> = listOf(
        "ALL" to binding.fltAll,
        "LAN" to binding.fltLan,
        "BLE" to binding.fltBle,
        "REM" to binding.fltRem,
        "AP" to binding.fltAp,
        "MQTT" to binding.fltMqtt,
        "BTN" to binding.fltBtn
    )

    private fun renderFilterBar() {
        filterMap().forEach { (key, tv) ->
            val active = key == activeFilter
            tv.setBackgroundResource(if (active) R.drawable.bg_pill_white else R.drawable.bg_pill_tonal)
            tv.setTextColor(ContextCompat.getColor(this, if (active) R.color.mj_on_white else R.color.mj_text_secondary))
        }
    }

    private fun showLogPlaceholder(message: String, onClick: (() -> Unit)? = null) {
        val container = binding.auditListContainer
        container.removeAllViews()
        container.addView(TextView(this).apply {
            text = message
            setTextColor(ContextCompat.getColor(context, R.color.mj_text_secondary))
            textSize = 13f
            gravity = Gravity.CENTER
            setPadding(
                UiHelpers.dp(context, 16),
                UiHelpers.dp(context, 22),
                UiHelpers.dp(context, 16),
                UiHelpers.dp(context, 22)
            )
            if (onClick != null) {
                isClickable = true
                isFocusable = true
                setOnClickListener { onClick() }
            }
        })
    }

    private fun loadAll(fromPull: Boolean) {
        val dev = app.repo.getActiveDevice() ?: run {
            if (fromPull) binding.swipeAudit.isRefreshing = false
            return
        }
        loadJob?.cancel()
        syncBanner.showLoading("正在同步操作记录...")
        if (!hasSyncedOnce) {
            showLogPlaceholder("正在同步操作记录...")
        }
        if (fromPull) app.router.invalidateProbes(dev.id)

        loadJob = lifecycleScope.launch {
            try {
                // Paginate logs_get (limit=16, up to 4 pages / 64 entries) for reliable LAN/BLE/Remote transfers
                val collected = ArrayList<AuditLogEntry>(64)
                var beforeSeq = 0L
                var lastLink = ""
                var lastMs = 0L
                for (page in 0 until 4) {
                    val args = JSONObject().put("limit", 16)
                    if (beforeSeq > 0L) args.put("before_seq", beforeSeq)
                    val curDev = app.repo.getActiveDevice() ?: dev
                    val logsRes = app.router.executeCommand(curDev, "logs_get", args, allowSoftAp = false)
                    lastLink = logsRes.link.shortCode
                    lastMs = logsRes.latencyMs
                    val batch = app.router.parseAuditLogs(logsRes.json)
                    if (batch.isEmpty()) break
                    collected.addAll(batch)
                    val hasMore = logsRes.json.optBoolean("has_more", false)
                    val nextSeq = logsRes.json.optLong("next_before_seq", 0L)
                    if (!hasMore || nextSeq <= 0L || collected.size >= 64) break
                    beforeSeq = nextSeq
                }
                allLogs = collected.take(64)
                val curDevForPing = app.repo.getActiveDevice() ?: dev
                val pingRes = try {
                    app.router.executeCommand(curDevForPing, "ping", allowSoftAp = false)
                } catch (e: CancellationException) {
                    throw e
                } catch (_: Exception) {
                    null
                }
                val syncNowMs = System.currentTimeMillis()
                val syncUptimeS = pingRes?.json?.optLong("uptime_s", -1L)?.takeIf { it > 0L }
                resolvedTimes = AuditLogTimeFormatter.resolveEntries(allLogs, syncUptimeS, syncNowMs)
                hasSyncedOnce = true
                renderLogs()

                val curDev = app.repo.getActiveDevice() ?: dev
                val pRes = app.router.executeCommand(curDev, "periph_get", allowSoftAp = false)
                val p = app.router.parsePeriphConfig(pRes.json)
                suppressSwitch = true
                binding.swBtnLock.isChecked = p.buttonLock
                binding.swTtlLock.isChecked = p.ttlLocked
                binding.swLedEnabled.isChecked = p.ledEnabled
                suppressSwitch = false

                syncBanner.showSynced(lastLink.ifBlank { pRes.link.shortCode }, lastMs.takeIf { it > 0 } ?: pRes.latencyMs)
                if (fromPull) {
                    UiHelpers.hapticConfirm(binding.swipeAudit)
                    UiHelpers.showFeedback(this@AuditSecurityActivity, "已同步操作记录 (${allLogs.size} 条)", FeedbackKind.SUCCESS)
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                syncBanner.showCachedError(e.message ?: "未连接")
                if (!hasSyncedOnce) {
                    showLogPlaceholder("读取失败，点此重试") { loadAll(fromPull = true) }
                }
                UiHelpers.hapticReject(binding.swipeAudit)
                UiHelpers.showFeedback(this@AuditSecurityActivity, "读取记录失败：${e.message}", FeedbackKind.ERROR)
            } finally {
                if (fromPull) binding.swipeAudit.isRefreshing = false
            }
        }
    }

    private fun renderLogs() {
        val container = binding.auditListContainer
        container.removeAllViews()
        val is24Hour = DateFormat.is24HourFormat(this)
        val paired = allLogs.mapIndexed { idx, entry ->
            entry to (resolvedTimes.getOrNull(idx) ?: ResolvedAuditTime(null, beforeReboot = false))
        }
        val filtered = if (activeFilter == "ALL") paired else paired.filter { it.first.src.equals(activeFilter, ignoreCase = true) }

        if (filtered.isEmpty()) {
            container.addView(TextView(this).apply {
                text = "暂无符合条件的操作记录"
                setTextColor(ContextCompat.getColor(context, R.color.mj_text_secondary))
                textSize = 13f
                gravity = Gravity.CENTER
                setPadding(UiHelpers.dp(context, 16), UiHelpers.dp(context, 22), UiHelpers.dp(context, 16), UiHelpers.dp(context, 22))
            })
            return
        }

        filtered.forEachIndexed { idx, (entry, resolved) ->
            if (idx > 0) {
                container.addView(View(this).apply {
                    layoutParams = LinearLayout.LayoutParams(
                        LinearLayout.LayoutParams.MATCH_PARENT,
                        UiHelpers.dp(context, 1)
                    ).apply {
                        marginStart = UiHelpers.dp(context, 18)
                        marginEnd = UiHelpers.dp(context, 18)
                    }
                    setBackgroundColor(ContextCompat.getColor(context, R.color.mj_divider))
                })
            }

            val isAlert = entry.action.contains("FAIL") || entry.action.contains("LOCKOUT") || entry.action.contains("DENY")
            val row = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding(UiHelpers.dp(context, 18), UiHelpers.dp(context, 14), UiHelpers.dp(context, 18), UiHelpers.dp(context, 14))
            }

            val icon = ImageView(this).apply {
                val sz = UiHelpers.dp(context, 18)
                layoutParams = LinearLayout.LayoutParams(sz, sz)
                setImageResource(
                    when {
                        isAlert -> R.drawable.ic_shield
                        entry.src == "BLE" -> R.drawable.ic_bluetooth
                        entry.src == "REM" -> R.drawable.ic_cloud
                        entry.src == "LAN" || entry.src == "AP" -> R.drawable.ic_wifi
                        else -> R.drawable.ic_history
                    }
                )
                imageTintList = ContextCompat.getColorStateList(
                    context,
                    if (isAlert) R.color.mj_danger_coral else R.color.mj_text_secondary
                )
            }

            val col = LinearLayout(this).apply {
                layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
                    marginStart = UiHelpers.dp(context, 14)
                }
                orientation = LinearLayout.VERTICAL
                val chLabel = when (entry.ch) { 1 -> "CH1"; 2 -> "CH2"; else -> "" }
                val actorPart = entry.actor.ifBlank { "SYS" }
                addView(TextView(context).apply {
                    text = listOf(actorPart, entry.action, chLabel).filter { it.isNotBlank() }.joinToString(" · ")
                    setTextColor(ContextCompat.getColor(context, R.color.mj_text_primary))
                    textSize = 14f
                })
                addView(TextView(context).apply {
                    layoutParams = LinearLayout.LayoutParams(
                        LinearLayout.LayoutParams.WRAP_CONTENT,
                        LinearLayout.LayoutParams.WRAP_CONTENT
                    ).apply { topMargin = UiHelpers.dp(context, 2) }
                    val timeLabel = AuditLogTimeFormatter.formatLabel(
                        resolved = resolved,
                        uptimeText = UiHelpers.formatUptime(entry.uptimeS),
                        is24Hour = is24Hour
                    )
                    text = "${entry.src} · $timeLabel" +
                        if (entry.detail.isNotBlank()) " · ${entry.detail}" else ""
                    setTextColor(
                        ContextCompat.getColor(
                            context,
                            if (isAlert) R.color.mj_danger_coral else R.color.mj_text_secondary
                        )
                    )
                    textSize = 12f
                })
            }

            row.addView(icon)
            row.addView(col)
            container.addView(row)
        }
    }

    private fun pushPeriph(args: JSONObject, onRollback: (() -> Unit)? = null) {
        val dev = app.repo.getActiveDevice() ?: return
        binding.swBtnLock.isEnabled = false
        binding.swTtlLock.isEnabled = false
        binding.swLedEnabled.isEnabled = false
        lifecycleScope.launch {
            try {
                val res = app.router.executeCommand(dev, "periph_set", args, allowSoftAp = false)
                UiHelpers.hapticConfirm(binding.scrollAudit)
                syncBanner.showSynced(res.link.shortCode, res.latencyMs)
                UiHelpers.showFeedback(this@AuditSecurityActivity, "安全设置已更新", FeedbackKind.SUCCESS)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                onRollback?.invoke()
                UiHelpers.hapticReject(binding.scrollAudit)
                UiHelpers.showFeedback(this@AuditSecurityActivity, "更新失败：${e.message}", FeedbackKind.ERROR)
            } finally {
                binding.swBtnLock.isEnabled = true
                binding.swTtlLock.isEnabled = true
                binding.swLedEnabled.isEnabled = true
            }
        }
    }

    private fun sendSimpleAdmin(cmd: String, okMsg: String) {
        val dev = app.repo.getActiveDevice() ?: return
        lifecycleScope.launch {
            try {
                app.router.executeCommand(dev, cmd, allowSoftAp = false)
                UiHelpers.hapticConfirm(binding.scrollAudit)
                UiHelpers.showFeedback(this@AuditSecurityActivity, okMsg, FeedbackKind.SUCCESS)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                UiHelpers.hapticReject(binding.scrollAudit)
                UiHelpers.showFeedback(this@AuditSecurityActivity, "操作失败：${e.message}", FeedbackKind.ERROR)
            }
        }
    }
}
