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
    private val onTriggerChannel: (ch: Int) -> Unit
) {
    private val wm = context.getSystemService(Context.WINDOW_SERVICE) as WindowManager
    private val mainHandler = Handler(Looper.getMainLooper())
    private val touchSlop = ViewConfiguration.get(context).scaledTouchSlop

    private var rootView: View? = null
    private var params: WindowManager.LayoutParams? = null
    private var expanded = false
    private var snapAnimator: ValueAnimator? = null
    private var activeProfile: GateDeviceProfile? = null

    private val autoCollapseRunnable = Runnable { setExpanded(false) }
    private val hideStatusRunnable = Runnable {
        rootView?.findViewById<TextView>(R.id.tvSysFloatStatus)?.visibility = View.GONE
    }

    fun isShowing(): Boolean = rootView != null

    fun canDrawOverlays(): Boolean = try {
        Build.VERSION.SDK_INT < Build.VERSION_CODES.M || Settings.canDrawOverlays(context)
    } catch (_: Exception) {
        false
    }

    @SuppressLint("ClickableViewAccessibility")
    fun show(profile: GateDeviceProfile?) {
        activeProfile = profile
        if (!canDrawOverlays()) return
        if (rootView != null) {
            applyProfile(profile)
            applySizing()
            return
        }

        val themedContext = ContextThemeWrapper(context, R.style.Theme_MJGate)
        val view = try {
            LayoutInflater.from(themedContext).inflate(R.layout.overlay_floating_ball, null)
        } catch (_: Exception) {
            return
        }
        val initialExpanded = prefs.floatingKeepExpanded
        val lp = createLayoutParamsForState(initialExpanded)

        // Pre-apply visibility matching initialExpanded BEFORE addView so the first frame
        // never flashes the collapsed side ball when launching straight into Dynamic Island.
        val useIsland = prefs.floatingExpandStyle == AppPreferences.EXPAND_ISLAND
        view.findViewById<View>(R.id.sysFloatBall).visibility = if (initialExpanded) View.GONE else View.VISIBLE
        view.findViewById<View>(R.id.sysFloatExpanded).visibility =
            if (initialExpanded && !useIsland) View.VISIBLE else View.GONE
        view.findViewById<View>(R.id.sysFloatIsland).visibility =
            if (initialExpanded && useIsland) View.VISIBLE else View.GONE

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

        view.findViewById<ImageButton>(R.id.btnSysFloatCollapse).setOnClickListener {
            UiHelpers.hapticTap(it)
            setExpanded(false)
        }
        view.findViewById<ImageButton>(R.id.btnIslandCollapse).setOnClickListener {
            UiHelpers.hapticTap(it)
            setExpanded(false)
        }

        val clickCh1 = View.OnClickListener {
            UiHelpers.hapticTap(it)
            showStatus("正在触发...", R.color.mj_text_secondary)
            scheduleAutoCollapseIfEnabled(IDLE_COLLAPSE_MS)
            onTriggerChannel(1)
        }
        val clickCh2 = View.OnClickListener {
            UiHelpers.hapticTap(it)
            showStatus("正在触发...", R.color.mj_text_secondary)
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
            applyProfile(profile)
            applySizing()
            setExpanded(initialExpanded, animate = false)
            // Belt-and-suspenders re-sync once WindowManager finishes attaching (fixes Sofia 6.0.1 left offset).
            view.post {
                if (rootView === view && view.isAttachedToWindow) {
                    if (expanded) positionExpandedView() else updateCollapsedPosition()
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

    fun showTriggerResult(ok: Boolean, msg: String) {
        if (rootView == null) return
        val colorRes = if (ok) R.color.mj_dot_online else R.color.mj_danger_coral
        showStatus(msg, colorRes)
        if (expanded) {
            scheduleAutoCollapseIfEnabled(if (ok) POST_TRIGGER_COLLAPSE_MS else IDLE_COLLAPSE_MS)
        }
    }

    fun hide() {
        mainHandler.removeCallbacks(autoCollapseRunnable)
        mainHandler.removeCallbacks(hideStatusRunnable)
        snapAnimator?.cancel()
        snapAnimator = null
        val v = rootView ?: return
        rootView = null
        params = null
        expanded = false
        try {
            wm.removeViewImmediate(v)
        } catch (_: Exception) {
            try {
                wm.removeView(v)
            } catch (_: Exception) {
            }
        }
    }

    private fun showStatus(msg: String, colorRes: Int) {
        val tv = rootView?.findViewById<TextView>(R.id.tvSysFloatStatus) ?: return
        mainHandler.removeCallbacks(hideStatusRunnable)
        tv.text = msg
        tv.setTextColor(ContextCompat.getColor(context, colorRes))
        tv.visibility = View.VISIBLE
        mainHandler.postDelayed(hideStatusRunnable, 2200L)
    }

    private fun applyProfile(dev: GateDeviceProfile?) {
        val v = rootView ?: return
        val ch1Label = dev?.ch1Label ?: "大门"
        val ch2Label = dev?.ch2Label ?: "单扇门"
        val ch1Icon = GateIconCatalog.resolveResId(dev?.ch1Icon, 1)
        val ch2Icon = GateIconCatalog.resolveResId(dev?.ch2Icon, 2)
        val ch1Style = dev?.ch1Style ?: ButtonCircleStyle.WHITE
        val ch2Style = dev?.ch2Style ?: ButtonCircleStyle.WHITE

        // Ball icon
        v.findViewById<ImageView>(R.id.ivSysFloatBallIcon).apply {
            setImageResource(ch1Icon)
            imageTintList = ColorStateList.valueOf(ContextCompat.getColor(context, R.color.mj_white))
        }
        val secondaryTint = ColorStateList.valueOf(ContextCompat.getColor(context, R.color.mj_text_secondary))
        v.findViewById<ImageButton>(R.id.btnSysFloatCollapse).imageTintList = secondaryTint
        v.findViewById<ImageButton>(R.id.btnIslandCollapse).imageTintList = secondaryTint

        // Side capsule
        v.findViewById<TextView>(R.id.tvSysFloatCh1).text = ch1Label
        v.findViewById<TextView>(R.id.tvSysFloatCh2).text = ch2Label
        val capBg1 = v.findViewById<FrameLayout>(R.id.bgSysFloatCh1)
        val capIv1 = v.findViewById<ImageView>(R.id.ivSysFloatCh1Icon)
        capIv1.setImageResource(ch1Icon)
        applyCircleStyle(capBg1, capIv1, ch1Style)

        val capBg2 = v.findViewById<FrameLayout>(R.id.bgSysFloatCh2)
        val capIv2 = v.findViewById<ImageView>(R.id.ivSysFloatCh2Icon)
        capIv2.setImageResource(ch2Icon)
        applyCircleStyle(capBg2, capIv2, ch2Style)

        // Top-center Dynamic Island
        v.findViewById<TextView>(R.id.tvIslandCh1).text = ch1Label
        v.findViewById<TextView>(R.id.tvIslandCh2).text = ch2Label
        val islBg1 = v.findViewById<FrameLayout>(R.id.bgIslandCh1)
        val islIv1 = v.findViewById<ImageView>(R.id.ivIslandCh1Icon)
        islIv1.setImageResource(ch1Icon)
        applyCircleStyle(islBg1, islIv1, ch1Style)

        val islBg2 = v.findViewById<FrameLayout>(R.id.bgIslandCh2)
        val islIv2 = v.findViewById<ImageView>(R.id.ivIslandCh2Icon)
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
        val ballIconPx = (ballPx * 0.48f).toInt().coerceAtLeast(UiHelpers.dp(context, 16))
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
        val capIconPx = (capCirclePx * 0.50f).toInt().coerceAtLeast(UiHelpers.dp(context, 16))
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

        val islCirclePx = UiHelpers.dp(context, (btnDp * (0.78f + 0.22f * scale)).toInt().coerceIn(38, 96))
        val islIconPx = (islCirclePx * 0.50f).toInt().coerceAtLeast(UiHelpers.dp(context, 18))
        val islTextSp = (15f * scale).coerceIn(13f, 24f)
        val islPadH = UiHelpers.dp(context, (12 * scale).toInt().coerceIn(8, 24))
        val islPadV = UiHelpers.dp(context, (8 * scale).toInt().coerceIn(6, 18))
        val islBtnMinW = UiHelpers.dp(context, (118 * scale).toInt().coerceIn(96, 220))
        val screenMaxBtnW = ((screenWidth() * 0.40f).toInt()).coerceAtLeast(islBtnMinW)

        listOf(
            Triple(R.id.btnIslandCh1, R.id.bgIslandCh1, R.id.ivIslandCh1Icon) to R.id.tvIslandCh1,
            Triple(R.id.btnIslandCh2, R.id.bgIslandCh2, R.id.ivIslandCh2Icon) to R.id.tvIslandCh2
        ).forEach { (ids, tvId) ->
            v.findViewById<View>(ids.first).apply {
                minimumWidth = minOf(islBtnMinW, screenMaxBtnW)
                setPadding(islPadH, islPadV, islPadH + UiHelpers.dp(context, 4), islPadV)
            }
            v.findViewById<FrameLayout>(ids.second).apply {
                layoutParams = layoutParams.apply { width = islCirclePx; height = islCirclePx }
            }
            v.findViewById<ImageView>(ids.third).apply {
                layoutParams = layoutParams.apply { width = islIconPx; height = islIconPx }
            }
            v.findViewById<TextView>(tvId).setTextSize(TypedValue.COMPLEX_UNIT_SP, islTextSp)
        }

        // Dynamic Island container padding
        val islandPadH = UiHelpers.dp(context, (12 * scale).toInt().coerceIn(8, 22))
        val islandPadV = UiHelpers.dp(context, (10 * scale).toInt().coerceIn(7, 18))
        v.findViewById<View>(R.id.sysFloatIsland).setPadding(
            islandPadH,
            islandPadV,
            (islandPadH * 0.7f).toInt().coerceAtLeast(UiHelpers.dp(context, 6)),
            islandPadV
        )

        val collapsePx = UiHelpers.dp(context, (34 * scale).toInt().coerceIn(30, 52))
        v.findViewById<View>(R.id.btnIslandCollapse).apply {
            layoutParams = layoutParams.apply { width = collapsePx; height = collapsePx + UiHelpers.dp(context, 8) }
        }
        v.requestLayout()
    }

    private fun applyCircleStyle(bg: FrameLayout, icon: ImageView, style: ButtonCircleStyle) {
        val isWhite = (style == ButtonCircleStyle.WHITE)
        bg.setBackgroundResource(if (isWhite) R.drawable.bg_circle_white else R.drawable.bg_circle_tonal)
        val tintRes = if (isWhite) R.color.mj_on_white else R.color.mj_text_primary
        icon.imageTintList = ColorStateList.valueOf(ContextCompat.getColor(context, tintRes))
    }

    private fun setExpanded(expand: Boolean, animate: Boolean = true) {
        val v = rootView ?: return
        val lp = params ?: return
        snapAnimator?.cancel()
        snapAnimator = null
        expanded = expand
        mainHandler.removeCallbacks(autoCollapseRunnable)

        val ball = v.findViewById<View>(R.id.sysFloatBall)
        val capsule = v.findViewById<View>(R.id.sysFloatExpanded)
        val island = v.findViewById<View>(R.id.sysFloatIsland)
        val useIsland = prefs.floatingExpandStyle == AppPreferences.EXPAND_ISLAND

        ball.visibility = if (expand) View.GONE else View.VISIBLE
        capsule.visibility = if (expand && !useIsland) View.VISIBLE else View.GONE
        island.visibility = if (expand && useIsland) View.VISIBLE else View.GONE

        updateWindowFlagsForState(isExpanded = expand)
        if (expand) {
            positionExpandedView()
            if (animate) {
                val target = if (useIsland) island else capsule
                target.alpha = 0f
                target.translationY = if (useIsland) -UiHelpers.dp(context, 14).toFloat() else 0f
                target.animate().alpha(1f).translationY(0f).setDuration(160L)
                    .setInterpolator(DecelerateInterpolator()).start()
            }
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

        // Guard unused warning if detached
        if (lp.width == -99) return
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
            val collapseIcon = v.findViewById<ImageButton>(R.id.btnSysFloatCollapse)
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
    }
}
