package com.mjgate.ui

import android.animation.Animator
import android.animation.AnimatorListenerAdapter
import android.animation.ValueAnimator
import android.annotation.SuppressLint
import android.content.res.ColorStateList
import android.graphics.Rect
import android.os.Bundle
import android.view.MotionEvent
import android.view.TouchDelegate
import android.view.VelocityTracker
import android.view.View
import android.view.ViewConfiguration
import android.view.animation.DecelerateInterpolator
import android.view.animation.OvershootInterpolator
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
import com.mjgate.model.DockPlacement
import com.mjgate.model.DockSafeInsets
import com.mjgate.model.FloatingDockMath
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

    private var dockPlacement = DockPlacement()
    private var liveNearestRight = true
    private var isDockDragging = false
    private var isDockHoldingButton = false
    private var dockTempAwake = false
    private var dockAwakeJob: Job? = null
    private var dockPosAnimator: ValueAnimator? = null
    private var dockToggleAnimator: ValueAnimator? = null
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
            binding.floatingGateRoot.post { applyDockPosition(animate = false) }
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
        if (overlayVisible) {
            scheduleOverlayAutoHide()
        } else {
            controlsHideJob?.cancel()
        }
        applyDockOpacity(animated = true)
    }

    private fun scheduleOverlayAutoHide() {
        controlsHideJob?.cancel()
        controlsHideJob = lifecycleScope.launch {
            delay(3500L)
            if (isPlaying) {
                overlayVisible = false
                binding.fsTopBar.visibility = View.GONE
                binding.fsBottomBar.visibility = View.GONE
                applyDockOpacity(animated = true)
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

    private fun dpF(dp: Float): Float = dp * resources.displayMetrics.density

    private fun currentSafeInsets(): DockSafeInsets = DockSafeInsets(
        leading = safeInsetLeft.toFloat(),
        trailing = safeInsetRight.toFloat(),
        top = safeInsetTop.toFloat(),
        bottom = safeInsetBottom.toFloat()
    )

    private fun activeDockSizePx(expanded: Boolean = dockPlacement.isExpanded): Pair<Float, Float> {
        return if (expanded) {
            val v = binding.floatingGateExpanded
            val w = if (v.width > 20) v.width.toFloat() else dpF(FloatingDockMath.EXPANDED_WIDTH_DP)
            val h = if (v.height > 60) v.height.toFloat() else dpF(FloatingDockMath.EXPANDED_HEIGHT_DP)
            w to h
        } else {
            dpF(FloatingDockMath.TAB_WIDTH_DP) to dpF(FloatingDockMath.TAB_HEIGHT_DP)
        }
    }

    @SuppressLint("ClickableViewAccessibility")
    private fun setupFloatingCapsule(dev: GateDeviceProfile) {
        dockPlacement = app.prefs.camDockPlacement
        liveNearestRight = dockPlacement.dockedRight

        binding.ivFloatCh1Icon.setImageResource(GateIconCatalog.resolveResId(dev.ch1Icon, 1))
        binding.ivFloatCh2Icon.setImageResource(GateIconCatalog.resolveResId(dev.ch2Icon, 2))
        UiHelpers.applyChannelCircleStyle(binding.bgFloatCh1, binding.ivFloatCh1Icon, dev.ch1Style)
        UiHelpers.applyChannelCircleStyle(binding.bgFloatCh2, binding.ivFloatCh2Icon, dev.ch2Style)
        binding.tvFloatCh1Label.text = dev.ch1Label
        binding.tvFloatCh2Label.text = dev.ch2Label

        // Apply saved expanded/collapsed state immediately without animation flash
        binding.floatingGateExpanded.visibility = if (dockPlacement.isExpanded) View.VISIBLE else View.GONE
        binding.floatingGateBall.visibility = if (dockPlacement.isExpanded) View.GONE else View.VISIBLE
        updateDockDirectionVisuals(dockPlacement.dockedRight, lifted = false)
        applyDockOpacity(animated = false)

        binding.floatingGateExpanded.addOnLayoutChangeListener { _, _, _, _, _, _, _, _, _ ->
            if (!isDockDragging && dockPlacement.isExpanded && dockPosAnimator == null && dockToggleAnimator == null) {
                applyDockPosition(animate = false)
            }
        }
        binding.floatingGateRoot.post { applyDockPosition(animate = false) }

        attachDockDraggable(binding.floatingDragHeader, isTabHandle = false) {
            collapseDockToNearestEdge()
        }
        attachDockDraggable(binding.floatingGateExpanded, isTabHandle = false) {
            wakeDockTemporarily()
        }
        attachDockDraggable(binding.floatingGateBall, isTabHandle = true) {
            expandDockFromEdge()
        }

        bindFloatingGateButton(dev, 1, binding.btnFloatCh1)
        bindFloatingGateButton(dev, 2, binding.btnFloatCh2)
    }

    private fun updateDockDirectionVisuals(nearestRight: Boolean, lifted: Boolean) {
        liveNearestRight = nearestRight
        // ic_chevron_right points RIGHT (>):
        // - Expanded collapse chevron points OUTWARD toward nearest edge
        binding.btnCollapseFloat.rotation = if (nearestRight) 0f else 180f
        // - Collapsed edge tab chevron points INWARD toward screen center
        binding.ivFloatTabArrow.rotation = if (nearestRight) 180f else 0f
        binding.floatingGateBall.setBackgroundResource(
            when {
                lifted -> R.drawable.bg_cam_tab_lifted
                nearestRight -> R.drawable.bg_cam_tab_right
                else -> R.drawable.bg_cam_tab_left
            }
        )
    }

    private fun updateCollapsedTabTouchDelegate() {
        val parent = binding.floatingGateRoot.parent as? View ?: return
        if (dockPlacement.isExpanded || binding.floatingGateBall.visibility != View.VISIBLE) {
            parent.touchDelegate = null
            return
        }
        val tab = binding.floatingGateBall
        val root = binding.floatingGateRoot
        val hit = Rect()
        tab.getHitRect(hit)
        hit.offset(root.x.toInt(), root.y.toInt())
        val extraW = UiHelpers.dp(this, 22)
        val extraV = UiHelpers.dp(this, 8)
        if (dockPlacement.dockedRight) {
            hit.left = (hit.left - extraW).coerceAtLeast(0)
        } else {
            hit.right = (hit.right + extraW).coerceAtMost(parent.width)
        }
        hit.top = (hit.top - extraV).coerceAtLeast(0)
        hit.bottom = (hit.bottom + extraV).coerceAtMost(parent.height)
        parent.touchDelegate = TouchDelegate(hit, tab)
    }

    private fun computeRestCenterPx(
        placement: DockPlacement = dockPlacement,
        canvasW: Float,
        canvasH: Float
    ): Pair<Float, Float> {
        val (itemW, itemH) = activeDockSizePx(placement.isExpanded)
        val safe = currentSafeInsets()
        return if (placement.isExpanded) {
            FloatingDockMath.expandedCenter(
                placement = placement,
                itemWidth = itemW,
                itemHeight = itemH,
                canvasWidth = canvasW,
                canvasHeight = canvasH,
                safeInsets = safe,
                edgeMargin = dpF(FloatingDockMath.DEFAULT_EDGE_MARGIN_DP),
                topClearance = dpF(FloatingDockMath.DEFAULT_TOP_CLEARANCE_DP),
                bottomClearance = dpF(FloatingDockMath.DEFAULT_BOTTOM_CLEARANCE_DP)
            )
        } else {
            FloatingDockMath.collapsedTabCenter(
                dockedRight = placement.dockedRight,
                yFraction = placement.yFraction,
                tabWidth = itemW,
                tabHeight = itemH,
                canvasWidth = canvasW,
                canvasHeight = canvasH,
                safeInsets = safe,
                topClearance = dpF(FloatingDockMath.DEFAULT_TOP_CLEARANCE_DP),
                bottomClearance = dpF(FloatingDockMath.DEFAULT_BOTTOM_CLEARANCE_DP)
            )
        }
    }

    private fun applyDockPosition(animate: Boolean) {
        val root = binding.floatingGateRoot
        val parent = root.parent as? View ?: return
        if (parent.width <= 1 || parent.height <= 1) return

        val (itemW, itemH) = activeDockSizePx(dockPlacement.isExpanded)
        val (cx, cy) = computeRestCenterPx(dockPlacement, parent.width.toFloat(), parent.height.toFloat())
        val targetX = cx - itemW / 2f
        val targetY = cy - itemH / 2f
        updateDockDirectionVisuals(dockPlacement.dockedRight, lifted = isDockDragging)

        dockPosAnimator?.cancel()
        dockPosAnimator = null
        if (!animate) {
            root.x = targetX
            root.y = targetY
            root.scaleX = 1f
            root.scaleY = 1f
            updateCollapsedTabTouchDelegate()
            return
        }

        val startX = root.x
        val startY = root.y
        val startScale = root.scaleX
        dockPosAnimator = ValueAnimator.ofFloat(0f, 1f).apply {
            duration = 320L
            interpolator = OvershootInterpolator(0.55f)
            addUpdateListener { a ->
                val t = a.animatedValue as Float
                root.x = startX + (targetX - startX) * t
                root.y = startY + (targetY - startY) * t
                val s = startScale + (1f - startScale) * t
                root.scaleX = s
                root.scaleY = s
            }
            addListener(object : AnimatorListenerAdapter() {
                override fun onAnimationEnd(animation: Animator) {
                    dockPosAnimator = null
                    root.scaleX = 1f
                    root.scaleY = 1f
                    updateCollapsedTabTouchDelegate()
                }
            })
            start()
        }
    }

    private fun collapseDockToNearestEdge() {
        val root = binding.floatingGateRoot
        val parent = root.parent as? View ?: return
        if (parent.width <= 1 || parent.height <= 1) return

        dockPosAnimator?.cancel()
        dockToggleAnimator?.cancel()
        UiHelpers.hapticTap(binding.floatingDragHeader)
        wakeDockTemporarily()

        val (expW, _) = activeDockSizePx(expanded = true)
        val curCx = root.x + expW / 2f
        val nearestRight = FloatingDockMath.nearestEdgeIsRight(curCx, parent.width.toFloat())
        val next = DockPlacement(
            isExpanded = false,
            dockedRight = nearestRight,
            isSnappedToEdge = true,
            xFraction = if (nearestRight) 1f else 0f,
            yFraction = dockPlacement.yFraction
        )
        dockPlacement = next
        app.prefs.camDockPlacement = next
        updateDockDirectionVisuals(nearestRight, lifted = false)

        val (tabW, tabH) = activeDockSizePx(expanded = false)
        val (endCx, endCy) = computeRestCenterPx(next, parent.width.toFloat(), parent.height.toFloat())
        val startX = root.x
        val startY = root.y
        val endX = endCx - tabW / 2f
        val endY = endCy - tabH / 2f

        val exp = binding.floatingGateExpanded
        val tab = binding.floatingGateBall
        exp.visibility = View.VISIBLE
        tab.visibility = View.VISIBLE
        exp.alpha = 1f
        tab.alpha = 0f

        var cancelled = false
        dockToggleAnimator = ValueAnimator.ofFloat(0f, 1f).apply {
            duration = 280L
            interpolator = DecelerateInterpolator(1.6f)
            addUpdateListener { a ->
                val t = a.animatedValue as Float
                root.x = startX + (endX - startX) * t
                root.y = startY + (endY - startY) * t
                val s = 1f - 0.35f * t
                exp.scaleX = s
                exp.scaleY = s
                exp.alpha = 1f - t
                tab.alpha = t
            }
            addListener(object : AnimatorListenerAdapter() {
                override fun onAnimationCancel(animation: Animator) {
                    cancelled = true
                }

                override fun onAnimationEnd(animation: Animator) {
                    if (cancelled) return
                    dockToggleAnimator = null
                    exp.visibility = View.GONE
                    exp.scaleX = 1f
                    exp.scaleY = 1f
                    exp.alpha = 1f
                    tab.alpha = 1f
                    root.x = endX
                    root.y = endY
                    updateCollapsedTabTouchDelegate()
                    applyDockOpacity(animated = true)
                }
            })
            start()
        }
    }

    private fun expandDockFromEdge() {
        val root = binding.floatingGateRoot
        val parent = root.parent as? View ?: return
        if (parent.width <= 1 || parent.height <= 1) return

        dockPosAnimator?.cancel()
        dockToggleAnimator?.cancel()
        UiHelpers.hapticTap(binding.floatingGateBall)
        wakeDockTemporarily()

        val next = DockPlacement(
            isExpanded = true,
            dockedRight = dockPlacement.dockedRight,
            isSnappedToEdge = true,
            xFraction = if (dockPlacement.dockedRight) 1f else 0f,
            yFraction = dockPlacement.yFraction
        )
        dockPlacement = next
        app.prefs.camDockPlacement = next
        updateDockDirectionVisuals(next.dockedRight, lifted = false)

        val (expW, expH) = activeDockSizePx(expanded = true)
        val (endCx, endCy) = computeRestCenterPx(next, parent.width.toFloat(), parent.height.toFloat())
        val startX = root.x
        val startY = root.y
        val endX = endCx - expW / 2f
        val endY = endCy - expH / 2f

        val exp = binding.floatingGateExpanded
        val tab = binding.floatingGateBall
        tab.visibility = View.VISIBLE
        exp.visibility = View.VISIBLE
        exp.alpha = 0f
        exp.scaleX = 0.65f
        exp.scaleY = 0.65f
        tab.alpha = 1f
        parent.touchDelegate = null

        var cancelled = false
        dockToggleAnimator = ValueAnimator.ofFloat(0f, 1f).apply {
            duration = 300L
            interpolator = DecelerateInterpolator(1.6f)
            addUpdateListener { a ->
                val t = a.animatedValue as Float
                root.x = startX + (endX - startX) * t
                root.y = startY + (endY - startY) * t
                val s = 0.65f + 0.35f * t
                exp.scaleX = s
                exp.scaleY = s
                exp.alpha = t
                tab.alpha = 1f - t
            }
            addListener(object : AnimatorListenerAdapter() {
                override fun onAnimationCancel(animation: Animator) {
                    cancelled = true
                }

                override fun onAnimationEnd(animation: Animator) {
                    if (cancelled) return
                    dockToggleAnimator = null
                    tab.visibility = View.GONE
                    tab.alpha = 1f
                    exp.scaleX = 1f
                    exp.scaleY = 1f
                    exp.alpha = 1f
                    applyDockPosition(animate = false)
                    applyDockOpacity(animated = true)
                }
            })
            start()
        }
    }

    private fun wakeDockTemporarily() {
        dockTempAwake = true
        applyDockOpacity(animated = true)
        if (overlayVisible) scheduleOverlayAutoHide()
        dockAwakeJob?.cancel()
        dockAwakeJob = lifecycleScope.launch {
            delay(2500L)
            dockTempAwake = false
            applyDockOpacity(animated = true)
        }
    }

    private fun applyDockOpacity(animated: Boolean) {
        val targetAlpha = if (isDockDragging || dockTempAwake || overlayVisible) {
            1.0f
        } else if (dockPlacement.isExpanded) {
            0.72f
        } else {
            0.55f
        }
        val root = binding.floatingGateRoot
        if (animated) {
            root.animate().alpha(targetAlpha).setDuration(220L).start()
        } else {
            root.alpha = targetAlpha
        }
    }

    @SuppressLint("ClickableViewAccessibility")
    private fun attachDockDraggable(handle: View, isTabHandle: Boolean, onTap: () -> Unit) {
        var downRawX = 0f
        var downRawY = 0f
        var startCenterX = 0f
        var startCenterY = 0f
        var dragging = false
        var tracker: VelocityTracker? = null

        handle.setOnTouchListener { _, ev ->
            if (isDockHoldingButton) return@setOnTouchListener false
            val root = binding.floatingGateRoot
            val parent = root.parent as? View ?: return@setOnTouchListener false
            val (itemW, itemH) = activeDockSizePx(dockPlacement.isExpanded)

            when (ev.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    dockPosAnimator?.cancel()
                    dockPosAnimator = null
                    dockToggleAnimator?.cancel()
                    dockToggleAnimator = null
                    tracker?.recycle()
                    tracker = VelocityTracker.obtain().also { it.addMovement(ev) }
                    downRawX = ev.rawX
                    downRawY = ev.rawY
                    startCenterX = root.x + itemW / 2f
                    startCenterY = root.y + itemH / 2f
                    dragging = false
                    true
                }
                MotionEvent.ACTION_MOVE -> {
                    tracker?.addMovement(ev)
                    val dx = ev.rawX - downRawX
                    val dy = ev.rawY - downRawY
                    if (!dragging && hypot(dx.toDouble(), dy.toDouble()) > touchSlop) {
                        dragging = true
                        isDockDragging = true
                        parent.touchDelegate = null
                        wakeDockTemporarily()
                        root.animate().scaleX(1.04f).scaleY(1.04f).setDuration(140L).start()
                        root.elevation = dpF(16f)
                        if (isTabHandle) {
                            updateDockDirectionVisuals(liveNearestRight, lifted = true)
                        }
                    }
                    if (dragging) {
                        val canvasW = parent.width.toFloat()
                        val canvasH = parent.height.toFloat()
                        val (cx, cy) = FloatingDockMath.clampCenter(
                            x = startCenterX + dx,
                            y = startCenterY + dy,
                            itemWidth = itemW,
                            itemHeight = itemH,
                            canvasWidth = canvasW,
                            canvasHeight = canvasH,
                            safeInsets = currentSafeInsets(),
                            edgeMargin = if (dockPlacement.isExpanded) dpF(FloatingDockMath.DEFAULT_EDGE_MARGIN_DP) else 0f,
                            topClearance = dpF(FloatingDockMath.DEFAULT_TOP_CLEARANCE_DP),
                            bottomClearance = dpF(FloatingDockMath.DEFAULT_BOTTOM_CLEARANCE_DP)
                        )
                        // Direct 1:1 center tracking with zero animation lag
                        root.x = cx - itemW / 2f
                        root.y = cy - itemH / 2f
                        val nearest = FloatingDockMath.nearestEdgeIsRight(cx, canvasW)
                        if (nearest != liveNearestRight) {
                            updateDockDirectionVisuals(nearest, lifted = isTabHandle)
                        }
                    }
                    true
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    tracker?.addMovement(ev)
                    tracker?.computeCurrentVelocity(1000)
                    val velX = tracker?.xVelocity ?: 0f
                    tracker?.recycle()
                    tracker = null

                    if (dragging) {
                        isDockDragging = false
                        root.elevation = dpF(12f)
                        val canvasW = parent.width.toFloat()
                        val canvasH = parent.height.toFloat()
                        val endCx = root.x + itemW / 2f
                        val endCy = root.y + itemH / 2f
                        val predictedX = if (dockPlacement.isExpanded) endCx else (endCx + velX * 0.12f)
                        val next = FloatingDockMath.resolveDropPlacement(
                            isExpanded = dockPlacement.isExpanded,
                            predictedX = predictedX,
                            finalY = endCy,
                            itemWidth = itemW,
                            itemHeight = itemH,
                            canvasWidth = canvasW,
                            canvasHeight = canvasH,
                            safeInsets = currentSafeInsets(),
                            edgeMargin = dpF(FloatingDockMath.DEFAULT_EDGE_MARGIN_DP),
                            magneticThreshold = dpF(FloatingDockMath.DEFAULT_MAGNETIC_THRESHOLD_DP),
                            topClearance = dpF(FloatingDockMath.DEFAULT_TOP_CLEARANCE_DP),
                            bottomClearance = dpF(FloatingDockMath.DEFAULT_BOTTOM_CLEARANCE_DP)
                        )
                        dockPlacement = next
                        app.prefs.camDockPlacement = next
                        updateDockDirectionVisuals(next.dockedRight, lifted = false)
                        applyDockPosition(animate = true)
                        wakeDockTemporarily()
                    } else {
                        onTap()
                    }
                    dragging = false
                    true
                }
                else -> false
            }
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
                    wakeDockTemporarily()
                    if (mode == RelayMode.MOMENTARY_HOLD) {
                        isDockHoldingButton = true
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
                        isDockHoldingButton = false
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
                GateButtonFeedback.showSuccess(circle, icon, style, link = res.link)
                com.mjgate.util.AppEventLog.record("CMD", "全屏监控 CH$ch 成功 link=${res.link.shortCode} rtt=${res.latencyMs}ms")
                app.repo.setLastEventText("最近：${dev.keyLabel} · $label · ${res.link.shortCode} · ${res.latencyMs}ms")
                val linkColorRes = when (res.link) {
                    com.mjgate.model.TransportLink.BLE -> R.color.mj_ha_blue
                    com.mjgate.model.TransportLink.AP -> R.color.mj_ap_cyan
                    com.mjgate.model.TransportLink.REMOTE -> R.color.mj_remote_lavender
                    else -> R.color.mj_dot_online
                }
                showTriggerToast("✓ ${label}已触发 · ${res.link.shortCode} ${res.latencyMs}ms", linkColorRes)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                val fe = com.mjgate.util.ErrorMessageFormatter.format(e)
                com.mjgate.util.AppEventLog.record("CMD", "全屏监控 CH$ch 失败 code=${fe.code} raw=${e.message.orEmpty()}")
                UiHelpers.hapticReject(anchor)
                if (fe.code == "ERR_COOLDOWN") {
                    GateButtonFeedback.showCooldownShake(circle, icon, style)
                    showTriggerToast(fe.shortLine, R.color.mj_warn_amber)
                } else {
                    GateButtonFeedback.showError(circle, icon, style)
                    showTriggerToast(fe.shortLine, R.color.mj_danger_coral)
                }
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
        dockAwakeJob?.cancel()
        dockPosAnimator?.cancel()
        dockPosAnimator = null
        dockToggleAnimator?.cancel()
        dockToggleAnimator = null
        isDockHoldingButton = false
        isDockDragging = false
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
        dockAwakeJob?.cancel()
        dockPosAnimator?.cancel()
        dockPosAnimator = null
        dockToggleAnimator?.cancel()
        dockToggleAnimator = null
        GateButtonFeedback.cancelAll(binding.bgFloatCh1, binding.bgFloatCh2)
        if (!isHandingOffBack) {
            stopStream(freezeFrame = false)
        }
        super.onDestroy()
    }
}
