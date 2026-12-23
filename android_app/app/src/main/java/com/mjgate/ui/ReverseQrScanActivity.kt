package com.mjgate.ui

import android.Manifest
import android.content.pm.PackageManager
import android.graphics.Matrix
import android.graphics.SurfaceTexture
import android.hardware.Camera
import android.os.Bundle
import android.view.TextureView
import android.view.View
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.lifecycle.lifecycleScope
import com.mjgate.R
import com.mjgate.databinding.ActivityReverseQrScanBinding
import com.mjgate.model.ReverseSharePayload
import com.mjgate.transport.KeyShareLanTransport
import com.mjgate.util.FeedbackKind
import com.mjgate.util.QrUtils
import com.mjgate.util.UiHelpers
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.abs

@Suppress("DEPRECATION")
class ReverseQrScanActivity : AppCompatActivity() {
    private lateinit var binding: ActivityReverseQrScanBinding
    private var shareToken = ""
    private var camera: Camera? = null
    private var previewWidth = 0
    private var previewHeight = 0
    private val decodingFrame = AtomicBoolean(false)
    private var qrFound = false

    private val camPermLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { granted ->
        if (granted) startCameraIfAvailable()
        else binding.tvReverseStatus.text = "未授予相机权限，无法扫描车机二维码"
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityReverseQrScanBinding.inflate(layoutInflater)
        setContentView(binding.root)
        UiHelpers.applySystemBarInsets(this, binding.root)

        shareToken = intent.getStringExtra("share_token").orEmpty()
        if (shareToken.isBlank()) {
            finish()
            return
        }

        binding.btnBack.setOnClickListener { finish() }
        binding.btnReverseRetry.setOnClickListener {
            UiHelpers.hapticTap(it)
            qrFound = false
            binding.btnReverseRetry.visibility = View.GONE
            binding.pbReverseSending.visibility = View.GONE
            binding.tvReverseStatus.setTextColor(ContextCompat.getColor(this, R.color.mj_text_secondary))
            binding.tvReverseStatus.text = "请对准车机「车机接收」页面上的二维码"
            startCameraIfAvailable()
        }

        binding.reverseCamPreview.surfaceTextureListener = object : TextureView.SurfaceTextureListener {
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

        if (ContextCompat.checkSelfPermission(this, Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED) {
            startCameraIfAvailable()
        } else {
            camPermLauncher.launch(Manifest.permission.CAMERA)
        }
    }

    override fun onResume() {
        super.onResume()
        if (!qrFound && ContextCompat.checkSelfPermission(this, Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED) {
            startCameraIfAvailable()
        }
    }

    override fun onPause() {
        releaseCamera()
        super.onPause()
    }

    private fun startCameraIfAvailable() {
        if (camera != null || qrFound) return
        try {
            val cam = Camera.open()
            val params = cam.parameters
            val best = chooseBestPreviewSize(params.supportedPreviewSizes)
            if (best != null) {
                params.setPreviewSize(best.width, best.height)
                previewWidth = best.width
                previewHeight = best.height
            }
            if (params.supportedFocusModes?.contains(Camera.Parameters.FOCUS_MODE_CONTINUOUS_PICTURE) == true) {
                params.focusMode = Camera.Parameters.FOCUS_MODE_CONTINUOUS_PICTURE
            }
            cam.parameters = params
            camera = cam
            binding.reverseCamPreview.visibility = View.VISIBLE
            binding.ivReverseCamPlaceholder.visibility = View.GONE
            if (binding.reverseCamPreview.isAvailable) {
                binding.reverseCamPreview.surfaceTexture?.let {
                    attachPreview(it, binding.reverseCamPreview.width, binding.reverseCamPreview.height)
                }
            }
        } catch (_: Exception) {
            binding.reverseCamPreview.visibility = View.GONE
            binding.ivReverseCamPlaceholder.visibility = View.VISIBLE
            binding.tvReverseStatus.text = "无法打开相机，请检查权限或改用蓝牙发送"
        }
    }

    private fun chooseBestPreviewSize(sizes: List<Camera.Size>?): Camera.Size? {
        if (sizes.isNullOrEmpty()) return null
        val reasonable = sizes.filter { it.width in 640..1920 && it.height >= 480 }
        val pool = if (reasonable.isNotEmpty()) reasonable else sizes
        return pool.minByOrNull { s ->
            val ratio = s.width.toFloat() / s.height.toFloat()
            minOf(abs(ratio - 4f / 3f), abs(ratio - 16f / 9f)) * 1000f + abs(s.width - 1280).toFloat()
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
                lifecycleScope.launch(Dispatchers.Default) {
                    val result = QrUtils.decodeYuv(data, size.width, size.height)
                    decodingFrame.set(false)
                    val clean = result?.trim().orEmpty()
                    if (clean.startsWith(ReverseSharePayload.PREFIX)) {
                        qrFound = true
                        withContext(Dispatchers.Main) {
                            releaseCamera()
                            pushToCar(clean)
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
        val bufferW = previewHeight.toFloat()
        val bufferH = previewWidth.toFloat()
        val scale = maxOf(viewWidth / bufferW, viewHeight / bufferH)
        val scaledW = bufferW * scale
        val scaledH = bufferH * scale
        val matrix = Matrix().apply {
            setScale(scaledW / viewWidth, scaledH / viewHeight)
            postTranslate((viewWidth - scaledW) / 2f, (viewHeight - scaledH) / 2f)
        }
        binding.reverseCamPreview.setTransform(matrix)
    }

    private fun pushToCar(qrRaw: String) {
        binding.pbReverseSending.visibility = View.VISIBLE
        binding.btnReverseRetry.visibility = View.GONE
        binding.tvReverseStatus.setTextColor(ContextCompat.getColor(this, R.color.mj_text_primary))
        binding.tvReverseStatus.text = "已识别车机，正在加密直传钥匙..."

        lifecycleScope.launch {
            try {
                val session = ReverseSharePayload.decode(qrRaw)
                val targetIp = KeyShareLanTransport.pushToken(session, shareToken)
                UiHelpers.hapticConfirm(binding.tvReverseStatus)
                binding.pbReverseSending.visibility = View.GONE
                binding.tvReverseStatus.setTextColor(ContextCompat.getColor(this@ReverseQrScanActivity, R.color.mj_dot_online))
                binding.tvReverseStatus.text = "✓ 已安全发送至车机 ($targetIp)"
                UiHelpers.showFeedback(this@ReverseQrScanActivity, "车机已接收并验证钥匙", FeedbackKind.SUCCESS)
                delay(900L)
                setResult(RESULT_OK)
                finish()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                UiHelpers.hapticReject(binding.tvReverseStatus)
                binding.pbReverseSending.visibility = View.GONE
                binding.tvReverseStatus.setTextColor(ContextCompat.getColor(this@ReverseQrScanActivity, R.color.mj_danger_coral))
                binding.tvReverseStatus.text = "发送失败：${e.message ?: "请检查网络是否同一局域网/热点"}"
                binding.btnReverseRetry.visibility = View.VISIBLE
            }
        }
    }

    private fun releaseCamera() {
        val cam = camera ?: return
        camera = null
        try {
            cam.setPreviewCallback(null)
            cam.stopPreview()
            cam.release()
        } catch (_: Exception) {
        }
    }
}
