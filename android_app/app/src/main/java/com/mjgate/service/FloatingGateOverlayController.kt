package com.mjgate.service

import android.animation.ValueAnimator
import android.annotation.SuppressLint
import android.content.Context
import android.content.res.ColorStateList
import android.graphics.PixelFormat
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.provider.Settings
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
 * System-wide Calm Monochrome draggable floating gate ball over all apps (nav/music).
 * - Collapsed: 50dp semi-transparent ball snapped to left/right screen edge (persisted).
 * - Expanded: compact CH1/CH2 capsule honoring custom names, icons, and white/dark circle style.
 * - Auto-collapses 5s after idle or briefly after a trigger completes.
 * - Compatible with API 26+ (TYPE_APPLICATION_OVERLAY) and API 23~25 FYT 6.0.1 (TYPE_PHONE / TYPE_SYSTEM_ALERT).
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
            return
        }

        val themedContext = ContextThemeWrapper(context, R.style.Theme_MJGate)
        val view = try {
            LayoutInflater.from(themedContext).inflate(R.layout.overlay_floating_ball, null)
        } catch (_: Exception) {
            return
        }
        val lp = createLayoutParams()

        view.findViewById<View>(R.id.sysFloatBall).setOnTouchListener(createDragTouchListener(expandOnTap = true))
        view.findViewById<View>(R.id.sysFloatExpanded).setOnTouchListener(createDragTouchListener(expandOnTap = false))
        view.findViewById<ImageButton>(R.id.btnSysFloatCollapse).setOnClickListener {
            UiHelpers.hapticTap(it)
            setExpanded(false)
        }
        view.findViewById<View>(R.id.btnSysFloatCh1).setOnClickListener {
            UiHelpers.hapticTap(it)
            showStatus("正在触发...", R.color.mj_text_secondary)
            scheduleAutoCollapseIfEnabled(IDLE_COLLAPSE_MS)
            onTriggerChannel(1)
        }
        view.findViewById<View>(R.id.btnSysFloatCh2).setOnClickListener {
            UiHelpers.hapticTap(it)
            showStatus("正在触发...", R.color.mj_text_secondary)
            scheduleAutoCollapseIfEnabled(IDLE_COLLAPSE_MS)
            onTriggerChannel(2)
        }

        val attached = tryAddViewWithFallback(view, lp)
        if (attached) {
            rootView = view
            params = lp
            applyProfile(profile)
            setExpanded(prefs.floatingKeepExpanded)
        }
    }

    fun updateProfile(profile: GateDeviceProfile?) {
        activeProfile = profile
        applyProfile(profile)
    }

    fun applyExpandPreference() {
        if (rootView == null) return
        if (prefs.floatingKeepExpanded) {
            if (!expanded) {
                setExpanded(true)
            } else {
                mainHandler.removeCallbacks(autoCollapseRunnable)
            }
        } else if (expanded) {
            scheduleAutoCollapseIfEnabled(IDLE_COLLAPSE_MS)
        }
    }

    fun onConfigurationChanged() {
        val v = rootView ?: return
        val lp = params ?: return
        val screenH = screenHeight()
        val sideRight = prefs.floatingSideRight
        lp.gravity = Gravity.TOP or if (sideRight) Gravity.END else Gravity.START
        lp.x = UiHelpers.dp(context, EDGE_MARGIN_DP)
        lp.y = (screenH * prefs.floatingPosYRatio).toInt()
            .coerceIn(UiHelpers.dp(context, 36), (screenH - UiHelpers.dp(context, 84)).coerceAtLeast(36))
        try {
            if (v.isAttachedToWindow) wm.updateViewLayout(v, lp)
        } catch (_: Exception) {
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

        v.findViewById<ImageView>(R.id.ivSysFloatBallIcon).apply {
            setImageResource(ch1Icon)
            imageTintList = ColorStateList.valueOf(ContextCompat.getColor(context, R.color.mj_white))
        }
        v.findViewById<ImageButton>(R.id.btnSysFloatCollapse).imageTintList =
            ColorStateList.valueOf(ContextCompat.getColor(context, R.color.mj_text_secondary))
        v.findViewById<TextView>(R.id.tvSysFloatCh1).text = ch1Label
        v.findViewById<TextView>(R.id.tvSysFloatCh2).text = ch2Label

        val bg1 = v.findViewById<FrameLayout>(R.id.bgSysFloatCh1)
        val iv1 = v.findViewById<ImageView>(R.id.ivSysFloatCh1Icon)
        iv1.setImageResource(ch1Icon)
        applyCircleStyle(bg1, iv1, ch1Style)

        val bg2 = v.findViewById<FrameLayout>(R.id.bgSysFloatCh2)
        val iv2 = v.findViewById<ImageView>(R.id.ivSysFloatCh2Icon)
        iv2.setImageResource(ch2Icon)
        applyCircleStyle(bg2, iv2, ch2Style)
    }

    private fun applyCircleStyle(bg: FrameLayout, icon: ImageView, style: ButtonCircleStyle) {
        val isWhite = (style == ButtonCircleStyle.WHITE)
        bg.setBackgroundResource(if (isWhite) R.drawable.bg_circle_white else R.drawable.bg_circle_tonal)
        val tintRes = if (isWhite) R.color.mj_on_white else R.color.mj_text_primary
        icon.imageTintList = ColorStateList.valueOf(ContextCompat.getColor(context, tintRes))
    }

    private fun setExpanded(expand: Boolean) {
        val v = rootView ?: return
        val lp = params ?: return
        expanded = expand
        mainHandler.removeCallbacks(autoCollapseRunnable)

        val ball = v.findViewById<View>(R.id.sysFloatBall)
        val capsule = v.findViewById<View>(R.id.sysFloatExpanded)
        val collapseIcon = v.findViewById<ImageButton>(R.id.btnSysFloatCollapse)

        ball.visibility = if (expand) View.GONE else View.VISIBLE
        capsule.visibility = if (expand) View.VISIBLE else View.GONE

        // Snap cleanly to the remembered side so expanding never clips off-screen
        val screenW = screenWidth()
        val edgePad = UiHelpers.dp(context, EDGE_MARGIN_DP)
        val sideRight = prefs.floatingSideRight
        lp.gravity = Gravity.TOP or if (sideRight) Gravity.END else Gravity.START
        lp.x = edgePad
        collapseIcon.rotation = if (sideRight) 0f else 180f

        try {
            if (v.isAttachedToWindow) wm.updateViewLayout(v, lp)
        } catch (_: Exception) {
        }

        if (expand) {
            scheduleAutoCollapseIfEnabled(IDLE_COLLAPSE_MS)
        }
        // Keep compiler happy about screenW if needed on legacy resize
        if (screenW <= 0) return
    }

    private fun scheduleAutoCollapseIfEnabled(delayMs: Long) {
        mainHandler.removeCallbacks(autoCollapseRunnable)
        if (!prefs.floatingKeepExpanded) {
            mainHandler.postDelayed(autoCollapseRunnable, delayMs)
        }
    }

    private fun createLayoutParams(): WindowManager.LayoutParams {
        val type = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
        } else {
            @Suppress("DEPRECATION")
            WindowManager.LayoutParams.TYPE_PHONE
        }
        val edgePad = UiHelpers.dp(context, EDGE_MARGIN_DP)
        val screenH = screenHeight()
        val startY = (screenH * prefs.floatingPosYRatio).toInt()
            .coerceIn(UiHelpers.dp(context, 48), (screenH - UiHelpers.dp(context, 100)).coerceAtLeast(48))
        val sideRight = prefs.floatingSideRight

        return WindowManager.LayoutParams(
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.WRAP_CONTENT,
            type,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or if (sideRight) Gravity.END else Gravity.START
            x = edgePad
            y = startY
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
            val dragWidth = root.width.takeIf { it > 0 } ?: UiHelpers.dp(context, 50)
            val dragHeight = root.height.takeIf { it > 0 } ?: UiHelpers.dp(context, 50)
            val edgePad = UiHelpers.dp(context, EDGE_MARGIN_DP)

            when (ev.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    snapAnimator?.cancel()
                    downRawX = ev.rawX
                    downRawY = ev.rawY
                    // Convert current edge-anchored gravity to absolute left-based X while dragging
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
                        setExpanded(true)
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
            addListener(object : android.animation.AnimatorListenerAdapter() {
                override fun onAnimationEnd(animation: android.animation.Animator) {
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
