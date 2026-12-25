package com.mjgate.ui

import android.Manifest
import android.annotation.SuppressLint
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Matrix
import android.graphics.SurfaceTexture
import android.hardware.Camera
import android.os.Build
import android.os.Bundle
import android.view.Gravity
import android.view.TextureView
import android.view.View
import android.widget.LinearLayout
import android.widget.TextView
import androidx.activity.OnBackPressedCallback
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.lifecycle.lifecycleScope
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.mjgate.MJGateApp
import com.mjgate.R
import com.mjgate.databinding.ActivityOnboardingBinding
import com.mjgate.model.ButtonCircleStyle
import com.mjgate.model.GateDeviceProfile
import com.mjgate.model.GateIconCatalog
import com.mjgate.model.HomeWifiEntry
import com.mjgate.model.RelayMode
import com.mjgate.model.ShareToken
import com.mjgate.model.TransportMode
import com.mjgate.transport.BondedBtDevice
import com.mjgate.transport.DiscoveredShareSender
import com.mjgate.transport.KeyShareBleTransport
import com.mjgate.transport.KeyShareClassicBtTransport
import com.mjgate.transport.KeyShareLanTransport
import com.mjgate.util.BackupUiHelper
import com.mjgate.util.FeedbackKind
import com.mjgate.util.PermissionHelper
import com.mjgate.util.QrScannerCameraHelper
import com.mjgate.util.QrUtils
import com.mjgate.util.UiHelpers
import com.mjgate.widget.GateWidgetProvider
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.abs

@Suppress("DEPRECATION")
class OnboardingActivity : AppCompatActivity() {
    private lateinit var binding: ActivityOnboardingBinding
    private val app by lazy { application as MJGateApp }

    private var camera: Camera? = null
    private var previewWidth = 0
    private var previewHeight = 0
    private var scanFrameCounter = 0
    private val decodingFrame = AtomicBoolean(false)
    private var qrFound = false
    private var carReverseQrBitmap: Bitmap? = null
    private val scanHelper by lazy { QrScannerCameraHelper(binding.qrCameraContainer, binding.vScanFocusRing) }
    private var boundProfile: GateDeviceProfile? = null
    private var inProvisionStep = false
    private var provisionCompleted = false
    private var activeTab = 0 // 0=scan, 1=carReceive, 2=ownerBind
    private var carUseBle = false
    private var lanReceiverSession: KeyShareLanTransport.ReceiverSession? = null
    private var lanReceiveJob: Job? = null
    private var bleScanJob: Job? = null
    private var blePullJob: Job? = null
    private val bleShareTransport by lazy { KeyShareBleTransport(this) }
    private val classicBtShareTransport by lazy { KeyShareClassicBtTransport(this) }

    private val startupPermLauncher = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) {
        if (binding.paneScanImport.visibility == View.VISIBLE) {
            if (ContextCompat.checkSelfPermission(this, Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED) {
                startCameraIfAvailable()
            } else {
                binding.tvScanHint.text = "未授予相机权限，可从相册选取或粘贴口令"
            }
        }
    }

    private val restoreBackupLauncher = registerForActivityResult(
        ActivityResultContracts.OpenDocument()
    ) { uri ->
        if (uri == null) return@registerForActivityResult
        BackupUiHelper.promptRestorePasswordAndApply(this, app, uri) { count ->
            GateWidgetProvider.refreshAll(this)
            UiHelpers.toast(this, "已恢复 $count 台门控设备")
            goToMain()
        }
    }

    private val pickImageLauncher = registerForActivityResult(
        ActivityResultContracts.GetContent()
    ) { uri ->
        if (uri == null) return@registerForActivityResult
        lifecycleScope.launch(Dispatchers.IO) {
            val decoded = try {
                contentResolver.openInputStream(uri)?.use { stream ->
                    val bmp = BitmapFactory.decodeStream(stream)
                    bmp?.let { QrUtils.decodeBitmap(it) }
                }
            } catch (_: Exception) {
                null
            }
            withContext(Dispatchers.Main) {
                if (decoded != null) {
                    importToken(decoded)
                } else {
                    UiHelpers.toast(this@OnboardingActivity, "未识别到有效的分享二维码")
                }
            }
        }
    }

    @SuppressLint("ClickableViewAccessibility")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityOnboardingBinding.inflate(layoutInflater)
        setContentView(binding.root)
        UiHelpers.applySystemBarInsets(this, binding.root)

        val hasExistingDevices = app.repo.getDevices().isNotEmpty()
        binding.btnBack.visibility = if (hasExistingDevices) View.VISIBLE else View.GONE
        binding.btnBack.setOnClickListener {
            if (inProvisionStep) goToMain() else finish()
        }

        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                when {
                    inProvisionStep -> goToMain()
                    app.repo.getDevices().isEmpty() -> finishAffinity()
                    else -> finish()
                }
            }
        })

        binding.etOwnerName.hint = cleanDeviceModelHint()

        binding.tabScanImport.setOnClickListener { selectTab(0) }
        binding.tabCarReceive.setOnClickListener { selectTab(1) }
        binding.tabOwnerBind.setOnClickListener { selectTab(2) }
        binding.cardSwitchToBind.setOnClickListener { selectTab(2) }
        binding.btnCarModeLan.setOnClickListener { switchCarReceiveMode(useBle = false) }
        binding.btnCarModeBle.setOnClickListener { switchCarReceiveMode(useBle = true) }
        binding.btnCarLanRefresh.setOnClickListener {
            UiHelpers.hapticTap(it)
            startCarLanReceiver()
        }
        binding.carReverseQrFrame.setOnClickListener {
            val bmp = carReverseQrBitmap ?: return@setOnClickListener
            UiHelpers.hapticTap(it)
            QrUtils.showFullscreenQr(
                activity = this,
                bitmap = bmp,
                title = "车机接收二维码",
                subtitle = "请用管理员手机「扫车机码直传」对准扫描"
            )
        }
        binding.qrCameraContainer.setOnTouchListener { _, ev ->
            scanHelper.handleTapToFocus(ev)
        }
        binding.btnScanZoom.setOnClickListener {
            UiHelpers.hapticTap(it)
            val label = scanHelper.cycleZoom()
            binding.btnScanZoom.text = "变焦 $label"
        }
        binding.btnScanTorch.setOnClickListener {
            UiHelpers.hapticTap(it)
            val on = scanHelper.toggleTorch()
            binding.btnScanTorch.text = if (on) "关灯" else "补光灯"
            binding.btnScanTorch.setBackgroundResource(if (on) R.drawable.bg_pill_white else R.drawable.bg_pill_tonal)
            binding.btnScanTorch.setTextColor(ContextCompat.getColor(this, if (on) R.color.mj_on_white else R.color.mj_text_primary))
        }
        binding.btnCarBleScan.setOnClickListener {
            UiHelpers.hapticTap(it)
            startCarBleScan()
        }
        binding.btnCarBtRefreshBonded.setOnClickListener {
            UiHelpers.hapticTap(it)
            renderBondedClassicDevices()
        }
        binding.btnPickGallery.setOnClickListener { pickImageLauncher.launch("image/*") }
        binding.btnRestoreFromBackup.setOnClickListener {
            UiHelpers.hapticTap(it)
            restoreBackupLauncher.launch(arrayOf("*/*"))
        }
        binding.btnImportToken.setOnClickListener {
            importToken(binding.etTokenInput.text.toString())
        }
        binding.btnPairBind.setOnClickListener { performOwnerBind() }

        binding.swProvStaticIp.setOnCheckedChangeListener { _, checked ->
            binding.groupProvStatic.visibility = if (checked) View.VISIBLE else View.GONE
        }
        binding.btnScanProvWifi.setOnClickListener { showWifiPicker() }
        binding.btnProvSubmit.setOnClickListener {
            if (provisionCompleted) goToMain() else performWifiProvision()
        }
        binding.btnProvSkip.setOnClickListener { goToMain() }

        binding.cameraPreview.surfaceTextureListener = object : TextureView.SurfaceTextureListener {
            override fun onSurfaceTextureAvailable(surface: SurfaceTexture, width: Int, height: Int) {
                attachPreview(surface, width, height)
            }

            override fun onSurfaceTextureSizeChanged(surface: SurfaceTexture, width: Int, height: Int) {
                applyCenterCropTransform(width, height)
            }

            override fun onSurfaceTextureDestroyed(surface: SurfaceTexture): Boolean {
                releaseCamera()
                return true
            }

            override fun onSurfaceTextureUpdated(surface: SurfaceTexture) {}
        }

        // Request all standard runtime permissions once on app entry without racing redirects
        val missing = PermissionHelper.missingStartupPermissions(this)
        if (!PermissionHelper.promptedThisSession && missing.isNotEmpty()) {
            PermissionHelper.promptedThisSession = true
            startupPermLauncher.launch(missing)
        }

        selectTab(0)
    }

    override fun onResume() {
        super.onResume()
        if (!inProvisionStep && activeTab == 0) {
            if (ContextCompat.checkSelfPermission(this, Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED) {
                startCameraIfAvailable()
            }
        } else if (!inProvisionStep && activeTab == 1 && !carUseBle && lanReceiverSession == null) {
            startCarLanReceiver()
        }
    }

    override fun onPause() {
        releaseCamera()
        stopCarReceivers()
        super.onPause()
    }

    override fun onDestroy() {
        stopCarReceivers()
        super.onDestroy()
    }

    private fun cleanDeviceModelHint(): String {
        val model = Build.MODEL?.trim().orEmpty()
        return if (model.isNotBlank()) "例如：$model" else "例如：我的手机"
    }

    private fun defaultOwnerName(): String {
        val model = Build.MODEL?.trim().orEmpty().replace("\\s+".toRegex(), "")
        return if (model.isNotBlank()) model.take(18) else "OwnerPhone"
    }

    private fun selectTab(tab: Int) {
        inProvisionStep = false
        activeTab = tab
        binding.segmentTabs.visibility = View.VISIBLE
        binding.paneWifiProvision.visibility = View.GONE
        binding.paneScanImport.visibility = if (tab == 0) View.VISIBLE else View.GONE
        binding.paneCarReceive.visibility = if (tab == 1) View.VISIBLE else View.GONE
        binding.paneOwnerBind.visibility = if (tab == 2) View.VISIBLE else View.GONE

        val activeText = ContextCompat.getColor(this, R.color.mj_text_primary)
        val inactiveText = ContextCompat.getColor(this, R.color.mj_text_secondary)
        binding.tabScanImport.setBackgroundResource(if (tab == 0) R.drawable.bg_pill_tonal else 0)
        binding.tabScanImport.setTextColor(if (tab == 0) activeText else inactiveText)
        binding.tabCarReceive.setBackgroundResource(if (tab == 1) R.drawable.bg_pill_tonal else 0)
        binding.tabCarReceive.setTextColor(if (tab == 1) activeText else inactiveText)
        binding.tabOwnerBind.setBackgroundResource(if (tab == 2) R.drawable.bg_pill_tonal else 0)
        binding.tabOwnerBind.setTextColor(if (tab == 2) activeText else inactiveText)

        if (tab == 0) {
            stopCarReceivers()
            ensureCamera()
        } else {
            releaseCamera()
            if (tab == 1) {
                switchCarReceiveMode(carUseBle)
            } else {
                stopCarReceivers()
            }
        }
    }

    private fun stopCarReceivers() {
        lanReceiveJob?.cancel()
        lanReceiveJob = null
        lanReceiverSession?.close()
        lanReceiverSession = null
        bleScanJob?.cancel()
        bleScanJob = null
        blePullJob?.cancel()
        blePullJob = null
    }

    private fun switchCarReceiveMode(useBle: Boolean) {
        carUseBle = useBle
        stopCarReceivers()
        binding.groupCarLanReceive.visibility = if (!useBle) View.VISIBLE else View.GONE
        binding.groupCarBleReceive.visibility = if (useBle) View.VISIBLE else View.GONE
        val onWhite = ContextCompat.getColor(this, R.color.mj_on_white)
        val primary = ContextCompat.getColor(this, R.color.mj_text_primary)
        binding.btnCarModeLan.setBackgroundResource(if (!useBle) R.drawable.bg_pill_white else R.drawable.bg_pill_tonal)
        binding.btnCarModeLan.setTextColor(if (!useBle) onWhite else primary)
        binding.btnCarModeBle.setBackgroundResource(if (useBle) R.drawable.bg_pill_white else R.drawable.bg_pill_tonal)
        binding.btnCarModeBle.setTextColor(if (useBle) onWhite else primary)
        if (!useBle) {
            startCarLanReceiver()
        } else {
            binding.bleSenderListContainer.removeAllViews()
            renderBondedClassicDevices()
        }
    }

    private fun renderBondedClassicDevices() {
        val box = binding.bondedDeviceListContainer
        box.removeAllViews()
        val classicErr = classicBtShareTransport.checkAvailability()
        if (classicErr != null) {
            box.addView(TextView(this).apply {
                text = classicErr
                setTextColor(ContextCompat.getColor(context, R.color.mj_text_muted))
                textSize = 12f
                setPadding(UiHelpers.dp(context, 4), UiHelpers.dp(context, 4), UiHelpers.dp(context, 4), UiHelpers.dp(context, 4))
            })
            binding.tvCarBleStatus.setTextColor(ContextCompat.getColor(this, R.color.mj_text_secondary))
            binding.tvCarBleStatus.text = bleShareTransport.canScan() ?: "请先开启蓝牙，或切回「局域网/热点扫码」"
            return
        }
        val bonded = classicBtShareTransport.listBondedDevices()
        if (bonded.isEmpty()) {
            box.addView(TextView(this).apply {
                text = "暂无已配对手机，可先在车机系统蓝牙中与手机配对"
                setTextColor(ContextCompat.getColor(context, R.color.mj_text_muted))
                textSize = 12f
                setPadding(UiHelpers.dp(context, 4), UiHelpers.dp(context, 4), UiHelpers.dp(context, 4), UiHelpers.dp(context, 4))
            })
        } else {
            bonded.forEachIndexed { idx, dev ->
                val card = LinearLayout(this).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.CENTER_VERTICAL
                    setBackgroundResource(R.drawable.bg_card_md)
                    isClickable = true
                    isFocusable = true
                    setPadding(
                        UiHelpers.dp(context, 18),
                        UiHelpers.dp(context, 14),
                        UiHelpers.dp(context, 18),
                        UiHelpers.dp(context, 14)
                    )
                    layoutParams = LinearLayout.LayoutParams(
                        LinearLayout.LayoutParams.MATCH_PARENT,
                        LinearLayout.LayoutParams.WRAP_CONTENT
                    ).apply { if (idx > 0) topMargin = UiHelpers.dp(context, 10) }
                    setOnClickListener {
                        UiHelpers.hapticTap(it)
                        promptClassicBtPin(dev)
                    }
                }
                val title = TextView(this).apply {
                    layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
                    text = dev.name
                    setTextColor(ContextCompat.getColor(context, R.color.mj_text_primary))
                    textSize = 14f
                }
                val tag = TextView(this).apply {
                    text = "经典蓝牙"
                    setTextColor(ContextCompat.getColor(context, R.color.mj_text_secondary))
                    textSize = 12f
                }
                card.addView(title)
                card.addView(tag)
                box.addView(card)
            }
        }
        binding.tvCarBleStatus.setTextColor(ContextCompat.getColor(this, R.color.mj_text_secondary))
        binding.tvCarBleStatus.text = when {
            bonded.isNotEmpty() -> ""
            bleShareTransport.hasLeScanner() -> ""
            else -> "仅支持经典蓝牙，请先在系统蓝牙配对手机"
        }
    }

    private fun promptClassicBtPin(dev: BondedBtDevice) {
        UiHelpers.showTextInputDialog(
            this,
            "输入 6 位配对码",
            initial = "",
            hint = "见管理员手机弹窗",
            numericOnly = true,
            password = false
        ) { pin ->
            val cleanPin = pin.trim()
            if (cleanPin.length != 6 || !cleanPin.all { it in '0'..'9' }) {
                UiHelpers.showFeedback(this, "请输入手机上显示的 6 位数字配对码", FeedbackKind.WARN)
                return@showTextInputDialog
            }
            pullClassicBtToken(dev, cleanPin)
        }
    }

    private fun pullClassicBtToken(dev: BondedBtDevice, pin: String) {
        blePullJob?.cancel()
        bleScanJob?.cancel()
        binding.tvCarBleStatus.setTextColor(ContextCompat.getColor(this, R.color.mj_text_secondary))
        binding.tvCarBleStatus.text = "正在通过经典蓝牙连接 ${dev.name}..."

        blePullJob = lifecycleScope.launch {
            try {
                val token = classicBtShareTransport.pullToken(dev.device, pin)
                UiHelpers.hapticConfirm(binding.tvCarBleStatus)
                importToken(token)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                UiHelpers.hapticReject(binding.tvCarBleStatus)
                binding.tvCarBleStatus.setTextColor(ContextCompat.getColor(this@OnboardingActivity, R.color.mj_danger_coral))
                binding.tvCarBleStatus.text = e.message ?: "经典蓝牙接收失败，请确认手机停留在蓝牙发送弹窗"
                UiHelpers.showFeedback(this@OnboardingActivity, e.message ?: "接收失败", FeedbackKind.ERROR)
            }
        }
    }

    private fun startCarLanReceiver() {
        lanReceiveJob?.cancel()
        lanReceiverSession?.close()
        lanReceiverSession = null
        binding.ivCarReverseQr.setImageBitmap(null)
        binding.tvCarLanStatus.setTextColor(ContextCompat.getColor(this, R.color.mj_text_secondary))

        val session = try {
            KeyShareLanTransport.startReceiver()
        } catch (e: Exception) {
            binding.tvCarLanStatus.setTextColor(ContextCompat.getColor(this, R.color.mj_danger_coral))
            binding.tvCarLanStatus.text = e.message ?: "无法启动接收服务，请确认已连 Wi-Fi 或手机热点"
            return
        }

        lanReceiverSession = session
        val qr = QrUtils.encodeQrBitmap(session.payload.encode(), 1024)
        carReverseQrBitmap = qr
        QrUtils.bindCrispQr(binding.ivCarReverseQr, qr)
        binding.tvCarLanStatus.text = "等待管理员手机扫码推送（点击二维码可放大高亮）\n（已就绪 ${session.payload.ips.size} 个本地通道 · 180s 后过期）"

        lanReceiveJob = lifecycleScope.launch {
            try {
                val token = session.awaitToken(180_000L)
                UiHelpers.hapticConfirm(binding.ivCarReverseQr)
                importToken(token)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                binding.tvCarLanStatus.setTextColor(ContextCompat.getColor(this@OnboardingActivity, R.color.mj_danger_coral))
                binding.tvCarLanStatus.text = e.message ?: "等待超时，请点击刷新二维码"
            } finally {
                if (lanReceiverSession === session) lanReceiverSession = null
            }
        }
    }

    private fun startCarBleScan() {
        bleScanJob?.cancel()
        binding.bleSenderListContainer.removeAllViews()
        binding.btnCarBleScan.isEnabled = false
        binding.btnCarBleScan.text = "正在扫描..."
        binding.tvCarBleStatus.setTextColor(ContextCompat.getColor(this, R.color.mj_text_secondary))
        binding.tvCarBleStatus.text = "正在搜索附近的 MJGate 分享手机（8s）..."

        bleScanJob = lifecycleScope.launch {
            try {
                val list = bleShareTransport.scanSenders(8000L) { live ->
                    runOnUiThread { renderBleSenders(live) }
                }
                renderBleSenders(list)
                binding.tvCarBleStatus.text = if (list.isEmpty()) {
                    "未发现发送端，请确认手机已打开「蓝牙发送」或改用局域网扫码"
                } else {
                    "已发现 ${list.size} 台设备，点击对应手机输入 6 位配对码"
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                binding.tvCarBleStatus.setTextColor(ContextCompat.getColor(this@OnboardingActivity, R.color.mj_danger_coral))
                binding.tvCarBleStatus.text = e.message ?: "蓝牙扫描失败，请改用局域网/热点扫码"
            } finally {
                binding.btnCarBleScan.isEnabled = true
                binding.btnCarBleScan.text = "扫描附近分享手机"
            }
        }
    }

    private fun renderBleSenders(senders: List<DiscoveredShareSender>) {
        val box = binding.bleSenderListContainer
        box.removeAllViews()
        senders.forEachIndexed { idx, s ->
            val card = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setBackgroundResource(R.drawable.bg_card_md)
                isClickable = true
                isFocusable = true
                setPadding(
                    UiHelpers.dp(context, 18),
                    UiHelpers.dp(context, 14),
                    UiHelpers.dp(context, 18),
                    UiHelpers.dp(context, 14)
                )
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                ).apply { if (idx > 0) topMargin = UiHelpers.dp(context, 10) }
                setOnClickListener {
                    UiHelpers.hapticTap(it)
                    promptBleSharePin(s)
                }
            }
            val title = TextView(this).apply {
                layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
                text = s.label
                setTextColor(ContextCompat.getColor(context, R.color.mj_text_primary))
                textSize = 14f
            }
            val rssi = TextView(this).apply {
                text = "${s.rssi} dBm"
                setTextColor(ContextCompat.getColor(context, R.color.mj_text_secondary))
                textSize = 12f
            }
            card.addView(title)
            card.addView(rssi)
            box.addView(card)
        }
    }

    private fun promptBleSharePin(sender: DiscoveredShareSender) {
        UiHelpers.showTextInputDialog(
            this,
            "输入 6 位配对码",
            initial = "",
            hint = "见管理员手机弹窗",
            numericOnly = true,
            password = false
        ) { pin ->
            val cleanPin = pin.trim()
            if (cleanPin.length != 6 || !cleanPin.all { it in '0'..'9' }) {
                UiHelpers.showFeedback(this, "请输入手机上显示的 6 位数字配对码", FeedbackKind.WARN)
                return@showTextInputDialog
            }
            pullBleToken(sender, cleanPin)
        }
    }

    private fun pullBleToken(sender: DiscoveredShareSender, pin: String) {
        blePullJob?.cancel()
        bleScanJob?.cancel()
        binding.tvCarBleStatus.setTextColor(ContextCompat.getColor(this, R.color.mj_text_secondary))
        binding.tvCarBleStatus.text = "正在连接并校验配对码..."

        blePullJob = lifecycleScope.launch {
            try {
                // Allow head unit Bluetooth stack time to finish stopScan() before connectGatt()
                kotlinx.coroutines.delay(220L)
                val token = bleShareTransport.pullToken(sender.device, pin)
                UiHelpers.hapticConfirm(binding.tvCarBleStatus)
                importToken(token)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                UiHelpers.hapticReject(binding.tvCarBleStatus)
                binding.tvCarBleStatus.setTextColor(ContextCompat.getColor(this@OnboardingActivity, R.color.mj_danger_coral))
                binding.tvCarBleStatus.text = e.message ?: "接收失败，请核对配对码重试"
            }
        }
    }

    private fun ensureCamera() {
        if (!packageManager.hasSystemFeature(PackageManager.FEATURE_CAMERA_ANY)) {
            binding.tvScanHint.text = "当前设备无相机，请从相册选取或粘贴口令"
            return
        }
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED) {
            startCameraIfAvailable()
        } else {
            binding.tvScanHint.text = "请允许相机权限以扫码，或从相册选取"
        }
    }

    private fun startCameraIfAvailable() {
        if (camera != null || qrFound) return
        try {
            val cam = Camera.open()
            val best = scanHelper.attachAndConfigure(cam)
            if (best != null) {
                previewWidth = best.width
                previewHeight = best.height
            }
            camera = cam
            binding.rowScanTools.visibility = if (scanHelper.isZoomAvailable() || scanHelper.isTorchAvailable()) View.VISIBLE else View.GONE
            binding.btnScanZoom.visibility = if (scanHelper.isZoomAvailable()) View.VISIBLE else View.GONE
            binding.btnScanZoom.text = "变焦 ${scanHelper.currentZoomLabel()}"
            binding.btnScanTorch.visibility = if (scanHelper.isTorchAvailable()) View.VISIBLE else View.GONE
            binding.btnScanTorch.text = "补光灯"
            binding.btnScanTorch.setBackgroundResource(R.drawable.bg_pill_tonal)
            binding.btnScanTorch.setTextColor(ContextCompat.getColor(this, R.color.mj_text_primary))

            binding.cameraPreview.visibility = View.VISIBLE
            binding.ivQrPlaceholder.visibility = View.GONE
            if (binding.cameraPreview.isAvailable) {
                binding.cameraPreview.surfaceTexture?.let {
                    attachPreview(it, binding.cameraPreview.width, binding.cameraPreview.height)
                }
            }
        } catch (_: Exception) {
            scanHelper.detach()
            binding.rowScanTools.visibility = View.GONE
            binding.cameraPreview.visibility = View.GONE
            binding.ivQrPlaceholder.visibility = View.VISIBLE
            binding.tvScanHint.text = "无法打开相机，请从相册选取或粘贴口令"
        }
    }

    private fun attachPreview(surface: SurfaceTexture, viewWidth: Int, viewHeight: Int) {
        val cam = camera ?: return
        try {
            cam.setDisplayOrientation(90)
            applyCenterCropTransform(viewWidth, viewHeight)
            cam.setPreviewTexture(surface)
            cam.setPreviewCallback { data, c ->
                if (qrFound || !decodingFrame.compareAndSet(false, true)) return@setPreviewCallback
                val size = try { c.parameters.previewSize } catch (_: Exception) { null }
                if (size == null) {
                    decodingFrame.set(false)
                    return@setPreviewCallback
                }
                val tryFull = (++scanFrameCounter % 3 == 0)
                lifecycleScope.launch(Dispatchers.Default) {
                    val result = QrUtils.decodeYuv(data, size.width, size.height, tryFullFrameFallback = tryFull)
                    decodingFrame.set(false)
                    if (result != null && result.trim().startsWith(ShareToken.PREFIX)) {
                        qrFound = true
                        withContext(Dispatchers.Main) {
                            releaseCamera()
                            importToken(result.trim())
                        }
                    }
                }
            }
            cam.startPreview()
        } catch (_: Exception) {
            releaseCamera()
        }
    }

    private fun applyCenterCropTransform(viewWidth: Int, viewHeight: Int) {
        if (viewWidth <= 0 || viewHeight <= 0 || previewWidth <= 0 || previewHeight <= 0) return
        // Because setDisplayOrientation(90) rotates the camera frame into portrait:
        val bufferW = previewHeight.toFloat()
        val bufferH = previewWidth.toFloat()
        val scale = maxOf(viewWidth / bufferW, viewHeight / bufferH)
        val scaledW = bufferW * scale
        val scaledH = bufferH * scale
        val dx = (viewWidth - scaledW) / 2f
        val dy = (viewHeight - scaledH) / 2f
        val matrix = Matrix().apply {
            setScale(scaledW / viewWidth, scaledH / viewHeight)
            postTranslate(dx, dy)
        }
        binding.cameraPreview.setTransform(matrix)
    }

    private fun releaseCamera() {
        scanHelper.detach()
        binding.rowScanTools.visibility = View.GONE
        val cam = camera ?: return
        camera = null
        try {
            cam.setPreviewCallback(null)
            cam.stopPreview()
            cam.release()
        } catch (_: Exception) {
        }
    }

    private fun importToken(raw: String) {
        try {
            val token = ShareToken.decode(raw)
            val profile = GateDeviceProfile(
                id = "${token.deviceId}_${token.slotId}",
                displayName = token.displayName?.takeIf { it.isNotBlank() } ?: "MJGate",
                deviceId = token.deviceId,
                slotId = token.slotId,
                role = token.role,
                keyB64 = token.keyB64,
                lastSentCounter = 0L,
                staticIp = token.ip.orEmpty(),
                mdnsHost = token.host ?: "mjgate.local",
                apSsid = token.apSsid.orEmpty(),
                apPass = token.apPass.orEmpty(),
                remoteUrl = token.remoteUrl.orEmpty(),
                remoteHeaderName = token.remoteHeaderName?.ifBlank { GateDeviceProfile.DEFAULT_REMOTE_HEADER }
                    ?: GateDeviceProfile.DEFAULT_REMOTE_HEADER,
                remoteHeaderValue = token.remoteHeaderValue.orEmpty(),
                cfAccessClientId = token.cfAccessClientId.orEmpty(),
                cfAccessClientSecret = token.cfAccessClientSecret.orEmpty(),
                gateLat = token.gateLat,
                gateLng = token.gateLng,
                geofenceRadiusM = token.geofenceRadiusM ?: GateDeviceProfile.DEFAULT_GEOFENCE_RADIUS_M,
                ch1Label = token.ch1Label?.takeIf { it.isNotBlank() } ?: "大门",
                ch2Label = token.ch2Label?.takeIf { it.isNotBlank() } ?: "单扇门",
                ch1Icon = GateIconCatalog.normalize(token.ch1Icon, 1),
                ch2Icon = GateIconCatalog.normalize(token.ch2Icon, 2),
                ch1Style = token.ch1Style ?: ButtonCircleStyle.WHITE,
                ch2Style = token.ch2Style ?: ButtonCircleStyle.WHITE,
                ch1Mode = token.ch1Mode ?: RelayMode.INCHING,
                ch2Mode = token.ch2Mode ?: RelayMode.INCHING,
                ch1InchingMs = token.ch1InchingMs ?: 500,
                ch2InchingMs = token.ch2InchingMs ?: 500,
                keyLabel = token.name,
                camLanUrl = token.camLanUrl.orEmpty(),
                camRemoteUrl = token.camRemoteUrl.orEmpty(),
                camStreamSd = token.camStreamSd.orEmpty(),
                camStreamHd = token.camStreamHd.orEmpty(),
                camHeaderName = token.camHeaderName?.ifBlank { GateDeviceProfile.DEFAULT_REMOTE_HEADER }
                    ?: GateDeviceProfile.DEFAULT_REMOTE_HEADER,
                camHeaderValue = token.camHeaderValue.orEmpty(),
                camReuseGateAuth = token.camReuseGateAuth,
                camBasicUser = token.camBasicUser.orEmpty(),
                camBasicPass = token.camBasicPass.orEmpty(),
                homeWifis = token.homeWifis.orEmpty()
            )
            if (!token.updateUrl.isNullOrBlank()) {
                app.prefs.appUpdateUrl = token.updateUrl
            }
            app.repo.upsertDevice(profile, setActive = true)
            GateWidgetProvider.refreshAll(this)
            UiHelpers.toast(this, "已导入 ${token.name}（Slot ${token.slotId}）")
            goToMain()
        } catch (e: Exception) {
            qrFound = false
            UiHelpers.toast(this, "导入失败：${e.message}")
        }
    }

    private fun performOwnerBind() {
        val pin = binding.etSetupPin.text.toString().trim()
        val cardName = binding.etPairDeviceCardName.text.toString().trim()
        val name = binding.etOwnerName.text.toString().trim().ifBlank { defaultOwnerName() }
        val host = binding.etPairHost.text.toString().trim()
        if (pin.length !in 6..11) {
            binding.tvPairStatus.text = "请输入 6~11 位安装配对码"
            return
        }
        binding.btnPairBind.isEnabled = false
        binding.tvPairStatus.text = "正在发起加密绑定..."
        lifecycleScope.launch {
            try {
                val profile = app.router.pairBindOwner(host, pin, name, deviceCardName = cardName)
                boundProfile = profile
                GateWidgetProvider.refreshAll(this@OnboardingActivity)
                UiHelpers.toast(this@OnboardingActivity, "绑定成功：${profile.deviceId} (Slot 0)")

                // Check if device already has Wi-Fi STA connected; if not, open Step 2 provisioning wizard
                val alreadyOnline = try {
                    val res = app.router.executeCommand(
                        profile, "status", null,
                        allowSoftAp = false,
                        modeOverride = TransportMode.AUTO
                    )
                    val st = app.router.parseStatus(res.json)
                    app.repo.updateCachedFwVersion(profile.id, st.fw)
                    st.staOk && st.staIp.isNotBlank() && st.staIp != "0.0.0.0"
                } catch (_: Exception) {
                    false
                }

                if (alreadyOnline) {
                    goToMain()
                } else {
                    enterWifiProvisionStep()
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                binding.tvPairStatus.text = "绑定失败：${e.message}"
                binding.btnPairBind.isEnabled = true
            }
        }
    }

    private fun enterWifiProvisionStep() {
        inProvisionStep = true
        provisionCompleted = false
        releaseCamera()
        binding.btnBack.visibility = View.VISIBLE
        binding.segmentTabs.visibility = View.GONE
        binding.paneScanImport.visibility = View.GONE
        binding.paneCarReceive.visibility = View.GONE
        binding.paneOwnerBind.visibility = View.GONE
        binding.paneWifiProvision.visibility = View.VISIBLE
        binding.btnRestoreFromBackup.visibility = View.GONE
        binding.tvOnboardTitle.text = "首次配网"
        binding.tvOnboardSub.text = "让门控接入家庭 2.4GHz 局域网"

        val currentSsid = app.router.softAp.currentSsid().orEmpty()
        if (currentSsid.isNotBlank() && !currentSsid.startsWith("MJGate-", ignoreCase = true)) {
            binding.etProvSsid.setText(currentSsid)
        }
    }

    private fun showWifiPicker() {
        val list = app.router.softAp.scanNearby24GhzSsids()
        if (list.isEmpty()) {
            UiHelpers.toast(this, "未扫描到附近 2.4G Wi-Fi，请检查定位权限或手动输入")
            return
        }
        val labels = list.map { "${it.first}  (${it.second} dBm)" }.toTypedArray()
        MaterialAlertDialogBuilder(this)
            .setTitle("选择 2.4GHz Wi-Fi")
            .setItems(labels) { _, which ->
                binding.etProvSsid.setText(list[which].first)
            }
            .show()
    }

    private fun performWifiProvision() {
        val dev = boundProfile ?: app.repo.getActiveDevice() ?: return
        val ssid = binding.etProvSsid.text.toString().trim()
        val pass = binding.etProvPass.text.toString()
        val useStatic = binding.swProvStaticIp.isChecked
        val staticIp = binding.etProvStaticIp.text.toString().trim()
        val staticGw = binding.etProvStaticGw.text.toString().trim()
        val staticMask = binding.etProvStaticMask.text.toString().trim().ifBlank { "255.255.255.0" }

        if (ssid.isBlank()) {
            binding.tvProvStatus.text = "请先填写或选择 2.4G Wi-Fi 名称"
            return
        }
        if (useStatic && (staticIp.isBlank() || staticGw.isBlank())) {
            binding.tvProvStatus.text = "启用静态 IP 时请填写 IP 与默认网关"
            return
        }

        val args = JSONObject().apply {
            put("wifi_enabled", true)
            put("sta_ssid", ssid)
            put("sta_pass", pass)
            put("use_static_ip", useStatic)
            if (useStatic) {
                put("static_ip", staticIp)
                put("static_gw", staticGw)
                put("static_mask", staticMask)
                put("static_dns", staticGw)
            }
        }

        binding.btnProvSubmit.isEnabled = false
        binding.tvProvStatus.text = "正在下发 Wi-Fi 配置..."
        lifecycleScope.launch {
            try {
                app.router.executeCommand(
                    dev, "net_set", args,
                    allowSoftAp = false,
                    modeOverride = TransportMode.AUTO
                )
                binding.tvProvStatus.text = "已下发配网，正在等待门控获取局域网 IP..."

                var gotIp = ""
                var gotRssi = 0
                for (attempt in 1..10) {
                    delay(1500L)
                    try {
                        val stRes = app.router.executeCommand(
                            dev, "status", null,
                            allowSoftAp = false,
                            modeOverride = TransportMode.AUTO
                        )
                        val st = app.router.parseStatus(stRes.json)
                        app.repo.updateCachedFwVersion(dev.id, st.fw)
                        if (st.staOk && st.staIp.isNotBlank() && st.staIp != "0.0.0.0") {
                            gotIp = st.staIp
                            gotRssi = st.rssi
                            break
                        }
                    } catch (_: Exception) {
                    }
                    binding.tvProvStatus.text = "正在等待门控连网（$attempt/10）..."
                }

                if (gotIp.isNotBlank()) {
                    val latest = app.repo.getActiveDevice() ?: dev
                    val savedStatic = if (useStatic) staticIp else latest.staticIp
                    app.repo.upsertDevice(latest.copy(staticIp = savedStatic))
                    HomeWifiEntry.create(ssid, null)?.let { app.repo.addHomeWifiEntry(latest.id, it) }
                    app.prefs.homeWifiSsid = ssid
                    provisionCompleted = true
                    binding.btnProvSubmit.isEnabled = true
                    binding.btnProvSubmit.text = "进入主页"
                    binding.btnProvSkip.visibility = View.GONE
                    binding.tvProvStatus.text = "配网成功 · 当前局域网 IP：$gotIp（$gotRssi dBm）"
                } else {
                    binding.btnProvSubmit.isEnabled = true
                    binding.tvProvStatus.text = "配置已下发，但暂未收到连网确认。请确认密码正确且为 2.4G Wi-Fi，可重试或先进入主页。"
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                binding.btnProvSubmit.isEnabled = true
                binding.tvProvStatus.text = "下发配网失败：${e.message}"
            }
        }
    }

    private fun goToMain() {
        val target = if (app.prefs.carModeEnabled) CarDashboardActivity::class.java else MainActivity::class.java
        startActivity(
            Intent(this, target)
                .addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP)
        )
        finish()
    }
}
