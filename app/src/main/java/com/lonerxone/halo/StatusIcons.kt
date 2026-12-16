package com.lonerxone.halo

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.graphics.PathMeasure
import android.graphics.RectF
import android.os.SystemClock
import android.provider.Settings
import android.view.View
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.min
import kotlin.math.sin

/**
 * Animated 16dp..18dp compact status icon drawn cleanly on a unified 24x24 grid
 * with identical stroke weight (2.0u), rounded caps and joins, consistent 2.5u
 * padding, and Halo's colour tokens. Zero emojis, zero mixed styles, zero per-frame
 * allocations.
 *
 * Lifecycle guarantees:
 * - Plays a quick elastic pop-in bounce on arrival, then runs its signature animation.
 * - Switching to a new [StatusIconKind] via [setKind] cancels the previous animation and
 *   resets all phase/progress/transform values cleanly (or morphs smoothly when [morphTo] is used).
 * - Automatically pauses all frame callbacks whenever hidden, detached, window-hidden,
 *   screen-off, in low-power mode, or when system animations are disabled.
 */
class StatusIconView(context: Context) : View(context) {
    private var kind: StatusIconKind = StatusIconKind.NEUTRAL
    private var prevKind: StatusIconKind? = null
    private var prevColor: Int = Colors.INK
    private var morphProgress: Float = 1f
    private var primaryColor: Int = Colors.INK
    private var animationAllowed: Boolean = true
    private var stillMode: Boolean = false
    private var startMs: Long = 0L
    private var morphStartMs: Long = 0L
    private var running: Boolean = false

    // Reusable drawing primitives (zero allocations per frame).
    private val strokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
        strokeJoin = Paint.Join.ROUND
    }
    private val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
    }
    private val path = Path()
    private val clipPath = Path()
    private val measurePath = Path()
    private val pathMeasure = PathMeasure()
    private val rect = RectF()

    private var cachedAnimScale = 1f
    private var scaleCheckedAt = 0L

    private fun animScale(): Float {
        val now = SystemClock.uptimeMillis()
        if (scaleCheckedAt == 0L || now - scaleCheckedAt > 3000L) {
            scaleCheckedAt = now
            cachedAnimScale = try {
                Settings.Global.getFloat(context.contentResolver, Settings.Global.ANIMATOR_DURATION_SCALE, 1f)
            } catch (_: Throwable) {
                1f
            }
        }
        return cachedAnimScale
    }

    private val frameTick = Runnable {
        if (!shouldAnimate()) {
            running = false
            return@Runnable
        }
        invalidate()
        scheduleNextFrame()
    }

    /** Cancels any running frame loop or view property animation and resets transform state cleanly. */
    fun cancelAndReset() {
        removeCallbacks(frameTick)
        animate().cancel()
        running = false
        prevKind = null
        morphProgress = 1f
        morphStartMs = 0L
        scaleX = 1f
        scaleY = 1f
        rotation = 0f
        translationX = 0f
        translationY = 0f
        alpha = 1f
    }

    /** Configures icon type, colour, and accessibility label; cancels & resets prior animation. */
    fun setKind(
        nextKind: StatusIconKind,
        color: Int = defaultColorFor(nextKind),
        description: String? = null,
        still: Boolean = false,
    ) {
        cancelAndReset()
        kind = nextKind
        primaryColor = color
        stillMode = still
        if (description != null) contentDescription = description
        startMs = SystemClock.uptimeMillis()
        invalidate()
        syncLoop()
    }

    /** Morphs smoothly from the current icon to [nextKind] with zero blank frames. */
    fun morphTo(
        nextKind: StatusIconKind,
        color: Int = defaultColorFor(nextKind),
        description: String? = null,
    ) {
        if (nextKind == kind && color == primaryColor) {
            if (description != null) contentDescription = description
            return
        }
        removeCallbacks(frameTick)
        running = false
        prevKind = kind
        prevColor = primaryColor
        kind = nextKind
        primaryColor = color
        if (description != null) contentDescription = description
        val now = SystemClock.uptimeMillis()
        startMs = now
        morphStartMs = now
        morphProgress = if (stillMode || animScale() <= 0f) 1f else 0f
        invalidate()
        syncLoop()
    }

    /** Stops animations immediately when hidden, idle, low-power, or screen is off. */
    fun setAnimationAllowed(allowed: Boolean) {
        if (animationAllowed == allowed) return
        animationAllowed = allowed
        if (!allowed) {
            removeCallbacks(frameTick)
            running = false
        } else {
            syncLoop()
        }
        invalidate()
    }

    fun currentKind(): StatusIconKind = kind

    private fun isContinuousKind(k: StatusIconKind): Boolean = when (k) {
        StatusIconKind.CHARGING,
        StatusIconKind.BATTERY_LOW,
        StatusIconKind.HOTSPOT,
        StatusIconKind.DOWNLOADING,
        StatusIconKind.UPLOADING,
        StatusIconKind.INSTALLING,
        StatusIconKind.PREPARING,
        StatusIconKind.DELETING,
        StatusIconKind.MOVING,
        StatusIconKind.SCAN,
        StatusIconKind.RECORDING,
        StatusIconKind.RINGING,
        StatusIconKind.CALL_ACTIVE,
        StatusIconKind.VIBRATE,
        StatusIconKind.TIMER,
        StatusIconKind.FLASHLIGHT,
        StatusIconKind.DELIVERY,
        StatusIconKind.RIDE,
        StatusIconKind.NAVIGATION,
        StatusIconKind.NEUTRAL -> true
        StatusIconKind.BATTERY_FULL,
        StatusIconKind.CONNECTED,
        StatusIconKind.DISCONNECTED,
        StatusIconKind.WIFI_ON,
        StatusIconKind.WIFI_OFF,
        StatusIconKind.BLUETOOTH,
        StatusIconKind.HEADPHONES,
        StatusIconKind.DND,
        StatusIconKind.AIRPLANE,
        StatusIconKind.POWER_SAVER,
        StatusIconKind.COPIED,
        StatusIconKind.SAVED,
        StatusIconKind.DONE,
        StatusIconKind.FAILED,
        StatusIconKind.SILENT,
        StatusIconKind.PAUSED -> false
    }

    private fun oneShotDurationMs(k: StatusIconKind): Long = when (k) {
        StatusIconKind.SAVED -> 900L
        StatusIconKind.FAILED -> 680L
        StatusIconKind.CONNECTED, StatusIconKind.DISCONNECTED -> 540L
        StatusIconKind.WIFI_ON, StatusIconKind.WIFI_OFF -> 620L
        StatusIconKind.BLUETOOTH, StatusIconKind.HEADPHONES -> 540L
        StatusIconKind.DND, StatusIconKind.AIRPLANE, StatusIconKind.POWER_SAVER -> 560L
        StatusIconKind.BATTERY_FULL -> 520L
        StatusIconKind.COPIED -> 560L
        StatusIconKind.DONE -> 520L
        StatusIconKind.SILENT -> 480L
        StatusIconKind.PAUSED -> 260L
        else -> 1200L
    }

    private fun shouldAnimate(): Boolean {
        if (!animationAllowed || stillMode || !isAttachedToWindow || !isShown || windowVisibility != View.VISIBLE) return false
        val sc = animScale()
        if (sc <= 0f) return false
        if (prevKind != null && morphProgress < 1f) return true
        if (isContinuousKind(kind)) return true
        val elapsed = (SystemClock.uptimeMillis() - startMs).coerceAtLeast(0L)
        return elapsed < (oneShotDurationMs(kind) * sc).toLong().coerceAtLeast(180L)
    }

    private fun syncLoop() {
        if (shouldAnimate()) {
            if (!running) {
                running = true
                scheduleNextFrame()
            }
        } else {
            removeCallbacks(frameTick)
            running = false
        }
    }

    private fun scheduleNextFrame() {
        removeCallbacks(frameTick)
        postOnAnimation(frameTick)
    }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        if (startMs == 0L) startMs = SystemClock.uptimeMillis()
        syncLoop()
    }

    override fun onDetachedFromWindow() {
        removeCallbacks(frameTick)
        running = false
        super.onDetachedFromWindow()
    }

    override fun onVisibilityChanged(changedView: View, visibility: Int) {
        super.onVisibilityChanged(changedView, visibility)
        syncLoop()
    }

    override fun onWindowVisibilityChanged(visibility: Int) {
        super.onWindowVisibilityChanged(visibility)
        syncLoop()
    }

    override fun onDraw(canvas: Canvas) {
        val w = width.toFloat()
        val h = height.toFloat()
        if (w <= 1f || h <= 1f) return
        val now = SystemClock.uptimeMillis()
        if (startMs == 0L) startMs = now
        val sc = animScale()
        val animated = animationAllowed && !stillMode && sc > 0f
        val elapsedMs = if (animated) ((now - startMs) / sc.coerceAtLeast(0.1f)).toLong().coerceAtLeast(0L) else 9999L

        val size = min(w, h)
        val unit = size / 24f
        val ox = (w - size) / 2f
        val oy = (h - size) / 2f

        val pk = prevKind
        if (pk != null && animated) {
            val md = (230f * sc).coerceAtLeast(80f)
            morphProgress = ((now - morphStartMs) / md).coerceIn(0f, 1f)
            if (morphProgress >= 1f) {
                prevKind = null
            } else {
                val mSmooth = smooth(morphProgress)
                val outAlpha = (1f - mSmooth * 0.96f).coerceIn(0f, 1f)
                val outScale = 1f - 0.28f * mSmooth
                val outRot = -16f * mSmooth
                canvas.save()
                canvas.translate(ox + size / 2f, oy + size / 2f)
                canvas.scale(outScale, outScale)
                canvas.rotate(outRot)
                canvas.translate(-size / 2f, -size / 2f)
                canvas.scale(unit, unit)
                drawIcon(canvas, pk, prevColor, 9999L, outAlpha)
                canvas.restore()
            }
        }

        // Bouncy pop-in on first entry (0..220ms), then crisp steady scale 1.0 as the loop plays.
        val popScale = if (animated && pk == null && elapsedMs < 220L) {
            val u = (elapsedMs / 220f).coerceIn(0f, 1f)
            0.42f + 0.58f * overshootScale(u)
        } else if (pk != null && morphProgress < 1f) {
            0.68f + 0.32f * overshootScale(morphProgress)
        } else {
            1f
        }
        val inRot = if (pk != null && morphProgress < 1f) 16f * (1f - smooth(morphProgress)) else 0f
        val inAlpha = if (pk != null && morphProgress < 1f) {
            smooth(morphProgress).coerceIn(0f, 1f)
        } else {
            1f
        }
        // Let continuous icons visibly pop in first, then launch cleanly into their loop.
        val drawMs = if (animated && pk == null && isContinuousKind(kind)) {
            (elapsedMs - 140L).coerceAtLeast(0L)
        } else {
            elapsedMs
        }

        canvas.save()
        canvas.translate(ox + size / 2f, oy + size / 2f)
        canvas.scale(popScale, popScale)
        if (inRot != 0f) canvas.rotate(inRot)
        canvas.translate(-size / 2f, -size / 2f)
        canvas.scale(unit, unit)
        drawIcon(canvas, kind, primaryColor, drawMs, inAlpha)
        canvas.restore()

        if (!shouldAnimate()) {
            running = false
        }
    }

    private fun overshootScale(u: Float): Float {
        val inv = 1f - u
        return 1f - inv * inv * (cos(u * PI.toFloat() * 1.55f) * 0.78f + 0.22f * inv)
    }

    private fun smooth(t: Float): Float {
        val c = t.coerceIn(0f, 1f)
        return c * c * (3f - 2f * c)
    }

    private fun withAlpha(color: Int, factor: Float): Int {
        val a = (Color.alpha(color) * factor.coerceIn(0f, 1f)).toInt().coerceIn(0, 255)
        return Color.argb(a, Color.red(color), Color.green(color), Color.blue(color))
    }

    private fun setupStroke(color: Int, alpha: Float, width: Float = 2.0f) {
        strokePaint.color = withAlpha(color, alpha)
        strokePaint.strokeWidth = width
    }

    private fun setupFill(color: Int, alpha: Float) {
        fillPaint.color = withAlpha(color, alpha)
    }

    private fun drawTrimmedPath(canvas: Canvas, src: Path, frac: Float) {
        val f = frac.coerceIn(0f, 1f)
        if (f <= 0.005f) return
        if (f >= 0.995f) {
            canvas.drawPath(src, strokePaint)
            return
        }
        pathMeasure.setPath(src, false)
        measurePath.reset()
        pathMeasure.getSegment(0f, pathMeasure.length * f, measurePath, true)
        canvas.drawPath(measurePath, strokePaint)
    }

    private fun drawIcon(canvas: Canvas, k: StatusIconKind, color: Int, ms: Long, alpha: Float) {
        if (alpha <= 0.01f) return
        when (k) {
            StatusIconKind.CHARGING -> drawCharging(canvas, color, ms, alpha)
            StatusIconKind.BATTERY_FULL -> drawBatteryFull(canvas, color, ms, alpha)
            StatusIconKind.BATTERY_LOW -> drawBatteryLow(canvas, color, ms, alpha)
            StatusIconKind.CONNECTED -> drawPlug(canvas, color, ms, alpha, connecting = true)
            StatusIconKind.DISCONNECTED -> drawPlug(canvas, color, ms, alpha, connecting = false)
            StatusIconKind.HOTSPOT -> drawHotspot(canvas, color, ms, alpha)
            StatusIconKind.WIFI_ON -> drawWifi(canvas, color, ms, alpha, connected = true)
            StatusIconKind.WIFI_OFF -> drawWifi(canvas, color, ms, alpha, connected = false)
            StatusIconKind.BLUETOOTH -> drawBluetooth(canvas, color, ms, alpha)
            StatusIconKind.HEADPHONES -> drawHeadphones(canvas, color, ms, alpha)
            StatusIconKind.DND -> drawDnd(canvas, color, ms, alpha)
            StatusIconKind.AIRPLANE -> drawAirplane(canvas, color, ms, alpha)
            StatusIconKind.POWER_SAVER -> drawPowerSaver(canvas, color, ms, alpha)
            StatusIconKind.DOWNLOADING -> drawDownloading(canvas, color, ms, alpha)
            StatusIconKind.UPLOADING -> drawUploading(canvas, color, ms, alpha)
            StatusIconKind.INSTALLING -> drawInstalling(canvas, color, ms, alpha)
            StatusIconKind.PREPARING -> drawPreparing(canvas, color, ms, alpha)
            StatusIconKind.DELETING -> drawDeleting(canvas, color, ms, alpha)
            StatusIconKind.MOVING -> drawMoving(canvas, color, ms, alpha)
            StatusIconKind.COPIED -> drawCopied(canvas, color, ms, alpha)
            StatusIconKind.SAVED -> drawSaved(canvas, color, ms, alpha)
            StatusIconKind.DONE -> drawDone(canvas, color, ms, alpha)
            StatusIconKind.FAILED -> drawFailed(canvas, color, ms, alpha)
            StatusIconKind.SCAN -> drawScan(canvas, color, ms, alpha)
            StatusIconKind.RECORDING -> drawRecording(canvas, color, ms, alpha)
            StatusIconKind.PAUSED -> drawPaused(canvas, color, alpha)
            StatusIconKind.RINGING -> drawRinging(canvas, color, ms, alpha)
            StatusIconKind.CALL_ACTIVE -> drawCallActive(canvas, color, ms, alpha)
            StatusIconKind.SILENT -> drawSilent(canvas, color, ms, alpha)
            StatusIconKind.VIBRATE -> drawVibrate(canvas, color, ms, alpha)
            StatusIconKind.TIMER -> drawTimer(canvas, color, ms, alpha)
            StatusIconKind.FLASHLIGHT -> drawFlashlight(canvas, color, ms, alpha)
            StatusIconKind.DELIVERY -> drawDelivery(canvas, color, ms, alpha)
            StatusIconKind.RIDE -> drawRide(canvas, color, ms, alpha)
            StatusIconKind.NAVIGATION -> drawNavigation(canvas, color, ms, alpha)
            StatusIconKind.NEUTRAL -> drawNeutral(canvas, color, ms, alpha)
        }
    }

    // 1. Charging: bolt filling smoothly from bottom to top
    private fun drawCharging(c: Canvas, color: Int, ms: Long, alpha: Float) {
        val cycle = if (ms >= 9000L) 1f else ((ms % 1200L) / 1200f)
        val fillLevel = smooth((cycle / 0.72f).coerceIn(0f, 1f))
        path.reset()
        path.moveTo(13.5f, 2.5f)
        path.lineTo(5.5f, 13.0f)
        path.lineTo(11.5f, 13.0f)
        path.lineTo(10.5f, 21.5f)
        path.lineTo(18.5f, 11.0f)
        path.lineTo(12.5f, 11.0f)
        path.close()
        setupFill(color, alpha * 0.22f)
        c.drawPath(path, fillPaint)
        c.save()
        c.clipPath(path)
        val topY = 21.5f - 19f * fillLevel
        setupFill(color, alpha)
        c.drawRect(4f, topY, 20f, 22f, fillPaint)
        c.restore()
        setupStroke(color, alpha, 1.8f)
        c.drawPath(path, strokePaint)
    }

    // 2. Full battery: full green battery with a small elastic pop
    private fun drawBatteryFull(c: Canvas, color: Int, ms: Long, alpha: Float) {
        val u = (ms / 480f).coerceIn(0f, 1f)
        val pop = 1f + 0.14f * sin(u * PI.toFloat()) * (1f - u)
        c.save()
        c.scale(pop, pop, 12f, 12f)
        setupStroke(color, alpha, 2.0f)
        rect.set(2.5f, 6.5f, 19.0f, 17.5f)
        c.drawRoundRect(rect, 2.6f, 2.6f, strokePaint)
        setupFill(color, alpha)
        rect.set(20.6f, 9.5f, 22.2f, 14.5f)
        c.drawRoundRect(rect, 1.0f, 1.0f, fillPaint)
        rect.set(4.8f, 8.8f, 16.7f, 15.2f)
        c.drawRoundRect(rect, 1.2f, 1.2f, fillPaint)
        c.restore()
    }

    // 3. Low battery: red battery blinking slowly
    private fun drawBatteryLow(c: Canvas, color: Int, ms: Long, alpha: Float) {
        val blink = if (ms >= 9000L) 1f else (0.32f + 0.68f * (0.5f + 0.5f * sin(ms / 420f)))
        setupStroke(color, alpha * (0.55f + 0.45f * blink), 2.0f)
        rect.set(2.5f, 6.5f, 19.0f, 17.5f)
        c.drawRoundRect(rect, 2.6f, 2.6f, strokePaint)
        setupFill(color, alpha * (0.55f + 0.45f * blink))
        rect.set(20.6f, 9.5f, 22.2f, 14.5f)
        c.drawRoundRect(rect, 1.0f, 1.0f, fillPaint)
        setupFill(color, alpha * blink)
        rect.set(4.8f, 8.8f, 8.3f, 15.2f)
        c.drawRoundRect(rect, 1.1f, 1.1f, fillPaint)
    }

    // 4. Connected / Disconnected: two plug halves snapping together (or pulling apart)
    private fun drawPlug(c: Canvas, color: Int, ms: Long, alpha: Float, connecting: Boolean) {
        val u = smooth((ms / 420f).coerceIn(0f, 1f))
        val sep = if (connecting) {
            val snap = 1f - u
            snap * 3.8f - sin(u * PI.toFloat()) * 0.45f * (1f - u)
        } else {
            0.5f + u * 3.0f
        }
        setupStroke(color, alpha, 2.0f)
        // Left half
        c.save()
        c.translate(-sep, 0f)
        c.drawLine(3.0f, 12f, 6.2f, 12f, strokePaint)
        path.reset()
        path.moveTo(10.5f, 7.8f)
        path.lineTo(8.4f, 7.8f)
        path.quadTo(6.2f, 7.8f, 6.2f, 12f)
        path.quadTo(6.2f, 16.2f, 8.4f, 16.2f)
        path.lineTo(10.5f, 16.2f)
        path.close()
        c.drawPath(path, strokePaint)
        c.drawLine(10.5f, 10.0f, 12.2f, 10.0f, strokePaint)
        c.drawLine(10.5f, 14.0f, 12.2f, 14.0f, strokePaint)
        c.restore()
        // Right half
        c.save()
        c.translate(sep, 0f)
        c.drawLine(17.8f, 12f, 21.0f, 12f, strokePaint)
        path.reset()
        path.moveTo(13.5f, 7.8f)
        path.lineTo(15.6f, 7.8f)
        path.quadTo(17.8f, 7.8f, 17.8f, 12f)
        path.quadTo(17.8f, 16.2f, 15.6f, 16.2f)
        path.lineTo(13.5f, 16.2f)
        path.close()
        c.drawPath(path, strokePaint)
        c.restore()
    }

    // 5. Hotspot: rings radiating smoothly outward from center
    private fun drawHotspot(c: Canvas, color: Int, ms: Long, alpha: Float) {
        setupFill(color, alpha)
        c.drawCircle(12f, 12f, 2.2f, fillPaint)
        val t = if (ms >= 9000L) 0.5f else ((ms % 1400L) / 1400f)
        for (i in 0 until 2) {
            val p = (t + i * 0.5f) % 1f
            val r = 3.5f + p * 6.8f
            val ringAlpha = alpha * (1f - p) * (0.25f + 0.75f * smooth((p / 0.2f).coerceIn(0f, 1f)))
            setupStroke(color, ringAlpha, 2.0f)
            rect.set(12f - r, 12f - r, 12f + r, 12f + r)
            c.drawArc(rect, -145f, 110f, false, strokePaint)
            c.drawArc(rect, 35f, 110f, false, strokePaint)
        }
    }

    // 6. WiFi on/off: three concentric arcs lighting up (or slash on disconnect)
    private fun drawWifi(c: Canvas, color: Int, ms: Long, alpha: Float, connected: Boolean) {
        val u = (ms / 520f).coerceIn(0f, 1f)
        val dotA = if (connected) smooth((u / 0.35f).coerceIn(0f, 1f)) else 0.45f
        setupFill(color, alpha * dotA)
        c.drawCircle(12f, 18.2f, 1.5f, fillPaint)
        val radii = floatArrayOf(4.2f, 7.6f, 11.0f)
        for (i in 0 until 3) {
            val stepA = if (connected) {
                smooth(((u - i * 0.22f) / 0.35f).coerceIn(0f, 1f))
            } else {
                0.35f
            }
            setupStroke(color, alpha * stepA, 2.0f)
            val r = radii[i]
            rect.set(12f - r, 18.2f - r, 12f + r, 18.2f + r)
            c.drawArc(rect, -135f, 90f, false, strokePaint)
        }
        if (!connected) {
            val slash = smooth((ms / 380f).coerceIn(0f, 1f))
            setupStroke(color, alpha, 2.0f)
            path.reset()
            path.moveTo(4.0f, 4.5f)
            path.lineTo(20.0f, 19.5f)
            drawTrimmedPath(c, path, slash)
        }
    }

    // 7. Downloading: arrow dropping smoothly into a tray
    private fun drawDownloading(c: Canvas, color: Int, ms: Long, alpha: Float) {
        val cycle = if (ms >= 9000L) 0.5f else ((ms % 1050L) / 1050f)
        val drop = smooth(cycle)
        val dy = -4.2f + drop * 6.0f
        val arrowA = alpha * when {
            cycle < 0.16f -> cycle / 0.16f
            cycle > 0.80f -> (1f - cycle) / 0.20f
            else -> 1f
        }
        setupStroke(color, arrowA, 2.0f)
        c.save()
        c.translate(0f, dy)
        c.drawLine(12f, 5.2f, 12f, 13.6f, strokePaint)
        path.reset()
        path.moveTo(8.4f, 10.4f)
        path.lineTo(12f, 14.0f)
        path.lineTo(15.6f, 10.4f)
        c.drawPath(path, strokePaint)
        c.restore()
        // Open tray at the bottom
        setupStroke(color, alpha, 2.0f)
        path.reset()
        path.moveTo(4.5f, 15.8f)
        path.lineTo(4.5f, 18.2f)
        path.quadTo(4.5f, 19.8f, 6.2f, 19.8f)
        path.lineTo(17.8f, 19.8f)
        path.quadTo(19.5f, 19.8f, 19.5f, 18.2f)
        path.lineTo(19.5f, 15.8f)
        c.drawPath(path, strokePaint)
    }

    // 8. Uploading / Sending: arrow rising smoothly out of a tray
    private fun drawUploading(c: Canvas, color: Int, ms: Long, alpha: Float) {
        val cycle = if (ms >= 9000L) 0.5f else ((ms % 1050L) / 1050f)
        val rise = smooth(cycle)
        val dy = 2.6f - rise * 5.8f
        val arrowA = alpha * when {
            cycle < 0.16f -> cycle / 0.16f
            cycle > 0.80f -> (1f - cycle) / 0.20f
            else -> 1f
        }
        setupStroke(color, arrowA, 2.0f)
        c.save()
        c.translate(0f, dy)
        c.drawLine(12f, 14.0f, 12f, 5.6f, strokePaint)
        path.reset()
        path.moveTo(8.4f, 9.2f)
        path.lineTo(12f, 5.6f)
        path.lineTo(15.6f, 9.2f)
        c.drawPath(path, strokePaint)
        c.restore()
        setupStroke(color, alpha, 2.0f)
        path.reset()
        path.moveTo(4.5f, 15.8f)
        path.lineTo(4.5f, 18.2f)
        path.quadTo(4.5f, 19.8f, 6.2f, 19.8f)
        path.lineTo(17.8f, 19.8f)
        path.quadTo(19.5f, 19.8f, 19.5f, 18.2f)
        path.lineTo(19.5f, 15.8f)
        c.drawPath(path, strokePaint)
    }

    // 9. Installing: package box centered inside a filling ring
    private fun drawInstalling(c: Canvas, color: Int, ms: Long, alpha: Float) {
        val cycle = if (ms >= 9000L) 0.72f else ((ms % 1400L) / 1400f)
        rect.set(2.8f, 2.8f, 21.2f, 21.2f)
        setupStroke(color, alpha * 0.24f, 2.0f)
        c.drawOval(rect, strokePaint)
        setupStroke(color, alpha, 2.0f)
        val startAngle = -90f + cycle * 120f
        val sweep = 65f + 220f * smooth(if (cycle < 0.65f) cycle / 0.65f else (1f - cycle) / 0.35f)
        c.drawArc(rect, startAngle, sweep, false, strokePaint)
        // Crisp rounded inner box
        setupStroke(color, alpha, 1.8f)
        rect.set(8.2f, 8.2f, 15.8f, 15.8f)
        c.drawRoundRect(rect, 1.8f, 1.8f, strokePaint)
        c.drawLine(8.6f, 11.4f, 15.4f, 11.4f, strokePaint)
    }

    // 10. Preparing / Waiting: three rounded dots pulsing in turn
    private fun drawPreparing(c: Canvas, color: Int, ms: Long, alpha: Float) {
        val xs = floatArrayOf(5.8f, 12.0f, 18.2f)
        val phase = if (ms >= 9000L) 0f else ((ms % 1080L) / 1080f)
        for (i in 0 until 3) {
            val d = abs(((phase - i * 0.24f + 1f) % 1f) - 0.5f)
            val pulse = (1f - (d / 0.36f).coerceIn(0f, 1f))
            val s = smooth(pulse)
            val r = 1.65f + 0.95f * s
            val dy = -1.6f * s
            setupFill(color, alpha * (0.38f + 0.62f * s))
            c.drawCircle(xs[i], 12.6f + dy, r, fillPaint)
        }
    }

    // 11. Deleting: bin lid tilting open while a small item drops in
    private fun drawDeleting(c: Canvas, color: Int, ms: Long, alpha: Float) {
        val cycle = if (ms >= 9000L) 0.4f else ((ms % 1250L) / 1250f)
        val lidOpen = when {
            cycle < 0.25f -> smooth(cycle / 0.25f)
            cycle < 0.72f -> 1f
            else -> 1f - smooth((cycle - 0.72f) / 0.28f)
        }
        // Falling item
        if (cycle in 0.18f..0.72f) {
            val drop = smooth((cycle - 0.18f) / 0.54f)
            val itemY = 4.2f + drop * 9.5f
            val itemA = alpha * if (drop > 0.72f) (1f - drop) / 0.28f else 1f
            setupFill(color, itemA)
            c.drawCircle(12f, itemY, 1.55f, fillPaint)
        }
        // Hinged lid tilting open around left hinge (5.8, 7.4)
        setupStroke(color, alpha, 2.0f)
        c.save()
        c.rotate(-34f * lidOpen, 5.8f, 7.4f)
        c.drawLine(5.5f, 7.4f, 18.5f, 7.4f, strokePaint)
        c.drawLine(9.8f, 4.8f, 14.2f, 4.8f, strokePaint)
        c.restore()
        // Bin body
        path.reset()
        path.moveTo(6.8f, 9.4f)
        path.lineTo(7.8f, 18.8f)
        path.quadTo(8.0f, 20.2f, 9.5f, 20.2f)
        path.lineTo(14.5f, 20.2f)
        path.quadTo(16.0f, 20.2f, 16.2f, 18.8f)
        path.lineTo(17.2f, 9.4f)
        c.drawPath(path, strokePaint)
        c.drawLine(10.5f, 12.2f, 10.5f, 17.0f, strokePaint)
        c.drawLine(13.5f, 12.2f, 13.5f, 17.0f, strokePaint)
    }

    // 12. Moving / File transfer: arrow gliding smoothly right
    private fun drawMoving(c: Canvas, color: Int, ms: Long, alpha: Float) {
        val cycle = if (ms >= 9000L) 0.5f else ((ms % 1050L) / 1050f)
        val dx = -3.0f + smooth(cycle) * 6.0f
        val a = alpha * when {
            cycle < 0.15f -> cycle / 0.15f
            cycle > 0.82f -> (1f - cycle) / 0.18f
            else -> 1f
        }
        setupStroke(color, alpha * 0.35f, 2.0f)
        rect.set(3.2f, 5.5f, 20.8f, 18.5f)
        c.drawRoundRect(rect, 3.0f, 3.0f, strokePaint)
        setupStroke(color, a, 2.0f)
        c.save()
        c.translate(dx, 0f)
        c.drawLine(8.2f, 12f, 15.5f, 12f, strokePaint)
        path.reset()
        path.moveTo(12.5f, 9.0f)
        path.lineTo(15.6f, 12f)
        path.lineTo(12.5f, 15.0f)
        c.drawPath(path, strokePaint)
        c.restore()
    }

    // 13. Copied: second sheet sliding cleanly out behind the front sheet (transparent strokes)
    private fun drawCopied(c: Canvas, color: Int, ms: Long, alpha: Float) {
        val slide = smooth((ms / 440f).coerceIn(0f, 1f))
        val backShift = 3.2f * slide
        // Back sheet's exposed top-left rim slides out cleanly without opaque masking
        setupStroke(color, alpha * (0.40f + 0.50f * slide), 2.0f)
        c.save()
        c.translate(-backShift, -backShift)
        path.reset()
        path.moveTo(8.2f, 17.5f)
        path.lineTo(8.2f, 8.6f)
        path.quadTo(8.2f, 6.8f, 10.0f, 6.8f)
        path.lineTo(16.8f, 6.8f)
        c.drawPath(path, strokePaint)
        c.restore()
        // Front sheet slides slightly to bottom-right
        setupStroke(color, alpha, 2.0f)
        c.save()
        c.translate(1.4f * slide, 1.4f * slide)
        rect.set(7.8f, 7.2f, 17.8f, 18.8f)
        c.drawRoundRect(rect, 2.2f, 2.2f, strokePaint)
        c.restore()
    }

    // 14. Saved: arrow lands in tray, then draws a crisp tick
    private fun drawSaved(c: Canvas, color: Int, ms: Long, alpha: Float) {
        val u = (ms / 780f).coerceIn(0f, 1f)
        if (u < 0.45f) {
            val land = smooth((u / 0.45f).coerceIn(0f, 1f))
            val dy = -4.0f + land * 4.2f
            setupStroke(color, alpha, 2.0f)
            c.save()
            c.translate(0f, dy)
            c.drawLine(12f, 4.5f, 12f, 13.5f, strokePaint)
            path.reset()
            path.moveTo(8.5f, 10.2f)
            path.lineTo(12f, 13.8f)
            path.lineTo(15.5f, 10.2f)
            c.drawPath(path, strokePaint)
            c.restore()
            path.reset()
            path.moveTo(4.5f, 15.8f)
            path.lineTo(4.5f, 18.2f)
            path.quadTo(4.5f, 19.8f, 6.2f, 19.8f)
            path.lineTo(17.8f, 19.8f)
            path.quadTo(19.5f, 19.8f, 19.5f, 18.2f)
            path.lineTo(19.5f, 15.8f)
            c.drawPath(path, strokePaint)
        } else {
            val tickFrac = smooth(((u - 0.45f) / 0.55f).coerceIn(0f, 1f))
            setupStroke(color, alpha, 2.1f)
            path.reset()
            path.moveTo(5.0f, 12.6f)
            path.lineTo(9.8f, 17.4f)
            path.lineTo(19.2f, 7.2f)
            drawTrimmedPath(c, path, tickFrac)
        }
    }

    // 15. Done / Ready: crisp tick drawing itself smoothly
    private fun drawDone(c: Canvas, color: Int, ms: Long, alpha: Float) {
        val frac = smooth((ms / 380f).coerceIn(0f, 1f))
        setupStroke(color, alpha, 2.1f)
        path.reset()
        path.moveTo(4.8f, 12.6f)
        path.lineTo(9.8f, 17.4f)
        path.lineTo(19.4f, 7.0f)
        drawTrimmedPath(c, path, frac)
    }

    // 16. Failed: crisp cross drawing in with a short horizontal shake
    private fun drawFailed(c: Canvas, color: Int, ms: Long, alpha: Float) {
        val drawP = smooth((ms / 240f).coerceIn(0f, 1f))
        val shakeU = ((ms - 180L).coerceAtLeast(0L) / 420f).coerceIn(0f, 1f)
        val shakeX = if (ms in 180L..600L) sin(shakeU * PI.toFloat() * 5f) * 2.2f * (1f - shakeU) else 0f
        setupStroke(color, alpha, 2.1f)
        c.save()
        c.translate(shakeX, 0f)
        path.reset()
        path.moveTo(6.2f, 6.2f)
        path.lineTo(17.8f, 17.8f)
        drawTrimmedPath(c, path, (drawP * 1.4f).coerceIn(0f, 1f))
        path.reset()
        path.moveTo(17.8f, 6.2f)
        path.lineTo(6.2f, 17.8f)
        drawTrimmedPath(c, path, ((drawP - 0.28f) / 0.72f).coerceIn(0f, 1f))
        c.restore()
    }

    // 17. Scan: viewfinder corners with a line sweeping across the frame
    private fun drawScan(c: Canvas, color: Int, ms: Long, alpha: Float) {
        setupStroke(color, alpha * 0.85f, 2.0f)
        // Four corner brackets
        val k = 4.5f
        val a = 3.5f
        val b = 20.5f
        path.reset()
        path.moveTo(a, a + k); path.lineTo(a, a + 1.4f); path.quadTo(a, a, a + 1.4f, a); path.lineTo(a + k, a)
        path.moveTo(b - k, a); path.lineTo(b - 1.4f, a); path.quadTo(b, a, b, a + 1.4f); path.lineTo(b, a + k)
        path.moveTo(a, b - k); path.lineTo(a, b - 1.4f); path.quadTo(a, b, a + 1.4f, b); path.lineTo(a + k, b)
        path.moveTo(b - k, b); path.lineTo(b - 1.4f, b); path.quadTo(b, b, b, b - 1.4f); path.lineTo(b, b - k)
        c.drawPath(path, strokePaint)
        // Sweeping scan beam
        val cycle = if (ms >= 9000L) 0.5f else ((ms % 1300L) / 1300f)
        val wave = 0.5f - 0.5f * cos(cycle * 2f * PI.toFloat())
        val sy = 6.2f + wave * 11.6f
        setupStroke(color, alpha * 0.28f, 3.6f)
        c.drawLine(5.8f, sy, 18.2f, sy, strokePaint)
        setupStroke(color, alpha, 1.9f)
        c.drawLine(5.8f, sy, 18.2f, sy, strokePaint)
    }

    // 18. Recording: crisp red dot breathing smoothly inside soft outer ring
    private fun drawRecording(c: Canvas, color: Int, ms: Long, alpha: Float) {
        val breathe = if (ms >= 9000L) 0.5f else (0.5f + 0.5f * sin(ms / 440f))
        setupFill(color, alpha * (0.16f + 0.22f * breathe))
        c.drawCircle(12f, 12f, 7.2f + 1.8f * breathe, fillPaint)
        setupFill(color, alpha)
        c.drawCircle(12f, 12f, 4.6f + 0.9f * breathe, fillPaint)
    }

    // 19. Paused: two clean still vertical bars
    private fun drawPaused(c: Canvas, color: Int, alpha: Float) {
        setupStroke(color, alpha, 2.4f)
        c.drawLine(8.6f, 6.0f, 8.6f, 18.0f, strokePaint)
        c.drawLine(15.4f, 6.0f, 15.4f, 18.0f, strokePaint)
    }

    // 20. Ringing: crisp bell swinging side to side
    private fun drawRinging(c: Canvas, color: Int, ms: Long, alpha: Float) {
        val cycle = if (ms >= 9000L) 0f else ((ms % 1100L) / 1100f)
        val swing = if (cycle < 0.72f) {
            val u = cycle / 0.72f
            sin(u * PI.toFloat() * 4f) * 20f * (1f - u * 0.6f)
        } else 0f
        c.save()
        c.rotate(swing, 12f, 4.5f)
        drawBellGlyph(c, color, alpha)
        c.restore()
    }

    // 21. Silent / Muted: bell with a diagonal slash drawing across it
    private fun drawSilent(c: Canvas, color: Int, ms: Long, alpha: Float) {
        drawBellGlyph(c, color, alpha * 0.65f)
        val slash = smooth((ms / 380f).coerceIn(0f, 1f))
        setupStroke(color, alpha, 2.1f)
        path.reset()
        path.moveTo(4.0f, 4.2f)
        path.lineTo(20.0f, 19.8f)
        drawTrimmedPath(c, path, slash)
    }

    private fun drawBellGlyph(c: Canvas, color: Int, alpha: Float) {
        setupStroke(color, alpha, 2.0f)
        path.reset()
        path.moveTo(12f, 3.6f)
        path.lineTo(12f, 4.8f)
        path.moveTo(7.0f, 14.5f)
        path.lineTo(7.0f, 10.6f)
        path.cubicTo(7.0f, 7.2f, 9.2f, 5.2f, 12f, 5.2f)
        path.cubicTo(14.8f, 5.2f, 17.0f, 7.2f, 17.0f, 10.6f)
        path.lineTo(17.0f, 14.5f)
        path.lineTo(18.8f, 16.8f)
        path.lineTo(5.2f, 16.8f)
        path.close()
        c.drawPath(path, strokePaint)
        rect.set(9.8f, 17.0f, 14.2f, 20.6f)
        c.drawArc(rect, 15f, 150f, false, strokePaint)
    }

    // 22. Vibrate: crisp phone shaking tightly left and right with subtle buzz arcs
    private fun drawVibrate(c: Canvas, color: Int, ms: Long, alpha: Float) {
        val cycle = if (ms >= 9000L) 0f else ((ms % 900L) / 900f)
        val buzz = if (cycle < 0.62f) sin((cycle / 0.62f) * PI.toFloat() * 8f) * 1.4f else 0f
        setupStroke(color, alpha, 2.0f)
        c.save()
        c.translate(buzz, 0f)
        rect.set(7.8f, 4.2f, 16.2f, 19.8f)
        c.drawRoundRect(rect, 2.2f, 2.2f, strokePaint)
        c.drawLine(10.8f, 16.8f, 13.2f, 16.8f, strokePaint)
        c.restore()
        val waveA = alpha * if (cycle < 0.62f) 0.85f else 0.35f
        setupStroke(color, waveA, 1.8f)
        c.drawLine(4.2f, 8.8f, 4.2f, 15.2f, strokePaint)
        c.drawLine(19.8f, 8.8f, 19.8f, 15.2f, strokePaint)
    }

    // 23. Flashlight: crisp torch with gentle top beam pulse
    private fun drawFlashlight(c: Canvas, color: Int, ms: Long, alpha: Float) {
        val pulse = if (ms >= 9000L) 0.7f else (0.45f + 0.55f * (0.5f + 0.5f * sin(ms / 480f)))
        setupStroke(color, alpha * pulse, 1.8f)
        c.drawLine(12f, 2.6f, 12f, 4.8f, strokePaint)
        c.drawLine(7.6f, 4.0f, 8.8f, 5.6f, strokePaint)
        c.drawLine(16.4f, 4.0f, 15.2f, 5.6f, strokePaint)
        setupStroke(color, alpha, 2.0f)
        path.reset()
        path.moveTo(8.5f, 8.0f)
        path.lineTo(15.5f, 8.0f)
        path.lineTo(14.0f, 11.4f)
        path.lineTo(14.0f, 20.0f)
        path.quadTo(14.0f, 21.0f, 12.8f, 21.0f)
        path.lineTo(11.2f, 21.0f)
        path.quadTo(10.0f, 21.0f, 10.0f, 20.0f)
        path.lineTo(10.0f, 11.4f)
        path.close()
        c.drawPath(path, strokePaint)
    }

    // 24. Delivery: crisp rounded package gliding gently forward (verified deliveries only)
    private fun drawDelivery(c: Canvas, color: Int, ms: Long, alpha: Float) {
        val bob = if (ms >= 9000L) 0f else sin(ms / 340f) * 0.9f
        setupStroke(color, alpha, 2.0f)
        c.save()
        c.translate(0f, bob)
        rect.set(5.2f, 6.2f, 18.8f, 18.4f)
        c.drawRoundRect(rect, 2.4f, 2.4f, strokePaint)
        c.drawLine(5.6f, 10.6f, 18.4f, 10.6f, strokePaint)
        c.drawLine(12f, 6.4f, 12f, 10.6f, strokePaint)
        c.restore()
    }

    // 25. Ride: crisp minimal car silhouette bobbing gently (verified rides only)
    private fun drawRide(c: Canvas, color: Int, ms: Long, alpha: Float) {
        val bob = if (ms >= 9000L) 0f else sin(ms / 320f) * 0.7f
        setupStroke(color, alpha, 2.0f)
        c.save()
        c.translate(0f, bob)
        path.reset()
        path.moveTo(4.2f, 14.5f)
        path.lineTo(5.8f, 9.6f)
        path.quadTo(6.4f, 8.0f, 8.2f, 8.0f)
        path.lineTo(15.8f, 8.0f)
        path.quadTo(17.6f, 8.0f, 18.2f, 9.6f)
        path.lineTo(19.8f, 14.5f)
        path.lineTo(19.8f, 16.5f)
        path.lineTo(4.2f, 16.5f)
        path.close()
        c.drawPath(path, strokePaint)
        setupFill(color, alpha)
        c.drawCircle(7.8f, 17.2f, 1.7f, fillPaint)
        c.drawCircle(16.2f, 17.2f, 1.7f, fillPaint)
        c.restore()
    }

    // 26. Bluetooth: crisp rune with subtle pulse on toggle
    private fun drawBluetooth(c: Canvas, color: Int, ms: Long, alpha: Float) {
        val u = (ms / 500f).coerceIn(0f, 1f)
        val sc = 1f + 0.12f * sin(u * PI.toFloat()) * (1f - u)
        setupStroke(color, alpha, 2.0f)
        c.save()
        c.scale(sc, sc, 12f, 12f)
        path.reset()
        path.moveTo(7.2f, 7.5f)
        path.lineTo(16.8f, 16.5f)
        path.lineTo(12.0f, 20.6f)
        path.lineTo(12.0f, 3.4f)
        path.lineTo(16.8f, 7.5f)
        path.lineTo(7.2f, 16.5f)
        c.drawPath(path, strokePaint)
        c.restore()
    }

    // 27. Headphones / Earbuds: rounded headband and cups with small pop
    private fun drawHeadphones(c: Canvas, color: Int, ms: Long, alpha: Float) {
        val u = (ms / 480f).coerceIn(0f, 1f)
        val sc = 1f + 0.12f * sin(u * PI.toFloat()) * (1f - u)
        setupStroke(color, alpha, 2.0f)
        c.save()
        c.scale(sc, sc, 12f, 12f)
        rect.set(4.5f, 4.5f, 19.5f, 19.5f)
        c.drawArc(rect, 180f, 180f, false, strokePaint)
        rect.set(3.6f, 12.2f, 7.4f, 18.8f)
        c.drawRoundRect(rect, 1.8f, 1.8f, strokePaint)
        rect.set(16.6f, 12.2f, 20.4f, 18.8f)
        c.drawRoundRect(rect, 1.8f, 1.8f, strokePaint)
        c.restore()
    }

    // 28. Do Not Disturb: crescent moon rocking gently into place
    private fun drawDnd(c: Canvas, color: Int, ms: Long, alpha: Float) {
        val u = (ms / 520f).coerceIn(0f, 1f)
        val rock = -28f * (1f - smooth(u)) + sin(u * PI.toFloat() * 2f) * 6f * (1f - u)
        setupStroke(color, alpha, 2.0f)
        c.save()
        c.rotate(rock, 12f, 12f)
        path.reset()
        path.moveTo(18.5f, 14.2f)
        path.cubicTo(17.1f, 17.6f, 13.6f, 19.8f, 9.8f, 19.0f)
        path.cubicTo(6.0f, 18.2f, 3.8f, 14.6f, 4.6f, 10.8f)
        path.cubicTo(5.3f, 7.3f, 8.2f, 4.9f, 11.7f, 4.6f)
        path.cubicTo(9.8f, 7.2f, 10.2f, 10.8f, 12.6f, 12.8f)
        path.cubicTo(14.3f, 14.2f, 16.5f, 14.7f, 18.5f, 14.2f)
        path.close()
        c.drawPath(path, strokePaint)
        c.restore()
    }

    // 29. Airplane: crisp minimal jet gliding gently diagonally
    private fun drawAirplane(c: Canvas, color: Int, ms: Long, alpha: Float) {
        val u = smooth((ms / 480f).coerceIn(0f, 1f))
        val shift = (1f - u) * 3.0f
        setupStroke(color, alpha, 2.0f)
        c.save()
        c.translate(-shift, shift)
        path.reset()
        path.moveTo(4.2f, 19.4f)
        path.lineTo(19.6f, 4.4f)
        path.moveTo(13.2f, 10.8f)
        path.lineTo(6.0f, 6.4f)
        path.moveTo(13.2f, 10.8f)
        path.lineTo(17.6f, 18.0f)
        path.moveTo(7.4f, 16.2f)
        path.lineTo(4.4f, 15.2f)
        path.moveTo(7.4f, 16.2f)
        path.lineTo(8.4f, 19.2f)
        c.drawPath(path, strokePaint)
        c.restore()
    }

    // 30. Power saving: crisp leaf swaying gently
    private fun drawPowerSaver(c: Canvas, color: Int, ms: Long, alpha: Float) {
        val u = (ms / 520f).coerceIn(0f, 1f)
        val sway = sin(u * PI.toFloat() * 2.5f) * 10f * (1f - u)
        setupStroke(color, alpha, 2.0f)
        c.save()
        c.rotate(sway, 6f, 19f)
        path.reset()
        path.moveTo(5.6f, 18.6f)
        path.cubicTo(5.4f, 10.8f, 10.4f, 5.2f, 19.0f, 5.0f)
        path.cubicTo(18.8f, 13.6f, 13.4f, 18.6f, 5.6f, 18.6f)
        path.close()
        c.drawPath(path, strokePaint)
        c.drawLine(5.6f, 18.6f, 13.2f, 11.0f, strokePaint)
        c.restore()
    }

    // 31. Active call: crisp phone handset with gentle outward wave pulse
    private fun drawCallActive(c: Canvas, color: Int, ms: Long, alpha: Float) {
        val pulse = if (ms >= 9000L) 0.5f else (0.5f + 0.5f * sin(ms / 420f))
        setupStroke(color, alpha, 2.0f)
        path.reset()
        path.moveTo(6.6f, 4.8f)
        path.lineTo(9.2f, 4.8f)
        path.lineTo(10.6f, 8.6f)
        path.lineTo(8.6f, 10.2f)
        path.quadTo(10.2f, 13.8f, 13.8f, 15.4f)
        path.lineTo(15.4f, 13.4f)
        path.lineTo(19.2f, 14.8f)
        path.lineTo(19.2f, 17.4f)
        path.quadTo(19.2f, 19.6f, 16.8f, 19.4f)
        path.cubicTo(10.2f, 18.8f, 5.2f, 13.8f, 4.6f, 7.2f)
        path.quadTo(4.4f, 4.8f, 6.6f, 4.8f)
        path.close()
        c.drawPath(path, strokePaint)
        // Subtle outgoing voice arcs
        setupStroke(color, alpha * (0.28f + 0.52f * pulse), 1.8f)
        rect.set(11.6f, 3.8f, 19.6f, 11.8f)
        c.drawArc(rect, -80f, 70f, false, strokePaint)
    }

    // 32. Timer: circular dial with sweeping hand
    private fun drawTimer(c: Canvas, color: Int, ms: Long, alpha: Float) {
        val angle = if (ms >= 9000L) 45f else ((ms % 2400L) / 2400f) * 360f
        setupStroke(color, alpha, 2.0f)
        c.drawLine(9.8f, 3.2f, 14.2f, 3.2f, strokePaint)
        c.drawCircle(12f, 13.0f, 7.4f, strokePaint)
        c.save()
        c.rotate(angle, 12f, 13.0f)
        c.drawLine(12f, 13.0f, 12f, 8.2f, strokePaint)
        c.restore()
    }

    // 33. Navigation: crisp directional arrow gliding subtly forward
    private fun drawNavigation(c: Canvas, color: Int, ms: Long, alpha: Float) {
        val glide = if (ms >= 9000L) 0f else sin(ms / 360f) * 1.1f
        setupStroke(color, alpha, 2.0f)
        c.save()
        c.translate(0f, -glide)
        path.reset()
        path.moveTo(12f, 4.2f)
        path.lineTo(18.6f, 19.2f)
        path.lineTo(12f, 15.8f)
        path.lineTo(5.4f, 19.2f)
        path.close()
        c.drawPath(path, strokePaint)
        c.restore()
    }

    // 34. Neutral: soft rounded ring with gentle pulse for unknown/generic events
    private fun drawNeutral(c: Canvas, color: Int, ms: Long, alpha: Float) {
        val pulse = if (ms >= 9000L) 0.5f else (0.5f + 0.5f * sin(ms / 520f))
        setupStroke(color, alpha * (0.45f + 0.45f * pulse), 2.0f)
        c.drawCircle(12f, 12f, 7.2f, strokePaint)
        setupFill(color, alpha)
        c.drawCircle(12f, 12f, 2.4f + 0.5f * pulse, fillPaint)
    }

    companion object {
        fun defaultColorFor(kind: StatusIconKind): Int = when (kind) {
            StatusIconKind.CHARGING,
            StatusIconKind.BATTERY_FULL,
            StatusIconKind.CONNECTED,
            StatusIconKind.CALL_ACTIVE,
            StatusIconKind.SAVED,
            StatusIconKind.DONE,
            StatusIconKind.UPLOADING -> Colors.GREEN
            StatusIconKind.BATTERY_LOW,
            StatusIconKind.DELETING,
            StatusIconKind.FAILED,
            StatusIconKind.RECORDING,
            StatusIconKind.SILENT -> Colors.RED
            StatusIconKind.HOTSPOT,
            StatusIconKind.WIFI_ON,
            StatusIconKind.BLUETOOTH -> Colors.BLUE
            StatusIconKind.VIBRATE,
            StatusIconKind.DND -> Colors.PURPLE
            StatusIconKind.AIRPLANE,
            StatusIconKind.TIMER -> Colors.ORANGE
            StatusIconKind.POWER_SAVER -> Colors.YELLOW
            StatusIconKind.DISCONNECTED,
            StatusIconKind.WIFI_OFF,
            StatusIconKind.PAUSED -> Colors.SILVER
            else -> Colors.INK
        }
    }
}

/**
 * Glass notification center bell button for the expanded music card.
 * Glass notification bell button for the expanded music card.
 *
 * - With 0 notifications: visible as a sleek 26dp glass circle with Halo's unified 24x24 rounded
 *   bell, popping in with one gentle swing and very subtle calm idle breathing.
 * - With 1+ notifications: completely hidden (GONE, zero width, zero gap, no count pill).
 * - Transitions live on a bouncy, interruptible [Spring]: shrinks away with a small bounce while
 *   collapsing its slot smoothly when a notification arrives, and pops back in with one gentle
 *   swing when notifications clear.
 * - Respects system animation speed and pauses all animation loops when hidden or screen off.
 */
class MusicBellView(context: Context, leadingGapDp: Float = 0f) : View(context) {
    private val d = resources.displayMetrics.density
    private val circleSize = (26f * d + 0.5f).toInt()
    private val leadingGap = (leadingGapDp * d + 0.5f).toInt().coerceAtLeast(0)
    private val bellSize = 14.5f * d

    private val showSpring = Spring(0f, 0.002f)
    private var wantVisible: Boolean = false
    private var lastStepNanos: Long = 0L
    private var swingStartMs: Long = 0L
    private var popStartMs: Long = 0L
    private var idleStartMs: Long = 0L
    private var animationAllowed: Boolean = true
    private var stillMode: Boolean = false
    private var running: Boolean = false

    private var cachedAnimScale = 1f
    private var scaleCheckedAt = 0L

    private val bgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
        color = Color.argb(46, 255, 255, 255)
    }
    private val rimPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 1f * d
        color = Color.argb(48, 255, 255, 255)
    }
    private val strokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
        strokeJoin = Paint.Join.ROUND
        color = Color.WHITE
    }
    private val bgRect = RectF()
    private val bellPath = Path()
    private val clapperRect = RectF()

    private val frameTick = Runnable {
        if (!shouldAnimate()) {
            running = false
            lastStepNanos = 0L
            return@Runnable
        }
        val nowNanos = System.nanoTime()
        val dt = if (lastStepNanos == 0L) 1f / 60f else ((nowNanos - lastStepNanos) / 1e9f).coerceIn(1f / 120f, 1f / 20f)
        lastStepNanos = nowNanos
        val moved = showSpring.step(dt)
        if (moved) {
            val nextW = desiredSlotWidth()
            if (nextW != measuredWidth) requestLayout()
        } else if (!wantVisible && showSpring.value <= 0.005f) {
            showSpring.snap(0f)
            if (visibility != View.GONE) {
                visibility = View.GONE
                requestLayout()
            }
        }
        invalidate()
        if (shouldAnimate()) {
            scheduleNext()
        } else {
            running = false
            lastStepNanos = 0L
        }
    }

    private fun animScale(): Float {
        val now = SystemClock.uptimeMillis()
        if (scaleCheckedAt == 0L || now - scaleCheckedAt > 3000L) {
            scaleCheckedAt = now
            cachedAnimScale = try {
                Settings.Global.getFloat(context.contentResolver, Settings.Global.ANIMATOR_DURATION_SCALE, 1f)
            } catch (_: Throwable) {
                1f
            }
        }
        return cachedAnimScale
    }

    private fun desiredSlotWidth(): Int {
        val p = showSpring.value.coerceIn(0f, 1f)
        val total = circleSize + leadingGap
        if (!wantVisible && p <= 0.005f) return 0
        return (total * p + 0.5f).toInt().coerceIn(0, total)
    }

    fun initCount(initialCount: Int, still: Boolean = false) {
        stillMode = still
        val show = initialCount <= 0
        wantVisible = show
        showSpring.snap(if (show) 1f else 0f)
        visibility = if (show) View.VISIBLE else View.GONE
        isClickable = show
        isFocusable = show
        contentDescription = "Open notification center"
        val now = SystemClock.uptimeMillis()
        popStartMs = if (show) now else 0L
        swingStartMs = if (show) now else 0L
        idleStartMs = now
        lastStepNanos = 0L
        requestLayout()
        invalidate()
        syncLoop()
    }

    /**
     * Shows the glass bell ONLY when [nextCount] == 0.
     * On notification arrival (> 0), shrinks away with a small bounce while smoothly collapsing
     * its horizontal slot. On clear (== 0), pops back in with one gentle swing.
     */
    fun setNotifCount(nextCount: Int, animate: Boolean = true) {
        val show = nextCount <= 0
        if (show == wantVisible) return
        wantVisible = show
        val sc = animScale()
        val canAnim = animate && animationAllowed && !stillMode && sc > 0f && isAttachedToWindow
        val now = SystemClock.uptimeMillis()
        if (show) {
            visibility = View.VISIBLE
            isClickable = true
            isFocusable = true
            popStartMs = 0L
            swingStartMs = now
            idleStartMs = now
            if (canAnim) {
                val k = (HaloTheme.STIFF * 0.92f) / (sc * sc)
                showSpring.to(1f, k, 0.54f)
                lastStepNanos = 0L
                requestLayout()
                invalidate()
                syncLoop()
            } else {
                showSpring.snap(1f)
                requestLayout()
                invalidate()
                syncLoop()
            }
        } else {
            isClickable = false
            isFocusable = false
            if (canAnim) {
                val k = (HaloTheme.STIFF * 0.88f) / (sc * sc)
                if (showSpring.value > 0.7f) showSpring.kick(2.4f)
                showSpring.to(0f, k, 0.72f)
                lastStepNanos = 0L
                syncLoop()
            } else {
                showSpring.snap(0f)
                visibility = View.GONE
                requestLayout()
                invalidate()
                syncLoop()
            }
        }
    }

    fun setAnimationAllowed(allowed: Boolean) {
        if (animationAllowed == allowed) return
        animationAllowed = allowed
        if (!allowed) {
            removeCallbacks(frameTick)
            running = false
            lastStepNanos = 0L
            if (!showSpring.atRest) {
                showSpring.snap(if (wantVisible) 1f else 0f)
                visibility = if (wantVisible) View.VISIBLE else View.GONE
                requestLayout()
            }
        } else {
            syncLoop()
        }
        invalidate()
    }

    fun cancelAndReset() {
        removeCallbacks(frameTick)
        animate().cancel()
        running = false
        lastStepNanos = 0L
        showSpring.snap(if (wantVisible) 1f else 0f)
        visibility = if (wantVisible) View.VISIBLE else View.GONE
        scaleX = 1f
        scaleY = 1f
        rotation = 0f
        alpha = 1f
    }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        setMeasuredDimension(desiredSlotWidth(), circleSize)
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        pivotX = if (w > 0) (leadingGap + circleSize / 2f).coerceAtMost(w.toFloat()) else 0f
        pivotY = h / 2f
    }

    private fun shouldAnimate(): Boolean {
        if (!animationAllowed || stillMode || !isAttachedToWindow || windowVisibility != View.VISIBLE) return false
        val sc = animScale()
        if (sc <= 0f) return false
        if (!showSpring.atRest) return visibility == View.VISIBLE
        if (!wantVisible || !isShown) return false
        val now = SystemClock.uptimeMillis()
        if (popStartMs > 0L && now - popStartMs < (340f * sc).toLong()) return true
        if (swingStartMs > 0L && now - swingStartMs < (680f * sc).toLong()) return true
        // Subtle calm idle breath while showing the zero-notification glass bell.
        return true
    }

    private fun syncLoop() {
        if (shouldAnimate()) {
            if (!running) {
                running = true
                lastStepNanos = 0L
                scheduleNext()
            }
        } else {
            removeCallbacks(frameTick)
            running = false
            lastStepNanos = 0L
        }
    }

    private fun scheduleNext() {
        removeCallbacks(frameTick)
        postOnAnimation(frameTick)
    }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        val now = SystemClock.uptimeMillis()
        if (wantVisible) {
            if (popStartMs == 0L && showSpring.atRest) popStartMs = now
            if (swingStartMs == 0L) swingStartMs = now
            if (idleStartMs == 0L) idleStartMs = now
        }
        syncLoop()
    }

    override fun onDetachedFromWindow() {
        cancelAndReset()
        super.onDetachedFromWindow()
    }

    override fun onVisibilityChanged(changedView: View, visibility: Int) {
        super.onVisibilityChanged(changedView, visibility)
        syncLoop()
    }

    override fun onWindowVisibilityChanged(visibility: Int) {
        super.onWindowVisibilityChanged(visibility)
        syncLoop()
    }

    override fun onDraw(canvas: Canvas) {
        val rawP = showSpring.value
        val p = rawP.coerceIn(0f, 1f)
        val w = width.toFloat()
        val h = height.toFloat()
        if (p <= 0.005f || w <= 0.5f || h <= 0.5f) return

        val now = SystemClock.uptimeMillis()
        val sc = animScale()
        val animated = animationAllowed && !stillMode && sc > 0f
        val scaleDiv = sc.coerceAtLeast(0.1f)

        val idleWave = if (animated && wantVisible) {
            0.5f + 0.5f * sin(((now - idleStartMs) / 3600f) * 2f * PI.toFloat())
        } else {
            0.5f
        }

        // Content fades out first on disappear; shape grows first then icon fades in on appear.
        val shapeAlpha = if (wantVisible) (p / 0.72f).coerceIn(0f, 1f) else (p / 0.85f).coerceIn(0f, 1f)
        val iconAlpha = if (wantVisible) ((p - 0.16f) / 0.58f).coerceIn(0f, 1f) else ((p - 0.34f) / 0.56f).coerceIn(0f, 1f)

        // Entry pop bounce on initial card open; live show/hide driven directly by showSpring.
        val popElapsed = if (animated && popStartMs > 0L) (now - popStartMs) / scaleDiv else 9999f
        val entryScale = if (animated && popStartMs > 0L && popElapsed < 260f) {
            val u = (popElapsed / 260f).coerceIn(0f, 1f)
            val inv = 1f - u
            0.48f + 0.52f * (1f - inv * inv * (cos(u * PI.toFloat() * 1.55f) * 0.78f + 0.22f * inv))
        } else {
            1f
        }
        val drawScale = (rawP.coerceIn(0f, 1.14f) * entryScale).coerceAtLeast(0.01f)

        // One crisp bell swing on appear, plus whisper-soft idle sway at rest.
        val swingElapsed = if (animated && swingStartMs > 0L) (now - swingStartMs) / scaleDiv else 9999f
        val swingDeg = when {
            animated && swingStartMs > 0L && swingElapsed < 620f -> {
                val u = (swingElapsed / 620f).coerceIn(0f, 1f)
                sin(u * PI.toFloat() * 3.0f) * 20f * (1f - u) * (1f - u * 0.4f)
            }
            animated && wantVisible -> sin(((now - idleStartMs) / 3600f) * 2f * PI.toFloat()) * 2.2f
            else -> 0f
        }

        val cx = (leadingGap + circleSize / 2f) * p
        val cy = h / 2f
        val r = (circleSize / 2f) * drawScale

        // Glass circle with hairline rim inset by half its stroke width.
        val bgAlpha = ((42 + (14 * idleWave).toInt()) * shapeAlpha).toInt().coerceIn(0, 255)
        bgPaint.color = Color.argb(bgAlpha, 255, 255, 255)
        bgRect.set(cx - r, cy - r, cx + r, cy + r)
        canvas.drawOval(bgRect, bgPaint)
        val inset = rimPaint.strokeWidth / 2f
        if (r > inset) {
            rimPaint.color = Color.argb(((40 + (22 * idleWave).toInt()) * shapeAlpha).toInt().coerceIn(0, 255), 255, 255, 255)
            bgRect.inset(inset, inset)
            canvas.drawOval(bgRect, rimPaint)
        }

        if (iconAlpha > 0.01f) {
            val unit = bellSize / 24f
            canvas.save()
            canvas.translate(cx, cy)
            canvas.scale(drawScale, drawScale)
            canvas.translate(-bellSize / 2f, -bellSize / 2f)
            canvas.scale(unit, unit)
            canvas.rotate(swingDeg, 12f, 4.5f)
            strokePaint.color = Color.argb(((225 + (30 * idleWave).toInt()) * iconAlpha).toInt().coerceIn(0, 255), 255, 255, 255)
            strokePaint.strokeWidth = 2.1f
            bellPath.reset()
            bellPath.moveTo(12f, 3.6f)
            bellPath.lineTo(12f, 4.8f)
            bellPath.moveTo(7.0f, 14.5f)
            bellPath.lineTo(7.0f, 10.6f)
            bellPath.cubicTo(7.0f, 7.2f, 9.2f, 5.2f, 12f, 5.2f)
            bellPath.cubicTo(14.8f, 5.2f, 17.0f, 7.2f, 17.0f, 10.6f)
            bellPath.lineTo(17.0f, 14.5f)
            bellPath.lineTo(18.8f, 16.8f)
            bellPath.lineTo(5.2f, 16.8f)
            bellPath.close()
            canvas.drawPath(bellPath, strokePaint)
            clapperRect.set(9.8f, 17.0f, 14.2f, 20.6f)
            canvas.drawArc(clapperRect, 15f, 150f, false, strokePaint)
            canvas.restore()
        }

        if (!shouldAnimate()) {
            running = false
            lastStepNanos = 0L
        }
    }
}
