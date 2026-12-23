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
import com.mjgate.transport.Go2RtcClient
import com.mjgate.util.FeedbackKind
import com.mjgate.util.SaveButtonState
import com.mjgate.util.UiHelpers
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch

class CameraConfigActivity : AppCompatActivity() {
    private lateinit var binding: ActivityCameraConfigBinding
    private val app by lazy { application as MJGateApp }

    private var initialProfile: GateDeviceProfile? = null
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
        binding.btnTestCamSnap.setOnClickListener {
            UiHelpers.hapticTap(it)
            testSnapshot()
        }
        binding.btnSave.setOnClickListener { saveAll() }
    }

    private fun applySecretHints(dev: GateDeviceProfile) {
        // Never pre-fill secret values in plaintext
        binding.etCamHeaderValue.setText("")
        binding.etCamHeaderValue.hint = if (dev.camHeaderValue.isNotBlank()) "已保存（留空则不修改）" else "关闭复用时生效"
        binding.etCamBasicPass.setText("")
        binding.etCamBasicPass.hint = if (dev.camBasicPass.isNotBlank()) "已保存（留空则不修改）" else "可选"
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
                UiHelpers.showFeedback(
                    this@CameraConfigActivity,
                    "读取失败：请在家庭 Wi-Fi 下使用内网地址读取，或手动填写流名（${e.message}）",
                    FeedbackKind.ERROR
                )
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

        lifecycleScope.launch {
            try {
                val res = app.router.go2rtc.fetchSnapshot(candidate, stream)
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

        saveResetJob?.cancel()
        UiHelpers.hapticTap(binding.btnSave)
        app.repo.upsertDevice(updated)
        app.snapshotCache.clearDevice(updated.id)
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
}
