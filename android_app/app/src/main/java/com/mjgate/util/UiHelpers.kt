package com.mjgate.util

import android.app.Activity
import android.content.Context
import android.content.res.ColorStateList
import android.graphics.Color
import android.os.Build
import android.text.InputType
import android.text.TextUtils
import android.view.Gravity
import android.view.HapticFeedbackConstants
import android.view.View
import android.view.ViewGroup
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.swiperefreshlayout.widget.SwipeRefreshLayout
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.google.android.material.snackbar.Snackbar
import com.mjgate.R
import com.mjgate.model.ButtonCircleStyle
import com.mjgate.model.GateIconCatalog
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

enum class FeedbackKind {
    SUCCESS,
    INFO,
    WARN,
    ERROR
}

enum class SaveButtonState {
    IDLE,
    SAVING,
    SAVED,
    RETRY
}

class SyncBannerController(
    bannerRoot: View,
    onRetryClick: () -> Unit
) {
    private val dot: View = bannerRoot.findViewById(R.id.vSyncDot)
    private val spinner: ProgressBar = bannerRoot.findViewById(R.id.pbSyncSpinner)
    private val text: TextView = bannerRoot.findViewById(R.id.tvSyncText)
    private val action: TextView = bannerRoot.findViewById(R.id.tvSyncAction)
    private val ctx: Context = bannerRoot.context

    init {
        action.setOnClickListener {
            UiHelpers.hapticTap(it)
            onRetryClick()
        }
    }

    fun showLoading(msg: String = "正在从门控同步...") {
        dot.visibility = View.GONE
        spinner.visibility = View.VISIBLE
        text.text = msg
        text.setTextColor(ContextCompat.getColor(ctx, R.color.mj_text_secondary))
        action.isEnabled = false
        action.alpha = 0.4f
        action.text = "刷新"
    }

    fun showSynced(linkShort: String, latencyMs: Long? = null) {
        spinner.visibility = View.GONE
        dot.visibility = View.VISIBLE
        dot.backgroundTintList = ColorStateList.valueOf(ContextCompat.getColor(ctx, R.color.mj_dot_online))
        val latPart = latencyMs?.takeIf { it >= 0L }?.let { " ${it}ms" }.orEmpty()
        text.text = "已同步最新 · $linkShort$latPart · ${nowHHmmss()}"
        text.setTextColor(ContextCompat.getColor(ctx, R.color.mj_text_secondary))
        action.isEnabled = true
        action.alpha = 1f
        action.text = "刷新"
    }

    fun showCachedError(reason: String) {
        spinner.visibility = View.GONE
        dot.visibility = View.VISIBLE
        dot.backgroundTintList = ColorStateList.valueOf(ContextCompat.getColor(ctx, R.color.mj_warn_amber))
        val compact = reason.replace('\n', ' ').trim()
        text.text = "显示本地缓存 · $compact（下拉刷新）"
        text.setTextColor(ContextCompat.getColor(ctx, R.color.mj_warn_amber))
        action.isEnabled = true
        action.alpha = 1f
        action.text = "重试"
    }

    fun showLocalSaved(msg: String) {
        spinner.visibility = View.GONE
        dot.visibility = View.VISIBLE
        dot.backgroundTintList = ColorStateList.valueOf(ContextCompat.getColor(ctx, R.color.mj_dot_online))
        text.text = "$msg · ${nowHHmmss()}"
        text.setTextColor(ContextCompat.getColor(ctx, R.color.mj_dot_online))
        action.isEnabled = true
        action.alpha = 1f
        action.text = "刷新"
    }

    private fun nowHHmmss(): String =
        SimpleDateFormat("HH:mm:ss", Locale.US).format(Date())
}

object UiHelpers {
    fun applySystemBarInsets(activity: AppCompatActivity, rootView: View) {
        val controller = WindowCompat.getInsetsController(activity.window, rootView)
        controller.isAppearanceLightStatusBars = false
        controller.isAppearanceLightNavigationBars = false

        // Android 6.0.1~10 (API 23~29), especially x86 car head units with custom floating top bars,
        // often fail to dispatch systemBars() insets when decorFitsSystemWindows=false.
        // Keep standard fitsSystemWindows=true on API < 30 and opaque canvas-colored bars;
        // retain full edge-to-edge handling on API 30+ (incl. HyperOS / Android 15).
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) {
            WindowCompat.setDecorFitsSystemWindows(activity.window, true)
            val canvasColor = ContextCompat.getColor(activity, R.color.mj_canvas)
            @Suppress("DEPRECATION")
            activity.window.statusBarColor = canvasColor
            @Suppress("DEPRECATION")
            activity.window.navigationBarColor = canvasColor
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                activity.window.isStatusBarContrastEnforced = false
                activity.window.isNavigationBarContrastEnforced = false
            }
            return
        }

        WindowCompat.setDecorFitsSystemWindows(activity.window, false)
        @Suppress("DEPRECATION")
        activity.window.statusBarColor = Color.TRANSPARENT
        @Suppress("DEPRECATION")
        activity.window.navigationBarColor = Color.TRANSPARENT
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            activity.window.isStatusBarContrastEnforced = false
            activity.window.isNavigationBarContrastEnforced = false
        }

        val initialLeft = rootView.paddingLeft
        val initialTop = rootView.paddingTop
        val initialRight = rootView.paddingRight
        val initialBottom = rootView.paddingBottom

        if (rootView is ScrollView) {
            rootView.clipToPadding = false
        }

        ViewCompat.setOnApplyWindowInsetsListener(rootView) { view, windowInsets ->
            val sys = windowInsets.getInsets(
                WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout()
            )
            val ime = windowInsets.getInsets(WindowInsetsCompat.Type.ime())
            val bottom = maxOf(sys.bottom, ime.bottom)
            view.setPadding(
                initialLeft + sys.left,
                initialTop + sys.top,
                initialRight + sys.right,
                initialBottom + bottom
            )
            windowInsets
        }

        if (rootView.isAttachedToWindow) {
            ViewCompat.requestApplyInsets(rootView)
        } else {
            rootView.addOnAttachStateChangeListener(object : View.OnAttachStateChangeListener {
                override fun onViewAttachedToWindow(v: View) {
                    v.removeOnAttachStateChangeListener(this)
                    ViewCompat.requestApplyInsets(v)
                }

                override fun onViewDetachedFromWindow(v: View) = Unit
            })
        }
    }

    /**
     * Fullscreen edge-to-edge video helper: keeps the root video canvas unpadded (zero black bars)
     * while applying cutout / safe-area insets exclusively to overlay control bars and callbacks.
     */
    fun applyOverlaySafeInsets(
        activity: AppCompatActivity,
        rootView: View,
        topBar: View,
        bottomBar: View,
        onSafeInsets: (left: Int, top: Int, right: Int, bottom: Int) -> Unit
    ) {
        WindowCompat.setDecorFitsSystemWindows(activity.window, false)
        @Suppress("DEPRECATION")
        activity.window.statusBarColor = Color.TRANSPARENT
        @Suppress("DEPRECATION")
        activity.window.navigationBarColor = Color.TRANSPARENT
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            activity.window.isStatusBarContrastEnforced = false
            activity.window.isNavigationBarContrastEnforced = false
        }

        val controller = WindowCompat.getInsetsController(activity.window, rootView)
        controller.isAppearanceLightStatusBars = false
        controller.isAppearanceLightNavigationBars = false

        val topL = topBar.paddingLeft
        val topT = topBar.paddingTop
        val topR = topBar.paddingRight
        val topB = topBar.paddingBottom
        val botL = bottomBar.paddingLeft
        val botT = bottomBar.paddingTop
        val botR = bottomBar.paddingRight
        val botB = bottomBar.paddingBottom

        ViewCompat.setOnApplyWindowInsetsListener(rootView) { _, windowInsets ->
            val cutout = windowInsets.getInsets(WindowInsetsCompat.Type.displayCutout())
            topBar.setPadding(topL + cutout.left, topT + cutout.top, topR + cutout.right, topB)
            bottomBar.setPadding(botL + cutout.left, botT, botR + cutout.right, botB + cutout.bottom)
            onSafeInsets(cutout.left, cutout.top, cutout.right, cutout.bottom)
            windowInsets
        }

        if (rootView.isAttachedToWindow) {
            ViewCompat.requestApplyInsets(rootView)
        } else {
            rootView.addOnAttachStateChangeListener(object : View.OnAttachStateChangeListener {
                override fun onViewAttachedToWindow(v: View) {
                    v.removeOnAttachStateChangeListener(this)
                    ViewCompat.requestApplyInsets(v)
                }

                override fun onViewDetachedFromWindow(v: View) = Unit
            })
        }
    }

    fun showFeedback(activity: Activity, message: String, kind: FeedbackKind = FeedbackKind.INFO) {
        if (activity.isFinishing || activity.isDestroyed) return
        val anchor = activity.findViewById<View>(android.R.id.content) ?: return
        val duration = when (kind) {
            FeedbackKind.SUCCESS, FeedbackKind.INFO -> 2500
            FeedbackKind.WARN -> 3500
            FeedbackKind.ERROR -> 4500
        }
        val dotColorRes = when (kind) {
            FeedbackKind.SUCCESS -> R.color.mj_dot_online
            FeedbackKind.INFO -> R.color.mj_ha_blue
            FeedbackKind.WARN -> R.color.mj_warn_amber
            FeedbackKind.ERROR -> R.color.mj_danger_coral
        }

        val snackbar = Snackbar.make(anchor, "", duration)
        val layout = snackbar.view as? ViewGroup ?: run {
            toast(activity, message)
            return
        }
        layout.setBackgroundColor(Color.TRANSPARENT)
        layout.setPadding(dp(activity, 16), 0, dp(activity, 16), dp(activity, 20))
        layout.elevation = 0f

        // Hide default snackbar text/action container so there is no double box
        layout.findViewById<View>(com.google.android.material.R.id.snackbar_text)?.visibility = View.GONE
        layout.findViewById<View>(com.google.android.material.R.id.snackbar_action)?.visibility = View.GONE
        val innerContent = layout.getChildAt(0)
        if (innerContent != null) {
            innerContent.visibility = View.GONE
        }

        val pill = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setBackgroundResource(R.drawable.bg_feedback_pill)
            elevation = dp(activity, 6).toFloat()
            val padH = dp(activity, 16)
            val padV = dp(activity, 12)
            setPadding(padH, padV, padH, padV)
            layoutParams = ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            )
            setOnClickListener { snackbar.dismiss() }
        }

        val dot = View(activity).apply {
            val sz = dp(activity, 8)
            layoutParams = LinearLayout.LayoutParams(sz, sz).apply {
                marginEnd = dp(activity, 10)
            }
            setBackgroundResource(R.drawable.bg_dot_status)
            backgroundTintList = ColorStateList.valueOf(ContextCompat.getColor(activity, dotColorRes))
        }

        val tv = TextView(activity).apply {
            text = message
            setTextColor(ContextCompat.getColor(activity, R.color.mj_text_primary))
            textSize = 13f
            maxLines = 4
            ellipsize = TextUtils.TruncateAt.END
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        }

        pill.addView(dot)
        pill.addView(tv)
        layout.addView(pill)
        snackbar.show()
    }

    fun toast(context: Context, msg: String) {
        if (context is Activity) {
            val kind = when {
                msg.contains("失败") || msg.contains("错误") || msg.contains("异常") || msg.contains("无法") -> FeedbackKind.ERROR
                msg.contains("请") || msg.contains("未") || msg.contains("警告") -> FeedbackKind.WARN
                msg.contains("已") || msg.contains("成功") -> FeedbackKind.SUCCESS
                else -> FeedbackKind.INFO
            }
            showFeedback(context, msg, kind)
        } else {
            Toast.makeText(context, msg, Toast.LENGTH_SHORT).show()
        }
    }

    fun hapticTap(view: View) {
        try {
            view.performHapticFeedback(
                HapticFeedbackConstants.KEYBOARD_TAP,
                HapticFeedbackConstants.FLAG_IGNORE_GLOBAL_SETTING
            )
        } catch (_: Exception) {
        }
    }

    fun hapticConfirm(view: View) {
        try {
            val code = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                HapticFeedbackConstants.CONFIRM
            } else {
                HapticFeedbackConstants.VIRTUAL_KEY
            }
            view.performHapticFeedback(code, HapticFeedbackConstants.FLAG_IGNORE_GLOBAL_SETTING)
        } catch (_: Exception) {
        }
    }

    fun hapticReject(view: View) {
        try {
            val code = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                HapticFeedbackConstants.REJECT
            } else {
                HapticFeedbackConstants.LONG_PRESS
            }
            view.performHapticFeedback(code, HapticFeedbackConstants.FLAG_IGNORE_GLOBAL_SETTING)
        } catch (_: Exception) {
        }
    }

    fun animatePress(view: View, pressed: Boolean) {
        view.animate().cancel()
        view.animate()
            .scaleX(if (pressed) 0.97f else 1.0f)
            .scaleY(if (pressed) 0.97f else 1.0f)
            .setDuration(if (pressed) 70L else 120L)
            .start()
    }

    /**
     * Smoothly crossfades footer status text without causing layout height changes.
     */
    fun crossfadeText(tv: TextView, text: String, colorRes: Int? = null) {
        val targetColor = colorRes?.let { ContextCompat.getColor(tv.context, it) }
        val sameText = tv.text.toString() == text
        val sameColor = targetColor == null || tv.currentTextColor == targetColor
        if (sameText && sameColor && tv.alpha >= 0.99f) return

        tv.animate().cancel()
        if (tv.text.isNullOrEmpty() && text.isNotEmpty()) {
            tv.alpha = 0f
            tv.text = text
            if (targetColor != null) tv.setTextColor(targetColor)
            tv.animate().alpha(1f).setDuration(140L).start()
            return
        }
        tv.animate()
            .alpha(0f)
            .setDuration(70L)
            .withEndAction {
                tv.text = text
                if (targetColor != null) tv.setTextColor(targetColor)
                if (text.isEmpty()) {
                    tv.alpha = 1f
                } else {
                    tv.animate().alpha(1f).setDuration(140L).start()
                }
            }
            .start()
    }

    fun styleSwipeRefresh(srl: SwipeRefreshLayout, onRefresh: () -> Unit) {
        srl.setProgressBackgroundColorSchemeColor(ContextCompat.getColor(srl.context, R.color.mj_tonal))
        srl.setColorSchemeColors(
            ContextCompat.getColor(srl.context, R.color.mj_white),
            ContextCompat.getColor(srl.context, R.color.mj_text_secondary)
        )
        srl.setOnRefreshListener { onRefresh() }
    }

    fun setSaveButtonState(
        btn: TextView,
        state: SaveButtonState,
        scope: CoroutineScope,
        idleLabel: String = "保存"
    ): Job? {
        val ctx = btn.context
        return when (state) {
            SaveButtonState.IDLE -> {
                btn.text = idleLabel
                btn.isEnabled = true
                btn.alpha = 1f
                btn.setTextColor(ContextCompat.getColor(ctx, R.color.mj_white))
                null
            }
            SaveButtonState.SAVING -> {
                btn.text = "保存中..."
                btn.isEnabled = false
                btn.alpha = 0.6f
                btn.setTextColor(ContextCompat.getColor(ctx, R.color.mj_text_secondary))
                null
            }
            SaveButtonState.SAVED -> {
                btn.text = "✓ 已保存"
                btn.isEnabled = true
                btn.alpha = 1f
                btn.setTextColor(ContextCompat.getColor(ctx, R.color.mj_dot_online))
                scope.launch {
                    delay(1600L)
                    setSaveButtonState(btn, SaveButtonState.IDLE, scope, idleLabel)
                }
            }
            SaveButtonState.RETRY -> {
                btn.text = "重试保存"
                btn.isEnabled = true
                btn.alpha = 1f
                btn.setTextColor(ContextCompat.getColor(ctx, R.color.mj_warn_amber))
                null
            }
        }
    }

    fun dp(context: Context, value: Int): Int =
        (value * context.resources.displayMetrics.density).toInt()

    fun showTextInputDialog(
        context: Context,
        title: String,
        initial: String = "",
        hint: String = "",
        numericOnly: Boolean = false,
        password: Boolean = false,
        onConfirm: (String) -> Unit
    ) {
        val container = FrameLayout(context)
        val pad = dp(context, 20)
        container.setPadding(pad, dp(context, 10), pad, 0)
        val et = EditText(context).apply {
            setText(initial)
            this.hint = hint
            setTextColor(ContextCompat.getColor(context, R.color.mj_text_primary))
            setHintTextColor(ContextCompat.getColor(context, R.color.mj_text_muted))
            setBackgroundResource(R.drawable.bg_pill_tonal)
            val hp = dp(context, 16)
            setPadding(hp, dp(context, 12), hp, dp(context, 12))
            isSingleLine = true
            inputType = when {
                password && numericOnly -> InputType.TYPE_CLASS_NUMBER or InputType.TYPE_NUMBER_VARIATION_PASSWORD
                password -> InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
                numericOnly -> InputType.TYPE_CLASS_NUMBER
                else -> InputType.TYPE_CLASS_TEXT
            }
            setSelection(text?.length ?: 0)
        }
        container.addView(et)

        MaterialAlertDialogBuilder(context)
            .setTitle(title)
            .setView(container)
            .setNegativeButton("取消", null)
            .setPositiveButton("确定") { _, _ ->
                onConfirm(et.text.toString().trim())
            }
            .show()
    }

    fun applyChannelCircleStyle(
        circleBg: View,
        iconView: ImageView,
        style: ButtonCircleStyle
    ) {
        val isWhite = (style == ButtonCircleStyle.WHITE)
        circleBg.setBackgroundResource(if (isWhite) R.drawable.bg_circle_white else R.drawable.bg_circle_tonal)
        val tintRes = if (isWhite) R.color.mj_on_white else R.color.mj_text_primary
        iconView.imageTintList = ColorStateList.valueOf(ContextCompat.getColor(iconView.context, tintRes))
    }

    fun showChannelStyleDialog(
        context: Context,
        title: String,
        initialName: String,
        initialIconId: String,
        defaultChannel: Int,
        initialStyle: ButtonCircleStyle = ButtonCircleStyle.WHITE,
        onConfirm: (name: String, iconId: String, style: ButtonCircleStyle) -> Unit
    ) {
        var selectedId = GateIconCatalog.normalize(initialIconId, defaultChannel)
        var selectedStyle = initialStyle

        val root = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            val padH = dp(context, 20)
            setPadding(padH, dp(context, 12), padH, dp(context, 4))
        }

        val etName = EditText(context).apply {
            setText(initialName)
            hint = "输入按钮名称"
            setTextColor(ContextCompat.getColor(context, R.color.mj_text_primary))
            setHintTextColor(ContextCompat.getColor(context, R.color.mj_text_muted))
            setBackgroundResource(R.drawable.bg_pill_tonal)
            val hp = dp(context, 16)
            setPadding(hp, dp(context, 12), hp, dp(context, 12))
            isSingleLine = true
            setSelection(text?.length ?: 0)
        }
        root.addView(etName)

        root.addView(TextView(context).apply {
            text = "圆底风格"
            setTextColor(ContextCompat.getColor(context, R.color.mj_text_secondary))
            textSize = 12f
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply {
                topMargin = dp(context, 14)
                bottomMargin = dp(context, 8)
                marginStart = dp(context, 4)
            }
        })

        val styleTrack = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            setBackgroundResource(R.drawable.bg_segment_track)
            val p = dp(context, 4)
            setPadding(p, p, p, p)
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                dp(context, 42)
            )
        }

        val styleWhiteBtn = TextView(context).apply {
            text = ButtonCircleStyle.WHITE.label
            gravity = Gravity.CENTER
            textSize = 13f
            isClickable = true
            isFocusable = true
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.MATCH_PARENT, 1f)
        }
        val styleDarkBtn = TextView(context).apply {
            text = ButtonCircleStyle.DARK.label
            gravity = Gravity.CENTER
            textSize = 13f
            isClickable = true
            isFocusable = true
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.MATCH_PARENT, 1f)
        }
        styleTrack.addView(styleWhiteBtn)
        styleTrack.addView(styleDarkBtn)
        root.addView(styleTrack)

        root.addView(TextView(context).apply {
            text = "选择图标"
            setTextColor(ContextCompat.getColor(context, R.color.mj_text_secondary))
            textSize = 12f
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply {
                topMargin = dp(context, 16)
                bottomMargin = dp(context, 10)
                marginStart = dp(context, 4)
            }
        })

        val cellHolders = ArrayList<Triple<String, FrameLayout, ImageView>>(GateIconCatalog.items.size)
        fun refreshSelection() {
            val whiteOnDark = ContextCompat.getColor(context, R.color.mj_on_white)
            val lightText = ContextCompat.getColor(context, R.color.mj_text_primary)
            val mutedText = ContextCompat.getColor(context, R.color.mj_text_secondary)

            val wActive = selectedStyle == ButtonCircleStyle.WHITE
            styleWhiteBtn.setBackgroundResource(if (wActive) R.drawable.bg_pill_white else 0)
            styleWhiteBtn.setTextColor(if (wActive) whiteOnDark else mutedText)
            styleDarkBtn.setBackgroundResource(if (!wActive) R.drawable.bg_pill_tonal else 0)
            styleDarkBtn.setTextColor(if (!wActive) lightText else mutedText)

            cellHolders.forEach { (id, box, iv) ->
                val active = id == selectedId
                if (active) {
                    applyChannelCircleStyle(box, iv, selectedStyle)
                } else {
                    box.setBackgroundResource(R.drawable.bg_circle_tonal)
                    iv.imageTintList = ColorStateList.valueOf(mutedText)
                }
            }
        }
        styleWhiteBtn.setOnClickListener {
            hapticTap(it)
            selectedStyle = ButtonCircleStyle.WHITE
            refreshSelection()
        }
        styleDarkBtn.setOnClickListener {
            hapticTap(it)
            selectedStyle = ButtonCircleStyle.DARK
            refreshSelection()
        }

        val rows = GateIconCatalog.items.chunked(4)
        rows.forEachIndexed { rIdx, rowItems ->
            val rowLayout = LinearLayout(context).apply {
                orientation = LinearLayout.HORIZONTAL
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                ).apply {
                    if (rIdx > 0) topMargin = dp(context, 10)
                }
            }
            rowItems.forEach { item ->
                val col = LinearLayout(context).apply {
                    layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
                    orientation = LinearLayout.VERTICAL
                    gravity = Gravity.CENTER_HORIZONTAL
                    isClickable = true
                    isFocusable = true
                    setOnClickListener {
                        hapticTap(it)
                        selectedId = item.id
                        refreshSelection()
                    }
                }
                val sz = dp(context, 44)
                val circle = FrameLayout(context).apply {
                    layoutParams = LinearLayout.LayoutParams(sz, sz)
                }
                val iconView = ImageView(context).apply {
                    val isz = dp(context, 20)
                    layoutParams = FrameLayout.LayoutParams(isz, isz, Gravity.CENTER)
                    setImageResource(item.resId)
                }
                circle.addView(iconView)
                col.addView(circle)
                col.addView(TextView(context).apply {
                    text = item.label
                    textSize = 10f
                    setTextColor(ContextCompat.getColor(context, R.color.mj_text_secondary))
                    gravity = Gravity.CENTER
                    layoutParams = LinearLayout.LayoutParams(
                        LinearLayout.LayoutParams.WRAP_CONTENT,
                        LinearLayout.LayoutParams.WRAP_CONTENT
                    ).apply { topMargin = dp(context, 4) }
                })
                cellHolders.add(Triple(item.id, circle, iconView))
                rowLayout.addView(col)
            }
            if (rowItems.size < 4) {
                repeat(4 - rowItems.size) {
                    rowLayout.addView(View(context).apply {
                        layoutParams = LinearLayout.LayoutParams(0, 1, 1f)
                    })
                }
            }
            root.addView(rowLayout)
        }
        refreshSelection()

        MaterialAlertDialogBuilder(context)
            .setTitle(title)
            .setView(root)
            .setNegativeButton("取消", null)
            .setPositiveButton("保存") { _, _ ->
                val cleanName = etName.text.toString().trim().ifBlank { initialName }
                onConfirm(cleanName, selectedId, selectedStyle)
            }
            .show()
    }

    fun formatUptime(sec: Long): String {
        val h = sec / 3600
        val m = (sec % 3600) / 60
        val s = sec % 60
        return when {
            h > 0 -> "${h}h ${m}m"
            m > 0 -> "${m}m ${s}s"
            else -> "${s}s"
        }
    }

    fun formatCountdown(remMs: Long): String {
        val totalSec = (remMs / 1000L).coerceAtLeast(0L)
        val m = totalSec / 60
        val s = totalSec % 60
        return String.format(Locale.US, "%02d:%02d", m, s)
    }
}
