package com.lonerxone.halo

import android.app.Activity
import android.app.Notification
import android.app.RemoteInput
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Outline
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.graphics.Shader
import android.graphics.Typeface
import android.graphics.drawable.AnimatedImageDrawable
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.provider.Settings
import android.service.notification.StatusBarNotification
import android.text.InputType
import android.text.format.DateUtils
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.ViewOutlineProvider
import android.view.WindowInsets
import android.view.animation.DecelerateInterpolator
import android.view.inputmethod.EditorInfo
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import kotlin.math.max
import kotlin.math.roundToInt

/**
 * Full view of one notification, as a One UI bottom sheet over whatever app is
 * open: the conversation, a reply box (when the app supports replies), and
 * Open / Mark as read / Dismiss. It is a real screen, so the keyboard works.
 */
class NotificationActivity : Activity() {

    private val cardColor = Color.rgb(14, 15, 18)
    private val incomingBubbleColor = Color.argb(112, 14, 15, 18)
    private val outgoingBubbleColor = Color.argb(156, 42, 46, 56)
    private val glassInputColor = Color.argb(96, 14, 15, 18)
    private val glassBarColor = Color.argb(116, 14, 15, 18)
    private val text1 = Color.argb(248, 255, 255, 255)
    private val text2 = Color.argb(166, 255, 255, 255)
    private val textQuiet = Color.argb(136, 255, 255, 255)

    private var sheet: View? = null
    private var sheetContainer: SheetContainer? = null
    private var sheetContent: LinearLayout? = null
    private var backdropVideoHost: FrameLayout? = null
    private var backdropVideo: LiveVideoView? = null
    private var backdropStill: BackdropStillView? = null
    private var backdropDim: BackdropDimView? = null
    private var loadedBackdrop: LoadedBackdrop? = null
    private var backdropFadeAnim: android.animation.ValueAnimator? = null
    private var backdropAlpha = 0f
    private var backdropDimStrength = 0.45f
    private var currentImeBottom = 0
    private var imeAnimating = false
    private var stableBackdropViewportW = 0
    private var stableBackdropViewportH = 0f
    private var activityStarted = false
    private var screenActive = true
    private var lowPower = false
    private var destroyed = false
    private var powerReceiverRegistered = false
    private var thread: ThreadListLayout? = null
    private var threadScroll: ThreadScrollView? = null
    private var closing = false
    private var root: FrameLayout? = null
    private var input: EditText? = null
    private var current: StatusBarNotification? = null
    /** Messages already on screen, so a new notification only adds what's new. */
    private val shownSigs = ArrayList<String>()
    /** What you sent from here (the app echoes it back in its next notification). */
    private val sentTexts = HashSet<String>()
    /** "Sending… / Sent" under your newest message. */
    private var sendStatus: TextView? = null
    /** Rendered thread entries in chronological order so grouping & corners update in place. */
    private val threadEntries = ArrayList<ThreadEntry>()
    private var lastDateDayKey: Long = -1L
    private var isGroupChat: Boolean = false

    private enum class GroupPos { SOLO, FIRST, MIDDLE, LAST }

    private class ThreadEntry(
        val msg: Msg,
        val dayKey: Long,
        val wrap: LinearLayout,
        val box: LinearLayout,
        val timeView: TextView?,
        var groupPos: GroupPos,
    )

    /**
     * Who, when and what. Not the photo's link: apps hand out a fresh link to
     * the same photo every time they update the notification, which made one
     * photo look like a new message each time.
     */
    private fun sig(m: Msg) = (m.sender ?: "") + "\u0000" + m.mine + "\u0000" + m.time + "\u0000" + m.text + "\u0000" + (if (m.uri != null) "photo" else "")
    private val io = java.util.concurrent.Executors.newFixedThreadPool(2)
    private val ui = Handler(Looper.getMainLooper())

    /** One line of a conversation: who, what, whether you sent it, and a photo if it has one. */
    class Msg(
        val sender: String?,
        val text: CharSequence,
        val uri: android.net.Uri?,
        val mime: String?,
        val time: Long = 0L,
        val mine: Boolean = false,
    )

    /** Springy ease: overshoots a touch and settles (1 - e^-kt cos wt). */
    private class Springy(bounce: Float = 0.4f) : android.view.animation.Interpolator {
        // Small overshoot only, so moving things never swing into their neighbours.
        private val k = 9f - 2f * bounce
        private val w = 7.5f + 2f * bounce
        override fun getInterpolation(t: Float): Float =
            if (t >= 1f) 1f else (1.0 - Math.exp((-k * t).toDouble()) * Math.cos((w * t).toDouble())).toFloat()
    }

    private val haptics by lazy { Prefs.get(this).getBoolean(Prefs.HAPTICS, true) }

    private fun dp(v: Int): Int = (v * resources.displayMetrics.density + 0.5f).toInt()
    private fun dpf(v: Float): Float = v * resources.displayMetrics.density

    private fun animScale(): Float {
        if (lowPower) return 0f
        return try {
            Settings.Global.getFloat(contentResolver, Settings.Global.ANIMATOR_DURATION_SCALE, 1f).coerceIn(0f, 3f)
        } catch (_: Throwable) {
            1f
        }
    }

    private fun scaledMs(ms: Long): Long {
        val sc = animScale()
        if (sc <= 0.01f) return 0L
        return (ms * sc).toLong().coerceAtLeast(16L)
    }

    private val powerReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            when (intent.action) {
                Intent.ACTION_SCREEN_OFF -> {
                    screenActive = false
                    syncBackdropPlayback()
                }
                Intent.ACTION_SCREEN_ON -> {
                    screenActive = true
                    syncBackdropPlayback()
                }
                PowerManager.ACTION_POWER_SAVE_MODE_CHANGED -> {
                    refreshPowerFlags()
                    syncBackdropPlayback()
                }
            }
        }
    }

    private fun refreshPowerFlags() {
        val prefs = Prefs.get(this)
        lowPower = prefs.getBoolean(Prefs.LOW_POWER, false)
        val pm = getSystemService(PowerManager::class.java)
        screenActive = pm?.isInteractive != false
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.setDecorFitsSystemWindows(false)
        refreshPowerFlags()
        val filter = IntentFilter().apply {
            addAction(Intent.ACTION_SCREEN_OFF)
            addAction(Intent.ACTION_SCREEN_ON)
            addAction(PowerManager.ACTION_POWER_SAVE_MODE_CHANGED)
        }
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                registerReceiver(powerReceiver, filter, Context.RECEIVER_NOT_EXPORTED)
            } else {
                registerReceiver(powerReceiver, filter)
            }
            powerReceiverRegistered = true
        } catch (_: Throwable) {
        }
        load(intent)
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        closing = false
        sheet?.animate()?.cancel()
        sheetContent?.animate()?.cancel()
        load(intent)
    }

    override fun onStart() {
        super.onStart()
        activityStarted = true
        refreshPowerFlags()
        HaloNotificationListener.onPosted = { sbn -> ui.post { newPost(sbn) } }
        syncBackdropPlayback()
    }

    override fun onResume() {
        super.onResume()
        refreshPowerFlags()
        syncBackdropPlayback()
    }

    override fun onStop() {
        super.onStop()
        activityStarted = false
        HaloNotificationListener.onPosted = null
        syncBackdropPlayback()
    }

    override fun onDestroy() {
        destroyed = true
        if (powerReceiverRegistered) {
            try {
                unregisterReceiver(powerReceiver)
            } catch (_: Throwable) {
            }
            powerReceiverRegistered = false
        }
        threadScroll?.cancelPending()
        releaseBackdrop()
        ui.removeCallbacksAndMessages(null)
        io.shutdownNow()
        super.onDestroy()
    }

    /** Same chat posted again (a new message): add the new lines to the conversation. */
    private fun newPost(sbn: StatusBarNotification) {
        val cur = current ?: return
        if (closing) return
        val same = sbn.key == cur.key || (sbn.packageName == cur.packageName && sbn.notification.shortcutId != null && sbn.notification.shortcutId == cur.notification.shortcutId)
        if (!same) return
        current = sbn
        val list = thread ?: return
        val scroll = threadScroll ?: return
        val ex = sbn.notification.extras ?: Bundle()
        val incoming = messages(ex)
        if (incoming.isEmpty()) return
        if (!isGroupChat && detectGroupChat(ex, incoming)) isGroupChat = true
        val left = HashMap<String, Int>()
        for (k in shownSigs) left[k] = (left[k] ?: 0) + 1
        var added = 0
        for (m in incoming) {
            val k = sig(m)
            val n = left[k] ?: 0
            if (n > 0) {
                left[k] = n - 1
                continue
            }
            shownSigs += k
            // Your own reply coming back: already on screen.
            if (m.mine || m.text.toString().trim() in sentTexts) continue
            val entry = appendMessageToThread(list, m, pic = null)
            val b = entry.wrap
            val popDur = scaledMs(320L)
            if (popDur > 0L) {
                b.animate().cancel()
                b.alpha = 0f
                b.translationY = dpf(14f)
                b.scaleX = 0.86f
                b.scaleY = 0.86f
                b.rotation = 0f
                b.addOnLayoutChangeListener(object : View.OnLayoutChangeListener {
                    override fun onLayoutChange(v: View, l: Int, t: Int, rr: Int, bb: Int, ol: Int, ot: Int, orr: Int, ob: Int) {
                        v.removeOnLayoutChangeListener(this)
                        v.pivotX = dpf(8f)
                        v.pivotY = (bb - t).toFloat()
                    }
                })
                b.animate()
                    .alpha(1f)
                    .translationY(0f)
                    .scaleX(1f)
                    .scaleY(1f)
                    .setStartDelay(scaledMs(40L + added * 55L))
                    .setDuration(popDur)
                    .setInterpolator(Springy(0.45f))
                    .withLayer()
                    .start()
            }
            added++
        }
        if (added > 0) {
            scroll.scrollToNewest(smooth = true)
            if (haptics) window.decorView.performHapticFeedback(android.view.HapticFeedbackConstants.CLOCK_TICK)
        }
    }

    @Deprecated("Deprecated in Java")
    override fun onBackPressed() {
        close()
    }

    private fun load(i: Intent?) {
        val key = i?.getStringExtra(EXTRA_KEY)
        val listener = HaloNotificationListener.instance
        val sbn = if (key == null || listener == null) null else listener.find(key)
        if (sbn == null) {
            Toast.makeText(this, "That notification is gone", Toast.LENGTH_SHORT).show()
            finish()
            return
        }
        current = sbn
        shownSigs.clear()
        sentTexts.clear()
        threadEntries.clear()
        lastDateDayKey = -1L
        isGroupChat = false
        sendStatus = null
        imeAnimating = false
        threadScroll?.cancelPending()
        releaseBackdrop()
        setContentView(build(sbn, listener!!))
    }

    private fun label(t: CharSequence, sp: Float, color: Int, bold: Boolean): TextView = TextView(this).apply {
        text = t
        setTextSize(TypedValue.COMPLEX_UNIT_SP, sp)
        setTextColor(color)
        if (bold) setTypeface(typeface, Typeface.BOLD)
    }

    private fun pill(color: Int, radius: Float, stroke: Boolean = true, strokeAlpha: Int = 44) = GradientDrawable().apply {
        setColor(color)
        cornerRadius = radius
        if (stroke) setStroke(dp(1), Color.argb(strokeAlpha, 255, 255, 255))
    }

    private fun circle(color: Int, stroke: Boolean = true, strokeAlpha: Int = 48) = GradientDrawable().apply {
        shape = GradientDrawable.OVAL
        setColor(color)
        if (stroke) setStroke(dp(1), Color.argb(strokeAlpha, 255, 255, 255))
    }

    /**
     * Dips on touch and eases back, never past its size. The dip waits for
     * Android's tap delay, so starting a scroll doesn't make things dip and pop.
     */
    @android.annotation.SuppressLint("ClickableViewAccessibility")
    private fun View.pressy() {
        val slop = android.view.ViewConfiguration.get(context).scaledTouchSlop
        var dx = 0f
        var dy = 0f
        val press = Runnable {
            val dur = scaledMs(90L)
            animate().cancel()
            if (dur <= 0L) {
                scaleX = 0.90f
                scaleY = 0.90f
            } else {
                animate().scaleX(0.88f).scaleY(0.88f).setDuration(dur).setInterpolator(DecelerateInterpolator(1.6f)).start()
            }
            if (haptics) performHapticFeedback(android.view.HapticFeedbackConstants.KEYBOARD_TAP)
        }
        fun release(v: View) {
            v.removeCallbacks(press)
            v.animate().cancel()
            val dur = scaledMs(380L)
            if (dur <= 0L) {
                v.scaleX = 1f
                v.scaleY = 1f
            } else {
                v.animate().scaleX(1f).scaleY(1f).setDuration(dur).setInterpolator(android.view.animation.OvershootInterpolator(3.0f)).start()
            }
        }
        setOnTouchListener { v, e ->
            when (e.actionMasked) {
                android.view.MotionEvent.ACTION_DOWN -> {
                    dx = e.x
                    dy = e.y
                    v.postDelayed(press, android.view.ViewConfiguration.getTapTimeout().toLong())
                }
                android.view.MotionEvent.ACTION_MOVE -> if (kotlin.math.abs(e.x - dx) > slop || kotlin.math.abs(e.y - dy) > slop) release(v)
                android.view.MotionEvent.ACTION_UP, android.view.MotionEvent.ACTION_CANCEL -> release(v)
            }
            false
        }
    }

    /**
     * Single clipped sheet host: clips the dark base, live video / GIF / photo
     * backdrop, dim scrim, foreground content, and top hairline rim with ONE
     * shared rounded-top Path so there are zero edge seams. Measures the
     * backdrop host ONCE at full screen height so resizing for the keyboard or
     * incoming messages never resizes the TextureView.
     */
    private inner class SheetContainer(
        ctx: Context,
        private val backdropHost: View,
        private val contentHost: View,
        private val cornerRadius: Float,
    ) : ViewGroup(ctx) {
        private val fixedBackdropH = max(resources.displayMetrics.heightPixels, resources.displayMetrics.widthPixels)
        private val clipPath = Path()
        private val clipRect = RectF()
        private val rimRect = RectF()
        private val radii = floatArrayOf(cornerRadius, cornerRadius, cornerRadius, cornerRadius, 0f, 0f, 0f, 0f)
        private val rimStroke = dpf(1f)
        private val rimPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeWidth = rimStroke
            color = Color.argb(44, 255, 255, 255)
        }
        private val basePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.FILL
            color = cardColor
        }

        init {
            isClickable = true
            elevation = dpf(12f)
            outlineProvider = object : ViewOutlineProvider() {
                override fun getOutline(v: View, outline: Outline) {
                    outline.setRoundRect(0, 0, v.width, v.height + cornerRadius.roundToInt(), cornerRadius)
                }
            }
            addView(backdropHost)
            addView(contentHost)
        }

        override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
            contentHost.measure(widthMeasureSpec, heightMeasureSpec)
            val w = contentHost.measuredWidth
            val h = contentHost.measuredHeight
            val bw = MeasureSpec.makeMeasureSpec(w.coerceAtLeast(1), MeasureSpec.EXACTLY)
            val bh = MeasureSpec.makeMeasureSpec(max(fixedBackdropH, h).coerceAtLeast(1), MeasureSpec.EXACTLY)
            backdropHost.measure(bw, bh)
            setMeasuredDimension(w, h)
        }

        override fun onLayout(changed: Boolean, l: Int, t: Int, r: Int, b: Int) {
            val w = r - l
            val h = b - t
            backdropHost.layout(0, 0, w, max(fixedBackdropH, h))
            contentHost.layout(0, 0, w, h)
            updateBackdropViewport(w, h)
        }

        override fun dispatchDraw(canvas: Canvas) {
            val w = width.toFloat()
            val h = height.toFloat()
            if (w <= 0f || h <= 0f) return
            clipRect.set(0f, 0f, w, h)
            clipPath.reset()
            clipPath.addRoundRect(clipRect, radii, Path.Direction.CW)
            val save = canvas.save()
            canvas.clipPath(clipPath)
            canvas.drawRect(clipRect, basePaint)
            super.dispatchDraw(canvas)
            val half = rimStroke * 0.5f
            rimRect.set(half, half, w - half, h + cornerRadius)
            canvas.drawRoundRect(rimRect, cornerRadius - half, cornerRadius - half, rimPaint)
            canvas.restoreToCount(save)
        }
    }

    /**
     * Renders static photo or animated GIF wallpapers using the exact same
     * center-crop viewport math as LiveVideoView inside the fixed backdrop host.
     */
    private inner class BackdropStillView(ctx: Context) : View(ctx) {
        var bitmap: Bitmap? = null
            set(value) {
                field = value
                invalidate()
            }
        var animated: AnimatedImageDrawable? = null
            set(value) {
                if (field === value) return
                field?.callback = null
                field?.stop()
                field = value
                value?.callback = this
                invalidate()
            }
        private var vpW = 0f
        private var vpH = 0f
        private val bmpPaint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)

        fun setViewport(w: Float, h: Float) {
            if (kotlin.math.abs(vpW - w) < 0.5f && kotlin.math.abs(vpH - h) < 0.5f) return
            vpW = w
            vpH = h
            invalidate()
        }

        override fun verifyDrawable(who: android.graphics.drawable.Drawable): Boolean =
            who === animated || super.verifyDrawable(who)

        override fun invalidateDrawable(drawable: android.graphics.drawable.Drawable) {
            if (drawable === animated) invalidate() else super.invalidateDrawable(drawable)
        }

        override fun onDraw(canvas: Canvas) {
            val vw = if (vpW > 1f) vpW else width.toFloat()
            val vh = if (vpH > 1f) vpH else height.toFloat()
            if (vw <= 1f || vh <= 1f) return
            val anim = animated
            if (anim != null) {
                val dw = anim.intrinsicWidth.takeIf { it > 0 } ?: vw.toInt()
                val dh = anim.intrinsicHeight.takeIf { it > 0 } ?: vh.toInt()
                val scale = LiveMedia.computeBackdropCropScale(vw, vh, dw, dh, 1f)
                val outW = (dw * scale).roundToInt().coerceAtLeast(1)
                val outH = (dh * scale).roundToInt().coerceAtLeast(1)
                val left = ((vw - outW) * 0.5f).roundToInt()
                val top = ((vh - outH) * 0.5f).roundToInt()
                anim.setBounds(left, top, left + outW, top + outH)
                anim.draw(canvas)
                return
            }
            val bmp = bitmap ?: return
            if (bmp.isRecycled || bmp.width <= 0 || bmp.height <= 0) return
            val scale = LiveMedia.computeBackdropCropScale(vw, vh, bmp.width, bmp.height, 1f)
            val outW = bmp.width * scale
            val outH = bmp.height * scale
            val left = (vw - outW) * 0.5f
            val top = (vh - outH) * 0.5f
            canvas.save()
            canvas.translate(left, top)
            canvas.scale(scale, scale)
            canvas.drawBitmap(bmp, 0f, 0f, bmpPaint)
            canvas.restore()
        }
    }

    /** Uniform contrast dim matching the panel plus a gentle bottom readability gradient. */
    private inner class BackdropDimView(ctx: Context) : View(ctx) {
        private var dim = 0.45f
        private val flatPaint = Paint()
        private val gradPaint = Paint()
        private var lastGradH = -1f

        fun configure(h: Float, dimStrength: Float) {
            dim = dimStrength.coerceIn(0.34f, 0.90f)
            flatPaint.color = Color.argb((255 * dim).roundToInt(), 0, 0, 0)
            if (kotlin.math.abs(lastGradH - h) > 1f && h > 1f) {
                lastGradH = h
                gradPaint.shader = LinearGradient(
                    0f,
                    0f,
                    0f,
                    h,
                    Color.argb(0, 0, 0, 0),
                    Color.argb(115, 0, 0, 0),
                    Shader.TileMode.CLAMP,
                )
            }
            invalidate()
        }

        override fun onDraw(canvas: Canvas) {
            val w = width.toFloat()
            val h = height.toFloat()
            if (w <= 1f || h <= 1f) return
            canvas.drawRect(0f, 0f, w, h, flatPaint)
            if (gradPaint.shader != null) {
                canvas.drawRect(0f, 0f, w, h, gradPaint)
            }
        }
    }

    private fun updateBackdropViewport(sheetW: Int, sheetH: Int) {
        if (sheetW <= 0 || sheetH <= 0) return
        // Never resize or rescale the wallpaper or video during keyboard animation or IME inset changes.
        if (imeAnimating || (currentImeBottom > 0 && stableBackdropViewportH > 0f && stableBackdropViewportW == sheetW)) {
            return
        }
        val minStableH = resources.displayMetrics.heightPixels * 0.62f
        val targetH = if (stableBackdropViewportW == sheetW && stableBackdropViewportH > 0f) {
            max(stableBackdropViewportH, sheetH.toFloat())
        } else {
            max(sheetH.toFloat(), minStableH)
        }
        if (stableBackdropViewportW == sheetW && kotlin.math.abs(stableBackdropViewportH - targetH) < 1f) {
            return
        }
        stableBackdropViewportW = sheetW
        stableBackdropViewportH = targetH
        val vw = sheetW.toFloat()
        backdropVideo?.setViewport(vw * 0.5f, targetH * 0.5f, vw, targetH, 1f)
        backdropStill?.setViewport(vw, targetH)
        backdropDim?.configure(targetH, backdropDimStrength)
    }

    /**
     * Thread list container that can cleanly hide a single top-straddling clipped child at rest
     * during draw without fighting child.alpha arrival or lift animations.
     */
    private inner class ThreadListLayout(ctx: Context) : LinearLayout(ctx) {
        var restClippedChild: View? = null
        var restClippedAlpha: Float = 1f

        init {
            orientation = VERTICAL
        }

        override fun drawChild(canvas: Canvas, child: View, drawingTime: Long): Boolean {
            if (child === restClippedChild && restClippedAlpha < 0.99f) {
                if (restClippedAlpha <= 0.01f) return false
                val alphaByte = (restClippedAlpha * 255f).roundToInt().coerceIn(0, 255)
                val save = canvas.saveLayerAlpha(
                    child.left.toFloat(),
                    child.top.toFloat(),
                    child.right.toFloat(),
                    child.bottom.toFloat(),
                    alphaByte,
                )
                val res = super.drawChild(canvas, child, drawingTime)
                canvas.restoreToCount(save)
                return res
            }
            return super.drawChild(canvas, child, drawingTime)
        }
    }

    /**
     * Conversation ScrollView with strict overflow-only top/bottom fading edges, synchronous
     * bottom pinning through keyboard animations (zero jump, never steals EditText focus),
     * and clean top-edge settling so no message is left half clipped when scrolling stops.
     */
    private inner class ThreadScrollView(
        ctx: Context,
        private val listView: ThreadListLayout,
    ) : ScrollView(ctx) {
        var stickToBottom = true
            private set
        private var initialPinned = false
        private var userTouching = false
        private var scrollMoving = false
        private var programmaticScroll = false
        private var snapping = false
        private var lastSettledY = -1
        private var topFadeFactor = 0f
        private var topFadeAnim: android.animation.ValueAnimator? = null
        private var clipHideAnim: android.animation.ValueAnimator? = null

        private val settleCheck = Runnable { onScrollSettleTick() }

        init {
            isVerticalScrollBarEnabled = false
            overScrollMode = View.OVER_SCROLL_NEVER
            isFillViewport = false
            isVerticalFadingEdgeEnabled = true
            setFadingEdgeLength(dp(22))
            addView(listView)
        }

        fun maxScrollY(): Int {
            val avail = (height - paddingTop - paddingBottom).coerceAtLeast(0)
            return (listView.height - avail).coerceAtLeast(0)
        }

        override fun getTopFadingEdgeStrength(): Float {
            val maxY = maxScrollY()
            if (maxY <= 0 || scrollY <= 1) return 0f
            val len = verticalFadingEdgeLength.coerceAtLeast(1)
            val base = (scrollY.toFloat() / len).coerceIn(0f, 1f)
            return base * topFadeFactor
        }

        override fun getBottomFadingEdgeStrength(): Float {
            val maxY = maxScrollY()
            if (maxY <= 0) return 0f
            val rem = maxY - scrollY
            if (rem <= 1) return 0f
            val len = verticalFadingEdgeLength.coerceAtLeast(1)
            return (rem.toFloat() / len).coerceIn(0f, 1f)
        }

        private fun animateTopFade(target: Float, instant: Boolean = false) {
            val clamped = target.coerceIn(0f, 1f)
            if (kotlin.math.abs(topFadeFactor - clamped) < 0.01f && topFadeAnim == null) return
            topFadeAnim?.cancel()
            topFadeAnim = null
            val dur = if (instant) 0L else scaledMs(120L)
            if (dur <= 0L) {
                topFadeFactor = clamped
                invalidate()
                return
            }
            topFadeAnim = android.animation.ValueAnimator.ofFloat(topFadeFactor, clamped).apply {
                duration = dur
                interpolator = DecelerateInterpolator(1.5f)
                addUpdateListener {
                    topFadeFactor = it.animatedValue as Float
                    invalidate()
                }
                start()
            }
        }

        private fun setRestClipped(targetView: View?, hide: Boolean, instant: Boolean = false) {
            if (!hide || targetView == null) {
                if (listView.restClippedChild == null) return
                clipHideAnim?.cancel()
                clipHideAnim = null
                val dur = if (instant) 0L else scaledMs(100L)
                if (dur <= 0L) {
                    listView.restClippedAlpha = 1f
                    listView.restClippedChild = null
                    listView.invalidate()
                    return
                }
                clipHideAnim = android.animation.ValueAnimator.ofFloat(listView.restClippedAlpha, 1f).apply {
                    duration = dur
                    interpolator = DecelerateInterpolator(1.4f)
                    addUpdateListener {
                        listView.restClippedAlpha = it.animatedValue as Float
                        listView.invalidate()
                    }
                    addListener(object : android.animation.AnimatorListenerAdapter() {
                        override fun onAnimationEnd(animation: android.animation.Animator) {
                            if (listView.restClippedAlpha >= 0.99f) {
                                listView.restClippedChild = null
                                listView.invalidate()
                            }
                        }
                    })
                    start()
                }
                return
            }
            if (listView.restClippedChild === targetView && listView.restClippedAlpha <= 0.01f && clipHideAnim == null) {
                return
            }
            clipHideAnim?.cancel()
            clipHideAnim = null
            if (listView.restClippedChild !== targetView) {
                listView.restClippedChild = targetView
                listView.restClippedAlpha = 1f
            }
            val dur = if (instant) 0L else scaledMs(130L)
            if (dur <= 0L) {
                listView.restClippedAlpha = 0f
                listView.invalidate()
                return
            }
            clipHideAnim = android.animation.ValueAnimator.ofFloat(listView.restClippedAlpha, 0f).apply {
                duration = dur
                interpolator = DecelerateInterpolator(1.4f)
                addUpdateListener {
                    listView.restClippedAlpha = it.animatedValue as Float
                    listView.invalidate()
                }
                start()
            }
        }

        private fun findStraddlingTopChild(): Pair<Int, View>? {
            val y = scrollY
            if (y <= 1) return null
            for (i in 0 until listView.childCount) {
                val c = listView.getChildAt(i)
                if (c.visibility == View.GONE) continue
                if (c.bottom <= y) continue
                if (c.top < y && c.bottom > y) return i to c
                break
            }
            return null
        }

        private fun applyRestClipState(instant: Boolean) {
            val maxY = maxScrollY()
            if (maxY <= 0 || scrollY <= 1) {
                setRestClipped(null, hide = false, instant = instant)
                animateTopFade(0f, instant = instant)
                return
            }
            val straddling = findStraddlingTopChild()
            if (straddling == null) {
                setRestClipped(null, hide = false, instant = instant)
                animateTopFade(0f, instant = instant)
                return
            }
            val (idx, child) = straddling
            val hiddenTop = scrollY - child.top
            val isNewest = idx >= listView.childCount - 1
            val hasFullBelow = child.bottom < scrollY + height - dp(24)
            if (hiddenTop > dp(3) && !isNewest && hasFullBelow) {
                setRestClipped(child, hide = true, instant = instant)
                animateTopFade(0f, instant = instant)
            } else {
                setRestClipped(null, hide = false, instant = instant)
                animateTopFade(if (hiddenTop > dp(3)) 1f else 0f, instant = instant)
            }
        }

        private fun scheduleSettleCheck(delayMs: Long) {
            removeCallbacks(settleCheck)
            postDelayed(settleCheck, delayMs)
        }

        private fun onScrollSettleTick() {
            if (userTouching || imeAnimating) return
            val y = scrollY
            if (y != lastSettledY) {
                lastSettledY = y
                scheduleSettleCheck(80L)
                return
            }
            scrollMoving = false
            val maxY = maxScrollY()
            if (maxY <= 0 || y <= 1) {
                snapping = false
                setRestClipped(null, hide = false)
                animateTopFade(0f)
                return
            }
            if (y < maxY - dp(2)) {
                val straddling = findStraddlingTopChild()
                if (straddling != null && !snapping) {
                    val (idx, child) = straddling
                    val hiddenTop = y - child.top
                    val visibleBot = child.bottom - y
                    if (hiddenTop > dp(2) && visibleBot > dp(2)) {
                        val nextChild = if (idx in 0 until listView.childCount - 1) listView.getChildAt(idx + 1) else null
                        val targetY = if (visibleBot >= child.height * 0.5f || nextChild == null) {
                            (child.top - listView.paddingTop).coerceAtLeast(0)
                        } else {
                            (nextChild.top - listView.paddingTop).coerceIn(0, maxY)
                        }
                        if (kotlin.math.abs(targetY - y) > dp(2)) {
                            snapping = true
                            programmaticScroll = true
                            if (scaledMs(180L) <= 0L) {
                                scrollTo(0, targetY)
                            } else {
                                smoothScrollTo(0, targetY)
                            }
                            programmaticScroll = false
                            lastSettledY = targetY
                            scheduleSettleCheck(220L)
                            return
                        }
                    }
                }
                snapping = false
                applyRestClipState(instant = false)
            } else {
                snapping = false
                applyRestClipState(instant = false)
            }
        }

        fun pinToBottomNow(instant: Boolean = true) {
            stickToBottom = true
            removeCallbacks(settleCheck)
            scrollMoving = false
            snapping = false
            val maxY = maxScrollY()
            if (scrollY != maxY) {
                programmaticScroll = true
                scrollTo(0, maxY)
                programmaticScroll = false
            }
            applyRestClipState(instant = instant)
        }

        fun scrollToNewest(smooth: Boolean, forceStick: Boolean = false) {
            if (!forceStick && !stickToBottom) return
            stickToBottom = true
            removeCallbacks(settleCheck)
            snapping = false
            setRestClipped(null, hide = false, instant = true)
            post {
                if (destroyed) return@post
                val maxY = maxScrollY()
                if (maxY <= 0) {
                    pinToBottomNow(instant = true)
                    return@post
                }
                if (!smooth || scaledMs(220L) <= 0L || kotlin.math.abs(maxY - scrollY) <= dp(2)) {
                    pinToBottomNow(instant = false)
                } else {
                    animateTopFade(1f)
                    scrollMoving = true
                    programmaticScroll = true
                    smoothScrollTo(0, maxY)
                    programmaticScroll = false
                    lastSettledY = scrollY
                    scheduleSettleCheck(140L)
                }
            }
        }

        fun onImeAnimationEnded() {
            if (stickToBottom) {
                pinToBottomNow(instant = false)
            } else {
                val maxY = maxScrollY()
                if (scrollY > maxY) {
                    programmaticScroll = true
                    scrollTo(0, maxY)
                    programmaticScroll = false
                }
                applyRestClipState(instant = false)
            }
        }

        fun cancelPending() {
            removeCallbacks(settleCheck)
            topFadeAnim?.cancel()
            topFadeAnim = null
            clipHideAnim?.cancel()
            clipHideAnim = null
        }

        override fun onLayout(changed: Boolean, l: Int, t: Int, r: Int, b: Int) {
            super.onLayout(changed, l, t, r, b)
            val maxY = maxScrollY()
            if (!initialPinned && height > 0) {
                initialPinned = true
                pinToBottomNow(instant = true)
                return
            }
            if (stickToBottom) {
                val moved = scrollY != maxY
                if (moved) {
                    programmaticScroll = true
                    scrollTo(0, maxY)
                    programmaticScroll = false
                }
                if (maxY <= 0) {
                    setRestClipped(null, hide = false, instant = true)
                    animateTopFade(0f, instant = true)
                } else if (imeAnimating) {
                    setRestClipped(null, hide = false, instant = true)
                    animateTopFade(1f, instant = true)
                } else if (!scrollMoving && !userTouching) {
                    applyRestClipState(instant = !moved)
                }
            } else if (scrollY > maxY) {
                programmaticScroll = true
                scrollTo(0, maxY)
                programmaticScroll = false
                if (maxY <= 0) {
                    setRestClipped(null, hide = false, instant = true)
                    animateTopFade(0f, instant = true)
                }
            }
        }

        override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
            super.onSizeChanged(w, h, oldw, oldh)
            if (h != oldh && h > 0) {
                val maxY = maxScrollY()
                if (stickToBottom && scrollY != maxY) {
                    programmaticScroll = true
                    scrollTo(0, maxY)
                    programmaticScroll = false
                }
                if (maxY <= 0) {
                    setRestClipped(null, hide = false, instant = true)
                    animateTopFade(0f, instant = true)
                } else if (imeAnimating) {
                    setRestClipped(null, hide = false, instant = true)
                    animateTopFade(1f, instant = true)
                }
            }
        }

        @android.annotation.SuppressLint("ClickableViewAccessibility")
        override fun onTouchEvent(ev: android.view.MotionEvent): Boolean {
            when (ev.actionMasked) {
                android.view.MotionEvent.ACTION_DOWN, android.view.MotionEvent.ACTION_MOVE -> {
                    userTouching = true
                    snapping = false
                    removeCallbacks(settleCheck)
                    if (maxScrollY() > 0) {
                        setRestClipped(null, hide = false)
                        if (scrollY > 1) animateTopFade(1f)
                    }
                }
                android.view.MotionEvent.ACTION_UP, android.view.MotionEvent.ACTION_CANCEL -> {
                    userTouching = false
                    lastSettledY = scrollY
                    scheduleSettleCheck(95L)
                }
            }
            return super.onTouchEvent(ev)
        }

        override fun onScrollChanged(l: Int, t: Int, oldl: Int, oldt: Int) {
            super.onScrollChanged(l, t, oldl, oldt)
            val maxY = maxScrollY()
            if (!programmaticScroll && (userTouching || scrollMoving)) {
                stickToBottom = (maxY <= 0) || (maxY - t <= dp(20))
            }
            if (maxY <= 0 || t <= 1) {
                animateTopFade(0f, instant = true)
                setRestClipped(null, hide = false, instant = true)
            } else if (userTouching || scrollMoving) {
                if (topFadeFactor < 0.99f) animateTopFade(1f)
            }
            if (!userTouching && !programmaticScroll && !imeAnimating) {
                scrollMoving = true
                lastSettledY = t
                scheduleSettleCheck(95L)
            }
        }
    }

    private fun animateBackdropAlpha(target: Float, instant: Boolean = false) {
        backdropFadeAnim?.cancel()
        backdropFadeAnim = null
        val targetClamped = target.coerceIn(0f, 1f)
        val dur = if (instant) 0L else scaledMs(220L)
        if (dur <= 0L || kotlin.math.abs(backdropAlpha - targetClamped) < 0.01f) {
            backdropAlpha = targetClamped
            applyBackdropAlpha()
            return
        }
        backdropFadeAnim = android.animation.ValueAnimator.ofFloat(backdropAlpha, targetClamped).apply {
            duration = dur
            interpolator = DecelerateInterpolator(1.6f)
            addUpdateListener {
                backdropAlpha = it.animatedValue as Float
                applyBackdropAlpha()
            }
            start()
        }
    }

    private fun applyBackdropAlpha() {
        val b = loadedBackdrop
        val useVideo = b != null && b.kind == MediaKind.VIDEO && b.videoFile != null && !lowPower
        val v = backdropVideo
        val vReady = useVideo && v != null && v.firstFrameRendered && v.transformReady
        backdropVideoHost?.let { host ->
            host.visibility = if (useVideo) View.VISIBLE else View.GONE
            // Keep alpha at 0.001f (0/255 invisible) while waiting for the first decoded frame
            // so HWUI still drives TextureView surface updates on all devices without any flash.
            host.alpha = when {
                !useVideo -> 0f
                vReady -> backdropAlpha.coerceIn(0.001f, 1f)
                else -> 0.001f
            }
        }
        v?.visibility = if (useVideo) View.VISIBLE else View.GONE
        backdropStill?.let { st ->
            if (useVideo) {
                // Never draw a still poster behind or over a playing video.
                st.visibility = View.GONE
                st.alpha = 0f
            } else if (b != null) {
                st.visibility = View.VISIBLE
                st.alpha = backdropAlpha
            } else {
                st.visibility = View.GONE
                st.alpha = 0f
            }
        }
        backdropDim?.alpha = when {
            b == null -> 0f
            useVideo && !vReady -> 0f
            else -> backdropAlpha
        }
    }

    private fun syncBackdropPlayback() {
        val b = loadedBackdrop ?: return
        val liveAllowed = activityStarted && screenActive && !lowPower && !closing
        when (b.kind) {
            MediaKind.VIDEO -> {
                val vid = backdropVideo
                val still = backdropStill
                if (lowPower) {
                    vid?.activePlayback = false
                    still?.animated = null
                    still?.bitmap = b.poster
                    backdropAlpha = 1f
                    applyBackdropAlpha()
                } else {
                    // Never keep a still poster behind a live video.
                    still?.animated = null
                    still?.bitmap = null
                    still?.visibility = View.GONE
                    if (vid != null) {
                        val file = b.videoFile
                        if (file != null && file.exists()) {
                            backdropVideoHost?.visibility = View.VISIBLE
                            vid.visibility = View.VISIBLE
                            if (vid.videoFile?.absolutePath != file.absolutePath || vid.currentVideoStamp() != b.stamp) {
                                backdropAlpha = 0f
                                vid.setVideo(file, b.stamp)
                            }
                            sheetContainer?.let { sc ->
                                if (sc.width > 0 && sc.height > 0) updateBackdropViewport(sc.width, sc.height)
                            }
                            vid.activePlayback = liveAllowed
                            if (vid.firstFrameRendered && vid.transformReady) {
                                if (backdropAlpha < 0.99f && liveAllowed) {
                                    animateBackdropAlpha(1f)
                                } else {
                                    applyBackdropAlpha()
                                }
                            } else {
                                // SurfaceTexture was recreated or player is still decoding frame 1:
                                // hold at alpha 0 until PLAYING fires with the right crop.
                                backdropFadeAnim?.cancel()
                                backdropFadeAnim = null
                                backdropAlpha = 0f
                                applyBackdropAlpha()
                            }
                        }
                    }
                }
            }
            MediaKind.GIF -> {
                backdropVideo?.activePlayback = false
                backdropVideo?.visibility = View.GONE
                val still = backdropStill
                val anim = b.animatedDrawable
                if (still != null) {
                    if (anim != null && !lowPower) {
                        still.bitmap = null
                        still.animated = anim
                        if (liveAllowed) anim.start() else anim.stop()
                    } else {
                        anim?.stop()
                        still.animated = null
                        still.bitmap = b.poster
                    }
                }
                applyBackdropAlpha()
            }
            MediaKind.PHOTO -> {
                backdropVideo?.activePlayback = false
                backdropVideo?.visibility = View.GONE
                backdropStill?.animated = null
                backdropStill?.bitmap = b.poster
                applyBackdropAlpha()
            }
        }
    }

    private fun loadPanelBackdrop(targetContainer: SheetContainer) {
        val prefs = Prefs.get(this)
        if (prefs.getLong(Prefs.PANEL_PIC, 0L) == 0L) return
        backdropDimStrength = max(prefs.getInt(Prefs.PIC_DIM, 45).coerceIn(0, 90) / 100f, 0.34f)
        // Migrate legacy panel video wallpapers to video-only in the background if needed.
        LiveMedia.migrateSavedWallpaperToVideoOnlyAsync(this, Prefs.PANEL_PIC) {
            if (!destroyed && !isFinishing && sheetContainer === targetContainer) {
                loadPanelBackdrop(targetContainer)
            }
        }
        io.execute {
            val loaded = try {
                LiveMedia.loadBackdrop(this, prefs, Prefs.PANEL_PIC)
            } catch (_: Throwable) {
                null
            }
            if (loaded == null) return@execute
            ui.post {
                if (destroyed || isFinishing || sheetContainer !== targetContainer) {
                    loaded.animatedDrawable?.stop()
                    return@post
                }
                loadedBackdrop?.animatedDrawable?.stop()
                loadedBackdrop = loaded
                backdropAlpha = 0f
                if (targetContainer.width > 0 && targetContainer.height > 0) {
                    updateBackdropViewport(targetContainer.width, targetContainer.height)
                }
                if (loaded.kind == MediaKind.VIDEO && !lowPower && loaded.videoFile != null) {
                    // Video fades in only after LiveVideoView renders its first correctly cropped frame.
                    syncBackdropPlayback()
                } else {
                    syncBackdropPlayback()
                    animateBackdropAlpha(1f)
                }
            }
        }
    }

    private fun releaseBackdrop() {
        backdropFadeAnim?.cancel()
        backdropFadeAnim = null
        loadedBackdrop?.animatedDrawable?.stop()
        loadedBackdrop = null
        backdropStill?.animated = null
        backdropStill?.bitmap = null
        backdropVideo?.onStateChanged = null
        backdropVideo?.activePlayback = false
        backdropVideo?.releasePlayer()
        backdropVideo = null
        backdropVideoHost = null
        backdropStill = null
        backdropDim = null
        backdropAlpha = 0f
        stableBackdropViewportW = 0
        stableBackdropViewportH = 0f
    }

    /** Group chats: each person's name gets its own colour, like WhatsApp. */
    private fun senderColor(name: String): Int {
        val c = intArrayOf(0xFF7FD3FF.toInt(), 0xFFFF9F7A.toInt(), 0xFFB3A6FF.toInt(), 0xFF7FE0A8.toInt(), 0xFFFFD36B.toInt(), 0xFFFF8FB8.toInt(), 0xFF6FE3E0.toInt())
        return c[(name.hashCode() and 0x7fffffff) % c.size]
    }

    @android.annotation.SuppressLint("ClickableViewAccessibility")
    private fun build(sbn: StatusBarNotification, listener: HaloNotificationListener): View {
        val n = sbn.notification
        val ex = n.extras ?: Bundle()
        val app = listener.appName(sbn.packageName)
        val title = listener.richOf(sbn, false).title.ifEmpty { app }
        val avatar = listener.iconBitmap(n.getLargeIcon())
        val appIcon = listener.appIcon(sbn.packageName)
        val replyAction = HaloNotificationListener.replyActionOf(n)
        val readAction = n.actions?.firstOrNull { a ->
            val t = a.title?.toString()?.lowercase().orEmpty()
            t.contains("read") && a.remoteInputs.isNullOrEmpty()
        }
        val anim = mutableListOf<View>()

        val root = FrameLayout(this).apply { setOnClickListener { close() } }
        this.root = root

        val backdropHost = FrameLayout(this)
        val videoHost = FrameLayout(this).apply {
            visibility = View.GONE
            alpha = 0f
        }
        val videoView = LiveVideoView(this).apply {
            requireExplicitViewport = true
            visibility = View.GONE
            alpha = 0f
            onStateChanged = { st ->
                if (st == LivePlaybackState.PLAYING && firstFrameRendered && transformReady && !closing && !lowPower) {
                    animateBackdropAlpha(1f)
                }
            }
        }
        videoHost.addView(videoView, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
        val stillView = BackdropStillView(this).apply {
            visibility = View.GONE
            alpha = 0f
        }
        val dimView = BackdropDimView(this).apply {
            alpha = 0f
        }
        backdropHost.addView(videoHost, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
        backdropHost.addView(stillView, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
        backdropHost.addView(dimView, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
        backdropVideoHost = videoHost
        backdropVideo = videoView
        backdropStill = stillView
        backdropDim = dimView

        val s = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            isClickable = true
            setBackgroundColor(Color.TRANSPARENT)
        }
        sheetContent = s
        val container = SheetContainer(this, backdropHost, s, dpf(28f))
        sheetContainer = container
        sheet = container
        currentImeBottom = 0
        loadPanelBackdrop(container)
        val basePad = dp(18)

        // Grab handle (drag the top of the sheet down to close).
        val top = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        top.addView(View(this).apply { background = pill(Color.argb(120, 255, 255, 255), dpf(2f), stroke = false) }, LinearLayout.LayoutParams(dp(38), dp(4)).apply {
            gravity = Gravity.CENTER_HORIZONTAL
            topMargin = dp(10)
            bottomMargin = dp(14)
        })

        // Header: picture (with the app's icon on it), name, app and time, ✕.
        val head = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val pic = FrameLayout(this)
        pic.addView(ImageView(this).apply {
            setImageBitmap(avatar ?: appIcon)
            scaleType = ImageView.ScaleType.CENTER_CROP
            outlineProvider = object : ViewOutlineProvider() {
                override fun getOutline(v: View, outline: Outline) {
                    if (avatar != null) outline.setOval(0, 0, v.width, v.height) else outline.setRoundRect(0, 0, v.width, v.height, dpf(12f))
                }
            }
            clipToOutline = true
        }, FrameLayout.LayoutParams(dp(46), dp(46)))
        if (avatar != null && appIcon != null) {
            pic.addView(ImageView(this).apply {
                setImageBitmap(appIcon)
                outlineProvider = object : ViewOutlineProvider() {
                    override fun getOutline(v: View, outline: Outline) {
                        outline.setRoundRect(0, 0, v.width, v.height, dpf(6f))
                    }
                }
                clipToOutline = true
            }, FrameLayout.LayoutParams(dp(20), dp(20), Gravity.BOTTOM or Gravity.END))
        }
        head.addView(pic, LinearLayout.LayoutParams(dp(52), dp(50)))
        val names = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(12), 0, dp(8), 0)
        }
        names.addView(label(title, 18f, text1, true).apply {
            maxLines = 1
            ellipsize = android.text.TextUtils.TruncateAt.END
        })
        val ago = DateUtils.getRelativeTimeSpanString(sbn.postTime, System.currentTimeMillis(), DateUtils.MINUTE_IN_MILLIS, DateUtils.FORMAT_ABBREV_RELATIVE)
        names.addView(label("$app · $ago", 12.5f, text2, false).apply { setPadding(0, dp(2), 0, 0) })
        head.addView(names, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        top.addView(head)
        s.addView(top, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
            marginStart = basePad
            marginEnd = basePad
        })
        anim += head

        // Conversation (or the full text). Takes whatever room is left and scrolls.
        val list = ThreadListLayout(this).apply {
            setPadding(basePad, dp(6), basePad, dp(6))
        }
        thread = list
        val messages = messages(ex)
        isGroupChat = detectGroupChat(ex, messages)
        if (messages.isEmpty()) {
            val body = ex.getCharSequence(Notification.EXTRA_BIG_TEXT)
                ?: ex.getCharSequence(Notification.EXTRA_TEXT)
                ?: ""
            // Posts with a picture (X, Instagram, news…): the picture sits in the bubble.
            val big = picture(ex)
            if (body.isNotBlank() || big != null) {
                appendMessageToThread(list, Msg(null, body, null, null, time = sbn.postTime, mine = false), pic = big)
            }
        } else {
            for (m in messages) {
                appendMessageToThread(list, m, pic = null)
                shownSigs += sig(m)
            }
            picture(ex)?.let {
                appendMessageToThread(list, Msg(null, "", null, null, time = sbn.postTime, mine = false), pic = it)
            }
        }
        // Only stagger the newest visible messages so long 30-message threads never delay open.
        val startStagger = (list.childCount - 6).coerceAtLeast(0)
        for (i in startStagger until list.childCount) anim += list.getChildAt(i)
        val scroll = ThreadScrollView(this, list)
        threadScroll = scroll
        s.addView(scroll, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply { topMargin = dp(6) })

        // Reply box: photo · text · send.
        if (replyAction != null) {
            val row = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.BOTTOM
            }
            val input = EditText(this).apply {
                hint = "Message"
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f)
                setTextColor(text1)
                setHintTextColor(textQuiet)
                maxLines = 5
                minHeight = dp(44)
                inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_CAP_SENTENCES or InputType.TYPE_TEXT_FLAG_MULTI_LINE
                imeOptions = EditorInfo.IME_ACTION_SEND
                background = pill(glassInputColor, dpf(20f), stroke = true, strokeAlpha = 48)
                setPadding(dp(16), dp(10), dp(16), dp(10))
            }
            val send = ImageView(this).apply {
                setImageResource(R.drawable.ic_send)
                setColorFilter(Color.argb(245, 255, 255, 255))
                val pad = dp(11)
                setPadding(pad, pad, pad, pad)
                background = circle(outgoingBubbleColor, stroke = true, strokeAlpha = 68)
                contentDescription = "Send"
                pressy()
                alpha = 0.45f
                scaleX = 0.88f
                scaleY = 0.88f
            }
            this.input = input
            // The send button wakes up when there's something to send.
            input.addTextChangedListener(object : android.text.TextWatcher {
                var on = false
                override fun beforeTextChanged(t: CharSequence?, a: Int, b: Int, c: Int) {}
                override fun onTextChanged(t: CharSequence?, a: Int, b: Int, c: Int) {}
                override fun afterTextChanged(e: android.text.Editable?) {
                    val now = !e.isNullOrBlank()
                    if (now == on) return
                    on = now
                    send.animate().cancel()
                    val dur = scaledMs(280L)
                    if (dur <= 0L) {
                        send.alpha = if (now) 1f else 0.45f
                        send.scaleX = if (now) 1f else 0.88f
                        send.scaleY = if (now) 1f else 0.88f
                    } else {
                        send.animate()
                            .alpha(if (now) 1f else 0.45f)
                            .scaleX(if (now) 1f else 0.88f)
                            .scaleY(if (now) 1f else 0.88f)
                            .setDuration(dur)
                            .setInterpolator(Springy(0.55f))
                            .start()
                    }
                }
            })
            val doSend = {
                val typed = input.text?.toString()?.trim().orEmpty()
                if (typed.isNotEmpty()) {
                    val latest = current?.notification?.let { HaloNotificationListener.replyActionOf(it) } ?: replyAction
                    if (sendReply(latest, typed)) {
                        sentTexts += typed
                        sendStatus?.let { old -> list.removeView(old) }
                        val sentMsg = Msg(null, typed, null, null, time = System.currentTimeMillis(), mine = true)
                        val sentEntry = appendMessageToThread(list, sentMsg, pic = null)
                        val mine = sentEntry.wrap
                        val status = label("Sending…", 11f, textQuiet, false).apply {
                            gravity = Gravity.END
                            setPadding(0, dp(3), dp(6), 0)
                            alpha = 0f
                        }
                        sendStatus = status
                        list.addView(status, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
                        input.setText("")
                        // Sent message lifts cleanly from the reply field into the chat with zero tilt.
                        val liftDur = scaledMs(380L)
                        if (liftDur > 0L) {
                            mine.animate().cancel()
                            mine.alpha = 0f
                            mine.rotation = 0f
                            mine.addOnLayoutChangeListener(object : View.OnLayoutChangeListener {
                                override fun onLayoutChange(v: View, l: Int, t: Int, rr: Int, bb: Int, ol: Int, ot: Int, orr: Int, ob: Int) {
                                    v.removeOnLayoutChangeListener(this)
                                    val a = IntArray(2)
                                    val b = IntArray(2)
                                    input.getLocationOnScreen(a)
                                    v.getLocationOnScreen(b)
                                    v.pivotX = (rr - l).toFloat() - dpf(8f)
                                    v.pivotY = (bb - t).toFloat()
                                    v.translationY = (a[1] - b[1]).toFloat().coerceIn(dpf(22f), dpf(240f))
                                    v.scaleX = 0.84f
                                    v.scaleY = 0.84f
                                    v.rotation = 0f
                                    v.animate()
                                        .alpha(1f)
                                        .translationY(0f)
                                        .scaleX(1f)
                                        .scaleY(1f)
                                        .setDuration(liftDur)
                                        .setInterpolator(Springy(0.42f))
                                        .withLayer()
                                        .start()
                                    status.animate().alpha(1f).setStartDelay(scaledMs(160L)).setDuration(scaledMs(180L)).start()
                                }
                            })
                        } else {
                            status.alpha = 1f
                        }
                        scroll.scrollToNewest(smooth = true, forceStick = true)
                        // Delivered to the app: "Sent", with a crisp pop (no tilt).
                        ui.postDelayed({
                            if (sendStatus === status) {
                                status.text = "Sent ✓"
                                status.setTextColor(text2)
                                val popDur = scaledMs(280L)
                                if (popDur > 0L) {
                                    status.scaleX = 0.85f
                                    status.scaleY = 0.85f
                                    status.pivotX = status.width.toFloat()
                                    status.animate().scaleX(1f).scaleY(1f).setDuration(popDur).setInterpolator(Springy(0.55f)).start()
                                }
                            }
                        }, 650L)
                        // Clean upward lift and reset on the send button, zero rotation.
                        val sendOutDur = scaledMs(130L)
                        if (sendOutDur > 0L) {
                            send.animate().cancel()
                            send.rotation = 0f
                            send.animate()
                                .translationY(-dpf(12f))
                                .scaleX(0.84f)
                                .scaleY(0.84f)
                                .alpha(0f)
                                .setDuration(sendOutDur)
                                .withEndAction {
                                    send.translationY = dpf(10f)
                                    send.rotation = 0f
                                    send.animate()
                                        .translationY(0f)
                                        .scaleX(0.88f)
                                        .scaleY(0.88f)
                                        .alpha(0.45f)
                                        .setDuration(scaledMs(300L))
                                        .setInterpolator(Springy(0.45f))
                                        .start()
                                }
                                .start()
                        }
                        if (haptics) window.decorView.performHapticFeedback(android.view.HapticFeedbackConstants.CLOCK_TICK)
                    } else {
                        Toast.makeText(this, "Couldn't send. Open the app to reply.", Toast.LENGTH_SHORT).show()
                    }
                }
            }
            send.setOnClickListener { doSend() }
            input.setOnEditorActionListener { _, actionId, _ ->
                if (actionId == EditorInfo.IME_ACTION_SEND) {
                    doSend()
                    true
                } else {
                    false
                }
            }
            // Quick replies: the app's own choices, Android's smart replies, then a few everyday ones.
            val replies = LinkedHashSet<String>()
            replyAction.remoteInputs?.firstOrNull()?.choices?.forEach { replies += it.toString() }
            listener.smartReplies(sbn).forEach { replies += it.toString() }
            if (replies.size < 4) listOf("👍", "Okay", "On my way", "Thanks!", "Can't talk now", "Call you later").forEach { replies += it }
            val chips = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                setPadding(basePad, 0, basePad, 0)
            }
            for ((i, r) in replies.take(7).withIndex()) {
                val c = label(r, 13f, text1, true).apply {
                    gravity = Gravity.CENTER
                    setPadding(dp(12), dp(8), dp(12), dp(8))
                    background = pill(glassInputColor, dpf(16f), stroke = true, strokeAlpha = 44)
                    HaloButtons.react(this, null, { haptics }, depth = 0.92f)
                    setOnClickListener { v ->
                        val chipDur = scaledMs(110L)
                        if (chipDur > 0L) {
                            v.animate().cancel()
                            v.animate().translationY(-dpf(8f)).scaleX(1.05f).scaleY(1.05f).setDuration(chipDur).withEndAction {
                                v.animate().translationY(0f).scaleX(1f).scaleY(1f).setDuration(scaledMs(300L)).setInterpolator(Springy(0.45f)).start()
                            }.start()
                        }
                        input.setText(r)
                        doSend()
                    }
                    val enterDur = scaledMs(340L)
                    if (enterDur > 0L) {
                        alpha = 0f
                        translationX = dpf(20f)
                        animate().alpha(1f).translationX(0f).setStartDelay(scaledMs(180L + i * 40L)).setDuration(enterDur).setInterpolator(Springy(0.42f)).start()
                    }
                }
                chips.addView(c, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { if (i > 0) marginStart = dp(8) })
            }
            val chipScroll = android.widget.HorizontalScrollView(this).apply {
                isHorizontalScrollBarEnabled = false
                isHorizontalFadingEdgeEnabled = true
                setFadingEdgeLength(dp(24))
                clipToPadding = false
                addView(chips)
            }
            s.addView(chipScroll, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { topMargin = dp(8) })
            row.addView(input, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
            row.addView(send, LinearLayout.LayoutParams(dp(44), dp(44)).apply { marginStart = dp(8) })
            s.addView(row, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                topMargin = dp(10)
                marginStart = basePad
                marginEnd = basePad
            })
            anim += row
        }

        // Buttons: one floating neutral glass bar matching the panel palette.
        val bar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(6), dp(6), dp(6), dp(6))
            background = pill(glassBarColor, dpf(28f), stroke = true, strokeAlpha = 46)
        }
        val tiles = mutableListOf<View>()
        val openPill = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
            background = pill(Colors.INK, dpf(22f), stroke = false)
            addView(ImageView(this@NotificationActivity).apply {
                setImageResource(R.drawable.ic_open)
                setColorFilter(Color.BLACK)
            }, LinearLayout.LayoutParams(dp(18), dp(18)).apply { marginEnd = dp(8) })
            addView(label("Open", 15f, Color.BLACK, true))
            HaloButtons.react(this, BtnStyle.MAIN, { haptics })
            setOnClickListener {
                // Opens the exact chat or post; falls back to the app itself.
                if (!Launch.send(this@NotificationActivity, n.contentIntent)) Launch.openApp(this@NotificationActivity, sbn.packageName)
                if ((n.flags and Notification.FLAG_AUTO_CANCEL) != 0) listener.dismiss(sbn.key)
                close()
            }
        }
        bar.addView(openPill, LinearLayout.LayoutParams(0, dp(52), 1.5f))
        tiles += openPill
        fun tile(icon: Int, name: String, onClick: () -> Unit) {
            val t = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                gravity = Gravity.CENTER
                setOnClickListener { onClick() }
            }
            t.addView(ImageView(this).apply {
                setImageResource(icon)
                setColorFilter(text1)
            }, LinearLayout.LayoutParams(dp(22), dp(22)))
            t.addView(label(name, 10.5f, text2, false).apply {
                gravity = Gravity.CENTER
                maxLines = 1
                ellipsize = android.text.TextUtils.TruncateAt.END
                setPadding(dp(2), dp(4), dp(2), 0)
            })
            HaloButtons.react(t, null, { haptics }, depth = 0.86f)
            bar.addView(t, LinearLayout.LayoutParams(0, dp(52), 1f))
            tiles += t
        }
        if (readAction != null) {
            tile(R.drawable.ic_check, "Read") {
                Launch.send(this, readAction.actionIntent)
                close()
            }
        }
        // The app's own buttons (Mute, Like, Repost, Archive, Call back...).
        val extras = n.actions?.filter { a ->
            a !== replyAction && a !== readAction && a.actionIntent != null && !a.title.isNullOrBlank()
        }.orEmpty()
        for (a in extras.take(2)) {
            val name = a.title.toString()
            val l = name.lowercase()
            val icon = when {
                l.contains("mute") || l.contains("silence") -> R.drawable.ic_bell_off
                l.contains("call") -> R.drawable.ic_call
                l.contains("like") || l.contains("love") || l.contains("heart") -> R.drawable.ic_heart
                l.contains("repost") || l.contains("retweet") || l.contains("share") -> R.drawable.ic_repost
                l.contains("archive") || l.contains("save") || l.contains("download") -> R.drawable.ic_download
                l.contains("done") || l.contains("ok") || l.contains("accept") -> R.drawable.ic_check
                else -> R.drawable.ic_bolt
            }
            tile(icon, name.replaceFirstChar { it.uppercase() }) {
                Launch.send(this, a.actionIntent)
                close()
            }
        }
        tile(R.drawable.ic_delete, "Clear") {
            listener.dismiss(sbn.key)
            close()
        }
        s.addView(bar, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
            topMargin = dp(14)
            marginStart = dp(14)
            marginEnd = dp(14)
        })

        root.addView(container, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.BOTTOM))

        // Room for the status bar on top; the navigation bar or keyboard below.
        // The keyboard is followed frame by frame, so the chat rises smoothly with it
        // without resizing the wallpaper or video backdrop.
        var bars = 0
        var ime = 0
        fun pad() {
            currentImeBottom = ime
            val nextPad = dp(14) + maxOf(bars, ime)
            if (s.paddingBottom != nextPad) {
                s.setPadding(0, 0, 0, nextPad)
            }
        }
        root.setOnApplyWindowInsetsListener { _, insets ->
            val sb = insets.getInsets(WindowInsets.Type.systemBars())
            root.setPadding(0, sb.top + dp(12), 0, 0)
            bars = sb.bottom
            if (!imeAnimating) {
                ime = insets.getInsets(WindowInsets.Type.ime()).bottom
                pad()
            }
            insets
        }
        root.setWindowInsetsAnimationCallback(object : android.view.WindowInsetsAnimation.Callback(DISPATCH_MODE_CONTINUE_ON_SUBTREE) {
            override fun onPrepare(a: android.view.WindowInsetsAnimation) {
                if (a.typeMask and WindowInsets.Type.ime() != 0) imeAnimating = true
            }

            override fun onProgress(insets: WindowInsets, running: MutableList<android.view.WindowInsetsAnimation>): WindowInsets {
                if (imeAnimating) {
                    ime = insets.getInsets(WindowInsets.Type.ime()).bottom
                    pad()
                }
                return insets
            }

            override fun onEnd(a: android.view.WindowInsetsAnimation) {
                if (a.typeMask and WindowInsets.Type.ime() != 0) {
                    imeAnimating = false
                    root.rootWindowInsets?.let {
                        ime = it.getInsets(WindowInsets.Type.ime()).bottom
                        pad()
                    }
                    scroll.onImeAnimationEnded()
                }
            }
        })

        // Drag the top of the sheet down to close it.
        var downY = 0f
        var dragging = false
        var vt: android.view.VelocityTracker? = null
        top.setOnTouchListener { _, e ->
            when (e.actionMasked) {
                android.view.MotionEvent.ACTION_DOWN -> {
                    downY = e.rawY
                    dragging = false
                    vt?.recycle()
                    vt = android.view.VelocityTracker.obtain()
                    vt?.addMovement(e)
                    container.animate().cancel()
                }
                android.view.MotionEvent.ACTION_MOVE -> {
                    vt?.addMovement(e)
                    val dy = e.rawY - downY
                    if (dy > dp(6)) dragging = true
                    container.translationY = if (dy > 0) dy else dy * 0.15f
                }
                android.view.MotionEvent.ACTION_UP, android.view.MotionEvent.ACTION_CANCEL -> {
                    vt?.addMovement(e)
                    vt?.computeCurrentVelocity(1000)
                    val v = vt?.yVelocity ?: 0f
                    vt?.recycle()
                    vt = null
                    if (dragging && (container.translationY > container.height * 0.25f || v > 1200f)) {
                        close()
                    } else {
                        val snapDur = scaledMs(380L)
                        if (snapDur <= 0L) {
                            container.translationY = 0f
                        } else {
                            container.animate().translationY(0f).setDuration(snapDur).setInterpolator(Springy(0.4f)).start()
                        }
                    }
                }
            }
            true
        }

        // In: the sheet springs up, then everything inside follows.
        val openDur = scaledMs(460L)
        if (openDur > 0L) {
            container.translationY = resources.displayMetrics.heightPixels * 0.7f
            container.animate().translationY(0f).setInterpolator(Springy(0.3f)).setDuration(openDur).start()
            for ((i, v) in anim.withIndex()) {
                v.alpha = 0f
                v.translationY = dpf(18f)
                v.animate().alpha(1f).translationY(0f).setStartDelay(scaledMs(90L + i * 32L)).setDuration(scaledMs(380L)).setInterpolator(Springy(0.35f)).start()
            }
            for ((i, t) in tiles.withIndex()) {
                t.alpha = 0f
                t.scaleX = 0.6f
                t.scaleY = 0.6f
                t.animate().alpha(1f).scaleX(1f).scaleY(1f).setStartDelay(scaledMs(160L + i * 45L)).setDuration(scaledMs(420L)).setInterpolator(Springy(0.55f)).start()
            }
        }
        return root
    }

    private fun detectGroupChat(ex: Bundle, msgs: List<Msg>): Boolean {
        if (ex.getBoolean(Notification.EXTRA_IS_GROUP_CONVERSATION, false)) return true
        val distinctSenders = msgs.asSequence()
            .filter { !it.mine }
            .mapNotNull { it.sender?.trim()?.lowercase()?.takeIf { s -> s.isNotEmpty() } }
            .distinct()
            .count()
        return distinctSenders > 1
    }

    private fun startOfDayKey(timeMs: Long): Long {
        if (timeMs <= 0L) return 0L
        val cal = java.util.Calendar.getInstance()
        cal.timeInMillis = timeMs
        cal.set(java.util.Calendar.HOUR_OF_DAY, 0)
        cal.set(java.util.Calendar.MINUTE, 0)
        cal.set(java.util.Calendar.SECOND, 0)
        cal.set(java.util.Calendar.MILLISECOND, 0)
        return cal.timeInMillis
    }

    private fun formatDateLabel(dayStartMs: Long): String {
        val today = startOfDayKey(System.currentTimeMillis())
        val yesterday = today - 24L * 60L * 60L * 1000L
        return when (dayStartMs) {
            today -> "Today"
            yesterday -> "Yesterday"
            else -> {
                val nowCal = java.util.Calendar.getInstance()
                val msgCal = java.util.Calendar.getInstance().apply { timeInMillis = dayStartMs }
                val pattern = if (nowCal.get(java.util.Calendar.YEAR) == msgCal.get(java.util.Calendar.YEAR)) {
                    "EEE, d MMM"
                } else {
                    "d MMM yyyy"
                }
                java.text.SimpleDateFormat(pattern, java.util.Locale.getDefault()).format(java.util.Date(dayStartMs))
            }
        }
    }

    private fun formatMsgTime(timeMs: Long): String {
        if (timeMs <= 0L) return ""
        return android.text.format.DateFormat.getTimeFormat(this).format(java.util.Date(timeMs))
    }

    private fun dateSeparator(dayStartMs: Long): View {
        val row = FrameLayout(this)
        val chip = label(formatDateLabel(dayStartMs), 11f, Color.argb(178, 255, 255, 255), true).apply {
            setPadding(dp(12), dp(4), dp(12), dp(4))
            background = pill(Color.argb(68, 14, 15, 18), dpf(12f), stroke = true, strokeAlpha = 32)
        }
        row.addView(chip, FrameLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.CENTER))
        row.layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
            topMargin = if (threadEntries.isEmpty()) dp(2) else dp(12)
            bottomMargin = dp(6)
        }
        return row
    }

    private fun bubbleDrawable(mine: Boolean, pos: GroupPos): GradientDrawable {
        val r = dpf(20f)
        val join = dpf(6f)
        val radii = if (mine) {
            when (pos) {
                GroupPos.SOLO -> floatArrayOf(r, r, r, r, join, join, r, r)
                GroupPos.FIRST -> floatArrayOf(r, r, r, r, join, join, r, r)
                GroupPos.MIDDLE -> floatArrayOf(r, r, join, join, join, join, r, r)
                GroupPos.LAST -> floatArrayOf(r, r, join, join, r, r, r, r)
            }
        } else {
            when (pos) {
                GroupPos.SOLO -> floatArrayOf(r, r, r, r, r, r, join, join)
                GroupPos.FIRST -> floatArrayOf(r, r, r, r, r, r, join, join)
                GroupPos.MIDDLE -> floatArrayOf(join, join, r, r, r, r, join, join)
                GroupPos.LAST -> floatArrayOf(join, join, r, r, r, r, r, r)
            }
        }
        return GradientDrawable().apply {
            setColor(if (mine) outgoingBubbleColor else incomingBubbleColor)
            cornerRadii = radii
            setStroke(dp(1), Color.argb(if (mine) 68 else 44, 255, 255, 255))
        }
    }

    private fun canGroupWith(prev: ThreadEntry, next: Msg, nextDay: Long): Boolean {
        if (prev.msg.mine != next.mine) return false
        if (prev.dayKey != nextDay) return false
        if (!next.mine) {
            val a = prev.msg.sender?.trim().orEmpty()
            val b = next.sender?.trim().orEmpty()
            if (!a.equals(b, ignoreCase = true)) return false
        }
        if (prev.msg.time > 0L && next.time > 0L) {
            if (kotlin.math.abs(next.time - prev.msg.time) > 3L * 60_000L) return false
        }
        return true
    }

    private fun appendMessageToThread(list: LinearLayout, m: Msg, pic: Bitmap?): ThreadEntry {
        val dayKey = startOfDayKey(m.time)
        var addedSeparator = false
        if (dayKey > 0L && dayKey != lastDateDayKey) {
            list.addView(dateSeparator(dayKey))
            lastDateDayKey = dayKey
            addedSeparator = true
        }
        val prev = threadEntries.lastOrNull()
        val grouped = prev != null && !addedSeparator && canGroupWith(prev, m, dayKey)
        if (grouped && prev != null) {
            val updatedPrevPos = when (prev.groupPos) {
                GroupPos.SOLO -> GroupPos.FIRST
                GroupPos.LAST -> GroupPos.MIDDLE
                else -> prev.groupPos
            }
            if (updatedPrevPos != prev.groupPos) {
                prev.groupPos = updatedPrevPos
                prev.box.background = bubbleDrawable(prev.msg.mine, updatedPrevPos)
            }
            prev.timeView?.visibility = View.GONE
        }
        val pos = if (grouped) GroupPos.LAST else GroupPos.SOLO
        val showSender = isGroupChat && !m.mine && !grouped && !m.sender.isNullOrEmpty()
        val topGap = when {
            grouped -> dp(2)
            addedSeparator -> dp(2)
            threadEntries.isEmpty() -> dp(2)
            else -> dp(10)
        }
        val entry = buildBubbleEntry(m, dayKey, pos, showSender, topGap, pic)
        threadEntries += entry
        list.addView(entry.wrap)
        return entry
    }

    private fun buildBubbleEntry(
        m: Msg,
        dayKey: Long,
        pos: GroupPos,
        showSender: Boolean,
        topMarginPx: Int,
        pic: Bitmap? = null,
    ): ThreadEntry {
        val mine = m.mine
        val padH = dp(14)
        val maxBubbleW = (resources.displayMetrics.widthPixels * 0.75f).roundToInt().coerceAtLeast(dp(200))
        val maxContentW = (maxBubbleW - padH * 2).coerceAtLeast(dp(140))
        // Cap bubble width at ~75% of screen width while keeping every child WRAP_CONTENT (never
        // MATCH_PARENT alongside a WRAP_CONTENT timestamp) so LinearLayout.measureVertical() never
        // discards the message text width and crushes short messages down to the timestamp's width.
        val box = object : LinearLayout(this) {
            override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
                val specMode = MeasureSpec.getMode(widthMeasureSpec)
                val specSize = MeasureSpec.getSize(widthMeasureSpec)
                val cap = if (specMode == MeasureSpec.UNSPECIFIED) maxBubbleW else minOf(specSize, maxBubbleW)
                val bounded = MeasureSpec.makeMeasureSpec(
                    cap,
                    if (specMode == MeasureSpec.EXACTLY) MeasureSpec.EXACTLY else MeasureSpec.AT_MOST,
                )
                super.onMeasure(bounded, heightMeasureSpec)
            }
        }.apply {
            orientation = LinearLayout.VERTICAL
            setPadding(padH, dp(8), padH, dp(8))
            background = bubbleDrawable(mine, pos)
        }
        val wrapChildLp = {
            LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT)
        }
        if (showSender && !m.sender.isNullOrEmpty()) {
            box.addView(
                label(m.sender, 12f, senderColor(m.sender), true).apply {
                    maxLines = 1
                    ellipsize = android.text.TextUtils.TruncateAt.END
                    setPadding(0, 0, 0, dp(3))
                },
                wrapChildLp(),
            )
        }
        // A photo in the message: shown right here; tap to see it full screen.
        if (m.uri != null && (m.mime?.startsWith("image/") != false)) {
            val img = ImageView(this).apply {
                scaleType = ImageView.ScaleType.CENTER_CROP
                background = pill(Color.argb(36, 255, 255, 255), dpf(12f), stroke = false)
                outlineProvider = object : ViewOutlineProvider() {
                    override fun getOutline(v: View, outline: Outline) {
                        outline.setRoundRect(0, 0, v.width, v.height, dpf(12f))
                    }
                }
                clipToOutline = true
            }
            val imgSide = minOf(dp(230), maxContentW)
            box.addView(img, LinearLayout.LayoutParams(imgSide, imgSide).apply { bottomMargin = dp(6) })
            io.execute {
                val bmp = loadImage(m.uri)
                ui.post {
                    if (destroyed) return@post
                    if (bmp != null) {
                        img.setImageBitmap(bmp)
                        val dur = scaledMs(260L)
                        if (dur > 0L) {
                            img.alpha = 0f
                            img.scaleX = 1.04f
                            img.scaleY = 1.04f
                            img.animate().alpha(1f).scaleX(1f).scaleY(1f).setDuration(dur).start()
                        }
                        img.setOnClickListener { viewFull(bmp) }
                    } else {
                        img.visibility = View.GONE
                        box.addView(
                            label("Photo (open the chat to see it)", 13f, text2, false),
                            if (box.childCount > 1) 1 else 0,
                            wrapChildLp(),
                        )
                    }
                }
            }
        }
        if (pic != null) {
            box.addView(
                photo(pic),
                LinearLayout.LayoutParams(maxContentW, dp(220)).apply {
                    bottomMargin = if (m.text.isNotBlank()) dp(6) else 0
                },
            )
        }
        if (m.text.isNotBlank()) {
            box.addView(
                label(m.text, 15f, text1, false).apply {
                    setLineSpacing(0f, 1.15f)
                    hyphenationFrequency = android.text.Layout.HYPHENATION_FREQUENCY_NONE
                },
                wrapChildLp(),
            )
            // Hold a message to copy it (zero tilt).
            box.setOnLongClickListener { v ->
                if (haptics) v.performHapticFeedback(android.view.HapticFeedbackConstants.LONG_PRESS)
                getSystemService(android.content.ClipboardManager::class.java)?.setPrimaryClip(android.content.ClipData.newPlainText("message", m.text))
                val sqDur = scaledMs(90L)
                if (sqDur > 0L) {
                    v.animate().cancel()
                    v.animate().scaleX(0.96f).scaleY(0.96f).setDuration(sqDur).withEndAction {
                        v.animate().scaleX(1f).scaleY(1f).setDuration(scaledMs(320L)).setInterpolator(Springy(0.5f)).start()
                    }.start()
                }
                if (Build.VERSION.SDK_INT < 33) Toast.makeText(this, "Copied", Toast.LENGTH_SHORT).show()
                true
            }
        }
        val formattedTime = formatMsgTime(m.time)
        val timeView = if (formattedTime.isNotEmpty()) {
            label(formattedTime, 10.5f, textQuiet, false).apply {
                isSingleLine = true
                gravity = Gravity.END
                setPadding(0, dp(3), 0, 0)
            }.also { tv ->
                box.addView(tv, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                    gravity = Gravity.END
                })
            }
        } else {
            null
        }
        val wrap = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = if (mine) Gravity.END else Gravity.START
        }
        wrap.addView(box, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        wrap.layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
            topMargin = topMarginPx
        }
        return ThreadEntry(m, dayKey, wrap, box, timeView, pos)
    }

    private fun photo(b: android.graphics.Bitmap): View = ImageView(this).apply {
        setImageBitmap(b)
        scaleType = ImageView.ScaleType.CENTER_CROP
        outlineProvider = object : ViewOutlineProvider() {
            override fun getOutline(v: View, outline: Outline) {
                outline.setRoundRect(0, 0, v.width, v.height, dp(14).toFloat())
            }
        }
        clipToOutline = true
        setOnClickListener { viewFull(b) }
    }

    /** A photo, full screen; tap to close. */
    private fun viewFull(b: android.graphics.Bitmap) {
        val r = window.decorView as? ViewGroup ?: return
        val f = FrameLayout(this).apply {
            setBackgroundColor(Color.BLACK)
            isClickable = true
        }
        f.addView(ImageView(this).apply {
            setImageBitmap(b)
            scaleType = ImageView.ScaleType.FIT_CENTER
        }, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
        f.setOnClickListener {
            f.animate().alpha(0f).setDuration(150L).withEndAction { r.removeView(f) }.start()
        }
        r.addView(f, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
        f.alpha = 0f
        f.scaleX = 0.92f
        f.scaleY = 0.92f
        f.animate().alpha(1f).scaleX(1f).scaleY(1f).setDuration(200L).start()
    }

    /** Reads a photo the app attached to its notification (sized for the screen). */
    private fun loadImage(uri: android.net.Uri): android.graphics.Bitmap? = try {
        val o = android.graphics.BitmapFactory.Options().apply { inJustDecodeBounds = true }
        contentResolver.openInputStream(uri)?.use { android.graphics.BitmapFactory.decodeStream(it, null, o) }
        var sample = 1
        while (maxOf(o.outWidth, o.outHeight) / (sample * 2) >= 1080) sample *= 2
        contentResolver.openInputStream(uri)?.use { android.graphics.BitmapFactory.decodeStream(it, null, android.graphics.BitmapFactory.Options().apply { inSampleSize = sample }) }
    } catch (_: Throwable) {
        null
    }

    /** The picture attached to a notification (a post's photo, a big-picture alert), if any. */
    @Suppress("DEPRECATION")
    private fun picture(ex: Bundle): android.graphics.Bitmap? {
        (ex.get(Notification.EXTRA_PICTURE) as? android.graphics.Bitmap)?.let { return it }
        if (android.os.Build.VERSION.SDK_INT >= 31) {
            (ex.get(Notification.EXTRA_PICTURE_ICON) as? android.graphics.drawable.Icon)?.let { ic ->
                try {
                    return HaloNotificationListener.drawableToBitmap(ic.loadDrawable(this))
                } catch (_: Exception) {
                }
            }
        }
        return null
    }

    /** Last few lines of a chat notification (MessagingStyle), oldest first, with any photos. */
    @Suppress("DEPRECATION")
    private fun messages(ex: Bundle): List<Msg> {
        val arr = ex.getParcelableArray(Notification.EXTRA_MESSAGES) ?: return emptyList()
        val me = ex.getParcelable<android.app.Person>(Notification.EXTRA_MESSAGING_PERSON)
        return arr.mapNotNull { p ->
            val b = p as? Bundle ?: return@mapNotNull null
            val text = b.getCharSequence("text") ?: ""
            val uri = b.getParcelable<android.net.Uri>("uri")
            if (text.isBlank() && uri == null) return@mapNotNull null
            val person = b.getParcelable<android.app.Person>("sender_person")
            val rawSender = b.getCharSequence("sender")?.toString()?.trim()?.takeIf { it.isNotEmpty() }
                ?: person?.name?.toString()?.trim()?.takeIf { it.isNotEmpty() }
            val isMine = (rawSender == null && person == null) ||
                (me != null && person != null && ((me.key != null && me.key == person.key) || (me.key == null && person.key == null && me.name != null && me.name == person.name)))
            Msg(
                sender = if (isMine) null else rawSender,
                text = text,
                uri = uri,
                mime = b.getString("type"),
                time = b.getLong("time", 0L),
                mine = isMine,
            )
        }.takeLast(12)
    }

    private fun sendReply(action: Notification.Action, text: String): Boolean = try {
        val inputs = action.remoteInputs ?: emptyArray()
        val data = Intent()
        val results = Bundle()
        for (ri in inputs) results.putCharSequence(ri.resultKey, text)
        RemoteInput.addResultsToIntent(inputs, data, results)
        Launch.send(this, action.actionIntent, data)
    } catch (_: Exception) {
        false
    }

    private fun close() {
        if (closing) return
        closing = true
        val s = sheet
        if (s == null) {
            finish()
            return
        }
        // Pause active video/GIF on its last visible frame (no clearing or alpha snap) so close never flashes.
        backdropVideo?.activePlayback = false
        loadedBackdrop?.animatedDrawable?.stop()
        currentFocus?.let { getSystemService(android.view.inputmethod.InputMethodManager::class.java)?.hideSoftInputFromWindow(it.windowToken, 0) }
        val closeDur = scaledMs(220L)
        if (closeDur <= 0L) {
            finish()
            return
        }
        // Content fades out slightly ahead of the sheet descending, with zero hard cut.
        sheetContent?.animate()?.cancel()
        sheetContent?.animate()?.alpha(0f)?.setDuration(scaledMs(100L))?.start()
        s.animate().cancel()
        s.animate()
            .translationY(s.height.toFloat() + dp(40))
            .setStartDelay(scaledMs(35L))
            .setDuration(closeDur)
            .setInterpolator(android.view.animation.PathInterpolator(0.4f, 0f, 1f, 1f))
            .withEndAction { finish() }
            .start()
        ui.postDelayed({ if (!isFinishing) finish() }, closeDur + 260L)
    }

    companion object {
        const val EXTRA_KEY = "key"
    }
}
