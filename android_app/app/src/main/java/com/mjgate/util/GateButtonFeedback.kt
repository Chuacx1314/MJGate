package com.mjgate.util

import android.animation.Animator
import android.animation.AnimatorListenerAdapter
import android.animation.ArgbEvaluator
import android.animation.ValueAnimator
import android.content.res.ColorStateList
import android.view.View
import android.view.animation.AccelerateDecelerateInterpolator
import android.view.animation.DecelerateInterpolator
import android.widget.ImageView
import com.mjgate.model.ButtonCircleStyle
import com.mjgate.model.TransportLink
import java.util.WeakHashMap
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow

/**
 * Pure-Kotlin color palette for circular gate button state transitions.
 * Zero Android framework imports so unit tests verify contrast & mappings directly on JVM.
 */
object GateFeedbackPalette {
    data class CirclePalette(val bgColor: Int, val iconColor: Int)

    val WHITE_IDLE = CirclePalette(0xFFFFFFFF.toInt(), 0xFF131314.toInt())
    val WHITE_SEND_PULSE = CirclePalette(0xFFDADCE0.toInt(), 0xFF131314.toInt())

    val DARK_IDLE = CirclePalette(0xFF282A2C.toInt(), 0xFFE3E3E3.toInt())
    val DARK_SEND_PULSE = CirclePalette(0xFF42464B.toInt(), 0xFFFFFFFF.toInt())

    val SUCCESS = CirclePalette(0xFF6DD58C.toInt(), 0xFF131314.toInt())
    val SUCCESS_LAN = CirclePalette(0xFF6DD58C.toInt(), 0xFF131314.toInt())
    val SUCCESS_BLE = CirclePalette(0xFF7FB2D4.toInt(), 0xFF131314.toInt())
    val SUCCESS_AP = CirclePalette(0xFF5EC4C4.toInt(), 0xFF131314.toInt())
    val SUCCESS_REMOTE = CirclePalette(0xFFB497F0.toInt(), 0xFF131314.toInt())
    val ERROR = CirclePalette(0xFFE56B6F.toInt(), 0xFFFFFFFF.toInt())
    val WARNING = CirclePalette(0xFFE2A03F.toInt(), 0xFF131314.toInt())
    val COOLDOWN = CirclePalette(0xFF3C3F43.toInt(), 0xFF9AA0A6.toInt())

    fun successFor(link: TransportLink?): CirclePalette = when (link) {
        TransportLink.LAN -> SUCCESS_LAN
        TransportLink.BLE -> SUCCESS_BLE
        TransportLink.AP -> SUCCESS_AP
        TransportLink.REMOTE -> SUCCESS_REMOTE
        else -> SUCCESS_LAN
    }

    fun idleFor(style: ButtonCircleStyle): CirclePalette =
        if (style == ButtonCircleStyle.WHITE) WHITE_IDLE else DARK_IDLE

    fun sendingPulseTargetFor(style: ButtonCircleStyle): CirclePalette =
        if (style == ButtonCircleStyle.WHITE) WHITE_SEND_PULSE else DARK_SEND_PULSE

    fun relativeLuminance(argb: Int): Double {
        fun channel(v: Int): Double {
            val s = (v and 0xFF) / 255.0
            return if (s <= 0.03928) s / 12.92 else ((s + 0.055) / 1.055).pow(2.4)
        }
        val r = channel(argb ushr 16)
        val g = channel(argb ushr 8)
        val b = channel(argb)
        return 0.2126 * r + 0.7152 * g + 0.0722 * b
    }

    fun contrastRatio(fgArgb: Int, bgArgb: Int): Double {
        val l1 = relativeLuminance(fgArgb)
        val l2 = relativeLuminance(bgArgb)
        val bright = max(l1, l2)
        val dark = min(l1, l2)
        return (bright + 0.05) / (dark + 0.05)
    }
}

/**
 * Shared in-place circular gate button feedback controller across Home, Car Dashboard,
 * Fullscreen Camera Capsule, and System Floating Ball / Dynamic Island.
 */
object GateButtonFeedback {
    private const val SEND_PULSE_HALF_MS = 520L
    private const val SUCCESS_FADE_MS = 180L
    private const val ERROR_FADE_MS = 160L
    private const val COOLDOWN_FADE_MS = 180L
    private const val COOLDOWN_SHAKE_HOLD_MS = 900L
    private const val RESTORE_FADE_MS = 320L
    private const val DEFAULT_HOLD_MS = 1200L

    private val argbEvaluator = ArgbEvaluator()
    private val activeAnimators = WeakHashMap<View, Animator>()
    private val activeShakeAnimators = WeakHashMap<View, Animator>()
    private val pendingRestores = WeakHashMap<View, Runnable>()
    private val currentBgColors = WeakHashMap<View, Int>()
    private val currentFgColors = WeakHashMap<View, Int>()

    fun showSending(circle: View, icon: ImageView, style: ButtonCircleStyle) {
        cancelInternal(circle)
        val idle = GateFeedbackPalette.idleFor(style)
        val pulse = GateFeedbackPalette.sendingPulseTargetFor(style)
        applyColors(circle, icon, idle.bgColor, idle.iconColor)

        val anim = ValueAnimator.ofFloat(0f, 1f).apply {
            duration = SEND_PULSE_HALF_MS
            repeatCount = ValueAnimator.INFINITE
            repeatMode = ValueAnimator.REVERSE
            interpolator = AccelerateDecelerateInterpolator()
            addUpdateListener { a ->
                val f = a.animatedValue as Float
                val bg = evalColor(f, idle.bgColor, pulse.bgColor)
                val fg = evalColor(f, idle.iconColor, pulse.iconColor)
                applyColors(circle, icon, bg, fg)
                val s = 1.0f - 0.07f * f
                circle.scaleX = s
                circle.scaleY = s
            }
        }
        activeAnimators[circle] = anim
        anim.start()
    }

    fun showSuccess(
        circle: View,
        icon: ImageView,
        style: ButtonCircleStyle,
        holdMs: Long = DEFAULT_HOLD_MS,
        link: TransportLink? = null
    ) {
        val idle = GateFeedbackPalette.idleFor(style)
        val fromBg = currentBgColors[circle] ?: idle.bgColor
        val fromFg = currentFgColors[circle] ?: idle.iconColor
        val fromScale = circle.scaleX.takeIf { it in 0.8f..1.15f } ?: 1.0f
        cancelInternal(circle)

        val target = GateFeedbackPalette.successFor(link)
        var cancelled = false
        val anim = ValueAnimator.ofFloat(0f, 1f).apply {
            duration = SUCCESS_FADE_MS + 60L
            interpolator = DecelerateInterpolator()
            addUpdateListener { a ->
                val t = a.animatedValue as Float
                val colorT = (t / 0.75f).coerceIn(0f, 1f)
                applyColors(circle, icon, evalColor(colorT, fromBg, target.bgColor), evalColor(colorT, fromFg, target.iconColor))
                val s = if (t < 0.55f) {
                    val up = t / 0.55f
                    fromScale + (1.06f - fromScale) * up
                } else {
                    val down = (t - 0.55f) / 0.45f
                    1.06f + (1.0f - 1.06f) * down
                }
                circle.scaleX = s
                circle.scaleY = s
            }
            addListener(object : AnimatorListenerAdapter() {
                override fun onAnimationCancel(animation: Animator) {
                    cancelled = true
                }

                override fun onAnimationEnd(animation: Animator) {
                    if (cancelled) return
                    activeAnimators.remove(circle)
                    circle.scaleX = 1.0f
                    circle.scaleY = 1.0f
                    applyColors(circle, icon, target.bgColor, target.iconColor)
                    scheduleRestore(circle, icon, style, holdMs)
                }
            })
        }
        activeAnimators[circle] = anim
        anim.start()
    }

    fun showError(
        circle: View,
        icon: ImageView,
        style: ButtonCircleStyle,
        holdMs: Long = DEFAULT_HOLD_MS
    ) {
        val idle = GateFeedbackPalette.idleFor(style)
        val fromBg = currentBgColors[circle] ?: idle.bgColor
        val fromFg = currentFgColors[circle] ?: idle.iconColor
        val fromScale = circle.scaleX.takeIf { it in 0.8f..1.15f } ?: 1.0f
        cancelInternal(circle)

        val target = GateFeedbackPalette.ERROR
        var cancelled = false
        val colorAnim = ValueAnimator.ofFloat(0f, 1f).apply {
            duration = ERROR_FADE_MS
            interpolator = DecelerateInterpolator()
            addUpdateListener { a ->
                val t = a.animatedValue as Float
                applyColors(circle, icon, evalColor(t, fromBg, target.bgColor), evalColor(t, fromFg, target.iconColor))
                val s = fromScale + (1.0f - fromScale) * t
                circle.scaleX = s
                circle.scaleY = s
            }
            addListener(object : AnimatorListenerAdapter() {
                override fun onAnimationCancel(animation: Animator) {
                    cancelled = true
                }

                override fun onAnimationEnd(animation: Animator) {
                    if (cancelled) return
                    activeAnimators.remove(circle)
                    circle.scaleX = 1.0f
                    circle.scaleY = 1.0f
                    applyColors(circle, icon, target.bgColor, target.iconColor)
                    scheduleRestore(circle, icon, style, holdMs)
                }
            })
        }
        activeAnimators[circle] = colorAnim
        colorAnim.start()

        startHorizontalShake(circle)
    }

    /**
     * Amber warning flash + horizontal shake for ERR_COOLDOWN across all 4 button surfaces.
     * After [holdMs], invokes [onHoldEnd] if provided (e.g. Home returning to grey countdown),
     * otherwise smoothly restores to the channel's idle style.
     */
    fun showCooldownShake(
        circle: View,
        icon: ImageView,
        style: ButtonCircleStyle,
        holdMs: Long = COOLDOWN_SHAKE_HOLD_MS,
        onHoldEnd: (() -> Unit)? = null
    ) {
        val idle = GateFeedbackPalette.idleFor(style)
        val fromBg = currentBgColors[circle] ?: idle.bgColor
        val fromFg = currentFgColors[circle] ?: idle.iconColor
        val fromScale = circle.scaleX.takeIf { it in 0.8f..1.15f } ?: 1.0f
        cancelInternal(circle)

        val target = GateFeedbackPalette.WARNING
        var cancelled = false
        val colorAnim = ValueAnimator.ofFloat(0f, 1f).apply {
            duration = ERROR_FADE_MS
            interpolator = DecelerateInterpolator()
            addUpdateListener { a ->
                val t = a.animatedValue as Float
                applyColors(circle, icon, evalColor(t, fromBg, target.bgColor), evalColor(t, fromFg, target.iconColor))
                val s = fromScale + (1.0f - fromScale) * t
                circle.scaleX = s
                circle.scaleY = s
            }
            addListener(object : AnimatorListenerAdapter() {
                override fun onAnimationCancel(animation: Animator) {
                    cancelled = true
                }

                override fun onAnimationEnd(animation: Animator) {
                    if (cancelled) return
                    activeAnimators.remove(circle)
                    circle.scaleX = 1.0f
                    circle.scaleY = 1.0f
                    applyColors(circle, icon, target.bgColor, target.iconColor)
                    if (onHoldEnd != null) {
                        scheduleAction(circle, holdMs, onHoldEnd)
                    } else {
                        scheduleRestore(circle, icon, style, holdMs)
                    }
                }
            })
        }
        activeAnimators[circle] = colorAnim
        colorAnim.start()

        startHorizontalShake(circle)
    }

    private fun startHorizontalShake(circle: View) {
        val amp = 4f * circle.resources.displayMetrics.density
        val shakeAnim = ValueAnimator.ofFloat(0f, -amp, amp, -amp * 0.6f, amp * 0.6f, 0f).apply {
            duration = 280L
            addUpdateListener { a ->
                circle.translationX = a.animatedValue as Float
            }
            addListener(object : AnimatorListenerAdapter() {
                override fun onAnimationEnd(animation: Animator) {
                    activeShakeAnimators.remove(circle)
                    circle.translationX = 0f
                }
            })
        }
        activeShakeAnimators[circle] = shakeAnim
        shakeAnim.start()
    }

    fun showCooldown(circle: View, icon: ImageView) {
        val target = GateFeedbackPalette.COOLDOWN
        val fromBg = currentBgColors[circle] ?: GateFeedbackPalette.WHITE_IDLE.bgColor
        val fromFg = currentFgColors[circle] ?: GateFeedbackPalette.WHITE_IDLE.iconColor
        val fromScale = circle.scaleX.takeIf { it in 0.8f..1.15f } ?: 1.0f
        cancelInternal(circle)

        val anim = ValueAnimator.ofFloat(0f, 1f).apply {
            duration = COOLDOWN_FADE_MS
            interpolator = DecelerateInterpolator()
            addUpdateListener { a ->
                val t = a.animatedValue as Float
                applyColors(circle, icon, evalColor(t, fromBg, target.bgColor), evalColor(t, fromFg, target.iconColor))
                val s = fromScale + (1.0f - fromScale) * t
                circle.scaleX = s
                circle.scaleY = s
            }
            addListener(object : AnimatorListenerAdapter() {
                override fun onAnimationEnd(animation: Animator) {
                    activeAnimators.remove(circle)
                    circle.scaleX = 1.0f
                    circle.scaleY = 1.0f
                }
            })
        }
        activeAnimators[circle] = anim
        anim.start()
    }

    fun restore(
        circle: View,
        icon: ImageView,
        style: ButtonCircleStyle,
        animated: Boolean = true
    ) {
        val idle = GateFeedbackPalette.idleFor(style)
        val fromBg = currentBgColors[circle]
        val fromFg = currentFgColors[circle]
        val fromScale = circle.scaleX.takeIf { it in 0.8f..1.15f } ?: 1.0f
        cancelInternal(circle)

        if (!animated || (fromBg == null && fromFg == null)) {
            finishRestoreNative(circle, icon, style)
            return
        }

        val startBg = fromBg ?: idle.bgColor
        val startFg = fromFg ?: idle.iconColor
        var cancelled = false
        val anim = ValueAnimator.ofFloat(0f, 1f).apply {
            duration = RESTORE_FADE_MS
            interpolator = AccelerateDecelerateInterpolator()
            addUpdateListener { a ->
                val t = a.animatedValue as Float
                applyColors(circle, icon, evalColor(t, startBg, idle.bgColor), evalColor(t, startFg, idle.iconColor))
                val s = fromScale + (1.0f - fromScale) * t
                circle.scaleX = s
                circle.scaleY = s
            }
            addListener(object : AnimatorListenerAdapter() {
                override fun onAnimationCancel(animation: Animator) {
                    cancelled = true
                }

                override fun onAnimationEnd(animation: Animator) {
                    if (cancelled) return
                    activeAnimators.remove(circle)
                    finishRestoreNative(circle, icon, style)
                }
            })
        }
        activeAnimators[circle] = anim
        anim.start()
    }

    fun cancelAll(vararg circles: View) {
        circles.forEach { circle ->
            cancelInternal(circle)
            currentBgColors.remove(circle)
            currentFgColors.remove(circle)
            circle.scaleX = 1.0f
            circle.scaleY = 1.0f
            circle.translationX = 0f
            circle.backgroundTintList = null
        }
    }

    private fun scheduleAction(circle: View, holdMs: Long, action: () -> Unit) {
        if (holdMs <= 0L) {
            action()
            return
        }
        val runnable = Runnable {
            pendingRestores.remove(circle)
            action()
        }
        pendingRestores[circle] = runnable
        circle.postDelayed(runnable, holdMs)
    }

    private fun scheduleRestore(
        circle: View,
        icon: ImageView,
        style: ButtonCircleStyle,
        holdMs: Long
    ) {
        scheduleAction(circle, holdMs) {
            restore(circle, icon, style, animated = true)
        }
    }

    private fun cancelInternal(circle: View) {
        pendingRestores.remove(circle)?.let { circle.removeCallbacks(it) }
        activeAnimators.remove(circle)?.cancel()
        activeShakeAnimators.remove(circle)?.cancel()
        circle.translationX = 0f
    }

    private fun finishRestoreNative(circle: View, icon: ImageView, style: ButtonCircleStyle) {
        currentBgColors.remove(circle)
        currentFgColors.remove(circle)
        circle.scaleX = 1.0f
        circle.scaleY = 1.0f
        circle.translationX = 0f
        circle.backgroundTintList = null
        UiHelpers.applyChannelCircleStyle(circle, icon, style)
    }

    private fun applyColors(circle: View, icon: ImageView, bg: Int, fg: Int) {
        currentBgColors[circle] = bg
        currentFgColors[circle] = fg
        circle.backgroundTintList = ColorStateList.valueOf(bg)
        icon.imageTintList = ColorStateList.valueOf(fg)
    }

    private fun evalColor(fraction: Float, startColor: Int, endColor: Int): Int =
        argbEvaluator.evaluate(fraction, startColor, endColor) as Int
}
