package com.lonerxone.halo

import android.animation.ArgbEvaluator
import android.animation.ValueAnimator
import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.os.SystemClock
import android.provider.Settings
import android.view.HapticFeedbackConstants
import android.view.MotionEvent
import android.view.View
import android.view.animation.DecelerateInterpolator
import android.view.animation.OvershootInterpolator

/**
 * One look for every button Halo shows (taken from the download card):
 * the main action is a solid white pill; everything else is clear, a soft
 * see-through white; danger (Cancel, Stop, Delete, Decline) is a red tint;
 * a ringing alarm's Stop is an orange tint.
 */
enum class BtnStyle(val bg: Int, val pressedBg: Int, val fg: Int) {
    MAIN(Color.WHITE, Color.rgb(205, 205, 210), Color.BLACK),
    CLEAR(Color.argb(48, 255, 255, 255), Color.argb(105, 255, 255, 255), Color.WHITE),
    DANGER(Color.argb(60, 255, 69, 58), Color.argb(125, 255, 69, 58), Color.rgb(255, 120, 110)),
    WARN(Color.argb(70, 255, 159, 10), Color.argb(135, 255, 159, 10), Color.rgb(255, 184, 77)),
}

object HaloButtons {
    private val DANGER_WORDS = Regex("\\b(cancel|stop|delete|remove|decline|reject|end|hang ?up|block|discard)\\b", RegexOption.IGNORE_CASE)
    private var cachedAnimScale = 1f
    private var animScaleCheckedAt = 0L

    private fun animScale(ctx: Context): Float {
        val now = SystemClock.uptimeMillis()
        if (animScaleCheckedAt == 0L || now - animScaleCheckedAt > 3000L) {
            animScaleCheckedAt = now
            cachedAnimScale = try {
                Settings.Global.getFloat(ctx.contentResolver, Settings.Global.ANIMATOR_DURATION_SCALE, 1f)
            } catch (_: Throwable) {
                1f
            }
        }
        return cachedAnimScale
    }

    /** The style for one of an app's own buttons: danger by its words, else main for the first. */
    fun styleFor(label: String, first: Boolean): BtnStyle = when {
        DANGER_WORDS.containsMatchIn(label) -> BtnStyle.DANGER
        first -> BtnStyle.MAIN
        else -> BtnStyle.CLEAR
    }

    fun background(style: BtnStyle, radius: Float) = GradientDrawable().apply {
        setColor(style.bg)
        cornerRadius = radius
    }

    /**
     * Makes a button feel alive: the moment a finger lands it sinks in,
     * lights up and gives a light tick; let go and it springs back past its
     * size and settles, with a quick flash. Respects system animation speed.
     * A drag (scroll) just lets it go. Taps still go to the view's own click listener.
     */
    @SuppressLint("ClickableViewAccessibility")
    fun react(v: View, style: BtnStyle?, haptics: () -> Boolean = { true }, depth: Float = 0.9f) {
        val bg = v.background as? GradientDrawable
        var colorAnim: ValueAnimator? = null
        var current = style?.bg ?: 0
        fun tint(to: Int, ms: Long, back: Int? = null) {
            if (bg == null || style == null) return
            colorAnim?.cancel()
            val sc = animScale(v.context)
            if (sc <= 0f) {
                current = back ?: to
                bg.setColor(current)
                return
            }
            colorAnim = ValueAnimator.ofObject(ArgbEvaluator(), current, to).apply {
                duration = ms
                addUpdateListener {
                    current = it.animatedValue as Int
                    bg.setColor(current)
                }
                if (back != null) {
                    addListener(object : android.animation.AnimatorListenerAdapter() {
                        override fun onAnimationEnd(a: android.animation.Animator) {
                            if (current == to) tint(back, 260L)
                        }
                    })
                }
                start()
            }
        }
        val slop = android.view.ViewConfiguration.get(v.context).scaledTouchSlop
        var x0 = 0f
        var y0 = 0f
        var down = false
        fun release(flash: Boolean) {
            if (!down) return
            down = false
            v.animate().cancel()
            val sc = animScale(v.context)
            if (sc <= 0f) {
                v.scaleX = 1f
                v.scaleY = 1f
            } else {
                // Liquid release: springs back past its shape and wobbles home on GPU layer.
                v.animate().scaleX(1f).scaleY(1f).setDuration(440L)
                    .setInterpolator(OvershootInterpolator(3.8f)).withLayer().start()
            }
            if (style != null) {
                if (flash) tint(style.pressedBg, 60L, back = style.bg) else tint(style.bg, 220L)
            }
        }
        v.setOnTouchListener { view, e ->
            when (e.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    if (!view.isEnabled) return@setOnTouchListener false
                    down = true
                    x0 = e.x
                    y0 = e.y
                    view.animate().cancel()
                    val sc = animScale(view.context)
                    if (sc > 0f) {
                        // Liquid press: squishes gently under the finger on a hardware layer.
                        view.animate()
                            .scaleX(depth + (1f - depth) * 0.55f)
                            .scaleY(depth - (1f - depth) * 0.6f)
                            .setDuration(85L)
                            .setInterpolator(DecelerateInterpolator(1.6f))
                            .withLayer()
                            .start()
                    }
                    style?.let { tint(it.pressedBg, 85L) }
                    if (haptics()) view.performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP)
                }
                MotionEvent.ACTION_MOVE -> if (kotlin.math.abs(e.x - x0) > slop || kotlin.math.abs(e.y - y0) > slop) release(false)
                MotionEvent.ACTION_UP -> release(true)
                MotionEvent.ACTION_CANCEL -> release(false)
            }
            false
        }
    }
}
