package com.mjgate.service

import android.animation.Animator
import android.animation.AnimatorListenerAdapter
import android.animation.ValueAnimator
import android.annotation.SuppressLint
import android.content.Context
import android.content.res.ColorStateList
import android.graphics.PixelFormat
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.util.TypedValue
import android.view.ContextThemeWrapper
import android.view.Gravity
import android.view.LayoutInflater
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import android.view.WindowManager
import android.view.animation.AccelerateInterpolator
import android.view.animation.DecelerateInterpolator
import android.widget.FrameLayout
import android.widget.ImageButton
import android.widget.ImageView
import android.widget.TextView
import androidx.core.content.ContextCompat
import com.mjgate.R
import com.mjgate.data.AppPreferences
import com.mjgate.model.ButtonCircleStyle
import com.mjgate.model.GateDeviceProfile
import com.mjgate.model.GateIconCatalog
import com.mjgate.model.TransportLink
import com.mjgate.util.GateButtonFeedback
import com.mjgate.util.UiHelpers
import kotlin.math.hypot

/**
 * Dual-style system floating gate controller over all apps (nav / music):
 * - Collapsed: draggable edge-snapping semi-transparent floating ball (custom dp size).
 * - Expanded Style A (default "ISLAND"): Top-center car Dynamic Island with wide blind-tap buttons,
 *   configurable top offset to clear head unit status bars, and tap-outside-to-collapse.
 * - Expanded Style B ("CAPSULE"): Edge-anchored draggable side capsule.
 * - Full real-time sizing controls (ball size, expanded scale %, button size, top offset).
 */
class FloatingGateOverlayController(
    private val context: Context,
    private val prefs: AppPreferences,
    private val onTriggerChannel: (ch: Int) -> Unit,
    private val onStatusClick: (() -> Unit)? = null
) {
    private val wm = context.getSystemService(Context.WINDOW_SERVICE) as WindowManager
    private val mainHandler = Handler(Looper.getMainLooper())
    private val touchSlop = ViewConfiguration.get(context).scaledTouchSlop

    private var rootView: View? = null
    private var params: WindowManager.LayoutParams? = null
    private var expanded = false
    private var isHiding = false
    private var isCollapsing = false
    private var snapAnimator: ValueAnimator? = null
    private var windowTransitionAnimator: ValueAnimator? = null
    private var activeProfile: GateDeviceProfile? = null
    private val inFlightChannels = HashSet<Int>()

    private val autoCollapseRunnable = Runnable { setExpanded(false) }
    private val hideStatusRunnable = Runnable {
        rootView?.findViewById<TextView>(R.id.tvSysFloatStatus)?.visibility = View.GONE
    }

    fun isShowing(): Boolean = rootView != null

    fun isExpanded(): Boolean = expanded

    fun setExpandedFromExternal(expand: Boolean, animate: Boolean = true) {
        if (rootView == null || isHiding) return
        setExpanded(expand, animate = animate)
    }

    fun canDrawOverlays(): Boolean = try {
        Build.VERSION.SDK_INT < Build.VERSION_CODES.M || Settings.canDrawOverlays(context)
    } catch (_: Exception) {
        false
    }

    @SuppressLint("ClickableViewAccessibility")
    fun show(profile: GateDeviceProfile?, animated: Boolean = false) {
        showInternal(profile, animated = animated, overrideInitialExpanded = null)
    }

    /**
     * Topway com.tw.reverse compatibility: removes and immediately re-adds the TYPE_APPLICATION_OVERLAY
     * (2038) window without transition animation so it sits above CameraView (also 2038).
     */
    fun repinToTop(collapseToBall: Boolean) {
        val old = rootView ?: return
        if (isHiding) return
        val profile = activeProfile
        val targetExpanded = if (collapseToBall) false else expanded
        windowTransitionAnimator?.cancel()
        windowTransitionAnimator = null
        snapAnimator?.cancel()
        snapAnimator = null
        mainHandler.removeCallbacks(autoCollapseRunnable)
        removeViewNow(old)
        showInternal(profile, animated = false, overrideInitialExpanded = targetExpanded)
    }

    @SuppressLint("ClickableViewAccessibility")
    private fun showInternal(
        profile: GateDeviceProfile?,
        animated: Boolean,
        overrideInitialExpanded: Boolean?
    ) {
        activeProfile = profile
        if (!canDrawOverlays()) return
        val existing = rootView
        if (existing != null) {
            applyProfile(profile)
            applySizing()
            if (isHiding) {
                isHiding = false
                windowTransitionAnimator?.cancel()
                windowTransitionAnimator = null
                animateWindowEnter(existing)
            }
            return
        }

        val themedContext = ContextThemeWrapper(context, R.style.Theme_MJGate)
        val view = try {
            LayoutInflater.from(themedContext).inflate(R.layout.overlay_floating_ball, null)
        } catch (_: Exception) {
            return
        }
        val initialExpanded = overrideInitialExpanded ?: prefs.floatingKeepExpanded
        val useIsland = prefs.floatingExpandStyle == AppPreferences.EXPAND_ISLAND
        val lp = createLayoutParamsForState(initialExpanded)

        // Pre-apply visibility matching initialExpanded BEFORE addView so the first frame
        // never flashes the collapsed side ball when launching straight into Dynamic Island.
        view.findViewById<View>(R.id.sysFloatBall).visibility = if (initialExpanded) View.GONE else View.VISIBLE
        view.findViewById<View>(R.id.sysFloatExpanded).visibility =
            if (initialExpanded && !useIsland) View.VISIBLE else View.GONE
        view.findViewById<View>(R.id.sysFloatIsland).visibility =
            if (initialExpanded && useIsland) View.VISIBLE else View.GONE

        if (animated) {
            if (initialExpanded && useIsland) {
                lp.y = -UiHelpers.dp(context, OFFSCREEN_START_DP)
                view.findViewById<View>(R.id.sysFloatIsland).apply {
                    alpha = 0f
                    scaleX = ISLAND_MIN_SCALE
                    scaleY = ISLAND_MIN_SCALE
                }
            } else {
                val targetId = if (initialExpanded) R.id.sysFloatExpanded else R.id.sysFloatBall
                view.findViewById<View>(targetId).apply {
                    alpha = 0f
                    scaleX = COMPACT_MIN_SCALE
                    scaleY = COMPACT_MIN_SCALE
                }
            }
        }

        // Tap outside to collapse back to floating ball when not pinned open
        view.setOnTouchListener { _, ev ->
            if (ev.actionMasked == MotionEvent.ACTION_OUTSIDE && expanded && !prefs.floatingKeepExpanded) {
                setExpanded(false)
                true
            } else {
                false
            }
        }

        view.findViewById<View>(R.id.sysFloatBall).setOnTouchListener(createDragTouchListener(expandOnTap = true))
        view.findViewById<View>(R.id.sysFloatExpanded).setOnTouchListener(createDragTouchListener(expandOnTap = false))

        view.findViewById<View>(R.id.btnSysFloatCollapse).setOnClickListener {
            UiHelpers.hapticTap(it)
            setExpanded(false)
        }
        view.findViewById<View>(R.id.btnIslandCollapse).setOnClickListener {
            UiHelpers.hapticTap(it)
            setExpanded(false)
        }
        view.findViewById<View>(R.id.tvSysFloatStatus).setOnClickListener {
            UiHelpers.hapticTap(it)
            onStatusClick?.invoke()
        }

        val clickCh1 = View.OnClickListener {
            if (!inFlightChannels.add(1)) return@OnClickListener
            UiHelpers.hapticTap(it)
            val style = activeProfile?.ch1Style ?: ButtonCircleStyle.WHITE
            channelTargets(view, 1).forEach { (bg, iv) -> GateButtonFeedback.showSending(bg, iv, style) }
            showProgressStatus("正在触发...")
            scheduleAutoCollapseIfEnabled(IDLE_COLLAPSE_MS)
            onTriggerChannel(1)
        }
        val clickCh2 = View.OnClickListener {
            if (!inFlightChannels.add(2)) return@OnClickListener
            UiHelpers.hapticTap(it)
            val style = activeProfile?.ch2Style ?: ButtonCircleStyle.WHITE
            channelTargets(view, 2).forEach { (bg, iv) -> GateButtonFeedback.showSending(bg, iv, style) }
            showProgressStatus("正在触发...")
            scheduleAutoCollapseIfEnabled(IDLE_COLLAPSE_MS)
            onTriggerChannel(2)
        }
        view.findViewById<View>(R.id.btnSysFloatCh1).setOnClickListener(clickCh1)
        view.findViewById<View>(R.id.btnSysFloatCh2).setOnClickListener(clickCh2)
        view.findViewById<View>(R.id.btnIslandCh1).setOnClickListener(clickCh1)
        view.findViewById<View>(R.id.btnIslandCh2).setOnClickListener(clickCh2)

        val attached = tryAddViewWithFallback(view, lp)
        if (attached) {
            rootView = view
            params = lp
            expanded = initialExpanded
            isHiding = false
            applyProfile(profile)
            applySizing()
            if (animated) {
                updateWindowFlagsForState(isExpanded = initialExpanded)
                view.post {
                    if (rootView === view && view.isAttachedToWindow && !isHiding) {
                        animateWindowEnter(view)
                    }
                }
            } else {
                setExpanded(initialExpanded, animate = false)
                // Belt-and-suspenders re-sync once WindowManager finishes attaching (fixes Sofia 6.0.1 left offset).
                view.post {
                    if (rootView === view && view.isAttachedToWindow && !isHiding) {
                        if (expanded) positionExpandedView() else updateCollapsedPosition()
                    }
                }
            }
        }
    }

    fun updateProfile(profile: GateDeviceProfile?) {
        activeProfile = profile
        applyProfile(profile)
    }

    fun applyExpandPreference(forcePreviewExpand: Boolean = false) {
        if (rootView == null) return
        applySizing()
        when {
            forcePreviewExpand -> {
                setExpanded(true, animate = true)
            }
            prefs.floatingKeepExpanded -> {
                if (!expanded) {
                    setExpanded(true, animate = true)
                } else {
                    setExpanded(true, animate = false)
                }
            }
            expanded -> {
                setExpanded(true, animate = false)
                scheduleAutoCollapseIfEnabled(IDLE_COLLAPSE_MS)
            }
            else -> {
                updateWindowFlagsForState(isExpanded = false)
                updateCollapsedPosition()
            }
        }
    }

    fun onConfigurationChanged() {
        val v = rootView ?: return
        if (!v.isAttachedToWindow) return
        applySizing()
        if (expanded) {
            positionExpandedView()
        } else {
            updateCollapsedPosition()
        }
    }

    private fun channelTargets(root: View, ch: Int): List<Pair<FrameLayout, ImageView>> =
        if (ch == 1) {
            listOf(
                root.findViewById<FrameLayout>(R.id.bgSysFloatCh1) to root.findViewById(R.id.ivSysFloatCh1Icon),
                root.findViewById<FrameLayout>(R.id.bgIslandCh1) to root.findViewById(R.id.ivIslandCh1Icon)
            )
        } else {
            listOf(
                root.findViewById<FrameLayout>(R.id.bgSysFloatCh2) to root.findViewById(R.id.ivSysFloatCh2Icon),
                root.findViewById<FrameLayout>(R.id.bgIslandCh2) to root.findViewById(R.id.ivIslandCh2Icon)
            )
        }

    fun showTriggerResult(
        ch: Int,
        ok: Boolean,
        msg: String,
        link: TransportLink? = null,
        isCooldown: Boolean = false
    ) {
        inFlightChannels.remove(ch)
        val v = rootView ?: return
        val style = if (ch == 1) activeProfile?.ch1Style ?: ButtonCircleStyle.WHITE
        else activeProfile?.ch2Style ?: ButtonCircleStyle.WHITE
        channelTargets(v, ch).forEach { (bg, iv) ->
            when {
                ok -> GateButtonFeedback.showSuccess(bg, iv, style, link = link)
                isCooldown -> GateButtonFeedback.showCooldownShake(bg, iv, style)
                else -> GateButtonFeedback.showError(bg, iv, style)
            }
        }
        val colorRes = when {
            ok -> linkSuccessColorRes(link)
            isCooldown -> R.color.mj_warn_amber
            else -> R.color.mj_danger_coral
        }
        showStatus(msg, colorRes, durationMs = if (ok || isCooldown) 2200L else 4200L)
        if (expanded) {
            scheduleAutoCollapseIfEnabled(if (ok) POST_TRIGGER_COLLAPSE_MS else IDLE_COLLAPSE_MS)
        }
    }

    private fun linkSuccessColorRes(link: TransportLink?): Int = when (link) {
        TransportLink.BLE -> R.color.mj_ha_blue
        TransportLink.AP -> R.color.mj_ap_cyan
        TransportLink.REMOTE -> R.color.mj_remote_lavender
        else -> R.color.mj_dot_online
    }

    fun showProgressStatus(msg: String) {
        val tv = rootView?.findViewById<TextView>(R.id.tvSysFloatStatus) ?: return
        mainHandler.removeCallbacks(hideStatusRunnable)
        tv.text = msg
        tv.setTextColor(ContextCompat.getColor(context, R.color.mj_text_secondary))
        tv.visibility = View.VISIBLE
    }

    fun hide(animated: Boolean = false) {
        mainHandler.removeCallbacks(autoCollapseRunnable)
        mainHandler.removeCallbacks(hideStatusRunnable)
        snapAnimator?.cancel()
        snapAnimator = null

        val v = rootView ?: return
        if (!animated) {
            windowTransitionAnimator?.cancel()
            windowTransitionAnimator = null
            isHiding = false
            removeViewNow(v)
            return
        }
        if (isHiding) return
        windowTransitionAnimator?.cancel()
        windowTransitionAnimator = null
        isHiding = true
        animateWindowExit(v)
    }

    private fun removeViewNow(v: View) {
        inFlightChannels.clear()
        GateButtonFeedback.cancelAll(
            v.findViewById(R.id.bgSysFloatCh1),
            v.findViewById(R.id.bgSysFloatCh2),
            v.findViewById(R.id.bgIslandCh1),
            v.findViewById(R.id.bgIslandCh2)
        )
        if (rootView === v) {
            resetSurfaceTransforms(v)
            rootView = null
            params = null
            expanded = false
            isHiding = false
            isCollapsing = false
        }
        try {
            wm.removeViewImmediate(v)
        } catch (_: Exception) {
            try {
                wm.removeView(v)
            } catch (_: Exception) {
            }
        }
    }

    private fun activeSurfaceView(root: View): View = when {
        expanded && prefs.floatingExpandStyle == AppPreferences.EXPAND_ISLAND -> root.findViewById(R.id.sysFloatIsland)
        expanded -> root.findViewById(R.id.sysFloatExpanded)
        else -> root.findViewById(R.id.sysFloatBall)
    }

    private fun animateWindowEnter(root: View) {
        val lp = params ?: return
        val target = activeSurfaceView(root)
        val useIsland = expanded && prefs.floatingExpandStyle == AppPreferences.EXPAND_ISLAND
        val screenH = screenHeight()

        windowTransitionAnimator?.cancel()
        if (useIsland) {
            val targetY = UiHelpers.dp(context, prefs.floatingIslandTopMarginDp)
                .coerceIn(0, (screenH / 2).coerceAtLeast(16))
            val heightPx = target.height.takeIf { it > 0 } ?: UiHelpers.dp(context, 64)
            val startY = -(heightPx + UiHelpers.dp(context, 24))
            val curStartY = if (lp.y < targetY) lp.y else startY
            val startScale = target.scaleX.takeIf { it in 0.5f..0.99f } ?: ISLAND_MIN_SCALE
            val startAlpha = target.alpha.takeIf { it in 0f..0.99f } ?: 0f

            lp.gravity = Gravity.TOP or Gravity.CENTER_HORIZONTAL
            lp.x = 0
            target.pivotX = (target.width / 2f).takeIf { it > 0f } ?: UiHelpers.dp(context, 120).toFloat()
            target.pivotY = 0f

            windowTransitionAnimator = ValueAnimator.ofFloat(0f, 1f).apply {
                duration = ISLAND_ENTER_MS
                interpolator = DecelerateInterpolator(1.6f)
                addUpdateListener { anim ->
                    if (rootView !== root || isHiding) return@addUpdateListener
                    val t = anim.animatedValue as Float
                    lp.y = (curStartY + (targetY - curStartY) * t).toInt()
                    val s = startScale + (1f - startScale) * t
                    target.scaleX = s
                    target.scaleY = s
                    target.alpha = startAlpha + (1f - startAlpha) * t
                    try {
                        if (root.isAttachedToWindow) wm.updateViewLayout(root, lp)
                    } catch (_: Exception) {
                    }
                }
                addListener(object : AnimatorListenerAdapter() {
                    override fun onAnimationEnd(animation: Animator) {
                        if (rootView === root && !isHiding) {
                            target.scaleX = 1f
                            target.scaleY = 1f
                            target.alpha = 1f
                            lp.y = targetY
                            try {
                                if (root.isAttachedToWindow) wm.updateViewLayout(root, lp)
                            } catch (_: Exception) {
                            }
                            scheduleAutoCollapseIfEnabled(IDLE_COLLAPSE_MS)
                        }
                    }
                })
                start()
            }
        } else {
            val startScale = target.scaleX.takeIf { it in 0.5f..0.99f } ?: COMPACT_MIN_SCALE
            val startAlpha = target.alpha.takeIf { it in 0f..0.99f } ?: 0f
            target.pivotX = (target.width / 2f).coerceAtLeast(0f)
            target.pivotY = (target.height / 2f).coerceAtLeast(0f)
            if (expanded) positionExpandedView() else updateCollapsedPosition()

            windowTransitionAnimator = ValueAnimator.ofFloat(0f, 1f).apply {
                duration = COMPACT_ENTER_MS
                interpolator = DecelerateInterpolator(1.4f)
                addUpdateListener { anim ->
                    if (rootView !== root || isHiding) return@addUpdateListener
                    val t = anim.animatedValue as Float
                    val s = startScale + (1f - startScale) * t
                    target.scaleX = s
                    target.scaleY = s
                    target.alpha = startAlpha + (1f - startAlpha) * t
                }
                addListener(object : AnimatorListenerAdapter() {
                    override fun onAnimationEnd(animation: Animator) {
                        if (rootView === root && !isHiding) {
                            target.scaleX = 1f
                            target.scaleY = 1f
                            target.alpha = 1f
                        }
                    }
                })
                start()
            }
        }
    }

    private fun animateWindowExit(root: View) {
        val lp = params ?: run {
            removeViewNow(root)
            return
        }
        val target = activeSurfaceView(root)
        val useIsland = expanded && prefs.floatingExpandStyle == AppPreferences.EXPAND_ISLAND
        val statusPill = root.findViewById<View>(R.id.tvSysFloatStatus)
        statusPill.visibility = View.GONE

        var cancelled = false
        windowTransitionAnimator = if (useIsland) {
            val startY = lp.y
            val heightPx = target.height.takeIf { it > 0 } ?: UiHelpers.dp(context, 64)
            val endY = -(heightPx + UiHelpers.dp(context, 24))
            val startScale = target.scaleX.coerceIn(ISLAND_MIN_SCALE, 1f)
            val startAlpha = target.alpha.coerceIn(0f, 1f)

            target.pivotX = (target.width / 2f).takeIf { it > 0f } ?: UiHelpers.dp(context, 120).toFloat()
            target.pivotY = 0f

            ValueAnimator.ofFloat(0f, 1f).apply {
                duration = ISLAND_EXIT_MS
                interpolator = AccelerateInterpolator(1.4f)
                addUpdateListener { anim ->
                    if (rootView !== root || !isHiding) return@addUpdateListener
                    val t = anim.animatedValue as Float
                    lp.y = (startY + (endY - startY) * t).toInt()
                    val s = startScale + (ISLAND_MIN_SCALE - startScale) * t
                    target.scaleX = s
                    target.scaleY = s
                    target.alpha = startAlpha * (1f - t)
                    try {
                        if (root.isAttachedToWindow) wm.updateViewLayout(root, lp)
                    } catch (_: Exception) {
                    }
                }
                addListener(object : AnimatorListenerAdapter() {
                    override fun onAnimationCancel(animation: Animator) {
                        cancelled = true
                    }

                    override fun onAnimationEnd(animation: Animator) {
                        if (!cancelled && isHiding && rootView === root) {
                            removeViewNow(root)
                        }
                    }
                })
                start()
            }
        } else {
            val startScale = target.scaleX.coerceIn(COMPACT_MIN_SCALE, 1f)
            val startAlpha = target.alpha.coerceIn(0f, 1f)
            target.pivotX = (target.width / 2f).coerceAtLeast(0f)
            target.pivotY = (target.height / 2f).coerceAtLeast(0f)

            ValueAnimator.ofFloat(0f, 1f).apply {
                duration = COMPACT_EXIT_MS
                interpolator = AccelerateInterpolator(1.3f)
                addUpdateListener { anim ->
                    if (rootView !== root || !isHiding) return@addUpdateListener
                    val t = anim.animatedValue as Float
                    val s = startScale + (COMPACT_MIN_SCALE - startScale) * t
                    target.scaleX = s
                    target.scaleY = s
                    target.alpha = startAlpha * (1f - t)
                }
                addListener(object : AnimatorListenerAdapter() {
                    override fun onAnimationCancel(animation: Animator) {
                        cancelled = true
                    }

                    override fun onAnimationEnd(animation: Animator) {
                        if (!cancelled && isHiding && rootView === root) {
                            removeViewNow(root)
                        }
                    }
                })
                start()
            }
        }
    }

    private fun showStatus(msg: String, colorRes: Int, durationMs: Long = 2200L) {
        val tv = rootView?.findViewById<TextView>(R.id.tvSysFloatStatus) ?: return
        mainHandler.removeCallbacks(hideStatusRunnable)
        tv.text = msg
        tv.setTextColor(ContextCompat.getColor(context, colorRes))
        tv.visibility = View.VISIBLE
        mainHandler.postDelayed(hideStatusRunnable, durationMs)
    }

    private fun applyProfile(dev: GateDeviceProfile?) {
        val v = rootView ?: return
        val ch1Label = dev?.ch1Label ?: "大门"
        val ch2Label = dev?.ch2Label ?: "单扇门"
        val ch1Icon = GateIconCatalog.resolveResId(dev?.ch1Icon, 1)
        val ch2Icon = GateIconCatalog.resolveResId(dev?.ch2Icon, 2)
        val ch1Style = dev?.ch1Style ?: ButtonCircleStyle.WHITE
        val ch2Style = dev?.ch2Style ?: ButtonCircleStyle.WHITE

        // Ball icon: crisp transparent MJGate twin-gate app logo (never the iron gate icon)
        v.findViewById<ImageView>(R.id.ivSysFloatBallIcon).apply {
            setImageResource(R.drawable.ic_mjgate_logo)
            imageTintList = ColorStateList.valueOf(ContextCompat.getColor(context, R.color.mj_white))
        }
        val secondaryTint = ColorStateList.valueOf(ContextCompat.getColor(context, R.color.mj_text_secondary))
        v.findViewById<ImageView>(R.id.ivSysFloatCollapseIcon).imageTintList = secondaryTint
        v.findViewById<ImageView>(R.id.ivIslandCollapseIcon).imageTintList = secondaryTint

        // Side capsule
        v.findViewById<TextView>(R.id.tvSysFloatCh1).text = ch1Label
        v.findViewById<TextView>(R.id.tvSysFloatCh2).text = ch2Label
        val capBg1 = v.findViewById<FrameLayout>(R.id.bgSysFloatCh1)
        val capIv1 = v.findViewById<ImageView>(R.id.ivSysFloatCh1Icon)
        val capBg2 = v.findViewById<FrameLayout>(R.id.bgSysFloatCh2)
        val capIv2 = v.findViewById<ImageView>(R.id.ivSysFloatCh2Icon)
        val islBg1 = v.findViewById<FrameLayout>(R.id.bgIslandCh1)
        val islIv1 = v.findViewById<ImageView>(R.id.ivIslandCh1Icon)
        val islBg2 = v.findViewById<FrameLayout>(R.id.bgIslandCh2)
        val islIv2 = v.findViewById<ImageView>(R.id.ivIslandCh2Icon)
        GateButtonFeedback.cancelAll(capBg1, capBg2, islBg1, islBg2)

        capIv1.setImageResource(ch1Icon)
        applyCircleStyle(capBg1, capIv1, ch1Style)

        capIv2.setImageResource(ch2Icon)
        applyCircleStyle(capBg2, capIv2, ch2Style)

        // Top-center Dynamic Island
        v.findViewById<TextView>(R.id.tvIslandCh1).text = ch1Label
        v.findViewById<TextView>(R.id.tvIslandCh2).text = ch2Label
        islIv1.setImageResource(ch1Icon)
        applyCircleStyle(islBg1, islIv1, ch1Style)

        islIv2.setImageResource(ch2Icon)
        applyCircleStyle(islBg2, islIv2, ch2Style)
    }

    private fun applySizing() {
        val v = rootView ?: return
        val ballDp = prefs.floatingBallSizeDp
        val btnDp = prefs.floatingButtonSizeDp
        val scale = prefs.floatingExpandedScalePct / 100f

        // 1. Collapsed ball
        val ballPx = UiHelpers.dp(context, ballDp)
        val ballIconPx = (ballPx * 0.54f).toInt().coerceAtLeast(UiHelpers.dp(context, 18))
        v.findViewById<FrameLayout>(R.id.sysFloatBall).apply {
            layoutParams = layoutParams.apply {
                width = ballPx
                height = ballPx
            }
        }
        v.findViewById<ImageView>(R.id.ivSysFloatBallIcon).apply {
            layoutParams = layoutParams.apply {
                width = ballIconPx
                height = ballIconPx
            }
        }

        // 2. Button circles & icons (scaled cleanly for both Capsule & Dynamic Island)
        val capCirclePx = UiHelpers.dp(context, (btnDp * 0.85f).toInt().coerceIn(36, 80))
        val capIconPx = (capCirclePx * 0.60f).toInt().coerceAtLeast(UiHelpers.dp(context, 20))
        val capTextSp = (11f * (0.75f + 0.25f * scale)).coerceIn(10f, 16f)

        listOf(
            Triple(R.id.bgSysFloatCh1, R.id.ivSysFloatCh1Icon, R.id.tvSysFloatCh1),
            Triple(R.id.bgSysFloatCh2, R.id.ivSysFloatCh2Icon, R.id.tvSysFloatCh2)
        ).forEach { (bgId, ivId, tvId) ->
            v.findViewById<FrameLayout>(bgId).apply {
                layoutParams = layoutParams.apply { width = capCirclePx; height = capCirclePx }
            }
            v.findViewById<ImageView>(ivId).apply {
                layoutParams = layoutParams.apply { width = capIconPx; height = capIconPx }
            }
            v.findViewById<TextView>(tvId).setTextSize(TypedValue.COMPLEX_UNIT_SP, capTextSp)
        }

        // Vertical centered Island slots: large icon circle on top, smaller label below, equal symmetrical widths
        val islCirclePx = UiHelpers.dp(context, (btnDp * (0.82f + 0.22f * scale)).toInt().coerceIn(42, 100))
        val islIconPx = (islCirclePx * 0.62f).toInt().coerceAtLeast(UiHelpers.dp(context, 24))
        val islTextSp = (13f * (0.80f + 0.20f * scale)).coerceIn(11f, 18f)
        val islPadH = UiHelpers.dp(context, (14 * scale).toInt().coerceIn(10, 26))
        val islPadTop = UiHelpers.dp(context, (12 * scale).toInt().coerceIn(8, 22))
        val islPadBot = UiHelpers.dp(context, (10 * scale).toInt().coerceIn(7, 18))
        val targetBtnW = minOf(
            maxOf(
                islCirclePx + islPadH * 2,
                UiHelpers.dp(context, (104 * scale).toInt().coerceIn(88, 200))
            ),
            (screenWidth() * 0.42f).toInt().coerceAtLeast(UiHelpers.dp(context, 88))
        )

        listOf(
            Triple(R.id.btnIslandCh1, R.id.bgIslandCh1, R.id.ivIslandCh1Icon) to R.id.tvIslandCh1,
            Triple(R.id.btnIslandCh2, R.id.bgIslandCh2, R.id.ivIslandCh2Icon) to R.id.tvIslandCh2
        ).forEach { (ids, tvId) ->
            v.findViewById<View>(ids.first).apply {
                layoutParams = layoutParams.apply { width = targetBtnW }
                setPadding(islPadH, islPadTop, islPadH, islPadBot)
            }
            v.findViewById<FrameLayout>(ids.second).apply {
                layoutParams = layoutParams.apply { width = islCirclePx; height = islCirclePx }
            }
            v.findViewById<ImageView>(ids.third).apply {
                layoutParams = layoutParams.apply { width = islIconPx; height = islIconPx }
            }
            v.findViewById<TextView>(tvId).setTextSize(TypedValue.COMPLEX_UNIT_SP, islTextSp)
        }

        // Dynamic Island container padding (symmetrical left/right, balanced top/bottom)
        val islandPadH = UiHelpers.dp(context, (12 * scale).toInt().coerceIn(8, 22))
        val islandPadTop = UiHelpers.dp(context, (12 * scale).toInt().coerceIn(8, 20))
        val islandPadBot = UiHelpers.dp(context, (10 * scale).toInt().coerceIn(7, 16))
        v.findViewById<View>(R.id.sysFloatIsland).setPadding(
            islandPadH,
            islandPadTop,
            islandPadH,
            islandPadBot
        )

        // Configurable capsule-framed collapse pill (unified across Dynamic Island & Side Capsule)
        // Only the inner chevron icon rotates; the capsule container stays horizontal.
        val collapseH = UiHelpers.dp(context, prefs.floatingCollapseHeightDp)
        val collapseGap = UiHelpers.dp(context, prefs.floatingCollapseGapDp)
        val chevronSz = (collapseH * 0.54f).toInt().coerceIn(UiHelpers.dp(context, 16), UiHelpers.dp(context, 28))
        listOf(
            R.id.btnIslandCollapse to R.id.ivIslandCollapseIcon,
            R.id.btnSysFloatCollapse to R.id.ivSysFloatCollapseIcon
        ).forEach { (containerId, iconId) ->
            v.findViewById<View>(containerId).apply {
                layoutParams = (layoutParams as android.view.ViewGroup.MarginLayoutParams).apply {
                    width = android.view.ViewGroup.LayoutParams.MATCH_PARENT
                    height = collapseH
                    topMargin = collapseGap
                }
            }
            v.findViewById<ImageView>(iconId).apply {
                layoutParams = layoutParams.apply {
                    width = chevronSz
                    height = chevronSz
                }
            }
        }
        v.requestLayout()
    }

    private fun applyCircleStyle(bg: FrameLayout, icon: ImageView, style: ButtonCircleStyle) {
        val isWhite = (style == ButtonCircleStyle.WHITE)
        bg.setBackgroundResource(if (isWhite) R.drawable.bg_circle_white else R.drawable.bg_circle_tonal)
        val tintRes = if (isWhite) R.color.mj_on_white else R.color.mj_text_primary
        icon.imageTintList = ColorStateList.valueOf(ContextCompat.getColor(context, tintRes))
    }

    private fun resetSurfaceTransforms(root: View) {
        listOf(R.id.sysFloatBall, R.id.sysFloatExpanded, R.id.sysFloatIsland).forEach { id ->
            root.findViewById<View>(id)?.apply {
                animate().cancel()
                alpha = 1f
                scaleX = 1f
                scaleY = 1f
                translationY = 0f
            }
        }
    }

    private fun setExpanded(expand: Boolean, animate: Boolean = true) {
        val v = rootView ?: return
        val lp = params ?: return
        snapAnimator?.cancel()
        snapAnimator = null
        mainHandler.removeCallbacks(autoCollapseRunnable)

        val ball = v.findViewById<View>(R.id.sysFloatBall)
        val capsule = v.findViewById<View>(R.id.sysFloatExpanded)
        val island = v.findViewById<View>(R.id.sysFloatIsland)
        val useIsland = prefs.floatingExpandStyle == AppPreferences.EXPAND_ISLAND

        if (!animate || isHiding) {
            isCollapsing = false
            expanded = expand
            resetSurfaceTransforms(v)
            ball.visibility = if (expand) View.GONE else View.VISIBLE
            capsule.visibility = if (expand && !useIsland) View.VISIBLE else View.GONE
            island.visibility = if (expand && useIsland) View.VISIBLE else View.GONE
            updateWindowFlagsForState(isExpanded = expand)
            if (expand) {
                positionExpandedView()
                scheduleAutoCollapseIfEnabled(IDLE_COLLAPSE_MS)
            } else {
                updateCollapsedPosition()
            }
            if (!v.isAttachedToWindow) {
                v.post {
                    if (rootView === v && v.isAttachedToWindow) {
                        if (expanded) positionExpandedView() else updateCollapsedPosition()
                    }
                }
            }
            if (lp.width == -99) return
            return
        }

        if (expand) {
            isCollapsing = false
            expanded = true
            resetSurfaceTransforms(v)
            ball.visibility = View.GONE
            capsule.visibility = if (!useIsland) View.VISIBLE else View.GONE
            island.visibility = if (useIsland) View.VISIBLE else View.GONE
            updateWindowFlagsForState(isExpanded = true)
            positionExpandedView()

            val target = if (useIsland) island else capsule
            target.pivotX = (target.width / 2f).takeIf { it > 0f } ?: UiHelpers.dp(context, 120).toFloat()
            target.pivotY = if (useIsland) 0f else (target.height / 2f).coerceAtLeast(0f)
            target.alpha = 0f
            target.scaleX = if (useIsland) 0.84f else 0.86f
            target.scaleY = if (useIsland) 0.84f else 0.86f
            target.translationY = if (useIsland) -UiHelpers.dp(context, 18).toFloat() else 0f
            target.animate()
                .alpha(1f)
                .scaleX(1f)
                .scaleY(1f)
                .translationY(0f)
                .setDuration(200L)
                .setInterpolator(DecelerateInterpolator(1.5f))
                .withEndAction {
                    if (rootView === v && expanded && !isHiding && !isCollapsing) {
                        target.alpha = 1f
                        target.scaleX = 1f
                        target.scaleY = 1f
                        target.translationY = 0f
                    }
                }
                .start()
            scheduleAutoCollapseIfEnabled(IDLE_COLLAPSE_MS)
        } else {
            if (!expanded && ball.visibility == View.VISIBLE && !isCollapsing) {
                updateCollapsedPosition()
                return
            }
            if (isCollapsing) return
            val exiting = when {
                island.visibility == View.VISIBLE -> island
                capsule.visibility == View.VISIBLE -> capsule
                else -> null
            }
            if (exiting == null) {
                isCollapsing = false
                expanded = false
                resetSurfaceTransforms(v)
                ball.visibility = View.VISIBLE
                updateWindowFlagsForState(isExpanded = false)
                updateCollapsedPosition()
                return
            }

            isCollapsing = true
            expanded = false
            val exitingIsland = (exiting === island)
            exiting.animate().cancel()
            ball.animate().cancel()
            exiting.pivotX = (exiting.width / 2f).takeIf { it > 0f } ?: UiHelpers.dp(context, 120).toFloat()
            exiting.pivotY = if (exitingIsland) 0f else (exiting.height / 2f).coerceAtLeast(0f)
            exiting.animate()
                .alpha(0f)
                .scaleX(0.80f)
                .scaleY(0.80f)
                .translationY(if (exitingIsland) -UiHelpers.dp(context, 18).toFloat() else 0f)
                .setDuration(180L)
                .setInterpolator(AccelerateInterpolator(1.3f))
                .withEndAction {
                    if (rootView !== v || isHiding || expanded || !isCollapsing) {
                        return@withEndAction
                    }
                    isCollapsing = false
                    exiting.alpha = 1f
                    exiting.scaleX = 1f
                    exiting.scaleY = 1f
                    exiting.translationY = 0f
                    island.visibility = View.GONE
                    capsule.visibility = View.GONE

                    ball.visibility = View.VISIBLE
                    ball.alpha = 0f
                    ball.scaleX = 0.65f
                    ball.scaleY = 0.65f
                    ball.translationY = 0f
                    updateWindowFlagsForState(isExpanded = false)
                    updateCollapsedPosition()
                    ball.animate()
                        .alpha(1f)
                        .scaleX(1f)
                        .scaleY(1f)
                        .setDuration(190L)
                        .setInterpolator(DecelerateInterpolator(1.5f))
                        .withEndAction {
                            if (rootView === v && !expanded && !isHiding) {
                                ball.alpha = 1f
                                ball.scaleX = 1f
                                ball.scaleY = 1f
                            }
                        }
                        .start()
                }
                .start()
        }
    }

    private fun updateWindowFlagsForState(isExpanded: Boolean) {
        val lp = params ?: return
        var flags = WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
            WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS
        if (isExpanded && !prefs.floatingKeepExpanded) {
            flags = flags or WindowManager.LayoutParams.FLAG_WATCH_OUTSIDE_TOUCH
        }
        lp.flags = flags
    }

    private fun positionExpandedView() {
        val v = rootView ?: return
        val lp = params ?: return
        val screenH = screenHeight()
        if (prefs.floatingExpandStyle == AppPreferences.EXPAND_ISLAND) {
            lp.gravity = Gravity.TOP or Gravity.CENTER_HORIZONTAL
            lp.x = 0
            lp.y = UiHelpers.dp(context, prefs.floatingIslandTopMarginDp)
                .coerceIn(0, (screenH / 2).coerceAtLeast(16))
        } else {
            val edgePad = UiHelpers.dp(context, EDGE_MARGIN_DP)
            val sideRight = prefs.floatingSideRight
            val collapseIcon = v.findViewById<ImageView>(R.id.ivSysFloatCollapseIcon)
            collapseIcon.rotation = if (sideRight) 0f else 180f
            lp.gravity = Gravity.TOP or if (sideRight) Gravity.END else Gravity.START
            lp.x = edgePad
            lp.y = (screenH * prefs.floatingPosYRatio).toInt()
                .coerceIn(UiHelpers.dp(context, 36), (screenH - UiHelpers.dp(context, 84)).coerceAtLeast(36))
        }
        try {
            if (v.isAttachedToWindow) wm.updateViewLayout(v, lp)
        } catch (_: Exception) {
        }
    }

    private fun updateCollapsedPosition() {
        val v = rootView ?: return
        val lp = params ?: return
        val screenH = screenHeight()
        val edgePad = UiHelpers.dp(context, EDGE_MARGIN_DP)
        val sideRight = prefs.floatingSideRight
        lp.gravity = Gravity.TOP or if (sideRight) Gravity.END else Gravity.START
        lp.x = edgePad
        lp.y = (screenH * prefs.floatingPosYRatio).toInt()
            .coerceIn(UiHelpers.dp(context, 36), (screenH - UiHelpers.dp(context, 84)).coerceAtLeast(36))
        try {
            if (v.isAttachedToWindow) wm.updateViewLayout(v, lp)
        } catch (_: Exception) {
        }
    }

    private fun scheduleAutoCollapseIfEnabled(delayMs: Long) {
        mainHandler.removeCallbacks(autoCollapseRunnable)
        if (!prefs.floatingKeepExpanded) {
            mainHandler.postDelayed(autoCollapseRunnable, delayMs)
        }
    }

    private fun createLayoutParamsForState(initialExpanded: Boolean): WindowManager.LayoutParams {
        val type = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
        } else {
            @Suppress("DEPRECATION")
            WindowManager.LayoutParams.TYPE_PHONE
        }
        val screenH = screenHeight()
        val useIsland = initialExpanded && prefs.floatingExpandStyle == AppPreferences.EXPAND_ISLAND
        var flags = WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
            WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS
        if (initialExpanded && !prefs.floatingKeepExpanded) {
            flags = flags or WindowManager.LayoutParams.FLAG_WATCH_OUTSIDE_TOUCH
        }

        return WindowManager.LayoutParams(
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.WRAP_CONTENT,
            type,
            flags,
            PixelFormat.TRANSLUCENT
        ).apply {
            if (useIsland) {
                gravity = Gravity.TOP or Gravity.CENTER_HORIZONTAL
                x = 0
                y = UiHelpers.dp(context, prefs.floatingIslandTopMarginDp)
                    .coerceIn(0, (screenH / 2).coerceAtLeast(16))
            } else {
                val edgePad = UiHelpers.dp(context, EDGE_MARGIN_DP)
                val sideRight = prefs.floatingSideRight
                gravity = Gravity.TOP or if (sideRight) Gravity.END else Gravity.START
                x = edgePad
                y = (screenH * prefs.floatingPosYRatio).toInt()
                    .coerceIn(UiHelpers.dp(context, 36), (screenH - UiHelpers.dp(context, 84)).coerceAtLeast(36))
            }
        }
    }

    private fun tryAddViewWithFallback(view: View, lp: WindowManager.LayoutParams): Boolean {
        return try {
            wm.addView(view, lp)
            true
        } catch (_: Exception) {
            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) {
                try {
                    @Suppress("DEPRECATION")
                    lp.type = WindowManager.LayoutParams.TYPE_SYSTEM_ALERT
                    wm.addView(view, lp)
                    true
                } catch (_: Exception) {
                    false
                }
            } else {
                false
            }
        }
    }

    private fun createDragTouchListener(expandOnTap: Boolean): View.OnTouchListener {
        var downRawX = 0f
        var downRawY = 0f
        var startLeftX = 0
        var startY = 0
        var dragging = false

        return View.OnTouchListener { v, ev ->
            val root = rootView ?: return@OnTouchListener false
            val lp = params ?: return@OnTouchListener false
            val screenW = screenWidth()
            val screenH = screenHeight()
            val dragWidth = root.width.takeIf { it > 0 } ?: UiHelpers.dp(context, prefs.floatingBallSizeDp)
            val dragHeight = root.height.takeIf { it > 0 } ?: UiHelpers.dp(context, prefs.floatingBallSizeDp)
            val edgePad = UiHelpers.dp(context, EDGE_MARGIN_DP)

            when (ev.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    snapAnimator?.cancel()
                    downRawX = ev.rawX
                    downRawY = ev.rawY
                    startLeftX = if ((lp.gravity and Gravity.END) == Gravity.END) {
                        (screenW - dragWidth - lp.x).coerceAtLeast(0)
                    } else {
                        lp.x
                    }
                    startY = lp.y
                    dragging = false
                    true
                }
                MotionEvent.ACTION_MOVE -> {
                    val dx = ev.rawX - downRawX
                    val dy = ev.rawY - downRawY
                    if (!dragging && hypot(dx.toDouble(), dy.toDouble()) > touchSlop) {
                        dragging = true
                        lp.gravity = Gravity.TOP or Gravity.START
                    }
                    if (dragging) {
                        val maxLeft = (screenW - dragWidth).coerceAtLeast(0)
                        val maxTop = (screenH - dragHeight - UiHelpers.dp(context, 24)).coerceAtLeast(0)
                        lp.x = (startLeftX + dx).toInt().coerceIn(0, maxLeft)
                        lp.y = (startY + dy).toInt().coerceIn(UiHelpers.dp(context, 24), maxTop)
                        try {
                            wm.updateViewLayout(root, lp)
                        } catch (_: Exception) {
                        }
                    }
                    true
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    if (dragging) {
                        val curLeft = lp.x
                        val snapRight = (curLeft + dragWidth / 2) >= (screenW / 2)
                        val targetLeft = if (snapRight) (screenW - dragWidth - edgePad).coerceAtLeast(0) else edgePad
                        prefs.floatingSideRight = snapRight
                        prefs.floatingPosYRatio = (lp.y.toFloat() / screenH.coerceAtLeast(1)).coerceIn(0.05f, 0.90f)
                        animateSnapToEdge(root, lp, curLeft, targetLeft, snapRight, edgePad)
                    } else if (expandOnTap) {
                        UiHelpers.hapticTap(v)
                        setExpanded(true, animate = true)
                    }
                    true
                }
                else -> false
            }
        }
    }

    private fun animateSnapToEdge(
        root: View,
        lp: WindowManager.LayoutParams,
        fromLeft: Int,
        toLeft: Int,
        snapRight: Boolean,
        edgePad: Int
    ) {
        snapAnimator?.cancel()
        snapAnimator = ValueAnimator.ofInt(fromLeft, toLeft).apply {
            duration = 170L
            interpolator = DecelerateInterpolator()
            addUpdateListener { anim ->
                val v = rootView ?: return@addUpdateListener
                if (v !== root) return@addUpdateListener
                lp.x = anim.animatedValue as Int
                try {
                    if (v.isAttachedToWindow) wm.updateViewLayout(v, lp)
                } catch (_: Exception) {
                }
            }
            addListener(object : AnimatorListenerAdapter() {
                override fun onAnimationEnd(animation: Animator) {
                    val v = rootView ?: return
                    if (v !== root) return
                    lp.gravity = Gravity.TOP or if (snapRight) Gravity.END else Gravity.START
                    lp.x = edgePad
                    try {
                        if (v.isAttachedToWindow) wm.updateViewLayout(v, lp)
                    } catch (_: Exception) {
                    }
                }
            })
            start()
        }
    }

    private fun screenWidth(): Int = context.resources.displayMetrics.widthPixels.coerceAtLeast(1)
    private fun screenHeight(): Int = context.resources.displayMetrics.heightPixels.coerceAtLeast(1)

    companion object {
        private const val EDGE_MARGIN_DP = 10
        private const val IDLE_COLLAPSE_MS = 5000L
        private const val POST_TRIGGER_COLLAPSE_MS = 900L
        private const val OFFSCREEN_START_DP = 76
        private const val ISLAND_MIN_SCALE = 0.68f
        private const val COMPACT_MIN_SCALE = 0.72f
        private const val ISLAND_ENTER_MS = 260L
        private const val ISLAND_EXIT_MS = 220L
        private const val COMPACT_ENTER_MS = 220L
        private const val COMPACT_EXIT_MS = 190L
    }
}
