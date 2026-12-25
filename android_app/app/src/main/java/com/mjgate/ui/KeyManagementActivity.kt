package com.mjgate.ui

import android.content.Intent
import android.os.Bundle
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
import com.mjgate.databinding.ActivityKeyManagementBinding
import com.mjgate.model.GateDeviceProfile
import com.mjgate.model.KeyRole
import com.mjgate.model.KeySlotInfo
import com.mjgate.transport.CamProxyAdminClient
import com.mjgate.util.AppEventLog
import com.mjgate.util.FeedbackKind
import com.mjgate.util.SyncBannerController
import com.mjgate.util.UiHelpers
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import org.json.JSONObject

class KeyManagementActivity : AppCompatActivity() {
    private lateinit var binding: ActivityKeyManagementBinding
    private lateinit var syncBanner: SyncBannerController
    private val app by lazy { application as MJGateApp }
    private var hasSyncedOnce = false
    private var loadJob: Job? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityKeyManagementBinding.inflate(layoutInflater)
        setContentView(binding.root)
        UiHelpers.applySystemBarInsets(this, binding.root)

        syncBanner = SyncBannerController(binding.syncBannerInclude.root) {
            loadKeys(fromPull = true)
        }
        UiHelpers.styleSwipeRefresh(binding.swipeKeys) {
            UiHelpers.hapticTap(binding.swipeKeys)
            loadKeys(fromPull = true)
        }

        binding.btnBack.setOnClickListener { finish() }
        binding.btnIssueKey.setOnClickListener { showIssueKeyDialog() }
        binding.btnResetAllCounts.setOnClickListener { confirmResetCounts(slot = null) }
    }

    override fun onResume() {
        super.onResume()
        loadKeys(fromPull = false)
    }

    private fun showPlaceholder(message: String, onClick: (() -> Unit)? = null) {
        val container = binding.keyListContainer
        container.removeAllViews()
        container.addView(TextView(this).apply {
            text = message
            setTextColor(ContextCompat.getColor(context, R.color.mj_text_secondary))
            textSize = 14f
            gravity = Gravity.CENTER
            setPadding(
                UiHelpers.dp(context, 18),
                UiHelpers.dp(context, 24),
                UiHelpers.dp(context, 18),
                UiHelpers.dp(context, 24)
            )
            if (onClick != null) {
                isClickable = true
                isFocusable = true
                setOnClickListener { onClick() }
            }
        })
    }

    private fun loadKeys(fromPull: Boolean) {
        val dev = app.repo.getActiveDevice() ?: run {
            if (fromPull) binding.swipeKeys.isRefreshing = false
            return
        }
        loadJob?.cancel()
        syncBanner.showLoading("正在同步钥匙列表...")
        if (!hasSyncedOnce) {
            binding.tvKeyQuota.text = "正在同步..."
            showPlaceholder("正在同步钥匙列表...")
        }
        if (fromPull) app.router.invalidateProbes(dev.id)

        loadJob = lifecycleScope.launch {
            try {
                val res = app.router.executeCommand(dev, "key_list", allowSoftAp = false)
                val keys = app.router.parseKeys(res.json)
                hasSyncedOnce = true
                renderKeys(keys)
                syncBanner.showSynced(res.link.shortCode, res.latencyMs)
                if (fromPull) {
                    UiHelpers.hapticConfirm(binding.swipeKeys)
                    UiHelpers.showFeedback(this@KeyManagementActivity, "已同步钥匙列表 (${keys.size}/16)", FeedbackKind.SUCCESS)
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                syncBanner.showCachedError(e.message ?: "未连接")
                if (!hasSyncedOnce) {
                    binding.tvKeyQuota.text = "同步失败"
                    showPlaceholder("同步失败，点此重试") { loadKeys(fromPull = true) }
                }
                if (fromPull || !hasSyncedOnce) {
                    UiHelpers.hapticReject(binding.swipeKeys)
                    UiHelpers.showFeedback(this@KeyManagementActivity, "读取钥匙列表失败：${e.message}", FeedbackKind.ERROR)
                }
            } finally {
                if (fromPull) binding.swipeKeys.isRefreshing = false
            }
        }
    }

    private fun renderKeys(keys: List<KeySlotInfo>) {
        binding.tvKeyQuota.text = "已分配 ${keys.size} / 16 个槽位"
        val container = binding.keyListContainer
        container.removeAllViews()

        if (keys.isEmpty()) {
            val empty = TextView(this).apply {
                text = "暂无已读取的钥匙记录"
                setTextColor(ContextCompat.getColor(context, R.color.mj_text_secondary))
                textSize = 14f
                setPadding(UiHelpers.dp(context, 18), UiHelpers.dp(context, 24), UiHelpers.dp(context, 18), UiHelpers.dp(context, 24))
                gravity = Gravity.CENTER
            }
            container.addView(empty)
            return
        }

        keys.forEachIndexed { idx, slot ->
            if (idx > 0) {
                val div = View(this).apply {
                    layoutParams = LinearLayout.LayoutParams(
                        LinearLayout.LayoutParams.MATCH_PARENT,
                        UiHelpers.dp(context, 1)
                    ).apply {
                        marginStart = UiHelpers.dp(context, 18)
                        marginEnd = UiHelpers.dp(context, 18)
                    }
                    setBackgroundColor(ContextCompat.getColor(context, R.color.mj_divider))
                }
                container.addView(div)
            }

            val row = LinearLayout(this).apply {
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                )
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding(UiHelpers.dp(context, 18), UiHelpers.dp(context, 16), UiHelpers.dp(context, 14), UiHelpers.dp(context, 16))
            }

            val iconWrap = LinearLayout(this).apply {
                val sz = UiHelpers.dp(context, 40)
                layoutParams = LinearLayout.LayoutParams(sz, sz)
                gravity = Gravity.CENTER
                setBackgroundResource(R.drawable.bg_circle_tonal)
                addView(ImageView(context).apply {
                    val isz = UiHelpers.dp(context, 18)
                    layoutParams = LinearLayout.LayoutParams(isz, isz)
                    setImageResource(R.drawable.ic_key)
                })
            }

            val textCol = LinearLayout(this).apply {
                layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
                    marginStart = UiHelpers.dp(context, 14)
                }
                orientation = LinearLayout.VERTICAL
            }

            val topLine = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                addView(TextView(context).apply {
                    text = slot.name
                    setTextColor(ContextCompat.getColor(context, R.color.mj_text_primary))
                    textSize = 15f
                })
                addView(TextView(context).apply {
                    layoutParams = LinearLayout.LayoutParams(
                        LinearLayout.LayoutParams.WRAP_CONTENT,
                        LinearLayout.LayoutParams.WRAP_CONTENT
                    ).apply { marginStart = UiHelpers.dp(context, 8) }
                    text = "${slot.role.displayName()} · Slot ${slot.slotId}"
                    setTextColor(ContextCompat.getColor(context, R.color.mj_text_secondary))
                    textSize = 11f
                    setBackgroundResource(R.drawable.bg_pill_tonal)
                    setPadding(UiHelpers.dp(context, 8), UiHelpers.dp(context, 2), UiHelpers.dp(context, 8), UiHelpers.dp(context, 2))
                })
            }

            val sub = TextView(this).apply {
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                ).apply { topMargin = UiHelpers.dp(context, 4) }
                text = if (slot.slotId == 0) "主管理员钥匙 · 已使用 ${slot.useCount} 次"
                else "已使用 ${slot.useCount} 次"
                setTextColor(ContextCompat.getColor(context, R.color.mj_text_secondary))
                textSize = 12f
            }

            textCol.addView(topLine)
            textCol.addView(sub)

            val trail = ImageView(this).apply {
                val sz = UiHelpers.dp(context, 36)
                layoutParams = LinearLayout.LayoutParams(sz, sz)
                val p = UiHelpers.dp(context, 8)
                setPadding(p, p, p, p)
                setImageResource(R.drawable.ic_more)
                imageTintList = ContextCompat.getColorStateList(context, R.color.mj_text_secondary)
                isClickable = true
                isFocusable = true
                setOnClickListener { showSlotMenu(slot) }
            }

            row.addView(iconWrap)
            row.addView(textCol)
            row.addView(trail)
            container.addView(row)
        }
    }

    private fun showSlotMenu(slot: KeySlotInfo) {
        val actions = if (slot.slotId == 0) {
            arrayOf("清零使用次数")
        } else {
            arrayOf("重命名", "清零使用次数", "吊销此钥匙")
        }
        MaterialAlertDialogBuilder(this)
            .setTitle("${slot.name} (Slot ${slot.slotId})")
            .setItems(actions) { _, which ->
                val dev = app.repo.getActiveDevice() ?: return@setItems
                val chosen = actions[which]
                when (chosen) {
                    "清零使用次数" -> confirmResetCounts(slot)
                    "重命名" -> {
                        UiHelpers.showTextInputDialog(this, "重命名钥匙", slot.name) { newName ->
                            if (newName.isBlank()) return@showTextInputDialog
                            lifecycleScope.launch {
                                try {
                                    app.router.executeCommand(
                                        dev, "key_rename",
                                        JSONObject().put("slot_id", slot.slotId).put("name", newName),
                                        allowSoftAp = false
                                    )
                                    UiHelpers.hapticConfirm(binding.keyListContainer)
                                    UiHelpers.showFeedback(this@KeyManagementActivity, "钥匙已重命名", FeedbackKind.SUCCESS)
                                    loadKeys(fromPull = false)
                                } catch (e: CancellationException) {
                                    throw e
                                } catch (e: Exception) {
                                    UiHelpers.hapticReject(binding.keyListContainer)
                                    UiHelpers.showFeedback(this@KeyManagementActivity, "重命名失败：${e.message}", FeedbackKind.ERROR)
                                }
                            }
                        }
                    }
                    else -> {
                        val hasCamAdminLink = dev.camLanUrl.isNotBlank() &&
                            app.prefs.getLocalCamAdminToken(dev.deviceId).isNotBlank()
                        val confirmMsg = if (hasCamAdminLink) {
                            "确认吊销「${slot.name} (Slot ${slot.slotId})」？对应设备将立即失效，并同步删除该槽位关联的 CCTV 监控令牌。"
                        } else {
                            "确认吊销「${slot.name} (Slot ${slot.slotId})」？对应设备将立即失效。"
                        }
                        MaterialAlertDialogBuilder(this)
                            .setTitle("吊销钥匙")
                            .setMessage(confirmMsg)
                            .setNegativeButton("取消", null)
                            .setPositiveButton("吊销") { _, _ -> revokeKeyAndLinkedCamTokens(dev, slot) }
                            .show()
                    }
                }
            }
            .show()
    }

    private fun revokeKeyAndLinkedCamTokens(dev: GateDeviceProfile, slot: KeySlotInfo) {
        lifecycleScope.launch {
            try {
                app.router.executeCommand(
                    dev, "key_del",
                    JSONObject().put("slot_id", slot.slotId),
                    allowSoftAp = false
                )
                UiHelpers.hapticConfirm(binding.keyListContainer)
                val lanUrl = dev.camLanUrl.trim()
                val adminToken = app.prefs.getLocalCamAdminToken(dev.deviceId).trim()
                if (lanUrl.isEmpty() || adminToken.isEmpty()) {
                    UiHelpers.showFeedback(this@KeyManagementActivity, "已吊销 Slot ${slot.slotId}", FeedbackKind.SUCCESS)
                    loadKeys(fromPull = false)
                    return@launch
                }

                // Best-effort LAN-only cascade delete of viewer cam_tokens matching slot_hint == slot.slotId
                val adminClient = CamProxyAdminClient(this@KeyManagementActivity)
                try {
                    val allTokens = adminClient.listTokens(lanUrl, adminToken)
                    val linked = CamProxyAdminClient.findLinkedViewerTokensForSlot(allTokens, slot.slotId)
                    if (linked.isEmpty()) {
                        UiHelpers.showFeedback(
                            this@KeyManagementActivity,
                            "已吊销 Slot ${slot.slotId}（未发现关联监控令牌）",
                            FeedbackKind.SUCCESS
                        )
                    } else {
                        var deleted = 0
                        var failed = 0
                        for (tok in linked) {
                            try {
                                adminClient.deleteToken(lanUrl, adminToken, tok.id)
                                deleted++
                            } catch (e: CancellationException) {
                                throw e
                            } catch (_: Exception) {
                                failed++
                            }
                        }
                        AppEventLog.record(
                            "KEY",
                            "revoke slot=${slot.slotId} cam_tok_del=$deleted cam_tok_fail=$failed"
                        )
                        if (failed == 0) {
                            UiHelpers.showFeedback(
                                this@KeyManagementActivity,
                                "已吊销 Slot ${slot.slotId}，并删除 $deleted 个关联监控令牌",
                                FeedbackKind.SUCCESS
                            )
                        } else {
                            showCamTokenCleanupAlert(
                                slot.slotId,
                                "已吊销门控钥匙 Slot ${slot.slotId}；已删除 $deleted 个关联监控令牌，但有 $failed 个删除失败。请回到家庭内网后在「监控设置 → MJCamProxy 令牌管理」核查。"
                            )
                        }
                    }
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    AppEventLog.record(
                        "KEY",
                        "revoke slot=${slot.slotId} cam_tok_err=${e.message?.take(60).orEmpty()}"
                    )
                    showCamTokenCleanupAlert(
                        slot.slotId,
                        "门控钥匙 Slot ${slot.slotId} 已吊销，但未能自动删除关联的 CCTV 监控令牌（${e.message ?: "无法连接内网代理"}）。\n\n因管理接口仅限家庭内网直连 :1986，请回家后前往「监控设置 → MJCamProxy 令牌管理」手动删除该槽位令牌。"
                    )
                }
                loadKeys(fromPull = false)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                UiHelpers.hapticReject(binding.keyListContainer)
                UiHelpers.showFeedback(this@KeyManagementActivity, "吊销失败：${e.message}", FeedbackKind.ERROR)
            }
        }
    }

    private fun showCamTokenCleanupAlert(slotId: Int, message: String) {
        UiHelpers.showFeedback(this, "已吊销 Slot $slotId（监控令牌待清理）", FeedbackKind.WARN)
        if (!isFinishing && !isDestroyed) {
            MaterialAlertDialogBuilder(this)
                .setTitle("请补充清理监控令牌")
                .setMessage(message)
                .setPositiveButton("知道了", null)
                .show()
        }
    }

    private fun confirmResetCounts(slot: KeySlotInfo?) {
        val dev = app.repo.getActiveDevice() ?: return
        val title = if (slot == null) "清零全部使用次数" else "清零 Slot ${slot.slotId} 使用次数"
        val msg = if (slot == null) {
            "仅将所有已用槽位的使用次数归零，不影响密钥与防重放计数器（固件仅统计成功执行的继电器控制）。"
        } else {
            "仅将「${slot.name}」的使用次数归零，不影响密钥与防重放计数器。"
        }
        MaterialAlertDialogBuilder(this)
            .setTitle(title)
            .setMessage(msg)
            .setNegativeButton("取消", null)
            .setPositiveButton("确认清零") { _, _ ->
                lifecycleScope.launch {
                    try {
                        val args = slot?.let { JSONObject().put("slot_id", it.slotId) }
                        app.router.executeCommand(dev, "key_reset_counts", args, allowSoftAp = false)
                        UiHelpers.hapticConfirm(binding.keyListContainer)
                        UiHelpers.showFeedback(
                            this@KeyManagementActivity,
                            if (slot == null) "已清零全部使用次数" else "已清零 Slot ${slot.slotId} 使用次数",
                            FeedbackKind.SUCCESS
                        )
                        loadKeys(fromPull = false)
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        UiHelpers.hapticReject(binding.keyListContainer)
                        UiHelpers.showFeedback(this@KeyManagementActivity, "清零失败：${e.message}", FeedbackKind.ERROR)
                    }
                }
            }
            .show()
    }

    private fun showIssueKeyDialog() {
        val roles = arrayOf("普通用户（仅开门与本机设置）", "管理员（完整控制与 OTA）")
        MaterialAlertDialogBuilder(this)
            .setTitle("选择新钥匙权限")
            .setItems(roles) { _, which ->
                val role = if (which == 1) KeyRole.ADMIN else KeyRole.USER
                UiHelpers.showTextInputDialog(this, "输入设备备注名", "", "例如：车机主屏 / 家人手机") { name ->
                    val finalName = name.ifBlank { if (role == KeyRole.ADMIN) "AdminDevice" else "UserDevice" }
                    issueKey(role, finalName)
                }
            }
            .show()
    }

    private fun issueKey(role: KeyRole, name: String) {
        val dev = app.repo.getActiveDevice() ?: return
        binding.btnIssueKey.isEnabled = false
        binding.btnIssueKey.alpha = 0.65f
        binding.tvIssueKeyLabel.text = "签发中..."
        UiHelpers.hapticTap(binding.btnIssueKey)
        lifecycleScope.launch {
            try {
                val res = app.router.executeCommand(
                    dev, "key_add",
                    JSONObject().put("role", role.wireName()).put("name", name),
                    allowSoftAp = false
                )
                val issued = app.router.parseIssuedKey(res.json)
                UiHelpers.hapticConfirm(binding.btnIssueKey)
                val intent = Intent(this@KeyManagementActivity, KeyShareQrActivity::class.java).apply {
                    putExtra("device_id", dev.deviceId)
                    putExtra("slot_id", issued.slotId)
                    putExtra("role", issued.role.wireName())
                    putExtra("name", issued.name)
                    putExtra("key_b64", issued.keyB64)
                    putExtra("static_ip", dev.staticIp)
                    putExtra("mdns_host", dev.mdnsHost)
                    putExtra("ap_ssid", dev.apSsid)
                    putExtra("ap_pass", dev.apPass)
                    putExtra("display_name", dev.displayName)
                    putExtra("ch1_label", dev.ch1Label)
                    putExtra("ch2_label", dev.ch2Label)
                    putExtra("ch1_icon", dev.ch1Icon)
                    putExtra("ch2_icon", dev.ch2Icon)
                    putExtra("ch1_style", dev.ch1Style.wireCode)
                    putExtra("ch2_style", dev.ch2Style.wireCode)
                    putExtra("ch1_mode", dev.ch1Mode.wireName)
                    putExtra("ch2_mode", dev.ch2Mode.wireName)
                    putExtra("ch1_inching_ms", dev.ch1InchingMs)
                    putExtra("ch2_inching_ms", dev.ch2InchingMs)
                    putExtra("remote_url", dev.remoteUrl)
                    putExtra("remote_header_name", dev.remoteHeaderName)
                    putExtra("remote_header_value", dev.remoteHeaderValue)
                    putExtra("cf_access_id", dev.cfAccessClientId)
                    putExtra("cf_access_secret", dev.cfAccessClientSecret)
                    if (dev.hasGateLocation()) {
                        putExtra("gate_lat", dev.gateLat!!)
                        putExtra("gate_lng", dev.gateLng!!)
                        putExtra("geofence_radius_m", dev.geofenceRadiusM)
                    }
                    putExtra("cam_lan_url", dev.camLanUrl)
                    putExtra("cam_remote_url", dev.camRemoteUrl)
                    putExtra("cam_stream_sd", dev.camStreamSd)
                    putExtra("cam_stream_hd", dev.camStreamHd)
                    putExtra("cam_header_name", dev.camHeaderName)
                    putExtra("cam_header_value", dev.camHeaderValue)
                    putExtra("cam_reuse_gate_auth", dev.camReuseGateAuth)
                    putExtra("cam_basic_user", dev.camBasicUser)
                    putExtra("cam_basic_pass", dev.camBasicPass)
                    if (dev.homeWifis.isNotEmpty()) {
                        val hwArr = org.json.JSONArray()
                        for (hw in dev.homeWifis) hwArr.put(hw.toCompactWire())
                        putExtra("home_wifis_json", hwArr.toString())
                    }
                    val updUrl = app.prefs.appUpdateUrl
                    if (!updUrl.equals(com.mjgate.data.AppPreferences.DEFAULT_UPDATE_URL, ignoreCase = true)) {
                        putExtra("update_url", updUrl)
                    }
                }
                startActivity(intent)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                UiHelpers.hapticReject(binding.btnIssueKey)
                UiHelpers.showFeedback(this@KeyManagementActivity, "签发失败：${e.message}", FeedbackKind.ERROR)
            } finally {
                binding.btnIssueKey.isEnabled = true
                binding.btnIssueKey.alpha = 1f
                binding.tvIssueKeyLabel.text = "签发新钥匙"
            }
        }
    }
}
