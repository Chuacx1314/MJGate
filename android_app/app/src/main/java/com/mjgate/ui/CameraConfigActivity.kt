package com.mjgate.ui

import android.os.Bundle
import android.view.View
import android.widget.EditText
import androidx.activity.OnBackPressedCallback
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.lifecycle.lifecycleScope
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.mjgate.MJGateApp
import com.mjgate.R
import com.mjgate.databinding.ActivityCameraConfigBinding
import com.mjgate.model.GateDeviceProfile
import com.mjgate.transport.CamProxyAdminClient
import com.mjgate.transport.Go2RtcClient
import com.mjgate.util.ClipboardSecurityHelper
import com.mjgate.util.FeedbackKind
import com.mjgate.util.SaveButtonState
import com.mjgate.util.SensitiveAuthHelper
import com.mjgate.util.UiHelpers
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch

class CameraConfigActivity : AppCompatActivity() {
    private lateinit var binding: ActivityCameraConfigBinding
    private val app by lazy { application as MJGateApp }

    private var initialProfile: GateDeviceProfile? = null
    private var initialAdminCamToken = ""
    private var initialPreviewEnabled = false
    private var initialDefaultHd = false
    private var selectedDefaultHd = false
    private var advExpanded = false
    private var saveResetJob: Job? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityCameraConfigBinding.inflate(layoutInflater)
        setContentView(binding.root)
        UiHelpers.applySystemBarInsets(this, binding.root)

        val dev = app.repo.getActiveDevice()
        if (dev == null) {
            finish()
            return
        }
        initialProfile = dev
        initialAdminCamToken = app.prefs.getLocalCamAdminToken(dev.deviceId)
        initialPreviewEnabled = app.prefs.cameraPreviewEnabled
        initialDefaultHd = app.prefs.cameraDefaultHd
        selectedDefaultHd = initialDefaultHd

        binding.swCamPreviewEnabled.isChecked = initialPreviewEnabled
        binding.etCamLanUrl.setText(dev.camLanUrl)
        binding.etCamRemoteUrl.setText(dev.camRemoteUrl)
        binding.etCamStreamSd.setText(dev.camStreamSd)
        binding.etCamStreamHd.setText(dev.camStreamHd)
        binding.swCamReuseGateAuth.isChecked = dev.camReuseGateAuth
        binding.etCamHeaderName.setText(dev.camHeaderName.ifBlank { GateDeviceProfile.DEFAULT_REMOTE_HEADER })
        binding.etCamBasicUser.setText(dev.camBasicUser)
        applySecretHints(dev)
        renderDefaultQualityPills()

        binding.btnBack.setOnClickListener { handleBack() }
        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() = handleBack()
        })

        binding.btnDefSd.setOnClickListener {
            UiHelpers.hapticTap(it)
            selectedDefaultHd = false
            renderDefaultQualityPills()
        }
        binding.btnDefHd.setOnClickListener {
            UiHelpers.hapticTap(it)
            selectedDefaultHd = true
            renderDefaultQualityPills()
        }
        binding.rowCamAdvAuthToggle.setOnClickListener {
            UiHelpers.hapticTap(it)
            advExpanded = !advExpanded
            binding.groupCamAdvAuth.visibility = if (advExpanded) View.VISIBLE else View.GONE
            binding.tvCamAdvAuthState.text = if (advExpanded) "收起" else "展开"
        }
        binding.btnFetchStreamsSd.setOnClickListener {
            UiHelpers.hapticTap(it)
            fetchLanStreamsInto(binding.etCamStreamSd)
        }
        binding.btnFetchStreamsHd.setOnClickListener {
            UiHelpers.hapticTap(it)
            fetchLanStreamsInto(binding.etCamStreamHd)
        }
        binding.btnSwitchPort1986.setOnClickListener {
            UiHelpers.hapticTap(it)
            val converted = CamProxyAdminClient.replacePortWith1986(binding.etCamLanUrl.text.toString())
            binding.etCamLanUrl.setText(converted)
            binding.swCamReuseGateAuth.isChecked = false
            binding.etCamHeaderName.setText(CamProxyAdminClient.HEADER_CAM_TOKEN)
            advExpanded = true
            binding.groupCamAdvAuth.visibility = View.VISIBLE
            binding.tvCamAdvAuthState.text = "收起"
            UiHelpers.showFeedback(this, "已填入 :1986 与 X-Cam-Token，填写本机 Admin 令牌即可测试抓拍", FeedbackKind.INFO)
        }
        binding.rowManageCamTokens.setOnClickListener {
            UiHelpers.hapticTap(it)
            openCamTokenManager()
        }
        binding.btnTestCamSnap.setOnClickListener {
            UiHelpers.hapticTap(it)
            testSnapshot()
        }
        binding.btnSave.setOnClickListener { saveAll() }
    }

    private fun applySecretHints(dev: GateDeviceProfile) {
        // Never pre-fill secret values in plaintext
        binding.etCamHeaderValue.setText("")
        binding.etCamHeaderValue.hint = if (dev.camHeaderValue.isNotBlank()) "已保存（留空则不修改）" else "留空则本机自动用 Admin 令牌"
        binding.etCamBasicPass.setText("")
        binding.etCamBasicPass.hint = if (dev.camBasicPass.isNotBlank()) "已保存（留空则不修改）" else "可选"
        val hasAdminTok = app.prefs.getLocalCamAdminToken(dev.deviceId).isNotBlank()
        binding.etCamAdminToken.setText("")
        binding.etCamAdminToken.hint = if (hasAdminTok) "已保存（留空则不修改）" else "仅本机保存，不外传"
    }

    private fun renderDefaultQualityPills() {
        val onWhite = ContextCompat.getColor(this, R.color.mj_on_white)
        val muted = ContextCompat.getColor(this, R.color.mj_text_secondary)
        binding.btnDefSd.setBackgroundResource(if (!selectedDefaultHd) R.drawable.bg_pill_white else R.drawable.bg_pill_tonal)
        binding.btnDefSd.setTextColor(if (!selectedDefaultHd) onWhite else muted)
        binding.btnDefHd.setBackgroundResource(if (selectedDefaultHd) R.drawable.bg_pill_white else R.drawable.bg_pill_tonal)
        binding.btnDefHd.setTextColor(if (selectedDefaultHd) onWhite else muted)
    }

    private fun buildCandidateProfile(base: GateDeviceProfile): GateDeviceProfile {
        val lanRaw = binding.etCamLanUrl.text.toString().trim()
        val remRaw = binding.etCamRemoteUrl.text.toString().trim()
        val hdrValInput = binding.etCamHeaderValue.text.toString().trim()
        val basicUser = binding.etCamBasicUser.text.toString().trim()
        val basicPassInput = binding.etCamBasicPass.text.toString()

        val resolvedLan = if (lanRaw.isNotBlank()) Go2RtcClient.cleanBaseUrl(lanRaw, "http") else ""
        val resolvedRem = if (remRaw.isNotBlank()) Go2RtcClient.cleanBaseUrl(remRaw, "https") else ""
        val resolvedHdrVal = if (hdrValInput.isNotBlank()) hdrValInput else base.camHeaderValue
        val resolvedBasicPass = when {
            basicUser.isBlank() -> ""
            basicPassInput.isNotEmpty() -> basicPassInput
            else -> base.camBasicPass
        }

        return base.copy(
            camLanUrl = resolvedLan,
            camRemoteUrl = resolvedRem,
            camStreamSd = binding.etCamStreamSd.text.toString().trim(),
            camStreamHd = binding.etCamStreamHd.text.toString().trim(),
            camReuseGateAuth = binding.swCamReuseGateAuth.isChecked,
            camHeaderName = binding.etCamHeaderName.text.toString().trim()
                .ifBlank { GateDeviceProfile.DEFAULT_REMOTE_HEADER },
            camHeaderValue = resolvedHdrVal,
            camBasicUser = basicUser,
            camBasicPass = resolvedBasicPass
        )
    }

    private fun isDirty(): Boolean {
        val base = initialProfile ?: return false
        val candidate = buildCandidateProfile(base)
        return candidate.camLanUrl != base.camLanUrl ||
            candidate.camRemoteUrl != base.camRemoteUrl ||
            candidate.camStreamSd != base.camStreamSd ||
            candidate.camStreamHd != base.camStreamHd ||
            candidate.camReuseGateAuth != base.camReuseGateAuth ||
            candidate.camHeaderName != base.camHeaderName ||
            candidate.camHeaderValue != base.camHeaderValue ||
            candidate.camBasicUser != base.camBasicUser ||
            candidate.camBasicPass != base.camBasicPass ||
            binding.etCamAdminToken.text.toString().trim().isNotEmpty() ||
            binding.swCamPreviewEnabled.isChecked != initialPreviewEnabled ||
            selectedDefaultHd != initialDefaultHd
    }

    private fun handleBack() {
        if (!isDirty()) {
            finish()
            return
        }
        MaterialAlertDialogBuilder(this)
            .setTitle("放弃未保存的修改？")
            .setMessage("有未保存的摄像头设置，确认放弃并返回？")
            .setNegativeButton("继续编辑", null)
            .setPositiveButton("放弃并返回") { _, _ -> finish() }
            .show()
    }

    private fun fetchLanStreamsInto(target: EditText) {
        val base = initialProfile ?: return
        val candidate = buildCandidateProfile(base)
        if (candidate.camLanUrl.isBlank()) {
            UiHelpers.showFeedback(this, "请先填写内网 go2rtc 地址（例如 http://192.168.0.250:1984）", FeedbackKind.WARN)
            return
        }
        lifecycleScope.launch {
            try {
                val streams = app.router.go2rtc.fetchLanStreamNames(
                    candidate.camLanUrl,
                    candidate.camBasicUser,
                    candidate.camBasicPass
                )
                if (streams.isEmpty()) {
                    UiHelpers.showFeedback(this@CameraConfigActivity, "未读取到任何流名，请确认 go2rtc 配置", FeedbackKind.WARN)
                    return@launch
                }
                MaterialAlertDialogBuilder(this@CameraConfigActivity)
                    .setTitle("选择 go2rtc 流名")
                    .setItems(streams.toTypedArray()) { _, which ->
                        target.setText(streams[which])
                        UiHelpers.hapticConfirm(target)
                    }
                    .show()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                UiHelpers.hapticReject(target)
                val msg = e.message.orEmpty()
                if (msg.contains("403") || msg.contains("1986")) {
                    val presets = arrayOf("cw500_sub（流畅 SD）", "cw500（高清 HD）")
                    MaterialAlertDialogBuilder(this@CameraConfigActivity)
                        .setTitle("proxy :1986 已禁用流列表")
                        .setItems(presets) { _, which ->
                            target.setText(if (which == 0) "cw500_sub" else "cw500")
                            UiHelpers.hapticConfirm(target)
                        }
                        .setNegativeButton("手动填写", null)
                        .show()
                } else {
                    UiHelpers.showFeedback(
                        this@CameraConfigActivity,
                        "读取失败：请在家庭 Wi-Fi 下使用内网地址读取，或手动填写流名（$msg）",
                        FeedbackKind.ERROR
                    )
                }
            }
        }
    }

    private fun testSnapshot() {
        val base = initialProfile ?: return
        val candidate = buildCandidateProfile(base)
        if (!candidate.hasCameraConfig()) {
            UiHelpers.showFeedback(this, "请先填写至少一个地址与流名", FeedbackKind.WARN)
            return
        }
        val stream = candidate.resolveCameraStream(selectedDefaultHd)
        binding.btnTestCamSnap.isEnabled = false
        binding.btnTestCamSnap.alpha = 0.6f
        binding.tvCamTestResult.text = "正在抓取「$stream」快照（冷启动约需 4~6 秒）..."
        binding.tvCamTestResult.setTextColor(ContextCompat.getColor(this, R.color.mj_text_secondary))

        val testAdminTok = binding.etCamAdminToken.text.toString().trim()
            .ifBlank { app.prefs.getLocalCamAdminToken(candidate.deviceId) }
        lifecycleScope.launch {
            try {
                val res = app.router.go2rtc.fetchSnapshot(
                    profile = candidate,
                    streamName = stream,
                    fallbackCamTokenOverride = testAdminTok
                )
                binding.wrapCamTestPreview.visibility = View.VISIBLE
                binding.ivCamTestPreview.setImageBitmap(res.bitmap)
                val via = if (res.isRemote) "远程 HTTPS" else "内网 LAN"
                binding.tvCamTestResult.text = "● 抓拍成功 · $via · $stream · ${res.latencyMs}ms"
                binding.tvCamTestResult.setTextColor(ContextCompat.getColor(this@CameraConfigActivity, R.color.mj_dot_online))
                UiHelpers.hapticConfirm(binding.btnTestCamSnap)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                binding.tvCamTestResult.text = "● 抓拍失败：${e.message}"
                binding.tvCamTestResult.setTextColor(ContextCompat.getColor(this@CameraConfigActivity, R.color.mj_danger_coral))
                UiHelpers.hapticReject(binding.btnTestCamSnap)
                UiHelpers.showFeedback(this@CameraConfigActivity, "测试失败：${e.message}", FeedbackKind.ERROR)
            } finally {
                binding.btnTestCamSnap.isEnabled = true
                binding.btnTestCamSnap.alpha = 1f
            }
        }
    }

    private fun saveAll() {
        val dev = app.repo.getActiveDevice() ?: return
        val base = initialProfile ?: dev
        val updated = buildCandidateProfile(base)

        val previewEnabled = binding.swCamPreviewEnabled.isChecked
        if (previewEnabled && !updated.hasCameraConfig()) {
            UiHelpers.hapticReject(binding.btnSave)
            UiHelpers.showFeedback(this, "请先填写地址和至少一个流名，或先关闭首页预览开关", FeedbackKind.WARN)
            return
        }

        val adminTokInput = binding.etCamAdminToken.text.toString().trim()
        val secretChanged = binding.etCamHeaderValue.text.toString().trim().isNotEmpty() ||
            binding.etCamBasicPass.text.toString().isNotEmpty() ||
            adminTokInput.isNotEmpty() ||
            updated.camReuseGateAuth != base.camReuseGateAuth

        val commitSave: () -> Unit = {
            saveResetJob?.cancel()
            UiHelpers.hapticTap(binding.btnSave)
            app.repo.upsertDevice(updated)
            app.snapshotCache.clearDevice(updated.id)
            if (adminTokInput.isNotEmpty()) {
                app.prefs.setLocalCamAdminToken(updated.deviceId, adminTokInput)
                initialAdminCamToken = adminTokInput
            }
            app.prefs.cameraPreviewEnabled = previewEnabled
            app.prefs.cameraDefaultHd = selectedDefaultHd

            initialProfile = updated
            initialPreviewEnabled = previewEnabled
            initialDefaultHd = selectedDefaultHd
            binding.etCamLanUrl.setText(updated.camLanUrl)
            binding.etCamRemoteUrl.setText(updated.camRemoteUrl)
            applySecretHints(updated)

            saveResetJob = UiHelpers.setSaveButtonState(binding.btnSave, SaveButtonState.SAVED, lifecycleScope)
            UiHelpers.hapticConfirm(binding.btnSave)
            UiHelpers.showFeedback(this, "摄像头配置已保存", FeedbackKind.SUCCESS)
        }

        if (secretChanged) {
            SensitiveAuthHelper.requireAuth(
                activity = this,
                reason = "保存摄像头鉴权与代理令牌"
            ) { commitSave() }
        } else {
            commitSave()
        }
    }

    private fun openCamTokenManager() {
        SensitiveAuthHelper.requireAuth(
            activity = this,
            reason = "管理 MJCamProxy（:1986）令牌"
        ) { openCamTokenManagerVerified() }
    }

    private fun openCamTokenManagerVerified() {
        val base = initialProfile ?: return
        val candidate = buildCandidateProfile(base)
        val adminToken = binding.etCamAdminToken.text.toString().trim()
            .ifBlank { app.prefs.getLocalCamAdminToken(base.deviceId) }
        val lanUrl = candidate.camLanUrl.ifBlank { CamProxyAdminClient.replacePortWith1986("") }
        if (adminToken.isBlank()) {
            UiHelpers.showFeedback(this, "请先在上方填写本机 Admin cam_token（role=admin）", FeedbackKind.WARN)
            return
        }
        val adminClient = CamProxyAdminClient(this)
        lifecycleScope.launch {
            try {
                val list = adminClient.listTokens(lanUrl, adminToken)
                val labels = ArrayList<String>(list.size + 1)
                labels.add("+ 新建 viewer 监控令牌")
                list.forEach { t ->
                    val status = if (t.revoked) "已吊销" else "有效"
                    val slot = t.slotHint?.let { " · Slot $it" }.orEmpty()
                    labels.add("${t.name} [${t.role}$slot] · $status")
                }
                MaterialAlertDialogBuilder(this@CameraConfigActivity)
                    .setTitle("MJCamProxy 令牌管理 (${list.size})")
                    .setItems(labels.toTypedArray()) { _, which ->
                        if (which == 0) {
                            promptIssueCamToken(adminClient, lanUrl, adminToken)
                        } else {
                            val target = list.getOrNull(which - 1) ?: return@setItems
                            promptCamTokenAction(adminClient, lanUrl, adminToken, target)
                        }
                    }
                    .setNegativeButton("关闭", null)
                    .show()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                UiHelpers.hapticReject(binding.rowManageCamTokens)
                UiHelpers.showFeedback(this@CameraConfigActivity, "读取令牌失败：${e.message}", FeedbackKind.ERROR)
            }
        }
    }

    private fun promptIssueCamToken(adminClient: CamProxyAdminClient, lanUrl: String, adminToken: String) {
        UiHelpers.showTextInputDialog(
            context = this,
            title = "签发 viewer 监控令牌",
            initial = "",
            hint = "备注名称（例如 车机主屏 / 妈妈手机）"
        ) { name ->
            lifecycleScope.launch {
                try {
                    val issued = adminClient.issueToken(lanUrl, adminToken, name, role = "viewer", slotHint = null)
                    MaterialAlertDialogBuilder(this@CameraConfigActivity)
                        .setTitle("已签发（仅此一次显示）")
                        .setMessage("名称：${issued.name}\n请立即复制交给对方或填入分享页（关闭后不再回显）：")
                        .setPositiveButton("复制令牌") { _, _ ->
                            ClipboardSecurityHelper.copySensitive(this@CameraConfigActivity, "MJCam Token", issued.token)
                            UiHelpers.showFeedback(this@CameraConfigActivity, "已复制 viewer 令牌", FeedbackKind.SUCCESS)
                        }
                        .setNegativeButton("关闭", null)
                        .show()
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    UiHelpers.showFeedback(this@CameraConfigActivity, "签发失败：${e.message}", FeedbackKind.ERROR)
                }
            }
        }
    }

    private fun promptCamTokenAction(
        adminClient: CamProxyAdminClient,
        lanUrl: String,
        adminToken: String,
        target: com.mjgate.transport.CamTokenInfo
    ) {
        val actions = if (target.revoked) arrayOf("删除记录") else arrayOf("立即吊销（秒断直播）", "删除记录")
        MaterialAlertDialogBuilder(this)
            .setTitle("${target.name} (${target.role})")
            .setItems(actions) { _, idx ->
                lifecycleScope.launch {
                    try {
                        if (!target.revoked && idx == 0) {
                            adminClient.revokeToken(lanUrl, adminToken, target.id)
                            UiHelpers.showFeedback(this@CameraConfigActivity, "已吊销并断开该令牌直播", FeedbackKind.SUCCESS)
                        } else {
                            adminClient.deleteToken(lanUrl, adminToken, target.id)
                            UiHelpers.showFeedback(this@CameraConfigActivity, "已删除令牌", FeedbackKind.INFO)
                        }
                        openCamTokenManagerVerified()
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        UiHelpers.showFeedback(this@CameraConfigActivity, "操作失败：${e.message}", FeedbackKind.ERROR)
                    }
                }
            }
            .setNegativeButton("取消", null)
            .show()
    }
}
