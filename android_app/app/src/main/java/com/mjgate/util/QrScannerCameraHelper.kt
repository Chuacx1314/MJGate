package com.mjgate.util

import android.graphics.Rect
import android.hardware.Camera
import android.os.Handler
import android.os.Looper
import android.view.MotionEvent
import android.view.View
import android.view.animation.DecelerateInterpolator
import kotlin.math.abs

/**
 * Shared Camera1 helper for pure-Kotlin ZXing QR scanners (0 native .so, API 23+ compatible):
 * - Best preview size selection (4:3 / 16:9 closest to 1280px wide)
 * - Smart focus mode fallback (CONTINUOUS_PICTURE -> MACRO -> AUTO) + gentle periodic AF nudge
 * - Tap-to-focus with metering area mapping + animated focus ring view
 * - Zoom step toggling (1x -> 1.5x -> 2x) so users can hold phone 20–30cm back for sharp focus
 * - Torch toggle when supported
 */
@Suppress("DEPRECATION")
class QrScannerCameraHelper(
    private val previewView: View,
    private val focusRingView: View? = null
) {
    private val handler = Handler(Looper.getMainLooper())
    private var activeCamera: Camera? = null
    private var currentZoomLevelIndex = 0
    private var zoomCandidates: List<Int> = listOf(0)
    private var torchEnabled = false
    private var needsPeriodicAf = false
    private var autoFocusBusy = false

    private val periodicAfRunnable = object : Runnable {
        override fun run() {
            val cam = activeCamera ?: return
            if (needsPeriodicAf && !autoFocusBusy) {
                triggerAutoFocus(cam)
            }
            handler.postDelayed(this, PERIODIC_AF_MS)
        }
    }

    fun chooseBestPreviewSize(sizes: List<Camera.Size>?): Camera.Size? {
        if (sizes.isNullOrEmpty()) return null
        val reasonable = sizes.filter { it.width in 640..1920 && it.height >= 480 }
        val pool = if (reasonable.isNotEmpty()) reasonable else sizes
        return pool.minByOrNull { s ->
            val ratio = s.width.toFloat() / s.height.toFloat()
            minOf(abs(ratio - 4f / 3f), abs(ratio - 16f / 9f)) * 1000f + abs(s.width - 1280).toFloat()
        }
    }

    fun attachAndConfigure(camera: Camera): Camera.Size? {
        activeCamera = camera
        torchEnabled = false
        currentZoomLevelIndex = 0
        autoFocusBusy = false
        handler.removeCallbacks(periodicAfRunnable)

        val params = camera.parameters
        val best = chooseBestPreviewSize(params.supportedPreviewSizes)
        if (best != null) {
            params.setPreviewSize(best.width, best.height)
        }

        val modes = params.supportedFocusModes.orEmpty()
        when {
            modes.contains(Camera.Parameters.FOCUS_MODE_CONTINUOUS_PICTURE) -> {
                params.focusMode = Camera.Parameters.FOCUS_MODE_CONTINUOUS_PICTURE
                needsPeriodicAf = false
            }
            modes.contains(Camera.Parameters.FOCUS_MODE_MACRO) -> {
                params.focusMode = Camera.Parameters.FOCUS_MODE_MACRO
                needsPeriodicAf = true
            }
            modes.contains(Camera.Parameters.FOCUS_MODE_AUTO) -> {
                params.focusMode = Camera.Parameters.FOCUS_MODE_AUTO
                needsPeriodicAf = true
            }
            else -> needsPeriodicAf = false
        }

        zoomCandidates = buildZoomCandidates(params)
        if (params.isZoomSupported && zoomCandidates.isNotEmpty()) {
            params.zoom = zoomCandidates[0]
        }

        try {
            camera.parameters = params
        } catch (_: Exception) {
        }

        if (needsPeriodicAf) {
            handler.postDelayed(periodicAfRunnable, 800L)
        }
        return best
    }

    fun detach() {
        handler.removeCallbacks(periodicAfRunnable)
        activeCamera = null
        torchEnabled = false
        autoFocusBusy = false
        focusRingView?.visibility = View.GONE
    }

    fun isZoomAvailable(): Boolean = zoomCandidates.size > 1

    fun isTorchAvailable(): Boolean {
        val cam = activeCamera ?: return false
        return try {
            cam.parameters.supportedFlashModes?.contains(Camera.Parameters.FLASH_MODE_TORCH) == true
        } catch (_: Exception) {
            false
        }
    }

    fun cycleZoom(): String {
        val cam = activeCamera ?: return "1.0x"
        if (zoomCandidates.size <= 1) return "1.0x"
        currentZoomLevelIndex = (currentZoomLevelIndex + 1) % zoomCandidates.size
        val zoomIdx = zoomCandidates[currentZoomLevelIndex]
        return try {
            val params = cam.parameters
            params.zoom = zoomIdx
            cam.parameters = params
            val ratio = (params.zoomRatios?.getOrNull(zoomIdx) ?: 100) / 100f
            String.format(java.util.Locale.US, "%.1fx", ratio)
        } catch (_: Exception) {
            "1.0x"
        }
    }

    fun currentZoomLabel(): String {
        val cam = activeCamera ?: return "1.0x"
        return try {
            val idx = zoomCandidates.getOrElse(currentZoomLevelIndex) { 0 }
            val ratio = (cam.parameters.zoomRatios?.getOrNull(idx) ?: 100) / 100f
            String.format(java.util.Locale.US, "%.1fx", ratio)
        } catch (_: Exception) {
            "1.0x"
        }
    }

    fun toggleTorch(): Boolean {
        val cam = activeCamera ?: return false
        if (!isTorchAvailable()) return false
        torchEnabled = !torchEnabled
        return try {
            val params = cam.parameters
            params.flashMode = if (torchEnabled) Camera.Parameters.FLASH_MODE_TORCH else Camera.Parameters.FLASH_MODE_OFF
            cam.parameters = params
            torchEnabled
        } catch (_: Exception) {
            torchEnabled = false
            false
        }
    }

    fun handleTapToFocus(ev: MotionEvent): Boolean {
        if (ev.actionMasked != MotionEvent.ACTION_UP) return true
        val cam = activeCamera ?: return false
        showFocusRing(ev.x, ev.y)
        try {
            val params = cam.parameters
            val rect = mapTapToSensorRect(ev.x, ev.y, previewView.width, previewView.height)
            if (params.maxNumFocusAreas > 0) {
                params.focusAreas = listOf(Camera.Area(rect, 1000))
            }
            if (params.maxNumMeteringAreas > 0) {
                params.meteringAreas = listOf(Camera.Area(rect, 1000))
            }
            val modes = params.supportedFocusModes.orEmpty()
            if (modes.contains(Camera.Parameters.FOCUS_MODE_AUTO)) {
                params.focusMode = Camera.Parameters.FOCUS_MODE_AUTO
            }
            cam.parameters = params
        } catch (_: Exception) {
        }
        triggerAutoFocus(cam)
        return true
    }

    private fun triggerAutoFocus(cam: Camera) {
        if (autoFocusBusy) return
        autoFocusBusy = true
        try {
            cam.cancelAutoFocus()
            cam.autoFocus { _, c ->
                autoFocusBusy = false
                if (activeCamera === c && !needsPeriodicAf) {
                    // Return gently to continuous picture mode after manual lock
                    handler.postDelayed({
                        val still = activeCamera ?: return@postDelayed
                        if (still === c) {
                            try {
                                val p = still.parameters
                                if (p.supportedFocusModes?.contains(Camera.Parameters.FOCUS_MODE_CONTINUOUS_PICTURE) == true) {
                                    p.focusMode = Camera.Parameters.FOCUS_MODE_CONTINUOUS_PICTURE
                                    still.parameters = p
                                }
                            } catch (_: Exception) {
                            }
                        }
                    }, 1800L)
                }
            }
        } catch (_: Exception) {
            autoFocusBusy = false
        }
    }

    private fun showFocusRing(x: Float, y: Float) {
        val ring = focusRingView ?: return
        ring.animate().cancel()
        ring.x = x - ring.width / 2f
        ring.y = y - ring.height / 2f
        ring.scaleX = 1.25f
        ring.scaleY = 1.25f
        ring.alpha = 1f
        ring.visibility = View.VISIBLE
        ring.animate()
            .scaleX(0.88f)
            .scaleY(0.88f)
            .setDuration(220L)
            .setInterpolator(DecelerateInterpolator())
            .withEndAction {
                ring.animate()
                    .alpha(0f)
                    .setStartDelay(550L)
                    .setDuration(260L)
                    .withEndAction { ring.visibility = View.GONE }
                    .start()
            }
            .start()
    }

    private fun buildZoomCandidates(params: Camera.Parameters): List<Int> {
        if (!params.isZoomSupported) return listOf(0)
        val ratios = params.zoomRatios ?: return listOf(0)
        val targets = listOf(100, 150, 200)
        val picks = ArrayList<Int>(3)
        for (target in targets) {
            val idx = ratios.indices.minByOrNull { abs(ratios[it] - target) } ?: continue
            val ratio = ratios[idx]
            if (target == 100 || (ratio >= target - 20 && !picks.contains(idx))) {
                if (!picks.contains(idx)) picks.add(idx)
            }
        }
        return if (picks.isEmpty()) listOf(0) else picks
    }

    private fun mapTapToSensorRect(x: Float, y: Float, w: Int, h: Int): Rect {
        if (w <= 0 || h <= 0) return Rect(-150, -150, 150, 150)
        // Compensate 90-degree portrait display rotation: view (x,y) -> sensor (y, w-x)
        val sx = ((y / h) * 2000f - 1000f).toInt()
        val sy = (((w - x) / w) * 2000f - 1000f).toInt()
        val r = 160
        val left = (sx - r).coerceIn(-1000, 1000 - r)
        val top = (sy - r).coerceIn(-1000, 1000 - r)
        val right = (left + r * 2).coerceIn(left + 10, 1000)
        val bottom = (top + r * 2).coerceIn(top + 10, 1000)
        return Rect(left, top, right, bottom)
    }

    companion object {
        private const val PERIODIC_AF_MS = 2500L
    }
}
