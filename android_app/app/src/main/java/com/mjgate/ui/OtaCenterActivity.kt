package com.mjgate.ui

import android.net.Uri
import android.os.Bundle
import android.provider.OpenableColumns
import android.view.View
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.lifecycle.lifecycleScope
import com.mjgate.MJGateApp
import com.mjgate.R
import com.mjgate.crypto.GateCrypto
import com.mjgate.databinding.ActivityOtaCenterBinding
import com.mjgate.model.OtaPollAction
import com.mjgate.model.OtaPollEvaluator
import com.mjgate.util.FeedbackKind
import com.mjgate.util.SyncBannerController
import com.mjgate.util.UiHelpers
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONObject

class OtaCenterActivity : AppCompatActivity() {
    private lateinit var binding: ActivityOtaCenterBinding
    private lateinit var syncBanner: SyncBannerController
    private val app by lazy { application as MJGateApp }

    private var isLocalMode = true
    private var selectedUri: Uri? = null
    private var loadJob: Job? = null
    private var pollJob: Job? = null

    private val pickBinLauncher = registerForActivityResult(
        ActivityResultContracts.OpenDocument()
    ) { uri ->
        if (uri == null) return@registerForActivityResult
        selectedUri = uri
        inspectSelectedFile(uri)
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityOtaCenterBinding.inflate(layoutInflater)
        setContentView(binding.root)
        UiHelpers.applySystemBarInsets(this, binding.root)

        syncBanner = SyncBannerController(binding.syncBannerInclude.root) {
            loadOtaStatus(fromPull = true)
        }
        UiHelpers.styleSwipeRefresh(binding.swipeOta) {
            UiHelpers.hapticTap(binding.swipeOta)
            loadOtaStatus(fromPull = true)
        }

        binding.btnBack.setOnClickListener { finish() }
        binding.tabOtaLocal.setOnClickListener { selectMode(true) }
        binding.tabOtaUrl.setOnClickListener { selectMode(false) }
        binding.btnPickBin.setOnClickListener { pickBinLauncher.launch(arrayOf("*/*")) }
        binding.btnOtaConfirm.setOnClickListener { confirmPending() }
        binding.btnStartOta.setOnClickListener { startOta() }

        val dev = app.repo.getActiveDevice()
        if (dev != null) {
            if (dev.lastFwVersion.isNotBlank()) {
                binding.tvOtaCurrentFw.text = "当前版本 v${dev.lastFwVersion}"
            }
            binding.tvOtaTarget.text = when {
                dev.staticIp.isNotBlank() && dev.hasRemoteConfig() -> "目标：${dev.staticIp} / 远程加密通道"
                dev.hasRemoteConfig() -> "目标：远程加密通道直传"
                dev.staticIp.isNotBlank() -> "目标：${dev.staticIp}（局域网 / VPN 直达）"
                else -> "目标：局域网自动发现"
            }
        }

        selectMode(true)
        loadOtaStatus(fromPull = false)
    }

    override fun onDestroy() {
        pollJob?.cancel()
        pollJob = null
        loadJob?.cancel()
        super.onDestroy()
    }

    private fun selectMode(local: Boolean) {
        isLocalMode = local
        binding.paneOtaLocal.visibility = if (local) View.VISIBLE else View.GONE
        binding.paneOtaUrl.visibility = if (!local) View.VISIBLE else View.GONE
        binding.tabOtaLocal.setBackgroundResource(if (local) R.drawable.bg_pill_tonal else 0)
        binding.tabOtaLocal.setTextColor(ContextCompat.getColor(this, if (local) R.color.mj_text_primary else R.color.mj_text_secondary))
        binding.tabOtaUrl.setBackgroundResource(if (!local) R.drawable.bg_pill_tonal else 0)
        binding.tabOtaUrl.setTextColor(ContextCompat.getColor(this, if (!local) R.color.mj_text_primary else R.color.mj_text_secondary))
    }

    private fun loadOtaStatus(fromPull: Boolean) {
        val dev = app.repo.getActiveDevice() ?: run {
            if (fromPull) binding.swipeOta.isRefreshing = false
            return
        }
        loadJob?.cancel()
        syncBanner.showLoading("正在读取固件状态...")
        if (fromPull) app.router.invalidateProbes(dev.id)
        loadJob = lifecycleScope.launch {
            try {
                val res = app.router.executeCommand(dev, "ota_status", allowSoftAp = false)
                val st = app.router.parseOtaStatus(res.json)
                app.repo.updateCachedFwVersion(dev.id, st.fw)
                binding.tvOtaCurrentFw.text = "当前版本 v${st.fw}"
                binding.tvOtaPartition.text = "分区 ${st.part}"
                binding.rowPendingVerify.visibility = if (st.pendingVerify) View.VISIBLE else View.GONE
                binding.tvOtaStage.text = if (st.err.isNotBlank()) "状态：${st.err}" else "状态：${st.state}"
                binding.pbOta.progress = st.progress
                binding.tvOtaPct.text = "${st.progress}%"
                syncBanner.showSynced(res.link.shortCode, res.latencyMs)
                if (fromPull) {
                    UiHelpers.hapticConfirm(binding.swipeOta)
                    UiHelpers.showFeedback(this@OtaCenterActivity, "已同步固件状态 v${st.fw}", FeedbackKind.SUCCESS)
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                syncBanner.showCachedError(e.message ?: "未连接")
                binding.tvOtaStage.text = "无法读取 OTA 状态：${e.message}"
                if (fromPull) {
                    UiHelpers.hapticReject(binding.swipeOta)
                    UiHelpers.showFeedback(this@OtaCenterActivity, "读取 OTA 状态失败：${e.message}", FeedbackKind.ERROR)
                }
            } finally {
                if (fromPull) binding.swipeOta.isRefreshing = false
            }
        }
    }

    private fun inspectSelectedFile(uri: Uri) {
        var name = "firmware.bin"
        var size = -1L
        contentResolver.query(uri, null, null, null, null)?.use { c ->
            if (c.moveToFirst()) {
                val ni = c.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                val si = c.getColumnIndex(OpenableColumns.SIZE)
                if (ni >= 0) name = c.getString(ni)
                if (si >= 0) size = c.getLong(si)
            }
        }
        binding.tvSelectedFile.text = name
        binding.tvSelectedSize.text = if (size > 0) String.format("%.2f MB", size / (1024.0 * 1024.0)) else "已选择"
        binding.btnPickBin.text = "重选文件"
        binding.tvOtaSha.text = "计算中..."
        lifecycleScope.launch(Dispatchers.IO) {
            val sha = try {
                contentResolver.openInputStream(uri)?.use { GateCrypto.sha256Hex(it) } ?: "读取失败"
            } catch (_: Exception) {
                "读取失败"
            }
            withContext(Dispatchers.Main) {
                binding.tvOtaSha.text = sha
            }
        }
    }

    private fun confirmPending() {
        val dev = app.repo.getActiveDevice() ?: return
        lifecycleScope.launch {
            try {
                val res = app.router.executeCommand(dev, "ota_confirm", allowSoftAp = false)
                binding.rowPendingVerify.visibility = View.GONE
                UiHelpers.hapticConfirm(binding.btnOtaConfirm)
                syncBanner.showSynced(res.link.shortCode, res.latencyMs)
                UiHelpers.showFeedback(this@OtaCenterActivity, "已固化当前新分区", FeedbackKind.SUCCESS)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                UiHelpers.hapticReject(binding.btnOtaConfirm)
                UiHelpers.showFeedback(this@OtaCenterActivity, "固化失败：${e.message}", FeedbackKind.ERROR)
            }
        }
    }

    private fun startOta() {
        val dev = app.repo.getActiveDevice() ?: return
        if (isLocalMode) {
            val uri = selectedUri
            if (uri == null) {
                UiHelpers.showFeedback(this, "请先选择 .bin 固件文件", FeedbackKind.WARN)
                return
            }
            binding.btnStartOta.isEnabled = false
            UiHelpers.hapticTap(binding.btnStartOta)
            lifecycleScope.launch {
                try {
                    app.router.uploadOtaFile(
                        profile = dev,
                        uri = uri,
                        contentResolver = contentResolver,
                        onStage = { stage -> runOnUiThread { binding.tvOtaStage.text = stage } },
                        onProgress = { pct ->
                            runOnUiThread {
                                binding.pbOta.progress = pct
                                binding.tvOtaPct.text = "$pct%"
                            }
                        }
                    )
                    binding.tvOtaStage.text = "校验通过，设备将在 1.5 秒后重启"
                    binding.pbOta.progress = 100
                    binding.tvOtaPct.text = "100%"
                    UiHelpers.hapticConfirm(binding.btnStartOta)
                    UiHelpers.showFeedback(this@OtaCenterActivity, "OTA 升级成功，设备重启中", FeedbackKind.SUCCESS)
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    binding.tvOtaStage.text = "升级失败：${e.message}"
                    UiHelpers.hapticReject(binding.btnStartOta)
                    UiHelpers.showFeedback(this@OtaCenterActivity, "升级失败：${e.message}", FeedbackKind.ERROR)
                } finally {
                    binding.btnStartOta.isEnabled = true
                }
            }
        } else {
            val url = binding.etOtaUrl.text.toString().trim()
            val sha = binding.etOtaUrlSha.text.toString().trim().lowercase()
            if (url.isBlank() || sha.length != 64) {
                UiHelpers.hapticReject(binding.btnStartOta)
                UiHelpers.showFeedback(this, "请填写有效 URL 与 64 位 SHA-256", FeedbackKind.WARN)
                return
            }
            binding.btnStartOta.isEnabled = false
            UiHelpers.hapticTap(binding.btnStartOta)
            pollJob?.cancel()
            binding.pbOta.progress = 0
            binding.tvOtaPct.text = "0%"
            binding.tvOtaStage.text = "正在下发 URL OTA 指令..."
            lifecycleScope.launch {
                try {
                    app.router.executeCommand(
                        dev, "ota_url",
                        JSONObject().put("url", url).put("sha256", sha),
                        allowSoftAp = false
                    )
                    UiHelpers.hapticConfirm(binding.btnStartOta)
                    UiHelpers.showFeedback(this@OtaCenterActivity, "已下发 URL OTA，开始轮询进度", FeedbackKind.SUCCESS)
                    startUrlOtaPolling(dev)
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    binding.btnStartOta.isEnabled = true
                    binding.tvOtaStage.text = "下发失败：${e.message}"
                    UiHelpers.hapticReject(binding.btnStartOta)
                    UiHelpers.showFeedback(this@OtaCenterActivity, "下发失败：${e.message}", FeedbackKind.ERROR)
                }
            }
        }
    }

    private fun startUrlOtaPolling(dev: com.mjgate.model.GateDeviceProfile) {
        pollJob?.cancel()
        pollJob = lifecycleScope.launch {
            var lastProgress = 0
            var transientErrs = 0
            var sawActiveProgress = false
            try {
                for (tick in 1..180) {
                    delay(1000L)
                    if (!isActive) break
                    try {
                        val res = app.router.executeCommand(dev, "ota_status", allowSoftAp = false)
                        val st = app.router.parseOtaStatus(res.json)
                        transientErrs = 0
                        if (st.fw.isNotBlank()) {
                            app.repo.updateCachedFwVersion(dev.id, st.fw)
                            binding.tvOtaCurrentFw.text = "当前版本 v${st.fw}"
                        }
                        val decision = OtaPollEvaluator.evaluate(st)
                        if (decision.progress > 0 || st.state.equals("DOWNLOADING", true) || st.state.equals("FLASHING", true)) {
                            sawActiveProgress = true
                        }
                        lastProgress = maxOf(lastProgress, decision.progress)
                        binding.pbOta.progress = decision.progress
                        binding.tvOtaPct.text = "${decision.progress}%"
                        binding.tvOtaStage.text = decision.displayStage
                        syncBanner.showSynced(res.link.shortCode, res.latencyMs)

                        when (decision.action) {
                            OtaPollAction.SUCCESS_REBOOTING -> {
                                UiHelpers.hapticConfirm(binding.btnStartOta)
                                UiHelpers.showFeedback(this@OtaCenterActivity, "URL OTA 完成，等待设备重启刷新版本", FeedbackKind.SUCCESS)
                                delay(3500L)
                                loadOtaStatus(fromPull = false)
                                return@launch
                            }
                            OtaPollAction.FAILED -> {
                                UiHelpers.hapticReject(binding.btnStartOta)
                                UiHelpers.showFeedback(this@OtaCenterActivity, decision.displayStage, FeedbackKind.ERROR)
                                return@launch
                            }
                            OtaPollAction.CONTINUE -> {
                                // Continue polling until terminal state
                                if (tick >= 180) {
                                    binding.tvOtaStage.text = "轮询超时，请下拉刷新确认设备状态"
                                }
                            }
                        }
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        transientErrs++
                        if (sawActiveProgress && OtaPollEvaluator.shouldTreatDisconnectAsReboot(lastProgress)) {
                            binding.pbOta.progress = 100
                            binding.tvOtaPct.text = "100%"
                            binding.tvOtaStage.text = "设备可能正在重启切换分区，稍后自动刷新..."
                            delay(4000L)
                            loadOtaStatus(fromPull = false)
                            return@launch
                        }
                        if (transientErrs >= 6) {
                            binding.tvOtaStage.text = "轮询中断：${e.message ?: "无法连接设备"}"
                            UiHelpers.showFeedback(this@OtaCenterActivity, "进度轮询中断，请下拉刷新查看", FeedbackKind.WARN)
                            return@launch
                        }
                    }
                }
            } finally {
                binding.btnStartOta.isEnabled = true
            }
        }
    }
}
