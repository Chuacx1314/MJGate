package com.mjgate.ui

import android.animation.Animator
import android.animation.AnimatorListenerAdapter
import android.animation.ValueAnimator
import android.annotation.SuppressLint
import android.content.res.ColorStateList
import android.os.Bundle
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import android.view.animation.AccelerateDecelerateInterpolator
import android.view.animation.DecelerateInterpolator
import android.widget.FrameLayout
import androidx.annotation.OptIn
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.lifecycle.lifecycleScope
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.VideoSize
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.ExoPlayer
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.mjgate.MJGateApp
import com.mjgate.R
import com.mjgate.databinding.ActivityCameraFullscreenBinding
import com.mjgate.model.GateDeviceProfile
import com.mjgate.model.GateIconCatalog
import com.mjgate.model.RelayMode
import com.mjgate.util.GateButtonFeedback
import com.mjgate.util.UiHelpers
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import org.json.JSONObject
import java.util.Locale
import kotlin.math.hypot

class CameraFullscreenActivity : AppCompatActivity() {
    private lateinit var binding: ActivityCameraFullscreenBinding
    private val app by lazy { application as MJGateApp }

    private var activeProfile: GateDeviceProfile? = null
    private var exoPlayer: ExoPlayer? = null
    private var activePlayerListener: Player.Listener? = null
    private var isPlaying = false
    private var isHd = false
    private var isMuted = true
    private var isCurrentRemote = false
    private var curVideoWidth = 0
    private var curVideoHeight = 0
    private var isHandingOffBack = false
    private var overlayVisible = true
    private var controlsHideJob: Job? = null
    private var toastHideJob: Job? = null
    private var streamInitJob: Job? = null
    private var snapJob: Job? = null
    private var holdJob: Job? = null
    private val inFlightChannels = HashSet<Int>()

    private var isFloatExpanded = true
    private var isFloatRightEdge = true
    private var floatToggleAnimator: ValueAnimator? = null
    private var safeInsetLeft = 0
    private var safeInsetTop = 0
    private var safeInsetRight = 0
    private var safeInsetBottom = 0
    private val touchSlop by lazy { ViewConfiguration.get(this).scaledTouchSlop }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityCameraFullscreenBinding.inflate(layoutInflater)
        setContentView(binding.root)
        // Edge-to-edge video canvas: only overlay bars and floating capsule respect cutout safe areas
        UiHelpers.applyOverlaySafeInsets(
            this,
            binding.root,
            binding.fsTopBar,
            binding.fsBottomBar
        ) { left, top, right, bottom ->
            safeInsetLeft = left
            safeInsetTop = top
            safeInsetRight = right
            safeInsetBottom = bottom
            binding.floatingGateRoot.post { snapFloatingToEdge(animate = false) }
        }

        val insetsCtrl = WindowInsetsControllerCompat(window, binding.root)
        insetsCtrl.systemBarsBehavior = WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
        insetsCtrl.hide(WindowInsetsCompat.Type.systemBars())

        val dev = app.repo.getActiveDevice()
        if (dev == null || !dev.hasCameraConfig()) {
            finish()
            return
        }
        activeProfile = dev
        isHd = intent.getBooleanExtra("prefer_hd", app.prefs.cameraDefaultHd)
        isMuted = intent.getBooleanExtra("muted", true)
        val autoPlay = intent.getBooleanExtra("auto_play", false)
        val reuseSession = intent.getBooleanExtra("reuse_session", false)

        setupVideoUi(dev)
        setupFloatingCapsule(dev)
        updateControlIcons(dev)

        val reused = if (reuseSession) tryClaimPreviewPlayer(dev) else false
        if (!reused) {
            if (autoPlay) {
                startStream(dev)
            } else {
                loadSnapshot(dev)
            }
        }
        scheduleOverlayAutoHide()
    }

    private fun setupVideoUi(dev: GateDeviceProfile) {
        binding.tvFsTitle.text = dev.displayName
        binding.fsVideoView.maxScale = 5.0f
        binding.fsVideoView.onSingleTap = {
            toggleOverlays()
        }
        binding.fsVideoView.onZoomChanged = { scale ->
            if (scale > 1.05f) {
                binding.tvFsZoomBadge.visibility = View.VISIBLE
                binding.tvFsZoomBadge.text = String.format(Locale.US, "%.1fx", scale)
            } else {
                binding.tvFsZoomBadge.visibility = View.GONE
            }
        }
        binding.tvFsZoomBadge.setOnClickListener {
            UiHelpers.hapticTap(it)
            binding.fsVideoView.resetZoom()
        }

        binding.btnFsBack.setOnClickListener { finish() }
        binding.btnFsExit.setOnClickListener { finish() }

        binding.btnFsCenterPlay.setOnClickListener {
            UiHelpers.hapticTap(it)
            startStream(dev)
        }
        binding.btnFsPlayPause.setOnClickListener {
            UiHelpers.hapticTap(it)
            if (isPlaying || exoPlayer != null) {
                stopStream(freezeFrame = true)
            } else {
                startStream(dev)
            }
            scheduleOverlayAutoHide()
        }
        binding.btnFsMute.setOnClickListener {
            UiHelpers.hapticTap(it)
            isMuted = !isMuted
            exoPlayer?.let { p ->
                p.volume = if (isMuted) 0f else 1f
                app.cameraSession.updateMeta(this, p, isMuted = isMuted)
            }
            updateControlIcons(dev)
            scheduleOverlayAutoHide()
        }
        binding.btnFsQuality.setOnClickListener {
            if (!dev.hasDualCameraStreams()) return@setOnClickListener
            UiHelpers.hapticTap(it)
            isHd = !isHd
            updateControlIcons(dev)
            if (isPlaying || exoPlayer != null) {
                stopStream(freezeFrame = true)
                startStream(dev)
            } else {
                loadSnapshot(dev)
            }
            scheduleOverlayAutoHide()
        }
    }

    private fun updateControlIcons(dev: GateDeviceProfile) {
        binding.btnFsPlayPause.setImageResource(if (isPlaying) R.drawable.ic_pause else R.drawable.ic_play)
        binding.btnFsMute.setImageResource(if (isMuted) R.drawable.ic_volume_off else R.drawable.ic_volume)
        binding.btnFsQuality.visibility = if (dev.hasDualCameraStreams()) View.VISIBLE else View.GONE
        binding.btnFsQuality.text = if (isHd) "高清" else "流畅"
    }

    private fun toggleOverlays() {
        overlayVisible = !overlayVisible
        val vis = if (overlayVisible) View.VISIBLE else View.GONE
        binding.fsTopBar.visibility = vis
        binding.fsBottomBar.visibility = vis
        if (overlayVisible) scheduleOverlayAutoHide() else controlsHideJob?.cancel()
    }

    private fun scheduleOverlayAutoHide() {
        controlsHideJob?.cancel()
        controlsHideJob = lifecycleScope.launch {
            delay(3500L)
            if (isPlaying) {
                overlayVisible = false
                binding.fsTopBar.visibility = View.GONE
                binding.fsBottomBar.visibility = View.GONE
            }
        }
    }

    private fun setFsDotColor(colorRes: Int) {
        binding.vFsDot.backgroundTintList =
            ColorStateList.valueOf(ContextCompat.getColor(this, colorRes))
    }

    private fun loadSnapshot(dev: GateDeviceProfile) {
        snapJob?.cancel()
        val stream = dev.resolveCameraStream(isHd)
        binding.pbFsLoading.visibility = View.GONE
        binding.btnFsCenterPlay.visibility = View.VISIBLE
        binding.tvFsCenterMsg.visibility = View.VISIBLE
        binding.tvFsCenterMsg.text = "正在加载快照..."
        binding.tvFsStatus.text = "待机"
        setFsDotColor(R.color.mj_text_muted)

        snapJob = lifecycleScope.launch {
            try {
                val res = app.router.go2rtc.fetchSnapshot(dev, stream)
                binding.fsVideoView.showSnapshot(res.bitmap)
                binding.tvFsCenterMsg.visibility = View.GONE
                binding.tvFsStatus.text = if (res.isRemote) "快照 · 远程" else "快照 · LAN"
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                binding.tvFsCenterMsg.visibility = View.VISIBLE
                binding.tvFsCenterMsg.text = e.message ?: "快照暂不可用，可直接点播放"
            } finally {
                if (!isPlaying && exoPlayer == null) {
                    binding.pbFsLoading.visibility = View.GONE
                    binding.btnFsCenterPlay.visibility = View.VISIBLE
                }
            }
        }
    }

    private fun tryClaimPreviewPlayer(dev: GateDeviceProfile): Boolean {
        val stream = dev.resolveCameraStream(isHd)
        val claimed = app.cameraSession.claim(
            newOwner = this,
            expectedDeviceId = dev.id,
            expectedStreamName = stream
        ) ?: return false
        isHd = claimed.isHd
        isMuted = claimed.isMuted
        isCurrentRemote = claimed.isRemote
        curVideoWidth = claimed.videoWidth
        curVideoHeight = claimed.videoHeight
        if (claimed.transitionFrame != null) {
            binding.fsVideoView.showSnapshot(claimed.transitionFrame)
        }
        if (claimed.videoWidth > 0 && claimed.videoHeight > 0) {
            binding.fsVideoView.setVideoDimensions(claimed.videoWidth, claimed.videoHeight)
        }
        attachExoPlayer(dev, claimed.player, claimed.streamName, claimed.isRemote)
        val linkLabel = if (claimed.isRemote) "远程" else "LAN"
        val qLabel = if (isHd) "高清" else "流畅"
        if (claimed.player.playbackState == Player.STATE_READY || claimed.isPlaying) {
            isPlaying = true
            binding.pbFsLoading.visibility = View.GONE
            binding.btnFsCenterPlay.visibility = View.GONE
            binding.tvFsCenterMsg.visibility = View.GONE
            binding.fsVideoView.showLiveVideo()
            binding.tvFsStatus.text = "LIVE · $linkLabel · $qLabel"
            setFsDotColor(if (claimed.isRemote) R.color.mj_ha_blue else R.color.mj_dot_online)
        } else {
            binding.pbFsLoading.visibility = View.VISIBLE
            binding.btnFsCenterPlay.visibility = View.GONE
            binding.tvFsStatus.text = "缓冲中 · $linkLabel"
            setFsDotColor(R.color.mj_warn_amber)
        }
        updateControlIcons(dev)
        return true
    }

    private fun attachExoPlayer(
        dev: GateDeviceProfile,
        player: ExoPlayer,
        stream: String,
        isRemote: Boolean
    ) {
        exoPlayer = player
        isCurrentRemote = isRemote
        val linkLabel = if (isRemote) "远程" else "LAN"
        val qLabel = if (isHd) "高清" else "流畅"
        player.volume = if (isMuted) 0f else 1f
        player.setVideoTextureView(binding.fsVideoView.textureView)
        val listener = object : Player.Listener {
            override fun onVideoSizeChanged(videoSize: VideoSize) {
                curVideoWidth = videoSize.width
                curVideoHeight = videoSize.height
                binding.fsVideoView.setVideoDimensions(videoSize.width, videoSize.height)
                app.cameraSession.updateMeta(
                    this@CameraFullscreenActivity, player,
                    videoWidth = videoSize.width, videoHeight = videoSize.height
                )
            }

            override fun onPlaybackStateChanged(playbackState: Int) {
                if (exoPlayer !== player) return
                when (playbackState) {
                    Player.STATE_BUFFERING -> {
                        binding.pbFsLoading.visibility = View.VISIBLE
                        binding.tvFsStatus.text = "缓冲中 · $linkLabel"
                    }
                    Player.STATE_READY -> {
                        isPlaying = true
                        binding.pbFsLoading.visibility = View.GONE
                        binding.btnFsCenterPlay.visibility = View.GONE
                        binding.tvFsCenterMsg.visibility = View.GONE
                        binding.fsVideoView.showLiveVideo()
                        binding.tvFsStatus.text = "LIVE · $linkLabel · $qLabel"
                        setFsDotColor(if (isRemote) R.color.mj_ha_blue else R.color.mj_dot_online)
                        app.cameraSession.updateMeta(this@CameraFullscreenActivity, player, isPlaying = true)
                        updateControlIcons(dev)
                        scheduleOverlayAutoHide()
                    }
                    Player.STATE_ENDED -> {
                        stopStream(freezeFrame = true)
                        binding.tvFsStatus.text = "流已结束"
                    }
                    else -> Unit
                }
            }

            override fun onPlayerError(error: PlaybackException) {
                if (exoPlayer !== player) return
                val msg = app.router.go2rtc.mapPlaybackError(error)
                stopStream(freezeFrame = true)
                binding.tvFsCenterMsg.visibility = View.VISIBLE
                binding.tvFsCenterMsg.text = msg
                binding.tvFsStatus.text = "播放失败"
                setFsDotColor(R.color.mj_danger_coral)
                UiHelpers.hapticReject(binding.fsVideoView)
            }
        }
        activePlayerListener = listener
        player.addListener(listener)
        app.cameraSession.attachActive(
            owner = this,
            player = player,
            deviceId = dev.id,
            streamName = stream,
            isHd = isHd,
            isMuted = isMuted,
            isRemote = isRemote,
            videoWidth = curVideoWidth,
            videoHeight = curVideoHeight,
            isPlaying = isPlaying
        )
    }

    @OptIn(UnstableApi::class)
    private fun startStream(dev: GateDeviceProfile) {
        stopStream(freezeFrame = true)
        snapJob?.cancel()
        val stream = dev.resolveCameraStream(isHd)
        val qLabel = if (isHd) "高清" else "流畅"

        binding.btnFsCenterPlay.visibility = View.GONE
        binding.pbFsLoading.visibility = View.VISIBLE
        binding.tvFsCenterMsg.visibility = View.VISIBLE
        binding.tvFsCenterMsg.text = "正在唤醒摄像头..."
        binding.tvFsStatus.text = "连接中 · $qLabel"
        setFsDotColor(R.color.mj_warn_amber)

        streamInitJob = lifecycleScope.launch {
            try {
                val ep = app.router.go2rtc.resolveEndpoint(dev)
                val player = app.router.go2rtc.createExoPlayer(this@CameraFullscreenActivity)
                attachExoPlayer(dev, player, stream, ep.isRemote)
                player.setMediaSource(app.router.go2rtc.createMediaSource(ep, stream))
                player.prepare()
                player.playWhenReady = true
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                stopStream(freezeFrame = true)
                binding.tvFsCenterMsg.visibility = View.VISIBLE
                binding.tvFsCenterMsg.text = e.message ?: "连接失败"
                binding.tvFsStatus.text = "连接失败"
                setFsDotColor(R.color.mj_danger_coral)
            }
        }
    }

    private fun stopStream(freezeFrame: Boolean) {
        streamInitJob?.cancel()
        streamInitJob = null
        val old = exoPlayer
        val oldListener = activePlayerListener
        exoPlayer = null
        activePlayerListener = null
        isPlaying = false
        if (freezeFrame) {
            binding.fsVideoView.captureLastFrameAndFreeze()
        }
        if (old != null) {
            try {
                oldListener?.let { old.removeListener(it) }
                old.clearVideoTextureView(binding.fsVideoView.textureView)
                app.cameraSession.releaseIfOwner(this, old)
                old.stop()
                old.release()
            } catch (_: Exception) {
            }
        }
        binding.pbFsLoading.visibility = View.GONE
        binding.btnFsCenterPlay.visibility = View.VISIBLE
        binding.tvFsStatus.text = "已暂停"
        setFsDotColor(R.color.mj_text_muted)
        activeProfile?.let { updateControlIcons(it) }
    }

    @SuppressLint("ClickableViewAccessibility")
    private fun setupFloatingCapsule(dev: GateDeviceProfile) {
        binding.ivFloatCh1Icon.setImageResource(GateIconCatalog.resolveResId(dev.ch1Icon, 1))
        binding.ivFloatCh2Icon.setImageResource(GateIconCatalog.resolveResId(dev.ch2Icon, 2))
        UiHelpers.applyChannelCircleStyle(binding.bgFloatCh1, binding.ivFloatCh1Icon, dev.ch1Style)
        UiHelpers.applyChannelCircleStyle(binding.bgFloatCh2, binding.ivFloatCh2Icon, dev.ch2Style)
        binding.ivFloatBallIcon.setImageResource(GateIconCatalog.resolveResId(dev.ch1Icon, 1))
        binding.tvFloatCh1Label.text = dev.ch1Label
        binding.tvFloatCh2Label.text = dev.ch2Label

        binding.btnCollapseFloat.setOnClickListener {
            UiHelpers.hapticTap(it)
            setFloatExpanded(false)
        }

        attachDraggable(binding.floatingDragHeader, onTap = {
            setFloatExpanded(false)
        })
        attachDraggable(binding.floatingGateBall, onTap = {
            setFloatExpanded(true)
        })

        bindFloatingGateButton(dev, 1, binding.btnFloatCh1)
        bindFloatingGateButton(dev, 2, binding.btnFloatCh2)
    }

    private fun alignFloatingChildrenToEdge(rightEdge: Boolean) {
        val g = (if (rightEdge) Gravity.END else Gravity.START) or Gravity.CENTER_VERTICAL
        val expLp = binding.floatingGateExpanded.layoutParams as? FrameLayout.LayoutParams
        if (expLp != null && expLp.gravity != g) {
            expLp.gravity = g
            binding.floatingGateExpanded.layoutParams = expLp
        }
        val ballLp = binding.floatingGateBall.layoutParams as? FrameLayout.LayoutParams
        if (ballLp != null && ballLp.gravity != g) {
            ballLp.gravity = g
            binding.floatingGateBall.layoutParams = ballLp
        }
        binding.btnCollapseFloat.rotation = if (rightEdge) 0f else 180f
    }

    private fun setFloatExpanded(expanded: Boolean) {
        if (expanded == isFloatExpanded && floatToggleAnimator == null) return
        floatToggleAnimator?.cancel()
        floatToggleAnimator = null
        binding.floatingGateRoot.animate().cancel()
        isFloatExpanded = expanded

        val exp = binding.floatingGateExpanded
        val ball = binding.floatingGateBall
        alignFloatingChildrenToEdge(isFloatRightEdge)

        // Anchor scale pivot directly at the docked edge so capsule shrinks/expands smoothly into the ball
        exp.pivotX = if (isFloatRightEdge) {
            exp.width.takeIf { it > 0 }?.toFloat() ?: UiHelpers.dp(this, 68).toFloat()
        } else {
            0f
        }
        exp.pivotY = (exp.height.takeIf { it > 0 }?.toFloat() ?: UiHelpers.dp(this, 160).toFloat()) / 2f
        ball.pivotX = if (isFloatRightEdge) {
            ball.width.takeIf { it > 0 }?.toFloat() ?: UiHelpers.dp(this, 48).toFloat()
        } else {
            0f
        }
        ball.pivotY = (ball.height.takeIf { it > 0 }?.toFloat() ?: UiHelpers.dp(this, 48).toFloat()) / 2f

        exp.visibility = View.VISIBLE
        ball.visibility = View.VISIBLE

        val expStartScale = if (expanded) 0.56f else 1f
        val expEndScale = if (expanded) 1f else 0.56f
        val expStartAlpha = if (expanded) 0f else 1f
        val expEndAlpha = if (expanded) 1f else 0f

        val ballStartScale = if (expanded) 1f else 0.62f
        val ballEndScale = if (expanded) 0.62f else 1f
        val ballStartAlpha = if (expanded) 1f else 0f
        val ballEndAlpha = if (expanded) 0f else 1f

        exp.scaleX = expStartScale
        exp.scaleY = expStartScale
        exp.alpha = expStartAlpha
        ball.scaleX = ballStartScale
        ball.scaleY = ballStartScale
        ball.alpha = ballStartAlpha

        var cancelled = false
        floatToggleAnimator = ValueAnimator.ofFloat(0f, 1f).apply {
            duration = if (expanded) 220L else 180L
            interpolator = if (expanded) DecelerateInterpolator(1.5f) else AccelerateDecelerateInterpolator()
            addUpdateListener { anim ->
                val t = anim.animatedValue as Float
                val es = expStartScale + (expEndScale - expStartScale) * t
                exp.scaleX = es
                exp.scaleY = es
                exp.alpha = expStartAlpha + (expEndAlpha - expStartAlpha) * t

                val bs = ballStartScale + (ballEndScale - ballStartScale) * t
                ball.scaleX = bs
                ball.scaleY = bs
                ball.alpha = ballStartAlpha + (ballEndAlpha - ballStartAlpha) * t
            }
            addListener(object : AnimatorListenerAdapter() {
                override fun onAnimationCancel(animation: Animator) {
                    cancelled = true
                }

                override fun onAnimationEnd(animation: Animator) {
                    if (cancelled) return
                    floatToggleAnimator = null
                    exp.visibility = if (isFloatExpanded) View.VISIBLE else View.GONE
                    ball.visibility = if (isFloatExpanded) View.GONE else View.VISIBLE
                    exp.scaleX = 1f
                    exp.scaleY = 1f
                    exp.alpha = 1f
                    ball.scaleX = 1f
                    ball.scaleY = 1f
                    ball.alpha = 1f
                    binding.floatingGateRoot.post { snapFloatingToEdge(animate = false) }
                }
            })
            start()
        }
    }

    @SuppressLint("ClickableViewAccessibility")
    private fun attachDraggable(handle: View, onTap: () -> Unit) {
        var downRawX = 0f
        var downRawY = 0f
        var startX = 0f
        var startY = 0f
        var dragging = false

        handle.setOnTouchListener { _, ev ->
            val root = binding.floatingGateRoot
            val parent = root.parent as? View ?: return@setOnTouchListener false
            when (ev.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    downRawX = ev.rawX
                    downRawY = ev.rawY
                    startX = root.x
                    startY = root.y
                    dragging = false
                    true
                }
                MotionEvent.ACTION_MOVE -> {
                    val dx = ev.rawX - downRawX
                    val dy = ev.rawY - downRawY
                    if (!dragging && hypot(dx.toDouble(), dy.toDouble()) > touchSlop) {
                        dragging = true
                        floatToggleAnimator?.cancel()
                        floatToggleAnimator = null
                    }
                    if (dragging) {
                        val pad = UiHelpers.dp(this, 8).toFloat()
                        val minX = pad + safeInsetLeft
                        val minY = pad + safeInsetTop
                        val maxX = (parent.width - root.width - pad - safeInsetRight).coerceAtLeast(minX)
                        val maxY = (parent.height - root.height - pad - safeInsetBottom).coerceAtLeast(minY)
                        root.x = (startX + dx).coerceIn(minX, maxX)
                        root.y = (startY + dy).coerceIn(minY, maxY)
                    }
                    true
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    if (dragging) {
                        snapFloatingToEdge(animate = true)
                    } else {
                        UiHelpers.hapticTap(handle)
                        onTap()
                    }
                    true
                }
                else -> false
            }
        }
    }

    private fun snapFloatingToEdge(animate: Boolean) {
        val root = binding.floatingGateRoot
        val parent = root.parent as? View ?: return
        val margin = UiHelpers.dp(this, 14).toFloat()
        val minX = margin + safeInsetLeft
        val minY = margin + safeInsetTop + UiHelpers.dp(this, 44).toFloat()
        val maxX = (parent.width - root.width - margin - safeInsetRight).coerceAtLeast(minX)
        val maxY = (parent.height - root.height - margin - safeInsetBottom - UiHelpers.dp(this, 48).toFloat()).coerceAtLeast(minY)
        val targetX = if (root.width <= 0) maxX else if (root.x + root.width / 2f < parent.width / 2f) minX else maxX
        isFloatRightEdge = (targetX == maxX)
        alignFloatingChildrenToEdge(isFloatRightEdge)
        val targetY = root.y.coerceIn(minY, maxY)
        if (animate) {
            root.animate().x(targetX).y(targetY).setDuration(180L).setInterpolator(DecelerateInterpolator()).start()
        } else {
            root.x = targetX
            root.y = targetY
        }
    }

    @SuppressLint("ClickableViewAccessibility")
    private fun bindFloatingGateButton(dev: GateDeviceProfile, ch: Int, btn: View) {
        val mode = if (ch == 1) dev.ch1Mode else dev.ch2Mode
        btn.setOnTouchListener { v, ev ->
            when (ev.actionMasked) {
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
        btn.setOnClickListener {
            if (mode == RelayMode.MOMENTARY_HOLD) return@setOnClickListener
            val label = if (ch == 1) dev.ch1Label else dev.ch2Label
            if (app.prefs.confirmBeforeTrigger) {
                MaterialAlertDialogBuilder(this)
                    .setTitle("确认操作")
                    .setMessage("确认触发「$label」？")
                    .setNegativeButton("取消", null)
                    .setPositiveButton("触发") { _, _ -> triggerGate(dev, ch, btn) }
                    .show()
            } else {
                triggerGate(dev, ch, btn)
            }
        }
    }

    private fun floatCirclePair(ch: Int) =
        if (ch == 1) binding.bgFloatCh1 to binding.ivFloatCh1Icon
        else binding.bgFloatCh2 to binding.ivFloatCh2Icon

    private fun startHold(dev: GateDeviceProfile, ch: Int) {
        holdJob?.cancel()
        val style = if (ch == 1) dev.ch1Style else dev.ch2Style
        val (circle, icon) = floatCirclePair(ch)
        GateButtonFeedback.showSending(circle, icon, style)
        showTriggerToast("按住吸合中...", R.color.mj_text_primary)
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
                showTriggerToast("按住吸合已中断", R.color.mj_danger_coral)
            }
        }
    }

    private fun stopHold(dev: GateDeviceProfile, ch: Int) {
        holdJob?.cancel()
        holdJob = null
        val style = if (ch == 1) dev.ch1Style else dev.ch2Style
        val (circle, icon) = floatCirclePair(ch)
        GateButtonFeedback.restore(circle, icon, style)
        showTriggerToast("已释放", R.color.mj_text_secondary)
        lifecycleScope.launch {
            try {
                app.router.executeCommand(dev, "relay_hold_stop", JSONObject().put("ch", ch), allowSoftAp = false)
            } catch (_: Exception) {
            }
        }
    }

    private fun triggerGate(dev: GateDeviceProfile, ch: Int, anchor: View) {
        if (!inFlightChannels.add(ch)) return
        val label = if (ch == 1) dev.ch1Label else dev.ch2Label
        val style = if (ch == 1) dev.ch1Style else dev.ch2Style
        val (circle, icon) = floatCirclePair(ch)
        GateButtonFeedback.showSending(circle, icon, style)
        showTriggerToast("正在触发 $label...", R.color.mj_text_primary)
        lifecycleScope.launch {
            try {
                val res = app.router.executeCommand(
                    profile = dev,
                    cmd = "relay_trigger",
                    args = JSONObject().put("ch", ch),
                    allowSoftAp = true,
                    allowRemote = true
                )
                UiHelpers.hapticConfirm(anchor)
                GateButtonFeedback.showSuccess(circle, icon, style)
                app.repo.setLastEventText("最近：${dev.keyLabel} · $label · ${res.link.shortCode} · ${res.latencyMs}ms")
                showTriggerToast("✓ ${label}已触发 · ${res.link.shortCode} ${res.latencyMs}ms", R.color.mj_dot_online)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                UiHelpers.hapticReject(anchor)
                GateButtonFeedback.showError(circle, icon, style)
                showTriggerToast("触发失败：${e.message ?: "请检查连接"}", R.color.mj_danger_coral)
            } finally {
                inFlightChannels.remove(ch)
            }
        }
    }

    private fun showTriggerToast(msg: String, colorRes: Int) {
        toastHideJob?.cancel()
        binding.tvFsTriggerToast.text = msg
        binding.tvFsTriggerToast.setTextColor(ContextCompat.getColor(this, colorRes))
        binding.tvFsTriggerToast.visibility = View.VISIBLE
        toastHideJob = lifecycleScope.launch {
            delay(2000L)
            binding.tvFsTriggerToast.visibility = View.GONE
        }
    }

    override fun onPause() {
        super.onPause()
        holdJob?.cancel()
        controlsHideJob?.cancel()
        floatToggleAnimator?.cancel()
        floatToggleAnimator = null
        val player = exoPlayer
        if (player != null && isFinishing) {
            val frame = try {
                if (binding.fsVideoView.textureView.isAvailable &&
                    binding.fsVideoView.textureView.visibility == View.VISIBLE
                ) {
                    binding.fsVideoView.textureView.bitmap
                } else {
                    null
                }
            } catch (_: Exception) {
                null
            }
            activePlayerListener?.let { l -> player.removeListener(l) }
            activePlayerListener = null
            player.clearVideoTextureView(binding.fsVideoView.textureView)
            if (app.cameraSession.beginHandoff(this, frame)) {
                exoPlayer = null
                isPlaying = false
                isHandingOffBack = true
                return
            }
        }
        stopStream(freezeFrame = true)
    }

    override fun onDestroy() {
        floatToggleAnimator?.cancel()
        floatToggleAnimator = null
        GateButtonFeedback.cancelAll(binding.bgFloatCh1, binding.bgFloatCh2)
        if (!isHandingOffBack) {
            stopStream(freezeFrame = false)
        }
        super.onDestroy()
    }
}
