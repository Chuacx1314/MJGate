package com.mjgate.ui

import android.animation.ObjectAnimator
import android.annotation.SuppressLint
import android.content.Intent
import android.content.res.ColorStateList
import android.os.Bundle
import android.view.MotionEvent
import android.view.View
import android.view.animation.LinearInterpolator
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.TextView
import androidx.activity.result.contract.ActivityResultContracts
import androidx.annotation.OptIn
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.lifecycle.lifecycleScope
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.VideoSize
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.ExoPlayer
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.mjgate.MJGateApp
import com.mjgate.R
import com.mjgate.databinding.ActivityMainBinding
import com.mjgate.model.DeviceStatus
import com.mjgate.model.GateApiException
import com.mjgate.model.GateDeviceProfile
import com.mjgate.model.GateIconCatalog
import com.mjgate.model.KeyRole
import com.mjgate.model.RelayMode
import com.mjgate.model.TransportLink
import com.mjgate.model.TransportMode
import com.mjgate.service.ProximityService
import com.mjgate.util.FeedbackKind
import com.mjgate.util.GateButtonFeedback
import com.mjgate.util.PermissionHelper
import com.mjgate.util.UiHelpers
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

class MainActivity : AppCompatActivity() {
    private lateinit var binding: ActivityMainBinding
    private val app by lazy { application as MJGateApp }

    private var activeProfile: GateDeviceProfile? = null
    private var currentLink: TransportLink = TransportLink.OFFLINE
    private var statusJob: Job? = null
    private var holdJob: Job? = null
    private var lockoutJob: Job? = null
    private var cooldownJob1: Job? = null
    private var cooldownJob2: Job? = null
    private var cooldownUntilMs1: Long = 0L
    private var cooldownUntilMs2: Long = 0L
    private var countdownJob1: Job? = null
    private var countdownJob2: Job? = null
    private var feedbackJob1: Job? = null
    private var feedbackJob2: Job? = null
    private var footerRestoreJob: Job? = null
    private var lockedOutUntilMs: Long = 0L
    private var lastStatus: DeviceStatus? = null
    private val inFlightChannels = HashSet<Int>()

    // Camera preview state (lazy, opt-in OFF by default, manual-play only)
    private var exoPlayer: ExoPlayer? = null
    private var activePlayerListener: Player.Listener? = null
    private var isCamPlaying = false
    private var isCamMuted = true
    private var isCamHd = false
    private var isCamRemote = false
    private var camVideoWidth = 0
    private var camVideoHeight = 0
    private var isHandingOffCamera = false
    private var hasSavedCamState = false
    private var camResumeConnecting = false
    private var camRefreshAnimator: ObjectAnimator? = null
    private var camOverlayVisible = true
    private var camSnapJob: Job? = null
    private var camStreamJob: Job? = null
    private var camOverlayHideJob: Job? = null

    private val softApListener: (Boolean, String?) -> Unit = { _, _ ->
        runOnUiThread { updateDisconnectApButton() }
    }

    private val permLauncher = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) {
        refreshStatus()
    }

    @SuppressLint("ClickableViewAccessibility")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (savedInstanceState != null) {
            hasSavedCamState = true
            isCamHd = savedInstanceState.getBoolean(STATE_CAM_IS_HD, app.prefs.cameraDefaultHd)
            isCamMuted = savedInstanceState.getBoolean(STATE_CAM_IS_MUTED, true)
            camResumeConnecting = savedInstanceState.getBoolean(STATE_CAM_RESUME_CONNECTING, false)
        }
        binding = ActivityMainBinding.inflate(layoutInflater)
        setContentView(binding.root)
        UiHelpers.applySystemBarInsets(this, binding.root)

        binding.deviceSwitcher.setOnClickListener { showDeviceSwitcher() }
        binding.btnTransportMode.setOnClickListener { showTransportModePicker() }
        binding.btnSettings.setOnClickListener {
            startActivity(Intent(this, SettingsHubActivity::class.java))
        }
        UiHelpers.styleSwipeRefresh(binding.swipeMain) {
            val dev = activeProfile
            if (dev == null) {
                binding.swipeMain.isRefreshing = false
                return@styleSwipeRefresh
            }
            UiHelpers.hapticTap(binding.swipeMain)
            app.router.invalidateProbes(dev.id)
            app.router.warmUp(dev)
            if (isCameraModeActive(dev) && !isCamPlaying && exoPlayer == null) {
                loadCameraSnapshot(dev, forceRefresh = true)
            }
            refreshStatus(fromPull = true)
        }

        binding.btnDisconnectAp.setOnClickListener {
            UiHelpers.hapticTap(it)
            app.router.softAp.disconnectActive()
            updateDisconnectApButton()
            UiHelpers.showFeedback(this, "已断开临时热点", FeedbackKind.INFO)
            refreshStatus()
        }
        binding.bannerLockout.setOnClickListener {
            UiHelpers.hapticTap(it)
            clearLockoutUi()
            refreshStatus()
        }

        setupChannelControl(1, binding.cardCh1)
        setupChannelControl(2, binding.cardCh2)
        setupChannelControl(1, binding.cardCompactCh1)
        setupChannelControl(2, binding.cardCompactCh2)
        setupCameraControls()
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putBoolean(STATE_CAM_IS_HD, isCamHd)
        outState.putBoolean(STATE_CAM_IS_MUTED, isCamMuted)
        outState.putBoolean(STATE_CAM_RESUME_CONNECTING, camResumeConnecting || (camStreamJob?.isActive == true && exoPlayer == null))
    }

    override fun onResume() {
        super.onResume()
        val dev = app.repo.getActiveDevice()
        if (dev == null) {
            startActivity(Intent(this, OnboardingActivity::class.java))
            finish()
            return
        }
        if (app.prefs.carModeEnabled) {
            startActivity(Intent(this, CarDashboardActivity::class.java))
            finish()
            return
        }
        activeProfile = dev
        isHandingOffCamera = false
        app.router.softAp.addSessionListener(softApListener)
        updateDisconnectApButton()
        renderTransportModePill()
        val resumedLive = if (isCameraModeActive(dev)) tryClaimReturnedCamera(dev) else false
        if (!resumedLive && !hasSavedCamState) {
            isCamHd = app.prefs.cameraDefaultHd
        }
        val shouldReconnect = camResumeConnecting
        camResumeConnecting = false
        hasSavedCamState = false
        renderProfile(dev)
        requestStartupPermissionsOnce()
        ProximityService.refreshIfActive(this)
        app.router.warmUp(dev)
        refreshStatus()
        if (isCameraModeActive(dev)) {
            updateCameraControlIcons(dev)
            if (!resumedLive) {
                if (shouldReconnect) {
                    startCameraStream(dev)
                } else {
                    loadCameraSnapshot(dev, forceRefresh = false)
                }
            }
        }
    }

    override fun onPause() {
        super.onPause()
        app.router.softAp.removeSessionListener(softApListener)
        statusJob?.cancel()
        statusJob = null
        holdJob?.cancel()
        holdJob = null
        feedbackJob1?.cancel()
        feedbackJob2?.cancel()
        cooldownJob1?.cancel()
        cooldownJob2?.cancel()
        footerRestoreJob?.cancel()
        countdownJob1?.cancel()
        countdownJob2?.cancel()
        activeProfile?.let { dev ->
            channelButtonViews(1).forEach { (btn, icon) -> GateButtonFeedback.restore(btn, icon, dev.ch1Style, animated = false) }
            channelButtonViews(2).forEach { (btn, icon) -> GateButtonFeedback.restore(btn, icon, dev.ch2Style, animated = false) }
        }
        camSnapJob?.cancel()
        camSnapJob = null
        setSnapshotRefreshing(false)
        camOverlayHideJob?.cancel()
        if (isChangingConfigurations && !isHandingOffCamera) {
            val player = exoPlayer
            if (player != null) {
                val frame = try {
                    if (binding.camPreviewView.textureView.isAvailable &&
                        binding.camPreviewView.textureView.visibility == View.VISIBLE
                    ) {
                        binding.camPreviewView.textureView.bitmap
                    } else {
                        null
                    }
                } catch (_: Exception) {
                    null
                }
                activePlayerListener?.let { l -> player.removeListener(l) }
                activePlayerListener = null
                player.clearVideoTextureView(binding.camPreviewView.textureView)
                if (app.cameraSession.beginHandoff(this, frame)) {
                    exoPlayer = null
                    isCamPlaying = false
                    isHandingOffCamera = true
                    return
                }
            } else if (camStreamJob?.isActive == true) {
                camResumeConnecting = true
            }
        }
        if (!isHandingOffCamera) {
            stopCameraStream(freezeLastFrame = true)
        }
    }

    companion object {
        private const val STATE_CAM_IS_HD = "cam_is_hd"
        private const val STATE_CAM_IS_MUTED = "cam_is_muted"
        private const val STATE_CAM_RESUME_CONNECTING = "cam_resume_connecting"
    }

    override fun onDestroy() {
        footerRestoreJob?.cancel()
        GateButtonFeedback.cancelAll(binding.btnCh1, binding.btnCh2, binding.btnCompactCh1, binding.btnCompactCh2)
        setSnapshotRefreshing(false)
        if (!isHandingOffCamera) {
            stopCameraStream(freezeLastFrame = false)
        }
        super.onDestroy()
    }

    private fun isCameraModeActive(dev: GateDeviceProfile?): Boolean =
        dev != null && app.prefs.cameraPreviewEnabled && dev.hasCameraConfig()

    private fun channelStatusViews(ch: Int): List<TextView> =
        if (ch == 1) listOf(binding.tvCh1Status, binding.tvCompactCh1Status)
        else listOf(binding.tvCh2Status, binding.tvCompactCh2Status)

    private fun channelCardViews(ch: Int): List<View> =
        if (ch == 1) listOf(binding.cardCh1, binding.cardCompactCh1)
        else listOf(binding.cardCh2, binding.cardCompactCh2)

    private fun channelButtonViews(ch: Int): List<Pair<FrameLayout, ImageView>> =
        if (ch == 1) listOf(binding.btnCh1 to binding.ivCh1Icon, binding.btnCompactCh1 to binding.ivCompactCh1Icon)
        else listOf(binding.btnCh2 to binding.ivCh2Icon, binding.btnCompactCh2 to binding.ivCompactCh2Icon)

    private fun setChannelStatusText(ch: Int, text: String?, colorRes: Int? = null) {
        val clean = text?.trim().orEmpty()
        val color = colorRes?.let { ContextCompat.getColor(this, it) }
        channelStatusViews(ch).forEach { tv ->
            if (clean.isEmpty()) {
                tv.text = ""
                tv.visibility = View.GONE
            } else {
                tv.text = clean
                if (color != null) tv.setTextColor(color)
                tv.visibility = View.VISIBLE
            }
        }
    }

    private fun setupCameraControls() {
        binding.camPreviewView.maxScale = 4.0f
        binding.camPreviewView.onSingleTap = {
            camOverlayVisible = !camOverlayVisible
            binding.camOverlayControls.visibility = if (camOverlayVisible) View.VISIBLE else View.GONE
            if (camOverlayVisible) scheduleCamOverlayHide() else camOverlayHideJob?.cancel()
        }
        binding.camPreviewView.onZoomChanged = { scale ->
            binding.swipeMain.isEnabled = (scale <= 1.02f)
            if (scale > 1.05f) {
                binding.tvCamZoomBadge.visibility = View.VISIBLE
                binding.tvCamZoomBadge.text = String.format(Locale.US, "%.1fx", scale)
            } else {
                binding.tvCamZoomBadge.visibility = View.GONE
            }
        }
        binding.tvCamZoomBadge.setOnClickListener {
            UiHelpers.hapticTap(it)
            binding.camPreviewView.resetZoom()
        }
        binding.btnCamRefreshSnap.setOnClickListener {
            val dev = activeProfile ?: return@setOnClickListener
            if (!isCameraModeActive(dev)) return@setOnClickListener
            UiHelpers.hapticTap(it)
            loadCameraSnapshot(dev, forceRefresh = true)
        }
        binding.btnCamCenterPlay.setOnClickListener {
            val dev = activeProfile ?: return@setOnClickListener
            UiHelpers.hapticTap(it)
            startCameraStream(dev)
        }
        binding.btnCamPlayPause.setOnClickListener {
            val dev = activeProfile ?: return@setOnClickListener
            UiHelpers.hapticTap(it)
            if (isCamPlaying || exoPlayer != null) {
                stopCameraStream(freezeLastFrame = true)
            } else {
                startCameraStream(dev)
            }
            scheduleCamOverlayHide()
        }
        binding.btnCamMute.setOnClickListener {
            val dev = activeProfile ?: return@setOnClickListener
            UiHelpers.hapticTap(it)
            isCamMuted = !isCamMuted
            exoPlayer?.let { p ->
                p.volume = if (isCamMuted) 0f else 1f
                app.cameraSession.updateMeta(this, p, isMuted = isCamMuted)
            }
            updateCameraControlIcons(dev)
            scheduleCamOverlayHide()
        }
        binding.btnCamQuality.setOnClickListener {
            val dev = activeProfile ?: return@setOnClickListener
            if (!dev.hasDualCameraStreams()) return@setOnClickListener
            UiHelpers.hapticTap(it)
            isCamHd = !isCamHd
            updateCameraControlIcons(dev)
            if (isCamPlaying || exoPlayer != null) {
                stopCameraStream(freezeLastFrame = true)
                startCameraStream(dev)
            } else {
                loadCameraSnapshot(dev, forceRefresh = false)
            }
            scheduleCamOverlayHide()
        }
        binding.btnCamFullscreen.setOnClickListener {
            val dev = activeProfile ?: return@setOnClickListener
            if (!dev.hasCameraConfig()) return@setOnClickListener
            UiHelpers.hapticTap(it)
            val player = exoPlayer
            var reuseSession = false
            if (player != null) {
                val frame = try {
                    if (binding.camPreviewView.textureView.isAvailable &&
                        binding.camPreviewView.textureView.visibility == View.VISIBLE
                    ) {
                        binding.camPreviewView.textureView.bitmap
                    } else {
                        null
                    }
                } catch (_: Exception) {
                    null
                }
                if (frame != null) {
                    binding.camPreviewView.showSnapshot(frame)
                }
                activePlayerListener?.let { l -> player.removeListener(l) }
                activePlayerListener = null
                player.clearVideoTextureView(binding.camPreviewView.textureView)
                reuseSession = app.cameraSession.beginHandoff(this, frame)
                if (reuseSession) {
                    exoPlayer = null
                    isCamPlaying = false
                    isHandingOffCamera = true
                    camOverlayHideJob?.cancel()
                }
            }
            if (!reuseSession) {
                stopCameraStream(freezeLastFrame = true)
            }
            val intent = Intent(this, CameraFullscreenActivity::class.java).apply {
                putExtra("auto_play", true)
                putExtra("reuse_session", reuseSession)
                putExtra("prefer_hd", isCamHd)
                putExtra("muted", isCamMuted)
            }
            startActivity(intent)
        }
    }

    private fun updateCameraControlIcons(dev: GateDeviceProfile) {
        binding.btnCamPlayPause.setImageResource(if (isCamPlaying) R.drawable.ic_pause else R.drawable.ic_play)
        binding.btnCamMute.setImageResource(if (isCamMuted) R.drawable.ic_volume_off else R.drawable.ic_volume)
        binding.btnCamQuality.visibility = if (dev.hasDualCameraStreams()) View.VISIBLE else View.GONE
        binding.btnCamQuality.text = if (isCamHd) "高清" else "流畅"
    }

    private fun scheduleCamOverlayHide() {
        camOverlayHideJob?.cancel()
        camOverlayHideJob = lifecycleScope.launch {
            delay(3000L)
            if (isCamPlaying) {
                camOverlayVisible = false
                binding.camOverlayControls.visibility = View.GONE
            }
        }
    }

    private fun setCamDotColor(colorRes: Int) {
        binding.vCamDot.backgroundTintList =
            ColorStateList.valueOf(ContextCompat.getColor(this, colorRes))
    }

    private fun formatSnapTime(tsMs: Long): String =
        SimpleDateFormat("HH:mm", Locale.US).format(Date(tsMs))

    private fun setSnapshotRefreshing(refreshing: Boolean) {
        if (refreshing) {
            binding.btnCamRefreshSnap.isEnabled = false
            binding.btnCamRefreshSnap.alpha = 0.72f
            if (camRefreshAnimator?.isRunning != true) {
                camRefreshAnimator?.cancel()
                camRefreshAnimator = ObjectAnimator.ofFloat(binding.btnCamRefreshSnap, View.ROTATION, 0f, 360f).apply {
                    duration = 850L
                    repeatCount = ObjectAnimator.INFINITE
                    interpolator = LinearInterpolator()
                    start()
                }
            }
        } else {
            camRefreshAnimator?.cancel()
            camRefreshAnimator = null
            binding.btnCamRefreshSnap.rotation = 0f
            binding.btnCamRefreshSnap.isEnabled = true
            binding.btnCamRefreshSnap.alpha = 1f
        }
    }

    private fun tryClaimReturnedCamera(dev: GateDeviceProfile): Boolean {
        val claimed = app.cameraSession.claim(
            newOwner = this,
            expectedDeviceId = dev.id,
            expectedStreamName = null
        ) ?: return false
        isCamHd = claimed.isHd
        isCamMuted = claimed.isMuted
        isCamRemote = claimed.isRemote
        camVideoWidth = claimed.videoWidth
        camVideoHeight = claimed.videoHeight
        if (claimed.transitionFrame != null) {
            binding.camPreviewView.showSnapshot(claimed.transitionFrame)
        }
        if (claimed.videoWidth > 0 && claimed.videoHeight > 0) {
            binding.camPreviewView.setVideoDimensions(claimed.videoWidth, claimed.videoHeight)
        }
        attachExoPlayer(dev, claimed.player, claimed.streamName, claimed.isRemote)
        if (claimed.player.playbackState == Player.STATE_READY || claimed.isPlaying) {
            isCamPlaying = true
            binding.pbCamLoading.visibility = View.GONE
            binding.btnCamCenterPlay.visibility = View.GONE
            binding.tvCamCenterMsg.visibility = View.GONE
            binding.camPreviewView.showLiveVideo()
            val linkLabel = if (claimed.isRemote) "远程" else "LAN"
            val qLabel = if (isCamHd) "高清" else "流畅"
            binding.tvCamStatus.text = "LIVE · $linkLabel · $qLabel"
            setCamDotColor(if (claimed.isRemote) R.color.mj_ha_blue else R.color.mj_dot_online)
            scheduleCamOverlayHide()
        } else {
            binding.pbCamLoading.visibility = View.VISIBLE
            binding.btnCamCenterPlay.visibility = View.GONE
            binding.tvCamStatus.text = "缓冲中 · ${if (claimed.isRemote) "远程" else "LAN"}"
            setCamDotColor(R.color.mj_warn_amber)
        }
        return true
    }

    private fun attachExoPlayer(
        dev: GateDeviceProfile,
        player: ExoPlayer,
        stream: String,
        isRemote: Boolean
    ) {
        exoPlayer = player
        isCamRemote = isRemote
        val linkLabel = if (isRemote) "远程" else "LAN"
        val qLabel = if (isCamHd) "高清" else "流畅"
        player.volume = if (isCamMuted) 0f else 1f
        player.setVideoTextureView(binding.camPreviewView.textureView)
        val listener = object : Player.Listener {
            override fun onVideoSizeChanged(videoSize: VideoSize) {
                camVideoWidth = videoSize.width
                camVideoHeight = videoSize.height
                binding.camPreviewView.setVideoDimensions(videoSize.width, videoSize.height)
                app.cameraSession.updateMeta(
                    this@MainActivity, player,
                    videoWidth = videoSize.width, videoHeight = videoSize.height
                )
            }

            override fun onPlaybackStateChanged(playbackState: Int) {
                if (exoPlayer !== player) return
                when (playbackState) {
                    Player.STATE_BUFFERING -> {
                        binding.pbCamLoading.visibility = View.VISIBLE
                        binding.tvCamStatus.text = "缓冲中 · $linkLabel"
                    }
                    Player.STATE_READY -> {
                        isCamPlaying = true
                        binding.pbCamLoading.visibility = View.GONE
                        binding.btnCamCenterPlay.visibility = View.GONE
                        binding.tvCamCenterMsg.visibility = View.GONE
                        binding.camPreviewView.showLiveVideo()
                        binding.tvCamStatus.text = "LIVE · $linkLabel · $qLabel"
                        setCamDotColor(if (isRemote) R.color.mj_ha_blue else R.color.mj_dot_online)
                        app.cameraSession.updateMeta(this@MainActivity, player, isPlaying = true)
                        updateCameraControlIcons(dev)
                        scheduleCamOverlayHide()
                    }
                    Player.STATE_ENDED -> {
                        stopCameraStream(freezeLastFrame = true)
                        binding.tvCamStatus.text = "已结束"
                    }
                    else -> Unit
                }
            }

            override fun onPlayerError(error: PlaybackException) {
                if (exoPlayer !== player) return
                val msg = app.router.go2rtc.mapPlaybackError(error)
                stopCameraStream(freezeLastFrame = true)
                binding.tvCamCenterMsg.visibility = View.VISIBLE
                binding.tvCamCenterMsg.text = msg
                binding.tvCamStatus.text = "播放失败"
                setCamDotColor(R.color.mj_danger_coral)
                UiHelpers.hapticReject(binding.camPreviewView)
            }
        }
        activePlayerListener = listener
        player.addListener(listener)
        app.cameraSession.attachActive(
            owner = this,
            player = player,
            deviceId = dev.id,
            streamName = stream,
            isHd = isCamHd,
            isMuted = isCamMuted,
            isRemote = isRemote,
            videoWidth = camVideoWidth,
            videoHeight = camVideoHeight,
            isPlaying = isCamPlaying
        )
    }

    private fun loadCameraSnapshot(dev: GateDeviceProfile, forceRefresh: Boolean) {
        if (!isCameraModeActive(dev) || isCamPlaying || exoPlayer != null) return
        val stream = dev.resolveCameraStream(isCamHd)
        if (!forceRefresh) {
            val mem = app.snapshotCache.getMemory(dev.id, stream)
            if (mem != null) {
                binding.camPreviewView.showSnapshot(mem.bitmap)
                binding.tvCamStatus.text = if (mem.isRemote) "快照 · 远程" else "快照 · LAN"
                setCamDotColor(R.color.mj_text_muted)
                binding.pbCamLoading.visibility = View.GONE
                binding.btnCamCenterPlay.visibility = View.VISIBLE
                binding.tvCamCenterMsg.visibility = View.GONE
                setSnapshotRefreshing(false)
                return
            }
        }
        camSnapJob?.cancel()
        binding.tvCamStatus.text = "快照中"
        setCamDotColor(R.color.mj_text_muted)
        // Keep the center Play button ALWAYS visible & clickable during snapshot refresh;
        // spin the top-right refresh button instead.
        binding.pbCamLoading.visibility = View.GONE
        binding.btnCamCenterPlay.visibility = View.VISIBLE
        binding.tvCamCenterMsg.visibility = View.GONE
        setSnapshotRefreshing(true)

        camSnapJob = lifecycleScope.launch {
            var placeholderTs: Long? = null
            try {
                // Immediately display last persisted snapshot from private cacheDir so cold launch isn't black
                val disk = withContext(Dispatchers.IO) { app.snapshotCache.loadDisk(dev.id, stream) }
                if (disk != null && !isCamPlaying && exoPlayer == null && activeProfile?.id == dev.id) {
                    placeholderTs = disk.fetchedAtMs
                    binding.camPreviewView.showSnapshot(disk.bitmap)
                    binding.tvCamStatus.text = "更新中 · 上次 ${formatSnapTime(disk.fetchedAtMs)}"
                }

                val res = app.router.go2rtc.fetchSnapshot(dev, stream)
                app.snapshotCache.put(dev.id, stream, res.bitmap, res.isRemote)
                if (!isCamPlaying && exoPlayer == null && activeProfile?.id == dev.id) {
                    binding.camPreviewView.showSnapshot(res.bitmap)
                    binding.tvCamStatus.text = if (res.isRemote) "快照 · 远程" else "快照 · LAN"
                    binding.tvCamCenterMsg.visibility = View.GONE
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                if (!isCamPlaying && exoPlayer == null && activeProfile?.id == dev.id) {
                    if (placeholderTs != null) {
                        binding.tvCamStatus.text = "离线 · 上次 ${formatSnapTime(placeholderTs)}"
                        binding.tvCamCenterMsg.visibility = View.GONE
                    } else {
                        binding.tvCamStatus.text = "待机"
                        binding.tvCamCenterMsg.visibility = View.VISIBLE
                        binding.tvCamCenterMsg.text = e.message ?: "点击播放实时画面"
                    }
                }
            } finally {
                setSnapshotRefreshing(false)
                if (!isCamPlaying && exoPlayer == null) {
                    binding.pbCamLoading.visibility = View.GONE
                    binding.btnCamCenterPlay.visibility = View.VISIBLE
                }
            }
        }
    }

    @OptIn(UnstableApi::class)
    private fun startCameraStream(dev: GateDeviceProfile) {
        if (!isCameraModeActive(dev)) return
        stopCameraStream(freezeLastFrame = true)
        camSnapJob?.cancel()
        setSnapshotRefreshing(false)
        val stream = dev.resolveCameraStream(isCamHd)
        val qLabel = if (isCamHd) "高清" else "流畅"

        binding.btnCamCenterPlay.visibility = View.GONE
        binding.pbCamLoading.visibility = View.VISIBLE
        binding.tvCamCenterMsg.visibility = View.VISIBLE
        binding.tvCamCenterMsg.text = "正在唤醒摄像头..."
        binding.tvCamStatus.text = "连接中 · $qLabel"
        setCamDotColor(R.color.mj_warn_amber)
        camOverlayVisible = true
        binding.camOverlayControls.visibility = View.VISIBLE

        camStreamJob = lifecycleScope.launch {
            try {
                val ep = app.router.go2rtc.resolveEndpoint(dev)
                val player = app.router.go2rtc.createExoPlayer(this@MainActivity)
                attachExoPlayer(dev, player, stream, ep.isRemote)
                player.setMediaSource(app.router.go2rtc.createMediaSource(ep, stream))
                player.prepare()
                player.playWhenReady = true
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                stopCameraStream(freezeLastFrame = true)
                binding.tvCamCenterMsg.visibility = View.VISIBLE
                binding.tvCamCenterMsg.text = e.message ?: "连接失败"
                binding.tvCamStatus.text = "连接失败"
                setCamDotColor(R.color.mj_danger_coral)
            }
        }
    }

    private fun stopCameraStream(freezeLastFrame: Boolean) {
        camStreamJob?.cancel()
        camStreamJob = null
        camOverlayHideJob?.cancel()
        val old = exoPlayer
        val oldListener = activePlayerListener
        exoPlayer = null
        activePlayerListener = null
        isCamPlaying = false
        if (freezeLastFrame) {
            binding.camPreviewView.captureLastFrameAndFreeze()
        }
        if (old != null) {
            try {
                oldListener?.let { old.removeListener(it) }
                old.clearVideoTextureView(binding.camPreviewView.textureView)
                app.cameraSession.releaseIfOwner(this, old)
                old.stop()
                old.release()
            } catch (_: Exception) {
            }
        }
        binding.pbCamLoading.visibility = View.GONE
        binding.btnCamCenterPlay.visibility = View.VISIBLE
        binding.camOverlayControls.visibility = View.VISIBLE
        camOverlayVisible = true
        binding.tvCamStatus.text = "已暂停"
        setCamDotColor(R.color.mj_text_muted)
        activeProfile?.let { updateCameraControlIcons(it) }
    }

    private fun updateDisconnectApButton() {
        binding.btnDisconnectAp.visibility = if (app.router.softAp.isActive()) View.VISIBLE else View.GONE
    }

    private fun renderTransportModePill() {
        val mode = app.prefs.transportMode
        binding.btnTransportMode.text = mode.shortLabel
        binding.btnTransportMode.setTextColor(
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
                UiHelpers.hapticConfirm(binding.btnTransportMode)
                UiHelpers.showFeedback(this, "已切换：${picked.fullLabel}", FeedbackKind.INFO)
                refreshStatus()
            }
            .show()
    }

    private fun requestStartupPermissionsOnce() {
        if (PermissionHelper.promptedThisSession) return
        val missing = PermissionHelper.missingStartupPermissions(this)
        if (missing.isNotEmpty()) {
            PermissionHelper.promptedThisSession = true
            permLauncher.launch(missing)
        }
    }

    private fun renderProfile(dev: GateDeviceProfile) {
        val camMode = isCameraModeActive(dev)
        binding.layoutVerticalGates.visibility = if (camMode) View.GONE else View.VISIBLE
        binding.layoutCameraHome.visibility = if (camMode) View.VISIBLE else View.GONE
        if (!camMode) {
            binding.camPreviewView.resetZoom()
            binding.swipeMain.isEnabled = true
        } else {
            binding.swipeMain.isEnabled = !binding.camPreviewView.isZoomed()
        }

        binding.tvDeviceName.text = dev.displayName
        binding.tvCh1Title.text = dev.ch1Label
        binding.tvCh2Title.text = dev.ch2Label
        binding.tvCompactCh1Title.text = dev.ch1Label
        binding.tvCompactCh2Title.text = dev.ch2Label

        val ic1 = GateIconCatalog.resolveResId(dev.ch1Icon, 1)
        val ic2 = GateIconCatalog.resolveResId(dev.ch2Icon, 2)
        binding.ivCh1Icon.setImageResource(ic1)
        binding.ivCh2Icon.setImageResource(ic2)
        binding.ivCompactCh1Icon.setImageResource(ic1)
        binding.ivCompactCh2Icon.setImageResource(ic2)

        channelButtonViews(1).forEach { (btn, icon) ->
            UiHelpers.applyChannelCircleStyle(btn, icon, dev.ch1Style)
        }
        channelButtonViews(2).forEach { (btn, icon) ->
            UiHelpers.applyChannelCircleStyle(btn, icon, dev.ch2Style)
        }

        // Keep gate cards calm and minimal when idle (no redundant mode/duration subtitles)
        setChannelStatusText(1, null)
        setChannelStatusText(2, null)

        val lastEv = app.repo.getLastEventText()
        binding.tvFooterWhisper.visibility = View.VISIBLE
        binding.tvFooterWhisper.alpha = 1f
        binding.tvFooterWhisper.setTextColor(ContextCompat.getColor(this, R.color.mj_text_muted))
        binding.tvFooterWhisper.text = lastEv

        val statusSuffix = if (dev.role == KeyRole.USER) " · 普通用户" else ""
        val mode = app.prefs.transportMode
        val cachedLink = app.repo.getLastLinkLabel()
        binding.tvLinkStatus.text = when {
            mode != TransportMode.AUTO -> "已锁定 ${mode.shortLabel} · 检测中$statusSuffix"
            app.router.softAp.isActive() -> "热点保持中$statusSuffix"
            cachedLink.isNotBlank() -> "${cachedLink.substringBefore(" ·")} 已就绪$statusSuffix"
            else -> "正在连接$statusSuffix"
        }
        setDotColor(if (app.router.softAp.isActive()) R.color.mj_warn_amber else R.color.mj_text_muted)
    }

    private fun setDotColor(colorRes: Int) {
        binding.vStatusDot.backgroundTintList = ColorStateList.valueOf(ContextCompat.getColor(this, colorRes))
    }

    private fun dotColorFor(link: TransportLink): Int = when (link) {
        TransportLink.LAN -> R.color.mj_dot_online
        TransportLink.BLE -> R.color.mj_ha_blue
        TransportLink.AP -> R.color.mj_ap_cyan
        TransportLink.REMOTE -> R.color.mj_remote_lavender
        TransportLink.OFFLINE -> R.color.mj_text_muted
    }

    /**
     * Returns dynamic live state text only when genuinely active (empty = hide subtitle when idle).
     * Never shows redundant "点动 / 自锁 / 0.5s" configuration labels on the home screen.
     */
    private fun formatChannelDynamicState(mode: RelayMode, isOn: Boolean, remMs: Long): String? {
        if (remMs > 0L && mode == RelayMode.COUNTDOWN) {
            return "倒计时 ${UiHelpers.formatCountdown(remMs)}"
        }
        return when (mode) {
            RelayMode.LATCH, RelayMode.INTERLOCK -> if (isOn) "当前吸合" else null
            RelayMode.COUNTDOWN -> if (isOn) "倒计时运行中" else null
            else -> null
        }
    }

    private fun refreshStatus(fromPull: Boolean = false) {
        val dev = activeProfile ?: run {
            if (fromPull) binding.swipeMain.isRefreshing = false
            return
        }
        val mode = app.prefs.transportMode
        statusJob?.cancel()
        statusJob = lifecycleScope.launch {
            try {
                val res = app.router.executeCommand(
                    profile = dev,
                    cmd = "status",
                    args = null,
                    allowSoftAp = false,
                    allowRemote = true
                )
                if (activeProfile?.id != dev.id) return@launch
                clearLockoutUi()
                updateDisconnectApButton()
                currentLink = res.link
                val st = app.router.parseStatus(res.json)
                lastStatus = st
                val roleSuffix = if (dev.role == KeyRole.USER) " · 普通用户" else ""
                val extra = if (res.link == TransportLink.BLE && res.rssi != null) " (${res.rssi} dBm)" else ""
                val apSuffix = if (res.link == TransportLink.AP && app.router.softAp.isActive()) " · 保持中" else ""
                binding.tvLinkStatus.text = "${res.link.displayLabel}$extra$apSuffix$roleSuffix"
                setDotColor(dotColorFor(res.link))
                updateChannelDisplay(1, dev, st.ch1, st.ch1RemMs)
                updateChannelDisplay(2, dev, st.ch2, st.ch2RemMs)
                if (fromPull) {
                    UiHelpers.hapticConfirm(binding.swipeMain)
                    UiHelpers.showFeedback(
                        this@MainActivity,
                        "状态已刷新 · ${res.link.shortCode} ${res.latencyMs}ms",
                        FeedbackKind.SUCCESS
                    )
                }
            } catch (e: GateApiException) {
                if (activeProfile?.id != dev.id) return@launch
                when (e.code) {
                    "ERR_LOCKED_OUT" -> showLockout(e.retryMs.coerceAtLeast(10_000L))
                    "ERR_AUTH_FAILED" -> {
                        binding.tvLinkStatus.text = "钥匙鉴权失败（可能已被吊销）"
                        setDotColor(R.color.mj_danger_coral)
                    }
                    "ERR_REMOTE_FORBIDDEN" -> {
                        binding.tvLinkStatus.text = "远程边缘校验失败 (403)"
                        setDotColor(R.color.mj_danger_coral)
                    }
                    "ERR_REMOTE_ACCESS" -> {
                        binding.tvLinkStatus.text = "被 Access 拦截"
                        setDotColor(R.color.mj_danger_coral)
                    }
                    else -> {
                        val roleSuffix = if (dev.role == KeyRole.USER) " · 普通用户" else ""
                        val prefix = if (mode != TransportMode.AUTO) "${mode.shortLabel} 待命" else "待机（点击可唤醒链路）"
                        binding.tvLinkStatus.text = "$prefix$roleSuffix"
                        setDotColor(R.color.mj_text_muted)
                    }
                }
                if (fromPull) {
                    UiHelpers.hapticReject(binding.swipeMain)
                    UiHelpers.showFeedback(this@MainActivity, "刷新失败：${e.detail}", FeedbackKind.ERROR)
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                if (activeProfile?.id != dev.id) return@launch
                setDotColor(R.color.mj_text_muted)
                if (fromPull) {
                    UiHelpers.hapticReject(binding.swipeMain)
                    UiHelpers.showFeedback(this@MainActivity, "刷新失败：${e.message ?: "无法连接"}", FeedbackKind.ERROR)
                }
            } finally {
                if (fromPull) binding.swipeMain.isRefreshing = false
            }
        }
    }

    private fun updateChannelDisplay(ch: Int, dev: GateDeviceProfile, isOn: Boolean, remMs: Long) {
        val mode = if (ch == 1) dev.ch1Mode else dev.ch2Mode
        setChannelStatusText(ch, formatChannelDynamicState(mode, isOn, remMs), R.color.mj_text_secondary)
        if (mode == RelayMode.COUNTDOWN && remMs > 0L) {
            startCountdownTicker(ch, remMs)
        } else {
            cancelCountdown(ch)
        }
    }

    private fun cancelCountdown(ch: Int) {
        if (ch == 1) {
            countdownJob1?.cancel()
            countdownJob1 = null
        } else {
            countdownJob2?.cancel()
            countdownJob2 = null
        }
    }

    private fun startCountdownTicker(ch: Int, initialRemMs: Long) {
        val endAt = System.currentTimeMillis() + initialRemMs
        val job = lifecycleScope.launch {
            while (isActive) {
                val left = endAt - System.currentTimeMillis()
                if (left <= 0L) {
                    setChannelStatusText(ch, null)
                    break
                }
                setChannelStatusText(ch, "倒计时 ${UiHelpers.formatCountdown(left)}", R.color.mj_text_secondary)
                delay(1000L)
            }
        }
        cancelCountdown(ch)
        if (ch == 1) countdownJob1 = job else countdownJob2 = job
    }

    @SuppressLint("ClickableViewAccessibility")
    private fun setupChannelControl(ch: Int, card: View) {
        card.setOnTouchListener { v, event ->
            val dev = activeProfile ?: return@setOnTouchListener false
            val mode = if (ch == 1) dev.ch1Mode else dev.ch2Mode
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    UiHelpers.animatePress(v, true)
                    UiHelpers.hapticTap(v)
                    if (mode == RelayMode.MOMENTARY_HOLD) {
                        v.isPressed = true
                        startHold(dev, ch)
                        true
                    } else {
                        false
                    }
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    UiHelpers.animatePress(v, false)
                    if (mode == RelayMode.MOMENTARY_HOLD) {
                        v.isPressed = false
                        stopHold(dev, ch)
                        true
                    } else {
                        false
                    }
                }
                else -> mode == RelayMode.MOMENTARY_HOLD
            }
        }

        card.setOnClickListener {
            val dev = activeProfile ?: return@setOnClickListener
            val mode = if (ch == 1) dev.ch1Mode else dev.ch2Mode
            if (mode == RelayMode.MOMENTARY_HOLD) return@setOnClickListener
            if (isLockedOut()) {
                UiHelpers.hapticReject(card)
                UiHelpers.showFeedback(this, "安全退避保护中，请稍候或点击顶部横幅刷新", FeedbackKind.WARN)
                return@setOnClickListener
            }
            if (app.prefs.confirmBeforeTrigger) {
                val label = if (ch == 1) dev.ch1Label else dev.ch2Label
                MaterialAlertDialogBuilder(this)
                    .setTitle("确认操作")
                    .setMessage("确认触发「$label」？")
                    .setNegativeButton("取消", null)
                    .setPositiveButton("触发") { _, _ -> triggerChannel(dev, ch) }
                    .show()
            } else {
                triggerChannel(dev, ch)
            }
        }
    }

    private fun cancelFeedback(ch: Int) {
        if (ch == 1) {
            feedbackJob1?.cancel()
            feedbackJob1 = null
        } else {
            feedbackJob2?.cancel()
            feedbackJob2 = null
        }
    }

    private fun cancelCooldown(ch: Int) {
        if (ch == 1) {
            cooldownJob1?.cancel()
            cooldownJob1 = null
        } else {
            cooldownJob2?.cancel()
            cooldownJob2 = null
        }
    }

    private fun scheduleFooterRestore(delayMs: Long) {
        footerRestoreJob?.cancel()
        footerRestoreJob = lifecycleScope.launch {
            delay(delayMs)
            UiHelpers.crossfadeText(binding.tvFooterWhisper, app.repo.getLastEventText(), R.color.mj_text_muted)
        }
    }

    private fun triggerChannel(dev: GateDeviceProfile, ch: Int) {
        if (!inFlightChannels.add(ch)) return
        statusJob?.cancel()
        statusJob = null
        cancelFeedback(ch)
        cancelCooldown(ch)
        footerRestoreJob?.cancel()
        val anchor = if (isCameraModeActive(dev)) channelCardViews(ch)[1] else channelCardViews(ch)[0]
        val label = if (ch == 1) dev.ch1Label else dev.ch2Label
        val style = if (ch == 1) dev.ch1Style else dev.ch2Style
        val buttons = channelButtonViews(ch)

        buttons.forEach { (btn, icon) -> GateButtonFeedback.showSending(btn, icon, style) }
        UiHelpers.crossfadeText(binding.tvFooterWhisper, "$label · 发送中...", R.color.mj_text_secondary)

        lifecycleScope.launch {
            try {
                val res = app.router.executeCommand(
                    profile = dev,
                    cmd = "relay_trigger",
                    args = JSONObject().put("ch", ch),
                    allowSoftAp = true,
                    allowRemote = true
                )
                clearLockoutUi()
                updateDisconnectApButton()
                currentLink = res.link
                UiHelpers.hapticConfirm(anchor)
                val roleSuffix = if (dev.role == KeyRole.USER) " · 普通用户" else ""
                val apSuffix = if (res.link == TransportLink.AP && app.router.softAp.isActive()) " · 保持中" else ""
                binding.tvLinkStatus.text = "${res.link.displayLabel}$apSuffix$roleSuffix"
                setDotColor(dotColorFor(res.link))

                val summary = "最近：${dev.keyLabel} · $label · ${res.link.shortCode} · ${res.latencyMs}ms"
                app.repo.setLastEventText(summary)
                com.mjgate.util.AppEventLog.record("CMD", "主页 CH$ch 成功 link=${res.link.shortCode} rtt=${res.latencyMs}ms")
                buttons.forEach { (btn, icon) -> GateButtonFeedback.showSuccess(btn, icon, style, link = res.link) }
                UiHelpers.crossfadeText(
                    binding.tvFooterWhisper,
                    "✓ $label · ${res.link.shortCode} ${res.latencyMs}ms",
                    dotColorFor(res.link)
                )
                scheduleFooterRestore(1500L)

                val mode = if (ch == 1) dev.ch1Mode else dev.ch2Mode
                val cooldownMs = (if (ch == 1) dev.ch1CooldownMs else dev.ch2CooldownMs).toLong()
                val countdownMs = (if (ch == 1) dev.ch1CountdownSec else dev.ch2CountdownSec) * 1000L
                val on = res.json.optBoolean("on", true)
                if (mode == RelayMode.INCHING && cooldownMs > 0L) {
                    val until = System.currentTimeMillis() + cooldownMs
                    if (ch == 1) cooldownUntilMs1 = until else cooldownUntilMs2 = until
                } else {
                    if (ch == 1) cooldownUntilMs1 = 0L else cooldownUntilMs2 = 0L
                }

                val restoreJob = lifecycleScope.launch {
                    delay(1500L)
                    if (activeProfile?.id != dev.id) return@launch
                    if (mode == RelayMode.COUNTDOWN && on) {
                        startCountdownTicker(ch, (countdownMs - 1500L).coerceAtLeast(1000L))
                    } else if (mode == RelayMode.INCHING && cooldownMs > 1500L) {
                        startCooldownHint(ch, cooldownMs - 1500L)
                    } else {
                        cancelCountdown(ch)
                        setChannelStatusText(ch, formatChannelDynamicState(mode, on, 0L), R.color.mj_text_secondary)
                    }
                }
                if (ch == 1) feedbackJob1 = restoreJob else feedbackJob2 = restoreJob
            } catch (e: GateApiException) {
                UiHelpers.hapticReject(anchor)
                when (e.code) {
                    "ERR_LOCKED_OUT" -> {
                        buttons.forEach { (btn, icon) -> GateButtonFeedback.showError(btn, icon, style) }
                        showLockout(e.retryMs.coerceAtLeast(10_000L))
                        UiHelpers.crossfadeText(binding.tvFooterWhisper, e.detail, R.color.mj_warn_amber)
                        scheduleFooterRestore(3000L)
                    }
                    "ERR_COOLDOWN" -> {
                        val now = System.currentTimeMillis()
                        val existingUntil = if (ch == 1) cooldownUntilMs1 else cooldownUntilMs2
                        val defaultCd = (if (ch == 1) dev.ch1CooldownMs else dev.ch2CooldownMs).coerceAtLeast(300).toLong()
                        val until = if (existingUntil > now + 250L) existingUntil else (now + defaultCd)
                        if (ch == 1) cooldownUntilMs1 = until else cooldownUntilMs2 = until
                        val shakeHoldMs = 900L
                        val remAfterShake = until - (now + shakeHoldMs)
                        UiHelpers.crossfadeText(binding.tvFooterWhisper, "$label · 冷却中", R.color.mj_warn_amber)
                        scheduleFooterRestore((until - now).coerceAtLeast(1200L))
                        if (remAfterShake > 250L) {
                            buttons.forEachIndexed { idx, (btn, icon) ->
                                GateButtonFeedback.showCooldownShake(btn, icon, style, holdMs = shakeHoldMs) {
                                    if (idx == 0 && activeProfile?.id == dev.id) {
                                        val left = (until - System.currentTimeMillis()).coerceAtLeast(0L)
                                        if (left > 250L) {
                                            startCooldownHint(ch, left)
                                        } else {
                                            channelButtonViews(ch).forEach { (b, ic) -> GateButtonFeedback.restore(b, ic, style) }
                                        }
                                    }
                                }
                            }
                        } else {
                            buttons.forEach { (btn, icon) ->
                                GateButtonFeedback.showCooldownShake(btn, icon, style, holdMs = shakeHoldMs)
                            }
                        }
                    }
                    else -> {
                        val fe = com.mjgate.util.ErrorMessageFormatter.format(e)
                        com.mjgate.util.AppEventLog.record("CMD", "主页 CH$ch 失败 code=${fe.code} raw=${e.message.orEmpty()}")
                        buttons.forEach { (btn, icon) -> GateButtonFeedback.showError(btn, icon, style) }
                        UiHelpers.crossfadeText(binding.tvFooterWhisper, fe.shortLine, R.color.mj_danger_coral)
                        scheduleFooterRestore(3600L)
                    }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                val fe = com.mjgate.util.ErrorMessageFormatter.format(e)
                com.mjgate.util.AppEventLog.record("CMD", "主页 CH$ch 异常 code=${fe.code} raw=${e.message.orEmpty()}")
                UiHelpers.hapticReject(anchor)
                buttons.forEach { (btn, icon) -> GateButtonFeedback.showError(btn, icon, style) }
                UiHelpers.crossfadeText(binding.tvFooterWhisper, fe.shortLine, R.color.mj_danger_coral)
                scheduleFooterRestore(3600L)
            } finally {
                inFlightChannels.remove(ch)
            }
        }
    }

    private fun startHold(dev: GateDeviceProfile, ch: Int) {
        holdJob?.cancel()
        cancelFeedback(ch)
        cancelCooldown(ch)
        footerRestoreJob?.cancel()
        val label = if (ch == 1) dev.ch1Label else dev.ch2Label
        val style = if (ch == 1) dev.ch1Style else dev.ch2Style
        val buttons = channelButtonViews(ch)
        buttons.forEach { (btn, icon) -> GateButtonFeedback.showSending(btn, icon, style) }
        setChannelStatusText(ch, "长按吸合中", R.color.mj_text_secondary)
        UiHelpers.crossfadeText(binding.tvFooterWhisper, "$label · 长按吸合中...", R.color.mj_text_secondary)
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
                buttons.forEach { (btn, icon) -> GateButtonFeedback.showError(btn, icon, style) }
                setChannelStatusText(ch, null)
                UiHelpers.crossfadeText(binding.tvFooterWhisper, "$label · 按住吸合已中断", R.color.mj_danger_coral)
                scheduleFooterRestore(2500L)
            }
        }
    }

    private fun stopHold(dev: GateDeviceProfile, ch: Int) {
        holdJob?.cancel()
        holdJob = null
        val label = if (ch == 1) dev.ch1Label else dev.ch2Label
        val style = if (ch == 1) dev.ch1Style else dev.ch2Style
        channelButtonViews(ch).forEach { (btn, icon) -> GateButtonFeedback.restore(btn, icon, style) }
        setChannelStatusText(ch, null)
        UiHelpers.crossfadeText(binding.tvFooterWhisper, "$label · 已释放", R.color.mj_text_secondary)
        scheduleFooterRestore(1500L)
        lifecycleScope.launch {
            try {
                app.router.executeCommand(dev, "relay_hold_stop", JSONObject().put("ch", ch), allowSoftAp = false)
            } catch (_: Exception) {
            }
        }
    }

    private fun startCooldownHint(ch: Int, totalMs: Long) {
        val dev = activeProfile ?: return
        val buttons = channelButtonViews(ch)
        val style = if (ch == 1) dev.ch1Style else dev.ch2Style
        cancelCooldown(ch)
        val job = lifecycleScope.launch {
            buttons.forEach { (btn, icon) ->
                GateButtonFeedback.showCooldown(btn, icon)
            }
            var rem = totalMs
            while (rem > 0L) {
                setChannelStatusText(ch, String.format(Locale.US, "冷却中 · %.1fs", rem / 1000.0), R.color.mj_warn_amber)
                delay(150L)
                rem -= 150L
            }
            setChannelStatusText(ch, null)
            buttons.forEach { (btn, icon) ->
                GateButtonFeedback.restore(btn, icon, style)
            }
        }
        if (ch == 1) {
            cooldownJob1 = job
        } else {
            cooldownJob2 = job
        }
    }

    private fun isLockedOut(): Boolean = System.currentTimeMillis() < lockedOutUntilMs

    private fun clearLockoutUi() {
        lockedOutUntilMs = 0L
        lockoutJob?.cancel()
        lockoutJob = null
        binding.bannerLockout.visibility = View.GONE
    }

    private fun showLockout(retryMs: Long) {
        lockedOutUntilMs = System.currentTimeMillis() + retryMs
        binding.bannerLockout.visibility = View.VISIBLE
        lockoutJob?.cancel()
        lockoutJob = lifecycleScope.launch {
            while (isActive) {
                val left = ((lockedOutUntilMs - System.currentTimeMillis() + 999L) / 1000L).coerceAtLeast(0L)
                if (left <= 0L) {
                    clearLockoutUi()
                    break
                }
                binding.tvLockoutMsg.text = "连续验证失败，安全退避保护中 · ${left}s 后恢复（点此刷新）"
                delay(1000L)
            }
        }
    }

    private fun showDeviceSwitcher() {
        val devices = app.repo.getDevices()
        val labels = devices.map { "${it.displayName}（${it.role.displayName()} · Slot ${it.slotId}）" } + "+ 添加门控设备"
        MaterialAlertDialogBuilder(this)
            .setTitle("切换设备")
            .setItems(labels.toTypedArray()) { _, which ->
                if (which == devices.size) {
                    startActivity(Intent(this, OnboardingActivity::class.java))
                } else {
                    feedbackJob1?.cancel()
                    feedbackJob2?.cancel()
                    cooldownJob1?.cancel()
                    cooldownJob2?.cancel()
                    footerRestoreJob?.cancel()
                    countdownJob1?.cancel()
                    countdownJob2?.cancel()
                    GateButtonFeedback.cancelAll(binding.btnCh1, binding.btnCh2, binding.btnCompactCh1, binding.btnCompactCh2)
                    stopCameraStream(freezeLastFrame = false)
                    binding.camPreviewView.resetZoom()
                    binding.swipeMain.isEnabled = true
                    val picked = devices[which]
                    app.repo.setActiveDevice(picked.id)
                    activeProfile = picked
                    renderProfile(picked)
                    refreshStatus()
                    if (isCameraModeActive(picked)) {
                        updateCameraControlIcons(picked)
                        loadCameraSnapshot(picked, forceRefresh = false)
                    }
                }
            }
            .show()
    }
}
