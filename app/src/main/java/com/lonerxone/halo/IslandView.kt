package com.lonerxone.halo

import android.annotation.SuppressLint
import android.app.PendingIntent
import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapShader
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Matrix
import android.graphics.Outline
import android.graphics.Paint
import android.graphics.Rect
import android.graphics.RectF
import android.graphics.Shader
import android.graphics.Typeface
import android.graphics.drawable.Drawable
import android.graphics.drawable.GradientDrawable
import android.os.BatteryManager
import android.os.SystemClock
import android.provider.Settings
import android.text.TextUtils
import android.text.format.DateFormat
import android.text.format.DateUtils
import android.util.TypedValue
import android.view.Choreographer
import android.view.GestureDetector
import android.view.Gravity
import android.view.HapticFeedbackConstants
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.view.ViewOutlineProvider
import android.view.animation.DecelerateInterpolator
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import java.util.Date
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * The island: a black shape that morphs between a hidden circle on the camera,
 * a compact pill, and open cards.
 *
 * - Drawn in a fixed full-width window (resizing overlays makes Android stretch
 *   frames); touches come from a separate window that follows the shape.
 * - Every visual channel is its own closed-form [Spring], so motion is exact at
 *   any frame rate and keeps its velocity when interrupted.
 * - Compact pills size themselves to their content, so nothing gets squeezed
 *   against the camera.
 * - Open cards use the space beside the camera (the "camera row") for small
 *   details: time and battery, the app name, a timer.
 */
@SuppressLint("ViewConstructor")
class IslandView(context: Context, private val host: Host) : FrameLayout(context) {

    interface Host {
        fun setTouchArea(area: Rect?)
        fun openMusicApp(info: MusicInfo)
        fun send(intent: PendingIntent?)
        fun openDetail(key: String)
        fun panelItems(): List<PanelItem>
        fun inlineReplyContext(key: String): HaloNotificationListener.InlineReplyContext?
        fun sendInlineReply(key: String, text: String): Boolean
        fun clearAll()
        fun torchOff()
        fun dismissNotification(key: String)
        /** Things switched on that the notification center can switch off. */
        fun quickStates(): List<Quick>
        fun quickAction(id: String)
        /** The buttons beside "Notifications" (up to four, chosen in settings). */
        fun controlStates(): List<Controls.State>
        fun controlTap(id: String)
        /** Calls: microphone mute (true = muted now), and answer / end with Android's call service as a fallback. */
        fun toggleMute(): Boolean
        fun isMuted(): Boolean
        fun answerCall(intent: PendingIntent?)
        fun endCall(intent: PendingIntent?)
        /** Screen recording: pause / resume, and stop. */
        fun recPause()
        fun recStop()
        /** In-island SIPHON download flow. */
        fun setInputFocus(want: Boolean)
        fun siphonOpenInput()
        fun siphonShowDownloads()
        fun openSiphonApp()
        fun siphonControlDownload(downloadId: String, action: String)
        fun siphonInspect(url: String)
        fun siphonSelectFormat(index: Int)
        fun siphonDownload(wifiOnly: Boolean)
        fun siphonBackToInput()
        fun siphonClose()
    }

    enum class Mode { HIDDEN, IDLE, COMPACT, EXPANDED, PANEL }

    sealed class Content {
        object None : Content()
        data class Music(val info: MusicInfo) : Content()
        data class Popup(val pop: Pop) : Content()
        data class Note(val note: NotifInfo) : Content()
        data class Call(val call: CallInfo) : Content()
        data class Timer(val timer: TimerInfo) : Content()
        data class Transfer(val transfers: List<TransferInfo>) : Content() {
            val transfer: TransferInfo get() = transfers.first()
        }
        data class Nav(val nav: NavInfo) : Content()
        data class Torch(val cameraId: String) : Content()
        /** The lock screen: a padlock; [unlocked] = the moment it springs open. */
        data class Lock(val unlocked: Boolean) : Content()
        /** A screen recording (Halo's or another app's): red dot and timer. */
        data class Rec(val rec: RecInfo) : Content()
        /** An alarm going off, or a timer that just finished. */
        data class Alarm(val alarm: AlarmInfo) : Content()
        /** A one-time code, ready to copy. */
        data class Otp(val otp: OtpInfo) : Content()
        /** A ride or delivery on its way. */
        data class Live(val live: LiveInfo) : Content()
        /** In-island SIPHON link inspect and download selector. */
        data class Siphon(val info: SiphonInfo) : Content()
    }

    /** On the lock screen: the notification center stays shut (your notifications are private). */
    var onLockScreen = false

    /** Authoritative activity kind for split bubble progress rings, equaliser, breathing dot, and badges. */
    enum class BubbleKind {
        GENERIC, MUSIC, TIMER, DOWNLOAD, RECORDING, CALL, LIVE, NAV, TORCH, ALARM, OTP, BELL,
    }

    /** A second live activity shown as a small circle beside the pill. */
    class Bubble(
        val key: String,
        val image: Bitmap?,
        val icon: Int,
        val accent: Int,
        val progress: Float,
        /** A small companion (the bell), rather than a full second activity. */
        val small: Boolean = false,
        /** Authoritative task kind (never guessed from free text). */
        val kind: BubbleKind = BubbleKind.GENERIC,
        /** Optional item count for a compact corner badge. */
        val count: Int = 0,
        /** Whether the background activity is actively running. */
        val active: Boolean = false,
        /** Hold it: open the app behind it. */
        val onHold: (() -> Unit)? = null,
        val onTap: () -> Unit,
    )

    /** The same short key HaloService gives each kind's bubble ("m" music, "r" recording…). */
    private fun keyOf(c: Content): String? = when (c) {
        is Content.Music -> "m"
        is Content.Call -> "c"
        is Content.Timer -> "t"
        is Content.Transfer -> "d"
        is Content.Nav -> "g"
        is Content.Torch -> "f"
        is Content.Rec -> "r"
        is Content.Alarm -> "a"
        is Content.Otp -> "o"
        is Content.Live -> "v"
        is Content.Siphon -> "s"
        else -> null
    }

    /** Set by the service when you tap the bubble: the bubble's activity takes the pill and opens. */
    var expandNext = false

    /** Where the bubble was (centre x, size) when it was tapped: the new pill grows out of it. */
    private var swapFrom: FloatArray? = null

    data class Geometry(
        val notch: Rect?,
        val screenW: Int,
        val screenH: Int,
        val statusBarH: Int,
        val safeLeft: Int = 0,
        val safeTop: Int = 0,
        val safeRight: Int = 0,
        val safeBottom: Int = 0,
    ) {
        val isLandscape: Boolean get() = screenW > screenH
    }

    // ---------- settings pushed in by the service ----------
    var idleEnabled = true
    var hapticsEnabled = true
    var sizeScale = 1f
    /** Fine sizing on top of [sizeScale]: the pill's height and width, and the open card's width (1 = standard). */
    var capH = 1f
    /** The user's Motion speed and Bounce (see [HaloTheme.speed] and [HaloTheme.bounce]). */
    var motionSpeed = 1f
    var motionBounce = 0f
    var capW = 1f
    var cardW = 1f
    var offsetX = 0f
    var offsetY = 0f
    /** 0 = pure black (default), 1 = most see-through. */
    var glassStrength = 0f
    var artBackdrop = true
    var lowPower = false
    /** When true, pauses live wallpaper video while Halo's own screen recorder is active (default OFF). */
    var pauseLiveWallpaperOnRecord = false
    /** Battery saver is on: update clocks less often. */
    var saver = false
    /** The user's pictures: one fills the island, one sits behind the notification center. */
    var islandPic: Bitmap? = null
        set(value) {
            field = value
            islandShader = value?.let { BitmapShader(it, Shader.TileMode.CLAMP, Shader.TileMode.CLAMP) }
            invalidate()
        }
    var panelPic: Bitmap? = null
        set(value) {
            field = value
            panelShader = value?.let { BitmapShader(it, Shader.TileMode.CLAMP, Shader.TileMode.CLAMP) }
            invalidate()
        }
    /** 0..0.9: black laid over the pictures so text stays readable. */
    var picDim = 0.45f
        set(value) {
            field = value
            videoDimView?.alpha = if (isVideoHostReady()) effectiveBackdropDim() * (1f - posterFade) else 0f
            invalidate()
        }

    /** Guarantees readable contrast behind transparent glass cards on bright panel wallpapers too. */
    private fun effectiveBackdropDim(forPanel: Boolean = backdropOwner == BackdropOwner.PANEL): Float =
        if (forPanel) max(picDim, 0.34f) else picDim
    private enum class BackdropOwner { ISLAND, PANEL }

    private var screenActive = true
    private var backdropOwner: BackdropOwner = BackdropOwner.ISLAND
    private var panelBackdropHold = false
    private var ownerCrossfade = 1f
    private var ownerCrossfadeFrom: BackdropOwner = BackdropOwner.ISLAND
    private var ownerCrossfadeAnim: android.animation.ValueAnimator? = null
    private var islandAnim: android.graphics.drawable.AnimatedImageDrawable? = null
    private var panelAnim: android.graphics.drawable.AnimatedImageDrawable? = null
    private var islandVideo: java.io.File? = null
    private var panelVideo: java.io.File? = null
    private var islandVideoStamp: Long = 0L
    private var panelVideoStamp: Long = 0L
    private var videoHost: FrameLayout? = null
    private var liveVideoView: LiveVideoView? = null
    private var videoDimView: View? = null
    private var videoState: LivePlaybackState = LivePlaybackState.OFF
    private var posterFade: Float = 1f
    private var posterFadeAnim: android.animation.ValueAnimator? = null
    private var videoLastW = 0
    private var videoLastH = 0
    private var videoOutlineValid = false
    private var videoDesiredActive = false
    private val videoOutlineRect = Rect()
    private val videoClipRect = RectF()
    private var videoClipR = 0f
    private var lastDrawPaintedPoster = false
    private var bubbleVideoLogging = false
    private val bubbleVideoLogTick = object : Runnable {
        override fun run() {
            if (!bubbleVisible || !screenActive || !isAttachedToWindow) {
                bubbleVideoLogging = false
                return
            }
            android.util.Log.d(
                "HaloBubbleVideo",
                "videoState=$videoState videoDesiredActive=$videoDesiredActive " +
                    "hostAlpha=${"%.2f".format(videoHost?.alpha ?: 0f)} posterFade=${"%.2f".format(posterFade)} " +
                    "posterDrawn=$lastDrawPaintedPoster " +
                    "vp=(${liveVideoView?.currentViewportSummary()}) " +
                    "clip=[${videoClipRect.left.toInt()},${videoClipRect.top.toInt()},${videoClipRect.right.toInt()},${videoClipRect.bottom.toInt()}] " +
                    "ownRecLight=${isRecordingLight()} pauseRecWp=$pauseLiveWallpaperOnRecord",
            )
            postDelayed(this, 1000L)
        }
    }

    private fun syncBubbleVideoLogger() {
        val want = bubbleVisible && screenActive && isAttachedToWindow
        if (want && !bubbleVideoLogging) {
            bubbleVideoLogging = true
            removeCallbacks(bubbleVideoLogTick)
            post(bubbleVideoLogTick)
        } else if (!want && bubbleVideoLogging) {
            bubbleVideoLogging = false
            removeCallbacks(bubbleVideoLogTick)
        }
    }
    private val animCallback = object : Drawable.Callback {
        override fun invalidateDrawable(who: Drawable) {
            invalidate()
        }
        override fun scheduleDrawable(who: Drawable, what: Runnable, `when`: Long) {
            postDelayed(what, (`when` - SystemClock.uptimeMillis()).coerceAtLeast(0L))
        }
        override fun unscheduleDrawable(who: Drawable, what: Runnable) {
            removeCallbacks(what)
        }
    }

    fun setScreenActive(active: Boolean) {
        if (screenActive == active) return
        screenActive = active
        syncLiveMediaPlayback()
        syncAllAnimations()
        if (!active) {
            removeCallbacks(ticker)
            removeCallbacks(timerTick)
            cancelPanelAnims()
            syncBubbleVideoLogger()
            Beat.ensure(context, false)
        } else {
            syncBubbleVideoLogger()
            if (needsTicker()) {
                removeCallbacks(ticker)
                postDelayed(ticker, 250L)
            }
            if (content is Content.Timer && mode != Mode.HIDDEN && mode != Mode.IDLE) {
                removeCallbacks(timerTick)
                post(timerTick)
            }
            val musicPlayingMain = content is Content.Music && (content as Content.Music).info.playing && mode != Mode.PANEL && mode != Mode.HIDDEN
            val musicPlayingBubble = mode == Mode.COMPACT && bubble?.kind == BubbleKind.MUSIC && bubble?.active == true
            if (musicPlayingMain || musicPlayingBubble) {
                Beat.ensure(context, !lowPower && !isRecordingLight())
            }
        }
    }

    fun setBackdrops(island: LoadedBackdrop?, panel: LoadedBackdrop?) {
        val nextIslandPic = island?.poster
        if (nextIslandPic !== islandPic) islandPic = nextIslandPic
        val nextPanelPic = panel?.poster
        if (nextPanelPic !== panelPic) panelPic = nextPanelPic

        val nextIslandAnim = island?.animatedDrawable
        if (nextIslandAnim !== islandAnim) {
            islandAnim?.stop()
            islandAnim?.callback = null
            islandAnim = nextIslandAnim
            islandAnim?.callback = animCallback
        }
        val nextPanelAnim = panel?.animatedDrawable
        if (nextPanelAnim !== panelAnim) {
            panelAnim?.stop()
            panelAnim?.callback = null
            panelAnim = nextPanelAnim
            panelAnim?.callback = animCallback
        }
        val videoChanged = islandVideo?.absolutePath != island?.videoFile?.absolutePath ||
            islandVideoStamp != (island?.stamp ?: 0L) ||
            panelVideo?.absolutePath != panel?.videoFile?.absolutePath ||
            panelVideoStamp != (panel?.stamp ?: 0L)
        islandVideo = island?.videoFile
        panelVideo = panel?.videoFile
        islandVideoStamp = island?.stamp ?: 0L
        panelVideoStamp = panel?.stamp ?: 0L
        if (videoChanged) {
            liveVideoView?.setVideo(null, 0L)
        }
        // Pre-allocate full-screen videoHost (INVISIBLE, alpha 0) when any live wallpaper exists
        // so opening the pill, card, or panel never forces a TextureView relayout mid-animation.
        if (islandVideo != null || panelVideo != null) {
            ensureVideoHost()
        }
        syncLiveMediaPlayback()
        invalidate()
    }

    /**
     * While Halo's OWN screen recorder is actively recording (not another app's recorder, and not
     * counting down, paused, or saving), cut continuous island animations (ambient wave, Beat
     * visualizer, 60fps edge breathing, continuous icon loops) so the hardware encoder runs cleanly.
     */
    private fun isRecordingLight(): Boolean =
        IslandStore.rec?.let { it.own && !it.paused && !it.saving && it.countdownUntil == 0L } == true

    /**
     * Live wallpaper video/GIF only pauses during Halo's own recording when the user explicitly
     * opts in via Prefs.REC_PAUSE_LIVE_WP (default OFF). Never pauses for another app's recorder.
     */
    private fun isLiveVideoPausedByRecording(): Boolean =
        isRecordingLight() && pauseLiveWallpaperOnRecord

    private fun activeVideo(allowClosingFade: Boolean = false): Pair<java.io.File, Long>? {
        if (lowPower || !screenActive || isLiveVideoPausedByRecording()) return null
        val closing = (mode == Mode.IDLE || mode == Mode.HIDDEN)
        if (closing && !allowClosingFade) return null
        return when {
            backdropOwner == BackdropOwner.PANEL -> panelVideo?.let { it to panelVideoStamp }
            islandVideo != null -> islandVideo?.let { it to islandVideoStamp }
            content is Content.Siphon -> panelVideo?.let { it to panelVideoStamp }
            else -> null
        }
    }

    private fun isSamePanelAndIslandVideo(): Boolean {
        val pv = panelVideo?.absolutePath ?: return false
        val iv = islandVideo?.absolutePath ?: return false
        return pv == iv && panelVideoStamp == islandVideoStamp
    }

    private fun updateBackdropOwnerOnModeChange(previous: Mode, next: Mode) {
        if (next == Mode.PANEL) {
            ownerCrossfadeAnim?.cancel()
            ownerCrossfade = 1f
            panelBackdropHold = false
            backdropOwner = BackdropOwner.PANEL
            return
        }
        val wasPanel = previous == Mode.PANEL || (panelBackdropHold && backdropOwner == BackdropOwner.PANEL)
        if (wasPanel) {
            // Keep PANEL video, poster, GIF, and dim while shrinking from huge panel size so the
            // island wallpaper never flashes huge on close.
            backdropOwner = BackdropOwner.PANEL
            panelBackdropHold = true
            if (!idleLike(next) && v(1) > 1f && v(1) <= compactH() + dpf(32f)) {
                handoffPanelBackdropToIsland(animate = animScale() > 0f && isAttachedToWindow)
            }
            return
        }
        ownerCrossfadeAnim?.cancel()
        ownerCrossfade = 1f
        panelBackdropHold = false
        backdropOwner = BackdropOwner.ISLAND
    }

    private fun handoffPanelBackdropToIsland(animate: Boolean) {
        if (backdropOwner == BackdropOwner.ISLAND && !panelBackdropHold) return
        panelBackdropHold = false
        backdropOwner = BackdropOwner.ISLAND
        ownerCrossfadeFrom = BackdropOwner.PANEL
        ownerCrossfadeAnim?.cancel()
        if (animate && animScale() > 0f && isAttachedToWindow && !idleLike(mode)) {
            ownerCrossfade = 0f
            ownerCrossfadeAnim = android.animation.ValueAnimator.ofFloat(0f, 1f).apply {
                duration = 160L
                addUpdateListener { a ->
                    ownerCrossfade = a.animatedValue as Float
                    updateVideoFrame()
                    invalidate()
                }
                start()
            }
        } else {
            ownerCrossfade = 1f
        }
        syncLiveMediaPlayback(settled = !animating, animatingNow = animating)
        invalidate()
    }

    private fun ensureVideoHost(): FrameLayout {
        videoHost?.let { return it }
        val initW = geometry.screenW.coerceAtLeast(1)
        val initH = geometry.screenH.coerceAtLeast(1)
        val host = FrameLayout(context).apply {
            visibility = View.INVISIBLE
            alpha = 0f
            outlineProvider = object : ViewOutlineProvider() {
                override fun getOutline(v: View, outline: Outline) {
                    if (videoClipRect.isEmpty || v.width <= 1 || v.height <= 1) {
                        videoOutlineValid = false
                        videoOutlineRect.setEmpty()
                        // Never call setRect(0,0,0,0) (which maps to setEmpty() and disables clipToOutline in HWUI).
                        outline.setRoundRect(0, 0, 1, 1, 0.5f)
                        return
                    }
                    val ox = v.left + v.translationX
                    val oy = v.top + v.translationY
                    val l = (videoClipRect.left - ox).roundToInt().coerceIn(0, v.width)
                    val t = (videoClipRect.top - oy).roundToInt().coerceIn(0, v.height)
                    val r = (videoClipRect.right - ox).roundToInt().coerceIn(l, v.width)
                    val b = (videoClipRect.bottom - oy).roundToInt().coerceIn(t, v.height)
                    if (r - l <= 1 || b - t <= 1) {
                        videoOutlineValid = false
                        videoOutlineRect.setEmpty()
                        outline.setRoundRect(0, 0, 1, 1, 0.5f)
                        return
                    }
                    videoOutlineRect.set(l, t, r, b)
                    outline.setRoundRect(l, t, r, b, videoClipR.coerceAtMost(minOf(r - l, b - t) / 2f))
                    videoOutlineValid = true
                }
            }
            clipToOutline = true
            addOnLayoutChangeListener { v, _, _, _, _, _, _, _, _ ->
                v.post {
                    updateVideoFrame()
                    invalidate()
                }
            }
        }
        val video = LiveVideoView(context).apply {
            requireExplicitViewport = true
            onStateChanged = { next ->
                videoState = next
                when (next) {
                    LivePlaybackState.PLAYING -> {
                        updateVideoFrame()
                        if (posterFade > 0.01f && posterFadeAnim?.isRunning != true) {
                            posterFadeAnim?.cancel()
                            if (animScale() <= 0f) {
                                posterFade = 0f
                                updateVideoFrame()
                            } else {
                                val start = posterFade
                                posterFadeAnim = android.animation.ValueAnimator.ofFloat(start, 0f).apply {
                                    duration = 160L
                                    addUpdateListener { a ->
                                        posterFade = a.animatedValue as Float
                                        if (isVideoHostReady()) {
                                            videoDimView?.alpha = effectiveBackdropDim() * (1f - posterFade)
                                        }
                                        invalidate()
                                    }
                                    start()
                                }
                            }
                        }
                    }
                    LivePlaybackState.LOADING, LivePlaybackState.OFF -> {
                        posterFadeAnim?.cancel()
                        posterFade = 1f
                    }
                    LivePlaybackState.PAUSED -> Unit
                }
                invalidate()
            }
        }
        val dim = View(context).apply {
            setBackgroundColor(Color.BLACK)
            alpha = 0f
        }
        host.addView(video, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT))
        host.addView(dim, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT))
        // Size videoHost ONCE to full screen so expanding a card or opening the panel never
        // triggers a TextureView relayout during animation.
        addView(host, 0, LayoutParams(initW, initH, Gravity.TOP or Gravity.START))
        videoLastW = initW
        videoLastH = initH
        videoHost = host
        liveVideoView = video
        videoDimView = dim
        return host
    }

    private fun syncLiveMediaPlayback(settled: Boolean = false, animatingNow: Boolean = animating) {
        val gifVisible = (!idleLike(mode) || (!settled && animatingNow && v(3) > 0.02f)) && !lowPower && screenActive && !isLiveVideoPausedByRecording()
        val wantPanelGif = gifVisible && backdropOwner == BackdropOwner.PANEL && panelAnim != null
        val wantIslandGif = gifVisible && backdropOwner != BackdropOwner.PANEL && (islandAnim != null || (content is Content.Siphon && panelAnim != null))
        val activeGif = when {
            wantPanelGif -> panelAnim
            wantIslandGif -> islandAnim ?: panelAnim
            else -> null
        }
        syncAllAnimations()
        islandAnim?.let { a ->
            if (a === activeGif) {
                if (!a.isRunning) a.start()
            } else if (a.isRunning) {
                a.stop()
            }
        }
        panelAnim?.let { a ->
            if (a === activeGif) {
                if (!a.isRunning) a.start()
            } else if (a.isRunning) {
                a.stop()
            }
        }

        // While animating toward IDLE/HIDDEN, keep the live video visible so it smoothly scales
        // down and fades out with the contracting capsule instead of snapping to black on frame 0.
        val keepWhileClosing = !settled && animatingNow && videoHost?.visibility == View.VISIBLE && v(3) > 0.02f
        val active = activeVideo(allowClosingFade = keepWhileClosing)
        if (active == null) {
            videoDesiredActive = false
            liveVideoView?.prepareForHide()
            videoOutlineValid = false
            videoDimView?.alpha = 0f
            videoHost?.alpha = 0f
            // Keep INVISIBLE (not GONE) when a live wallpaper is configured so videoHost retains
            // its full-screen layout and never triggers a relayout on the next open.
            val anyConfigured = islandVideo != null || panelVideo != null
            videoHost?.visibility = if (anyConfigured) View.INVISIBLE else View.GONE
            if (liveVideoView?.videoFile == null) {
                videoState = LivePlaybackState.OFF
                posterFadeAnim?.cancel()
                posterFade = 1f
            }
            return
        }
        videoDesiredActive = true
        val (vf, vStamp) = active
        val host = ensureVideoHost()
        val video = liveVideoView ?: return
        // Full-screen once: only updates if screen dimensions change (portrait <-> landscape),
        // never when switching between pill, expanded card, and notification panel.
        val hostW = geometry.screenW.coerceAtLeast(1)
        val hostH = geometry.screenH.coerceAtLeast(1)
        val lp = host.layoutParams as LayoutParams
        if (lp.width != hostW || lp.height != hostH || lp.leftMargin != 0 || lp.topMargin != 0) {
            videoOutlineValid = false
            videoDimView?.alpha = 0f
            host.alpha = 0f
            lp.width = hostW
            lp.height = hostH
            lp.leftMargin = 0
            lp.topMargin = 0
            videoLastW = hostW
            videoLastH = hostH
            host.layoutParams = lp
        }
        host.translationX = 0f
        host.translationY = 0f
        // Stage as INVISIBLE first so Android completes layout at (hostW, hostH) without ever
        // showing videoHost before layout, liveRect, and rounded outline are all current.
        if (host.visibility == View.GONE) {
            videoOutlineValid = false
            videoDimView?.alpha = 0f
            host.alpha = 0f
            host.visibility = View.INVISIBLE
        }
        // When switching to a different video file, hide immediately until the new source has
        // decoded its first real frame at the exact current crop.
        val switchingSource = video.videoFile?.absolutePath != vf.absolutePath || video.currentVideoStamp() != vStamp
        if (switchingSource) {
            videoDimView?.alpha = 0f
            host.alpha = 0f
            posterFadeAnim?.cancel()
            posterFade = 1f
        }
        video.setVideo(vf, vStamp)
        video.activePlayback = true
        if (videoClipRect.isEmpty && v(0) >= 1f && v(1) >= 1f) {
            updateClip()
        } else {
            updateVideoFrame()
        }
    }

    private fun isVideoHostLayoutReady(): Boolean {
        val host = videoHost ?: return false
        val video = liveVideoView ?: return false
        val lp = host.layoutParams as? LayoutParams ?: return false
        return host.isLaidOut &&
            !host.isLayoutRequested &&
            host.width > 1 && host.height > 1 &&
            host.width == lp.width && host.height == lp.height &&
            video.width == host.width && video.height == host.height
    }

    private fun isVideoHostReady(): Boolean {
        val host = videoHost ?: return false
        val video = liveVideoView ?: return false
        if (host.visibility != View.VISIBLE) return false
        val clipReady = !videoClipRect.isEmpty && videoClipRect.width() >= 2f && videoClipRect.height() >= 2f
        return isVideoHostLayoutReady() && clipReady && videoOutlineValid && video.transformReady && video.firstFrameRendered
    }

    private fun updateVideoFrame() {
        val host = videoHost ?: return
        if (!videoDesiredActive || host.visibility == View.GONE) return
        val a = v(3).coerceIn(0f, 1f)
        val grow = growth()
        host.translationX = 0f
        host.translationY = 0f
        val zoom = 1f + 0.055f * (1f - grow)
        val clipReady = !videoClipRect.isEmpty && videoClipRect.width() >= 2f && videoClipRect.height() >= 2f
        // Continuously adapt the live video crop to the exact animated pill/card+bubble dimensions
        // in lockstep with the shape spring, applying the updated TextureView matrix on this VSync.
        if (clipReady) {
            liveVideoView?.setViewport(videoClipRect.centerX(), videoClipRect.centerY(), videoClipRect.width(), videoClipRect.height(), zoom)
        }
        val layoutReady = isVideoHostLayoutReady()
        if (layoutReady && clipReady) {
            host.invalidateOutline()
            if (host.visibility == View.INVISIBLE && videoOutlineValid) {
                // Layout, videoClipRect, and rounded outline are all current: promote to VISIBLE at
                // alpha 0 so TextureView can decode and render frame 1 at the exact crop.
                videoDimView?.alpha = 0f
                host.alpha = 0f
                host.visibility = View.VISIBLE
            }
        } else {
            videoOutlineValid = false
        }
        // Keep alpha strictly 0 until layout, videoClipRect, outline, crop transform, and first real
        // decoded frame are all ready so zero square frames can ever flash before the island appears.
        if (isVideoHostReady()) {
            val blend = if (ownerCrossfade < 0.99f && backdropOwner == BackdropOwner.ISLAND && ownerCrossfadeFrom == BackdropOwner.PANEL && !isSamePanelAndIslandVideo()) {
                ownerCrossfade
            } else {
                1f
            }
            videoDimView?.alpha = effectiveBackdropDim() * (1f - posterFade) * blend
            host.alpha = (a * grow * blend).coerceIn(0f, 1f)
        } else {
            videoDimView?.alpha = 0f
            host.alpha = 0f
        }
        if (android.util.Log.isLoggable("HaloVideo", android.util.Log.VERBOSE)) {
            android.util.Log.v(
                "HaloVideo",
                "mode=$mode owner=$backdropOwner clip=[${videoClipRect.left.toInt()},${videoClipRect.top.toInt()},${videoClipRect.right.toInt()},${videoClipRect.bottom.toInt()}] " +
                    "vp=(${liveVideoView?.currentViewportSummary()}) outline=[${videoOutlineRect.left},${videoOutlineRect.top},${videoOutlineRect.right},${videoOutlineRect.bottom}] " +
                    "host=${host.width}x${host.height} hostA=${"%.2f".format(host.alpha)} posterA=${"%.2f".format(posterFade)}",
            )
        }
    }

    private var islandShader: BitmapShader? = null
    private var panelShader: BitmapShader? = null
    private val picPaint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)
    private val dimPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val picMatrix = Matrix()
    var geometry: Geometry = Geometry(null, resources.displayMetrics.widthPixels, resources.displayMetrics.heightPixels, dp(24))

    // ---------- state ----------
    var mode = Mode.HIDDEN
        private set
    private var content: Content = Content.None
    private var bubble: Bubble? = null
    /** Retained while the split bubble flows back into the capsule or shrinks on task end (no hard cut). */
    private var drawnBubble: Bubble? = null
    private var bubbleEnding = false
    private var bubbleAbsorbKicked = false
    private var bubbleDetachedKicked = false
    private var bubblePressed = false
    private var hidden = false
    private var expanded = false
    private var panelOpen = false
    private var builtKey: String? = null

    private fun activeBubble(): Bubble? = bubble ?: drawnBubble

    // ---------- springs ----------
    // 0 w, 1 h, 2 radius, 3 alpha, 4 glass, 5 shadow, 6 centre y, 7 bubble alpha, 8 bubble size, 9 edge
    // 10 = the x the pill is centred on (before it is kept on screen).
    // 11 = how much of the music cover shows (0 = your island picture, 1 = the cover).
    // 12 = how far the side bubble has split off the pill (0 inside it, 1 apart), for the droplet neck.
    // 13 = expanded music card backdrop overlay mix (tint + ambient wave, shared spring).
    // 14 = bubble press squish scale (1 = resting, ~0.83 = pressed down, bounces back on release).
    private val springs = Array(15) { i ->
        Spring(if (i == 14) 1f else 0f, if (i in setOf(0, 1, 2, 6, 8, 10)) 0.4f else 0.002f)
    }
    private val morphSpring = Spring(1f, 0.002f)
    private var morphPeak = 1f
    private fun v(i: Int) = springs[i].value
    private fun t(i: Int) = springs[i].target
    private val startW = FloatArray(2)
    private var shadowFrom = 0f
    private var shadowTo = 0f
    private var shadowCur = 0f
    private var glassFrom = 0f
    private var glassTo = 0f
    private var glassCur = 0f
    private var edgeFrom = 0f
    private var edgeTo = 0f
    private var edgeCur = 0f
    private var morphFromIdle = false
    private var morphHasOutgoing = false
    private var contentMorphActive = false
    private var outgoingStartAlpha = 1f
    private val cascadeViews = ArrayList<View>(10)
    // Close-first choreography driven directly inside onFrame(): outgoing content clears
    // first, then the pill snaps back into the camera without decoupled timers or layout churn.
    private var pendingClose = false
    private var closeSnapFired = false
    private var closeFast = false
    private var closeExit = 0f
    private var closeW = 0f
    private var closeH = 0f
    private var closeR = 0f
    private var closeA = 0f
    private var closeCy = 0f
    private var closePrevMode = Mode.IDLE
    private var animating = false
    private var lastFrameNanos = 0L
    private var pendingSpringListener: android.view.ViewTreeObserver.OnPreDrawListener? = null
    private val frameCallback = Choreographer.FrameCallback { onFrame(it) }

    // ---------- drawing ----------
    private val rect = RectF()
    private val cardRect = RectF()
    private var cardR = 0f
    private val cardClipPath = android.graphics.Path()
    private val bubblePath = android.graphics.Path()
    private val combinedClipPath = android.graphics.Path()
    private val combinedRect = RectF()
    private val bubbleShapeRect = RectF()
    private var bubbleVisible = false
    private var bubbleNeckActive = false
    private var bubbleLiveX = 0f
    private var bubbleLiveY = 0f
    private var bubbleLiveRx = 0f
    private var bubbleLiveRy = 0f
    private var bubbleAlphaCur = 0f
    private var bubbleContentAlpha = 0f
    private val shadowCasterRect = RectF()
    private var musicTintEnabled = false
    private var musicTintColor = 0
    private var musicTintShader: LinearGradient? = null
    private val musicTintMatrix = Matrix()
    private val musicTintPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private var musicAmbientEnabled = false
    private val musicWave = AmbientWave(context)
    private val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val edgePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = dpf(1f)
    }
    private val shadowPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val shadowRect = RectF()
    private val glowPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = dpf(1.5f)
    }
    private val bubbleImagePaint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)
    private val bubbleScrimPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val bubbleTrackPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
    }
    private val bubbleRing = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
        strokeWidth = dpf(2.1f)
    }
    private val bubbleBarPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val bubbleDotPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val bubbleBadgeBgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val bubbleBadgeStrokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = dpf(1.4f)
    }
    private val bubbleBadgeTextPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        textAlign = Paint.Align.CENTER
        typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
    }
    private val bubbleRect = RectF()
    private val bubbleArcRect = RectF()
    private val bubbleBarRect = RectF()
    private val bubbleBadgeRect = RectF()
    private val matrix = Matrix()
    private val iconCache = HashMap<Int, Drawable?>()
    private var bubbleShaderFor: Bitmap? = null
    private var bubbleShader: BitmapShader? = null
    private var glowColor = 0
    private var glow = 0f

    // ---------- live content references (cleared before every build) ----------
    private var slot: FrameLayout? = null
    private var revealed = true
    private var wave: WaveformView? = null
    private var artImage: ImageView? = null
    private var musicTitleText: TextView? = null
    private var musicArtistText: TextView? = null
    private var musicTextGroup: View? = null
    private var musicBoundTrackKey = ""
    private var musicSkipDir = 0
    private var musicSkipAt = 0L
    private var miniMusicArt: ImageView? = null
    private var miniMusicTitle: TextView? = null
    private var miniMusicArtist: TextView? = null
    private var miniMusicTextGroup: View? = null
    private var miniMusicTrackKey = ""
    private var playButton: ImageView? = null
    private var progress: ProgressLine? = null
    private var ring: ProgressRing? = null
    private var transferRing: DoneRing? = null
    private var multiRing: MultiRing? = null
    private var multiGlyph: MultiTransferGlyph? = null
    private var compactTransferPct: TextView? = null
    private var compactTransferCount: TextView? = null
    private var compactStatusIcon: StatusIconView? = null
    private var compactRightIcon: StatusIconView? = null
    private var musicBell: MusicBellView? = null
    private val activeStatusIcons = ArrayList<StatusIconView>(4)
    private val activePulseViews = ArrayList<PulseView>(2)
    private val activeEventAnimators = ArrayList<android.animation.Animator>(8)
    private var transferActions: View? = null
    private var percentText: TextView? = null
    private var elapsedText: TextView? = null
    private var remainText: TextView? = null
    private var timerText: TextView? = null
    private var navText: TextView? = null
    private var navSub: TextView? = null
    private var clockText: TextView? = null
    private var batteryText: TextView? = null
    private var siphonThumbImage: ImageView? = null
    private var siphonThumbBound: Bitmap? = null
    private var siphonShimmer: ShimmerBandView? = null
    private var siphonActiveTag: TextView? = null
    private var siphonWifiBtn: TextView? = null
    private var siphonLastSelected = -1
    private var siphonPulseAnim: android.animation.Animator? = null
    private var siphonTextAnim: android.animation.Animator? = null
    private val siphonFormatViews = ArrayList<Triple<View, TextView, TextView?>>()
    private var lastTouch = 0L

    private val ticker = object : Runnable {
        override fun run() {
            updateProgress()
            updateTimer()
            updateClock()
            updateCharge()
            if (mode == Mode.COMPACT && bubble?.kind == BubbleKind.TIMER && bubble?.active == true) invalidate()
            if (mode == Mode.EXPANDED && content is Content.Popup) IslandStore.holdPop(4_000L)
            val idleFor = SystemClock.uptimeMillis() - lastTouch
            if (mode == Mode.PANEL && activeInlineReply == null && idleFor > 15_000L) {
                closePanel()
                return
            }
            if (mode == Mode.EXPANDED && expanded && content !is Content.Siphon && idleFor > 7_000L && progress?.dragging != true) {
                expanded = false
                refresh()
                return
            }
            if (needsTicker()) postDelayed(this, if (lowPower || saver || isRecordingLight()) 1000L else 500L)
        }
    }

    init {
        setWillNotDraw(false)
        clipChildren = false
        clipToPadding = false
    }

    // =====================================================================
    // Public API
    // =====================================================================

    /** The alert has been tapped open (a new alert always arrives as a pill). */
    private var noteOpen = false
    private var seenArrival = -1

    /** An open notification closing: it shrinks back into its pill first; this is what comes after. */
    private var afterPill: Triple<Content, Bubble?, Boolean>? = null
    private val leavePill = Runnable {
        afterPill?.let { (c, b, h) ->
            afterPill = null
            setState(c, b, h)
        }
    }

    fun setState(newContent: Content, newBubble: Bubble?, hide: Boolean) {
        val urgent = hide || newContent is Content.Call || newContent is Content.Alarm
        // Already on the way out through the pill: just remember what comes next
        // (a call or alarm cuts in at once).
        if (afterPill != null) {
            if (!urgent && !(newContent is Content.Note && newContent.note.key != (content as? Content.Note)?.note?.key)) {
                afterPill = Triple(newContent, newBubble, hide)
                return
            }
            removeCallbacks(leavePill)
            afterPill = null
        }
        // An opened notification leaving: card → back to its pill → then away,
        // instead of collapsing straight into the camera. A swipe away still flicks it off.
        val cur = content
        if (cur is Content.Note && mode == Mode.EXPANDED && noteOpen && !urgent && flingVy == 0f && animScale() > 0f &&
            !(newContent is Content.Note && newContent.note.key == cur.note.key)
        ) {
            noteOpen = false
            afterPill = Triple(newContent, newBubble, hide)
            refresh()
            postDelayed(leavePill, 700L)
            return
        }
        if (newContent is Content.Note) {
            if (IslandStore.notifArrival != seenArrival) {
                seenArrival = IslandStore.notifArrival
                noteOpen = false
            }
        } else {
            noteOpen = false
        }
        val wasCall = content is Content.Call
        // The bubble's activity is becoming the main one (you tapped the bubble):
        // remember where the bubble is so the pill grows out of it, and the old
        // main one shrinks into the new bubble.
        val prevB = bubble ?: drawnBubble
        val newKey = keyOf(newContent)
        if (prevB != null && !prevB.small && newKey != null && newKey == prevB.key && v(7) > 0.15f && (mode == Mode.COMPACT || prevMode == Mode.COMPACT)) {
            val sx = if (bubbleVisible) bubbleLiveX else bubbleCenterX(v(0), v(8))
            val sd = max(v(8), dpf(18f))
            swapFrom = floatArrayOf(sx, sd)
        }
        if (!canExpand(newContent)) expanded = false
        if (newContent is Content.Call && !wasCall) expanded = false
        if (expandNext) {
            expandNext = false
            if (canExpand(newContent)) expanded = true
        }
        if (hide) panelOpen = false
        val recLightNow = isRecordingLight()
        val recPauseVideoNow = isLiveVideoPausedByRecording()
        content = newContent
        bubble = newBubble
        hidden = hide
        refresh()
        if (recLightNow != lastRecLight || recPauseVideoNow != lastRecPauseVideo) {
            lastRecLight = recLightNow
            lastRecPauseVideo = recPauseVideoNow
            syncLiveMediaPlayback()
        }
    }

    private var lastRecLight = false
    private var lastRecPauseVideo = false

    fun rebuild() {
        builtKey = null
        refresh()
        updateTouchArea()
        syncLiveMediaPlayback()
    }

    /** Fast live adaptation for settings sliders and visual toggles without tearing down the service state. */
    fun applyVisualTuning(rebuildContent: Boolean) {
        if (rebuildContent) {
            builtKey = null
            refresh()
        } else {
            refresh()
            invalidate()
        }
        updateTouchArea()
        syncLiveMediaPlayback()
    }

    /** Smoothly hands off from the open notification panel directly into the SIPHON island. */
    fun transformPanelToSiphon() {
        panelOpen = false
    }

    fun reattachTouch() {
        updateTouchArea()
        syncLiveMediaPlayback()
    }

    /** A touch landed somewhere else on the screen: retract. */
    fun onOutsideTouch() {
        val cur = content
        when {
            mode == Mode.PANEL && activeInlineReply != null -> closeInlineReply(animate = true)
            cur is Content.Siphon && cur.info.stage != SiphonStage.INSPECTING && cur.info.stage != SiphonStage.SENDING -> host.siphonClose()
            mode == Mode.PANEL -> closePanel()
            cur is Content.Note -> IslandStore.dismissNotif()
            mode == Mode.EXPANDED && expanded && progress?.dragging != true -> {
                expanded = false
                refresh()
            }
        }
    }

    // =====================================================================
    // Geometry (window pixels == screen pixels)
    // =====================================================================

    private fun dp(v: Int): Int = (v * resources.displayMetrics.density + 0.5f).toInt()
    private fun dpf(v: Float): Float = v * resources.displayMetrics.density

    private fun notchCx(): Float = geometry.notch?.exactCenterX() ?: (geometry.screenW / 2f)
    private fun notchW(): Int = geometry.notch?.width() ?: 0
    private fun notchH(): Int = geometry.notch?.height() ?: 0
    private fun anchorY(): Float = when {
        geometry.notch != null -> geometry.notch!!.exactCenterY()
        geometry.isLandscape -> max(geometry.safeTop + dpf(6f) + compactH() / 2f, max(dpf(20f), geometry.statusBarH * 0.65f))
        else -> geometry.statusBarH / 2f
    }

    private fun safeMarginLeft(): Float =
        if (geometry.isLandscape) max(dpf(8f), geometry.safeLeft + dpf(8f)) else dpf(8f)

    private fun safeMarginRight(): Float =
        if (geometry.isLandscape) max(dpf(8f), geometry.safeRight + dpf(8f)) else dpf(8f)

    private fun safeUsableW(): Float =
        (geometry.screenW - safeMarginLeft() - safeMarginRight()).coerceAtLeast(dpf(220f))

    /**
     * True when the camera is near the middle of the top edge, so the pill can
     * wrap around it. A punch-hole in a corner (or far off-centre) can't be
     * wrapped: the pill then sits in the middle and the circle stays on the lens.
     */
    private fun wraps(): Boolean {
        val n = geometry.notch ?: return false
        return kotlin.math.abs(n.exactCenterX() - geometry.screenW / 2f) <= geometry.screenW * 0.12f
    }

    /** Camera width the pill has to make room for (0 when it doesn't wrap the camera). */
    private fun wrapW(): Int = if (wraps()) notchW() else 0

    private fun idleLike(m: Mode) = m == Mode.IDLE || m == Mode.HIDDEN

    /** Where a pill in mode [m] wants its centre, before it is kept on screen. */
    private fun anchorXFor(m: Mode): Float = when {
        idleLike(m) -> if (geometry.isLandscape && geometry.notch == null) {
            (safeMarginLeft() + (geometry.screenW - safeMarginRight())) / 2f
        } else {
            notchCx()
        }
        wraps() -> notchCx() + offsetX
        geometry.isLandscape -> {
            val safeCenter = (safeMarginLeft() + (geometry.screenW - safeMarginRight())) / 2f
            val clampedOff = offsetX.coerceIn(-safeUsableW() * 0.25f, safeUsableW() * 0.25f)
            safeCenter + clampedOff
        }
        else -> geometry.screenW / 2f + offsetX
    }

    private fun bubbleGap(b: Bubble? = activeBubble()): Float =
        if (b?.small == true) dpf(5.5f) else dpf(7f)

    /** Space the round bubble takes to the right of the pill (scaled smoothly on live frames). */
    private fun bubbleExtra(forTarget: Boolean = false): Float {
        if (forTarget) {
            val b = bubble ?: return 0f
            return if (mode == Mode.COMPACT) bubbleGap(b) + bubbleD(b) else 0f
        }
        val b = activeBubble() ?: return 0f
        if (idleLike(mode) || v(7) <= 0.01f) return 0f
        val sp = v(12).coerceIn(0f, 1f)
        if (sp <= 0.01f) return 0f
        return (bubbleGap(b) + max(v(8), 0f)) * sp
    }

    /** Keeps a [w]-wide pill (and its bubble) fully on screen, inside side cutouts and edges. */
    private fun clampCx(anchor: Float, w: Float, forTarget: Boolean = false): Float {
        val mLeft = if (idleLike(mode) && !geometry.isLandscape) 0f else safeMarginLeft()
        val mRight = if (idleLike(mode) && !geometry.isLandscape) 0f else safeMarginRight()
        val extra = bubbleExtra(forTarget)
        val lo = mLeft + w / 2f
        val hi = geometry.screenW - mRight - w / 2f - extra
        return if (lo > hi) (mLeft + geometry.screenW - mRight - extra) / 2f else anchor.coerceIn(lo, hi)
    }

    /** Camera outline preview from Settings → Camera fit. */
    private var previewUntil = 0L
    private fun previewing() = android.os.SystemClock.uptimeMillis() < previewUntil

    fun previewCamera() {
        previewUntil = android.os.SystemClock.uptimeMillis() + 4_000L
        rebuild()
        postDelayed({ rebuild() }, 4_100L)
    }

    private fun idleD(): Float = if (geometry.notch != null) max(min(notchW(), notchH()).toFloat(), dpf(20f)) else dpf(22f)
    private fun compactH(): Float {
        val base = dpf(HaloTheme.COMPACT_H) * sizeScale * capH
        return if (geometry.isLandscape) max(dpf(28f), base * 0.90f) else base
    }
    // As small as it can be (like DroidBubble and iOS): the camera, plus room for one small thing each side.
    private fun baseCompactW(): Float = max(dpf(HaloTheme.COMPACT_MIN_W) * sizeScale * capW, wrapW() + dpf(HaloTheme.COMPACT_CAMERA_ROOM) * capW)
    private fun expandedW(forMode: Mode = mode): Float {
        if (!geometry.isLandscape) {
            return min(min(dpf(HaloTheme.CARD_MAX_W), geometry.screenW - dpf(HaloTheme.CARD_EDGE * 2)) * min(sizeScale, 1.05f) * cardW, geometry.screenW - dpf(12f))
        }
        val usable = safeUsableW()
        val maxCap = if (forMode == Mode.PANEL) dpf(540f) else dpf(408f)
        return min(min(maxCap, usable) * min(sizeScale, 1.05f) * cardW, usable)
    }
    private fun panelMaxH(): Float {
        if (!geometry.isLandscape) return geometry.screenH * 0.62f
        val topPad = max(geometry.safeTop.toFloat(), dpf(6f))
        val botPad = max(geometry.safeBottom.toFloat(), dpf(14f))
        return ((geometry.screenH - topPad - botPad) * 0.88f).coerceAtLeast(dpf(210f))
    }

    private var currentImeBottom = 0

    private fun effectivePanelMaxH(): Float {
        val base = panelMaxH()
        if (currentImeBottom <= 0 || activeInlineReply == null) return base
        val winH = if (height > 0) height else geometry.screenH
        val imeTop = (winH - currentImeBottom).toFloat()
        val panelTop = gapTop() + effectiveOffsetY()
        val avail = (imeTop - dpf(10f) - panelTop).coerceAtLeast(dpf(200f))
        return min(base, avail)
    }

    private fun effectivePanelRoom(): Int {
        if (panelLandscapeCols) return panelRoom
        val cap = (effectivePanelMaxH() - panelChromeH).toInt().coerceAtLeast(dp(120))
        return min(panelRoom, cap)
    }

    /** Single source of truth for whether the overlay window should accept keyboard input focus. */
    private fun wantsInputFocus(): Boolean {
        val siphonInput = mode == Mode.EXPANDED && (content as? Content.Siphon)?.info?.stage == SiphonStage.INPUT
        val inlineActive = mode == Mode.PANEL && activeInlineReply != null && activeInlineReply?.closing != true
        return siphonInput || inlineActive
    }

    private fun syncInputFocus() {
        host.setInputFocus(wantsInputFocus())
    }

    /** Called by HaloService when IME window insets change; moves the panel/card above the keyboard without jumping. */
    fun onImeInsetChanged(imeBottom: Int) {
        val clamped = imeBottom.coerceAtLeast(0)
        if (clamped == currentImeBottom) return
        currentImeBottom = clamped
        if (mode != Mode.PANEL) return
        val st = activeInlineReply ?: return
        if (panelLandscapeCols) {
            updateLandscapePanelHeightForIme()
        } else {
            resizePanelSmooth(deferSlotShrink = clamped == 0)
        }
        if (clamped > 0 && !st.closing) {
            post { scrollInlineReplyIntoView(st) }
        }
    }

    /** Called by HaloService when Android posts an updated notification while the panel is open. */
    fun onNotificationUpdated(key: String) {
        val st = activeInlineReply ?: return
        if (mode != Mode.PANEL || st.closing || st.key != key) return
        refreshInlineReplyMessages(st)
    }
    private fun gapTop(): Float = if (geometry.isLandscape) max(geometry.safeTop + dpf(4f), dpf(6f)) else dpf(6f)

    private fun effectiveOffsetY(): Float =
        if (geometry.isLandscape) offsetY.coerceIn(-dpf(4f), dpf(22f)) else offsetY

    private fun cyFor(m: Mode, h: Float): Float = when (m) {
        Mode.IDLE, Mode.HIDDEN -> anchorY()
        else -> {
            val raw = max(anchorY(), gapTop() + h / 2f) + effectiveOffsetY()
            if (geometry.isLandscape) {
                val minCy = gapTop() + h / 2f
                val maxCy = (geometry.screenH - max(geometry.safeBottom.toFloat(), dpf(10f)) - h / 2f).coerceAtLeast(minCy)
                raw.coerceIn(minCy, maxCy)
            } else {
                raw
            }
        }
    }

    private fun pillRect(w: Float, h: Float, cy: Float, out: RectF, anchor: Float = v(10), forTarget: Boolean = false) {
        val l = clampCx(anchor, w, forTarget) - w / 2f
        out.set(l, cy - h / 2f, l + w, cy + h / 2f)
    }

    /** The bell is a small companion; a second activity gets a full pill-height circle. */
    private fun bubbleD(b: Bubble? = activeBubble()): Float =
        if (b?.small == true) dpf(28f) * sizeScale else compactH()

    private fun bubbleCenterX(pillW: Float, d: Float, anchor: Float = v(10), forTarget: Boolean = false): Float {
        val b = if (forTarget) bubble else activeBubble()
        val raw = clampCx(anchor, pillW, forTarget) + pillW / 2f + bubbleGap(b) + d / 2f
        return min(raw, geometry.screenW - safeMarginRight() - d / 2f)
    }

    // =====================================================================
    // State machine
    // =====================================================================

    private fun canExpand(c: Content) =
        c is Content.Music || c is Content.Call || c is Content.Timer || c is Content.Transfer || c is Content.Nav || c is Content.Rec ||
            c is Content.Otp || c is Content.Live || c is Content.Siphon ||
            (c is Content.Popup && c.pop.kind == "charge")

    private fun needsTicker() =
        screenActive && mode != Mode.HIDDEN && mode != Mode.IDLE &&
            (mode == Mode.EXPANDED || mode == Mode.PANEL || content is Content.Call || content is Content.Timer || content is Content.Rec ||
                (mode == Mode.COMPACT && bubble?.kind == BubbleKind.TIMER && bubble?.active == true))

    private fun desiredMode(): Mode {
        if (hidden) return Mode.HIDDEN
        val c = content
        if (c is Content.Call && c.call.ringing) return Mode.EXPANDED
        // A ringing alarm always opens: Snooze and Stop right there.
        if (c is Content.Alarm) return Mode.EXPANDED
        if (c is Content.Siphon) {
            return if (c.info.stage == SiphonStage.INSPECTING || c.info.stage == SiphonStage.SENDING) {
                Mode.COMPACT
            } else {
                Mode.EXPANDED
            }
        }
        if (panelOpen) return Mode.PANEL
        return when (c) {
            is Content.None -> if (idleEnabled || previewing()) Mode.IDLE else Mode.HIDDEN
            // A new alert arrives as a pill; tap it (or pull it down) for the whole thing.
            is Content.Note -> if (noteOpen) Mode.EXPANDED else Mode.COMPACT
            is Content.Popup -> if ((expanded && c.pop.kind == "charge") || c.pop.kind == "preview_card") Mode.EXPANDED else Mode.COMPACT
            is Content.Torch -> Mode.COMPACT
            is Content.Lock -> Mode.COMPACT
            else -> if (expanded) Mode.EXPANDED else Mode.COMPACT
        }
    }

    private fun contentKey(m: Mode): String {
        // The panel's mini player slides cover & title in place on track skips instead of rebuilding the whole panel.
        if (m == Mode.PANEL) return "panel:" + host.quickStates().joinToString(",") { it.id + it.label } + "|" + openGroups.sorted().joinToString(",") + "|" + if (IslandStore.music != null) "1" else "0"
        return when (val c = content) {
            is Content.None -> "none"
            // Same player app: slide cover and title smoothly in place on next/prev skip.
            is Content.Music -> "m:" + c.info.packageName
            is Content.Popup -> "p:" + c.pop.id
            is Content.Note -> "n:" + c.note.id
            // Locked and unlocked are two looks: switching rebuilds, so the island
            // springs wider for the tick, like a moment of its own.
            is Content.Lock -> "lock:" + c.unlocked
            is Content.Call -> "c:" + c.call.key + ":" + c.call.ringing + ":" + c.call.name + ":" + c.call.connecting
            is Content.Timer -> "t:" + c.timer.key + ":" + (c.timer.anchor == 0L) + ":" + c.timer.actions.size
            // Single vs multi download layout keys: compact state changes morph smoothly in place (zero blank frame).
            is Content.Transfer -> if (c.transfers.size <= 1) {
                val t = c.transfer
                if (m == Mode.COMPACT) "d:1:" + t.key
                else "d:1:" + t.key + ":" + (t.paused && !t.done) + ":" + t.actions.joinToString { it.first }
            } else {
                "d:m:" + c.transfers.joinToString(",") { it.key + ":" + (it.paused && !it.done) }
            }
            is Content.Nav -> "g:" + c.nav.key
            is Content.Otp -> "o:" + c.otp.key + ":" + c.otp.code
            // A new stage rebuilds (so it springs); a new ETA updates in place.
            is Content.Live -> "v:" + c.live.key + ":" + c.live.stage + ":" + c.live.actions.size
            is Content.Torch -> "f:" + c.cameraId
            is Content.Rec -> if (m == Mode.COMPACT && c.rec.countdownUntil == 0L && !c.rec.saving) {
                "r:live:" + c.rec.key
            } else {
                "r:" + c.rec.key + ":" + c.rec.paused + ":" + c.rec.saving + ":" + (c.rec.countdownUntil > 0L)
            }
            is Content.Alarm -> "a:" + c.alarm.key + ":" + c.alarm.label
            is Content.Siphon -> if (m == Mode.COMPACT && (c.info.stage == SiphonStage.INSPECTING || c.info.stage == SiphonStage.SENDING)) {
                "s:c:" + c.info.id
            } else {
                "s:" + c.info.id + ":" + c.info.stage.name + ":" + (c.info.error ?: "")
            }
        }
    }

    private var alarmShake: android.animation.Animator? = null

    private fun clearRefs() {
        liveEta = null
        liveStatus = null
        transferDetail = null
        extraButtons.clear()
        alarmShake?.cancel()
        alarmShake = null
        removeCallbacks(timerTick)
        timerRing = null
        timerBar = null
        timerEnds = null
        timerHund = null
        recPulse?.cancel()
        recPulse = null
        recCount?.cancel()
        recCount = null
        wave = null
        artImage?.animate()?.cancel()
        artImage = null
        musicTitleText = null
        musicArtistText = null
        musicTextGroup?.animate()?.cancel()
        musicTextGroup = null
        musicBoundTrackKey = ""
        miniMusicArt?.animate()?.cancel()
        miniMusicArt = null
        miniMusicTitle = null
        miniMusicArtist = null
        miniMusicTextGroup?.animate()?.cancel()
        miniMusicTextGroup = null
        miniMusicTrackKey = ""
        playButton = null
        progress = null
        ring = null
        transferRing = null
        multiRing = null
        multiGlyph = null
        compactTransferPct = null
        compactTransferCount = null
        jiggling?.cancel()
        jiggling = null
        translationX = 0f
        for (i in 0 until activeEventAnimators.size) activeEventAnimators[i].cancel()
        activeEventAnimators.clear()
        compactStatusIcon = null
        compactRightIcon = null
        musicBell?.setAnimationAllowed(false)
        musicBell?.cancelAndReset()
        musicBell = null
        for (i in 0 until activeStatusIcons.size) {
            activeStatusIcons[i].setAnimationAllowed(false)
            activeStatusIcons[i].cancelAndReset()
        }
        activeStatusIcons.clear()
        for (i in 0 until activePulseViews.size) activePulseViews[i].setAnimationAllowed(false)
        activePulseViews.clear()
        transferActions = null
        transferBar = null
        transferCardRing = null
        multiCardRing = null
        multiCardGlyph = null
        transferHeadline = null
        transferGlyph = null
        transferStatus = null
        transferOpen = null
        multiRows.clear()
        lastMultiDoneCount = 0
        percentText = null
        elapsedText = null
        remainText = null
        timerText = null
        navText = null
        navSub = null
        clockText = null
        batteryText = null
        chargePct = null
        chargeBar = null
        chargeInfo = null
        chargeRing = null
        chargeHow = null
        chargeAnim?.cancel()
        chargeAnim = null
        lockGlyph = null
        unlockCheck = null
        siphonThumbImage = null
        siphonThumbBound = null
        siphonShimmer = null
        siphonActiveTag = null
        siphonWifiBtn = null
        siphonLastSelected = -1
        siphonPulseAnim?.cancel()
        siphonPulseAnim = null
        siphonTextAnim?.cancel()
        siphonTextAnim = null
        siphonFormatViews.clear()
        cancelPanelAnims()
        countText = null
        heroCountText = null
        clearAllBtn = null
        panelEmptyView = null
        panelList = null
        panelScrollView = null
        panelLandscapeSplit = null
        panelLandscapeLeftScroll = null
        panelLandscapeRightCol = null
        panelLandscapeDivider = null
        pendingPanelGroups.clear()
        deferredPanelSlotH = -1
    }

    private fun refresh() {
        val m = desiredMode()
        val key = m.name + "/" + contentKey(m)
        if (key == builtKey) {
            flingVy = 0f
            bindInPlace()
            bubbleOnly()
            return
        }
        val previous = mode
        prevMode = previous
        mode = m
        builtKey = key
        updateBackdropOwnerOnModeChange(previous, m)
        removeCallbacks(ticker)
        glow = 0f
        // Clear BEFORE building: the builders below fill these in for the new content.
        clearRefs()
        // Keyboard input focus is only active during Siphon link entry or an active panel inline reply.
        syncInputFocus()
        // The beat listener only runs while music bars are actually on screen (main pill/card or split bubble).
        val wantsBeat = (content is Content.Music && m != Mode.PANEL && m != Mode.HIDDEN) ||
            (m == Mode.COMPACT && bubble?.kind == BubbleKind.MUSIC && bubble?.active == true)
        if (!wantsBeat || isRecordingLight()) {
            Beat.ensure(context, false)
        } else if (m == Mode.COMPACT && bubble?.kind == BubbleKind.MUSIC && bubble?.active == true && screenActive && !lowPower) {
            Beat.ensure(context, true)
        }

        when (m) {
            Mode.HIDDEN -> {
                swapContent(null, 0, 0, 0f, 0f)
                val d = idleD()
                animateTo(d * 0.6f, d * 0.6f, d * 0.3f, 0f, 0f, 0f, 0f, cyFor(m, d), grow = false)
            }
            Mode.IDLE -> {
                swapContent(null, 0, 0, 0f, 0f)
                val d = idleD()
                // No camera to hide behind (bezel phones): keep the tap zone, draw nothing.
                val a = if (geometry.notch == null && !previewing()) 0f else 1f
                animateTo(d, d, d / 2f, a, 0f, 0f, 0f, cyFor(m, d), grow = false)
            }
            Mode.COMPACT -> {
                val h = compactH()
                val sides = when (val c = content) {
                    is Content.Music -> compactMusic(c.info)
                    is Content.Note -> compactNote(c.note).also { glowColor = c.note.accent; glow = 0.45f }
                    is Content.Popup -> compactPop(c.pop).also { glowColor = if (c.pop.accent == 0) tone(c.pop) else c.pop.accent; glow = 0.7f }
                    is Content.Call -> compactCall(c.call).also { glowColor = Colors.GREEN; glow = 0.55f }
                    is Content.Timer -> compactTimer()
                    is Content.Transfer -> compactTransfer(c.transfers).also {
                        if (c.transfers.size > 1) {
                            glowColor = if (c.transfers.all { it.done }) Colors.GREEN else Colors.INK
                            glow = 0.35f
                        }
                    }
                    is Content.Nav -> compactNav(c.nav)
                    is Content.Otp -> compactOtp(c.otp).also { glowColor = Colors.INK; glow = 0.5f }
                    is Content.Live -> compactLive(c.live)
                    is Content.Torch -> compactTorch().also { glowColor = Colors.INK; glow = 0.5f }
                    is Content.Lock -> compactLock(c)
                    is Content.Rec -> compactRec(c.rec).also { glowColor = Colors.RED; if (c.rec.paused || c.rec.countdownUntil > 0L) glow = 0.2f }
                    is Content.Siphon -> compactSiphon(c.info).also { glowColor = Colors.INK; glow = 0.45f }
                    else -> Sides(null, null)
                }
                val w = compactWidthFor(sides).roundToInt().toFloat()
                val hInt = h.roundToInt()
                val hF = hInt.toFloat()
                val cy = cyFor(m, hF)
                swapContent(sides.build(w), w.toInt(), hInt, hF / 2f, cy)
                animateTo(w, hF, hF / 2f, 1f, glassStrength, 0f, 0f, cy, grow = previous.ordinal < Mode.COMPACT.ordinal || content is Content.Popup)
                if (previous == Mode.EXPANDED || previous == Mode.PANEL || content is Content.Popup) haptic()
                if (content is Content.Note && (content as Content.Note).note.silent.not() && previous != Mode.EXPANDED) haptic()
            }
            Mode.EXPANDED, Mode.PANEL -> {
                val w = expandedW(m).roundToInt().toFloat()
                val top = gapTop() + effectiveOffsetY()
                // Rebuilding the open panel (a group fanned out, a card cleared):
                // swap instantly and keep your place, no fade-out/fade-in blink.
                panelQuiet = previous == Mode.PANEL && m == Mode.PANEL
                if (panelQuiet) {
                    savedPanelY = panelScrollView?.scrollY ?: 0
                    pendingSlide = 1
                }
                val rawView = if (m == Mode.PANEL) {
                    buildPanel(w.toInt(), top)
                } else {
                    when (val c = content) {
                        is Content.Music -> buildExpandedMusic(c.info, w.toInt(), top)
                        is Content.Note -> buildNote(c.note, w.toInt(), top).also { glowColor = Colors.INK; glow = 0.35f }
                        is Content.Call -> buildExpandedCall(c.call, w.toInt(), top).also { glowColor = Colors.INK; glow = 0.6f }
                        is Content.Timer -> buildExpandedTimer(c.timer, w.toInt(), top)
                        is Content.Transfer -> buildExpandedTransfer(c.transfers, w.toInt(), top)
                        is Content.Nav -> buildExpandedNav(c.nav, w.toInt(), top)
                        is Content.Rec -> buildExpandedRec(c.rec, w.toInt(), top).also { glowColor = Colors.RED; glow = 0.4f }
                        is Content.Popup -> if (c.pop.kind == "preview_card") buildPreviewCard(w.toInt(), top) else buildCharge(w.toInt(), top).also { glowColor = Colors.GREEN; glow = 0.6f }
                        is Content.Alarm -> buildAlarm(c.alarm, w.toInt(), top).also { glowColor = Colors.ORANGE; glow = 0.8f }
                        is Content.Otp -> buildOtp(c.otp, w.toInt(), top).also { glowColor = Colors.INK; glow = 0.5f }
                        is Content.Live -> buildLive(c.live, w.toInt(), top)
                        is Content.Siphon -> buildExpandedSiphon(c.info, w.toInt(), top).also { glowColor = Colors.INK; glow = 0.35f }
                        else -> View(context)
                    }
                }
                rawView.measure(
                    MeasureSpec.makeMeasureSpec(w.toInt(), MeasureSpec.EXACTLY),
                    MeasureSpec.makeMeasureSpec(0, MeasureSpec.UNSPECIFIED),
                )
                val maxH = panelMaxH()
                // In landscape on short screens, automatically wrap tall expanded cards in a ScrollView
                // so buttons and content are never cut off and users can scroll cleanly.
                val view: View = if (m == Mode.EXPANDED && geometry.isLandscape && rawView.measuredHeight > maxH.toInt() + dp(4)) {
                    ScrollView(context).apply {
                        isVerticalScrollBarEnabled = false
                        overScrollMode = View.OVER_SCROLL_NEVER
                        isVerticalFadingEdgeEnabled = true
                        setFadingEdgeLength(dp(26))
                        addView(rawView, ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
                    }
                } else {
                    rawView
                }
                val h = min(rawView.measuredHeight.toFloat(), maxH).roundToInt().toFloat()
                val r = min(dpf(if (geometry.isLandscape) 26f else 32f), h / 2f)
                val cy = cyFor(m, h)
                swapContent(view, w.toInt(), h.toInt(), r, cy)
                val cardGrowing = if (previous == Mode.PANEL && m == Mode.EXPANDED) h >= v(1) else true
                animateTo(w, h, r, 1f, glassStrength, if (lowPower) 0f else 1f, 1f, cy, grow = cardGrowing)
                lastTouch = SystemClock.uptimeMillis()
                // A message shown during Do Not Disturb arrives without a tap.
                if ((content as? Content.Note)?.note?.silent != true) haptic()
            }
        }
        Debug.island = "mode ${m.name.lowercase()}"
        syncAllAnimations()
        updateProgress()
        updateTimer()
        updateClock()
        if (needsTicker()) postDelayed(ticker, 500L)
    }

    /** Same activity, same mode: update what changed without redrawing the shape. */
    /**
     * The notification center is open and its notifications changed behind
     * its back (a new message came in, or one was cleared from Android's
     * shade): rebuild it quietly, keeping your place, so it's never stale.
     */
    /** Notifications cleared from the center that Android hasn't removed yet. */
    private val goneKeys = HashSet<String>()

    private fun forget(key: String) {
        goneKeys += key
        host.dismissNotification(key)
    }

    private fun recordMusicSkip(dir: Int) {
        musicSkipDir = dir
        musicSkipAt = SystemClock.uptimeMillis()
    }

    private fun consumeMusicSkipDir(): Int {
        val now = SystemClock.uptimeMillis()
        val dir = if (musicSkipDir != 0 && now - musicSkipAt <= 2_800L) musicSkipDir else 1
        musicSkipDir = 0
        return dir
    }

    private fun bindMusicArt(img: ImageView, art: Bitmap?, accent: Int) {
        if (art != null) {
            img.background = null
            img.clearColorFilter()
            img.scaleType = ImageView.ScaleType.CENTER_CROP
            img.setPadding(0, 0, 0, 0)
            img.setImageBitmap(art)
        } else {
            img.setImageResource(R.drawable.ic_note)
            img.setColorFilter(Color.WHITE)
            img.scaleType = ImageView.ScaleType.CENTER_INSIDE
            val pad = dp(8)
            img.setPadding(pad, pad, pad, pad)
            img.setBackgroundColor(if (accent == 0) Colors.GRAPHITE else accent)
        }
    }

    /** Slides music cover and title cleanly in the skip direction (+1 next, -1 previous), respecting system animation speed. */
    private fun animateMusicSkipSlide(art: ImageView?, textGroup: View?, dir: Int, applySwap: () -> Unit) {
        art?.animate()?.cancel()
        textGroup?.animate()?.cancel()
        if (animScale() <= 0f || lowPower || (art == null && textGroup == null)) {
            applySwap()
            art?.apply { alpha = 1f; translationX = 0f; scaleX = 1f; scaleY = 1f }
            textGroup?.apply { alpha = 1f; translationX = 0f }
            return
        }
        val shift = dpf(if (textGroup != null) 26f else 14f)
        val outDx = -dir * shift
        val inDx = dir * shift
        val outInterp = DecelerateInterpolator(1.6f)
        val inInterp = android.view.animation.OvershootInterpolator(1.35f)
        var swapped = false
        fun finishSlideIn() {
            if (swapped) return
            swapped = true
            applySwap()
            art?.let { a ->
                a.translationX = inDx
                a.alpha = 0.25f
                a.scaleX = 0.90f
                a.scaleY = 0.90f
                a.animate().translationX(0f).alpha(1f).scaleX(1f).scaleY(1f)
                    .setDuration(290L).setInterpolator(inInterp).withLayer().start()
            }
            textGroup?.let { tg ->
                tg.translationX = inDx * 1.15f
                tg.alpha = 0.15f
                tg.animate().translationX(0f).alpha(1f)
                    .setStartDelay(26L).setDuration(300L).setInterpolator(inInterp).withLayer().start()
            }
        }
        if (art != null) {
            art.animate().translationX(outDx).alpha(0.18f).scaleX(0.92f).scaleY(0.92f)
                .setDuration(105L).setInterpolator(outInterp).withLayer()
                .withEndAction { finishSlideIn() }.start()
            textGroup?.animate()?.translationX(outDx * 1.15f)?.alpha(0.12f)
                ?.setDuration(95L)?.setInterpolator(outInterp)?.withLayer()?.start()
        } else {
            textGroup?.animate()?.translationX(outDx)?.alpha(0.12f)
                ?.setDuration(105L)?.setInterpolator(outInterp)?.withLayer()
                ?.withEndAction { finishSlideIn() }?.start()
        }
    }

    private fun bindInPlace() {
        // Play, pause, and track skips animate smoothly in place inside the notification panel too.
        if (mode == Mode.PANEL) {
            IslandStore.music?.let { m ->
                playButton?.setImageResource(if (m.playing) R.drawable.ic_pause else R.drawable.ic_play)
                if (m.trackKey != miniMusicTrackKey && miniMusicTrackKey.isNotEmpty()) {
                    miniMusicTrackKey = m.trackKey
                    val dir = consumeMusicSkipDir()
                    animateMusicSkipSlide(miniMusicArt, miniMusicTextGroup, dir) {
                        miniMusicArt?.let { bindMusicArt(it, m.art, m.accent) }
                        miniMusicTitle?.text = m.title
                        miniMusicArtist?.text = m.artist.ifEmpty { m.appName }
                    }
                } else if (m.art != null) {
                    miniMusicArt?.let { bindMusicArt(it, m.art, m.accent) }
                }
            }
        }
        if (mode == Mode.PANEL) {
            syncPanelInPlace()
        }
        when (val c = content) {
            is Content.Lock -> Unit
            is Content.Music -> {
                val info = c.info
                val trackChanged = info.trackKey != musicBoundTrackKey && musicBoundTrackKey.isNotEmpty()
                if (musicBoundTrackKey.isEmpty()) musicBoundTrackKey = info.trackKey
                wave?.playing = info.playing
                wave?.color = Colors.INK
                Beat.ensure(context, info.playing && !lowPower)
                if (mode == Mode.EXPANDED) {
                    setCover(info)
                    configureMusicBackdrop(info)
                    springs[11].to(coverTarget(), k * 0.22f, 1f)
                    springs[13].to(musicOverlayTarget(), k * 0.35f, 1f)
                    startFrames()
                }
                if (trackChanged) {
                    musicBoundTrackKey = info.trackKey
                    val dir = consumeMusicSkipDir()
                    val accent = musicTint(info)
                    val light = lighten(accent)
                    configureMusicBackdrop(info)
                    progress?.color = light
                    progress?.seed = info.trackKey.hashCode()
                    animateMusicSkipSlide(artImage, musicTextGroup, dir) {
                        artImage?.let { bindMusicArt(it, info.art, info.accent) }
                        musicTitleText?.let {
                            it.text = info.title
                            it.isSelected = true
                        }
                        musicArtistText?.text = info.artist
                    }
                } else if (info.art != null) {
                    artImage?.let { bindMusicArt(it, info.art, info.accent) }
                }
                // Right after a tap the player may still report the old state: keep what you pressed.
                val shownPlaying = if (android.os.SystemClock.uptimeMillis() < optimisticUntil && info.playing != optimisticPlaying) optimisticPlaying else info.playing.also { optimisticUntil = 0L }
                playButton?.setImageResource(if (shownPlaying) R.drawable.ic_pause else R.drawable.ic_play)
                musicBell?.setNotifCount(IslandStore.notifCount, animate = true)
                musicWave.playing = info.playing && screenActive && !lowPower && mode == Mode.EXPANDED
                progress?.playing = info.playing
                invalidate()
                // The app's extra buttons change their look (liked, shuffle on): follow them.
                syncExtras()
                updateProgress()
            }
            is Content.Transfer -> {
                val list = c.transfers
                if (list.size <= 1) {
                    val t = c.transfer
                    val p = t.progress
                    if (t.done) {
                        finishTransferMorph()
                    } else {
                        val dispType = EventRegistry.transferDisplayType(t.eventType, t.paused, false)
                        val spec = EventRegistry.specFor(dispType)
                        compactStatusIcon?.morphTo(spec.icon, spec.color, spec.label)
                        val deleting = t.eventType == HaloEventType.GALLERY_DELETE
                        val ringCol = if (t.paused) Colors.SILVER else if (deleting) Colors.RED else Colors.INK
                        transferRing?.color = ringCol
                        transferCardRing?.color = ringCol
                        compactTransferPct?.setTextColor(if (t.paused) Colors.SILVER else Color.WHITE)
                        transferStatus?.let { st ->
                            val lbl = if (dispType == HaloEventType.UNKNOWN) "Working" else spec.label
                            if (st.text != lbl) {
                                st.text = lbl
                                st.setTextColor(when (dispType) {
                                    HaloEventType.PAUSED -> Colors.ORANGE
                                    HaloEventType.GALLERY_DELETE -> Colors.RED
                                    else -> white70
                                })
                            }
                        }
                        transferRing?.progress = p
                        transferCardRing?.progress = p
                        transferBar?.active = !t.paused && !t.done
                        transferBar?.fraction = p
                        val pctStr = pctText(t)
                        percentText?.text = pctStr
                        if (p >= 0f) {
                            compactRightIcon?.visibility = View.GONE
                            compactTransferPct?.visibility = View.VISIBLE
                            compactTransferPct?.text = pctStr
                        } else {
                            compactTransferPct?.visibility = View.GONE
                            compactRightIcon?.visibility = View.VISIBLE
                        }
                        transferDetail?.text = t.detail
                        multiGlyph?.let { g ->
                            g.paused = t.paused
                            g.done = false
                            g.activeCount = 1
                        }
                        multiCardGlyph?.let { g ->
                            g.paused = t.paused
                            g.done = false
                            g.activeCount = 1
                        }
                    }
                } else {
                    val agg = IslandStore.transferAggregateProgress(list)
                    val doneCount = list.count { it.done }
                    val activeCount = list.count { !it.done && !it.paused }
                    val allDone = doneCount == list.size
                    val segN = min(list.size, 4)
                    val segs = FloatArray(segN) { list[it].progress }
                    val segDone = BooleanArray(segN) { list[it].done }

                    if (doneCount > lastMultiDoneCount && !allDone) {
                        lastMultiDoneCount = doneCount
                        multiRing?.pulseFileDone()
                        multiCardRing?.pulseFileDone()
                        glowColor = Colors.GREEN
                        glow = 0.6f
                        if (springs[0].atRest && springs[1].atRest && animScale() > 0f) {
                            springs[0].kick(v(0) * 0.75f)
                            springs[1].kick(-v(1) * 0.55f)
                            startFrames()
                        }
                        if (hapticsEnabled) performHapticFeedback(HapticFeedbackConstants.CONFIRM)
                    } else if (doneCount < lastMultiDoneCount) {
                        lastMultiDoneCount = doneCount
                    }

                    multiRing?.let { r ->
                        r.progress = agg
                        r.segments = segs
                        r.segmentDone = segDone
                    }
                    multiCardRing?.let { r ->
                        r.progress = agg
                        r.segments = segs
                        r.segmentDone = segDone
                    }
                    multiGlyph?.let { g ->
                        g.activeCount = activeCount.coerceAtLeast(1)
                        g.paused = activeCount == 0 && !allDone
                        g.done = allDone
                    }
                    multiCardGlyph?.let { g ->
                        g.activeCount = activeCount.coerceAtLeast(1)
                        g.paused = activeCount == 0 && !allDone
                        g.done = allDone
                    }
                    transferBar?.fraction = agg
                    val aggText = aggPctText(agg)
                    if (!allDone) {
                        percentText?.text = aggText
                        compactTransferPct?.text = aggText
                        compactTransferCount?.text = compactMultiCountText(list.size, doneCount)
                        transferStatus?.text = multiStatusText(list.size, activeCount, doneCount)
                        transferHeadline?.text = multiHeadlineText(list.size, activeCount, doneCount)
                        transferDetail?.text = multiSummaryDetail(list)
                    }

                    // Update every per-file row smoothly in place.
                    for (item in list) {
                        val ref = multiRows[item.key] ?: continue
                        if (item.done && !ref.finished) {
                            ref.finished = true
                            ref.ring.complete(true)
                            ref.bar.complete()
                            ref.pct.text = "Done"
                            ref.pct.setTextColor(Colors.GREEN)
                            ref.detail.text = "Saved"
                            ref.detail.setTextColor(Colors.GREEN)
                        } else if (!item.done) {
                            ref.ring.progress = item.progress
                            ref.bar.active = !item.paused
                            ref.bar.fraction = item.progress
                            ref.pct.text = pctText(item)
                            ref.detail.text = multiRowDetail(item)
                        }
                    }

                    if (allDone) {
                        finishTransferMorph()
                    }
                }
            }
            is Content.Live -> {
                liveEta?.text = etaText(c.live)
                liveStatus?.text = c.live.status
            }
            is Content.Nav -> {
                navText?.text = c.nav.primary
                navSub?.text = c.nav.secondary
            }
            is Content.Rec -> {
                val r = c.rec
                if (mode == Mode.COMPACT && r.countdownUntil == 0L && !r.saving) {
                    val type = if (r.paused) HaloEventType.RECORDING_PAUSED else HaloEventType.RECORDING
                    val spec = EventRegistry.specFor(type)
                    compactStatusIcon?.morphTo(spec.icon, spec.color, spec.label)
                    timerText?.setTextColor(if (r.paused) Colors.SILVER else Color.WHITE)
                    recPulse?.cancel()
                    recPulse = null
                    glow = if (r.paused) 0.2f else 0.44f
                    syncLiveMediaPlayback()
                    invalidate()
                }
            }
            is Content.Siphon -> {
                val info = c.info
                if (mode == Mode.COMPACT) {
                    val sending = info.stage == SiphonStage.SENDING
                    val type = if (sending) HaloEventType.SIPHON_SEND else HaloEventType.SIPHON_SCAN
                    val spec = EventRegistry.specFor(type)
                    compactStatusIcon?.morphTo(spec.icon, spec.color, spec.label)
                    if (sending) {
                        compactRightIcon?.morphTo(StatusIconKind.DONE, Colors.GREEN, "Sending")
                    } else {
                        compactRightIcon?.morphTo(StatusIconKind.PREPARING, Colors.INK, "Scanning link")
                    }
                }
                val bmp = info.thumb
                if (bmp != null && bmp !== siphonThumbBound) {
                    siphonThumbBound = bmp
                    siphonShimmer?.let { sh ->
                        sh.active = false
                        sh.animate().alpha(0f).setDuration(200L).withEndAction { sh.visibility = View.GONE }.start()
                    }
                    siphonThumbImage?.let { img ->
                        img.background = null
                        img.clearColorFilter()
                        img.scaleType = ImageView.ScaleType.CENTER_CROP
                        img.setPadding(0, 0, 0, 0)
                        img.setImageBitmap(bmp)
                        if (animScale() > 0f) {
                            img.alpha = 0f
                            img.scaleX = 1.05f
                            img.scaleY = 1.05f
                            img.animate().alpha(1f).scaleX(1f).scaleY(1f).setDuration(300L)
                                .setInterpolator(DecelerateInterpolator(1.8f)).start()
                        }
                    }
                }
                siphonActiveTag?.let { tag ->
                    if (info.activeCount > 0) {
                        tag.text = "${info.activeCount} active"
                        if (tag.visibility != View.VISIBLE) {
                            tag.visibility = View.VISIBLE
                            if (animScale() > 0f) {
                                tag.alpha = 0f
                                tag.scaleX = 0.85f
                                tag.scaleY = 0.85f
                                tag.animate().alpha(1f).scaleX(1f).scaleY(1f).setDuration(240L)
                                    .setInterpolator(android.view.animation.OvershootInterpolator(2f)).start()
                            }
                        }
                    }
                }
                if (info.selectedIndex != siphonLastSelected) {
                    siphonLastSelected = info.selectedIndex
                    siphonFormatViews.forEachIndexed { idx, (row, titleView, sizeView) ->
                        val picked = idx == info.selectedIndex
                        row.background = HaloButtons.background(if (picked) BtnStyle.MAIN else BtnStyle.CLEAR, dpf(16f))
                        titleView.setTextColor(if (picked) Color.BLACK else Color.WHITE)
                        sizeView?.setTextColor(if (picked) Color.argb(175, 0, 0, 0) else white70)
                        if (picked && animScale() > 0f) {
                            row.scaleX = 0.94f
                            row.scaleY = 0.94f
                            row.animate().scaleX(1f).scaleY(1f).setDuration(300L)
                                .setInterpolator(android.view.animation.OvershootInterpolator(2.6f)).start()
                        }
                    }
                    val chosen = info.result?.formats?.getOrNull(info.selectedIndex)
                    if (chosen != null) {
                        siphonWifiBtn?.text = siphonDownloadLabel(chosen)
                    }
                }
            }
            else -> {}
        }
    }

    private data class PanelRowMeta(val kind: String, val pkg: String, val key: String)

    private class PanelDismissAnim(
        val list: LinearLayout,
        val removing: List<View>,
        val below: List<View>,
        val shiftPx: Float,
        val shiftSpring: Spring,
        val flyView: View?,
        val flyFromX: Float,
        val flyToX: Float,
        val flyFromAlpha: Float,
        val flySpring: Spring,
        val fadeExtra: List<View>,
    )

    private var panelQuiet = false
    private var panelList: LinearLayout? = null
    private var panelGroups: LinkedHashMap<String, MutableList<PanelItem>> = LinkedHashMap()
    /** Groups queued for lazy inflation as the user scrolls (prevents stalls with 30+ notifications). */
    private val pendingPanelGroups = ArrayDeque<Pair<String, MutableList<PanelItem>>>()
    /** Active shared-spring card dismissals (zero per-frame layout passes). */
    private val activePanelDismisses = ArrayList<PanelDismissAnim>(4)
    private val dismissingPanelViews = HashSet<View>()
    private val panelShiftAccum = HashMap<View, Float>(24)
    /** Cards still sliding away after a fold; cleared if you tap again before they finish. */
    private val ghosts = ArrayList<View>()
    private var panelChromeH = 0
    private var panelRoom = 0
    private var deferredPanelSlotH = -1
    private var heroCountText: TextView? = null
    private var clearAllBtn: TextView? = null
    private var panelEmptyView: View? = null
    private var clearAllRunnable: Runnable? = null

    private fun rowMeta(v: View): PanelRowMeta? = v.tag as? PanelRowMeta

    private fun cancelPanelAnims() {
        finalizeInlineReplyNow(restoreReplyBarFade = false, resizeAfter = false)
        clearAllRunnable?.let { removeCallbacks(it) }
        clearAllRunnable = null
        for (a in activePanelDismisses) {
            for (v in a.below) v.translationY = 0f
            for (v in a.removing) {
                v.translationX = 0f
                v.translationY = 0f
                v.alpha = 1f
            }
        }
        activePanelDismisses.clear()
        dismissingPanelViews.clear()
        panelShiftAccum.clear()
        val list = panelList
        for (g in ghosts) {
            g.animate().cancel()
            list?.overlay?.remove(g)
        }
        ghosts.clear()
    }

    /** The views for one app's notifications: a stack, or a header and every card. */
    private fun groupViews(pkg: String, group: List<PanelItem>, open: Boolean): List<View> {
        if (group.size == 1) {
            val item = group[0]
            return listOf(panelCard(item, pkg).apply { tag = PanelRowMeta("g", pkg, item.key) })
        }
        if (!open) return listOf(stackedCard(pkg, group).apply { tag = PanelRowMeta("pile", pkg, "pile:$pkg") })
        val out = ArrayList<View>(group.size + 1)
        out += groupHeader(pkg, group).apply { tag = PanelRowMeta("gh", pkg, "gh:$pkg") }
        group.forEachIndexed { i, item ->
            out += panelCard(item, pkg).also { v ->
                (v.layoutParams as LinearLayout.LayoutParams).topMargin = dp(if (i == 0) 6 else 5)
                v.tag = PanelRowMeta("gc", pkg, item.key)
            }
        }
        return out
    }

    private fun groupMembers(list: ViewGroup, pkg: String): List<View> {
        val out = ArrayList<View>()
        for (i in 0 until list.childCount) {
            val v = list.getChildAt(i)
            if (v !in dismissingPanelViews && rowMeta(v)?.pkg == pkg) out += v
        }
        return out
    }

    private fun viewSpanHeight(v: View): Int {
        val mlp = v.layoutParams as? ViewGroup.MarginLayoutParams
        val h = if (v.height > 0) v.height else v.measuredHeight
        return (h + (mlp?.topMargin ?: 0) + (mlp?.bottomMargin ?: 0)).coerceAtLeast(0)
    }

    /**
     * Fan a stack out, or fold it back, right where it is (no rebuild, zero shake).
     */
    private fun toggleGroup(pkg: String, open: Boolean) {
        val list = panelList ?: return
        val group = panelGroups[pkg] ?: return
        if (clearing) return
        if (activeInlineReply != null) finalizeInlineReplyNow(restoreReplyBarFade = false, resizeAfter = false)
        if (activePanelDismisses.isNotEmpty()) commitAllPanelDismissesNow()
        for (g in ghosts) {
            g.animate().cancel()
            list.overlay.remove(g)
        }
        ghosts.clear()
        val old = groupMembers(list, pkg)
        if (old.isEmpty()) return
        val idx = list.indexOfChild(old.first())
        haptic()
        for (i in 0 until list.childCount) list.getChildAt(i).animate().cancel()
        val before = HashMap<View, Int>(list.childCount)
        for (i in 0 until list.childCount) list.getChildAt(i).let { before[it] = it.top }
        val firstCard = old.firstOrNull { rowMeta(it)?.kind != "gh" } ?: old.first()
        val frontTop = firstCard.top
        if (open) openGroups.add(pkg) else openGroups.remove(pkg)
        for (v in old) {
            v.translationX = 0f
            v.translationY = 0f
            list.removeView(v)
        }
        val fresh = groupViews(pkg, group, open && group.size > 1)
        fresh.forEachIndexed { i, v -> list.addView(v, idx + i) }
        val step = dpf(7f)
        val sc = animScale()
        val doAnim = sc > 0f && !lowPower && screenActive
        if (!open && doAnim) {
            var kIdx = 0
            for (v in old) {
                if (v === firstCard) continue
                val header = rowMeta(v)?.kind == "gh"
                list.overlay.add(v)
                ghosts += v
                val anim = if (header) {
                    v.animate().alpha(0f).translationY(-dpf(6f)).setDuration((150L * sc).toLong().coerceAtLeast(60L))
                } else {
                    kIdx++
                    v.animate().translationY((frontTop - v.top).toFloat() + step * min(kIdx, 2))
                        .alpha(0f)
                        .setStartDelay((((kIdx - 1) * 20L) * sc).toLong().coerceAtMost(100L))
                        .setDuration((260L * sc).toLong().coerceAtLeast(80L))
                        .setInterpolator(android.view.animation.PathInterpolator(0.3f, 0f, 0.2f, 1f))
                }
                anim.withEndAction {
                    list.overlay.remove(v)
                    ghosts.remove(v)
                }.start()
            }
        }
        builtKey = mode.name + "/" + contentKey(mode)
        if (doAnim) {
            list.viewTreeObserver.addOnPreDrawListener(object : android.view.ViewTreeObserver.OnPreDrawListener {
                override fun onPreDraw(): Boolean {
                    list.viewTreeObserver.removeOnPreDrawListener(this)
                    val glide = android.view.animation.PathInterpolator(0.2f, 0.9f, 0.25f, 1f)
                    val bouncy = android.view.animation.OvershootInterpolator(1.1f)
                    val dur = ((if (open) 380L else 340L) * sc).toLong().coerceAtLeast(90L)
                    for (i in 0 until list.childCount) {
                        val v = list.getChildAt(i)
                        if (v in fresh) continue
                        val was = before[v] ?: continue
                        val dy = (was - v.top).toFloat()
                        if (abs(dy) < 1f) continue
                        v.translationY = dy
                        v.animate().translationY(0f).setStartDelay(0L).setDuration(dur).setInterpolator(glide).start()
                    }
                    var kIdx = 0
                    for (v in fresh) {
                        if (rowMeta(v)?.kind == "gh") {
                            v.alpha = 0f
                            v.translationY = dpf(6f)
                            v.animate().alpha(1f).translationY(0f).setDuration((220L * sc).toLong().coerceAtLeast(70L)).setInterpolator(glide).start()
                            continue
                        }
                        v.translationY = (frontTop - v.top).toFloat() + if (open) step * min(kIdx, 2) else 0f
                        if (open && kIdx > 0) v.alpha = if (kIdx <= 2) 0.85f else 0f
                        v.animate().translationY(0f).alpha(1f)
                            .setStartDelay(if (open) (kIdx * 28L * sc).toLong() else 0L)
                            .setDuration(((if (open) 420L else 340L) * sc).toLong().coerceAtLeast(90L))
                            .setInterpolator(if (open) bouncy else glide).start()
                        kIdx++
                    }
                    return true
                }
            })
        }
        resizePanelSmooth()
    }

    /**
     * Dismisses one notification card without per-frame layout or full-list rebuild:
     * flies the card sideways with zero rotation, slides cards below up on the shared spring,
     * removes the view once at settle while resetting translations in the same frame.
     */
    private fun dismissItemAnimated(pkg: String, item: PanelItem, cardView: View, dir: Float, flingVx: Float) {
        val list = panelList ?: return
        if (clearing || cardView in dismissingPanelViews) return
        forget(item.key)
        val g = panelGroups[pkg]
        g?.removeAll { it.key == item.key }
        val extraRemoving = ArrayList<View>(1)
        if (g == null || g.isEmpty()) {
            panelGroups.remove(pkg)
            openGroups.remove(pkg)
            for (v in groupMembers(list, pkg)) {
                if (v !== cardView) extraRemoving += v
            }
        } else if (pkg in openGroups && g.size == 1) {
            openGroups.remove(pkg)
            for (v in groupMembers(list, pkg)) {
                val m = rowMeta(v) ?: continue
                if (m.kind == "gh") {
                    extraRemoving += v
                } else if (v !== cardView && m.kind == "gc") {
                    v.tag = PanelRowMeta("g", pkg, m.key)
                }
            }
        } else if (pkg in openGroups) {
            for (v in groupMembers(list, pkg)) {
                if (rowMeta(v)?.kind == "gh") {
                    v.findViewWithTag<TextView>("gh_count")?.text = g.size.toString()
                }
            }
        }
        launchPanelDismiss(list, cardView, extraRemoving, dir, flingVx)
    }

    /** Swipes an entire collapsed stack away on the shared spring without per-frame layout. */
    private fun dismissGroupAnimated(pkg: String, pileView: View, dir: Float, flingVx: Float) {
        val list = panelList ?: return
        if (clearing || pileView in dismissingPanelViews) return
        val g = panelGroups.remove(pkg) ?: return
        openGroups.remove(pkg)
        for (item in g) forget(item.key)
        launchPanelDismiss(list, pileView, emptyList(), dir, flingVx)
    }

    private fun launchPanelDismiss(list: LinearLayout, primary: View, extraHeaders: List<View>, dir: Float, flingVx: Float) {
        val primaryIdx = list.indexOfChild(primary)
        if (primaryIdx < 0) return

        val allRemoving = ArrayList<View>(1 + extraHeaders.size)
        allRemoving += primary
        for (eh in extraHeaders) {
            if (list.indexOfChild(eh) >= 0 && eh !in dismissingPanelViews) {
                allRemoving += eh
            }
        }
        for (v in allRemoving) {
            dismissingPanelViews += v
            v.isEnabled = false
            v.animate().cancel()
        }

        updatePanelHeaderInPlace()
        builtKey = mode.name + "/" + contentKey(mode)

        val sc = animScale()
        val canAnim = sc > 0f && !lowPower && screenActive && isAttachedToWindow
        if (!canAnim) {
            val scroll = panelScrollView
            val oldY = scroll?.scrollY ?: 0
            for (v in allRemoving) {
                list.removeView(v)
                dismissingPanelViews.remove(v)
            }
            preservePanelScroll(scroll, oldY)
            afterPanelDismissesSettled()
            return
        }

        // Compute remaining visual list height without forcing a layout pass mid-animation.
        var curVisH = list.paddingTop + list.paddingBottom
        for (i in 0 until list.childCount) {
            val ch = list.getChildAt(i)
            if (ch !in dismissingPanelViews) curVisH += viewSpanHeight(ch)
        }
        if (pendingPanelGroups.isEmpty()) {
            val projectedH = if (panelGroups.isEmpty()) max(curVisH, dp(136)) else curVisH
            resizePanelSmooth(targetListHeightPx = projectedH, deferSlotShrink = true)
        }

        val w = primary.width.coerceAtLeast(dp(200)).toFloat()
        val flyFromX = primary.translationX
        val flyToX = dir * w * 1.18f
        val flyFromA = primary.alpha.coerceIn(0f, 1f)
        val baseK = HaloTheme.STIFF * motionSpeed / (sc * sc)

        val separateHeaders = extraHeaders.filter { eh ->
            val idx = list.indexOfChild(eh)
            idx >= 0 && idx != primaryIdx - 1
        }
        val adjacentHeaders = extraHeaders.filter { eh ->
            val idx = list.indexOfChild(eh)
            idx == primaryIdx - 1
        }

        for (eh in separateHeaders) {
            val ehIdx = list.indexOfChild(eh)
            val ehSpan = viewSpanHeight(eh).toFloat()
            val belowEh = ArrayList<View>()
            for (i in ehIdx + 1 until list.childCount) {
                val c = list.getChildAt(i)
                if (c !in allRemoving) belowEh += c
            }
            val sSpr = Spring(0f, 0.4f).apply { to(-ehSpan, baseK * 0.92f, 0.84f) }
            val fSpr = Spring(0f, 0.004f).apply { to(1f, baseK * 1.5f, 0.94f) }
            activePanelDismisses += PanelDismissAnim(
                list = list,
                removing = listOf(eh),
                below = belowEh,
                shiftPx = ehSpan,
                shiftSpring = sSpr,
                flyView = null,
                flyFromX = 0f,
                flyToX = 0f,
                flyFromAlpha = 1f,
                flySpring = fSpr,
                fadeExtra = listOf(eh),
            )
        }

        val mainRemoving = ArrayList<View>(1 + adjacentHeaders.size).apply {
            addAll(adjacentHeaders)
            add(primary)
        }
        val mainSpan = mainRemoving.sumOf { viewSpanHeight(it) }.toFloat()
        val belowMain = ArrayList<View>()
        for (i in primaryIdx + 1 until list.childCount) {
            val c = list.getChildAt(i)
            if (c !in allRemoving) belowMain += c
        }
        val shiftZeta = (0.78f + motionBounce * 0.35f).coerceIn(0.66f, 0.92f)
        val shiftSpring = Spring(0f, 0.4f).apply { to(-mainSpan, baseK * 0.92f, shiftZeta) }
        val flySpring = Spring(0f, 0.004f).apply {
            val normV = (flingVx / w).coerceIn(0f, 14f)
            if (normV > 0.5f) kick(normV)
            to(1f, baseK * 1.55f, 0.94f)
        }
        activePanelDismisses += PanelDismissAnim(
            list = list,
            removing = mainRemoving,
            below = belowMain,
            shiftPx = mainSpan,
            shiftSpring = shiftSpring,
            flyView = primary,
            flyFromX = flyFromX,
            flyToX = flyToX,
            flyFromAlpha = flyFromA,
            flySpring = flySpring,
            fadeExtra = adjacentHeaders,
        )
        startFrames()
    }

    /** Steps all active panel card dismissals inside the shared Choreographer frame loop. */
    private fun stepPanelDismisses(dt: Float): Boolean {
        if (activePanelDismisses.isEmpty()) return false
        panelShiftAccum.clear()
        var anyMoving = false
        var anyFinished = false
        for (i in 0 until activePanelDismisses.size) {
            val a = activePanelDismisses[i]
            val fMov = a.flySpring.step(dt)
            val sMov = a.shiftSpring.step(dt)
            val p = a.flySpring.value.coerceIn(0f, 1f)
            a.flyView?.let { fv ->
                fv.translationX = a.flyFromX + (a.flyToX - a.flyFromX) * p
                fv.alpha = (a.flyFromAlpha * (1f - p)).coerceIn(0f, 1f)
                fv.rotation = 0f
            }
            for (j in 0 until a.fadeExtra.size) {
                a.fadeExtra[j].alpha = (1f - p).coerceIn(0f, 1f)
            }
            val dy = a.shiftSpring.value
            for (j in 0 until a.below.size) {
                val b = a.below[j]
                if (b.parent === a.list) {
                    panelShiftAccum[b] = (panelShiftAccum[b] ?: 0f) + dy
                }
            }
            if (fMov || sMov) anyMoving = true else anyFinished = true
        }
        for ((v, ty) in panelShiftAccum) {
            v.translationY = ty
        }
        if (anyFinished) {
            commitFinishedPanelDismisses()
        }
        return anyMoving || activePanelDismisses.isNotEmpty()
    }

    /** Removes all finished dismissal views ONCE and resets translations in the exact same frame. */
    private fun commitFinishedPanelDismisses() {
        val list = panelList ?: run {
            activePanelDismisses.clear()
            dismissingPanelViews.clear()
            return
        }
        val scroll = panelScrollView
        val oldScrollY = scroll?.scrollY ?: 0
        val finished = ArrayList<PanelDismissAnim>(2)
        val it = activePanelDismisses.iterator()
        while (it.hasNext()) {
            val a = it.next()
            if (a.flySpring.atRest && a.shiftSpring.atRest) {
                finished += a
                it.remove()
            }
        }
        if (finished.isEmpty()) return

        panelShiftAccum.clear()
        for (a in activePanelDismisses) {
            val dy = a.shiftSpring.value
            for (b in a.below) {
                if (b.parent === list) panelShiftAccum[b] = (panelShiftAccum[b] ?: 0f) + dy
            }
        }
        for (a in finished) {
            for (v in a.removing) {
                list.removeView(v)
                dismissingPanelViews.remove(v)
            }
            for (b in a.below) {
                if (b.parent === list) {
                    b.translationY = panelShiftAccum[b] ?: 0f
                }
            }
        }
        preservePanelScroll(scroll, oldScrollY)
        if (activePanelDismisses.isEmpty()) {
            afterPanelDismissesSettled()
        }
    }

    private fun commitAllPanelDismissesNow() {
        for (a in activePanelDismisses) {
            a.flySpring.snap(1f)
            a.shiftSpring.snap(-a.shiftPx)
        }
        commitFinishedPanelDismisses()
    }

    private fun preservePanelScroll(scroll: ScrollView?, oldY: Int) {
        if (scroll == null || oldY <= 0) return
        val list = panelList ?: return
        scroll.post {
            if (panelScrollView !== scroll) return@post
            val maxY = (list.height - scroll.height).coerceAtLeast(0)
            val clamped = oldY.coerceIn(0, maxY)
            if (scroll.scrollY != clamped) scroll.scrollTo(0, clamped)
        }
    }

    private fun afterPanelDismissesSettled() {
        val list = panelList ?: return
        val scroll = panelScrollView
        if (pendingPanelGroups.isNotEmpty()) {
            maybeLoadMorePanelGroups(scroll?.scrollY ?: 0, forceFill = true)
        }
        if (panelGroups.isEmpty() && pendingPanelGroups.isEmpty()) {
            showPanelEmptyInPlace(list)
        } else {
            applyDeferredPanelSlotHeight()
            resizePanelSmooth()
        }
        syncPanelInPlace()
    }

    private fun showPanelEmptyInPlace(list: LinearLayout) {
        if (panelEmptyView != null && panelEmptyView?.parent === list) {
            resizePanelSmooth()
            return
        }
        val empty = panelEmptyState(compact = panelLandscapeCols).apply {
            tag = PanelRowMeta("empty", "", "empty")
        }
        val lp = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
            topMargin = dp(10)
        }
        list.addView(empty, lp)
        panelEmptyView = empty
        val sc = animScale()
        if (sc > 0f && !lowPower && screenActive) {
            empty.alpha = 0f
            empty.translationY = dpf(10f)
            empty.animate().alpha(1f).translationY(0f)
                .setDuration((240L * sc).toLong().coerceAtLeast(80L))
                .setInterpolator(DecelerateInterpolator(1.6f)).start()
        }
        applyDeferredPanelSlotHeight()
        resizePanelSmooth()
    }

    /** The number next to "Notifications". */
    private var countText: TextView? = null

    private fun updatePanelHeaderInPlace() {
        val n = panelGroups.values.sumOf { it.size }
        countText?.let { ct ->
            ct.text = n.toString()
            ct.visibility = if (n > 0) View.VISIBLE else View.GONE
        }
        heroCountText?.text = if (panelLandscapeCols) {
            when (n) {
                0 -> "Caught up"
                1 -> "1 alert"
                else -> "$n alerts"
            }
        } else {
            when (n) {
                0 -> "Nothing new"
                1 -> "1 notification"
                else -> "$n notifications"
            }
        }
        clearAllBtn?.let { btn ->
            val wantShow = n > 1 && !clearing
            val isShownNow = btn.visibility == View.VISIBLE && btn.alpha > 0.5f
            if (wantShow && !isShownNow) {
                btn.animate().cancel()
                btn.visibility = View.VISIBLE
                btn.isEnabled = true
                val sc = animScale()
                if (sc > 0f && !lowPower && screenActive) {
                    btn.alpha = 0f
                    btn.animate().alpha(1f).setDuration((180L * sc).toLong().coerceAtLeast(60L)).start()
                } else {
                    btn.alpha = 1f
                }
            } else if (!wantShow && btn.visibility == View.VISIBLE) {
                btn.animate().cancel()
                btn.isEnabled = false
                val sc = animScale()
                if (sc > 0f && !lowPower && screenActive) {
                    btn.animate().alpha(0f).setDuration((140L * sc).toLong().coerceAtLeast(50L)).withEndAction {
                        if (panelGroups.values.sumOf { it.size } <= 1 || clearing) {
                            btn.visibility = View.GONE
                        }
                    }.start()
                } else {
                    btn.alpha = 0f
                    btn.visibility = View.GONE
                }
            }
        }
    }

    /**
     * Reconciles external notification changes (new arrival or removal from Android's shade)
     * in place by stable key without rebuilding the panel or losing scroll position.
     */
    private fun syncPanelInPlace() {
        if (mode != Mode.PANEL || clearing || activePanelDismisses.isNotEmpty()) return
        val list = panelList ?: return
        val rawItems = host.panelItems()
        val rawKeys = HashSet<String>(rawItems.size)
        for (it in rawItems) rawKeys += it.key
        goneKeys.retainAll(rawKeys)

        val liveItems = rawItems.filter { it.key !in goneKeys }
        val liveGroups = LinkedHashMap<String, MutableList<PanelItem>>()
        for (it in liveItems) liveGroups.getOrPut(it.packageName) { ArrayList() }.add(it)

        var changed = liveGroups.size != panelGroups.size
        if (!changed) {
            for ((pkg, newList) in liveGroups) {
                val oldList = panelGroups[pkg]
                if (oldList == null || oldList.size != newList.size) {
                    changed = true
                    break
                }
                for (i in newList.indices) {
                    val a = newList[i]
                    val b = oldList[i]
                    if (a.key != b.key || a.postTime != b.postTime || a.rich.text != b.rich.text || a.rich.count != b.rich.count || a.title != b.title) {
                        changed = true
                        break
                    }
                }
                if (changed) break
            }
        }
        if (!changed) return

        val scroll = panelScrollView
        val oldScrollY = scroll?.scrollY ?: 0

        val removedPkgs = panelGroups.keys.filter { it !in liveGroups }
        for (pkg in removedPkgs) {
            if (activeInlineReply?.pkg == pkg) {
                finalizeInlineReplyNow(restoreReplyBarFade = false, resizeAfter = false)
            }
            panelGroups.remove(pkg)
            openGroups.remove(pkg)
            for (v in groupMembers(list, pkg)) list.removeView(v)
        }
        pendingPanelGroups.removeAll { it.first !in liveGroups }

        if (liveGroups.isNotEmpty() && panelEmptyView != null) {
            list.removeView(panelEmptyView)
            panelEmptyView = null
        }

        val pendingPkgs = pendingPanelGroups.mapTo(HashSet()) { it.first }
        var insertAt = 0
        for (i in 0 until list.childCount) {
            if (rowMeta(list.getChildAt(i))?.kind == "mini") {
                insertAt = i + 1
                break
            }
        }

        val newTopPkgs = ArrayList<String>()
        for ((pkg, newList) in liveGroups) {
            val oldList = panelGroups[pkg]
            if (oldList == null) {
                newTopPkgs += pkg
            } else {
                val sameGroup = oldList.size == newList.size && oldList.indices.all { i ->
                    oldList[i].key == newList[i].key && oldList[i].postTime == newList[i].postTime &&
                        oldList[i].rich.text == newList[i].rich.text && oldList[i].rich.count == newList[i].rich.count &&
                        oldList[i].title == newList[i].title
                }
                if (!sameGroup && pkg !in pendingPkgs) {
                    val activeInline = activeInlineReply
                    if (activeInline != null && activeInline.pkg == pkg) {
                        // Keep the expanded inline reply card alive while typing/sending;
                        // update its messages in place unless this specific notification disappeared.
                        val stillPresent = newList.any { it.key == activeInline.key }
                        if (stillPresent) {
                            refreshInlineReplyMessages(activeInline)
                        } else {
                            finalizeInlineReplyNow(restoreReplyBarFade = false, resizeAfter = false)
                            val existing = groupMembers(list, pkg)
                            if (existing.isNotEmpty()) {
                                val at = list.indexOfChild(existing.first())
                                for (v in existing) list.removeView(v)
                                if (newList.size <= 1) openGroups.remove(pkg)
                                val replacement = groupViews(pkg, newList, pkg in openGroups && newList.size > 1)
                                replacement.forEachIndexed { idx, v -> list.addView(v, at + idx) }
                            }
                        }
                    } else {
                        val existing = groupMembers(list, pkg)
                        if (existing.isNotEmpty()) {
                            val at = list.indexOfChild(existing.first())
                            for (v in existing) list.removeView(v)
                            if (newList.size <= 1) openGroups.remove(pkg)
                            val replacement = groupViews(pkg, newList, pkg in openGroups && newList.size > 1)
                            replacement.forEachIndexed { idx, v -> list.addView(v, at + idx) }
                        }
                    }
                }
            }
        }

        for (pkg in newTopPkgs.asReversed()) {
            val grp = liveGroups[pkg] ?: continue
            val fresh = groupViews(pkg, grp, pkg in openGroups && grp.size > 1)
            fresh.forEachIndexed { idx, v ->
                list.addView(v, insertAt + idx)
                val sc = animScale()
                if (sc > 0f && !lowPower && screenActive) {
                    v.alpha = 0f
                    v.translationY = -dpf(8f)
                    v.animate().alpha(1f).translationY(0f)
                        .setDuration((220L * sc).toLong().coerceAtLeast(70L))
                        .setInterpolator(DecelerateInterpolator(1.6f)).start()
                }
            }
        }

        if (pendingPanelGroups.isNotEmpty()) {
            val updated = ArrayDeque<Pair<String, MutableList<PanelItem>>>()
            for ((pkg, _) in pendingPanelGroups) {
                liveGroups[pkg]?.let { updated.addLast(pkg to it) }
            }
            pendingPanelGroups.clear()
            pendingPanelGroups.addAll(updated)
        }

        panelGroups = liveGroups
        updatePanelHeaderInPlace()
        if (panelGroups.isEmpty()) {
            showPanelEmptyInPlace(list)
        } else {
            preservePanelScroll(scroll, oldScrollY)
            resizePanelSmooth()
        }
        builtKey = mode.name + "/" + contentKey(mode)
    }

    /** Inflates the next lazy batch of notification groups as the user scrolls near the bottom. */
    private fun maybeLoadMorePanelGroups(scrollY: Int, forceFill: Boolean = false) {
        val list = panelList ?: return
        val scroll = panelScrollView ?: return
        if (pendingPanelGroups.isEmpty() || clearing) return
        val viewH = if (scroll.height > 0) scroll.height else panelRoom
        val listH = if (list.height > 0) list.height else list.measuredHeight
        val nearBottom = listH - (scrollY + viewH) < dp(260)
        val underFilled = listH < panelRoom
        if (!forceFill && !nearBottom && !underFilled) return

        var added = 0
        while (pendingPanelGroups.isNotEmpty() && added < PANEL_LAZY_CHUNK) {
            val (pkg, _) = pendingPanelGroups.removeFirst()
            val live = panelGroups[pkg] ?: continue
            if (live.isEmpty()) continue
            if (groupMembers(list, pkg).isNotEmpty()) continue
            for (v in groupViews(pkg, live, pkg in openGroups && live.size > 1)) {
                list.addView(v)
            }
            added++
        }
        if (added > 0 && pendingPanelGroups.isNotEmpty()) {
            scroll.post {
                if (panelScrollView === scroll && list.height < panelRoom) {
                    maybeLoadMorePanelGroups(scroll.scrollY, forceFill = false)
                }
            }
        }
    }

    private fun applyDeferredPanelSlotHeight() {
        val sh = deferredPanelSlotH
        if (sh < 0 || mode != Mode.PANEL || panelLandscapeCols) {
            deferredPanelSlotH = -1
            return
        }
        deferredPanelSlotH = -1
        val scroll = panelScrollView ?: return
        val s = slot ?: return
        val h = (panelChromeH + sh).toFloat()
        val cy = cyFor(Mode.PANEL, h)
        if (scroll.layoutParams.height != sh) {
            scroll.layoutParams = scroll.layoutParams.apply { height = sh }
        }
        val slp = s.layoutParams as LayoutParams
        val targetH = h.roundToInt()
        val targetTop = (cy - h / 2f).roundToInt()
        if (slp.height != targetH || slp.topMargin != targetTop) {
            slp.height = targetH
            slp.topMargin = targetTop
            s.layoutParams = slp
        }
    }

    /** Smoothly springs the panel height in place without resetting morphSpring or per-frame layout. */
    private fun resizePanelSmooth(targetListHeightPx: Int? = null, deferSlotShrink: Boolean = false) {
        if (mode != Mode.PANEL || panelLandscapeCols) return
        val list = panelList ?: return
        val scroll = panelScrollView ?: return
        val s = slot ?: return
        val w = expandedW(Mode.PANEL).roundToInt().toFloat()
        val roomLimit = effectivePanelRoom()
        val measuredListH = if (targetListHeightPx != null) {
            targetListHeightPx
        } else if (pendingPanelGroups.isNotEmpty()) {
            roomLimit
        } else {
            list.measure(
                MeasureSpec.makeMeasureSpec(w.toInt(), MeasureSpec.EXACTLY),
                MeasureSpec.makeMeasureSpec(0, MeasureSpec.UNSPECIFIED),
            )
            list.measuredHeight
        }
        val sh = min(measuredListH, roomLimit).coerceAtLeast(dp(60))
        val h = (panelChromeH + sh).toFloat()
        if (abs(h - t(1)) < 1f) {
            if (!deferSlotShrink) {
                deferredPanelSlotH = sh
                applyDeferredPanelSlotHeight()
            }
            return
        }
        val cy = cyFor(Mode.PANEL, h)
        val r = min(dpf(if (geometry.isLandscape) 26f else 32f), h / 2f)
        val growing = h > t(1)

        if (growing || !deferSlotShrink) {
            deferredPanelSlotH = -1
            if (scroll.layoutParams.height != sh) {
                scroll.layoutParams = scroll.layoutParams.apply { height = sh }
            }
            val slp = s.layoutParams as LayoutParams
            val targetH = h.roundToInt()
            val targetTop = (cy - h / 2f).roundToInt()
            if (slp.height != targetH || slp.topMargin != targetTop) {
                slp.height = targetH
                slp.topMargin = targetTop
                s.layoutParams = slp
            }
        } else {
            deferredPanelSlotH = sh
        }

        val scale = animScale()
        if (scale <= 0f || lowPower || !isAttachedToWindow) {
            springs[1].snap(h)
            springs[2].snap(r)
            springs[6].snap(cy)
            if (deferredPanelSlotH >= 0) applyDeferredPanelSlotHeight()
            updateTouchArea()
            updateClip()
            invalidate()
            return
        }
        val baseK = HaloTheme.STIFF * motionSpeed / (scale * scale)
        val panelZeta = (0.76f + motionBounce * 0.3f).coerceIn(0.64f, 0.90f)
        springs[1].to(h, baseK * 0.92f, panelZeta)
        springs[2].to(r, baseK * 0.92f, panelZeta)
        springs[6].to(cy, baseK * 0.92f, panelZeta)
        updateTouchArea()
        startFrames()
    }

    private var panelLandscapeCols = false
    private var panelLandscapeSplit: View? = null
    private var panelLandscapeLeftScroll: View? = null
    private var panelLandscapeRightCol: View? = null
    private var panelLandscapeDivider: View? = null
    private var panelLandscapeHeaderH = 0
    private var panelLandscapeHandleH = 0

    private enum class InlineGroupPos { SOLO, FIRST, MIDDLE, LAST }

    private class InlineMsgEntry(
        val msg: HaloNotificationListener.InlineMessage,
        val wrap: LinearLayout,
        val box: LinearLayout,
        val timeView: TextView?,
        var pos: InlineGroupPos,
    )

    private class InlineReplyState(
        val key: String,
        val pkg: String,
        val cardView: SwipeCard,
        val rowView: View,
        val replyBar: View,
        val drawer: LinearLayout,
        val msgScroll: ScrollView,
        val msgList: LinearLayout,
        val inputRow: LinearLayout,
        val input: EditText,
        val sendBtn: ImageView,
        var statusView: TextView?,
        var isGroup: Boolean,
        var collapsedH: Float,
        var expandedH: Float,
        val shownSigs: ArrayList<String> = ArrayList(),
        val sentTexts: HashSet<String> = HashSet(),
        val entries: ArrayList<InlineMsgEntry> = ArrayList(),
        var closing: Boolean = false,
        var exitFade: Float = 0f,
        var closeSnapFired: Boolean = false,
        var revealDone: Boolean = false,
        var settled: Boolean = false,
    )

    private var activeInlineReply: InlineReplyState? = null
    private val inlineSpring = Spring()

    private fun inlineMsgSig(m: HaloNotificationListener.InlineMessage): String =
        (m.sender ?: "") + "\u0000" + m.mine + "\u0000" + m.time + "\u0000" + m.text

    private fun inlineSenderColor(name: String): Int {
        val c = intArrayOf(
            0xFF7FD3FF.toInt(),
            0xFFFF9F7A.toInt(),
            0xFFB3A6FF.toInt(),
            0xFF7FE0A8.toInt(),
            0xFFFFD36B.toInt(),
            0xFFFF8FB8.toInt(),
            0xFF6FE3E0.toInt(),
        )
        return c[(name.hashCode() and 0x7fffffff) % c.size]
    }

    private fun inlineBubbleBg(mine: Boolean, pos: InlineGroupPos): GradientDrawable {
        val r = dpf(16f)
        val join = dpf(6f)
        val radii = if (mine) {
            when (pos) {
                InlineGroupPos.SOLO, InlineGroupPos.FIRST -> floatArrayOf(r, r, r, r, join, join, r, r)
                InlineGroupPos.MIDDLE -> floatArrayOf(r, r, join, join, join, join, r, r)
                InlineGroupPos.LAST -> floatArrayOf(r, r, join, join, r, r, r, r)
            }
        } else {
            when (pos) {
                InlineGroupPos.SOLO, InlineGroupPos.FIRST -> floatArrayOf(r, r, r, r, r, r, join, join)
                InlineGroupPos.MIDDLE -> floatArrayOf(join, join, r, r, r, r, join, join)
                InlineGroupPos.LAST -> floatArrayOf(join, join, r, r, r, r, r, r)
            }
        }
        return GradientDrawable().apply {
            setColor(if (mine) Color.argb(148, 42, 46, 56) else Color.argb(96, 14, 15, 18))
            cornerRadii = radii
            setStroke(dp(1), Color.argb(if (mine) 66 else 40, 255, 255, 255))
        }
    }

    private fun canGroupInline(prev: InlineMsgEntry, next: HaloNotificationListener.InlineMessage): Boolean {
        if (prev.msg.mine != next.mine) return false
        if (!next.mine) {
            val a = prev.msg.sender?.trim().orEmpty()
            val b = next.sender?.trim().orEmpty()
            if (!a.equals(b, ignoreCase = true)) return false
        }
        if (prev.msg.time > 0L && next.time > 0L && abs(next.time - prev.msg.time) > 3L * 60_000L) return false
        return true
    }

    private fun appendInlineMessage(st: InlineReplyState, m: HaloNotificationListener.InlineMessage, animateIn: Boolean = false, liftFromField: Boolean = false): InlineMsgEntry {
        val prev = st.entries.lastOrNull()
        val grouped = prev != null && canGroupInline(prev, m)
        if (grouped && prev != null) {
            val nextPrevPos = when (prev.pos) {
                InlineGroupPos.SOLO -> InlineGroupPos.FIRST
                InlineGroupPos.LAST -> InlineGroupPos.MIDDLE
                else -> prev.pos
            }
            if (nextPrevPos != prev.pos) {
                prev.pos = nextPrevPos
                prev.box.background = inlineBubbleBg(prev.msg.mine, nextPrevPos)
            }
            prev.timeView?.visibility = View.GONE
        }
        val pos = if (grouped) InlineGroupPos.LAST else InlineGroupPos.SOLO
        val showSender = st.isGroup && !m.mine && !grouped && !m.sender.isNullOrEmpty()
        val box = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(10), dp(6), dp(10), dp(6))
            background = inlineBubbleBg(m.mine, pos)
        }
        if (showSender && !m.sender.isNullOrEmpty()) {
            box.addView(text(11f, inlineSenderColor(m.sender), true).apply {
                text = m.sender
                setPadding(0, 0, 0, dp(2))
            })
        }
        box.addView(TextView(context).apply {
            text = m.text
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
            setTextColor(Color.argb(246, 255, 255, 255))
            setLineSpacing(0f, 1.12f)
        })
        val timeText = if (m.time > 0L) {
            DateFormat.getTimeFormat(context).format(Date(m.time))
        } else ""
        val timeView = if (timeText.isNotEmpty()) {
            text(9.5f, Color.argb(132, 255, 255, 255), false).apply {
                text = timeText
                gravity = Gravity.END
                setPadding(0, dp(2), 0, 0)
            }.also { tv ->
                box.addView(tv, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                    gravity = Gravity.END
                })
            }
        } else null
        val wrap = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = if (m.mine) Gravity.END else Gravity.START
        }
        wrap.addView(box, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
            if (m.mine) marginStart = dp(32) else marginEnd = dp(32)
        })
        wrap.layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
            topMargin = when {
                st.entries.isEmpty() -> 0
                grouped -> dp(2)
                else -> dp(6)
            }
        }
        val entry = InlineMsgEntry(m, wrap, box, timeView, pos)
        st.entries += entry
        st.msgList.addView(wrap)
        val sc = animScale()
        if (animateIn && sc > 0f && !lowPower && screenActive) {
            wrap.alpha = 0f
            wrap.rotation = 0f
            wrap.translationY = dpf(if (liftFromField) 18f else 10f)
            wrap.scaleX = 0.88f
            wrap.scaleY = 0.88f
            wrap.animate()
                .alpha(1f)
                .translationY(0f)
                .scaleX(1f)
                .scaleY(1f)
                .setDuration((280L * sc).toLong().coerceAtLeast(80L))
                .setInterpolator(android.view.animation.OvershootInterpolator(1.25f))
                .start()
        }
        return entry
    }

    private fun refreshInlineReplyMessages(st: InlineReplyState) {
        val ctx = host.inlineReplyContext(st.key) ?: return
        if (!ctx.canReply) return
        if (!st.isGroup && ctx.isGroup) st.isGroup = true
        val left = HashMap<String, Int>()
        for (k in st.shownSigs) left[k] = (left[k] ?: 0) + 1
        var added = 0
        for (m in ctx.messages) {
            val k = inlineMsgSig(m)
            val n = left[k] ?: 0
            if (n > 0) {
                left[k] = n - 1
                continue
            }
            st.shownSigs += k
            if (m.mine || m.text.trim() in st.sentTexts) continue
            appendInlineMessage(st, m, animateIn = true, liftFromField = false)
            added++
        }
        if (added > 0) {
            st.msgScroll.post {
                if (activeInlineReply === st) {
                    st.msgScroll.fullScroll(View.FOCUS_DOWN)
                    recomputeInlineExpandedHeight(st)
                    scrollInlineReplyIntoView(st)
                }
            }
        }
    }

    private fun updateLandscapePanelHeightForIme() {
        if (mode != Mode.PANEL || !panelLandscapeCols) return
        val split = panelLandscapeSplit ?: return
        val left = panelLandscapeLeftScroll ?: return
        val right = panelLandscapeRightCol ?: return
        val scroll = panelScrollView ?: return
        val s = slot ?: return
        val totalTargetH = effectivePanelMaxH().toInt().coerceAtLeast(dp(180))
        val contentH = (totalTargetH - panelLandscapeHandleH).coerceAtLeast(dp(120))
        val rightScrollH = (contentH - panelLandscapeHeaderH).coerceAtLeast(dp(72))
        if (split.layoutParams.height != contentH) {
            split.layoutParams = split.layoutParams.apply { height = contentH }
        }
        if (left.layoutParams.height != contentH) {
            left.layoutParams = left.layoutParams.apply { height = contentH }
        }
        if (right.layoutParams.height != contentH) {
            right.layoutParams = right.layoutParams.apply { height = contentH }
        }
        panelLandscapeDivider?.let { d ->
            if (d.layoutParams.height != contentH) d.layoutParams = d.layoutParams.apply { height = contentH }
        }
        if (scroll.layoutParams.height != rightScrollH) {
            scroll.layoutParams = scroll.layoutParams.apply { height = rightScrollH }
        }
        val h = (contentH + panelLandscapeHandleH).toFloat()
        val cy = cyFor(Mode.PANEL, h)
        val r = min(dpf(26f), h / 2f)
        val slp = s.layoutParams as LayoutParams
        val targetH = h.roundToInt()
        val targetTop = (cy - h / 2f).roundToInt()
        if (slp.height != targetH || slp.topMargin != targetTop) {
            slp.height = targetH
            slp.topMargin = targetTop
            s.layoutParams = slp
        }
        val scale = animScale()
        if (scale <= 0f || lowPower || !isAttachedToWindow) {
            springs[1].snap(h)
            springs[2].snap(r)
            springs[6].snap(cy)
            updateClip()
            invalidate()
        } else {
            val baseK = HaloTheme.STIFF * motionSpeed / (scale * scale)
            val panelZeta = (0.76f + motionBounce * 0.3f).coerceIn(0.64f, 0.90f)
            springs[1].to(h, baseK * 0.92f, panelZeta)
            springs[2].to(r, baseK * 0.92f, panelZeta)
            springs[6].to(cy, baseK * 0.92f, panelZeta)
            startFrames()
        }
    }

    private fun inlineSiblingsBelow(st: InlineReplyState): List<View> {
        val list = panelList ?: return emptyList()
        val idx = list.indexOfChild(st.rowView)
        if (idx < 0 || idx >= list.childCount - 1) return emptyList()
        val out = ArrayList<View>(list.childCount - idx - 1)
        for (i in idx + 1 until list.childCount) {
            val ch = list.getChildAt(i)
            if (ch !in dismissingPanelViews) out += ch
        }
        return out
    }

    private fun resetInlineSiblingShifts(st: InlineReplyState) {
        for (v in inlineSiblingsBelow(st)) {
            v.translationY = 0f
        }
    }

    private fun projectedCollapsedListHeight(st: InlineReplyState): Int {
        val list = panelList ?: return dp(120)
        val delta = (st.expandedH - st.collapsedH).coerceAtLeast(0f).roundToInt()
        val curH = if (list.height > 0) list.height else list.measuredHeight
        return (curH - delta).coerceAtLeast(dp(80))
    }

    private fun scrollInlineReplyIntoView(st: InlineReplyState) {
        val scroll = panelScrollView ?: return
        val list = panelList ?: return
        if (activeInlineReply !== st || st.closing) return
        val row = st.rowView
        if (row.parent !== list) return
        val availScrollH = scroll.height.takeIf { it > 0 } ?: effectivePanelRoom()
        val rowTop = row.top
        val rowBot = rowTop + st.expandedH.roundToInt() + dp(10)
        val curY = scroll.scrollY
        val targetY = when {
            rowBot > curY + availScrollH -> (rowBot - availScrollH).coerceAtLeast(0)
            rowTop < curY -> (rowTop - dp(8)).coerceAtLeast(0)
            else -> curY
        }
        if (targetY != curY) {
            if (animScale() <= 0f || lowPower) scroll.scrollTo(0, targetY) else scroll.smoothScrollTo(0, targetY)
        }
    }

    private fun recomputeInlineExpandedHeight(st: InlineReplyState) {
        val list = panelList ?: return
        if (activeInlineReply !== st || st.closing) return
        val w = st.cardView.width.takeIf { it > 0 }
            ?: (list.width - list.paddingLeft - list.paddingRight).coerceAtLeast(dp(200))
        st.cardView.measure(
            MeasureSpec.makeMeasureSpec(w, MeasureSpec.EXACTLY),
            MeasureSpec.makeMeasureSpec(0, MeasureSpec.UNSPECIFIED),
        )
        val nextH = st.cardView.measuredHeight.toFloat().coerceAtLeast(st.collapsedH + dp(40))
        if (abs(nextH - st.expandedH) < 1f) return
        st.expandedH = nextH
        if (!panelLandscapeCols) resizePanelSmooth(deferSlotShrink = false)
    }

    private fun focusInlineInput(st: InlineReplyState) {
        val input = st.input
        val showNow = Runnable {
            if (activeInlineReply === st && !st.closing && input.isAttachedToWindow) {
                input.requestFocus()
                try {
                    val imm = context.getSystemService(android.view.inputmethod.InputMethodManager::class.java)
                    imm?.showSoftInput(input, android.view.inputmethod.InputMethodManager.SHOW_IMPLICIT)
                } catch (_: Throwable) {
                }
            }
        }
        input.post(showNow)
        input.postDelayed({
            if (activeInlineReply === st && !st.closing && input.isAttachedToWindow && !input.hasFocus()) {
                showNow.run()
            }
        }, 90L)
    }

    /**
     * Expands [cardView] in place on the shared spring into a real inline reply drawer
     * with recent messages, real EditText, keyboard focus, and send button.
     * Falls back to the full reply screen only when inline reply is not possible.
     */
    @SuppressLint("ClickableViewAccessibility")
    private fun openInlineReply(item: PanelItem, pkg: String, cardView: SwipeCard, rowView: View, replyBarView: View) {
        if (mode != Mode.PANEL || clearing) return
        lastTouch = SystemClock.uptimeMillis()

        // Interruptible reopen: if this exact card is mid-close, reverse cleanly from its live position & velocity!
        val existing = activeInlineReply
        if (existing != null) {
            if (existing.key == item.key && existing.cardView === cardView) {
                if (existing.closing) {
                    existing.closing = false
                    existing.exitFade = 0f
                    existing.closeSnapFired = false
                    existing.revealDone = false
                    existing.settled = false
                    syncInputFocus()
                    focusInlineInput(existing)
                    val sc = animScale()
                    if (sc <= 0f || lowPower || !screenActive) {
                        inlineSpring.snap(1f)
                        existing.cardView.animatedClipHeight = -1f
                        resetInlineSiblingShifts(existing)
                        applyInlineOpenFinalState(existing)
                    } else {
                        val baseK = HaloTheme.STIFF * motionSpeed / (sc * sc)
                        val zetaOpen = (0.68f + motionBounce * 0.24f).coerceIn(0.58f, 0.84f)
                        inlineSpring.to(1f, baseK * 0.95f, zetaOpen)
                        startFrames()
                    }
                    if (!panelLandscapeCols) resizePanelSmooth(deferSlotShrink = false)
                    post { scrollInlineReplyIntoView(existing) }
                } else {
                    focusInlineInput(existing)
                }
                return
            }
            // Opening a different card: finalize the previous card cleanly first.
            finalizeInlineReplyNow(restoreReplyBarFade = false, resizeAfter = false)
        }

        val ctx = host.inlineReplyContext(item.key)
        if (ctx == null || !ctx.canReply) {
            // Inline reply is not possible for this notification: fall back cleanly to the full reply screen.
            panelOpen = false
            refresh()
            host.openDetail(item.key)
            return
        }

        haptic()
        val list = panelList ?: return
        val cardW = cardView.width.takeIf { it > 0 }
            ?: (list.width - list.paddingLeft - list.paddingRight).coerceAtLeast(dp(200))
        val collapsedH = cardView.height.takeIf { it > 0 }?.toFloat() ?: run {
            cardView.measure(
                MeasureSpec.makeMeasureSpec(cardW, MeasureSpec.EXACTLY),
                MeasureSpec.makeMeasureSpec(0, MeasureSpec.UNSPECIFIED),
            )
            cardView.measuredHeight.toFloat()
        }

        val drawer = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            clipChildren = false
            clipToPadding = false
        }
        // Quiet hairline divider separating the notification summary from the inline conversation.
        drawer.addView(View(context).apply {
            setBackgroundColor(Color.argb(28, 255, 255, 255))
        }, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(1)).apply {
            topMargin = dp(10)
            bottomMargin = dp(8)
        })

        val msgList = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(0, dp(2), 0, dp(4))
        }
        val maxMsgH = if (panelLandscapeCols) {
            dp(68)
        } else {
            min(dp(116), (effectivePanelRoom() - dp(156)).coerceAtLeast(dp(64)))
        }
        val msgScroll = object : ScrollView(context) {
            override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
                val capped = MeasureSpec.makeMeasureSpec(maxMsgH, MeasureSpec.AT_MOST)
                super.onMeasure(widthMeasureSpec, capped)
            }
        }.apply {
            isVerticalScrollBarEnabled = false
            overScrollMode = View.OVER_SCROLL_NEVER
            isVerticalFadingEdgeEnabled = true
            setFadingEdgeLength(dp(16))
            addView(msgList, ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
            setOnTouchListener { v, ev ->
                if (v.canScrollVertically(-1) || v.canScrollVertically(1)) {
                    v.parent?.requestDisallowInterceptTouchEvent(
                        ev.actionMasked != MotionEvent.ACTION_UP && ev.actionMasked != MotionEvent.ACTION_CANCEL,
                    )
                }
                false
            }
        }
        drawer.addView(msgScroll, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))

        val inputRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.BOTTOM
            clipChildren = false
        }
        val inputField = object : EditText(context) {
            override fun onKeyPreIme(keyCode: Int, event: android.view.KeyEvent): Boolean {
                if (keyCode == android.view.KeyEvent.KEYCODE_BACK && event.action == android.view.KeyEvent.ACTION_UP) {
                    closeInlineReply(animate = true)
                    return true
                }
                return super.onKeyPreIme(keyCode, event)
            }
        }.apply {
            val who = item.title.take(18)
            hint = if (who.isNotBlank()) "Reply to $who…" else "Message"
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
            setTextColor(Color.argb(248, 255, 255, 255))
            setHintTextColor(Color.argb(136, 255, 255, 255))
            maxLines = 3
            minHeight = dp(38)
            inputType = android.text.InputType.TYPE_CLASS_TEXT or
                android.text.InputType.TYPE_TEXT_FLAG_CAP_SENTENCES or
                android.text.InputType.TYPE_TEXT_FLAG_MULTI_LINE
            imeOptions = android.view.inputmethod.EditorInfo.IME_ACTION_SEND
            background = panelGlassBg(radiusDp = 16f, fillAlpha = 96, strokeAlpha = 48)
            setPadding(dp(12), dp(8), dp(12), dp(8))
        }
        val closeBtn = ImageView(context).apply {
            setImageResource(R.drawable.ic_close)
            setColorFilter(Color.argb(190, 255, 255, 255))
            val pad = dp(9)
            setPadding(pad, pad, pad, pad)
            contentDescription = "Close reply"
            background = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(Color.argb(40, 14, 15, 18))
                setStroke(dp(1), Color.argb(38, 255, 255, 255))
            }
            HaloButtons.react(this, null, { hapticsEnabled }, depth = 0.86f)
            setOnClickListener {
                haptic()
                closeInlineReply(animate = true)
            }
        }
        val sendBtn = ImageView(context).apply {
            setImageResource(R.drawable.ic_send)
            setColorFilter(Color.argb(245, 255, 255, 255))
            val pad = dp(9)
            setPadding(pad, pad, pad, pad)
            contentDescription = "Send reply"
            background = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(Color.argb(148, 42, 46, 56))
                setStroke(dp(1), Color.argb(66, 255, 255, 255))
            }
            HaloButtons.react(this, null, { hapticsEnabled }, depth = 0.86f)
            alpha = 0.45f
            scaleX = 0.88f
            scaleY = 0.88f
        }
        inputRow.addView(inputField, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        inputRow.addView(closeBtn, LinearLayout.LayoutParams(dp(34), dp(34)).apply {
            marginStart = dp(6)
            bottomMargin = dp(2)
        })
        inputRow.addView(sendBtn, LinearLayout.LayoutParams(dp(36), dp(36)).apply {
            marginStart = dp(6)
            bottomMargin = dp(1)
        })
        drawer.addView(inputRow, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
            topMargin = dp(8)
        })

        val st = InlineReplyState(
            key = item.key,
            pkg = pkg,
            cardView = cardView,
            rowView = rowView,
            replyBar = replyBarView,
            drawer = drawer,
            msgScroll = msgScroll,
            msgList = msgList,
            inputRow = inputRow,
            input = inputField,
            sendBtn = sendBtn,
            statusView = null,
            isGroup = ctx.isGroup,
            collapsedH = collapsedH,
            expandedH = collapsedH,
        )
        for (m in ctx.messages) {
            appendInlineMessage(st, m, animateIn = false)
            st.shownSigs += inlineMsgSig(m)
        }
        if (ctx.messages.isEmpty()) {
            msgScroll.visibility = View.GONE
        }

        inputField.addTextChangedListener(object : android.text.TextWatcher {
            var hasText = false
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {
                lastTouch = SystemClock.uptimeMillis()
            }
            override fun afterTextChanged(e: android.text.Editable?) {
                val now = !e.isNullOrBlank()
                if (now == hasText) return
                hasText = now
                if (!st.revealDone) return
                sendBtn.animate().cancel()
                val sc = animScale()
                if (sc <= 0f || lowPower || !screenActive) {
                    sendBtn.alpha = if (now) 1f else 0.45f
                    sendBtn.scaleX = if (now) 1f else 0.88f
                    sendBtn.scaleY = if (now) 1f else 0.88f
                } else {
                    sendBtn.animate()
                        .alpha(if (now) 1f else 0.45f)
                        .scaleX(if (now) 1f else 0.88f)
                        .scaleY(if (now) 1f else 0.88f)
                        .setDuration((240L * sc).toLong().coerceAtLeast(70L))
                        .setInterpolator(android.view.animation.OvershootInterpolator(1.3f))
                        .start()
                }
            }
        })

        val doSend = {
            val typed = inputField.text?.toString()?.trim().orEmpty()
            if (typed.isNotEmpty()) {
                lastTouch = SystemClock.uptimeMillis()
                if (host.sendInlineReply(st.key, typed)) {
                    st.sentTexts += typed
                    st.statusView?.let { old -> st.msgList.removeView(old) }
                    if (st.msgScroll.visibility != View.VISIBLE) st.msgScroll.visibility = View.VISIBLE
                    val sentMsg = HaloNotificationListener.InlineMessage(
                        sender = null,
                        text = typed,
                        time = System.currentTimeMillis(),
                        mine = true,
                    )
                    appendInlineMessage(st, sentMsg, animateIn = true, liftFromField = true)
                    val status = text(10.5f, Color.argb(145, 255, 255, 255), false).apply {
                        text = "Sending…"
                        gravity = Gravity.END
                        setPadding(0, dp(2), dp(4), 0)
                    }
                    st.statusView = status
                    st.msgList.addView(status, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
                    inputField.setText("")
                    val sc = animScale()
                    if (sc > 0f && !lowPower && screenActive) {
                        sendBtn.animate().cancel()
                        sendBtn.rotation = 0f
                        sendBtn.animate()
                            .translationY(-dpf(10f))
                            .scaleX(0.84f)
                            .scaleY(0.84f)
                            .alpha(0f)
                            .setDuration((110L * sc).toLong().coerceAtLeast(50L))
                            .withEndAction {
                                sendBtn.translationY = dpf(8f)
                                sendBtn.rotation = 0f
                                sendBtn.animate()
                                    .translationY(0f)
                                    .scaleX(0.88f)
                                    .scaleY(0.88f)
                                    .alpha(0.45f)
                                    .setDuration((240L * sc).toLong().coerceAtLeast(70L))
                                    .setInterpolator(android.view.animation.OvershootInterpolator(1.2f))
                                    .start()
                            }
                            .start()
                    }
                    postDelayed({
                        if (activeInlineReply === st && st.statusView === status && !st.closing) {
                            status.text = "Sent ✓"
                            status.setTextColor(Color.argb(200, 255, 255, 255))
                        }
                    }, 600L)
                    st.msgScroll.post {
                        if (activeInlineReply === st) {
                            st.msgScroll.fullScroll(View.FOCUS_DOWN)
                            recomputeInlineExpandedHeight(st)
                            scrollInlineReplyIntoView(st)
                        }
                    }
                    haptic()
                } else {
                    android.widget.Toast.makeText(context, "Couldn't send. Open the app to reply.", android.widget.Toast.LENGTH_SHORT).show()
                }
            }
        }
        sendBtn.setOnClickListener { doSend() }
        inputField.setOnEditorActionListener { _, actionId, _ ->
            if (actionId == android.view.inputmethod.EditorInfo.IME_ACTION_SEND) {
                doSend()
                true
            } else {
                false
            }
        }

        // Single one-time layout pass to mount the drawer; every animation frame uses GPU clip + translationY only.
        replyBarView.visibility = View.GONE
        cardView.addView(drawer, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        cardView.measure(
            MeasureSpec.makeMeasureSpec(cardW, MeasureSpec.EXACTLY),
            MeasureSpec.makeMeasureSpec(0, MeasureSpec.UNSPECIFIED),
        )
        st.expandedH = cardView.measuredHeight.toFloat().coerceAtLeast(collapsedH + dp(40))
        activeInlineReply = st
        rootWindowInsets?.getInsets(android.view.WindowInsets.Type.ime())?.bottom?.let { imeNow ->
            if (imeNow > 0) currentImeBottom = imeNow
        }

        syncInputFocus()
        focusInlineInput(st)
        msgScroll.post { if (activeInlineReply === st) msgScroll.fullScroll(View.FOCUS_DOWN) }

        val sc = animScale()
        if (sc <= 0f || lowPower || !screenActive || !isAttachedToWindow) {
            inlineSpring.snap(1f)
            cardView.animatedClipHeight = -1f
            applyInlineOpenFinalState(st)
            if (panelLandscapeCols) updateLandscapePanelHeightForIme() else resizePanelSmooth(deferSlotShrink = false)
            post { scrollInlineReplyIntoView(st) }
            return
        }

        // Start cleanly from the collapsed card height and spring open with staggered content.
        inlineSpring.snap(0f)
        cardView.animatedClipHeight = collapsedH
        msgScroll.alpha = 0f
        msgScroll.translationY = dpf(10f)
        inputRow.alpha = 0f
        inputRow.translationY = dpf(14f)
        sendBtn.alpha = 0f
        sendBtn.scaleX = 0.72f
        sendBtn.scaleY = 0.72f
        val initShift = collapsedH - st.expandedH
        for (sib in inlineSiblingsBelow(st)) sib.translationY = initShift

        val baseK = HaloTheme.STIFF * motionSpeed / (sc * sc)
        val openZeta = (0.68f + motionBounce * 0.24f).coerceIn(0.58f, 0.84f)
        inlineSpring.to(1f, baseK * 0.95f, openZeta)
        if (panelLandscapeCols) updateLandscapePanelHeightForIme() else resizePanelSmooth(deferSlotShrink = false)
        startFrames()
        post { scrollInlineReplyIntoView(st) }
    }

    private fun applyInlineOpenFinalState(st: InlineReplyState) {
        st.revealDone = true
        st.settled = true
        st.msgScroll.alpha = 1f
        st.msgScroll.translationY = 0f
        st.inputRow.alpha = 1f
        st.inputRow.translationY = 0f
        val hasText = !st.input.text.isNullOrBlank()
        st.sendBtn.alpha = if (hasText) 1f else 0.45f
        st.sendBtn.scaleX = if (hasText) 1f else 0.88f
        st.sendBtn.scaleY = if (hasText) 1f else 0.88f
        st.statusView?.alpha = 1f
    }

    /** Collapses the active inline reply cleanly: hides keyboard, returns window to non-focusable, fades content first, then shrinks on spring. */
    private fun closeInlineReply(animate: Boolean = true) {
        val st = activeInlineReply ?: return
        if (st.closing && animate) return
        st.closing = true
        st.revealDone = false
        st.settled = false
        st.input.clearFocus()
        // Immediately restore FLAG_NOT_FOCUSABLE & dismiss keyboard so focus never lingers.
        syncInputFocus()

        val sc = animScale()
        if (!animate || sc <= 0f || lowPower || !screenActive || !isAttachedToWindow) {
            finalizeInlineReplyNow(restoreReplyBarFade = false, resizeAfter = true)
            return
        }
        st.exitFade = 0f
        st.closeSnapFired = false
        // Capture current live clip height before shrinking if already settled unclipped.
        if (st.cardView.animatedClipHeight < 0f) {
            st.expandedH = st.cardView.height.takeIf { it > 0 }?.toFloat() ?: st.expandedH
            st.cardView.animatedClipHeight = st.expandedH
        }
        startFrames()
    }

    private fun finalizeInlineReplyNow(restoreReplyBarFade: Boolean = false, resizeAfter: Boolean = false) {
        val st = activeInlineReply ?: return
        activeInlineReply = null
        inlineSpring.snap(0f)
        st.input.clearFocus()
        st.cardView.animatedClipHeight = -1f
        if (st.drawer.parent === st.cardView) {
            st.cardView.removeView(st.drawer)
        }
        st.replyBar.visibility = View.VISIBLE
        if (restoreReplyBarFade) {
            val sc = animScale()
            if (sc > 0f && !lowPower && screenActive) {
                st.replyBar.animate().cancel()
                st.replyBar.alpha = 0f
                st.replyBar.animate().alpha(1f).setDuration((130L * sc).toLong().coerceAtLeast(50L)).start()
            } else {
                st.replyBar.alpha = 1f
            }
        } else {
            st.replyBar.alpha = 1f
        }
        resetInlineSiblingShifts(st)
        if (st.rowView is PileLayout) st.rowView.invalidate()
        syncInputFocus()
        if (resizeAfter && mode == Mode.PANEL) {
            if (panelLandscapeCols) {
                updateLandscapePanelHeightForIme()
            } else {
                resizePanelSmooth(deferSlotShrink = false)
            }
        }
    }

    /** Steps the shared-spring inline reply expand/collapse inside onFrame(dt) with zero layout passes per frame. */
    private fun stepInlineReply(dt: Float): Boolean {
        val st = activeInlineReply ?: return false
        var moving = false
        val sc = animScale().coerceAtLeast(0.1f)
        if (st.closing) {
            val fadeDur = (0.085f * sc / kotlin.math.sqrt(motionSpeed)).coerceIn(0.04f, 0.16f)
            if (st.exitFade < 1f) {
                st.exitFade = (st.exitFade + dt / fadeDur).coerceAtMost(1f)
                val e = st.exitFade
                val a = (1f - e * e * (3f - 2f * e)).coerceIn(0f, 1f)
                st.msgScroll.alpha = a
                st.msgScroll.translationY = -dpf(4f) * e
                st.inputRow.alpha = a
                st.inputRow.translationY = -dpf(4f) * e
                val sendBaseA = if (st.input.text.isNullOrBlank()) 0.45f else 1f
                st.sendBtn.alpha = a * sendBaseA
                st.statusView?.alpha = a
                if (st.exitFade < 1f) moving = true
            }
            if (st.exitFade >= 0.62f && !st.closeSnapFired) {
                st.closeSnapFired = true
                val baseK = HaloTheme.STIFF * motionSpeed / (sc * sc)
                val closeZeta = (0.64f + motionBounce * 0.22f).coerceIn(0.56f, 0.80f)
                inlineSpring.to(0f, baseK * 0.96f, closeZeta)
                if (panelLandscapeCols) {
                    updateLandscapePanelHeightForIme()
                } else if (pendingPanelGroups.isEmpty()) {
                    resizePanelSmooth(targetListHeightPx = projectedCollapsedListHeight(st), deferSlotShrink = true)
                }
                moving = true
            }
        }

        if (inlineSpring.step(dt)) moving = true
        val p = inlineSpring.value
        val delta = (st.expandedH - st.collapsedH).coerceAtLeast(1f)
        val clipH = (st.collapsedH + delta * p).coerceAtLeast(st.collapsedH * 0.88f)

        if (!st.closing) {
            if (!st.revealDone) {
                val mA = ((p - 0.16f) / 0.46f).coerceIn(0f, 1f)
                val fA = ((p - 0.28f) / 0.48f).coerceIn(0f, 1f)
                val sA = ((p - 0.40f) / 0.48f).coerceIn(0f, 1f)
                val mEase = 1f - (1f - mA) * (1f - mA)
                val fEase = 1f - (1f - fA) * (1f - fA)
                val sEase = 1f - (1f - sA) * (1f - sA)
                st.msgScroll.alpha = mEase
                st.msgScroll.translationY = dpf(10f) * (1f - mEase)
                st.inputRow.alpha = fEase
                st.inputRow.translationY = dpf(14f) * (1f - fEase)
                val hasText = !st.input.text.isNullOrBlank()
                val sendTargetA = if (hasText) 1f else 0.45f
                val sendTargetSc = if (hasText) 1f else 0.88f
                st.sendBtn.alpha = sendTargetA * sEase
                val scNow = sendTargetSc * (0.78f + 0.22f * sEase)
                st.sendBtn.scaleX = scNow
                st.sendBtn.scaleY = scNow
                st.statusView?.alpha = mEase
            }
            if (!moving && abs(p - 1f) < 0.01f) {
                st.cardView.animatedClipHeight = -1f
                resetInlineSiblingShifts(st)
                applyInlineOpenFinalState(st)
                if (st.rowView is PileLayout) st.rowView.invalidate()
            } else {
                st.cardView.animatedClipHeight = clipH
                val shift = clipH - st.expandedH
                for (sib in inlineSiblingsBelow(st)) sib.translationY = shift
                if (st.rowView is PileLayout) st.rowView.invalidate()
            }
        } else {
            st.cardView.animatedClipHeight = clipH
            val shift = clipH - st.expandedH
            for (sib in inlineSiblingsBelow(st)) sib.translationY = shift
            if (st.rowView is PileLayout) st.rowView.invalidate()
            if (st.exitFade >= 1f && st.closeSnapFired && !moving) {
                finalizeInlineReplyNow(restoreReplyBarFade = true, resizeAfter = true)
            }
        }
        return moving
    }

    private var savedPanelY = 0
    private companion object {
        /** Groups built right away when the panel opens; the rest load lazily as you scroll. */
        const val FIRST_GROUPS = 5
        const val PANEL_LAZY_CHUNK = 4
    }
    private var panelScrollView: ScrollView? = null

    /** Apps whose stacked notifications you've fanned out in the panel. */
    private val openGroups = HashSet<String>()

    /** Set while Clear all is sweeping the cards away, so taps don't race it. */
    private var clearing = false

    fun openPanel() {
        if (onLockScreen) return
        openGroups.clear()
        clearing = false
        panelOpen = true
        refresh()
    }

    private fun closePanel() {
        if (!panelOpen) return
        finalizeInlineReplyNow(restoreReplyBarFade = false, resizeAfter = false)
        panelOpen = false
        refresh()
    }

    // =====================================================================
    // Springs
    // =====================================================================

    // The system animation speed, read at most every few seconds (not every morph).
    private var scaleCache = 1f
    private var scaleAt = 0L
    private fun animScale(): Float {
        val now = android.os.SystemClock.uptimeMillis()
        if (scaleAt == 0L || now - scaleAt > 4000L) {
            scaleAt = now
            scaleCache = try {
                Settings.Global.getFloat(context.contentResolver, Settings.Global.ANIMATOR_DURATION_SCALE, 1f)
            } catch (_: Exception) {
                1f
            }
        }
        return scaleCache
    }

    private var k = 400f
    private var zeta = 0.8f
    /** A flick upward to carry into the next morph (px/s, negative = up). */
    private var flingVy = 0f
    /** The mode before the current morph (for arrival and leaving kicks). */
    private var prevMode = Mode.IDLE

    /**
     * Drives the split bubble's liquid appear (capsule bulge -> neck stretch -> elastic snap -> bounce),
     * flow-back disappear (flows along concave neck into a swelling capsule), and task-end shrink
     * (shrinks into itself and is absorbed) from the shared spring system with full interruptibility.
     */
    private fun syncBubbleSprings(show: Boolean, stiffness: Float, isClose: Boolean = false) {
        val b = bubble
        val curDrawn = drawnBubble
        val wasShowing = t(7) > 0.5f
        val targetD = bubbleD(b ?: curDrawn)
        if (show && b != null) {
            val swappedKey = curDrawn != null && curDrawn.key != b.key && v(7) > 0.35f
            drawnBubble = b
            bubbleEnding = false
            if (!wasShowing) {
                bubbleAbsorbKicked = false
                bubbleDetachedKicked = false
                // Fresh pop-out starts nestled inside the capsule's right semicircle;
                // mid-animation reversals continue seamlessly from current position & velocity.
                if (v(7) <= 0.02f && v(12) <= 0.02f) {
                    springs[8].snap(targetD * 0.42f)
                    springs[12].snap(0f)
                }
                if (animScale() > 0f && mode == Mode.COMPACT && v(0) > dpf(40f)) {
                    springs[0].kick(dpf(38f))
                }
            } else if (swappedKey && animScale() > 0f) {
                springs[8].kick(dpf(34f))
                springs[14].kick(0.95f)
            }
            val bZeta = (HaloTheme.DAMP_GROW + motionBounce).coerceIn(0.32f, 0.78f)
            val splitZeta = (HaloTheme.DAMP_GROW + motionBounce - 0.04f).coerceIn(0.30f, 0.72f)
            springs[7].to(1f, stiffness * 1.15f, 0.84f)
            springs[8].to(targetD, stiffness * 1.05f, bZeta)
            springs[12].to(1f, stiffness * 0.92f, splitZeta)
        } else {
            if (curDrawn != null) {
                if (wasShowing) {
                    bubbleAbsorbKicked = false
                    bubbleDetachedKicked = false
                }
                val shrinkingEnd = !isClose && mode == Mode.COMPACT && b == null
                bubbleEnding = shrinkingEnd
                val endZeta = (HaloTheme.DAMP_SHRINK + motionBounce).coerceIn(0.38f, 0.86f)
                if (shrinkingEnd) {
                    springs[7].to(0f, stiffness * 1.1f, 0.88f)
                    springs[8].to(dpf(2f), stiffness * 1.15f, 0.78f)
                    springs[12].to(0f, stiffness * 0.95f, endZeta)
                } else {
                    springs[7].to(0f, stiffness * 0.92f, 0.88f)
                    springs[8].to(targetD * 0.54f, stiffness, endZeta)
                    springs[12].to(0f, stiffness * 1.05f, endZeta)
                }
            } else {
                bubbleEnding = false
                springs[7].to(0f, stiffness, 0.88f)
                springs[8].to(targetD * 0.45f, stiffness, 0.82f)
                springs[12].to(0f, stiffness, 0.82f)
            }
            if (bubblePressed) {
                bubblePressed = false
                springs[14].to(1f, stiffness, 0.65f)
            }
        }
    }

    private fun bubbleOnly() {
        val show = bubble != null && mode == Mode.COMPACT
        val before = t(7)
        val beforeD = t(8)
        val beforeSplit = t(12)
        syncBubbleSprings(show, k)
        val wantsBeat = (content is Content.Music && mode != Mode.PANEL && mode != Mode.HIDDEN) ||
            (mode == Mode.COMPACT && bubble?.kind == BubbleKind.MUSIC && bubble?.active == true)
        if (!wantsBeat || isRecordingLight()) {
            Beat.ensure(context, false)
        } else if (mode == Mode.COMPACT && bubble?.kind == BubbleKind.MUSIC && bubble?.active == true && screenActive && !lowPower) {
            Beat.ensure(context, true)
        }
        if (needsTicker()) {
            removeCallbacks(ticker)
            postDelayed(ticker, 500L)
        }
        val changed = before != t(7) || abs(beforeD - t(8)) > 0.5f || beforeSplit != t(12) ||
            !springs[0].atRest || !springs[7].atRest || !springs[8].atRest || !springs[12].atRest || !springs[14].atRest
        if (changed) {
            updateTouchArea()
            if (animScale() <= 0f || !isAttachedToWindow) {
                springs[7].snap(t(7))
                springs[8].snap(t(8))
                springs[12].snap(t(12))
                springs[14].snap(1f)
                if (bubble == null) {
                    drawnBubble = null
                    bubbleEnding = false
                }
                updateClip()
                syncLiveMediaPlayback()
                invalidate()
            } else {
                updateClip()
                syncLiveMediaPlayback(settled = false, animatingNow = true)
                startFrames()
            }
        } else {
            invalidate()
        }
    }

    /** Engages the shape, bubble, and chrome springs to shrink smoothly into the camera with a small bounce. */
    private fun fireCloseSnap(useFling: Boolean) {
        val scale = animScale()
        startW[0] = v(0)
        startW[1] = v(1)
        shadowFrom = shadowCur
        shadowTo = 0f
        glassFrom = glassCur
        glassTo = 0f
        edgeFrom = edgeCur
        edgeTo = 0f
        // Pace large cards/panels gently so tall shapes shrink smoothly instead of slamming shut,
        // while keeping compact pills snappy and preserving the small settle bounce into the camera.
        val closeK = when (closePrevMode) {
            Mode.PANEL -> k * 0.68f
            Mode.EXPANDED -> k * 0.80f
            else -> k
        }
        val zW = max(zeta, 0.66f)
        val zH = max(zeta, 0.62f)
        val zY = max(zeta, 0.64f)
        morphSpring.snap(0f)
        morphPeak = 0f
        morphSpring.to(1f, closeK, zH)
        springs[0].to(closeW, closeK, zW)
        springs[1].to(closeH, closeK * 1.1f, zH)
        springs[2].to(closeR, closeK, zH)
        springs[3].to(closeA, closeK * 0.9f, 0.92f)
        springs[6].to(closeCy, closeK, zY)
        springs[10].to(anchorXFor(mode), closeK, zW)
        springs[11].to(0f, closeK * 0.55f, 1f)
        springs[13].to(0f, closeK * 0.55f, 1f)
        syncBubbleSprings(show = false, stiffness = closeK, isClose = true)
        if (scale > 0f) {
            if (useFling && flingVy != 0f) {
                springs[6].kick(flingVy)
                springs[1].kick(-v(1) * 1.6f)
                flingVy = 0f
            } else if (closePrevMode == Mode.COMPACT) {
                // Leaving: a quick lively bulge, then it tucks cleanly back into the lens.
                springs[0].kick(v(0) * 1.4f)
            } else if (closePrevMode == Mode.PANEL || closePrevMode == Mode.EXPANDED) {
                // Subtle anticipation breath before the card shrinks smoothly into the camera.
                springs[0].kick(dpf(45f))
                springs[1].kick(dpf(32f))
            }
        }
        prevMode = mode
        updateTouchArea()
    }

    /**
     * Drives shape, video, content, shadow, glass, and bubble from the same spring system.
     * Preserves Halo's bouncy high-energy springs while sequencing open (shape first, content
     * right after) and close (content exits first, then pill snaps back into the camera).
     */
    private fun animateTo(w: Float, h: Float, r: Float, a: Float, glass: Float, shadow: Float, edge: Float, cy: Float, grow: Boolean) {
        // Any new transition cancels a deferred first-layout spring start from an earlier panel open.
        cancelPendingSpringStart()
        val scale = animScale()
        // Snappier and bouncier: a quick lively overshoot opening, and a
        // small settle-bounce closing too, so nothing ever feels stiff.
        // Quick moments (system capsules) snap out a little faster still.
        val base = (if (content is Content.Popup && mode == Mode.COMPACT) HaloTheme.STIFF_MOMENT else HaloTheme.STIFF) * motionSpeed
        k = if (scale <= 0f) base else base / (scale * scale)
        zeta = ((if (grow) HaloTheme.DAMP_GROW else HaloTheme.DAMP_SHRINK) + motionBounce).coerceIn(0.28f, 0.95f)
        val willAnimate = scale > 0f && isAttachedToWindow
        val d = idleD()
        // First-ever appearance grows out of the exact camera circle (never 0x0).
        // Mid-animation events NEVER snap: they continue from current position and velocity.
        if (springs[0].value == 0f && springs[1].value == 0f && swapFrom == null) {
            springs[0].snap(d)
            springs[1].snap(d)
            springs[2].snap(d / 2f)
        }
        if (springs[6].value == 0f) springs[6].snap(anchorY())
        // Swapping with the bubble: the new pill (or card) starts as the bubble,
        // right where it was, and springs out; the new bubble pops up from small.
        swapFrom?.let { sf ->
            swapFrom = null
            springs[0].snap(sf[1])
            springs[1].snap(sf[1])
            springs[2].snap(sf[1] / 2f)
            springs[10].snap(sf[0])
            springs[7].snap(0f)
            springs[8].snap(sf[1] * 0.38f)
            springs[12].snap(0f)
            springs[14].snap(1f)
            bubblePressed = false
            bubbleAbsorbKicked = false
            bubbleDetachedKicked = false
            if (mode != Mode.COMPACT) {
                drawnBubble = null
                bubbleEnding = false
            }
        }
        if (springs[10].value == 0f) springs[10].snap(notchCx())

        // On close (active pill/card -> IDLE/HIDDEN): let outgoing content leave FIRST,
        // then snap the pill back into the camera circle. If the user swiped up (flingVy),
        // launch immediately while clearing content over the first couple of frames.
        if (idleLike(mode) && willAnimate && outgoing != null && outgoing?.visibility == View.VISIBLE && outgoingStartAlpha > 0.01f && !idleLike(prevMode)) {
            closeW = w
            closeH = h
            closeR = r
            closeA = a
            closeCy = cy
            if (!pendingClose) {
                closePrevMode = prevMode
                closeExit = 0f
                pendingClose = true
                if (flingVy != 0f) {
                    closeSnapFired = true
                    closeFast = true
                    fireCloseSnap(useFling = true)
                } else {
                    closeSnapFired = false
                    closeFast = false
                }
            } else if (closeSnapFired) {
                fireCloseSnap(useFling = false)
            }
            updateTouchArea()
            updateClip()
            syncLiveMediaPlayback(settled = false, animatingNow = true)
            startFrames()
            return
        }

        // Any active transition (or close without visible outgoing content) cancels close lead.
        pendingClose = false
        closeSnapFired = false
        closeFast = false

        startW[0] = v(0)
        startW[1] = v(1)
        shadowFrom = shadowCur
        shadowTo = shadow
        glassFrom = glassCur
        glassTo = glass
        edgeFrom = edgeCur
        edgeTo = edge
        val nearCamera = v(0) <= d + dpf(12f) && v(1) <= d + dpf(12f)
        morphFromIdle = (idleLike(prevMode) || nearCamera) && !idleLike(mode) && !morphHasOutgoing

        // Same size, new content (a new song, the next notification): a little
        // jelly squish so the change is felt, then it settles back.
        val sameSize = abs(w - t(0)) < dpf(4f) && abs(h - t(1)) < dpf(4f) && w > dpf(60f)
        if (sameSize && springs[0].atRest && springs[1].atRest && scale > 0f) {
            springs[0].kick(w * 1.5f)
            springs[1].kick(-h * 1.25f)
        }
        // Opening: width leads height. Closing: height leads width. Both read as one organic motion.
        // Pace large panel/card collapses gently so shrinking back to pill size feels fluid, not abrupt.
        val shapeK = if (!grow && prevMode == Mode.PANEL) k * 0.80f else if (!grow && prevMode == Mode.EXPANDED) k * 0.88f else k
        springs[0].to(w, if (grow) shapeK * 1.15f else shapeK, if (idleLike(mode)) max(zeta, 0.66f) else zeta)
        springs[1].to(h, if (grow) shapeK else shapeK * 1.12f, if (grow) zeta else max(zeta, 0.62f))
        springs[2].to(r, shapeK, zeta)
        // Overall alpha shares the exact same spring stiffness as shape.
        springs[3].to(a, shapeK, 0.92f)
        springs[6].to(cy, shapeK, if (grow) zeta else max(zeta, 0.64f))
        springs[10].to(anchorXFor(mode), shapeK, zeta)
        // Master progress spring stepped with the exact same stiffness and bouncy damping.
        morphSpring.snap(0f)
        morphPeak = 0f
        morphSpring.to(1f, shapeK, zeta)
        if (scale > 0f) {
            // Swiped away: it carries the flick up into the camera.
            if (flingVy != 0f) {
                springs[6].kick(flingVy)
                springs[1].kick(-v(1) * 1.6f)
                flingVy = 0f
            } else if (grow && idleLike(prevMode) && mode == Mode.COMPACT) {
                // Arriving: it drops out of the camera and stretches, then settles.
                springs[6].kick(dpf(150f))
                springs[1].kick(h * 2.2f)
            } else if (!grow && idleLike(mode) && prevMode == Mode.COMPACT) {
                // Leaving: a quick bulge, then it tucks back into the lens.
                springs[0].kick(v(0) * 1.6f)
            }
            // One kick per change (later resizes don't repeat it).
            prevMode = mode
        }
        // Smooth, responsive cover and music backdrop cross-fade on the shared spring loop.
        springs[11].to(coverTarget(), k * 0.45f, 1f)
        springs[13].to(musicOverlayTarget(), k * 0.45f, 1f)
        val show = bubble != null && mode == Mode.COMPACT
        syncBubbleSprings(show = show, stiffness = k, isClose = idleLike(mode))
        updateTouchArea()

        if (!willAnimate) {
            if (panelBackdropHold) {
                panelBackdropHold = false
                ownerCrossfadeAnim?.cancel()
                ownerCrossfade = 1f
                backdropOwner = if (mode == Mode.PANEL) BackdropOwner.PANEL else BackdropOwner.ISLAND
            }
            for (s in springs) s.snap(s.target)
            springs[14].snap(1f)
            if (!show) {
                drawnBubble = null
                bubbleEnding = false
            }
            morphSpring.snap(1f)
            morphPeak = 1f
            shadowCur = shadowTo
            glassCur = glassTo
            edgeCur = edgeTo
            removeOutgoingNow()
            computeLiquid()
            liquidContent()
            Choreographer.getInstance().removeFrameCallback(frameCallback)
            animating = false
            onSettled()
            invalidate()
            return
        }
        if (contentMorphActive) applyMorphContent(0f, 0f)
        updateClip()
        syncLiveMediaPlayback(settled = false, animatingNow = true)
        // When opening the notification panel, wait for its first layout pass to complete before
        // stepping Choreographer so zero opening frames are skipped even with 30+ notifications.
        if (mode == Mode.PANEL && !panelQuiet && slot != null) {
            startFramesAfterFirstLayout()
        } else {
            startFrames()
        }
    }

    private fun cancelPendingSpringStart() {
        pendingSpringListener?.let { l ->
            if (viewTreeObserver.isAlive) viewTreeObserver.removeOnPreDrawListener(l)
        }
        pendingSpringListener = null
    }

    private fun startFramesAfterFirstLayout() {
        cancelPendingSpringStart()
        if (!isAttachedToWindow || !viewTreeObserver.isAlive) {
            startFrames()
            return
        }
        Choreographer.getInstance().removeFrameCallback(frameCallback)
        animating = true
        lastFrameNanos = 0L
        val listener = object : android.view.ViewTreeObserver.OnPreDrawListener {
            override fun onPreDraw(): Boolean {
                if (pendingSpringListener === this) pendingSpringListener = null
                if (viewTreeObserver.isAlive) viewTreeObserver.removeOnPreDrawListener(this)
                lastFrameNanos = 0L
                Choreographer.getInstance().removeFrameCallback(frameCallback)
                Choreographer.getInstance().postFrameCallback(frameCallback)
                return true
            }
        }
        pendingSpringListener = listener
        viewTreeObserver.addOnPreDrawListener(listener)
        invalidate()
    }

    private fun startFrames() {
        cancelPendingSpringStart()
        if (!animating) {
            animating = true
            lastFrameNanos = 0L
            Choreographer.getInstance().postFrameCallback(frameCallback)
        } else {
            Choreographer.getInstance().removeFrameCallback(frameCallback)
            Choreographer.getInstance().postFrameCallback(frameCallback)
        }
    }

    private fun onFrame(nanos: Long) {
        val dt = if (lastFrameNanos == 0L) 1f / 60f else (nanos - lastFrameNanos) / 1e9f
        lastFrameNanos = nanos
        var moving = false

        // Close-first choreography: fade outgoing content smoothly first, then shrink card + wallpaper together.
        if (pendingClose) {
            val durBase = if (closeFast) 0.048f else 0.095f
            val scale = animScale().coerceAtLeast(0.1f)
            val exitDur = (durBase * scale / kotlin.math.sqrt(motionSpeed)).coerceIn(0.036f, 0.18f)
            closeExit = (closeExit + dt / exitDur).coerceAtMost(1f)
            outgoing?.let { o ->
                val e = closeExit.coerceIn(0f, 1f)
                val smoothOut = 1f - e * e * (3f - 2f * e)
                o.alpha = outgoingStartAlpha * smoothOut
                val sc = 1f - 0.08f * e
                o.scaleX = sc
                o.scaleY = sc
                if (v(0) >= 1f && v(1) >= 1f) {
                    val oCx = if (o.width > 1) o.left + o.width / 2f else (o.layoutParams as? LayoutParams)?.let { it.leftMargin + outW / 2f } ?: 0f
                    val oCy = if (o.height > 1) o.top + o.height / 2f else (o.layoutParams as? LayoutParams)?.let { it.topMargin + outH / 2f } ?: 0f
                    o.translationY = v(6) - oCy - dpf(6f) * e
                    o.translationX = clampCx(v(10), v(0)) - oCx
                }
            }
            if (closeExit >= 0.65f && !closeSnapFired) {
                closeSnapFired = true
                fireCloseSnap(useFling = false)
            }
            if (closeExit >= 1f) {
                outgoing?.let { o ->
                    o.alpha = 0f
                    o.visibility = View.INVISIBLE
                }
                pendingClose = false
            } else {
                moving = true
            }
        }

        for (s in springs) if (s.step(dt)) moving = true
        if (morphSpring.step(dt)) moving = true
        if (stepPanelDismisses(dt)) moving = true
        if (stepInlineReply(dt)) moving = true

        // Liquid split bubble milestones driven directly on the shared spring (no separate timers).
        val activeB = activeBubble()
        if (activeB != null && animScale() > 0f && mode == Mode.COMPACT) {
            val spNow = v(12)
            // 1. Elastic snap recoil right as the stretching neck detaches.
            if (!bubbleDetachedKicked && t(12) > 0.5f && springs[12].velocity > 0f && spNow >= 0.80f) {
                bubbleDetachedKicked = true
                springs[8].kick(dpf(34f))
                springs[0].kick(-dpf(18f))
                moving = true
            }
            // 2. Capsule absorption swell as the bubble flows back or shrinks into the pill.
            if (!bubbleAbsorbKicked && t(12) <= 0.1f && springs[12].velocity < 0f && spNow <= 0.36f) {
                bubbleAbsorbKicked = true
                val swell = if (bubbleEnding) 0.72f else 1f
                springs[0].kick(dpf(38f) * swell)
                springs[1].kick(dpf(22f) * swell)
                moving = true
            }
        }
        if (bubble == null && drawnBubble != null && t(7) <= 0.01f && v(7) <= 0.015f && v(12) <= 0.02f) {
            drawnBubble = null
            bubbleEnding = false
        }

        val mp = morphSpring.value
        if (mp > morphPeak) morphPeak = mp
        val mpc = morphPeak.coerceIn(0f, 1f)
        shadowCur = shadowFrom + (shadowTo - shadowFrom) * mpc
        glassCur = glassFrom + (glassTo - glassFrom) * mpc
        edgeCur = edgeFrom + (edgeTo - edgeFrom) * mpc

        if (contentMorphActive) {
            applyMorphContent(mp, mpc)
        }
        slot?.let { s ->
            if (mode == Mode.PANEL && !contentMorphActive) {
                val sTop = if (s.height > 1) s.top.toFloat()
                else (s.layoutParams as? LayoutParams)?.topMargin?.toFloat() ?: (t(6) - t(1) / 2f)
                s.translationY = (v(6) - v(1) / 2f) - sTop
            } else {
                s.translationY = v(6) - t(6)
            }
            val sCx = if (s.width > 1) s.left + s.width / 2f
            else (s.layoutParams as? LayoutParams)?.let { it.leftMargin + it.width / 2f }
                ?: clampCx(t(10), t(0), forTarget = true)
            s.translationX = clampCx(v(10), v(0)) - sCx
        }
        computeLiquid()
        liquidContent()
        if (!pendingClose && !(contentMorphActive && morphHasOutgoing)) fitOutgoing()
        updateClip()
        // While closing the panel back to a compact pill or shorter card, hold PANEL media until
        // the shape has shrunk near pill size, then crossfade cleanly to the ISLAND source.
        if (panelBackdropHold && !idleLike(mode) && v(1) >= 1f) {
            val handoffH = if (mode == Mode.COMPACT) compactH() + dpf(32f) else max(compactH() + dpf(32f), t(1) + dpf(24f))
            if (v(1) <= handoffH) {
                handoffPanelBackdropToIsland(animate = true)
            }
        }
        if (moving) {
            Choreographer.getInstance().postFrameCallback(frameCallback)
        } else {
            animating = false
            lastFrameNanos = 0L
            onSettled()
        }
        invalidate()
    }

    private fun onSettled() {
        pendingClose = false
        closeSnapFired = false
        closeFast = false
        contentMorphActive = false
        morphHasOutgoing = false
        morphSpring.snap(1f)
        morphPeak = 1f
        shadowCur = shadowTo
        glassCur = glassTo
        edgeCur = edgeTo
        removeOutgoingNow()
        if (bubble == null && v(7) <= 0.02f) {
            drawnBubble = null
            bubbleEnding = false
            bubblePressed = false
            springs[14].snap(1f)
        }
        if (activePanelDismisses.isNotEmpty()) commitAllPanelDismissesNow()
        activeInlineReply?.let { st ->
            if (st.closing) finalizeInlineReplyNow(restoreReplyBarFade = true, resizeAfter = true)
        }
        applyDeferredPanelSlotHeight()
        slot?.let { s ->
            s.alpha = 1f
            s.scaleX = 1f
            s.scaleY = 1f
            val sCx = if (s.width > 1) s.left + s.width / 2f
            else (s.layoutParams as? LayoutParams)?.let { it.leftMargin + it.width / 2f }
                ?: clampCx(t(10), t(0), forTarget = true)
            s.translationX = clampCx(v(10), v(0)) - sCx
            s.translationY = 0f
            s.getChildAt(0)?.let { root ->
                root.translationY = 0f
                root.scaleX = 1f
                root.scaleY = 1f
            }
        }
        for (i in 0 until cascadeViews.size) {
            val c = cascadeViews[i]
            c.alpha = 1f
            c.translationY = 0f
            c.scaleX = 1f
            c.scaleY = 1f
        }
        cascadeViews.clear()
        revealed = true
        if (panelBackdropHold) {
            if (mode == Mode.PANEL) {
                panelBackdropHold = false
                ownerCrossfadeAnim?.cancel()
                ownerCrossfade = 1f
                backdropOwner = BackdropOwner.PANEL
            } else if (idleLike(mode)) {
                panelBackdropHold = false
                ownerCrossfadeAnim?.cancel()
                ownerCrossfade = 1f
                backdropOwner = BackdropOwner.ISLAND
            } else {
                handoffPanelBackdropToIsland(animate = animScale() > 0f && isAttachedToWindow)
            }
        }
        updateClip()
        syncLiveMediaPlayback(settled = true)
    }

    private val touchRect = RectF()

    private fun updateTouchArea() {
        if (mode == Mode.HIDDEN || (t(3) <= 0f && mode != Mode.IDLE)) {
            host.setTouchArea(null)
            return
        }
        pillRect(t(0), t(1), t(6), touchRect, t(10), forTarget = true)
        if (t(7) > 0.5f) {
            val d = t(8)
            touchRect.right = bubbleCenterX(t(0), d, t(10), forTarget = true) + d / 2f
        }
        // Comfortable fingertip touch margins on Android so tapping the camera circle or swiping music/alerts is effortless.
        val extra = when {
            mode == Mode.IDLE -> dpf(12f)
            content is Content.Note -> dpf(16f)
            content is Content.Music && mode == Mode.COMPACT -> dpf(18f)
            mode == Mode.COMPACT -> dpf(10f)
            geometry.isLandscape -> dpf(6f)
            else -> dpf(2f)
        }
        val bottomExtra = if (geometry.isLandscape && (mode == Mode.COMPACT || mode == Mode.PANEL || mode == Mode.EXPANDED)) {
            max(extra, dpf(12f))
        } else {
            extra
        }
        host.setTouchArea(
            Rect(
                max(0f, touchRect.left - extra).toInt(),
                max(0f, touchRect.top - extra).toInt(),
                min(geometry.screenW.toFloat(), touchRect.right + extra).toInt(),
                min(geometry.screenH.toFloat(), touchRect.bottom + bottomExtra).toInt(),
            ),
        )
    }

    // =====================================================================
    // Drawing (no allocations per frame)
    // =====================================================================

    /**
     * Computes ONE canonical card shape ([cardRect], [cardR], [cardClipPath]) plus the liquid split
     * bubble geometry ([bubbleShapeRect], [bubblePath], [bubbleNeckActive], [combinedClipPath],
     * [combinedRect]) shared by every backdrop layer (fill, wallpaper, GIF, live video, music cover,
     * music tint, ambient wave, and glass rim). No layer can ever be narrower or misaligned.
     */
    private fun computeCardGeometry(hasLiveVideo: Boolean): Boolean {
        if (v(0) < 1f || v(1) < 1f) return false
        computeLiquid()
        val w = v(0) * lqW
        val h = v(1) * lqH
        pillRect(w, h, v(6), cardRect)
        if (!animating || hasLiveVideo) {
            cardRect.set(
                cardRect.left.roundToInt().toFloat(),
                cardRect.top.roundToInt().toFloat(),
                cardRect.right.roundToInt().toFloat(),
                cardRect.bottom.roundToInt().toFloat(),
            )
        }
        cardR = min(max(v(2), 0f), min(cardRect.width(), cardRect.height()) / 2f)
        rect.set(cardRect)
        cardClipPath.reset()
        if (liquidBent() && !hasLiveVideo) {
            cardClipPath.set(liquidPath(cardRect, cardR))
        } else {
            cardClipPath.addRoundRect(cardRect, cardR, cardR, android.graphics.Path.Direction.CW)
        }
        computeBubbleState(cardRect, cardR, v(3).coerceIn(0f, 1f))
        combinedClipPath.reset()
        if (bubbleVisible) {
            if (bubbleNeckActive) {
                combinedClipPath.set(cardClipPath)
                combinedClipPath.op(neckPath, android.graphics.Path.Op.UNION)
                combinedClipPath.op(bubblePath, android.graphics.Path.Op.UNION)
            } else {
                combinedClipPath.set(cardClipPath)
                combinedClipPath.addPath(bubblePath)
            }
        } else {
            combinedClipPath.set(cardClipPath)
        }
        return true
    }

    /**
     * Computes the split bubble's live position, elastic droplet stretch, press squish, liquid
     * metaball neck, content fade order, and union bounds against [baseRect] (zero allocations).
     */
    private fun computeBubbleState(baseRect: RectF, baseR: Float, a: Float) {
        val b = activeBubble()
        val g = growth()
        val ba = if (b != null) (v(7) * a * g).coerceIn(0f, 1f) else 0f
        val rawD = v(8)
        val sp = (v(12) * g).coerceIn(-0.15f, 1.38f)
        bubbleAlphaCur = ba
        bubbleNeckActive = false
        if (b == null || ba <= 0.01f || rawD <= 1.5f || sp <= 0.01f || baseRect.width() < 2f || baseRect.height() < 2f) {
            bubbleVisible = false
            bubbleContentAlpha = 0f
            bubbleShapeRect.setEmpty()
            bubblePath.reset()
            combinedRect.set(baseRect)
            return
        }
        val rBase = rawD / 2f
        val pressSc = v(14).coerceIn(0.76f, 1.14f)
        val fullGap = bubbleGap(b)
        // Anchor Y to the top capsule strip so expanding into a tall card pulls the bubble
        // cleanly sideways into the top-right curve rather than plunging down the card side.
        val topCapHalf = max(baseR, min(compactH() / 2f, baseRect.height() / 2f))
        val by = if (baseRect.height() > compactH() + dpf(4f)) {
            baseRect.top + topCapHalf
        } else {
            baseRect.centerY()
        }
        val r1 = min(baseR, min(baseRect.width(), baseRect.height()) / 2f).coerceAtLeast(1f)
        val fromX = baseRect.right - min(r1, rBase) - dpf(1f)
        val targetBx = min(
            baseRect.right + fullGap + rBase,
            geometry.screenW - safeMarginRight() - rBase,
        )
        // Elastic area-conserving droplet stretch while pulling out on the neck or snapping back
        // (task-ending shrink stays circular so it shrinks cleanly into itself).
        val stretchAmt = if (bubbleEnding) {
            0f
        } else {
            val velStretch = (abs(springs[12].velocity) * 0.028f).coerceIn(0f, 0.14f)
            val neckStretch = if (sp in 0.05f..0.88f) {
                0.12f * kotlin.math.sin(((sp - 0.05f) / 0.83f).coerceIn(0f, 1f) * Math.PI.toFloat())
            } else {
                0f
            }
            (velStretch + neckStretch).coerceAtMost(0.18f)
        }
        val sx = 1f + stretchAmt
        val sy = 1f / kotlin.math.sqrt(sx)
        val rx = (rBase * sx * pressSc).coerceAtLeast(1f)
        val ry = (rBase * sy * pressSc).coerceAtLeast(1f)
        val bx = (fromX + (targetBx - fromX) * sp).coerceAtMost(geometry.screenW - dpf(2f) - rx)

        bubbleVisible = true
        bubbleLiveX = bx
        bubbleLiveY = by
        bubbleLiveRx = rx
        bubbleLiveRy = ry
        bubbleShapeRect.set(bx - rx, by - ry, bx + rx, by + ry)
        bubblePath.reset()
        bubblePath.addOval(bubbleShapeRect, android.graphics.Path.Direction.CW)

        // Content choreography: fade in after droplet emerges; fade out before droplet absorbs.
        val appearFade = ((sp - 0.34f) / 0.44f).coerceIn(0f, 1f)
        val disappearFade = ((sp - 0.50f) / 0.38f).coerceIn(0f, 1f)
        val rawContent = if (t(12) > 0.5f) appearFade else disappearFade
        bubbleContentAlpha = (rawContent * ba).coerceIn(0f, 1f)

        // Concave metaball neck between capsule's right semicircle and the droplet.
        val x1 = baseRect.right - r1
        val dist = bx - x1
        val edgeGap = dist - (r1 + rx)
        val maxBridgeGap = if (bubbleEnding) fullGap * 0.22f else fullGap * 0.78f
        val minDist = abs(r1 - ry) + dpf(0.8f)
        if (dist > minDist && edgeGap < maxBridgeGap) {
            val span = (r1 + rx + maxBridgeGap - minDist).coerceAtLeast(dpf(4f))
            val frac = ((dist - minDist) / span).coerceIn(0f, 1f)
            val spread = 0.86f * Math.pow((1f - frac).toDouble(), 1.25).toFloat()
            if (spread > 0.03f && metaball(x1, by, r1, bx, by, ry, spread) != null) {
                bubbleNeckActive = true
            }
        }

        combinedRect.set(baseRect)
        combinedRect.union(bubbleShapeRect)
    }

    private fun musicOverlayTarget(): Float =
        if (content is Content.Music && mode == Mode.EXPANDED) 1f else 0f

    private fun configureMusicBackdrop(info: MusicInfo) {
        val p = Prefs.get(context)
        val accent = musicTint(info)
        musicTintEnabled = p.getBoolean(Prefs.MP_TINT, true)
        if (musicTintEnabled && (musicTintShader == null || musicTintColor != accent)) {
            musicTintColor = accent
            musicTintShader = LinearGradient(
                0f, 0f, 0f, 1f,
                intArrayOf(
                    Color.argb(130, Color.red(accent), Color.green(accent), Color.blue(accent)),
                    Color.argb(55, Color.red(accent), Color.green(accent), Color.blue(accent)),
                    Color.argb(70, Color.red(accent), Color.green(accent), Color.blue(accent)),
                ),
                floatArrayOf(0f, 0.5f, 1f),
                Shader.TileMode.CLAMP,
            )
        }
        musicAmbientEnabled = p.getBoolean(Prefs.MP_AMBIENT, true) && !lowPower
        musicWave.color = lighten(accent)
        musicWave.playing = info.playing && screenActive && !lowPower && mode == Mode.EXPANDED
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val a = v(3).coerceIn(0f, 1f)
        if (a <= 0.01f || v(0) < 1f || v(1) < 1f) return
        val hasLiveVideo = isVideoHostReady() && (videoHost?.alpha ?: 0f) > 0.01f
        if (!computeCardGeometry(hasLiveVideo)) return
        val r = cardR

        val shadow = shadowCur.coerceIn(0f, 1f)
        // Outer drop shadow draws outside the card clip; keep the shadow caster inset by 0.5px
        // when settled so zero dark anti-aliased fringe leaks outside the unified card path.
        if (shadow > 0.02f && !animating && !bubbleVisible) {
            fillPaint.color = Color.argb((255 * a).toInt(), 0, 0, 0)
            fillPaint.setShadowLayer(dpf(22f), 0f, dpf(8f), Color.argb((150 * shadow * a).toInt(), 0, 0, 0))
            shadowCasterRect.set(cardRect)
            shadowCasterRect.inset(0.5f, 0.5f)
            val sr = (r - 0.5f).coerceAtLeast(0f)
            canvas.drawRoundRect(shadowCasterRect, sr, sr, fillPaint)
            fillPaint.clearShadowLayer()
        } else {
            fillPaint.clearShadowLayer()
            if (shadow > 0.02f) {
                for (i in 1..3) {
                    val g = dpf(5f) * i
                    shadowRect.set(cardRect.left - g * 0.6f, cardRect.top + g * 0.4f, cardRect.right + g * 0.6f, cardRect.bottom + g * 1.3f)
                    shadowPaint.color = Color.argb((34 * shadow * a / i).toInt(), 0, 0, 0)
                    canvas.drawRoundRect(shadowRect, r + g, r + g, shadowPaint)
                    if (bubbleVisible) {
                        val bShadowA = (34 * shadow * a * bubbleAlphaCur / i).toInt()
                        if (bShadowA > 0) {
                            shadowPaint.color = Color.argb(bShadowA, 0, 0, 0)
                            shadowRect.set(
                                bubbleShapeRect.left - g * 0.5f,
                                bubbleShapeRect.top + g * 0.35f,
                                bubbleShapeRect.right + g * 0.5f,
                                bubbleShapeRect.bottom + g * 1.15f,
                            )
                            canvas.drawOval(shadowRect, shadowPaint)
                        }
                    }
                }
            }
        }
    }

    private fun hasActiveMediaBackdrop(hasLiveVideo: Boolean): Boolean {
        if (hasLiveVideo) return true
        return if (backdropOwner == BackdropOwner.PANEL) {
            panelPic != null || panelAnim != null
        } else {
            islandPic != null || islandAnim != null || (content is Content.Siphon && (panelPic != null || panelAnim != null))
        }
    }

    override fun dispatchDraw(canvas: Canvas) {
        val vh = videoHost
        val a = v(3).coerceIn(0f, 1f)
        val vhCanAttach = vh != null &&
            vh.visibility == View.VISIBLE &&
            videoOutlineValid &&
            !videoClipRect.isEmpty &&
            videoClipRect.width() >= 2f &&
            videoClipRect.height() >= 2f &&
            a > 0.01f
        val hasLiveVideo = vhCanAttach && isVideoHostReady() && (vh?.alpha ?: 0f) > 0.01f

        // ONE unified backdrop container clipped by ONE shared combinedClipPath (capsule + neck +
        // bubble) with identical float bounds: dark fill, wallpaper/poster/GIF, live video, music
        // cover blur, music tint, ambient wave, bubble visuals, and Liquid Glass rim stay continuous
        // with zero seams or frozen posters beside a playing live video pill.
        lastDrawPaintedPoster = false
        if (a > 0.01f && computeCardGeometry(hasLiveVideo)) {
            syncBubbleVideoLogger()
            val glass = glassCur.coerceIn(0f, 1f)
            val fillAlpha = 255 - (80 * glass).toInt()
            fillPaint.clearShadowLayer()
            fillPaint.color = Color.argb((fillAlpha * a).toInt(), (16 * glass).toInt(), (16 * glass).toInt(), (20 * glass).toInt())
            val backdropBounds = if (bubbleVisible && backdropOwner != BackdropOwner.PANEL) combinedRect else cardRect

            val bgSave = canvas.save()
            canvas.clipPath(combinedClipPath)

            // 1. Base dark fill continuously across capsule, neck, and bubble.
            canvas.drawRect(backdropBounds, fillPaint)

            // 2. Island/panel picture, GIF, or loading poster continuous across combined bounds.
            frameFor()
            drawPicture(canvas, cardR, a, backdropBounds)

            // 3. Live video surface (never resized; clipped to combinedClipPath across capsule+neck+bubble).
            if (vhCanAttach && vh != null) {
                drawChild(canvas, vh, drawingTime)
            }

            // 4. Blurred music album cover wash over live video when live video is playing.
            if (hasLiveVideo && backdropOwner != BackdropOwner.PANEL) {
                drawMusicCoverOverlay(canvas)
            }

            // 5 & 6. Expanded music accent tint + ambient wave over exact full cardRect bounds.
            drawMusicBackdropOverlay(canvas, a)

            // 7. Split bubble task visuals (album art, equaliser, breathing red dot, progress rings, icons).
            if (bubbleVisible) {
                drawBubbleContent(canvas, hasLiveVideo)
            }

            // 8. Liquid Glass sheen and rim (single unified contour rim when neck is connected;
            //    individual inset Liquid Glass rims when detached so zero seams cross the neck).
            if (bubbleVisible && bubbleNeckActive) {
                drawConnectedGlassRim(canvas, hasLiveVideo)
            } else {
                drawForegroundChrome(canvas, hasLiveVideo)
                if (bubbleVisible) drawBubbleGlassRim(canvas, a, hasLiveVideo)
            }

            canvas.restoreToCount(bgSave)

            // 9. Crisp floating count badge on top-right shoulder of the bubble (never clipped).
            if (bubbleVisible) {
                drawBubbleBadge(canvas)
            }

            if (mode == Mode.IDLE && previewing()) {
                previewPaint.color = Colors.INK
                val inset = previewPaint.strokeWidth / 2f
                canvas.drawCircle(cardRect.centerX(), cardRect.centerY(), min(cardRect.width(), cardRect.height()) / 2f + inset, previewPaint)
            }
        } else {
            bubbleVisible = false
            syncBubbleVideoLogger()
        }

        for (i in 0 until childCount) {
            val child = getChildAt(i)
            if (child !== vh && (child.visibility == View.VISIBLE || child.animation != null)) {
                drawChild(canvas, child, drawingTime)
            }
        }
    }

    /** Draws music accent tint and ambient audio waves inside the unified clipped card container. */
    private fun drawMusicBackdropOverlay(canvas: Canvas, a: Float) {
        val mMix = v(13).coerceIn(0f, 1f)
        if (mMix <= 0.01f || backdropOwner == BackdropOwner.PANEL) return
        val grow = growth()
        val f = a * grow * mMix
        if (f <= 0.01f) return
        if (musicTintEnabled) {
            val sh = musicTintShader
            if (sh != null) {
                musicTintMatrix.reset()
                musicTintMatrix.setScale(1f, cardRect.height())
                musicTintMatrix.postTranslate(0f, cardRect.top)
                sh.setLocalMatrix(musicTintMatrix)
                musicTintPaint.shader = sh
                musicTintPaint.alpha = (255 * f).toInt().coerceIn(0, 255)
                canvas.drawRect(cardRect, musicTintPaint)
            }
        }
        if (musicAmbientEnabled && !lowPower && !isRecordingLight()) {
            val allowWave = screenActive && mode == Mode.EXPANDED && content is Content.Music && animScale() > 0f
            val needsNext = musicWave.drawInRect(canvas, cardRect, dpf(96f), f, animate = allowWave)
            if (needsNext && !animating) postInvalidateOnAnimation()
        }
    }

    private fun drawMusicCoverOverlay(canvas: Canvas) {
        val a = v(3).coerceIn(0f, 1f)
        val grow = growth()
        val f = a * grow
        val mix = v(11).coerceIn(0f, 1f)
        val csh = coverShader ?: return
        val cbmp = coverBlur ?: return
        val wash = coverWash ?: return
        if (f <= 0.01f || mix <= 0.01f || cardRect.width() < 1f || cardRect.height() < 1f) return
        rect.set(cardRect)
        paintCropped(canvas, csh, cbmp, cardR, f * mix, bounds = cardRect, useSharedFrame = false)
        coverMatrix.reset()
        coverMatrix.setScale(1f, cardRect.height())
        coverMatrix.postTranslate(0f, cardRect.top)
        wash.setLocalMatrix(coverMatrix)
        washPaint.shader = wash
        washPaint.alpha = (255 * f * mix).toInt().coerceIn(0, 255)
        canvas.drawRect(cardRect, washPaint)
    }

    /**
     * Draws Liquid Glass rim and subtle glow inside the unified clipped card container using
     * exact [cardRect] bounds, with all rim strokes inset by half their width so no edge seam forms.
     */
    private fun drawForegroundChrome(canvas: Canvas, hasLiveVideo: Boolean) {
        val a = v(3).coerceIn(0f, 1f)
        if (a <= 0.01f || cardRect.width() < 1f || cardRect.height() < 1f) return
        rect.set(cardRect)
        val r = cardR
        val edge = edgeCur.coerceIn(0f, 1f)
        val mediaActive = hasActiveMediaBackdrop(hasLiveVideo)
        val grow = growth()
        val glassAmt = glassCur.coerceIn(0f, 1f)

        if ((mode != Mode.IDLE && mode != Mode.HIDDEN) || (animating && glassAmt > 0.02f && grow > 0.02f)) {
            val mediaAtten = if (hasLiveVideo) 0.22f else if (mediaActive) 0.45f else 1f
            val shine = a * grow * glassAmt * (0.6f + 0.4f * edge) * mediaAtten
            if (shine > 0.02f) drawShine(canvas, r, shine)
        } else if (edge > 0.02f) {
            edgePaint.color = Color.argb((26 * edge * a).toInt(), 255, 255, 255)
            val inset = edgePaint.strokeWidth / 2f
            rect.inset(inset, inset)
            val ir = (r - inset).coerceAtLeast(0f)
            canvas.drawRoundRect(rect, ir, ir, edgePaint)
            rect.inset(-inset, -inset)
        }

        if (glow > 0.01f && glowColor != 0 && !hasLiveVideo) {
            glowPaint.color = Color.argb((100 * glow * a).toInt(), Color.red(glowColor), Color.green(glowColor), Color.blue(glowColor))
            val inset = glowPaint.strokeWidth / 2f
            rect.inset(inset, inset)
            val ir = (r - inset).coerceAtLeast(0f)
            canvas.drawRoundRect(rect, ir, ir, glowPaint)
            rect.inset(-inset, -inset)
        }
    }

    /**
     * Draws ONE unified Liquid Glass sheen + outer contour rim around [combinedClipPath] while the
     * bubble is connected to the capsule by its liquid neck, eliminating any internal crossing seams.
     */
    private fun drawConnectedGlassRim(canvas: Canvas, hasLiveVideo: Boolean) {
        val a = v(3).coerceIn(0f, 1f)
        if (a <= 0.01f || combinedRect.width() < 2f || combinedRect.height() < 2f) return
        val edge = edgeCur.coerceIn(0f, 1f)
        val mediaActive = hasActiveMediaBackdrop(hasLiveVideo)
        val grow = growth()
        val glassAmt = max(glassCur.coerceIn(0f, 1f), 0.55f)
        val mediaAtten = if (hasLiveVideo) 0.28f else if (mediaActive) 0.50f else 1f
        val shine = (a * grow * glassAmt * (0.62f + 0.38f * edge) * mediaAtten).coerceIn(0f, 1f)
        if (shine > 0.02f) {
            val al = (255 * shine).toInt().coerceIn(0, 255)
            shineMatrix.reset()
            shineMatrix.setScale(1f, combinedRect.height())
            shineMatrix.postTranslate(0f, combinedRect.top)
            sheenShader.setLocalMatrix(shineMatrix)
            sheenPaint.shader = sheenShader
            sheenPaint.alpha = al
            canvas.drawRect(combinedRect, sheenPaint)

            // Outer half of stroke is clipped cleanly by combinedClipPath, leaving an exact
            // interior rim hugging capsule, concave neck waist, and droplet with zero seams.
            shineMatrix.reset()
            shineMatrix.setScale(combinedRect.width(), combinedRect.height())
            shineMatrix.postTranslate(combinedRect.left, combinedRect.top)
            rimShader.setLocalMatrix(shineMatrix)
            rimPaint.shader = rimShader
            rimPaint.strokeWidth = dpf(2.2f)
            rimPaint.alpha = (255 * shine * 0.88f).toInt().coerceIn(0, 255)
            canvas.drawPath(combinedClipPath, rimPaint)
        }
        if (glow > 0.01f && glowColor != 0 && !hasLiveVideo) {
            glowPaint.color = Color.argb((95 * glow * a).toInt(), Color.red(glowColor), Color.green(glowColor), Color.blue(glowColor))
            val prevW = glowPaint.strokeWidth
            glowPaint.strokeWidth = prevW * 2f
            canvas.drawPath(combinedClipPath, glowPaint)
            glowPaint.strokeWidth = prevW
        }
    }

    /** Draws matching inset Liquid Glass light on the detached split bubble. */
    private fun drawBubbleGlassRim(canvas: Canvas, a: Float, hasLiveVideo: Boolean) {
        if (!bubbleVisible || bubbleShapeRect.width() < 2f || bubbleShapeRect.height() < 2f) return
        val mediaActive = hasActiveMediaBackdrop(hasLiveVideo)
        val mediaAtten = if (hasLiveVideo) 0.32f else if (mediaActive) 0.56f else 1f
        val glassAmt = max(glassCur.coerceIn(0f, 1f), 0.55f)
        val bShine = (a * growth() * glassAmt * 0.90f * mediaAtten * bubbleAlphaCur).coerceIn(0f, 1f)
        if (bShine <= 0.02f) return
        val bPress = if (bubblePressed) pressGlow else 0f
        val br = min(bubbleLiveRx, bubbleLiveRy)
        if (GlassRim.draw(canvas, bubbleShapeRect, br, br * 0.44f, bShine * (1f + 0.35f * bPress), bPress, touchX, touchY)) return
        val al = (255 * bShine).toInt().coerceIn(0, 255)
        shineMatrix.reset()
        shineMatrix.setScale(1f, bubbleShapeRect.height())
        shineMatrix.postTranslate(0f, bubbleShapeRect.top)
        sheenShader.setLocalMatrix(shineMatrix)
        sheenPaint.shader = sheenShader
        sheenPaint.alpha = al
        canvas.drawOval(bubbleShapeRect, sheenPaint)
        val sw = dpf(1.1f)
        shineMatrix.reset()
        shineMatrix.setScale(bubbleShapeRect.width(), bubbleShapeRect.height())
        shineMatrix.postTranslate(bubbleShapeRect.left, bubbleShapeRect.top)
        rimShader.setLocalMatrix(shineMatrix)
        rimPaint.shader = rimShader
        rimPaint.strokeWidth = sw
        rimPaint.alpha = al
        bubbleRect.set(bubbleShapeRect)
        bubbleRect.inset(sw / 2f, sw / 2f)
        canvas.drawOval(bubbleRect, rimPaint)
    }

    // Shine shaders are made once in unit space and stretched to the shape each frame.
    private val sheenShader = LinearGradient(0f, 0f, 0f, 1f,
        intArrayOf(Color.argb(34, 255, 255, 255), Color.argb(10, 255, 255, 255), Color.argb(0, 255, 255, 255), Color.argb(0, 255, 255, 255), Color.argb(14, 255, 255, 255)),
        floatArrayOf(0f, 0.22f, 0.5f, 0.88f, 1f), Shader.TileMode.CLAMP)
    private val rimShader = LinearGradient(0f, 0f, 1f, 1f,
        intArrayOf(Color.argb(150, 255, 255, 255), Color.argb(26, 255, 255, 255), Color.argb(18, 255, 255, 255), Color.argb(70, 255, 255, 255)),
        floatArrayOf(0f, 0.35f, 0.65f, 1f), Shader.TileMode.CLAMP)
    private val shineMatrix = Matrix()
    private val sheenPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val rimPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE }

    private fun drawShine(canvas: Canvas, r: Float, amount: Float) {
        // The new Liquid Glass light (Android 13+), the same as the launcher's.
        if (GlassRim.draw(canvas, rect, r, min(dpf(18f), rect.height() * 0.3f), amount * (1f + 0.4f * pressGlow), pressGlow, touchX, touchY)) return
        val al = (255 * amount).toInt().coerceIn(0, 255)
        shineMatrix.reset()
        shineMatrix.setScale(1f, rect.height())
        shineMatrix.postTranslate(0f, rect.top)
        sheenShader.setLocalMatrix(shineMatrix)
        sheenPaint.shader = sheenShader
        sheenPaint.alpha = al
        canvas.drawRoundRect(rect, r, r, sheenPaint)
        val sw = dpf(1.2f)
        shineMatrix.reset()
        shineMatrix.setScale(rect.width(), rect.height())
        shineMatrix.postTranslate(rect.left, rect.top)
        rimShader.setLocalMatrix(shineMatrix)
        rimPaint.shader = rimShader
        rimPaint.strokeWidth = sw
        rimPaint.alpha = al
        rect.inset(sw / 2f, sw / 2f)
        val ir = (r - sw / 2f).coerceAtLeast(0f)
        canvas.drawRoundRect(rect, ir, ir, rimPaint)
        rect.inset(-sw / 2f, -sw / 2f)
    }

    /**
     * The user's picture, centre-cropped to the island's current shape. It
     * fades in as the pill grows out of the camera, so the idle circle stays
     * pure black. The notification center uses its own (portrait) picture.
     */
    /**
     * How far the island has grown out of the camera circle, 0..1, from
     * whichever grew more: its height or its width. Height alone failed on
     * phones whose pill is no taller than the camera circle (a big lens or a
     * small island size): the pill never counted as grown, so the picture and
     * the shine never showed there.
     */
    private fun growth(): Float {
        val d = idleD()
        val curW = if (v(0) >= 1f) v(0) * lqW else rect.width()
        val curH = if (v(1) >= 1f) v(1) * lqH else rect.height()
        if (idleLike(mode)) {
            // While closing into the camera, dissolve wallpaper and glass rim smoothly over the
            // final stretch (never pinned at 1.0 until a 6dp cliff on the last frame).
            val spanW = min(dpf(120f), max(dpf(36f), startW[0] - d))
            val spanH = min(dpf(120f), max(dpf(28f), startW[1] - d))
            val raw = max((curW - d) / spanW, (curH - d) / spanH).coerceIn(0f, 1f)
            return raw * raw * (3f - 2f * raw)
        }
        val spanW = min(dpf(68f), max(dpf(28f), t(0) - d))
        val byH = (curH - d) / max(dpf(6f), compactH() - d)
        val byW = (curW - d) / spanW
        return max(byH, byW).coerceIn(0f, 1f)
    }

    private fun paintAnimatedDrawable(canvas: Canvas, dr: android.graphics.drawable.AnimatedImageDrawable, @Suppress("UNUSED_PARAMETER") r: Float, alpha: Float, zoom: Float = 1f, useSharedFrame: Boolean = true) {
        val iw = dr.intrinsicWidth
        val ih = dr.intrinsicHeight
        if (iw <= 0 || ih <= 0) return
        val f = if (useSharedFrame && shareFrame) picFrame else cardRect
        val s = max(f.width() / iw, f.height() / ih) * zoom
        val dw = iw * s
        val dh = ih * s
        val dl = (f.centerX() - dw / 2f).toInt()
        val dt = (f.centerY() - dh / 2f).toInt()
        // Already clipped by dispatchDraw's single unified combinedClipPath.
        dr.setBounds(dl, dt, (dl + dw).toInt(), (dt + dh).toInt())
        dr.alpha = (255 * alpha).toInt().coerceIn(0, 255)
        dr.draw(canvas)
    }

    private fun drawPanelCanvasBackdrop(canvas: Canvas, r: Float, alpha: Float, posterAlpha: Float, settleZoom: Float) {
        val pDim = effectiveBackdropDim(forPanel = true)
        val anim = panelAnim?.takeIf { !lowPower && screenActive }
        if (anim != null) {
            paintAnimatedDrawable(canvas, anim, r, alpha, settleZoom, useSharedFrame = false)
            dim(canvas, r, pDim * alpha, cardRect)
            return
        }
        if (posterAlpha <= 0.01f) return
        val sh = panelShader ?: return
        val bmp = panelPic ?: return
        lastDrawPaintedPoster = true
        paintCropped(canvas, sh, bmp, r, posterAlpha, settleZoom, cardRect, useSharedFrame = false)
        dim(canvas, r, pDim * posterAlpha, cardRect)
    }

    private fun drawPicture(canvas: Canvas, r: Float, a: Float, bounds: RectF = cardRect) {
        if ((mode == Mode.IDLE || mode == Mode.HIDDEN) && !animating) return
        val grow = growth()
        val f = a * grow
        if (f <= 0.01f) return
        val settleZoom = 1f + 0.055f * (1f - grow)
        // Once the live video has rendered its first real frame and crossfaded in, STOP drawing
        // the frozen still poster underneath it (zero ghosting / double-exposure).
        val videoOwned = activeVideo(allowClosingFade = animating) != null &&
            isVideoHostReady() &&
            (videoState == LivePlaybackState.PLAYING || videoState == LivePlaybackState.PAUSED)
        val posterAlpha = if (videoOwned) f * posterFade else f

        if (backdropOwner == BackdropOwner.PANEL) {
            drawPanelCanvasBackdrop(canvas, r, f, posterAlpha, settleZoom)
            return
        }
        val handoffBlend = if (ownerCrossfade < 0.99f && ownerCrossfadeFrom == BackdropOwner.PANEL) ownerCrossfade else 1f
        if (handoffBlend < 0.99f) {
            val outF = f * (1f - handoffBlend)
            if (outF > 0.01f) {
                drawPanelCanvasBackdrop(canvas, r, outF, outF, settleZoom)
            }
        }
        val inF = f * handoffBlend
        val inPosterAlpha = posterAlpha * handoffBlend
        // Your island picture / animated GIF underneath (or panel media if Siphon is open)...
        val mix = v(11).coerceIn(0f, 1f)
        val activeGif = (islandAnim ?: if (content is Content.Siphon) panelAnim else null)?.takeIf { !lowPower && screenActive }
        if (activeGif != null) {
            paintAnimatedDrawable(canvas, activeGif, r, inF, settleZoom)
            dim(canvas, r, picDim * inF * (1f - mix), bounds)
        } else if (inPosterAlpha > 0.01f) {
            val ish = islandShader ?: if (content is Content.Siphon) panelShader else null
            val ibmp = if (islandShader != null) islandPic else if (content is Content.Siphon) panelPic else null
            if (ish != null && ibmp != null) {
                lastDrawPaintedPoster = true
                paintCropped(canvas, ish, ibmp, r, inPosterAlpha, settleZoom, bounds, useSharedFrame = true)
                dim(canvas, r, picDim * inPosterAlpha * (1f - mix), bounds)
            }
        }
        // ...and the music cover washing in over static/GIF/loading backdrops.
        // (When live video is actively playing, drawMusicCoverOverlay paints the cover OVER videoHost.)
        if (!videoOwned) {
            val csh = coverShader
            val cbmp = coverBlur
            val wash = coverWash
            if (mix > 0.01f && csh != null && cbmp != null && wash != null) {
                paintCropped(canvas, csh, cbmp, r, inF * mix, bounds = cardRect, useSharedFrame = false)
                coverMatrix.reset()
                coverMatrix.setScale(1f, cardRect.height())
                coverMatrix.postTranslate(0f, cardRect.top)
                wash.setLocalMatrix(coverMatrix)
                washPaint.shader = wash
                washPaint.alpha = (255 * inF * mix).toInt()
                canvas.drawRect(cardRect, washPaint)
            }
        }
    }

    /**
     * With a bubble beside the pill, your picture, GIF, or live video is one continuous sheet
     * behind capsule, neck, and bubble: cropped to [combinedRect] and clipped by [combinedClipPath].
     */
    private val picFrame = RectF()
    private var shareFrame = false

    private fun frameFor() {
        shareFrame = bubbleVisible && backdropOwner != BackdropOwner.PANEL
        if (shareFrame) picFrame.set(combinedRect)
    }

    private fun cropMatrix(bmp: Bitmap, zoom: Float = 1f, useSharedFrame: Boolean = true) {
        val f = if (useSharedFrame && shareFrame) picFrame else cardRect
        val s = LiveMedia.computeBackdropCropScale(f.width(), f.height(), bmp.width, bmp.height, zoom)
        picMatrix.reset()
        picMatrix.setScale(s, s)
        picMatrix.postTranslate(f.centerX() - bmp.width * s / 2f, f.centerY() - bmp.height * s / 2f)
    }

    private fun paintCropped(
        canvas: Canvas,
        shader: BitmapShader,
        bmp: Bitmap,
        @Suppress("UNUSED_PARAMETER") r: Float,
        alpha: Float,
        zoom: Float = 1f,
        bounds: RectF = cardRect,
        useSharedFrame: Boolean = true,
    ) {
        cropMatrix(bmp, zoom, useSharedFrame)
        shader.setLocalMatrix(picMatrix)
        picPaint.shader = shader
        picPaint.alpha = (255 * alpha).toInt().coerceIn(0, 255)
        canvas.drawRect(bounds, picPaint)
    }

    private fun dim(canvas: Canvas, @Suppress("UNUSED_PARAMETER") r: Float, amount: Float, bounds: RectF = cardRect) {
        if (amount <= 0.01f) return
        dimPaint.color = Color.argb((255 * amount).toInt().coerceIn(0, 255), 0, 0, 0)
        canvas.drawRect(bounds, dimPaint)
    }

    // ----- Music cover backdrop -----
    private var coverKey: String? = null
    private var coverBlur: Bitmap? = null
    private var coverShader: BitmapShader? = null
    private var coverWash: android.graphics.LinearGradient? = null
    private val coverMatrix = Matrix()
    private val washPaint = Paint(Paint.ANTI_ALIAS_FLAG)

    /** Blurs the cover once per song and builds its colour wash (cover tint into black). */
    private fun setCover(info: MusicInfo) {
        if (!artBackdrop || lowPower || info.art == null) {
            coverKey = null
            coverBlur = null
            coverShader = null
            return
        }
        if (coverKey == info.trackKey && coverBlur != null) return
        val blur = BitmapFx.blur(info.art) ?: return
        coverKey = info.trackKey
        coverBlur = blur
        coverShader = BitmapShader(blur, Shader.TileMode.CLAMP, Shader.TileMode.CLAMP)
        val c = info.accent
        // A unit-height gradient, stretched to the card each frame (no per-frame allocation).
        coverWash = android.graphics.LinearGradient(
            0f, 0f, 0f, 1f,
            intArrayOf(
                Color.argb(120, Color.red(c) / 3, Color.green(c) / 3, Color.blue(c) / 3),
                Color.argb(120, 0, 0, 0),
                Color.argb(150, Color.red(c) / 5, Color.green(c) / 5, Color.blue(c) / 5),
            ),
            floatArrayOf(0f, 0.55f, 1f),
            Shader.TileMode.CLAMP,
        )
    }

    /**
     * How much cover to show. In the open player it's all cover, or, with your
     * own island picture set, a blend that keeps a hint of your picture.
     */
    private fun coverTarget(): Float {
        val music = content is Content.Music && mode == Mode.EXPANDED && coverBlur != null
        if (!music) return 0f
        return if (islandPic != null) 0.8f else 1f
    }

    private val previewPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 2.5f * resources.displayMetrics.density
    }

    private val neckPath = android.graphics.Path()

    // ----- Liquid: the shape moves like a drop of water, in every move -----
    /** Width and height factors (volume kept) and how far the edges bow out (+) or pinch in (−), in px. */
    private var lqW = 1f
    private var lqH = 1f
    private var bowTop = 0f
    private var bowBottom = 0f
    private var bowSide = 0f
    private val liquidShape = android.graphics.Path()

    /**
     * Reads the springs' speeds and turns them into liquid: shooting wider
     * makes it thinner and its long edges pinch in (like water being pulled),
     * shrinking makes them bulge; shooting taller makes it narrower and its
     * sides pinch; dropping down makes the bottom lead and the top trail.
     * Every move gets it (arrivals, swaps, opening, closing, taps, swipes),
     * and as the springs wobble to rest the shape wobbles like jelly.
     * Open cards get a gentler dose so their content stays readable.
     */
    private fun computeLiquid() {
        val w = v(0)
        val h = v(1)
        if (w < 1f || h < 1f || animScale() <= 0f || (mode == Mode.PANEL && !contentMorphActive && abs(t(0) - w) < dpf(2f))) {
            lqW = 1f; lqH = 1f; bowTop = 0f; bowBottom = 0f; bowSide = 0f
            return
        }
        val small = h < dpf(90f)
        val gain = if (small) 1f else 0.45f
        val lim = if (small) 0.22f else 0.08f
        val rw = springs[0].velocity / max(w, dpf(30f))
        val rh = springs[1].velocity / max(h, dpf(30f))
        lqH = 1f - (rw * 0.05f * gain).coerceIn(-lim, lim)
        lqW = 1f - (rh * 0.025f * gain).coerceIn(-lim * 0.6f, lim * 0.6f)
        val cap = min(h * 0.12f, dpf(8f))
        val capS = min(w * 0.12f, dpf(8f))
        val tb = (-springs[0].velocity * 0.012f * gain).coerceIn(-cap, cap)
        val drop = (springs[6].velocity * 0.02f).coerceIn(-dpf(6f), dpf(6f))
        bowTop = tb - drop
        bowBottom = tb + drop
        bowSide = (-springs[1].velocity * 0.012f * gain).coerceIn(-capS, capS)
    }

    private fun liquidBent() = abs(bowTop) > 0.4f || abs(bowBottom) > 0.4f || abs(bowSide) > 0.4f

    /** The shape with its edges bowed: straight edges become soft curves; corners stay round. */
    private fun liquidPath(rc: RectF, rr: Float): android.graphics.Path {
        val l = rc.left
        val t = rc.top
        val rt = rc.right
        val b = rc.bottom
        val r = min(rr, min(rc.width(), rc.height()) / 2f)
        val eh = max(0f, rc.width() - 2f * r)
        val ev = max(0f, rc.height() - 2f * r)
        val fh = min(1f, eh / dpf(40f))
        val fv = min(1f, ev / dpf(40f))
        val bt = bowTop * fh
        val bb = bowBottom * fh
        val bs = bowSide * fv
        val cx = (l + rt) / 2f
        val cy = (t + b) / 2f
        val p = liquidShape
        p.reset()
        p.moveTo(l + r, t)
        p.quadTo(cx, t - 2f * bt, rt - r, t)
        p.arcTo(rt - 2f * r, t, rt, t + 2f * r, 270f, 90f, false)
        p.quadTo(rt + 2f * bs, cy, rt, b - r)
        p.arcTo(rt - 2f * r, b - 2f * r, rt, b, 0f, 90f, false)
        p.quadTo(cx, b + 2f * bb, l + r, b)
        p.arcTo(l, b - 2f * r, l + 2f * r, b, 90f, 90f, false)
        p.quadTo(l - 2f * bs, cy, l, t + r)
        p.arcTo(l, t, l + 2f * r, t + 2f * r, 180f, 90f, false)
        p.close()
        return p
    }

    /** The content moves with the liquid too (squashes and stretches with the shape). */
    private fun liquidContent() {
        val root = slot?.getChildAt(0) ?: return
        val card = mode == Mode.EXPANDED || mode == Mode.PANEL
        root.pivotX = root.width / 2f
        root.pivotY = if (card) 0f else root.height / 2f
        root.scaleX = lqW
        root.scaleY = lqH
    }

    /**
     * The gooey neck between two circles (a metaball bridge): [spread] 0
     * leaves no neck, around 0.6 a thick one. Null when they're too far apart.
     */
    private fun metaball(x1: Float, y1: Float, r1: Float, x2: Float, y2: Float, r2: Float, spread: Float): android.graphics.Path? {
        val dx = x2 - x1
        val dy = y2 - y1
        val dist = kotlin.math.sqrt(dx * dx + dy * dy)
        if (spread <= 0.01f || dist <= kotlin.math.abs(r1 - r2) || dist > (r1 + r2) * 2.6f || r1 <= 0f || r2 <= 0f) return null
        val pi = Math.PI.toFloat()
        val u1: Float
        val u2: Float
        if (dist < r1 + r2) {
            u1 = kotlin.math.acos(((r1 * r1 + dist * dist - r2 * r2) / (2 * r1 * dist)).coerceIn(-1f, 1f))
            u2 = kotlin.math.acos(((r2 * r2 + dist * dist - r1 * r1) / (2 * r2 * dist)).coerceIn(-1f, 1f))
        } else {
            u1 = 0f
            u2 = 0f
        }
        val between = kotlin.math.atan2(dy, dx)
        val maxSpread = kotlin.math.acos(((r1 - r2) / dist).coerceIn(-1f, 1f))
        val a1 = between + u1 + (maxSpread - u1) * spread
        val a2 = between - u1 - (maxSpread - u1) * spread
        val a3 = between + pi - u2 - (pi - u2 - maxSpread) * spread
        val a4 = between - pi + u2 + (pi - u2 - maxSpread) * spread
        fun px(cx: Float, r: Float, a: Float) = cx + r * kotlin.math.cos(a)
        fun py(cy: Float, r: Float, a: Float) = cy + r * kotlin.math.sin(a)
        val p1x = px(x1, r1, a1); val p1y = py(y1, r1, a1)
        val p2x = px(x1, r1, a2); val p2y = py(y1, r1, a2)
        val p3x = px(x2, r2, a3); val p3y = py(y2, r2, a3)
        val p4x = px(x2, r2, a4); val p4y = py(y2, r2, a4)
        val total = r1 + r2
        val d13 = kotlin.math.sqrt((p3x - p1x) * (p3x - p1x) + (p3y - p1y) * (p3y - p1y))
        val hs = min(spread * 2.4f, d13 / total) * min(1f, dist * 2f / total)
        val h1 = r1 * hs
        val h2 = r2 * hs
        neckPath.reset()
        neckPath.moveTo(p1x, p1y)
        neckPath.cubicTo(
            px(p1x, h1, a1 - pi / 2), py(p1y, h1, a1 - pi / 2),
            px(p3x, h2, a3 + pi / 2), py(p3y, h2, a3 + pi / 2),
            p3x, p3y,
        )
        neckPath.lineTo(p4x, p4y)
        neckPath.cubicTo(
            px(p4x, h2, a4 - pi / 2), py(p4y, h2, a4 - pi / 2),
            px(p2x, h1, a2 + pi / 2), py(p2y, h1, a2 + pi / 2),
            p2x, p2y,
        )
        neckPath.close()
        return neckPath
    }

    /**
     * Draws split bubble task visuals inside [combinedClipPath] with zero per-frame allocations:
     * progress rings for timers/downloads/deliveries, breathing red dot for recording, mini equaliser
     * for music, and well-sized icons over a subtle readability scrim when media is active.
     */
    private fun drawBubbleContent(canvas: Canvas, hasLiveVideo: Boolean) {
        val b = activeBubble() ?: return
        val ca = bubbleContentAlpha
        if (!bubbleVisible || ca <= 0.01f) return
        val bx = bubbleLiveX
        val by = bubbleLiveY
        val r = min(bubbleLiveRx, bubbleLiveRy)
        if (r < dpf(4f)) return

        val contentScale = 0.78f + 0.22f * ca
        val allowLiveAnim = screenActive && !lowPower && !isRecordingLight() && animScale() > 0f && mode == Mode.COMPACT
        val nowMs = SystemClock.uptimeMillis()
        var needsNextFrame = false

        val save = canvas.save()
        canvas.scale(contentScale, contentScale, bx, by)

        if (hasActiveMediaBackdrop(hasLiveVideo) && b.image == null) {
            bubbleScrimPaint.color = Color.argb((84 * ca).toInt().coerceIn(0, 255), 0, 0, 0)
            canvas.drawOval(bubbleShapeRect, bubbleScrimPaint)
        }

        // Authoritative progress ring calculation (timers, downloads, live deliveries).
        var ringProg = -1f
        var ringIndeterminate = false
        var ringColor = Colors.INK
        when (b.kind) {
            BubbleKind.TIMER -> {
                val t = IslandStore.timer
                ringColor = Colors.ORANGE
                if (t != null && t.anchor != 0L) {
                    val now = System.currentTimeMillis()
                    if (t.countDown) {
                        val left = max(0L, t.anchor - now)
                        val total = max(timerTotals[t.key] ?: 0L, left).coerceAtLeast(1L)
                        timerTotals[t.key] = total
                        ringProg = (left.toFloat() / total).coerceIn(0f, 1f)
                    } else {
                        ringProg = ((now - t.anchor) % 60_000L).toFloat() / 60_000f
                    }
                } else {
                    ringProg = 0f
                }
            }
            BubbleKind.DOWNLOAD -> {
                val done = b.progress >= 0.999f && !b.active
                ringColor = if (done) Colors.GREEN else if (b.accent != 0) b.accent else Colors.INK
                if (b.progress >= 0f) {
                    ringProg = b.progress.coerceIn(0f, 1f)
                } else if (b.active) {
                    ringIndeterminate = true
                }
            }
            else -> {
                if (b.progress >= 0f) {
                    ringProg = b.progress.coerceIn(0f, 1f)
                    ringColor = if (b.accent != 0) b.accent else Colors.INK
                }
            }
        }
        val hasRing = ringProg >= 0f || ringIndeterminate

        when (b.kind) {
            BubbleKind.MUSIC -> {
                val innerR = (r - dpf(3.2f)).coerceAtLeast(dpf(4f))
                val img = b.image
                if (img != null && img.width > 0 && img.height > 0) {
                    if (bubbleShaderFor !== img) {
                        bubbleShaderFor = img
                        bubbleShader = BitmapShader(img, Shader.TileMode.CLAMP, Shader.TileMode.CLAMP)
                    }
                    bubbleShader?.let { shader ->
                        val s = (innerR * 2f) / min(img.width, img.height)
                        matrix.reset()
                        matrix.setScale(s, s)
                        matrix.postTranslate(bx - img.width * s / 2f, by - img.height * s / 2f)
                        shader.setLocalMatrix(matrix)
                        bubbleImagePaint.shader = shader
                        bubbleImagePaint.alpha = (255 * ca).toInt().coerceIn(0, 255)
                        canvas.drawCircle(bx, by, innerR, bubbleImagePaint)
                    }
                    bubbleScrimPaint.color = Color.argb(((if (b.active) 128 else 86) * ca).toInt().coerceIn(0, 255), 0, 0, 0)
                    canvas.drawCircle(bx, by, innerR, bubbleScrimPaint)
                }
                // Crisp 3-bar mini equaliser driven by real audio levels when available, else smooth sine.
                val barW = dpf(2.2f)
                val gap = dpf(1.7f)
                val maxH = (r * 0.86f).coerceIn(dpf(8f), dpf(15f))
                val minH = dpf(3.2f)
                bubbleBarPaint.color = if (b.image != null) Color.WHITE else lighten(if (b.accent != 0) b.accent else Colors.INK)
                bubbleBarPaint.alpha = (245 * ca).toInt().coerceIn(0, 255)
                val beatFresh = b.active && Beat.fresh()
                val tSec = nowMs * 0.0052f / animScale().coerceAtLeast(0.25f)
                val totalW = barW * 3f + gap * 2f
                val startX = bx - totalW / 2f
                for (i in 0 until 3) {
                    val lvl = when {
                        !b.active -> when (i) { 0 -> 0.25f; 1 -> 0.44f; else -> 0.28f }
                        beatFresh -> Beat.levels[i].coerceIn(0.18f, 1f)
                        allowLiveAnim -> {
                            val phase = i * 1.45f
                            val wv = 0.5f + 0.5f * kotlin.math.sin(tSec * (1.0f + i * 0.28f) + phase)
                            (0.24f + 0.76f * wv).coerceIn(0.2f, 1f)
                        }
                        else -> when (i) { 0 -> 0.46f; 1 -> 0.78f; else -> 0.56f }
                    }
                    val bh = minH + (maxH - minH) * lvl
                    val x = startX + i * (barW + gap)
                    bubbleBarRect.set(x, by - bh / 2f, x + barW, by + bh / 2f)
                    canvas.drawRoundRect(bubbleBarRect, barW / 2f, barW / 2f, bubbleBarPaint)
                }
                if (b.active && allowLiveAnim) needsNextFrame = true
            }
            BubbleKind.RECORDING -> {
                if (b.active) {
                    val breath = if (allowLiveAnim) {
                        needsNextFrame = true
                        val ph = ((nowMs % 1400L) / 1400f) * (2f * Math.PI.toFloat())
                        0.5f + 0.5f * kotlin.math.sin(ph)
                    } else {
                        0.5f
                    }
                    val haloR = r * (0.48f + 0.14f * breath)
                    bubbleDotPaint.color = Colors.RED
                    bubbleDotPaint.alpha = ((58 + 56 * (1f - breath)) * ca).toInt().coerceIn(0, 255)
                    canvas.drawCircle(bx, by, haloR, bubbleDotPaint)
                    val dotR = r * (0.28f + 0.08f * breath)
                    bubbleDotPaint.alpha = (255 * ca).toInt().coerceIn(0, 255)
                    canvas.drawCircle(bx, by, dotR, bubbleDotPaint)
                } else {
                    val barW = dpf(2.8f)
                    val gap = dpf(3.2f)
                    val bh = (r * 0.72f).coerceIn(dpf(8f), dpf(13f))
                    bubbleBarPaint.color = Colors.INK
                    bubbleBarPaint.alpha = (240 * ca).toInt().coerceIn(0, 255)
                    bubbleBarRect.set(bx - gap / 2f - barW, by - bh / 2f, bx - gap / 2f, by + bh / 2f)
                    canvas.drawRoundRect(bubbleBarRect, barW / 2f, barW / 2f, bubbleBarPaint)
                    bubbleBarRect.set(bx + gap / 2f, by - bh / 2f, bx + gap / 2f + barW, by + bh / 2f)
                    canvas.drawRoundRect(bubbleBarRect, barW / 2f, barW / 2f, bubbleBarPaint)
                }
            }
            else -> {
                if (b.kind == BubbleKind.CALL) {
                    bubbleDotPaint.color = Colors.GREEN
                    bubbleDotPaint.alpha = (44 * ca).toInt().coerceIn(0, 255)
                    canvas.drawCircle(bx, by, r * 0.64f, bubbleDotPaint)
                }
                val img = b.image
                if (img != null && img.width > 0 && img.height > 0) {
                    val inset = if (hasRing) dpf(5.2f) else dpf(3.8f)
                    val innerR = (r - inset).coerceAtLeast(dpf(4f))
                    if (bubbleShaderFor !== img) {
                        bubbleShaderFor = img
                        bubbleShader = BitmapShader(img, Shader.TileMode.CLAMP, Shader.TileMode.CLAMP)
                    }
                    bubbleShader?.let { shader ->
                        val s = (innerR * 2f) / min(img.width, img.height)
                        matrix.reset()
                        matrix.setScale(s, s)
                        matrix.postTranslate(bx - img.width * s / 2f, by - img.height * s / 2f)
                        shader.setLocalMatrix(matrix)
                        bubbleImagePaint.shader = shader
                        bubbleImagePaint.alpha = (255 * ca).toInt().coerceIn(0, 255)
                        canvas.drawCircle(bx, by, innerR, bubbleImagePaint)
                    }
                } else if (b.icon != 0) {
                    val dr = iconCache.getOrPut(b.icon) { context.getDrawable(b.icon)?.mutate() }
                    if (dr != null) {
                        val iconFrac = if (hasRing) 0.48f else if (b.small) 0.56f else 0.54f
                        val half = (r * iconFrac).roundToInt().coerceAtLeast(dp(6))
                        val iconTint = when (b.kind) {
                            BubbleKind.TIMER -> if (b.active) Colors.ORANGE else white70
                            BubbleKind.CALL -> Colors.GREEN
                            BubbleKind.NAV -> Colors.GREEN
                            BubbleKind.ALARM -> Colors.ORANGE
                            BubbleKind.DOWNLOAD -> if (b.progress >= 0.999f && !b.active) Colors.GREEN else if (b.accent != 0) b.accent else Colors.INK
                            BubbleKind.BELL -> Color.WHITE
                            else -> Colors.INK
                        }
                        dr.setBounds((bx - half).roundToInt(), (by - half).roundToInt(), (bx + half).roundToInt(), (by + half).roundToInt())
                        dr.setTint(iconTint)
                        dr.alpha = (245 * ca).toInt().coerceIn(0, 255)
                        dr.draw(canvas)
                    }
                }
            }
        }

        if (hasRing) {
            val ringW = dpf(2.1f)
            val rr = (r - dpf(2.3f)).coerceAtLeast(dpf(4f))
            bubbleArcRect.set(bx - rr, by - rr, bx + rr, by + rr)
            bubbleTrackPaint.strokeWidth = ringW
            bubbleTrackPaint.color = Color.argb((46 * ca).toInt().coerceIn(0, 255), 255, 255, 255)
            canvas.drawOval(bubbleArcRect, bubbleTrackPaint)

            bubbleRing.strokeWidth = ringW
            bubbleRing.color = ringColor
            bubbleRing.alpha = (245 * ca).toInt().coerceIn(0, 255)
            if (ringIndeterminate) {
                val spin = if (allowLiveAnim) {
                    needsNextFrame = true
                    ((nowMs % 1100L) / 1100f) * 360f
                } else {
                    0f
                }
                canvas.drawArc(bubbleArcRect, -90f + spin, 100f, false, bubbleRing)
            } else {
                val sweep = (360f * ringProg).coerceIn(0f, 360f)
                if (sweep > 0.5f) {
                    canvas.drawArc(bubbleArcRect, -90f, sweep, false, bubbleRing)
                }
            }
        }

        canvas.restoreToCount(save)
        if (needsNextFrame && !animating) postInvalidateOnAnimation()
    }

    /** Draws an unclipped miniature count badge on the top-right shoulder of the bubble when count > 0. */
    private fun drawBubbleBadge(canvas: Canvas) {
        val b = activeBubble() ?: return
        val ca = bubbleContentAlpha
        if (!bubbleVisible || b.count <= 0 || ca <= 0.02f) return
        val label = if (b.count > 99) "99+" else b.count.toString()
        val r = min(bubbleLiveRx, bubbleLiveRy)
        val badgeH = dpf(13.5f)
        bubbleBadgeTextPaint.textSize = dpf(8.5f)
        val textW = bubbleBadgeTextPaint.measureText(label)
        val badgeW = max(badgeH, textW + dpf(6f))
        val cx = (bubbleLiveX + r * 0.66f).coerceAtMost(geometry.screenW - badgeW / 2f - dpf(2f))
        val cy = (bubbleLiveY - r * 0.66f).coerceAtLeast(badgeH / 2f + dpf(1f))
        val sc = 0.72f + 0.28f * ca
        val save = canvas.save()
        canvas.scale(sc, sc, cx, cy)
        bubbleBadgeRect.set(cx - badgeW / 2f, cy - badgeH / 2f, cx + badgeW / 2f, cy + badgeH / 2f)
        val br = badgeH / 2f
        val bgColor = if (b.kind == BubbleKind.BELL) Colors.INK else if (b.accent != 0) b.accent else Colors.INK
        bubbleBadgeBgPaint.color = bgColor
        bubbleBadgeBgPaint.alpha = (255 * ca).toInt().coerceIn(0, 255)
        canvas.drawRoundRect(bubbleBadgeRect, br, br, bubbleBadgeBgPaint)
        bubbleBadgeStrokePaint.color = Color.argb((210 * ca).toInt().coerceIn(0, 255), 10, 10, 14)
        canvas.drawRoundRect(bubbleBadgeRect, br, br, bubbleBadgeStrokePaint)
        bubbleBadgeTextPaint.color = if (bgColor == Colors.INK || bgColor == Color.WHITE) Color.BLACK else Color.WHITE
        bubbleBadgeTextPaint.alpha = (255 * ca).toInt().coerceIn(0, 255)
        val fm = bubbleBadgeTextPaint.fontMetrics
        val baseline = cy - (fm.ascent + fm.descent) / 2f
        canvas.drawText(label, cx, baseline, bubbleBadgeTextPaint)
        canvas.restoreToCount(save)
    }

    // =====================================================================
    // Content swapping
    // =====================================================================

    private fun removeOutgoingNow() {
        outgoing?.let { o ->
            o.animate().cancel()
            removeView(o)
        }
        outgoing = null
        outgoingStartAlpha = 0f
    }

    private fun swapContent(view: View?, w: Int, h: Int, radius: Float, cy: Float) {
        val slide = pendingSlide
        pendingSlide = 0
        cascadeViews.clear()
        slot?.let { old ->
            old.animate().cancel()
            old.getChildAt(0)?.animate()?.cancel()
            // Swiping between alerts or quiet panel updates: swap immediately without fade.
            if (slide != 0) {
                removeView(old)
                removeOutgoingNow()
            } else {
                // Keep the outgoing view alive and driven by the SAME spring progress (no decoupled
                // timer and no mid-animation removeView layout churn).
                removeOutgoingNow()
                outgoing = old
                val oldLp = old.layoutParams as? LayoutParams
                outW = (if (old.width > 1) old.width else oldLp?.width ?: 1).coerceAtLeast(1)
                outH = (if (old.height > 1) old.height else oldLp?.height ?: 1).coerceAtLeast(1)
                outgoingStartAlpha = old.alpha.coerceIn(0f, 1f)
                old.clipToOutline = true
                old.visibility = View.VISIBLE
            }
        }
        slot = null
        if (view == null) {
            contentMorphActive = false
            morphHasOutgoing = false
            revealed = true
            return
        }
        // If we are interrupting a close mid-way while outgoing is still fading, preserve its
        // current alpha so cross-morphing to the new event never flashes or leaves a blank frame.
        val keepExistingOutgoing = outgoing != null && outgoing?.visibility == View.VISIBLE && (outgoing?.alpha ?: 0f) > 0.01f
        if (slide != 0 || !keepExistingOutgoing) {
            removeOutgoingNow()
        } else {
            outgoingStartAlpha = (outgoing?.alpha ?: 0f).coerceIn(0f, 1f)
        }
        val s = FrameLayout(context).apply {
            alpha = 0f
            tag = SLOT_TAG
            // Clipped to the island's shape *as it is right now* (not its final
            // size): while it grows or shrinks, nothing spills over its edges.
            outlineProvider = object : ViewOutlineProvider() {
                override fun getOutline(v: View, outline: Outline) {
                    if (liveRect.isEmpty) {
                        outline.setRoundRect(0, 0, v.width, v.height, radius)
                        return
                    }
                    val ox = v.left + v.translationX
                    val oy = v.top + v.translationY
                    val l = (liveRect.left - ox).roundToInt().coerceIn(0, v.width)
                    val t = (liveRect.top - oy).roundToInt().coerceIn(0, v.height)
                    val r = (liveRect.right - ox).roundToInt().coerceIn(l, v.width)
                    val b = (liveRect.bottom - oy).roundToInt().coerceIn(t, v.height)
                    if (r - l <= 1 || b - t <= 1) {
                        outline.setRoundRect(0, 0, 1, 1, 0.5f)
                        return
                    }
                    outline.setRoundRect(l, t, r, b, liveR.coerceAtMost(minOf(r - l, b - t) / 2f))
                }
            }
            clipToOutline = true
            addView(view, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT))
        }
        val lp = LayoutParams(w, h, Gravity.TOP or Gravity.START).apply {
            leftMargin = (clampCx(anchorXFor(mode), w.toFloat(), forTarget = true) - w / 2f).roundToInt()
            topMargin = (cy - h / 2f).roundToInt()
        }
        addView(s, lp)
        slot = s
        revealed = false
        val card = mode == Mode.EXPANDED || mode == Mode.PANEL
        s.pivotX = w / 2f
        s.pivotY = if (card) 0f else h / 2f
        morphHasOutgoing = slide == 0 && outgoing != null && outgoingStartAlpha > 0.01f
        if (slide != 0) {
            // Swiped in or panel updated in place: show immediately without re-cascading.
            s.alpha = 1f
            s.scaleX = 1f
            s.scaleY = 1f
            view.translationY = 0f
            contentMorphActive = false
            revealed = true
        } else {
            s.scaleX = if (card) 0.94f else 0.88f
            s.scaleY = if (card) 0.86f else 0.74f
            view.translationY = if (card) dpf(10f) else dpf(5f)
            if (card && !panelQuiet && animScale() > 0f) collectCascade(view)
            contentMorphActive = true
        }
        updateClip()
    }

    private var outgoing: View? = null
    private var outW = 1
    private var outH = 1

    /** Keeps the outgoing content inside the island's live shape: scaled down with it, centred on it. */
    private fun fitOutgoing(extraScale: Float = 1f, extraDy: Float = 0f) {
        val o = outgoing ?: return
        if (o.visibility != View.VISIBLE || v(0) < 1f || v(1) < 1f) return
        val sc = (min(1f, min(v(0) / outW, v(1) / outH)) * extraScale).coerceAtLeast(0.2f)
        o.scaleX = sc
        o.scaleY = sc
        val oCx = if (o.width > 1) o.left + o.width / 2f else (o.layoutParams as? LayoutParams)?.let { it.leftMargin + outW / 2f } ?: 0f
        val oCy = if (o.height > 1) o.top + o.height / 2f else (o.layoutParams as? LayoutParams)?.let { it.topMargin + outH / 2f } ?: 0f
        o.translationY = v(6) - oCy + extraDy
        o.translationX = clampCx(v(10), v(0)) - oCx
    }

    /**
     * Drives incoming content, card row cascade, and outgoing cross-morph from the exact
     * same spring progress ([p] carries live bouncy overshoot for scale/slide; [pMonotonic]
     * is its high-water mark so opacities never dip backwards on bounce undershoot).
     */
    private fun applyMorphContent(p: Float, pMonotonic: Float) {
        if (morphHasOutgoing) {
            outgoing?.let { o ->
                if (o.visibility == View.VISIBLE) {
                    val outT = (pMonotonic / 0.48f).coerceIn(0f, 1f)
                    if (outT >= 1f) {
                        o.alpha = 0f
                        o.visibility = View.INVISIBLE
                    } else {
                        o.alpha = outgoingStartAlpha * (1f - outT)
                        fitOutgoing(extraScale = 1f - 0.06f * outT, extraDy = -dpf(4f) * outT)
                    }
                }
            }
        }
        val s = slot ?: return
        val card = mode == Mode.EXPANDED || mode == Mode.PANEL
        // From camera circle: wait until pill emerges first, then fade & slide content in.
        // Switching content: overlap incoming early with outgoing so there is zero blank frame.
        val enterStart = if (morphFromIdle) 0.24f else 0.08f
        val enterEnd = if (morphFromIdle) 0.96f else 0.72f
        val span = enterEnd - enterStart
        val cAlpha = ((pMonotonic - enterStart) / span).coerceIn(0f, 1f)
        val rawMotion = ((p - enterStart) / span).coerceIn(0f, 1.18f)
        s.alpha = cAlpha
        if (cAlpha > 0.01f) revealed = true
        val scX = (if (card) 0.94f else 0.88f) + (if (card) 0.06f else 0.12f) * rawMotion.coerceAtMost(1.06f)
        val scY = (if (card) 0.86f else 0.74f) + (if (card) 0.14f else 0.26f) * rawMotion.coerceAtMost(1.08f)
        s.scaleX = scX
        s.scaleY = scY
        val slideMax = if (card) dpf(10f) else dpf(5f)
        s.getChildAt(0)?.translationY = slideMax * (1f - rawMotion).coerceAtLeast(-0.12f)
        val n = cascadeViews.size
        if (n > 0) {
            for (i in 0 until n) {
                val c = cascadeViews[i]
                val rowStart = (enterStart + i * 0.055f).coerceAtMost(0.68f)
                val rowSpan = 1f - rowStart
                c.alpha = ((pMonotonic - rowStart) / rowSpan).coerceIn(0f, 1f)
                val rp = ((p - rowStart) / rowSpan).coerceIn(0f, 1.08f)
                c.translationY = dpf(10f) * (1f - rp)
                val rSc = rp.coerceAtMost(1.03f)
                c.scaleX = 0.97f + 0.03f * rSc
                c.scaleY = 1.02f - 0.02f * rSc
            }
        }
    }

    /**
     * Collects open-card elements once at build time in semantic order (icon -> title -> buttons)
     * so [applyMorphContent] staggers them cleanly from the single morph spring with zero allocations.
     */
    private fun collectCascade(view: View) {
        fun addStep(v: View, dyDp: Float = 10f) {
            if (cascadeViews.size >= 8 || v.visibility != View.VISIBLE) return
            v.alpha = 0f
            v.translationY = dpf(dyDp)
            v.pivotY = 0f
            v.scaleX = 0.96f
            v.scaleY = 1.02f
            cascadeViews.add(v)
        }
        // Unwrap ScrollView or background wrapper FrameLayout (e.g. expanded Music card) to reach the card column.
        var cardCol: ViewGroup? = view as? ViewGroup
        if (cardCol is android.widget.ScrollView && cardCol.childCount == 1) {
            cardCol = cardCol.getChildAt(0) as? ViewGroup
        }
        val frame = cardCol as? FrameLayout
        if (frame != null) {
            for (i in frame.childCount - 1 downTo 0) {
                val ch = frame.getChildAt(i)
                if (ch is LinearLayout && ch.orientation == LinearLayout.VERTICAL) {
                    cardCol = ch
                    break
                }
            }
        }
        val root = cardCol ?: return
        val hasCameraAndBody = root.childCount == 2 && root.getChildAt(1) is LinearLayout
        if (hasCameraAndBody) {
            addStep(root.getChildAt(0), dyDp = 7f)
        }
        val parts = when {
            hasCameraAndBody -> root.getChildAt(1) as ViewGroup
            root.childCount == 1 && root.getChildAt(0) is ViewGroup && root.getChildAt(0) !is android.widget.ScrollView -> root.getChildAt(0) as ViewGroup
            else -> root
        }
        for (i in 0 until parts.childCount) {
            if (cascadeViews.size >= 8) break
            val c = parts.getChildAt(i)
            if (c.visibility != View.VISIBLE) continue
            // Expand the hero header row (e.g. icon/cover + title column + trailing control) so icon,
            // title, and action buttons visibly stagger in order rather than appearing as one flat slab.
            if (i == 0 && c is LinearLayout && c.orientation == LinearLayout.HORIZONTAL && c.childCount in 2..4) {
                for (j in 0 until c.childCount) {
                    addStep(c.getChildAt(j), dyDp = 9f)
                }
            } else {
                addStep(c, dyDp = 10f)
            }
        }
    }

    // ----- Stretch: the pill follows your finger like liquid before it lets go -----
    private var downX = 0f
    private var downY = 0f
    private var stretchTicked = false
    private var compactUpTicked = false

    /** Soft resistance: moves freely at first, then harder and harder (rubber band). */
    private fun rubber(d: Float, limit: Float): Float {
        val a = abs(d)
        val r = limit * (1f - 1f / (a / limit * 0.55f + 1f))
        return if (d < 0) -r else r
    }

    private fun stretch(ev: MotionEvent) {
        if (mode != Mode.COMPACT && mode != Mode.IDLE) return
        val dx = ev.x - downX
        val dy = ev.y - downY
        val side = rubber(dx, dpf(26f))
        val h = v(1).coerceAtLeast(1f)
        if (dy < 0f && (content is Content.Note || content is Content.Popup || content is Content.Siphon)) {
            // Pulling up on a notification / popup pill: lifts smoothly with the finger so slow drags dismiss too.
            val lift = rubber(dy, dpf(28f))
            scaleX = 1f - abs(lift) / h * 0.08f
            scaleY = 1f - abs(lift) / h * 0.12f
            translationY = lift * 0.65f
            translationX = side * 0.4f
            val readyUp = dy < -dpf(20f)
            if (readyUp && !compactUpTicked) {
                compactUpTicked = true
                haptic()
            } else if (!readyUp) {
                compactUpTicked = false
            }
            return
        }
        compactUpTicked = false
        val pull = rubber(dy.coerceAtLeast(0f), dpf(46f))
        // Pulled down: taller and a little wider, reaching toward your finger.
        scaleY = 1f + pull / h * 0.9f
        scaleX = 1f + pull / h * 0.18f
        translationY = pull * 0.35f
        // Sideways: leans after your finger (and music skips on a clear swipe).
        translationX = side
        // A tick the moment it's pulled far enough to open.
        val ready = dy > dpf(36f)
        if (ready && !stretchTicked) {
            stretchTicked = true
            haptic()
        } else if (!ready) {
            stretchTicked = false
        }
    }

    /** The island's current shape on screen (in this view), for clipping its contents. */
    private val liveRect = RectF()
    private var liveR = 0f

    private fun updateClip() {
        if (v(0) < 1f || v(1) < 1f) {
            liveRect.setEmpty()
            videoClipRect.setEmpty()
            bubbleVisible = false
            bubbleNeckActive = false
        } else {
            val hasLive = isVideoHostReady() && (videoHost?.alpha ?: 0f) > 0.01f
            pillRect(v(0) * lqW, v(1) * lqH, v(6), liveRect)
            if (!animating || hasLive) {
                liveRect.set(
                    liveRect.left.roundToInt().toFloat(),
                    liveRect.top.roundToInt().toFloat(),
                    liveRect.right.roundToInt().toFloat(),
                    liveRect.bottom.roundToInt().toFloat(),
                )
            }
            liveR = min(max(v(2), 0f), min(liveRect.width(), liveRect.height()) / 2f)
            computeBubbleState(liveRect, liveR, v(3).coerceIn(0f, 1f))
            if (bubbleVisible && backdropOwner != BackdropOwner.PANEL) {
                videoClipRect.set(combinedRect)
                videoClipR = min(liveR, min(bubbleLiveRx, bubbleLiveRy)).coerceAtMost(min(videoClipRect.width(), videoClipRect.height()) / 2f)
            } else {
                videoClipRect.set(liveRect)
                videoClipR = liveR
            }
        }
        for (i in 0 until childCount) {
            val c = getChildAt(i)
            if (c.tag == SLOT_TAG) c.invalidateOutline()
        }
        updateVideoFrame()
    }

    // =====================================================================
    // Building blocks
    // =====================================================================

    private val white70 = Color.argb(178, 255, 255, 255)
    private val white55 = Color.argb(140, 255, 255, 255)

    private fun text(sp: Float, color: Int, bold: Boolean): TextView = TextView(context).apply {
        setTextSize(TypedValue.COMPLEX_UNIT_SP, sp)
        setTextColor(color)
        if (bold) typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
        maxLines = 1
        ellipsize = TextUtils.TruncateAt.END
        includeFontPadding = false
    }

    private fun roundImage(bitmap: Bitmap?, radius: Float, accent: Int, placeholder: Int): ImageView =
        ImageView(context).apply {
            scaleType = ImageView.ScaleType.CENTER_CROP
            outlineProvider = object : ViewOutlineProvider() {
                override fun getOutline(v: View, outline: Outline) {
                    outline.setRoundRect(0, 0, v.width, v.height, radius)
                }
            }
            clipToOutline = true
            if (bitmap != null) {
                setImageBitmap(bitmap)
            } else {
                background = GradientDrawable().apply { setColor(Colors.GRAPHITE) }
                setImageResource(placeholder)
                setColorFilter(Color.WHITE)
                scaleType = ImageView.ScaleType.CENTER_INSIDE
            }
        }

    /** Pops are white; only charging keeps its green. */
    private fun tone(pop: Pop): Int = if (pop.kind == "charge") Colors.GREEN else Colors.INK

    private fun icon(res: Int, tint: Int): ImageView = ImageView(context).apply {
        setImageResource(res)
        setColorFilter(tint)
    }

    private fun hRow(vararg views: View): LinearLayout = LinearLayout(context).apply {
        orientation = LinearLayout.HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
        for (v in views) addView(v)
    }

    private fun sized(v: View, w: Int, h: Int = w): View = v.apply {
        layoutParams = LinearLayout.LayoutParams(w, h)
    }

    private fun spaced(v: TextView, start: Int): TextView = v.apply { setPadding(dp(start), 0, 0, 0) }

    /** Content for a compact pill: one group left of the camera, one right, adapting smoothly to user pill sizing. */
    private inner class Sides(val left: View?, val right: View?, val leftSize: Int = -1, val rightW: Int = -1, val rightH: Int = -1) {
        fun build(pillW: Float = 0f): View {
            // Not clipped here (the island's own shape clips), so pops and pings can spill a touch.
            val root = FrameLayout(context).apply { clipChildren = false }
            val padScale = capW.coerceIn(0.55f, 1.15f)
            val maxInnerH = (compactH() - dpf(6f)).toInt().coerceAtLeast(dp(14))
            val marginL = (dp(8) * padScale).toInt().coerceAtLeast(dp(5))
            val marginR = (dp(10) * padScale).toInt().coerceAtLeast(dp(6))
            val camGap = (dp(6) * padScale).toInt().coerceAtLeast(dp(3))
            val targetW = if (pillW > 0f) pillW else compactWidthFor(this)
            val maxLeftW: Int
            val maxRightW: Int
            if (wraps()) {
                val half = ((targetW - wrapW()) / 2f).toInt()
                maxLeftW = (half - marginL - camGap).coerceAtLeast(dp(18))
                maxRightW = (half - marginR - camGap).coerceAtLeast(dp(18))
            } else {
                val avail = (targetW - marginL - marginR - dp(8)).toInt().coerceAtLeast(dp(36))
                val lw = widthOf(left, leftSize)
                val rw = widthOf(right, rightW)
                when {
                    lw == 0 -> {
                        maxLeftW = 0
                        maxRightW = avail
                    }
                    rw == 0 -> {
                        maxLeftW = avail
                        maxRightW = 0
                    }
                    else -> {
                        maxLeftW = (avail * lw / (lw + rw).coerceAtLeast(1)).coerceAtLeast(dp(20))
                        maxRightW = (avail - maxLeftW).coerceAtLeast(dp(20))
                    }
                }
            }
            if (left != null) {
                if (leftSize <= 0) constrainSideWidth(left, maxLeftW)
                val s = if (leftSize > 0) min(leftSize, maxInnerH) else ViewGroup.LayoutParams.WRAP_CONTENT
                root.addView(left, LayoutParams(s, s, Gravity.START or Gravity.CENTER_VERTICAL).apply {
                    marginStart = marginL
                })
            }
            if (right != null) {
                if (rightW <= 0) constrainSideWidth(right, maxRightW)
                val w = if (rightW > 0) min(rightW, maxRightW) else ViewGroup.LayoutParams.WRAP_CONTENT
                val h = if (rightH > 0) min(rightH, maxInnerH) else ViewGroup.LayoutParams.WRAP_CONTENT
                root.addView(right, LayoutParams(w, h, Gravity.END or Gravity.CENTER_VERTICAL).apply {
                    marginEnd = marginR
                })
            }
            return root
        }
    }

    /** Caps text widths inside one side of a compact pill so labels ellipsize instead of running under the camera. */
    private fun constrainSideWidth(v: View, maxW: Int) {
        if (maxW <= 0) return
        when (v) {
            is TextView -> {
                v.maxWidth = min(v.maxWidth.takeIf { it in 1 until Int.MAX_VALUE } ?: maxW, maxW)
                v.maxLines = 1
                v.ellipsize = TextUtils.TruncateAt.END
            }
            is LinearLayout -> if (v.orientation == LinearLayout.HORIZONTAL) {
                var fixedUsed = v.paddingLeft + v.paddingRight
                val texts = ArrayList<TextView>(2)
                for (i in 0 until v.childCount) {
                    val child = v.getChildAt(i)
                    val lp = child.layoutParams as? ViewGroup.MarginLayoutParams
                    val margins = (lp?.marginStart ?: 0) + (lp?.marginEnd ?: 0)
                    if (child is TextView) {
                        fixedUsed += margins + child.paddingLeft + child.paddingRight
                        texts += child
                    } else {
                        val cw = lp?.width?.takeIf { it > 0 } ?: widthOf(child, -1)
                        fixedUsed += cw + margins
                    }
                }
                if (texts.isNotEmpty()) {
                    val rem = (maxW - fixedUsed).coerceAtLeast(dp(12))
                    val each = (rem / texts.size).coerceAtLeast(dp(12))
                    for (tv in texts) {
                        val budget = each + tv.paddingLeft + tv.paddingRight
                        tv.maxWidth = min(tv.maxWidth.takeIf { it in 1 until Int.MAX_VALUE } ?: budget, budget)
                        tv.maxLines = 1
                        tv.ellipsize = TextUtils.TruncateAt.END
                    }
                }
            }
        }
    }

    private fun widthOf(v: View?, fixed: Int): Int {
        if (v == null) return 0
        if (fixed > 0) return fixed
        v.measure(MeasureSpec.makeMeasureSpec(0, MeasureSpec.UNSPECIFIED), MeasureSpec.makeMeasureSpec(0, MeasureSpec.UNSPECIFIED))
        return v.measuredWidth
    }

    /** Compact, medium pill width that respects the width slider (55% to 125%) and clears the camera safely. */
    private fun compactWidthFor(s: Sides): Float {
        val wScale = capW.coerceIn(0.55f, 1.25f)
        val padL = (dp(8) * wScale).coerceAtLeast(dpf(5f))
        val padR = (dp(10) * wScale).coerceAtLeast(dpf(6f))
        val camGap = (dp(8) * wScale).coerceAtLeast(dpf(4f))
        val lw = widthOf(s.left, s.leftSize).toFloat()
        val rw = widthOf(s.right, s.rightW).toFloat()
        val maxCompact = min(
            max(baseCompactW(), dpf(HaloTheme.COMPACT_MAX_W) * sizeScale * wScale),
            expandedW(),
        )
        val rawW = if (wraps()) {
            val maxSide = ((maxCompact - wrapW()) / 2f).coerceAtLeast(dpf(26f))
            val leftNeed = if (lw > 0f) lw + padL + camGap else 0f
            val rightNeed = if (rw > 0f) rw + padR + camGap else 0f
            val side = min(max(leftNeed, rightNeed), maxSide)
            val expandBoost = if (wScale > 1f) 1f + (wScale - 1f) * 0.65f else 1f
            wrapW() + 2f * side * expandBoost
        } else {
            val midGap = if (lw > 0f && rw > 0f) dpf(10f) * wScale else 0f
            val scaleFactor = if (wScale > 1f) wScale else 0.72f + 0.28f * wScale
            (padL + lw + midGap + rw + padR) * scaleFactor
        }
        return rawW.coerceIn(baseCompactW(), maxCompact)
    }

    /**
     * The strip beside the camera at the top of an open card: [left] and
     * [right] sit vertically centred on the lens, so that space is used instead
     * of left empty.
     */
    private fun cameraRow(left: View?, right: View?, w: Int, top: Float): View {
        val n = geometry.notch
        val centre = if (n != null) max(n.exactCenterY() - top, dpf(16f)) else dpf(if (geometry.isLandscape) 14f else 18f)
        val h = max((centre * 2f).toInt(), dp(if (geometry.isLandscape && n == null) 28 else 34))
        // Keep comfortable horizontal clearance from the card's large top corner radius so
        // left icons and right status labels are never clipped by the curve.
        var startM = dp(24)
        var endM = dp(24)
        var sideMax = ((w - wrapW()) / 2 - dp(30)).coerceAtLeast(dp(64))
        if (n != null && !wraps()) {
            // A camera off to one side: push that side's content past the lens.
            val cardLeft = clampCx(anchorXFor(Mode.EXPANDED), w.toFloat()) - w / 2f
            val camL = n.left - cardLeft
            val camR = n.right - cardLeft
            if (camR > 0 && camL < w) {
                if (n.exactCenterX() - cardLeft < w / 2f) startM = max(startM, (camR + dpf(10f)).toInt())
                else endM = max(endM, (w - camL + dpf(10f)).toInt())
            }
            sideMax = (w / 2 - max(startM, endM) - dp(8)).coerceAtLeast(dp(64))
        }
        val row = FrameLayout(context).apply {
            clipChildren = false
            clipToPadding = false
        }
        if (left != null) {
            if (left is TextView) left.maxWidth = sideMax
            row.addView(left, LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT, Gravity.START or Gravity.CENTER_VERTICAL).apply { marginStart = startM })
        }
        if (right != null) {
            if (right is TextView) right.maxWidth = sideMax
            row.addView(right, LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT, Gravity.END or Gravity.CENTER_VERTICAL).apply { marginEnd = endM })
        }
        row.layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, h)
        return row
    }

    private fun card(): LinearLayout = LinearLayout(context).apply {
        orientation = LinearLayout.VERTICAL
    }

    private fun body(): LinearLayout = LinearLayout(context).apply {
        orientation = LinearLayout.VERTICAL
        setPadding(dp(20), dp(10), dp(20), dp(20))
    }

    /** A button in Halo's one look (see [BtnStyle]), lively to the touch. */
    private fun pillButton(label: String, style: BtnStyle, action: () -> Unit): TextView = text(13f, style.fg, true).apply {
        text = label
        gravity = Gravity.CENTER
        setPadding(dp(18), dp(10), dp(18), dp(10))
        background = HaloButtons.background(style, dpf(20f))
        HaloButtons.react(this, style, { hapticsEnabled })
        setOnClickListener {
            action()
        }
    }

    private fun bounce(v: View) {
        v.animate().scaleX(0.94f).scaleY(0.8f).setDuration(70L).setInterpolator(DecelerateInterpolator()).withEndAction {
            v.animate().scaleX(1f).scaleY(1f).setDuration(380L).setInterpolator(android.view.animation.OvershootInterpolator(3.6f)).start()
        }.start()
    }

    private fun appTag(icon: Bitmap?, name: String, accent: Int): View {
        val row = hRow()
        row.addView(sized(roundImage(icon, dpf(5f), Colors.GRAPHITE, R.drawable.ic_bell), dp(17)))
        row.addView(spaced(text(12f, white70, true).apply { text = name; maxWidth = dp(110) }, 6))
        return row
    }

    // =====================================================================
    // Compact content
    // =====================================================================

    private fun syncAllAnimations() {
        val visible = screenActive && mode != Mode.IDLE && mode != Mode.HIDDEN
        val lightRec = isRecordingLight()
        val allowed = visible && !lowPower && !lightRec
        for (i in 0 until activeStatusIcons.size) {
            activeStatusIcons[i].setAnimationAllowed(allowed)
        }
        musicBell?.setAnimationAllowed(allowed)
        for (i in 0 until activePulseViews.size) {
            activePulseViews[i].setAnimationAllowed(allowed)
        }
        if (lightRec) {
            Beat.ensure(context, false)
        }
        if (!visible) {
            jiggling?.cancel()
            jiggling = null
            translationX = 0f
            for (i in 0 until activeEventAnimators.size) activeEventAnimators[i].cancel()
            activeEventAnimators.clear()
            recPulse?.pause()
            alarmShake?.pause()
            wave?.still = true
            musicWave.playing = false
            multiGlyph?.still = true
            multiCardGlyph?.still = true
        } else {
            if (lightRec) recPulse?.pause() else recPulse?.let { if (it.isPaused && allowed) it.resume() }
            alarmShake?.let { if (it.isPaused && allowed) it.resume() }
            wave?.still = !allowed
            val playingMusic = (content as? Content.Music)?.info?.playing == true
            musicWave.playing = playingMusic && allowed && mode == Mode.EXPANDED
            if (musicWave.playing || (allowed && mode == Mode.COMPACT && bubble != null)) invalidate()
            val stillGlyph = !allowed || animScale() <= 0f
            multiGlyph?.still = stillGlyph
            multiCardGlyph?.still = stillGlyph
        }
    }

    private fun trackAnim(a: android.animation.Animator) {
        activeEventAnimators.add(a)
        a.addListener(object : android.animation.AnimatorListenerAdapter() {
            override fun onAnimationEnd(animation: android.animation.Animator) {
                activeEventAnimators.remove(animation)
            }
            override fun onAnimationCancel(animation: android.animation.Animator) {
                activeEventAnimators.remove(animation)
            }
        })
    }

    private fun trackedPulse(color: Int, strength: Float): PulseView = PulseView(context).apply {
        this.color = color
        this.strength = strength
        setAnimationAllowed(screenActive && mode != Mode.IDLE && mode != Mode.HIDDEN && !lowPower)
        activePulseViews.add(this)
    }

    /** Creates the single registered compact icon for [type] directly from [EventRegistry]. */
    private fun eventIcon(
        type: HaloEventType,
        colorOverride: Int = 0,
        descriptionOverride: String? = null,
        sizeDp: Int = 18,
    ): StatusIconView {
        val spec = EventRegistry.specFor(type)
        val col = if (colorOverride != 0) colorOverride else spec.color
        val desc = descriptionOverride?.takeIf { it.isNotBlank() } ?: spec.label
        val still = lowPower || spec.animation == StatusAnimation.STILL
        return StatusIconView(context).apply {
            setKind(spec.icon, col, desc, still = still)
            setAnimationAllowed(screenActive && mode != Mode.IDLE && mode != Mode.HIDDEN && !lowPower)
            layoutParams = LinearLayout.LayoutParams(dp(sizeDp), dp(sizeDp))
            activeStatusIcons.add(this)
        }
    }

    private fun compactTorch(): Sides = Sides(
        eventIcon(HaloEventType.FLASHLIGHT_ON, Colors.INK, "Flashlight on", 18),
        eventIcon(HaloEventType.DONE, Colors.GREEN, "On", 16),
        dp(18),
        dp(16),
        dp(16),
    )

    private fun compactMusic(info: MusicInfo): Sides {
        Beat.ensure(context, info.playing && !lowPower)
        musicBoundTrackKey = info.trackKey
        // Tiny: a round cover on one side, the beat on the other.
        val art = roundImage(info.art, dpf(10f), info.accent, R.drawable.ic_note)
        artImage = art
        if (animScale() > 0f && !lowPower) {
            art.scaleX = 0.6f
            art.scaleY = 0.6f
            art.animate().scaleX(1f).scaleY(1f).setDuration(300L)
                .setInterpolator(android.view.animation.OvershootInterpolator(2.4f)).withLayer().start()
        }
        val w = WaveformView(context).apply {
            color = Colors.INK
            playing = info.playing
            still = lowPower
        }
        wave = w
        return Sides(art, w, dp(20), dp(12), dp(13))
    }

    /**
     * Event capsules: a status moment (charging, Wi-Fi, Bluetooth, earbuds,
     * power saving, silent, Do Not Disturb, saved…) as a little animated
     * scene, not just an icon and a word:
     *
     * - the icon sits in a glowing badge of its own colour and acts out the
     *   event (a bell rings, a bolt flashes, Wi-Fi arcs light up one by one,
     *   a moon swings in, Bluetooth pulses);
     * - On/Off things get a real little switch that flips with a springy
     *   overshoot;
     * - battery things fill up a battery to the level (with a bolt when
     *   charging); earbuds fill a ring;
     * - saved and done draw a tick.
     *
     * Everything comes in one after another with bounce: the badge pops,
     * the title slides in, then the right side.
     */
    private fun compactPop(pop: Pop): Sides {
        // Settings preview: built exactly like a notification pill, so it's the size your pills really are.
        if (pop.kind == "preview") {
            val av = roundImage(null, dpf(12f), Colors.GRAPHITE, R.drawable.ic_bell)
            return Sides(av, null, dp(24))
        }
        val accent = if (pop.accent == 0) Colors.INK else pop.accent
        val pct = pop.value.removeSuffix("%").toIntOrNull()
        val fullDesc = listOf(pop.title, pop.value).filter { it.isNotBlank() }.joinToString(" ").ifBlank { EventRegistry.specFor(pop.eventType).label }
        fun numericText(t: String, c: Int) = text(12.5f, c, true).apply {
            text = t
            fontFeatureSettings = "tnum"
        }

        when (pop.eventType) {
            HaloEventType.CHARGING -> {
                val left = eventIcon(HaloEventType.CHARGING, Colors.GREEN, fullDesc, 18)
                val right = numericText(if (pct != null) "$pct%" else "", Colors.GREEN)
                if (pct != null) fill(pct / 100f, delay = 140L, ms = 520L) { right.text = "${(it * 100).toInt()}%" }
                return Sides(left, right, dp(18))
            }
            HaloEventType.BATTERY_FULL, HaloEventType.BATTERY_LOW -> {
                val col = if (pop.eventType == HaloEventType.BATTERY_FULL) Colors.GREEN else accent
                val left = eventIcon(pop.eventType, col, fullDesc, 18)
                val right = numericText(if (pct != null) "$pct%" else "100%", col)
                return Sides(left, right, dp(18))
            }
            HaloEventType.RINGER_NORMAL, HaloEventType.RINGER_SILENT, HaloEventType.RINGER_VIBRATE -> {
                val left = eventIcon(pop.eventType, accent, fullDesc, 18)
                if (pop.eventType == HaloEventType.RINGER_VIBRATE) {
                    jiggle(dpf(2.5f), 8, 460L)
                    if (hapticsEnabled) performHapticFeedback(HapticFeedbackConstants.LONG_PRESS)
                } else if (pop.eventType == HaloEventType.RINGER_NORMAL) {
                    jiggle(dpf(3f), 5, 520L)
                }
                return Sides(left, null, dp(18))
            }
            HaloEventType.DEVICE_CONNECTED, HaloEventType.DEVICE_DISCONNECTED -> {
                val connected = pop.eventType == HaloEventType.DEVICE_CONNECTED
                val left = eventIcon(if (connected) HaloEventType.BLUETOOTH_ON else HaloEventType.BLUETOOTH_OFF, accent, fullDesc, 18)
                val right = eventIcon(pop.eventType, 0, fullDesc, 17)
                return Sides(left, right, dp(18), dp(17), dp(17))
            }
            HaloEventType.WIFI_CONNECTED, HaloEventType.WIFI_DISCONNECTED -> {
                val up = pop.eventType == HaloEventType.WIFI_CONNECTED
                val left = eventIcon(pop.eventType, accent, fullDesc, 18)
                val right = eventIcon(
                    if (up) HaloEventType.DEVICE_CONNECTED else HaloEventType.DEVICE_DISCONNECTED,
                    0,
                    fullDesc,
                    17,
                )
                return Sides(left, right, dp(18), dp(17), dp(17))
            }
            HaloEventType.HOTSPOT_ON, HaloEventType.HOTSPOT_OFF,
            HaloEventType.BLUETOOTH_ON, HaloEventType.BLUETOOTH_OFF,
            HaloEventType.DND_ON, HaloEventType.DND_OFF,
            HaloEventType.AIRPLANE_ON, HaloEventType.AIRPLANE_OFF,
            HaloEventType.POWER_SAVER_ON, HaloEventType.POWER_SAVER_OFF -> {
                val left = eventIcon(pop.eventType, accent, fullDesc, 18)
                val sw = MiniSwitch(context).apply {
                    color = accent
                    contentDescription = fullDesc
                    val on = pop.value.equals("On", true)
                    setOn(!on, animate = false)
                    postDelayed({ if (isAttachedToWindow) setOn(on, animate = true) }, 240L)
                }
                return Sides(left, sw, dp(18))
            }
            HaloEventType.BUDS_BATTERY -> {
                val left = eventIcon(HaloEventType.BUDS_BATTERY, accent, fullDesc, 18)
                val col = if (pct != null && pct <= 20) Colors.RED else Color.WHITE
                val right = hRow().apply {
                    addView(numericText(pop.value, col))
                    val ring = ProgressRing(context).apply { color = if (pct != null && pct <= 20) Colors.RED else Colors.GREEN; progress = 0f }
                    addView(ring, LinearLayout.LayoutParams(dp(14), dp(14)).apply { marginStart = dp(5) })
                    fill((pct ?: 0) / 100f) { ring.progress = it }
                }
                return Sides(left, right, dp(18))
            }
            HaloEventType.COPIED -> {
                val left = eventIcon(HaloEventType.COPIED, Colors.INK, fullDesc, 18)
                val right = eventIcon(HaloEventType.DONE, Colors.GREEN, "Copied", 16)
                return Sides(left, right, dp(18), dp(16), dp(16))
            }
            HaloEventType.SAVED, HaloEventType.DONE, HaloEventType.FAILED, HaloEventType.PREPARING -> {
                val left = eventIcon(pop.eventType, if (pop.eventType == HaloEventType.PREPARING) accent else 0, fullDesc, 18)
                return Sides(left, null, dp(18))
            }
            else -> {
                // Unknown or generic event: strictly show the neutral registry icon (plus numeric token if purely numeric),
                // never a truncated word and never guessing delivery, call, or download.
                val left = eventIcon(HaloEventType.UNKNOWN, accent, fullDesc, 18)
                val numericVal = pop.value.takeIf { Regex("^[vV]?\\d[\\d.:%\\s]*$").matches(it.trim()) }
                val right = numericVal?.let { numericText(it, accent) }
                return Sides(left, right, dp(18))
            }
        }
    }

    /** Runs a 0..1 value over [ms] after [delay] with an eased stop (for fills and ticks). */
    private fun fill(to: Float, delay: Long = 240L, ms: Long = 620L, set: (Float) -> Unit) {
        if (animScale() <= 0f || lowPower) {
            set(to)
            return
        }
        set(0f)
        android.animation.ValueAnimator.ofFloat(0f, to).apply {
            startDelay = delay
            duration = ms
            interpolator = DecelerateInterpolator(2.2f)
            addUpdateListener { set(it.animatedValue as Float) }
            trackAnim(this)
            start()
        }
    }

    private var jiggling: android.animation.Animator? = null

    /** The whole island shakes side to side [times] times, fading out (for ring and vibrate). */
    private fun jiggle(amount: Float, times: Int, ms: Long) {
        if (animScale() <= 0f || !screenActive) return
        jiggling?.cancel()
        translationX = 0f
        val vals = FloatArray(times + 2)
        for (i in 1..times) vals[i] = (if (i % 2 == 0) amount else -amount) * (1f - (i - 1f) / times)
        jiggling = android.animation.ObjectAnimator.ofFloat(this, View.TRANSLATION_X, *vals).apply {
            duration = ms
            interpolator = android.view.animation.LinearInterpolator()
            addListener(object : android.animation.AnimatorListenerAdapter() {
                override fun onAnimationCancel(animation: android.animation.Animator) {
                    translationX = 0f
                }
                override fun onAnimationEnd(animation: android.animation.Animator) {
                    translationX = 0f
                }
            })
            start()
        }
    }

    /** On a call: unified swinging ring icon while ringing, pulsing handset while active. */
    private fun compactCall(c: CallInfo): Sides {
        if (c.ringing) {
            val left = eventIcon(HaloEventType.CALL_RINGING, Colors.GREEN, "Incoming call from ${c.name}", 18)
            val right = eventIcon(HaloEventType.PREPARING, Colors.GREEN, "Ringing", 16)
            return Sides(left, right, dp(18), dp(16), dp(16))
        }
        val left = eventIcon(HaloEventType.CALL_ACTIVE, Colors.GREEN, "Call with ${c.name}", 18)
        if (c.connecting || c.startedAt <= 0L) {
            val right = eventIcon(HaloEventType.PREPARING, Colors.GREEN, "Calling ${c.name}", 16)
            return Sides(left, right, dp(18), dp(16), dp(16))
        }
        val t = text(12.5f, Colors.GREEN, true).apply { fontFeatureSettings = "tnum" }
        timerText = t
        return Sides(left, t, dp(18))
    }

    private var lockGlyph: LockGlyph? = null

    private var unlockCheck: CheckGlyph? = null

    /**
     * Locked: a padlock beside the camera that drops in and clicks shut.
     * Unlocked: the island springs a little wider, the padlock pops open and
     * turns green, and a tick draws itself on the right, then it all tucks
     * away. Everything moves on the view's own layer (scale, rotation,
     * alpha) so nothing re-lays out mid-animation.
     */
    private fun compactLock(c: Content.Lock): Sides {
        val g = LockGlyph(context).apply {
            color = Color.WHITE
            open = if (c.unlocked) 0f else 0.7f
        }
        lockGlyph = g
        if (c.unlocked) {
            val tick = CheckGlyph(context).apply { color = Colors.GREEN }
            unlockCheck = tick
            post { animateUnlock() }
            return Sides(g, tick, dp(18), dp(20), dp(20))
        }
        if (animScale() <= 0f) {
            g.open = 0f
            return Sides(g, null, dp(18))
        }
        g.scaleX = 0.3f
        g.scaleY = 0.3f
        g.translationY = -dpf(6f)
        g.animate().scaleX(1f).scaleY(1f).translationY(0f).setStartDelay(90L).setDuration(380L)
            .setInterpolator(android.view.animation.OvershootInterpolator(3f)).withLayer().start()
        // The shackle clicks shut, then a quick wobble.
        android.animation.ValueAnimator.ofFloat(0.7f, 0f).apply {
            startDelay = 260L
            duration = 220L
            interpolator = android.view.animation.OvershootInterpolator(4f)
            addUpdateListener { g.open = (it.animatedValue as Float).coerceAtLeast(-0.08f) }
            doOnEndCompat { wobble(g, 7f) }
            trackAnim(this)
            start()
        }
        return Sides(g, null, dp(18))
    }

    /** The screen just woke on the lock screen: play the padlock's drop-in again. */
    fun replayLock() {
        val g = lockGlyph ?: return
        if (g.tag == "done") return
        g.animate().cancel()
        g.scaleX = 0.3f
        g.scaleY = 0.3f
        g.open = 0.7f
        g.animate().scaleX(1f).scaleY(1f).setStartDelay(60L).setDuration(380L)
            .setInterpolator(android.view.animation.OvershootInterpolator(3f)).start()
        android.animation.ValueAnimator.ofFloat(0.7f, 0f).apply {
            startDelay = 220L
            duration = 220L
            interpolator = android.view.animation.OvershootInterpolator(4f)
            addUpdateListener { g.open = (it.animatedValue as Float).coerceAtLeast(-0.08f) }
            doOnEndCompat { wobble(g, 7f) }
            start()
        }
    }

    /** A quick decaying side-to-side shake. */
    private fun wobble(v: View, deg: Float) {
        if (animScale() <= 0f) return
        android.animation.ObjectAnimator.ofFloat(v, View.ROTATION, 0f, deg, -deg * 0.7f, deg * 0.4f, -deg * 0.15f, 0f).apply {
            duration = 300L
            trackAnim(this)
            start()
        }
    }

    private fun android.animation.Animator.doOnEndCompat(action: () -> Unit) {
        addListener(object : android.animation.AnimatorListenerAdapter() {
            override fun onAnimationEnd(animation: android.animation.Animator) = action()
        })
    }

    /**
     * The unlock moment (timed like DroidBubble's: content in ~130 ms, the
     * tick ~110 ms after, a soft bouncy spring): the shackle pops open with
     * a spring while the padlock flashes green, then the tick draws itself
     * on and lands with a bounce. One tick of vibration as it opens.
     */
    private fun animateUnlock() {
        val g = lockGlyph ?: return
        if (g.tag == "done") return
        g.tag = "done"
        if (animScale() <= 0f) {
            g.open = 1f
            g.color = Colors.GREEN
            g.invalidate()
            unlockCheck?.let { t -> t.progress = 1f }
            haptic()
            return
        }
        g.open = 0f
        android.animation.ValueAnimator.ofFloat(0f, 1f).apply {
            startDelay = 60L
            duration = 320L
            interpolator = android.view.animation.OvershootInterpolator(3f)
            addUpdateListener { g.open = it.animatedValue as Float }
            start()
        }
        android.animation.ValueAnimator.ofArgb(Color.WHITE, Colors.GREEN).apply {
            startDelay = 80L
            duration = 180L
            addUpdateListener { g.color = it.animatedValue as Int; g.invalidate() }
            start()
        }
        g.scaleX = 0.85f
        g.scaleY = 0.85f
        g.animate().scaleX(1f).scaleY(1f).setStartDelay(60L).setDuration(420L)
            .setInterpolator(android.view.animation.OvershootInterpolator(3.4f)).withLayer().start()
        unlockCheck?.let { t ->
            t.progress = 0f
            t.scaleX = 0.4f
            t.scaleY = 0.4f
            t.animate().scaleX(1f).scaleY(1f).setStartDelay(170L).setDuration(420L)
                .setInterpolator(android.view.animation.OvershootInterpolator(2.6f)).withLayer().start()
            android.animation.ValueAnimator.ofFloat(0f, 1f).apply {
                startDelay = 170L
                duration = 260L
                interpolator = DecelerateInterpolator(1.6f)
                addUpdateListener { t.progress = it.animatedValue as Float }
                start()
            }
        }
        postDelayed({ haptic() }, 70L)
    }

    // ----- Screen recording -----

    /** Makes the island's red edge breathe while recording. */
    private var recPulse: android.animation.ValueAnimator? = null
    private var recCount: android.animation.ValueAnimator? = null

    /** 3, 2, 1: each new number lands with a pop and a tick. */
    private fun showCount(tv: TextView, n: Int, animate: Boolean = true) {
        val label = if (n > 0) n.toString() else "●"
        if (tv.text == label) return
        tv.text = label
        if (!animate || animScale() <= 0f) {
            if (n > 0) haptic()
            return
        }
        tv.scaleX = 1.7f
        tv.scaleY = 1.7f
        tv.alpha = 0.2f
        tv.animate().scaleX(1f).scaleY(1f).alpha(1f).setDuration(340L)
            .setInterpolator(android.view.animation.OvershootInterpolator(2.6f)).start()
        if (n > 0) haptic()
    }

    /**
     * Compact recording.
     *  - Counting down: a red ring around the dot drains smoothly over the
     *    3 seconds while 3, 2, 1 pop in on the right.
     *  - Recording: the dot lands with a bounce, a red ripple spreads from
     *    it, and the island's edge glows red and gently breathes.
     *  - Paused: everything goes still and grey.
     */
    private fun compactRec(r: RecInfo): Sides {
        if (r.saving) {
            val left = eventIcon(HaloEventType.PREPARING, Colors.INK, "Saving recording", 18)
            compactStatusIcon = left
            val spinner = DoneRing(context).apply {
                color = Colors.INK
                doneColor = Colors.GREEN
                thickness = 0.16f
                progress = -1f
                contentDescription = "Saving recording"
            }
            glow = 0.25f
            return Sides(left, spinner, dp(18), dp(18), dp(18))
        }
        val counting = r.countdownUntil > 0L
        val box = FrameLayout(context).apply { clipChildren = false }
        if (counting) {
            val ring = ProgressRing(context).apply { color = Colors.RED }
            box.addView(ring, FrameLayout.LayoutParams(dp(22), dp(22), Gravity.CENTER))
            val left = (r.countdownUntil - SystemClock.elapsedRealtime()).coerceIn(0L, 3_000L)
            ring.progress = left / 3_000f
            // Ring and number read the same clock on every screen frame, so
            // each third of the ring empties exactly as its number shows. A
            // frame loop, not an animator: animators follow the phone's
            // animation speed setting (0.5x, off), which froze the ring
            // while the numbers kept going.
            val pop = android.view.animation.OvershootInterpolator(2.6f)
            val loop = object : Runnable {
                override fun run() {
                    val now = (r.countdownUntil - SystemClock.elapsedRealtime()).coerceIn(0L, 3_000L)
                    ring.progress = now / 3_000f
                    timerText?.let { tv ->
                        showCount(tv, r.countdown(), animate = false)
                        // The pop of each number, from the same clock: it lands
                        // as its third of the ring starts to drain.
                        val since = if (now == 0L) 1_000L else (1_000L - now % 1_000L) % 1_000L
                        val t = (since / 340f).coerceIn(0f, 1f)
                        val o = pop.getInterpolation(t)
                        tv.scaleX = 1.7f - 0.7f * o
                        tv.scaleY = tv.scaleX
                        tv.alpha = 0.2f + 0.8f * t
                    }
                    if (now > 0L && ring.isAttachedToWindow) ring.postOnAnimation(this)
                }
            }
            ring.addOnAttachStateChangeListener(object : OnAttachStateChangeListener {
                override fun onViewAttachedToWindow(v: View) = v.postOnAnimation(loop)
                override fun onViewDetachedFromWindow(v: View) {
                    v.removeCallbacks(loop)
                }
            })
        } else if (r.paused) {
            val pausedIcon = eventIcon(HaloEventType.RECORDING_PAUSED, Colors.SILVER, "Recording paused", 17)
            compactStatusIcon = pausedIcon
            box.addView(pausedIcon, FrameLayout.LayoutParams(dp(17), dp(17), Gravity.CENTER))
        } else {
            val recIcon = eventIcon(HaloEventType.RECORDING, Colors.RED, "Recording", 18)
            compactStatusIcon = recIcon
            box.addView(recIcon, FrameLayout.LayoutParams(dp(18), dp(18), Gravity.CENTER))
        }
        if (counting) {
            val dot = View(context).apply {
                background = GradientDrawable().apply {
                    shape = GradientDrawable.OVAL
                    setColor(Colors.RED)
                }
            }
            box.addView(dot, FrameLayout.LayoutParams(dp(8), dp(8), Gravity.CENTER))
        }
        val tv = text(if (counting) 16f else 13f, if (r.paused) Colors.SILVER else Color.WHITE, true).apply {
            gravity = Gravity.CENTER
            fontFeatureSettings = "tnum"
        }
        timerText = tv
        if (!counting && !r.paused) {
            // Keep a crisp steady red rim while recording instead of a 60fps breathing loop,
            // so the island only redraws once per second when the clock changes.
            haptic()
            recPulse?.cancel()
            recPulse = null
            glow = 0.44f
        }
        return Sides(box, tv, dp(26))
    }

    /**
     * Open: "Recording" with the app's name, a big running time, then
     * Pause / Resume and a red Stop. Shows a smooth "Saving" card while
     * joining video and phone sound.
     */
    private fun buildExpandedRec(r: RecInfo, w: Int, top: Float): View {
        val col = card()
        if (r.saving) {
            val tag = hRow()
            tag.addView(eventIcon(HaloEventType.PREPARING, Colors.INK, "Saving recording", 16), LinearLayout.LayoutParams(dp(16), dp(16)))
            tag.addView(spaced(text(12f, Color.WHITE, true).apply { text = "Saving" }, 6))
            col.addView(cameraRow(tag, text(12f, white55, false).apply { text = "Movies/Halo" }, w, top))
            val b = body()
            val row = hRow()
            val spinner = DoneRing(context).apply {
                color = Colors.INK
                doneColor = Colors.GREEN
                thickness = 0.11f
                progress = -1f
            }
            row.addView(spinner, LinearLayout.LayoutParams(dp(36), dp(36)))
            val texts = LinearLayout(context).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(dp(14), 0, 0, 0)
            }
            texts.addView(text(16f, Color.WHITE, true).apply { text = "Saving recording" })
            texts.addView(text(12.5f, white70, false).apply {
                text = "Joining video and sound"
                setPadding(0, dp(3), 0, 0)
            })
            row.addView(texts, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
            b.addView(row)
            col.addView(b)
            return col
        }
        val dot = View(context).apply {
            background = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(if (r.paused) Colors.GREY else Colors.RED)
            }
        }
        val tag = hRow()
        val dotBox = FrameLayout(context).apply { clipChildren = false }
        dotBox.addView(dot, FrameLayout.LayoutParams(dp(9), dp(9), Gravity.CENTER))
        tag.addView(dotBox, LinearLayout.LayoutParams(dp(18), dp(18)))
        tag.addView(spaced(text(12f, if (r.paused) white70 else Colors.RED, true).apply {
            text = when {
                r.countdownUntil > 0L -> "Starting"
                r.paused -> "Paused"
                else -> "Recording"
            }
        }, 4))
        col.addView(cameraRow(tag, text(12f, white55, false).apply { text = if (r.own) "Screen" else r.appName }, w, top))
        val b = body()
        val row = hRow()
        val big = text(40f, if (r.paused) Colors.SILVER else Color.WHITE, false).apply {
            typeface = Typeface.create("sans-serif-light", Typeface.NORMAL)
            fontFeatureSettings = "tnum"
        }
        timerText = big
        row.addView(big, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        val canPause = r.own || (if (r.paused) r.resumeIntent else r.pauseIntent) != null
        if (canPause && r.countdownUntil == 0L) {
            row.addView(roundButton(if (r.paused) R.drawable.ic_play else R.drawable.ic_pause, Colors.GRAPHITE) {
                host.recPause()
            }.apply { setColorFilter(Color.WHITE) })
            row.addView(View(context), LinearLayout.LayoutParams(dp(12), 1))
        }
        row.addView(roundButton(if (r.countdownUntil > 0L) R.drawable.ic_close else R.drawable.ic_stop, Colors.RED) {
            host.recStop()
            expanded = false
            refresh()
        }.apply { setColorFilter(Color.WHITE) })
        b.addView(row)
        col.addView(b)
        return col
    }

    /** On the pill: a ring that empties as a timer runs down (an icon for a stopwatch), and the time in steady digits. */
    private fun compactTimer(): Sides {
        val t = (content as? Content.Timer)?.timer
        val left: View = if (t != null && t.countDown) {
            FrameLayout(context).apply {
                contentDescription = t.label.ifEmpty { "Timer" }
                val ring = ProgressRing(context).apply { color = Colors.ORANGE }
                timerRing = ring
                addView(ring, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT))
                addView(eventIcon(HaloEventType.TIMER, Colors.ORANGE, t.label.ifEmpty { "Timer" }, 13), LayoutParams(dp(13), dp(13), Gravity.CENTER))
            }
        } else {
            eventIcon(HaloEventType.TIMER, Colors.ORANGE, t?.label?.ifEmpty { "Stopwatch" } ?: "Timer", 17)
        }
        if (t != null && t.anchor == 0L && !Regex("\\d+:\\d{2}").containsMatchIn(t.pausedText)) {
            val right = eventIcon(HaloEventType.PAUSED, Colors.SILVER, "Timer paused", 17)
            return Sides(left, right, dp(if (t.countDown) 20 else 17), dp(17), dp(17))
        }
        val tv = text(13f, if (t?.anchor == 0L) Colors.SILVER else Color.WHITE, true).apply { fontFeatureSettings = "tnum" }
        timerText = tv
        updateTimer()
        removeCallbacks(timerTick)
        post(timerTick)
        return Sides(left, tv, dp(if (t?.countDown == true) 20 else 17))
    }

    // ----- Timer and stopwatch -----
    private var timerRing: ProgressRing? = null
    private var timerBar: ProgressLine? = null
    private var timerEnds: TextView? = null
    private var timerHund: TextView? = null
    /** The longest a timer has had left (its full length, as near as Halo can tell), by timer. */
    private val timerTotals = HashMap<String, Long>()

    /**
     * Ticks exactly on the second the clock app does (not just "every half
     * second", which drifted up to half a second off), and every frame for
     * the hundredths while an open stopwatch runs.
     */
    private val timerTick = object : Runnable {
        override fun run() {
            val t = (content as? Content.Timer)?.timer ?: return
            if (mode == Mode.HIDDEN) return
            updateTimer()
            if (t.anchor == 0L) return
            if (timerHund != null && !t.countDown) {
                postOnAnimation(this)
                return
            }
            val now = System.currentTimeMillis()
            val into = if (t.countDown) Math.floorMod(t.anchor - now, 1000L) else Math.floorMod(now - t.anchor, 1000L)
            val wait = if (t.countDown) into + 4L else 1000L - into + 4L
            postDelayed(this, wait.coerceIn(16L, 1004L))
        }
    }

    /**
     * An alert as the smallest pill: just the photo (with the app's badge)
     * beside the camera. Tap it (or pull it down) for the whole notification.
     */
    private fun compactNote(n: NotifInfo): Sides {
        val avatar = FrameLayout(context).apply { clipChildren = false }
        avatar.addView(roundImage(n.icon, dpf(11f), n.accent, R.drawable.ic_bell), LayoutParams(dp(22), dp(22), Gravity.CENTER))
        // The app's icon as a little badge when the big picture is a contact photo.
        if (n.rich.avatar != null && n.rich.appIcon != null) {
            avatar.addView(roundImage(n.rich.appIcon, dpf(5f), n.accent, R.drawable.ic_bell).apply {
                background = GradientDrawable().apply {
                    shape = GradientDrawable.OVAL
                    setColor(Color.BLACK)
                }
                setPadding(dp(1), dp(1), dp(1), dp(1))
            }, LayoutParams(dp(11), dp(11), Gravity.END or Gravity.BOTTOM).apply {
                marginEnd = -dp(2)
                bottomMargin = -dp(2)
            })
        }
        // In: the photo pops in with a spin, and a ring ripples out from it like a ping.
        val holder = FrameLayout(context).apply { clipChildren = false }
        val ping = PingRing(context).apply { color = if (n.accent == 0) Color.WHITE else lighten(n.accent) }
        holder.addView(ping, LayoutParams(dp(32), dp(32), Gravity.CENTER))
        holder.addView(avatar, LayoutParams(dp(24), dp(24), Gravity.CENTER))
        if (animScale() > 0f) {
            avatar.scaleX = 0.1f
            avatar.scaleY = 0.1f
            avatar.rotation = -45f
            avatar.animate().scaleX(1f).scaleY(1f).rotation(0f).setStartDelay(40L).setDuration(480L).setInterpolator(android.view.animation.OvershootInterpolator(4f)).start()
            ping.play(160L)
        }
        return Sides(holder, null, dp(24))
    }

    private fun compactTransfer(transfers: List<TransferInfo>): Sides {
        val list = transfers.ifEmpty { return Sides(null, null) }
        if (list.size == 1) {
            val t = list[0]
            val displayType = EventRegistry.transferDisplayType(t.eventType, t.paused, t.done)
            val spec = EventRegistry.specFor(displayType)
            val deleting = t.eventType == HaloEventType.GALLERY_DELETE
            val desc = listOf(t.appName, t.title, t.detail).filter { it.isNotBlank() }.joinToString(" ").ifBlank { spec.label }
            multiGlyph = null
            val stIcon = eventIcon(displayType, spec.color, desc, 17)
            compactStatusIcon = stIcon
            val left = hRow(
                sized(roundImage(t.icon, dpf(9f), Colors.GRAPHITE, kindIcon(t)), dp(18)),
                sized(stIcon, dp(17)).apply { (layoutParams as LinearLayout.LayoutParams).marginStart = dp(5) },
            )
            val r = DoneRing(context).apply {
                color = if (t.paused && !t.done) Colors.SILVER else if (deleting) Colors.RED else Colors.INK
                doneColor = Colors.GREEN
                progress = t.progress
            }
            transferRing = r
            if (t.done) r.post { finishTransferMorph() }
            val pct = text(11.5f, if (t.paused) Colors.SILVER else Color.WHITE, true).apply {
                text = if (t.progress >= 0f) pctText(t) else ""
                visibility = if (!t.done && t.progress >= 0f) View.VISIBLE else View.GONE
                fontFeatureSettings = "tnum"
            }
            compactTransferPct = pct
            val waitIcon = eventIcon(HaloEventType.PREPARING, if (t.paused) Colors.SILVER else Colors.INK, "Preparing", 16).apply {
                visibility = if (!t.done && t.progress < 0f) View.VISIBLE else View.GONE
            }
            compactRightIcon = waitIcon
            val right = hRow(
                pct,
                sized(waitIcon, dp(16)),
                sized(r, dp(18)).apply { (layoutParams as LinearLayout.LayoutParams).marginStart = dp(5) },
            )
            return Sides(left, right)
        }

        val agg = IslandStore.transferAggregateProgress(list)
        val doneCount = list.count { it.done }
        val activeCount = list.count { !it.done && !it.paused }
        val allDone = doneCount == list.size
        lastMultiDoneCount = doneCount

        val glyph = MultiTransferGlyph(context).apply {
            this.activeCount = activeCount.coerceAtLeast(1)
            paused = activeCount == 0 && !allDone
            done = allDone
            color = if (activeCount == 0 && !allDone) Colors.SILVER else Colors.INK
            doneColor = Colors.GREEN
            still = lowPower || animScale() <= 0f
        }
        multiGlyph = glyph
        val countText = text(12f, if (allDone) Colors.GREEN else Color.WHITE, true).apply {
            text = compactMultiCountText(list.size, doneCount)
            fontFeatureSettings = "tnum"
        }
        compactTransferCount = countText
        val left = hRow(sized(glyph, dp(17)), spaced(countText, 5))

        val segN = min(list.size, 4)
        val mr = MultiRing(context).apply {
            color = if (activeCount == 0 && !allDone) Colors.SILVER else Colors.INK
            doneColor = Colors.GREEN
            thickness = 0.13f
            progress = agg
            segments = FloatArray(segN) { list[it].progress }
            segmentDone = BooleanArray(segN) { list[it].done }
        }
        multiRing = mr
        if (allDone) mr.post { finishTransferMorph() }

        val pct = text(11.5f, if (activeCount == 0) Colors.SILVER else Color.WHITE, true).apply {
            text = if (agg >= 0f) aggPctText(agg) else ""
            visibility = if (!allDone && agg >= 0f) View.VISIBLE else View.GONE
            fontFeatureSettings = "tnum"
        }
        compactTransferPct = pct
        val right = hRow(pct, sized(mr, dp(20)).apply { (layoutParams as LinearLayout.LayoutParams).marginStart = dp(5) })
        return Sides(left, right)
    }

    private fun compactSiphon(s: SiphonInfo): Sides {
        val sending = s.stage == SiphonStage.SENDING
        val type = if (sending) HaloEventType.SIPHON_SEND else HaloEventType.SIPHON_SCAN
        val left = eventIcon(type, 0, if (sending) "Starting Siphon download" else "Scanning link", 18)
        compactStatusIcon = left
        val right = eventIcon(
            if (sending) HaloEventType.DONE else HaloEventType.PREPARING,
            if (sending) Colors.GREEN else Colors.INK,
            if (sending) "Sending" else "Scanning link",
            16,
        )
        compactRightIcon = right
        return Sides(left, right, dp(18), dp(16), dp(16))
    }

    // ----- One-time codes -----

    /** Copies the code (marked sensitive, so Android doesn't show it in its clipboard preview). */
    private fun copyCode(o: OtpInfo) {
        try {
            val cm = context.getSystemService(android.content.ClipboardManager::class.java) ?: return
            val clip = android.content.ClipData.newPlainText("Code", o.code)
            if (android.os.Build.VERSION.SDK_INT >= 33) {
                clip.description.extras = android.os.PersistableBundle().apply { putBoolean(android.content.ClipDescription.EXTRA_IS_SENSITIVE, true) }
            }
            cm.setPrimaryClip(clip)
        } catch (_: Exception) {
        }
        if (hapticsEnabled) performHapticFeedback(HapticFeedbackConstants.CONFIRM)
    }

    /** The code spaced out like a keypad display: "482 193". */
    private fun spacedCode(c: String) = if (c.length == 6) c.substring(0, 3) + " " + c.substring(3) else c.toCharArray().joinToString(" ")

    /** Compact: a key on the left, the code on the right. */
    private fun compactOtp(o: OtpInfo): Sides {
        val key = icon(R.drawable.ic_key, Colors.INK)
        val code = text(13.5f, Color.WHITE, true).apply {
            text = spacedCode(o.code)
            fontFeatureSettings = "tnum"
            letterSpacing = 0.06f
        }
        if (animScale() > 0f) {
            key.rotation = -60f
            key.animate().rotation(0f).setDuration(520L).setInterpolator(android.view.animation.OvershootInterpolator(3f)).withLayer().start()
        }
        if (hapticsEnabled) performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
        return Sides(key, code, dp(16))
    }

    /**
     * Open: the app, then the code big in separate digit tiles that drop in
     * one after another, a Copy button that turns into "Copied ✓", and
     * Copy and open (copies, then opens the message's app).
     */
    private fun buildOtp(o: OtpInfo, w: Int, top: Float): View {
        val col = card()
        val tag = hRow(sized(icon(R.drawable.ic_key, Colors.INK), dp(13)), spaced(text(12f, white70, true).apply { text = "Code from ${o.appName}" }, 6))
        col.addView(cameraRow(tag, null, w, top))
        val b = body()
        val tiles = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
        }
        val n = o.code.length
        val tileW = ((w - dp(40) - dp(6) * (n - 1)) / n).coerceAtMost(dp(44))
        o.code.forEachIndexed { i, ch ->
            val t = text(24f, Color.WHITE, true).apply {
                text = ch.toString()
                gravity = Gravity.CENTER
                fontFeatureSettings = "tnum"
                background = GradientDrawable().apply {
                    setColor(Color.argb(30, 255, 255, 255))
                    cornerRadius = dpf(12f)
                    setStroke(dp(1), Color.argb(26, 255, 255, 255))
                }
                if (animScale() > 0f) {
                    alpha = 0f
                    translationY = -dpf(14f)
                    animate().alpha(1f).translationY(0f).setStartDelay(80L + i * 45L).setDuration(420L).setInterpolator(android.view.animation.OvershootInterpolator(2.4f)).withLayer().start()
                }
            }
            tiles.addView(t, LinearLayout.LayoutParams(tileW, dp(52)).apply { if (i > 0) marginStart = dp(6) })
            // A gap in the middle of a 6 digit code, like it's usually read.
            if (n == 6 && i == 2) tiles.addView(View(context), LinearLayout.LayoutParams(dp(6), 1))
        }
        b.addView(tiles)
        val buttons = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(0, dp(14), 0, 0)
        }
        lateinit var copy: TextView
        copy = pillButton("Copy", BtnStyle.MAIN) {
            copyCode(o)
            copy.text = "Copied ✓"
            copy.animate().scaleX(1.06f).scaleY(1.06f).setDuration(90).withEndAction {
                copy.animate().scaleX(1f).scaleY(1f).setDuration(320).setInterpolator(android.view.animation.OvershootInterpolator(3f)).start()
            }.start()
            // Done with it: back to the camera a moment later.
            postDelayed({ if ((content as? Content.Otp)?.otp?.key == o.key) IslandStore.setOtp(null) }, 900L)
        }
        buttons.addView(copy, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply { marginEnd = dp(8) })
        buttons.addView(pillButton("Copy and open", BtnStyle.CLEAR) {
            copyCode(o)
            host.send(o.contentIntent)
            IslandStore.setOtp(null)
        }, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        b.addView(buttons)
        col.addView(b)
        return col
    }

    // ----- Rides and deliveries -----
    private var liveEta: TextView? = null
    private var liveStatus: TextView? = null

    private fun etaText(l: LiveInfo) = when {
        l.stage >= 4 -> if (l.ride) "Done" else "Delivered"
        l.stage == 3 -> if (l.ride) "Here" else "Arriving"
        l.etaMin == 0 -> "Now"
        l.etaMin > 0 -> "${l.etaMin} min"
        else -> LiveStatus.stageNames(l.ride)[l.stage.coerceIn(0, 4)]
    }

    /** Compact: the app on the left, minutes away (or an animated status icon, never truncated words) on the right. */
    private fun compactLive(l: LiveInfo): Sides {
        val left = roundImage(l.icon, dpf(10f), Colors.GRAPHITE, if (l.ride) R.drawable.ic_car else R.drawable.ic_scooter).apply {
            contentDescription = "${l.appName}: ${etaText(l)}"
        }
        val tint = if (l.stage >= 3) Colors.GREEN else Color.WHITE
        if (l.etaMin > 0 && l.stage < 4) {
            val right = text(12.5f, tint, true).apply {
                text = "${l.etaMin}m"
                fontFeatureSettings = "tnum"
                contentDescription = "${l.etaMin} minutes"
            }
            liveEta = right
            return Sides(left, right, dp(20))
        }
        val rightType = when {
            l.stage >= 3 -> HaloEventType.DONE
            l.stage <= 1 -> HaloEventType.PREPARING
            l.ride -> HaloEventType.RIDE
            else -> HaloEventType.FOOD_ORDER
        }
        val right = eventIcon(rightType, tint, etaText(l), 17)
        return Sides(left, right, dp(20), dp(17), dp(17))
    }

    /**
     * Open: the app and how far away; what the app says; a track with the
     * stages (placed, preparing, on the way, arriving) and a little car or
     * scooter that drives to where things are; and the app's own buttons
     * (call the driver, track…), kept as they are.
     */
    private fun buildLive(l: LiveInfo, w: Int, top: Float): View {
        val col = card()
        val eta = text(13f, if (l.stage >= 3) Colors.GREEN else Color.WHITE, true).apply {
            text = etaText(l)
            fontFeatureSettings = "tnum"
        }
        liveEta = eta
        col.addView(cameraRow(appTag(l.icon, l.appName, Colors.GRAPHITE), eta, w, top))
        val b = body()
        b.addView(text(16f, Color.WHITE, true).apply {
            text = l.title
            maxLines = 2
        })
        val st = text(13f, white70, false).apply {
            text = l.status
            maxLines = 2
            setPadding(0, dp(3), 0, 0)
        }
        liveStatus = st
        if (l.status.isNotEmpty() && l.status != l.title) b.addView(st)
        val track = StageTrack(context).apply {
            stage = l.stage
            ride = l.ride
            vehicle = context.getDrawable(if (l.ride) R.drawable.ic_car else R.drawable.ic_scooter)?.mutate()
        }
        b.addView(track, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(46)).apply { topMargin = dp(12) })
        val names = LiveStatus.stageNames(l.ride)
        val labels = FrameLayout(context)
        for ((i, g) in listOf(Gravity.START, Gravity.CENTER_HORIZONTAL, Gravity.END).withIndex()) {
            val idx = listOf(0, 2, 3)[i]
            labels.addView(text(10.5f, if (l.stage >= idx) Color.WHITE else white55, l.stage == idx).apply { text = names[idx] }, LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT, g))
        }
        b.addView(labels)
        if (l.actions.isNotEmpty()) {
            val row = LinearLayout(context).apply {
                orientation = LinearLayout.HORIZONTAL
                setPadding(0, dp(12), 0, 0)
            }
            l.actions.forEachIndexed { i, (label, pi) ->
                row.addView(pillButton(label, HaloButtons.styleFor(label, i == 0)) { host.send(pi) }, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply { if (i > 0) marginStart = dp(8) })
            }
            b.addView(row)
        }
        col.addView(b)
        return col
    }

    private fun compactNav(nv: NavInfo): Sides {
        val navDesc = listOf(nv.primary, nv.secondary).filter { it.isNotBlank() }.joinToString(" ").ifBlank { "Navigation" }
        val arrow: View = if (nv.arrow != null) {
            ImageView(context).apply {
                setImageBitmap(nv.arrow)
                contentDescription = navDesc
            }
        } else {
            eventIcon(HaloEventType.NAVIGATION, Colors.INK, navDesc, 18)
        }
        val dist = Regex("\\d+(?:[.,]\\d+)?\\s*(?:km|mi|ft|yd|m)\\b", RegexOption.IGNORE_CASE)
            .find("${nv.primary} ${nv.secondary}")?.value
        if (dist != null) {
            val right = text(12.5f, Color.WHITE, true).apply {
                text = dist
                fontFeatureSettings = "tnum"
                contentDescription = nv.primary
            }
            navText = right
            return Sides(arrow, right, dp(20))
        }
        val right = eventIcon(HaloEventType.NAVIGATION, Colors.INK, nv.primary.ifEmpty { "Navigation" }, 17)
        return Sides(arrow, right, dp(20), dp(17), dp(17))
    }

    // =====================================================================
    // Open cards
    // =====================================================================

    /** Media card: blurred cover behind, app beside the camera, big round play button, draggable seek bar. */
    /**
     * The music player, at its old compact size:
     *
     * - the card takes the album's colour, with soft waves of it moving
     *   along the bottom to the song (bass, mids and highs each move a wave);
     * - top left says where it's playing (your earbuds' name, or this phone);
     * - cover, title and artist, and the play button, on one row;
     * - Samsung's wave scrubber: the played part rises in soft hills
     *   above a thick line, with a glowing round thumb;
     * - previous and next beside it, and the app's own extras (like,
     *   shuffle, add) on the ends, which change the moment you tap them.
     */
    private fun buildExpandedMusic(info: MusicInfo, w: Int, top: Float): View {
        Beat.ensure(context, info.playing && !lowPower)
        val p = Prefs.get(context)
        // Blurred cover, accent tint, and ambient waves all render inside IslandView's single
        // unified clipped backdrop container (zero per-layer seams or width mismatches).
        setCover(info)
        configureMusicBackdrop(info)
        musicBoundTrackKey = info.trackKey
        val accent = musicTint(info)
        val col = card()
        val wv = WaveformView(context).apply {
            color = Colors.INK
            playing = info.playing
            still = lowPower
        }
        wave = wv
        val showDevice = p.getBoolean(Prefs.MP_DEVICE, true)
        val sideRoom = ((w - wrapW()) / 2 - dp(34)).coerceIn(dp(64), dp(140))
        val left: View = if (showDevice) {
            deviceChip(sideRoom)
        } else {
            appTag(info.appIcon, info.appName.ifEmpty { "Now playing" }, info.accent)
        }
        // Glass bell button: visible ONLY when 0 notifications are waiting. With 1+ notifications
        // it shrinks away with a small bounce and collapses its slot (including the 7dp gap) so the
        // app icon slides cleanly into place without a jump or placeholder space.
        val bell = MusicBellView(context, leadingGapDp = if (showDevice) 7f else 0f).apply {
            initCount(IslandStore.notifCount, still = lowPower)
            setAnimationAllowed(screenActive && mode != Mode.IDLE && mode != Mode.HIDDEN && !lowPower && !isRecordingLight())
            HaloButtons.react(this, null, { hapticsEnabled }, depth = 0.84f)
            setOnClickListener {
                expanded = false
                openPanel()
            }
        }
        musicBell = bell
        val right: View = if (showDevice) {
            val appBadge = sized(roundImage(info.appIcon, dpf(5f), info.accent, R.drawable.ic_note), dp(18)).apply {
                contentDescription = info.appName.ifEmpty { "Open music app" }
                HaloButtons.react(this, null, { hapticsEnabled }, depth = 0.84f)
                setOnClickListener { openCurrent() }
            }
            hRow(appBadge, bell).apply {
                clipChildren = false
                clipToPadding = false
            }
        } else {
            bell
        }
        col.addView(cameraRow(left, right, w, top))

        val b = body()
        val row = hRow()
        val art = roundImage(info.art, dpf(14f), info.accent, R.drawable.ic_note)
        art.setOnClickListener { openCurrent() }
        artImage = art
        row.addView(art, LinearLayout.LayoutParams(dp(54), dp(54)))
        val texts = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(14), 0, dp(12), 0)
            setOnClickListener { openCurrent() }
        }
        val titleTv = text(16.5f, Color.WHITE, true).apply {
            text = info.title
            ellipsize = android.text.TextUtils.TruncateAt.MARQUEE
            marqueeRepeatLimit = -1
            isSelected = true
            isSingleLine = true
        }
        val artistTv = text(13.5f, white70, false).apply {
            text = info.artist
            setPadding(0, dp(4), 0, 0)
        }
        musicTitleText = titleTv
        musicArtistText = artistTv
        musicTextGroup = texts
        texts.addView(titleTv)
        texts.addView(artistTv)
        row.addView(texts, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        row.addView(wv, LinearLayout.LayoutParams(dp(13), dp(14)).apply { marginEnd = dp(14) })
        val play = ImageView(context).apply {
            setImageResource(if (info.playing) R.drawable.ic_pause else R.drawable.ic_play)
            setColorFilter(Color.BLACK)
            val pad = dp(13)
            setPadding(pad, pad, pad, pad)
            background = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(Color.WHITE)
            }
            HaloButtons.react(this, null, { hapticsEnabled }, depth = 0.86f)
            setOnClickListener {
                val m = currentMusic() ?: return@setOnClickListener
                val tc = m.controller?.transportControls ?: return@setOnClickListener
                // Shows the new state at once; the player confirms a moment later.
                optimisticPlaying = !m.playing
                optimisticUntil = android.os.SystemClock.uptimeMillis() + 1500L
                (it as ImageView).setImageResource(if (!m.playing) R.drawable.ic_pause else R.drawable.ic_play)
                if (m.playing) tc.pause() else tc.play()
                Beat.ensure(context, !m.playing && !lowPower)
            }
        }
        playButton = play
        row.addView(play, LinearLayout.LayoutParams(dp(50), dp(50)))
        b.addView(row)

        // Samsung's wave scrubber, with previous and next beside it.
        val seekRow = hRow().apply {
            clipChildren = false
            clipToPadding = false
        }
        val extras = if (p.getBoolean(Prefs.MP_EXTRAS, true)) customActions(info).take(2) else emptyList()
        extraButtons.clear()
        extras.getOrNull(0)?.let { seekRow.addView(extraButton(info, it), LinearLayout.LayoutParams(dp(34), dp(34))) }
        seekRow.addView(iconButton(R.drawable.ic_prev) {
            recordMusicSkip(-1)
            currentMusic()?.controller?.transportControls?.skipToPrevious()
        })
        val wavyOn = p.getBoolean(Prefs.MP_WAVY, true)
        val mid = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            clipChildren = false
            clipToPadding = false
        }
        val bar = ProgressLine(context).apply {
            color = lighten(accent)
            hills = wavyOn
            seed = info.trackKey.hashCode()
            playing = info.playing
            onSeek = { f ->
                haptic()
                val m = currentMusic()
                if (m != null && m.durationMs > 0) m.controller?.transportControls?.seekTo((f * m.durationMs).toLong())
            }
        }
        mid.addView(bar, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, if (wavyOn) dp(44) else dp(30)))
        progress = bar
        val times = FrameLayout(context).apply {
            val padX = if (wavyOn) dp(16) else dp(8)
            setPadding(padX, 0, padX, 0)
        }
        val el = text(10.5f, white55, false).apply { fontFeatureSettings = "tnum" }
        val rem = text(10.5f, white55, false).apply { fontFeatureSettings = "tnum" }
        times.addView(el, LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT, Gravity.START))
        times.addView(rem, LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT, Gravity.END))
        mid.addView(times, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
            if (wavyOn) topMargin = -dp(5)
        })
        elapsedText = el
        remainText = rem
        seekRow.addView(mid, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
            marginStart = if (wavyOn) 0 else dp(4)
            marginEnd = if (wavyOn) 0 else dp(4)
        })
        seekRow.addView(iconButton(R.drawable.ic_next) {
            recordMusicSkip(1)
            currentMusic()?.controller?.transportControls?.skipToNext()
        })
        extras.getOrNull(1)?.let { seekRow.addView(extraButton(info, it), LinearLayout.LayoutParams(dp(34), dp(34))) }
        b.addView(seekRow, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { topMargin = dp(8) })
        col.addView(b)
        return col
    }

    /** Play/pause shown before the player confirms it (so the button answers at once). */
    private var optimisticPlaying = false
    private var optimisticUntil = 0L

    private val extraButtons = ArrayList<Pair<ImageView, String>>()

    /** The album's colour, deep enough for white text over it. */
    private fun musicTint(info: MusicInfo): Int {
        val c = if (info.accent != 0) info.accent else Colors.GRAPHITE
        val hsv = FloatArray(3)
        Color.colorToHSV(c, hsv)
        hsv[1] = (hsv[1] * 1.15f).coerceAtMost(0.9f)
        hsv[2] = hsv[2].coerceIn(0.35f, 0.62f)
        return Color.HSVToColor(hsv)
    }

    private fun lighten(c: Int): Int {
        val hsv = FloatArray(3)
        Color.colorToHSV(c, hsv)
        hsv[2] = (hsv[2] + 0.3f).coerceAtMost(1f)
        return Color.HSVToColor(hsv)
    }

    /** The player app's own extra buttons (like, shuffle, repeat…), as it offers them. */
    private fun customActions(info: MusicInfo): List<android.media.session.PlaybackState.CustomAction> = try {
        info.controller?.playbackState?.customActions.orEmpty()
    } catch (_: Exception) {
        emptyList()
    }

    private fun extraButton(info: MusicInfo, a: android.media.session.PlaybackState.CustomAction): ImageView = ImageView(context).apply {
        val pad = dp(7)
        setPadding(pad, pad, pad, pad)
        setColorFilter(Color.WHITE)
        contentDescription = a.name
        setImageDrawable(appDrawable(info.packageName, a.icon))
        HaloButtons.react(this, null, { hapticsEnabled }, depth = 0.8f)
        setOnClickListener {
            val c = currentMusic()?.controller ?: return@setOnClickListener
            c.transportControls.sendCustomAction(a.action, a.extras)
            // The app changes its button (liked, shuffle on) a moment later:
            // look again a few times so it flips as soon as it does.
            for (d in longArrayOf(120L, 350L, 800L, 1500L)) postDelayed({ syncExtras() }, d)
        }
        extraButtons += this to a.action
    }

    /** The app's extra buttons as the player has them right now. */
    private fun syncExtras() {
        val m = currentMusic() ?: return
        if (extraButtons.isEmpty()) return
        val now = customActions(m)
        // Buttons are matched by position: apps often swap the action itself (shuffle on / off).
        extraButtons.forEachIndexed { i, (btn, act) ->
            val a = now.firstOrNull { it.action == act } ?: now.getOrNull(i) ?: return@forEachIndexed
            val icon = appDrawable(m.packageName, a.icon) ?: return@forEachIndexed
            if (btn.tag != a.action + ":" + a.icon) {
                btn.tag = a.action + ":" + a.icon
                btn.setImageDrawable(icon)
                btn.contentDescription = a.name
            }
        }
    }

    /** A drawable from another app (its own button icons). */
    private fun appDrawable(pkg: String, res: Int): android.graphics.drawable.Drawable? = try {
        context.packageManager.getResourcesForApplication(pkg).getDrawable(res, null)
    } catch (_: Exception) {
        null
    }

    /**
     * Where the music is playing: your Bluetooth earbuds or speaker by name,
     * wired headphones, casting, or this phone.
     */
    private fun deviceChip(maxChipW: Int = dp(148)): View {
        val am = context.getSystemService(android.media.AudioManager::class.java)
        val outs = try {
            am?.getDevices(android.media.AudioManager.GET_DEVICES_OUTPUTS).orEmpty().toList()
        } catch (_: Exception) {
            emptyList()
        }
        val bt = outs.firstOrNull {
            it.type == android.media.AudioDeviceInfo.TYPE_BLUETOOTH_A2DP ||
                (android.os.Build.VERSION.SDK_INT >= 31 && (it.type == android.media.AudioDeviceInfo.TYPE_BLE_HEADSET || it.type == android.media.AudioDeviceInfo.TYPE_BLE_SPEAKER))
        }
        val wired = outs.firstOrNull { it.type == android.media.AudioDeviceInfo.TYPE_WIRED_HEADPHONES || it.type == android.media.AudioDeviceInfo.TYPE_WIRED_HEADSET || it.type == android.media.AudioDeviceInfo.TYPE_USB_HEADSET }
        val remote = try {
            currentMusic()?.controller?.playbackInfo?.playbackType == android.media.session.MediaController.PlaybackInfo.PLAYBACK_TYPE_REMOTE
        } catch (_: Exception) {
            false
        }
        val (icon, name) = when {
            remote -> R.drawable.ic_wifi to "Casting"
            bt != null -> R.drawable.ic_headphones to bt.productName?.toString().orEmpty().ifEmpty { "Bluetooth" }
            wired != null -> R.drawable.ic_headphones to "Headphones"
            else -> R.drawable.ic_phone to "This phone"
        }
        val textMaxW = (maxChipW - dp(32)).coerceIn(dp(44), dp(120))
        // A small chip, the height of the app tag so the top row stays level.
        return hRow().apply {
            addView(sized(icon(icon, white70), dp(11)))
            addView(spaced(text(10.5f, white70, true).apply {
                text = name
                maxWidth = textMaxW
                includeFontPadding = false
            }, 4))
            setPadding(dp(7), dp(3), dp(8), dp(3))
            background = GradientDrawable().apply {
                setColor(Color.argb(38, 255, 255, 255))
                cornerRadius = dpf(9f)
            }
        }
    }

    private fun iconButton(res: Int, action: () -> Unit): ImageView = ImageView(context).apply {
        setImageResource(res)
        setColorFilter(Color.WHITE)
        val pad = dp(8)
        setPadding(pad, pad, pad, pad)
        layoutParams = LinearLayout.LayoutParams(dp(40), dp(40))
        HaloButtons.react(this, null, { hapticsEnabled }, depth = 0.8f)
        setOnClickListener {
            action()
        }
    }

    /**
     * A notification banner. Chats get the contact photo with a small app
     * badge; every other app gets its own icon as a tile, so a delivery update
     * or an email reads as cleanly as a WhatsApp message. Text gets three
     * lines, an image preview sits on the right, actions run full width.
     */
    private fun buildNote(nf: NotifInfo, w: Int, top: Float): View {
        val r = nf.rich
        val col = card()
        col.addView(cameraRow(appTag(r.appIcon, nf.appName, Colors.GRAPHITE), noteMeta(), w, top))
        val b = body().apply { setPadding(dp(18), dp(8), dp(18), dp(16)) }
        b.addView(messageRow(r, big = true))

        // Actions: what the app offers first, then the basics.
        val buttons = mutableListOf<View>()
        if (r.replyable) {
            buttons += pillButton("Reply", BtnStyle.MAIN) {
                IslandStore.dismissNotif()
                host.openDetail(nf.key)
            }
        }
        val mr = r.markRead
        if (mr != null) {
            buttons += pillButton("Mark as read", BtnStyle.CLEAR) {
                host.send(mr)
                IslandStore.dismissNotif()
            }
        }
        if (buttons.isEmpty()) {
            buttons += pillButton("Open", BtnStyle.MAIN) { openCurrent() }
            buttons += pillButton("Dismiss", BtnStyle.CLEAR) {
                host.dismissNotification(nf.key)
                IslandStore.dismissNotif()
            }
        }
        val actions = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(0, dp(14), 0, 0)
        }
        buttons.forEachIndexed { i, v ->
            actions.addView(v, LinearLayout.LayoutParams(0, dp(40), 1f).apply { if (i > 0) marginStart = dp(8) })
        }
        b.addView(actions)
        col.addView(b)
        return col
    }

    private fun noteMeta(): View = text(11.5f, white55, false).apply { text = "now" }

    /**
     * Who it's from. A contact photo is a circle with the app's icon as a badge;
     * without one, the app's own icon is shown as a rounded tile.
     */
    private fun avatar(r: Rich, size: Int, panelGlass: Boolean = false, accent: Int = 0): View {
        val box = FrameLayout(context)
        val photo = r.avatar
        if (photo != null) {
            box.addView(roundImage(photo, size / 2f, Colors.GRAPHITE, R.drawable.ic_bell), LayoutParams(size, size))
            if (r.appIcon != null) {
                val badge = (size * 0.4f).toInt()
                val ring = FrameLayout(context).apply {
                    background = GradientDrawable().apply {
                        setColor(if (panelGlass) Color.argb(210, 14, 15, 18) else Color.rgb(14, 14, 16))
                        cornerRadius = (badge + dp(4)) * 0.3f
                    }
                    setPadding(dp(2), dp(2), dp(2), dp(2))
                    addView(roundImage(r.appIcon, badge * 0.28f, Colors.GRAPHITE, R.drawable.ic_bell), LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT))
                }
                box.addView(ring, LayoutParams(badge + dp(4), badge + dp(4), Gravity.END or Gravity.BOTTOM).apply {
                    marginEnd = -dp(3)
                    bottomMargin = -dp(3)
                })
            }
        } else {
            // App icon tile: clean neutral glass with subtle app-accent detail in panel cards.
            val hasAccent = panelGlass && accent != 0 && accent != Color.BLACK && accent != Color.WHITE
            val tile = FrameLayout(context).apply {
                background = GradientDrawable().apply {
                    if (panelGlass) {
                        setColor(
                            if (hasAccent) Color.argb(46, Color.red(accent), Color.green(accent), Color.blue(accent))
                            else Color.argb(36, 255, 255, 255),
                        )
                        setStroke(dp(1), Color.argb(42, 255, 255, 255))
                        cornerRadius = dpf(12f)
                    } else {
                        setColor(Colors.GRAPHITE)
                        cornerRadius = size * 0.3f
                    }
                }
            }
            val inner = (size * 0.68f).toInt()
            tile.addView(roundImage(r.appIcon, dpf(8f), Colors.GRAPHITE, R.drawable.ic_bell), LayoutParams(inner, inner, Gravity.CENTER))
            box.addView(tile, LayoutParams(size, size))
        }
        box.clipChildren = false
        box.clipToPadding = false
        box.layoutParams = LinearLayout.LayoutParams(size, size)
        return box
    }

    /** Title (+ count chip), "Sender: message" for groups, and an image preview on the right. */
    private fun messageRow(r: Rich, big: Boolean, panelGlass: Boolean = false, accent: Int = 0): View {
        val row = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.TOP
            clipChildren = false
        }
        row.addView(avatar(r, if (big) dp(46) else dp(40), panelGlass = panelGlass, accent = accent))
        val texts = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(12), dp(1), dp(4), 0)
        }
        val head = hRow()
        val titleCol = if (panelGlass) Color.argb(248, 255, 255, 255) else Color.WHITE
        head.addView(text(if (big) 15.5f else 14.5f, titleCol, true).apply { text = r.title }, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        if (r.count > 1) {
            head.addView(text(10.5f, Color.argb(235, 255, 255, 255), true).apply {
                text = if (r.count > 99) "99+" else r.count.toString()
                gravity = Gravity.CENTER
                setPadding(dp(6), dp(2), dp(6), dp(2))
                background = GradientDrawable().apply {
                    if (panelGlass) {
                        setColor(Color.argb(34, 255, 255, 255))
                        setStroke(dp(1), Color.argb(40, 255, 255, 255))
                        cornerRadius = dpf(8f)
                    } else {
                        setColor(Colors.GRAPHITE)
                        cornerRadius = dpf(8f)
                    }
                }
            }, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { marginStart = dp(8) })
        }
        texts.addView(head)
        if (r.text.isNotEmpty()) {
            val line = TextView(context).apply {
                setTextSize(TypedValue.COMPLEX_UNIT_SP, if (big) 14f else 13f)
                setTextColor(Color.argb(if (panelGlass) 196 else 200, 255, 255, 255))
                maxLines = if (big) 3 else 2
                ellipsize = TextUtils.TruncateAt.END
                setLineSpacing(0f, 1.15f)
                setPadding(0, dp(4), 0, 0)
                includeFontPadding = false
                val sender = r.sender
                text = if (sender != null) {
                    val sb = android.text.SpannableStringBuilder()
                    sb.append(sender)
                    sb.setSpan(android.text.style.ForegroundColorSpan(Color.argb(236, 255, 255, 255)), 0, sender.length, 0)
                    sb.setSpan(android.text.style.StyleSpan(Typeface.BOLD), 0, sender.length, 0)
                    sb.append(": ").append(r.text)
                    sb
                } else {
                    r.text
                }
            }
            texts.addView(line)
        }
        row.addView(texts, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        val pic = r.picture
        if (pic != null) {
            val ps = if (big) dp(52) else dp(44)
            row.addView(roundImage(pic, dpf(12f), Colors.GRAPHITE, R.drawable.ic_bell), LinearLayout.LayoutParams(ps, ps).apply { marginStart = dp(12) })
        }
        return row
    }

    /**
     * A call, open. Ringing: the caller's photo with rings rippling out, their
     * name, and two big buttons, Decline and Accept (Accept breathes gently).
     * On a call: the photo, name and running time, and a row of controls:
     * Mute, the dialer's own buttons (Speaker, Hold…), and End.
     */
    private fun buildExpandedCall(c: CallInfo, w: Int, top: Float): View {
        val col = card()
        val tagIcon = if (c.app.isNotEmpty() && c.app != "com.android.server.telecom" && !c.app.contains("dialer") && !c.app.contains("incallui")) {
            sized(roundImage((HaloNotificationListener.instance?.appIcon(c.app)), dpf(4f), Colors.GRAPHITE, R.drawable.ic_call), dp(15))
        } else {
            sized(icon(R.drawable.ic_call, Colors.GREEN), dp(14))
        }
        val tag = hRow(tagIcon, spaced(text(12f, white70, true).apply { text = c.appName.ifEmpty { "Phone" } }, 6))
        val timer = text(12.5f, Colors.GREEN, true).apply { if (c.ringing) text = "Incoming" }
        if (!c.ringing) timerText = timer
        col.addView(cameraRow(tag, timer, w, top))
        val b = body().apply { setPadding(dp(20), dp(8), dp(20), dp(20)) }

        val row = hRow().apply {
            clipChildren = false
            clipToPadding = false
        }
        val photo = FrameLayout(context).apply {
            clipChildren = false
            clipToPadding = false
        }
        photo.addView(trackedPulse(if (c.ringing) Colors.GREEN else Color.WHITE, if (c.ringing) 1f else 0.35f), LayoutParams(dp(64), dp(64), Gravity.CENTER))
        photo.addView(roundImage(c.avatar, dpf(25f), Colors.GRAPHITE, R.drawable.ic_call), LayoutParams(dp(50), dp(50), Gravity.CENTER))
        row.addView(photo, LinearLayout.LayoutParams(dp(64), dp(64)))
        val texts = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(10), 0, dp(4), 0)
        }
        texts.addView(text(19f, Color.WHITE, true).apply { text = c.name })
        texts.addView(text(13f, white70, false).apply {
            text = if (c.ringing) "${c.appName.ifEmpty { "Phone" }} call" else c.detail.ifEmpty { "On call" }
            setPadding(0, dp(4), 0, 0)
        })
        row.addView(texts, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        b.addView(row)

        if (c.ringing) {
            val buttons = LinearLayout(context).apply {
                orientation = LinearLayout.HORIZONTAL
                clipChildren = false
                clipToPadding = false
                setPadding(0, dp(14), 0, 0)
            }
            fun big(iconRes: Int, label: String, color: Int, action: () -> Unit) = LinearLayout(context).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER
                background = GradientDrawable().apply {
                    setColor(color)
                    cornerRadius = dpf(24f)
                }
                addView(sized(icon(iconRes, Color.WHITE), dp(18)))
                addView(spaced(text(14.5f, Color.WHITE, true).apply { text = label }, 8))
                HaloButtons.react(this, null, { hapticsEnabled }, depth = 0.86f)
                setOnClickListener {
                    action()
                }
            }
            buttons.addView(big(R.drawable.ic_call_end, "Decline", Colors.RED) { host.endCall(c.hangUp) }, LinearLayout.LayoutParams(0, dp(48), 1f))
            val accept = big(R.drawable.ic_call, "Accept", Colors.GREEN) { host.answerCall(c.answer) }
            buttons.addView(accept, LinearLayout.LayoutParams(0, dp(48), 1f).apply { marginStart = dp(10) })
            // Accept breathes, so your eye goes there.
            android.animation.ObjectAnimator.ofPropertyValuesHolder(
                accept,
                android.animation.PropertyValuesHolder.ofFloat(View.SCALE_X, 1f, 1.04f, 1f),
                android.animation.PropertyValuesHolder.ofFloat(View.SCALE_Y, 1f, 1.04f, 1f),
            ).apply {
                duration = 1400L
                repeatCount = android.animation.ValueAnimator.INFINITE
                interpolator = android.view.animation.AccelerateDecelerateInterpolator()
                start()
            }
            b.addView(buttons)
        } else {
            val controls = LinearLayout(context).apply {
                orientation = LinearLayout.HORIZONTAL
                clipChildren = false
                clipToPadding = false
                setPadding(0, dp(14), 0, 0)
            }
            fun ctl(iconRes: Int, label: String, bg: Int, fg: Int, action: (ImageView, TextView) -> Unit): LinearLayout {
                val box = LinearLayout(context).apply {
                    orientation = LinearLayout.VERTICAL
                    gravity = Gravity.CENTER_HORIZONTAL
                }
                val ic = ImageView(context).apply {
                    setImageResource(iconRes)
                    setColorFilter(fg)
                    val pad = dp(13)
                    setPadding(pad, pad, pad, pad)
                    background = GradientDrawable().apply {
                        shape = GradientDrawable.OVAL
                        setColor(bg)
                    }
                }
                val tx = text(11f, white70, false).apply {
                    text = label
                    gravity = Gravity.CENTER
                    setPadding(0, dp(5), 0, 0)
                }
                box.addView(ic, LinearLayout.LayoutParams(dp(50), dp(50)))
                box.addView(tx)
                HaloButtons.react(box, null, { hapticsEnabled }, depth = 0.86f)
                box.setOnClickListener {
                    action(ic, tx)
                }
                controls.addView(box, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
                return box
            }
            // Mute: white when on.
            fun muteLook(ic: ImageView, tx: TextView, on: Boolean) {
                ic.setImageResource(if (on) R.drawable.ic_mic_off else R.drawable.ic_mic)
                ic.setColorFilter(if (on) Color.BLACK else Color.WHITE)
                (ic.background as? GradientDrawable)?.setColor(if (on) Colors.INK else Colors.GRAPHITE)
                tx.text = if (on) "Muted" else "Mute"
            }
            val muted = host.isMuted()
            val m = ctl(if (muted) R.drawable.ic_mic_off else R.drawable.ic_mic, "Mute", Colors.GRAPHITE, Color.WHITE) { ic, tx -> muteLook(ic, tx, host.toggleMute()) }
            muteLook(m.getChildAt(0) as ImageView, m.getChildAt(1) as TextView, muted)
            for ((label, pi) in c.extras) {
                val l = label.lowercase()
                val ic = when {
                    l.contains("speaker") -> R.drawable.ic_speaker
                    l.contains("mute") -> R.drawable.ic_mic_off
                    l.contains("hold") -> R.drawable.ic_pause
                    l.contains("video") -> R.drawable.ic_camera
                    else -> R.drawable.ic_bolt
                }
                ctl(ic, label.replaceFirstChar { it.uppercase() }, Colors.GRAPHITE, Color.WHITE) { _, _ -> host.send(pi) }
            }
            ctl(R.drawable.ic_call_end, "End", Colors.RED, Color.WHITE) { _, _ -> host.endCall(c.hangUp) }
            b.addView(controls)
        }
        col.addView(b)
        col.setOnClickListener { host.send(c.contentIntent) }
        return col
    }

    private fun roundButton(icon: Int, color: Int, action: () -> Unit): ImageView = ImageView(context).apply {
        setImageResource(icon)
        setColorFilter(Color.WHITE)
        val pad = dp(11)
        setPadding(pad, pad, pad, pad)
        background = GradientDrawable().apply {
            shape = GradientDrawable.OVAL
            setColor(color)
        }
        layoutParams = LinearLayout.LayoutParams(dp(46), dp(46))
        HaloButtons.react(this, null, { hapticsEnabled }, depth = 0.86f)
        setOnClickListener {
            action()
        }
    }

    /**
     * The open timer or stopwatch: what it is and whether it's running, the
     * time big in steady digits (a stopwatch also runs its hundredths), for a
     * timer a bar that empties and when it ends, then the clock app's own
     * buttons: the main one (Pause, Resume, Lap…) solid white, the rest glass.
     */
    /**
     * An alarm ringing: the alarm clock rattles on the left, the time big,
     * the label under it, and two big buttons, Snooze and Stop, like the
     * iPhone. A finished timer gets just Stop and "Time's up".
     */
    private fun buildAlarm(a: AlarmInfo, w: Int, top: Float): View {
        val col = card()
        val bell = sized(icon(R.drawable.ic_alarm, Colors.ORANGE), dp(18))
        val tag = hRow(bell, spaced(text(12f, white70, true).apply { text = if (a.timerDone) "Timer" else "Alarm" }, 6))
        col.addView(cameraRow(tag, null, w, top))
        // The clock keeps rattling while it rings.
        alarmShake = android.animation.ObjectAnimator.ofFloat(bell, View.ROTATION, 0f, 18f, -16f, 14f, -12f, 8f, -4f, 0f).apply {
            duration = 700L
            repeatCount = android.animation.ValueAnimator.INFINITE
            repeatMode = android.animation.ValueAnimator.RESTART
            startDelay = 200L
            start()
        }
        val b = body()
        val row = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val texts = LinearLayout(context).apply { orientation = LinearLayout.VERTICAL }
        texts.addView(text(40f, Color.WHITE, false).apply {
            text = if (a.timerDone) "0:00" else a.time
            typeface = Typeface.create("sans-serif-light", Typeface.NORMAL)
            fontFeatureSettings = "tnum"
            includeFontPadding = false
        })
        texts.addView(text(13f, Colors.ORANGE, true).apply {
            text = a.label
            maxLines = 1
            ellipsize = android.text.TextUtils.TruncateAt.END
            setPadding(0, dp(2), 0, 0)
        })
        row.addView(texts, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        b.addView(row)
        val buttons = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(0, dp(14), 0, 0)
        }
        if (a.snooze != null) buttons.addView(pillButton("Snooze", BtnStyle.CLEAR) { host.send(a.snooze) }, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply { marginEnd = dp(8) })
        buttons.addView(pillButton("Stop", BtnStyle.WARN) { host.send(a.stop ?: a.contentIntent) }, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        b.addView(buttons)
        col.addView(b)
        return col
    }

    private fun buildExpandedTimer(t: TimerInfo, w: Int, top: Float): View {
        val col = card()
        val running = t.anchor != 0L
        val kind = if (t.countDown) "Timer" else "Stopwatch"
        val tag = hRow(sized(icon(R.drawable.ic_timer, Colors.ORANGE), dp(14)), spaced(text(12f, white70, true).apply { text = t.label.ifEmpty { kind } }, 6))
        val state = text(11f, if (running) Color.BLACK else Color.WHITE, true).apply {
            text = if (running) "Running" else "Paused"
            setPadding(dp(9), dp(3), dp(9), dp(3))
            background = GradientDrawable().apply {
                setColor(if (running) Colors.ORANGE else Color.argb(60, 255, 255, 255))
                cornerRadius = dpf(10f)
            }
        }
        col.addView(cameraRow(tag, state, w, top))
        val b = body()
        val timeRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.BOTTOM
        }
        val big = text(48f, if (running) Color.WHITE else Colors.SILVER, false).apply {
            typeface = Typeface.create("sans-serif-light", Typeface.NORMAL)
            fontFeatureSettings = "tnum"
            includeFontPadding = false
        }
        timerText = big
        timeRow.addView(big)
        if (!t.countDown && running) {
            val hund = text(22f, Colors.ORANGE, false).apply {
                typeface = Typeface.create("sans-serif-light", Typeface.NORMAL)
                fontFeatureSettings = "tnum"
                includeFontPadding = false
                setPadding(dp(2), 0, 0, dp(5))
            }
            timerHund = hund
            timeRow.addView(hund)
        }
        b.addView(timeRow)
        if (t.countDown) {
            val bar = ProgressLine(context).apply { color = Colors.ORANGE }
            timerBar = bar
            b.addView(bar, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(12)).apply { topMargin = dp(10) })
            val ends = text(12f, white55, false)
            timerEnds = ends
            b.addView(ends, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { topMargin = dp(4) })
        }
        if (t.actions.isNotEmpty()) {
            val row = LinearLayout(context).apply {
                orientation = LinearLayout.HORIZONTAL
                setPadding(0, dp(14), 0, 0)
            }
            val primary = Regex("pause|resume|continue|start|lap", RegexOption.IGNORE_CASE)
            val mainIdx = t.actions.indexOfFirst { primary.containsMatchIn(it.first) }.let { if (it < 0) 0 else it }
            t.actions.forEachIndexed { i, (label, pi) ->
                val main = i == mainIdx
                val danger = Regex("stop|cancel|delete|reset", RegexOption.IGNORE_CASE).containsMatchIn(label)
                row.addView(
                    pillButton(label, if (danger) BtnStyle.DANGER else if (main) BtnStyle.MAIN else BtnStyle.CLEAR) { host.send(pi) },
                    LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply { if (i > 0) marginStart = dp(8) },
                )
            }
            b.addView(row)
        }
        col.addView(b)
        updateTimer()
        removeCallbacks(timerTick)
        post(timerTick)
        return col
    }

    private var transferDetail: TextView? = null
    private var transferBar: TransferBar? = null
    private var transferCardRing: DoneRing? = null
    private var multiCardRing: MultiRing? = null
    private var multiCardGlyph: MultiTransferGlyph? = null
    private var transferHeadline: TextView? = null
    private var transferGlyph: View? = null
    private var transferStatus: TextView? = null
    private var transferOpen: View? = null
    private var lastMultiDoneCount = 0

    private data class MultiRowRef(
        val ring: DoneRing,
        val bar: TransferBar,
        val pct: TextView,
        val detail: TextView,
        var finished: Boolean,
    )

    private val multiRows = HashMap<String, MultiRowRef>()

    private fun pctText(t: TransferInfo) = if (t.progress >= 0f) "${(t.progress * 100).toInt()}%" else "..."

    private fun aggPctText(agg: Float) = if (agg >= 0f) "${(agg * 100).toInt()}%" else "..."

    private fun compactMultiCountText(total: Int, done: Int): String = "$done/$total"

    private fun multiStatusText(total: Int, active: Int, done: Int): String = when {
        done >= total -> "All done"
        active == 0 -> "Paused"
        done > 0 -> "$active active · $done done"
        else -> "$active active"
    }

    private fun multiHeadlineText(total: Int, active: Int, done: Int): String = when {
        done >= total -> "All $total files saved"
        active == 0 -> "$total downloads paused"
        else -> "Downloading $total files"
    }

    private fun multiSummaryDetail(list: List<TransferInfo>): String {
        val active = list.filter { !it.done && !it.paused }
        val done = list.count { it.done }
        val apps = list.map { it.appName }.filter { it.isNotBlank() }.distinct()
        return buildList {
            if (apps.size == 1) add(apps[0]) else if (apps.size > 1) add("${apps.size} apps")
            if (active.isNotEmpty()) add("${active.size} running")
            if (done > 0) add("$done saved")
        }.joinToString(" · ").ifBlank { "${list.size} downloads" }
    }

    private fun multiRowDetail(t: TransferInfo): String = when {
        t.done -> "Saved"
        t.paused -> "Paused"
        t.detail.isNotBlank() -> t.detail
        else -> t.appName.ifBlank { "Downloading" }
    }

    private fun hostLabel(url: String): String = try {
        val host = android.net.Uri.parse(url).host.orEmpty().removePrefix("www.").removePrefix("m.")
        host.ifBlank { url.take(36) }
    } catch (_: Exception) {
        url.take(36)
    }

    private fun siphonDownloadLabel(fmt: SiphonLink.FormatOption): String = when (fmt.mediaKind.uppercase()) {
        "GIF" -> "Download GIF over WiFi"
        "AUDIO" -> "Download Audio over WiFi"
        "IMAGE" -> "Download Image over WiFi"
        else -> "Download over WiFi"
    }

    /** Fallback drawable for the expanded card's centre ring, driven strictly by [EventRegistry]. */
    private fun kindIcon(t: TransferInfo): Int = when (t.eventType) {
        HaloEventType.GALLERY_DELETE -> R.drawable.ic_delete
        HaloEventType.APK_INSTALL -> R.drawable.ic_apps
        HaloEventType.UPLOAD -> R.drawable.ic_update
        HaloEventType.DOWNLOAD -> R.drawable.ic_download
        HaloEventType.FILE_MOVE -> R.drawable.ic_info
        HaloEventType.PREPARING -> R.drawable.ic_info
        else -> R.drawable.ic_info
    }

    /**
     * The download finished: the ring sweeps to full and turns green, a green
     * disc pops inside it and a tick draws itself, with a springy pop of the
     * ring, a jelly squish of the island and a confirm tap. In the open card
     * the big ring does the same, the bar fills green with a bright sweep,
     * the number turns into Done and the app's buttons give way to Open.
     */
    private fun finishTransferMorph() {
        var fresh = false
        fun pop(r: View) {
            r.animate().cancel()
            if (animScale() <= 0f) {
                r.scaleX = 1f
                r.scaleY = 1f
                return
            }
            r.scaleX = 0.82f
            r.scaleY = 0.82f
            r.animate().scaleX(1.18f).scaleY(1.18f).setStartDelay(160L).setDuration(220L)
                .setInterpolator(android.view.animation.DecelerateInterpolator())
                .withLayer()
                .withEndAction {
                    r.animate().scaleX(1f).scaleY(1f).setDuration(420L)
                        .setInterpolator(android.view.animation.OvershootInterpolator(3.5f)).withLayer().start()
                }.start()
        }
        transferRing?.let { r ->
            if (!r.done) {
                r.complete(true)
                pop(r)
                fresh = true
            }
        }
        multiRing?.let { r ->
            if (!r.done) {
                r.complete(true)
                pop(r)
                fresh = true
            }
        }
        transferCardRing?.let { r ->
            if (!r.done) {
                r.complete(true)
                (r.parent as? View)?.let { pop(it) }
                transferGlyph?.animate()?.alpha(0f)?.scaleX(0.3f)?.scaleY(0.3f)?.setDuration(220L)?.start()
                multiCardGlyph?.animate()?.alpha(0f)?.scaleX(0.3f)?.scaleY(0.3f)?.setDuration(220L)?.start()
                fresh = true
            }
        }
        multiCardRing?.let { r ->
            if (!r.done) {
                r.complete(true)
                (r.parent as? View)?.let { pop(it) }
                multiCardGlyph?.animate()?.alpha(0f)?.scaleX(0.3f)?.scaleY(0.3f)?.setDuration(220L)?.start()
                fresh = true
            }
        }
        multiGlyph?.let { g ->
            g.done = true
            g.paused = false
        }
        transferBar?.complete()
        val list = IslandStore.transfers
        val isMulti = list.size > 1
        transferStatus?.let { st ->
            val targetStatus = if (isMulti) "All done" else "Done"
            if (st.text != targetStatus) {
                st.text = targetStatus
                st.setTextColor(Colors.GREEN)
            }
        }
        compactStatusIcon?.morphTo(StatusIconKind.DONE, Colors.GREEN, "Done")
        compactRightIcon?.visibility = View.GONE
        if (isMulti) {
            transferHeadline?.let { hl ->
                hl.text = "All ${list.size} files saved"
                hl.setTextColor(Colors.GREEN)
            }
            compactTransferCount?.let { ct ->
                ct.text = "${list.size}/${list.size}"
                ct.setTextColor(Colors.GREEN)
            }
        }
        compactTransferPct?.let { cp ->
            cp.visibility = View.GONE
        }
        percentText?.let { pt ->
            if (pt.text != "Done") {
                pt.animate().cancel()
                pt.animate().alpha(0f).translationY(-dpf(8f)).setDuration(140L).withEndAction {
                    pt.text = "Done"
                    pt.setTextColor(Colors.GREEN)
                    pt.translationY = dpf(10f)
                    pt.scaleX = 0.6f
                    pt.scaleY = 0.6f
                    pt.animate().alpha(1f).translationY(0f).scaleX(1f).scaleY(1f).setDuration(460L)
                        .setInterpolator(android.view.animation.OvershootInterpolator(3f)).start()
                }.start()
            }
        }
        val cur = IslandStore.transfer
        val doneWord = if (isMulti) "All files saved" else when (cur?.eventType) {
            HaloEventType.GALLERY_DELETE -> "Deleted"
            HaloEventType.UPLOAD -> "Uploaded"
            HaloEventType.APK_INSTALL -> "Installed"
            HaloEventType.DOWNLOAD -> "Saved"
            else -> "Done"
        }
        transferDetail?.let { if (it.text != doneWord) it.text = doneWord }
        // The app's buttons give way to one Open button, in the same place (no gap left behind).
        val a = transferActions
        val o = transferOpen
        if (a != null && a.alpha > 0.5f && a.isEnabled) {
            a.isEnabled = false
            (a as? ViewGroup)?.let { g -> for (i in 0 until g.childCount) g.getChildAt(i).isEnabled = false }
            a.animate().alpha(0f).scaleX(0.92f).scaleY(0.92f).translationY(-dpf(6f)).setDuration(180L).start()
            o?.takeIf { cur?.contentIntent != null }?.let {
                it.visibility = View.VISIBLE
                it.alpha = 0f
                it.scaleX = 0.7f
                it.scaleY = 0.7f
                it.animate().alpha(1f).scaleX(1f).scaleY(1f).setStartDelay(160L).setDuration(460L)
                    .setInterpolator(android.view.animation.OvershootInterpolator(3f)).start()
            }
        }
        if (fresh) {
            glowColor = Colors.GREEN
            glow = 0.65f
            if (springs[0].atRest && springs[1].atRest) {
                springs[0].kick(v(0) * 1.2f)
                springs[1].kick(-v(1) * 1.0f)
                startFrames()
            }
            if (hapticsEnabled) performHapticFeedback(HapticFeedbackConstants.CONFIRM)
        }
    }

    /**
     * Downloads, uploads and installs, open: the app and what's happening at
     * the top; a big ring with the kind of file in it, the file's name and
     * the app's line (size, speed, time left), and the percentage in big
     * numbers; a thick bar that glides along with a light running over it;
     * and the app's own buttons (Pause, Resume, Cancel) working exactly as in
     * the app. When it's done the ring becomes a tick and the buttons give
     * way to Open.
     */
    /** Settings → Open card width: a sample card at the chosen width, live while you adjust. */
    private fun buildPreviewCard(w: Int, top: Float): View {
        val col = card()
        col.addView(cameraRow(appTag(null, "Halo", Colors.GRAPHITE), text(12f, white70, true).apply { text = "Preview" }, w, top))
        val b = body()
        b.addView(text(16f, Color.WHITE, true).apply { text = "This is how wide cards open" })
        b.addView(text(13f, white55, false).apply {
            text = "Messages, music, downloads and the rest open at this width."
            setPadding(0, dp(4), 0, 0)
        })
        val row = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(0, dp(14), 0, 0)
        }
        row.addView(pillButton("Looks good", BtnStyle.MAIN) { IslandStore.dismissPop() }, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        row.addView(pillButton("Close", BtnStyle.CLEAR) { IslandStore.dismissPop() }, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply { marginStart = dp(8) })
        b.addView(row)
        col.addView(b)
        return col
    }

    private fun buildExpandedTransfer(transfers: List<TransferInfo>, w: Int, top: Float): View {
        val list = transfers.ifEmpty { return card() }
        if (list.size == 1) {
            val t = list[0]
            val col = card()
            val displayType = EventRegistry.transferDisplayType(t.eventType, t.paused, t.done)
            val spec = EventRegistry.specFor(displayType)
            val deleting = t.eventType == HaloEventType.GALLERY_DELETE
            val status = text(12f, when {
                t.done -> Colors.GREEN
                t.paused -> Colors.ORANGE
                deleting -> Colors.RED
                else -> white70
            }, true).apply {
                text = if (displayType == HaloEventType.UNKNOWN) "Working" else spec.label
            }
            transferStatus = status
            col.addView(cameraRow(appTag(t.icon, t.appName, Colors.GRAPHITE), status, w, top))
            val b = body()

            // The ring, with the unified status icon inside while active.
            val ringBox = FrameLayout(context)
            val ring = DoneRing(context).apply {
                color = if (t.paused && !t.done) Colors.SILVER else if (deleting) Colors.RED else Colors.INK
                doneColor = Colors.GREEN
                thickness = 0.085f
                progress = t.progress
            }
            transferCardRing = ring
            ringBox.addView(ring, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT))
            val isDownloadKind = t.eventType == HaloEventType.DOWNLOAD
            if (isDownloadKind) {
                val animGlyph = MultiTransferGlyph(context).apply {
                    activeCount = 1
                    paused = t.paused && !t.done
                    done = t.done
                    color = if (t.paused) Colors.SILVER else Color.WHITE
                    doneColor = Colors.GREEN
                    still = lowPower || animScale() <= 0f
                }
                multiCardGlyph = animGlyph
                transferGlyph = animGlyph
                ringBox.addView(animGlyph, LayoutParams(dp(20), dp(20), Gravity.CENTER))
                if (t.done) {
                    ring.complete(false)
                    animGlyph.alpha = 0f
                }
            } else {
                val glyphTint = when {
                    t.paused -> Colors.SILVER
                    deleting -> Colors.RED
                    else -> Color.WHITE
                }
                val glyph = eventIcon(displayType, glyphTint, spec.label, 20)
                transferGlyph = glyph
                ringBox.addView(glyph, LayoutParams(dp(20), dp(20), Gravity.CENTER))
                if (t.done) {
                    ring.complete(false)
                    glyph.alpha = 0f
                }
            }

            val texts = LinearLayout(context).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(dp(12), 0, dp(8), 0)
            }
            texts.addView(text(15.5f, Color.WHITE, true).apply {
                text = t.title
                maxLines = 2
            })
            val detail = text(12f, Color.argb(215, 255, 255, 255), false).apply {
                text = if (t.done) "Saved" else t.detail
                maxLines = 1
                ellipsize = android.text.TextUtils.TruncateAt.END
                fontFeatureSettings = "tnum"
                if (islandPic != null) setShadowLayer(dpf(3f), 0f, dpf(1f), Color.argb(175, 0, 0, 0))
                setPadding(0, dp(3), 0, 0)
            }
            transferDetail = detail
            texts.addView(detail)

            val pct = text(24f, when {
                t.done -> Colors.GREEN
                t.paused -> Colors.SILVER
                else -> Color.WHITE
            }, true).apply {
                text = if (t.done) "Done" else pctText(t)
                fontFeatureSettings = "tnum"
                gravity = Gravity.END
                if (islandPic != null) setShadowLayer(dpf(4f), 0f, dpf(1f), Color.argb(185, 0, 0, 0))
            }
            percentText = pct

            val row = LinearLayout(context).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                clipChildren = false
                clipToPadding = false
            }
            row.addView(ringBox, LinearLayout.LayoutParams(dp(48), dp(48)))
            row.addView(texts, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
            row.addView(pct, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT))
            b.addView(row)

            val bar = TransferBar(context).apply {
                color = if (t.paused && !t.done) Colors.SILVER else if (deleting) Colors.RED else Colors.INK
                doneColor = Colors.GREEN
                active = !t.paused && !t.done
                fraction = if (t.done) 1f else t.progress
            }
            transferBar = bar
            b.addView(bar, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(8)).apply { topMargin = dp(14) })

            val slot = FrameLayout(context).apply {
                setPadding(0, dp(14), 0, 0)
                clipChildren = false
            }
            val open = pillButton("Open", BtnStyle.MAIN) {
                host.send(IslandStore.transfer?.contentIntent ?: t.contentIntent)
            }
            transferOpen = open
            val fromSiphon = t.packageName == SiphonLink.PACKAGE || t.appName.equals("SIPHON", ignoreCase = true)
            if (!t.done && (t.actions.isNotEmpty() || (fromSiphon && t.siphonId.isNotEmpty()))) {
                val actions = LinearLayout(context).apply { orientation = LinearLayout.HORIZONTAL }
                if (t.actions.isNotEmpty()) {
                    t.actions.forEachIndexed { i, (label, pi) ->
                        val l = label.lowercase()
                        val danger = l.contains("cancel") || l.contains("delete") || l.contains("stop")
                        val main = l.contains("resume") || l.contains("retry") || l.contains("open") || l.contains("install")
                        val btn = pillButton(label, when {
                            danger -> BtnStyle.DANGER
                            main -> BtnStyle.MAIN
                            else -> BtnStyle.CLEAR
                        }) {
                            host.send(pi)
                        }
                        actions.addView(btn, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply { if (i > 0) marginStart = dp(8) })
                    }
                } else if (fromSiphon && t.siphonId.isNotEmpty()) {
                    val pauseOrResume = pillButton(if (t.paused) "Resume" else "Pause", if (t.paused) BtnStyle.MAIN else BtnStyle.CLEAR) {
                        haptic()
                        host.siphonControlDownload(t.siphonId, if (t.paused) "resume" else "pause")
                    }
                    val cancelBtn = pillButton("Cancel", BtnStyle.DANGER) {
                        haptic()
                        host.siphonControlDownload(t.siphonId, "cancel")
                    }
                    actions.addView(pauseOrResume, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
                    actions.addView(cancelBtn, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply { marginStart = dp(8) })
                }
                if (fromSiphon && SiphonLink.isInstalled(context)) {
                    val addBtn = pillButton("Add link", BtnStyle.MAIN) {
                        haptic()
                        host.siphonOpenInput()
                    }
                    actions.addView(addBtn, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply { marginStart = dp(8) })
                }
                transferActions = actions
                slot.addView(actions, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT))
                open.visibility = View.INVISIBLE
                slot.addView(open, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT))
                b.addView(slot)
            } else if (t.done && t.contentIntent != null) {
                slot.addView(open, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT))
                b.addView(slot)
            }
            col.addView(b)
            return col
        }

        // Multi-file concurrent downloads view
        val col = card()
        val agg = IslandStore.transferAggregateProgress(list)
        val doneCount = list.count { it.done }
        val activeCount = list.count { !it.done && !it.paused }
        val allDone = doneCount == list.size
        lastMultiDoneCount = doneCount
        val distinctApps = list.map { it.appName }.filter { it.isNotBlank() }.distinct()
        val sharedIcon = if (distinctApps.size == 1) list.firstOrNull { it.icon != null }?.icon else null
        val headerAppName = if (distinctApps.size == 1) distinctApps[0] else "Downloads"

        val status = text(12f, when {
            allDone -> Colors.GREEN
            activeCount == 0 -> Colors.ORANGE
            else -> white70
        }, true).apply {
            text = multiStatusText(list.size, activeCount, doneCount)
            fontFeatureSettings = "tnum"
        }
        transferStatus = status
        col.addView(cameraRow(appTag(sharedIcon, headerAppName, Colors.GRAPHITE), status, w, top))
        val b = body()

        // Aggregate hero ring + multi-stream animated glyph + headline + live total percentage
        val ringBox = FrameLayout(context)
        val segN = min(list.size, 4)
        val bigRing = MultiRing(context).apply {
            color = if (activeCount == 0 && !allDone) Colors.SILVER else Colors.INK
            doneColor = Colors.GREEN
            thickness = 0.085f
            progress = agg
            segments = FloatArray(segN) { list[it].progress }
            segmentDone = BooleanArray(segN) { list[it].done }
        }
        multiCardRing = bigRing
        ringBox.addView(bigRing, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT))

        val centerGlyph = MultiTransferGlyph(context).apply {
            this.activeCount = activeCount.coerceAtLeast(1)
            paused = activeCount == 0 && !allDone
            done = allDone
            color = if (activeCount == 0 && !allDone) Colors.SILVER else Color.WHITE
            doneColor = Colors.GREEN
            still = lowPower || animScale() <= 0f
        }
        multiCardGlyph = centerGlyph
        ringBox.addView(centerGlyph, LayoutParams(dp(20), dp(20), Gravity.CENTER))
        if (allDone) {
            bigRing.complete(false)
            centerGlyph.alpha = 0f
        }

        val headTexts = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(12), 0, dp(8), 0)
        }
        val headline = text(15.5f, if (allDone) Colors.GREEN else Color.WHITE, true).apply {
            text = multiHeadlineText(list.size, activeCount, doneCount)
            maxLines = 1
        }
        transferHeadline = headline
        headTexts.addView(headline)
        val summaryDetail = text(12f, white55, false).apply {
            text = multiSummaryDetail(list)
            maxLines = 1
            ellipsize = android.text.TextUtils.TruncateAt.END
            fontFeatureSettings = "tnum"
            setPadding(0, dp(2), 0, 0)
        }
        transferDetail = summaryDetail
        headTexts.addView(summaryDetail)

        val totalPct = text(22f, when {
            allDone -> Colors.GREEN
            activeCount == 0 -> Colors.SILVER
            else -> Color.WHITE
        }, true).apply {
            text = if (allDone) "Done" else aggPctText(agg)
            fontFeatureSettings = "tnum"
            gravity = Gravity.END
        }
        percentText = totalPct

        val heroRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            clipChildren = false
            clipToPadding = false
        }
        heroRow.addView(ringBox, LinearLayout.LayoutParams(dp(48), dp(48)))
        heroRow.addView(headTexts, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        heroRow.addView(totalPct, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        b.addView(heroRow)

        val aggBar = TransferBar(context).apply {
            color = if (activeCount == 0 && !allDone) Colors.SILVER else Colors.INK
            doneColor = Colors.GREEN
            active = activeCount > 0 && !allDone
            fraction = if (allDone) 1f else agg
        }
        transferBar = aggBar
        b.addView(aggBar, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(6)).apply { topMargin = dp(12) })

        // Per-file live progress list
        val rowsCol = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
        }
        list.forEachIndexed { idx, item ->
            val rowCard = LinearLayout(context).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(dp(11), dp(9), dp(11), dp(9))
                background = GradientDrawable().apply {
                    setColor(Color.rgb(20, 20, 22))
                    cornerRadius = dpf(14f)
                }
                if (item.contentIntent != null) {
                    setOnClickListener {
                        haptic()
                        host.send(item.contentIntent)
                    }
                }
            }
            val topLine = LinearLayout(context).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
            }
            val miniRing = DoneRing(context).apply {
                color = if (item.paused && !item.done) Colors.SILVER else Colors.INK
                doneColor = Colors.GREEN
                thickness = 0.14f
                progress = if (item.done) 1f else item.progress
            }
            if (item.done) miniRing.complete(false)
            topLine.addView(miniRing, LinearLayout.LayoutParams(dp(20), dp(20)))

            val meta = LinearLayout(context).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(dp(9), 0, dp(8), 0)
            }
            meta.addView(text(13f, Color.WHITE, true).apply {
                text = item.title
                maxLines = 1
                ellipsize = android.text.TextUtils.TruncateAt.END
            })
            val rowDet = text(11f, if (item.done) Colors.GREEN else white55, false).apply {
                text = multiRowDetail(item)
                maxLines = 1
                ellipsize = android.text.TextUtils.TruncateAt.END
                fontFeatureSettings = "tnum"
                setPadding(0, dp(1), 0, 0)
            }
            meta.addView(rowDet)
            topLine.addView(meta, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))

            val rowPct = text(12f, when {
                item.done -> Colors.GREEN
                item.paused -> Colors.SILVER
                else -> Color.WHITE
            }, true).apply {
                text = if (item.done) "Done" else pctText(item)
                fontFeatureSettings = "tnum"
            }
            topLine.addView(rowPct, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT))

            // Quick inline action button (Pause / Resume / Cancel) via notification action or SIPHON bridge.
            val quickAction = if (!item.done) item.actions.firstOrNull() else null
            if (quickAction != null) {
                val lbl = quickAction.first.lowercase()
                val glyphRes = when {
                    lbl.contains("resume") || lbl.contains("play") -> R.drawable.ic_play
                    lbl.contains("cancel") || lbl.contains("stop") -> R.drawable.ic_close
                    else -> R.drawable.ic_pause
                }
                val btn = ImageView(context).apply {
                    setImageResource(glyphRes)
                    setColorFilter(Color.WHITE)
                    setPadding(dp(5), dp(5), dp(5), dp(5))
                    background = HaloButtons.background(BtnStyle.CLEAR, dpf(11f))
                    HaloButtons.react(this, BtnStyle.CLEAR, { hapticsEnabled }, depth = 0.84f)
                    setOnClickListener {
                        host.send(quickAction.second)
                    }
                }
                topLine.addView(btn, LinearLayout.LayoutParams(dp(22), dp(22)).apply { marginStart = dp(8) })
            } else if (!item.done && item.siphonId.isNotEmpty()) {
                val btn = ImageView(context).apply {
                    setImageResource(if (item.paused) R.drawable.ic_play else R.drawable.ic_pause)
                    setColorFilter(Color.WHITE)
                    setPadding(dp(5), dp(5), dp(5), dp(5))
                    background = HaloButtons.background(BtnStyle.CLEAR, dpf(11f))
                    HaloButtons.react(this, BtnStyle.CLEAR, { hapticsEnabled }, depth = 0.84f)
                    setOnClickListener {
                        host.siphonControlDownload(item.siphonId, if (item.paused) "resume" else "pause")
                    }
                }
                topLine.addView(btn, LinearLayout.LayoutParams(dp(22), dp(22)).apply { marginStart = dp(8) })
            }
            rowCard.addView(topLine, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))

            val miniBar = TransferBar(context).apply {
                color = if (item.paused && !item.done) Colors.SILVER else Colors.INK
                doneColor = Colors.GREEN
                active = !item.paused && !item.done
                fraction = if (item.done) 1f else item.progress
            }
            rowCard.addView(miniBar, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(4)).apply { topMargin = dp(7) })

            multiRows[item.key] = MultiRowRef(miniRing, miniBar, rowPct, rowDet, item.done)
            rowsCol.addView(rowCard, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                if (idx > 0) topMargin = dp(6)
            })
        }

        rowsCol.measure(
            MeasureSpec.makeMeasureSpec((w - dp(36)).coerceAtLeast(dp(120)), MeasureSpec.EXACTLY),
            MeasureSpec.makeMeasureSpec(0, MeasureSpec.UNSPECIFIED),
        )
        val rowsScrollH = min(rowsCol.measuredHeight, dp(216))
        val rowsScroll = ScrollView(context).apply {
            isVerticalScrollBarEnabled = false
            overScrollMode = View.OVER_SCROLL_NEVER
            isVerticalFadingEdgeEnabled = true
            setFadingEdgeLength(dp(24))
            addView(rowsCol, ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        }
        b.addView(rowsScroll, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, rowsScrollH).apply {
            topMargin = dp(12)
        })

        // Companion SIPHON quick footer when SIPHON is downloading or installed alongside downloads.
        val hasSiphon = list.any { it.packageName == SiphonLink.PACKAGE || it.appName.equals("SIPHON", ignoreCase = true) }
        if (hasSiphon && SiphonLink.isInstalled(context)) {
            val footer = LinearLayout(context).apply {
                orientation = LinearLayout.HORIZONTAL
            }
            val addBtn = pillButton("Add link", BtnStyle.MAIN) {
                haptic()
                host.siphonOpenInput()
            }
            val openAppBtn = pillButton("Open SIPHON", BtnStyle.CLEAR) {
                haptic()
                host.openSiphonApp()
            }
            footer.addView(addBtn, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
            footer.addView(openAppBtn, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply { marginStart = dp(8) })
            b.addView(footer, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                topMargin = dp(12)
            })
        }

        col.addView(b)
        return col
    }

    private fun clipboardUrl(): String? = try {
        val cm = context.getSystemService(android.content.ClipboardManager::class.java)
        val clip = cm?.primaryClip
        if (clip != null && clip.itemCount > 0) {
            val raw = clip.getItemAt(0).coerceToText(context)?.toString()?.trim().orEmpty()
            Regex("https?://\\S+", RegexOption.IGNORE_CASE).find(raw)?.value?.trimEnd(')', ']', '.', ',')
        } else {
            null
        }
    } catch (_: Exception) {
        null
    }

    private fun buildExpandedSiphon(s: SiphonInfo, w: Int, top: Float): View {
        val col = card()
        val tag = hRow(
            sized(icon(R.drawable.ic_download, Colors.INK), dp(14)),
            spaced(text(12f, white70, true).apply { text = "SIPHON" }, 6),
        )
        if (s.stage == SiphonStage.INPUT) {
            val rightGroup = LinearLayout(context).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
            }
            val liveCount = maxOf(s.activeCount, IslandStore.transfers.count { !it.done })
            val activeTag = text(11.5f, Color.WHITE, true).apply {
                text = if (liveCount > 0) "$liveCount active" else ""
                visibility = if (liveCount > 0) View.VISIBLE else View.GONE
                setPadding(dp(8), dp(4), dp(8), dp(4))
                background = HaloButtons.background(BtnStyle.CLEAR, dpf(12f))
                setOnClickListener {
                    haptic()
                    host.siphonShowDownloads()
                }
            }
            siphonActiveTag = activeTag
            rightGroup.addView(activeTag, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                marginEnd = dp(8)
            })
            val closeBtn = text(12f, white70, true).apply {
                text = "Close"
                setPadding(dp(6), dp(4), dp(4), dp(4))
                setOnClickListener {
                    haptic()
                    host.siphonClose()
                }
            }
            rightGroup.addView(closeBtn)
            col.addView(cameraRow(tag, rightGroup, w, top))
            val b = body()
            b.addView(text(17f, Color.WHITE, true).apply {
                text = "Inspect a link"
            })
            b.addView(text(12f, white55, false).apply {
                text = "Extract video, GIF, audio or files straight into SIPHON"
                setPadding(0, dp(3), 0, dp(12))
            })

            // Smart clipboard suggestion when a link is already copied.
            val clipLink = clipboardUrl()
            if (!clipLink.isNullOrBlank() && clipLink != s.url) {
                val clipRow = LinearLayout(context).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.CENTER_VERTICAL
                    setPadding(dp(12), dp(9), dp(12), dp(9))
                    background = GradientDrawable().apply {
                        setColor(Color.rgb(22, 22, 24))
                        cornerRadius = dpf(14f)
                    }
                    HaloButtons.react(this, null, { hapticsEnabled }, depth = 0.96f)
                    setOnClickListener {
                        haptic()
                        host.siphonInspect(clipLink)
                    }
                }
                val clipMeta = LinearLayout(context).apply {
                    orientation = LinearLayout.VERTICAL
                }
                clipMeta.addView(text(12.5f, Color.WHITE, true).apply {
                    text = "Inspect copied link"
                    maxLines = 1
                })
                clipMeta.addView(text(11f, white55, false).apply {
                    text = hostLabel(clipLink)
                    maxLines = 1
                    ellipsize = android.text.TextUtils.TruncateAt.END
                    setPadding(0, dp(1), 0, 0)
                })
                clipRow.addView(clipMeta, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
                clipRow.addView(text(11.5f, Color.BLACK, true).apply {
                    text = "Go"
                    setPadding(dp(11), dp(5), dp(11), dp(5))
                    background = HaloButtons.background(BtnStyle.MAIN, dpf(12f))
                })
                b.addView(clipRow, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                    bottomMargin = dp(10)
                })
            }

            if (!s.error.isNullOrBlank()) {
                val err = text(12f, Color.rgb(255, 138, 128), false).apply {
                    text = s.error
                    maxLines = 3
                    setPadding(dp(12), dp(8), dp(12), dp(8))
                    background = GradientDrawable().apply {
                        setColor(Color.argb(46, 255, 69, 58))
                        cornerRadius = dpf(14f)
                    }
                }
                b.addView(err, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                    bottomMargin = dp(10)
                })
            }
            val input = android.widget.EditText(context).apply {
                background = HaloButtons.background(BtnStyle.CLEAR, dpf(16f))
                setTextColor(Color.WHITE)
                setHintTextColor(white55)
                hint = "https://..."
                setText(s.url)
                setSelection(s.url.length)
                textSize = 14f
                isSingleLine = true
                inputType = android.text.InputType.TYPE_CLASS_TEXT or android.text.InputType.TYPE_TEXT_VARIATION_URI
                imeOptions = android.view.inputmethod.EditorInfo.IME_ACTION_GO
                setPadding(dp(14), dp(12), dp(14), dp(12))
                setOnEditorActionListener { _, actionId, _ ->
                    if (actionId == android.view.inputmethod.EditorInfo.IME_ACTION_GO || actionId == android.view.inputmethod.EditorInfo.IME_ACTION_DONE) {
                        val raw = text?.toString()?.trim().orEmpty()
                        if (raw.isNotEmpty()) {
                            haptic()
                            host.siphonInspect(raw)
                        }
                        true
                    } else {
                        false
                    }
                }
            }
            b.addView(input, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
            input.postDelayed({
                if (input.isAttachedToWindow) input.requestFocus()
            }, 90L)

            val actions = LinearLayout(context).apply {
                orientation = LinearLayout.HORIZONTAL
            }
            val pasteBtn = pillButton("Paste", BtnStyle.CLEAR) {
                val clip = clipboardUrl()
                if (!clip.isNullOrBlank()) {
                    input.setText(clip)
                    input.setSelection(clip.length)
                    haptic()
                    host.siphonInspect(clip)
                } else {
                    android.widget.Toast.makeText(context, "No link found in clipboard", android.widget.Toast.LENGTH_SHORT).show()
                }
            }
            val inspectBtn = pillButton("Inspect", BtnStyle.MAIN) {
                val raw = input.text?.toString()?.trim().orEmpty()
                if (raw.isNotEmpty()) {
                    haptic()
                    host.siphonInspect(raw)
                } else {
                    input.requestFocus()
                    val imm = context.getSystemService(android.view.inputmethod.InputMethodManager::class.java)
                    imm?.showSoftInput(input, android.view.inputmethod.InputMethodManager.SHOW_IMPLICIT)
                }
            }
            actions.addView(pasteBtn, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
            actions.addView(inspectBtn, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply { marginStart = dp(8) })
            b.addView(actions, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                topMargin = dp(12)
            })
            col.addView(b)
            return col
        }

        // SiphonStage.RESULTS: animated hero preview with shimmer, media kind summary, 2-column quality grid, and WiFi / data actions.
        val res = s.result
        val resultsRight = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val liveCount = maxOf(s.activeCount, IslandStore.transfers.count { !it.done })
        if (liveCount > 0) {
            val activeTag = text(11f, Color.WHITE, true).apply {
                text = "$liveCount active"
                setPadding(dp(8), dp(4), dp(8), dp(4))
                background = HaloButtons.background(BtnStyle.CLEAR, dpf(12f))
                HaloButtons.react(this, BtnStyle.CLEAR, { hapticsEnabled }, depth = 0.88f)
                setOnClickListener {
                    host.siphonShowDownloads()
                }
            }
            siphonActiveTag = activeTag
            resultsRight.addView(activeTag, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                marginEnd = dp(8)
            })
        }
        val newLinkBtn = text(12f, white70, true).apply {
            text = "New link"
            setPadding(dp(6), dp(4), dp(4), dp(4))
            HaloButtons.react(this, null, { hapticsEnabled }, depth = 0.88f)
            setOnClickListener {
                host.siphonBackToInput()
            }
        }
        resultsRight.addView(newLinkBtn)
        col.addView(cameraRow(tag, resultsRight, w, top))
        val b = body()
        if (res == null) {
            b.addView(text(13f, white70, false).apply { text = "Nothing found yet" })
            col.addView(b)
            return col
        }

        val formats = if (res.formats.isNotEmpty()) res.formats else listOf(
            SiphonLink.FormatOption("best", "Best quality", "mp4", 0L, "", false),
        )
        siphonLastSelected = s.selectedIndex
        val showHero = s.thumb != null || (!res.thumbnailUrl.isNullOrBlank() && !res.isDirectFile)
        val kindSummary = formats.map {
            when (it.mediaKind.uppercase()) {
                "GIF" -> "GIF"
                "AUDIO" -> "Audio"
                "IMAGE" -> "Image"
                "VIDEO" -> "Video"
                else -> "File"
            }
        }.distinct().joinToString(", ")

        if (showHero) {
            val heroR = dpf(20f)
            val hero = FrameLayout(context).apply {
                background = GradientDrawable().apply {
                    setColor(Color.rgb(20, 20, 22))
                    cornerRadius = heroR
                }
                outlineProvider = object : ViewOutlineProvider() {
                    override fun getOutline(v: View, outline: Outline) {
                        outline.setRoundRect(0, 0, v.width, v.height, heroR)
                    }
                }
                clipToOutline = true
            }
            val thumbView = ImageView(context).apply {
                if (s.thumb != null) {
                    scaleType = ImageView.ScaleType.CENTER_CROP
                    setImageBitmap(s.thumb)
                    siphonThumbBound = s.thumb
                } else {
                    scaleType = ImageView.ScaleType.CENTER_INSIDE
                    setImageResource(R.drawable.ic_download)
                    setColorFilter(Color.argb(90, 255, 255, 255))
                    setPadding(dp(44), dp(44), dp(44), dp(44))
                }
            }
            siphonThumbImage = thumbView
            hero.addView(thumbView, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT))

            if (s.thumb == null && animScale() > 0f && !lowPower) {
                val shimmer = ShimmerBandView(context)
                siphonShimmer = shimmer
                hero.addView(shimmer, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT))
            }

            val scrim = View(context).apply {
                background = GradientDrawable(
                    GradientDrawable.Orientation.TOP_BOTTOM,
                    intArrayOf(
                        Color.argb(30, 0, 0, 0),
                        Color.argb(85, 0, 0, 0),
                        Color.argb(232, 0, 0, 0),
                    ),
                )
            }
            hero.addView(scrim, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT))

            val topChipLabel = when {
                res.site.isNotBlank() -> res.site
                formats.size > 1 -> "${formats.size} options"
                else -> "Ready"
            }
            val topChip = text(10.5f, Color.WHITE, true).apply {
                text = topChipLabel
                setPadding(dp(9), dp(4), dp(9), dp(4))
                background = GradientDrawable().apply {
                    setColor(Color.argb(165, 0, 0, 0))
                    cornerRadius = dpf(10f)
                }
            }
            hero.addView(topChip, LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT, Gravity.TOP or Gravity.END).apply {
                topMargin = dp(10)
                marginEnd = dp(10)
            })

            val bottomOverlay = LinearLayout(context).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.BOTTOM
                setPadding(dp(14), dp(12), dp(12), dp(12))
            }
            val titleBlock = LinearLayout(context).apply {
                orientation = LinearLayout.VERTICAL
            }
            titleBlock.addView(text(14.5f, Color.WHITE, true).apply {
                text = res.title.ifBlank { "Download" }
                maxLines = 2
                ellipsize = android.text.TextUtils.TruncateAt.END
                setShadowLayer(dpf(4f), 0f, dpf(1f), Color.argb(180, 0, 0, 0))
            })
            val subInfo = ArrayList<String>()
            if (formats.size > 1) subInfo += "${formats.size} options"
            if (kindSummary.isNotBlank()) subInfo += kindSummary
            titleBlock.addView(text(11f, white70, false).apply {
                text = subInfo.joinToString(" · ")
                setPadding(0, dp(2), 0, 0)
            })
            bottomOverlay.addView(titleBlock, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))

            if (res.formattedDuration.isNotBlank()) {
                val dur = text(11f, Color.WHITE, true).apply {
                    text = res.formattedDuration
                    fontFeatureSettings = "tnum"
                    setPadding(dp(8), dp(3), dp(8), dp(3))
                    background = GradientDrawable().apply {
                        setColor(Color.argb(185, 0, 0, 0))
                        cornerRadius = dpf(8f)
                    }
                }
                bottomOverlay.addView(dur, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                    marginStart = dp(8)
                })
            }
            hero.addView(bottomOverlay, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT, Gravity.BOTTOM))

            val border = View(context).apply {
                background = GradientDrawable().apply {
                    setColor(Color.TRANSPARENT)
                    setStroke(dp(1), Color.argb(40, 255, 255, 255))
                    cornerRadius = heroR
                }
            }
            hero.addView(border, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT))

            b.addView(hero, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(142)).apply {
                bottomMargin = dp(12)
            })
        } else {
            val fileBox = LinearLayout(context).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding(dp(12), dp(10), dp(12), dp(10))
                background = HaloButtons.background(BtnStyle.CLEAR, dpf(18f))
            }
            val thumb = roundImage(s.thumb, dpf(12f), Colors.GRAPHITE, R.drawable.ic_download)
            siphonThumbImage = thumb
            val metaCol = LinearLayout(context).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(dp(12), 0, 0, 0)
            }
            metaCol.addView(text(14f, Color.WHITE, true).apply {
                text = res.title.ifBlank { "Download" }
                maxLines = 2
                ellipsize = android.text.TextUtils.TruncateAt.END
            })
            val subParts = ArrayList<String>()
            if (res.site.isNotBlank()) subParts += res.site
            if (res.formattedDuration.isNotBlank()) subParts += res.formattedDuration
            if (kindSummary.isNotBlank()) subParts += kindSummary
            if (subParts.isNotEmpty()) {
                metaCol.addView(text(11.5f, white55, false).apply {
                    text = subParts.joinToString(" · ")
                    maxLines = 1
                    ellipsize = android.text.TextUtils.TruncateAt.END
                    setPadding(0, dp(3), 0, 0)
                })
            }
            fileBox.addView(thumb, LinearLayout.LayoutParams(dp(44), dp(44)))
            fileBox.addView(metaCol, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
            b.addView(fileBox, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                bottomMargin = dp(12)
            })
        }

        if (!s.error.isNullOrBlank()) {
            val err = text(12f, Color.rgb(255, 138, 128), false).apply {
                text = s.error
                maxLines = 3
                setPadding(dp(12), dp(8), dp(12), dp(8))
                background = GradientDrawable().apply {
                    setColor(Color.argb(46, 255, 69, 58))
                    cornerRadius = dpf(14f)
                }
            }
            b.addView(err, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                bottomMargin = dp(10)
            })
        }

        // Compact 2-column quality & media kind picker (single wide tile if only 1 option).
        val formatsGrid = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
        }
        val useTwoCols = formats.size > 1
        fun makeTile(idx: Int, fmt: SiphonLink.FormatOption): View {
            val picked = idx == s.selectedIndex
            val tile = LinearLayout(context).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(dp(13), dp(9), dp(13), dp(9))
                background = HaloButtons.background(if (picked) BtnStyle.MAIN else BtnStyle.CLEAR, dpf(16f))
            }
            val titleView = text(13f, if (picked) Color.BLACK else Color.WHITE, true).apply {
                text = fmt.label
                maxLines = 1
                ellipsize = android.text.TextUtils.TruncateAt.END
            }
            val detailParts = ArrayList<String>()
            val kindTag = fmt.mediaKind.uppercase()
            if (kindTag == "GIF" || kindTag == "AUDIO" || kindTag == "IMAGE") detailParts += kindTag
            if (fmt.ext.isNotBlank() && !detailParts.contains(fmt.ext.uppercase())) detailParts += fmt.ext.uppercase()
            if (fmt.formattedSize.isNotBlank()) detailParts += fmt.formattedSize
            val detailText = if (detailParts.isNotEmpty()) detailParts.joinToString(" · ") else "Auto"
            val sizeView = text(11f, if (picked) Color.argb(175, 0, 0, 0) else white70, true).apply {
                text = detailText
                maxLines = 1
                ellipsize = android.text.TextUtils.TruncateAt.END
                fontFeatureSettings = "tnum"
                setPadding(0, dp(2), 0, 0)
            }
            tile.addView(titleView)
            tile.addView(sizeView)
            HaloButtons.react(tile, null, { hapticsEnabled }, depth = 0.95f)
            tile.setOnClickListener {
                haptic()
                host.siphonSelectFormat(idx)
            }
            if (animScale() > 0f && idx < 6) {
                tile.alpha = 0f
                tile.translationY = dpf(8f)
                tile.animate().alpha(1f).translationY(0f)
                    .setStartDelay(55L + idx * 24L).setDuration(230L)
                    .setInterpolator(android.view.animation.OvershootInterpolator(1.3f)).start()
            }
            siphonFormatViews += Triple(tile, titleView, sizeView)
            return tile
        }

        if (useTwoCols) {
            var i = 0
            while (i < formats.size) {
                val pair = LinearLayout(context).apply {
                    orientation = LinearLayout.HORIZONTAL
                }
                pair.addView(makeTile(i, formats[i]), LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
                if (i + 1 < formats.size) {
                    pair.addView(
                        makeTile(i + 1, formats[i + 1]),
                        LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply { marginStart = dp(7) },
                    )
                } else {
                    pair.addView(View(context), LinearLayout.LayoutParams(0, 1, 1f).apply { marginStart = dp(7) })
                }
                formatsGrid.addView(pair, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                    if (i > 0) topMargin = dp(7)
                })
                i += 2
            }
        } else {
            formatsGrid.addView(makeTile(0, formats[0]), LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        }

        formatsGrid.measure(
            MeasureSpec.makeMeasureSpec((w - dp(36)).coerceAtLeast(dp(120)), MeasureSpec.EXACTLY),
            MeasureSpec.makeMeasureSpec(0, MeasureSpec.UNSPECIFIED),
        )
        val scrollH = min(formatsGrid.measuredHeight, dp(144))
        val formatsScroll = ScrollView(context).apply {
            isVerticalScrollBarEnabled = false
            overScrollMode = View.OVER_SCROLL_NEVER
            isVerticalFadingEdgeEnabled = true
            setFadingEdgeLength(dp(24))
            addView(formatsGrid, ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        }
        b.addView(formatsScroll, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, scrollH))

        val pickedFmt = formats.getOrNull(s.selectedIndex) ?: formats[0]
        val actionsCol = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
        }
        val wifiBtn = pillButton(siphonDownloadLabel(pickedFmt), BtnStyle.MAIN) {
            host.siphonDownload(wifiOnly = true)
        }
        siphonWifiBtn = wifiBtn
        val dataBtn = pillButton("Download over data anyway", BtnStyle.CLEAR) {
            host.siphonDownload(wifiOnly = false)
        }
        actionsCol.addView(wifiBtn, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        actionsCol.addView(dataBtn, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
            topMargin = dp(7)
        })
        actionsCol.addView(text(11f, white55, false).apply {
            text = if (res.isWifi) {
                "Connected to WiFi. Starts right away in SIPHON."
            } else {
                "Not on WiFi. WiFi option parks it in your SIPHON waitlist."
            }
            gravity = Gravity.CENTER
            setPadding(0, dp(7), 0, 0)
        }, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        b.addView(actionsCol, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
            topMargin = dp(12)
        })

        col.addView(b)
        return col
    }

    private fun buildExpandedNav(nv: NavInfo, w: Int, top: Float): View {
        val col = card()
        val tag = hRow(sized(icon(R.drawable.ic_nav, Colors.INK), dp(14)), spaced(text(12f, white70, true).apply { text = "Maps" }, 6))
        col.addView(cameraRow(tag, null, w, top))
        val b = body()
        val row = hRow()
        val arrow = if (nv.arrow != null) ImageView(context).apply { setImageBitmap(nv.arrow) } else icon(R.drawable.ic_nav, Colors.INK)
        row.addView(arrow, LinearLayout.LayoutParams(dp(46), dp(46)))
        val texts = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(14), 0, 0, 0)
        }
        val main = text(20f, Color.WHITE, true).apply { text = nv.primary }
        navText = main
        texts.addView(main)
        val sub = text(13.5f, white70, false).apply {
            text = nv.secondary
            maxLines = 2
            setPadding(0, dp(4), 0, 0)
        }
        navSub = sub
        texts.addView(sub)
        row.addView(texts, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        b.addView(row)
        col.addView(b)
        return col
    }

    // ----- Charging card -----
    private var chargePct: TextView? = null
    private var chargeBar: ProgressLine? = null
    private var chargeInfo: TextView? = null

    /** Tap the charging pop: big percentage, power, time to full, temperature. */
    private var chargeRing: ProgressRing? = null

    /**
     * Charging, open: a big ring that fills to your level with the
     * percentage in the middle, and beside it how (wired, fast, wireless),
     * the watts, the temperature and when it'll be full.
     */
    private var chargeHow: TextView? = null
    private var chargeAnim: android.animation.ValueAnimator? = null

    private fun buildCharge(w: Int, top: Float): View {
        val col = card()
        val how = text(12f, Colors.GREEN, true).apply { text = "Charging" }
        chargeHow = how
        val tag = hRow(sized(icon(R.drawable.ic_bolt, Colors.GREEN), dp(14)), spaced(how, 6))
        col.addView(cameraRow(tag, null, w, top))
        val b = body().apply { setPadding(dp(18), dp(6), dp(18), dp(18)) }
        val row = hRow()
        val size = dp(82)
        val ringBox = FrameLayout(context)
        val ring = ProgressRing(context).apply { color = Colors.GREEN }
        chargeRing = ring
        ringBox.addView(ring, FrameLayout.LayoutParams(size, size, Gravity.CENTER))
        val pct = text(19f, Color.WHITE, true).apply {
            gravity = Gravity.CENTER
            textAlignment = View.TEXT_ALIGNMENT_CENTER
        }
        chargePct = pct
        ringBox.addView(pct, FrameLayout.LayoutParams(size, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.CENTER))
        row.addView(ringBox, LinearLayout.LayoutParams(size, size))
        val info = text(14f, Color.WHITE, false).apply {
            maxLines = 4
            setLineSpacing(0f, 1.35f)
            setPadding(dp(18), 0, 0, 0)
        }
        chargeInfo = info
        row.addView(info, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        b.addView(row)
        col.addView(b)
        updateCharge()
        // The ring fills up as the card opens, with a little spring at the end.
        val target = ring.progress
        ring.progress = 0f
        chargeAnim = android.animation.ValueAnimator.ofFloat(0f, target).apply {
            duration = 950L
            startDelay = 160L
            interpolator = android.view.animation.OvershootInterpolator(1.1f)
            addUpdateListener { ring.progress = (it.animatedValue as Float).coerceAtMost(1f) }
            start()
        }
        ringBox.scaleX = 0.6f
        ringBox.scaleY = 0.6f
        ringBox.animate().scaleX(1f).scaleY(1f).setStartDelay(80L).setDuration(460L).setInterpolator(android.view.animation.OvershootInterpolator(2.4f)).start()
        info.alpha = 0f
        info.translationX = dpf(14f)
        info.animate().alpha(1f).translationX(0f).setStartDelay(200L).setDuration(380L).setInterpolator(DecelerateInterpolator(2f)).start()
        return col
    }

    private fun updateCharge() {
        val pctView = chargePct ?: return
        val bm = context.getSystemService(BatteryManager::class.java) ?: return
        val pct = bm.getIntProperty(BatteryManager.BATTERY_PROPERTY_CAPACITY)
        pctView.text = "$pct%"
        chargeBar?.fraction = pct / 100f
        if (chargeAnim?.isRunning != true) chargeRing?.progress = pct / 100f
        val sticky = context.registerReceiver(null, android.content.IntentFilter(android.content.Intent.ACTION_BATTERY_CHANGED))
        val plug = sticky?.getIntExtra(BatteryManager.EXTRA_PLUGGED, 0) ?: 0
        val mv = sticky?.getIntExtra(BatteryManager.EXTRA_VOLTAGE, 0) ?: 0
        val temp = (sticky?.getIntExtra(BatteryManager.EXTRA_TEMPERATURE, 0) ?: 0) / 10f
        var ma = abs(bm.getLongProperty(BatteryManager.BATTERY_PROPERTY_CURRENT_NOW))
        if (ma > 20_000L) ma /= 1000L // most phones report microamps
        val watts = ma * mv / 1_000_000f
        val how = when (plug) {
            BatteryManager.BATTERY_PLUGGED_WIRELESS -> "Wireless"
            BatteryManager.BATTERY_PLUGGED_USB -> "USB"
            else -> if (watts >= 10f) "Fast charging" else "Charging"
        }
        chargeHow?.text = how
        val parts = mutableListOf<String>()
        if (watts in 0.5f..120f) parts += "%.1f W".format(watts)
        if (temp > 0f) parts += "%.0f°C".format(temp)
        val left = bm.computeChargeTimeRemaining()
        val full = when {
            pct >= 100 -> "Fully charged"
            left > 0 -> "Full in " + duration(left)
            else -> ""
        }
        // One fact per line beside the ring.
        chargeInfo?.text = (parts + listOfNotNull(full.ifEmpty { null })).joinToString("\n")
    }

    private fun duration(ms: Long): String {
        val m = (ms / 60_000L).toInt()
        return if (m >= 60) "${m / 60} h ${m % 60} min" else "$m min"
    }

    /**
     * Opened from the camera. Beside the lens: date and time. Then the title
     * with a close button, a row of chips (battery, and anything switched on
     * that can be switched off: flashlight, Do Not Disturb, silent…), a mini
     * player when music is on, your notifications, and Clear all.
     */
    private fun buildPanel(w: Int, top: Float): View {
        val items = host.panelItems()
        val useTwoCols = geometry.isLandscape && w >= dp(420)
        panelLandscapeCols = useTwoCols
        val col = card()

        if (useTwoCols) {
            val totalMaxH = panelMaxH().toInt().coerceAtLeast(dp(200))
            val handleH = dp(22)
            val contentH = (totalMaxH - handleH).coerceAtLeast(dp(160))

            val split = LinearLayout(context).apply {
                orientation = LinearLayout.HORIZONTAL
            }
            val leftW = (w * 0.42f).toInt().coerceIn(dp(186), dp(244))
            val rightW = (w - leftW).coerceAtLeast(dp(210))

            // Left column: generous corner clearance, clean header, 2-column vertical-stack quick
            // tiles (never truncated), and full-width active mode rows (never horizontally cut off).
            val leftCol = LinearLayout(context).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(dp(18), dp(14), dp(12), dp(14))
            }
            val topMeta = LinearLayout(context).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
            }
            topMeta.addView(text(11.5f, white70, true).apply {
                text = DateFormat.format("EEE, d MMM", Date())
                maxLines = 1
            }, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
            val batt = hRow().apply {
                setPadding(dp(7), dp(3), dp(8), dp(3))
                background = HaloButtons.background(BtnStyle.CLEAR, dpf(10f))
            }
            batt.addView(icon(R.drawable.ic_battery_full, Color.WHITE).apply { tag = "batt" }, LinearLayout.LayoutParams(dp(13), dp(13)))
            val battText = text(11f, Color.WHITE, true).apply { fontFeatureSettings = "tnum" }
            batt.addView(spaced(battText, 4))
            batteryText = battText
            topMeta.addView(batt)
            leftCol.addView(topMeta)

            val clockRow = LinearLayout(context).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.BOTTOM
                setPadding(0, dp(6), 0, dp(10))
            }
            val clock = text(30f, Color.WHITE, true).apply {
                fontFeatureSettings = "tnum"
                includeFontPadding = false
                letterSpacing = -0.02f
            }
            clockText = clock
            clockRow.addView(clock)
            clockRow.addView(text(11f, white70, true).apply {
                heroCountText = this
                text = when (items.size) {
                    0 -> "Caught up"
                    1 -> "1 alert"
                    else -> "${items.size} alerts"
                }
                setPadding(dp(8), dp(3), dp(8), dp(3))
                background = HaloButtons.background(BtnStyle.CLEAR, dpf(10f))
            }, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                marginStart = dp(8)
                bottomMargin = dp(3)
            })
            leftCol.addView(clockRow)

            val controls = host.controlStates()
            if (controls.isNotEmpty()) {
                fun compactTileLabel(def: Controls.Def): String = when (def.id) {
                    "record" -> "Screen rec"
                    "airplane" -> "Airplane"
                    "dnd" -> "DND"
                    "rotate" -> "Rotate"
                    "wifi" -> "WiFi"
                    "siphon" -> "Downloads"
                    else -> def.label
                }
                val ctrlWrap = LinearLayout(context).apply {
                    orientation = LinearLayout.VERTICAL
                }
                val perRow = 2
                var i = 0
                while (i < controls.size) {
                    val row = LinearLayout(context).apply {
                        orientation = LinearLayout.HORIZONTAL
                    }
                    for (j in 0 until perRow) {
                        val st = controls.getOrNull(i + j)
                        if (st != null) {
                            val on = st.on == true
                            val tile = LinearLayout(context).apply {
                                orientation = LinearLayout.VERTICAL
                                gravity = Gravity.CENTER_HORIZONTAL
                                setPadding(dp(8), dp(10), dp(8), dp(9))
                                background = HaloButtons.background(if (on) BtnStyle.MAIN else BtnStyle.CLEAR, dpf(16f))
                            }
                            tile.addView(
                                icon(st.def.icon, if (on) Color.BLACK else Color.WHITE),
                                LinearLayout.LayoutParams(dp(19), dp(19)),
                            )
                            tile.addView(
                                text(11f, if (on) Color.BLACK else Color.WHITE, true).apply {
                                    text = compactTileLabel(st.def)
                                    gravity = Gravity.CENTER
                                    maxLines = 1
                                    ellipsize = TextUtils.TruncateAt.END
                                    setPadding(0, dp(6), 0, 0)
                                },
                                LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT),
                            )
                            HaloButtons.react(tile, null, { hapticsEnabled }, depth = 0.92f)
                            tile.setOnClickListener {
                                if (st.def.id == "screenshot" || st.def.id == "record" || st.def.tile.isNotEmpty()) closePanel()
                                host.controlTap(st.def.id)
                            }
                            row.addView(tile, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply { if (j > 0) marginStart = dp(7) })
                        } else {
                            row.addView(View(context), LinearLayout.LayoutParams(0, 1, 1f).apply { marginStart = dp(7) })
                        }
                    }
                    ctrlWrap.addView(row, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { if (i > 0) topMargin = dp(7) })
                    i += perRow
                }
                leftCol.addView(ctrlWrap)
            }

            val quick = host.quickStates()
            if (quick.isNotEmpty()) {
                leftCol.addView(text(10.5f, white55, true).apply {
                    text = "ACTIVE"
                    letterSpacing = 0.08f
                    setPadding(dp(2), dp(12), 0, dp(6))
                })
                val quickCol = LinearLayout(context).apply {
                    orientation = LinearLayout.VERTICAL
                }
                quick.forEachIndexed { idx, q ->
                    val pill = LinearLayout(context).apply {
                        orientation = LinearLayout.HORIZONTAL
                        gravity = Gravity.CENTER_VERTICAL
                        setPadding(dp(11), dp(8), dp(10), dp(8))
                        background = HaloButtons.background(BtnStyle.MAIN, dpf(14f))
                    }
                    pill.addView(sized(icon(q.icon, Color.BLACK), dp(14)))
                    pill.addView(
                        text(11.5f, Color.BLACK, true).apply {
                            text = q.label
                            maxLines = 1
                            ellipsize = TextUtils.TruncateAt.END
                        },
                        LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                            marginStart = dp(7)
                            marginEnd = dp(6)
                        },
                    )
                    pill.addView(sized(icon(R.drawable.ic_close, Color.argb(150, 0, 0, 0)), dp(12)))
                    HaloButtons.react(pill, BtnStyle.MAIN, { hapticsEnabled }, depth = 0.94f)
                    pill.setOnClickListener {
                        haptic()
                        host.quickAction(q.id)
                    }
                    quickCol.addView(pill, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                        if (idx > 0) topMargin = dp(6)
                    })
                }
                leftCol.addView(quickCol)
            }

            val leftScroll = ScrollView(context).apply {
                isVerticalScrollBarEnabled = false
                overScrollMode = View.OVER_SCROLL_NEVER
                isVerticalFadingEdgeEnabled = true
                setFadingEdgeLength(dp(26))
                addView(leftCol, ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
            }
            split.addView(leftScroll, LinearLayout.LayoutParams(leftW, contentH))

            // Soft faded vertical divider between controls column and notifications column.
            val divider = View(context).apply {
                background = GradientDrawable(
                    GradientDrawable.Orientation.TOP_BOTTOM,
                    intArrayOf(Color.TRANSPARENT, Color.argb(34, 255, 255, 255), Color.TRANSPARENT),
                )
            }
            split.addView(divider, LinearLayout.LayoutParams(dp(1), contentH).apply {
                topMargin = dp(16)
                bottomMargin = dp(12)
            })
            panelLandscapeSplit = split
            panelLandscapeLeftScroll = leftScroll
            panelLandscapeDivider = divider
            panelLandscapeHandleH = handleH

            // Right column: Notifications header + full-height scrollable notification cards
            val rightCol = LinearLayout(context).apply {
                orientation = LinearLayout.VERTICAL
            }
            var listRef: LinearLayout? = null
            val header = LinearLayout(context).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding(dp(12), dp(14), dp(18), dp(6))
            }
            header.addView(text(14f, Color.WHITE, true).apply { text = "Notifications" })
            header.addView(text(10.5f, Color.WHITE, true).apply {
                countText = this
                text = items.size.toString()
                visibility = if (items.isNotEmpty()) View.VISIBLE else View.GONE
                gravity = Gravity.CENTER
                setPadding(dp(6), dp(2), dp(6), dp(2))
                background = HaloButtons.background(BtnStyle.CLEAR, dpf(9f))
            }, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { marginStart = dp(7) })
            header.addView(View(context), LinearLayout.LayoutParams(0, 1, 1f))
            header.addView(text(11.5f, Color.WHITE, true).apply {
                clearAllBtn = this
                text = "Clear all"
                visibility = if (items.size > 1) View.VISIBLE else View.GONE
                gravity = Gravity.CENTER
                setPadding(dp(10), dp(4), dp(10), dp(4))
                background = HaloButtons.background(BtnStyle.CLEAR, dpf(13f))
                HaloButtons.react(this, BtnStyle.CLEAR, { hapticsEnabled })
                setOnClickListener { listRef?.let { clearAllCards(it) } }
            })
            rightCol.addView(header)

            val list = EdgeFadeLayout(context).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(dp(10), dp(4), dp(12), dp(10))
            }
            listRef = list
            IslandStore.music?.let {
                list.addView(miniPlayer(it).apply { tag = PanelRowMeta("mini", "", "mini") })
            }
            panelEmptyView = null
            if (items.isEmpty()) {
                val empty = panelEmptyState(compact = true).apply { tag = PanelRowMeta("empty", "", "empty") }
                panelEmptyView = empty
                list.addView(
                    empty,
                    LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                        topMargin = dp(10)
                    },
                )
            }
            val groups = LinkedHashMap<String, MutableList<PanelItem>>()
            cancelPanelAnims()
            pendingPanelGroups.clear()
            for (item in items) groups.getOrPut(item.packageName) { ArrayList() }.add(item)
            panelGroups = groups
            panelList = list
            val entries = groups.entries.toList()
            val now = entries.take(FIRST_GROUPS)
            val later = entries.drop(FIRST_GROUPS)
            for ((pkg, group) in now) for (v in groupViews(pkg, group, pkg in openGroups)) list.addView(v)
            for ((pkg, group) in later) pendingPanelGroups.addLast(pkg to group)

            header.measure(MeasureSpec.makeMeasureSpec(rightW, MeasureSpec.EXACTLY), MeasureSpec.makeMeasureSpec(0, MeasureSpec.UNSPECIFIED))
            val rightScrollH = (contentH - header.measuredHeight).coerceAtLeast(dp(100))
            val scroll = ScrollView(context).apply {
                isVerticalScrollBarEnabled = false
                overScrollMode = View.OVER_SCROLL_NEVER
                isFillViewport = true
                isVerticalFadingEdgeEnabled = true
                setFadingEdgeLength(dp(28))
                setOnScrollChangeListener { _, _, scrollY, _, _ ->
                    maybeLoadMorePanelGroups(scrollY)
                }
                addView(list)
            }
            panelScrollView = scroll
            if (pendingPanelGroups.isNotEmpty()) {
                scroll.post { if (panelScrollView === scroll) maybeLoadMorePanelGroups(scroll.scrollY) }
            }
            if (panelQuiet) {
                val y = savedPanelY
                scroll.post { scroll.scrollTo(0, y) }
            }
            panelChromeH = header.measuredHeight + handleH
            panelRoom = rightScrollH
            panelLandscapeRightCol = rightCol
            panelLandscapeHeaderH = header.measuredHeight
            rightCol.addView(scroll, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, rightScrollH))
            split.addView(rightCol, LinearLayout.LayoutParams(rightW - dp(1), contentH))
            col.addView(split, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, contentH))

            // Always-visible bottom handle: tap or swipe up anywhere to tuck the landscape center away.
            col.addView(FrameLayout(context).apply {
                setPadding(0, dp(2), 0, dp(8))
                addView(View(context).apply {
                    background = HaloButtons.background(BtnStyle.CLEAR, dpf(2.5f))
                }, LayoutParams(dp(42), dp(4), Gravity.CENTER))
                setOnClickListener {
                    haptic()
                    closePanel()
                }
            }, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, handleH))
            return col
        }

        // ----- Top: date and battery beside the camera, then a big clock -----
        val date = text(13f, white70, true).apply { text = DateFormat.format("EEEE, d MMMM", Date()) }
        val batt = hRow()
        batt.addView(icon(R.drawable.ic_battery_full, Color.WHITE).apply { tag = "batt" }, LinearLayout.LayoutParams(dp(15), dp(15)))
        val battText = text(12.5f, Color.WHITE, true).apply { fontFeatureSettings = "tnum" }
        batt.addView(spaced(battText, 4))
        batteryText = battText
        col.addView(cameraRow(date, batt, w, top))

        val hero = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.BOTTOM
            setPadding(dp(20), dp(2), dp(20), dp(4))
        }
        val clock = text(40f, Color.WHITE, true).apply {
            fontFeatureSettings = "tnum"
            includeFontPadding = false
            letterSpacing = -0.02f
        }
        clockText = clock
        hero.addView(clock)
        hero.addView(text(13f, white55, false).apply {
            heroCountText = this
            text = when (items.size) {
                0 -> "Nothing new"
                1 -> "1 notification"
                else -> "${items.size} notifications"
            }
            setPadding(dp(12), 0, 0, dp(7))
        }, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        col.addView(hero)

        // ----- Your quick controls: round tiles with their names, spread evenly -----
        val controls = host.controlStates()
        if (controls.isNotEmpty()) {
            val grid = LinearLayout(context).apply {
                orientation = LinearLayout.HORIZONTAL
                setPadding(dp(12), dp(10), dp(12), dp(2))
            }
            for (st in controls) {
                val on = st.on == true
                val tile = LinearLayout(context).apply {
                    orientation = LinearLayout.VERTICAL
                    gravity = Gravity.CENTER_HORIZONTAL
                }
                val circle = ImageView(context).apply {
                    setImageResource(st.def.icon)
                    setColorFilter(if (on) Color.BLACK else Color.WHITE)
                    val pad = dp(11)
                    setPadding(pad, pad, pad, pad)
                    contentDescription = st.def.label
                    background = HaloButtons.background(if (on) BtnStyle.MAIN else BtnStyle.CLEAR, dpf(22f))
                }
                tile.addView(circle, LinearLayout.LayoutParams(dp(44), dp(44)))
                tile.addView(text(10.5f, if (on) Color.WHITE else white70, on).apply {
                    text = st.def.label
                    maxLines = 1
                    ellipsize = android.text.TextUtils.TruncateAt.END
                    gravity = Gravity.CENTER_HORIZONTAL
                    setPadding(dp(2), dp(5), dp(2), 0)
                }, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
                HaloButtons.react(tile, null, { hapticsEnabled }, depth = 0.86f)
                tile.setOnClickListener {
                    // Screenshots and Quick Settings taps need the panel out of the way.
                    if (st.def.id == "screenshot" || st.def.id == "record" || st.def.tile.isNotEmpty()) closePanel()
                    host.controlTap(st.def.id)
                }
                grid.addView(tile, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
            }
            col.addView(grid)
        }

        // ----- What's on right now (flashlight, Do Not Disturb, hotspot…): tap to switch off -----
        val quick = host.quickStates()
        if (quick.isNotEmpty()) {
            val chips = LinearLayout(context).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding(dp(18), dp(10), dp(18), dp(2))
            }
            quick.forEachIndexed { i, q ->
                chips.addView(chip(q.icon, q.label, active = true) {
                    haptic()
                    host.quickAction(q.id)
                }, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { if (i > 0) marginStart = dp(8) })
            }
            col.addView(android.widget.HorizontalScrollView(context).apply {
                isHorizontalFadingEdgeEnabled = true
                setFadingEdgeLength(dp(28))
                isHorizontalScrollBarEnabled = false
                overScrollMode = View.OVER_SCROLL_NEVER
                addView(chips)
            })
        }

        // ----- "Notifications" with the count, and Clear all on the right -----
        var listRef: LinearLayout? = null
        val header = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(20), dp(14), dp(14), dp(2))
        }
        header.addView(text(15f, Color.WHITE, true).apply { text = "Notifications" })
        header.addView(text(11f, Color.WHITE, true).apply {
            countText = this
            text = items.size.toString()
            visibility = if (items.isNotEmpty()) View.VISIBLE else View.GONE
            gravity = Gravity.CENTER
            setPadding(dp(7), dp(2), dp(7), dp(2))
            background = HaloButtons.background(BtnStyle.CLEAR, dpf(9f))
        }, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { marginStart = dp(8) })
        header.addView(View(context), LinearLayout.LayoutParams(0, 1, 1f))
        header.addView(text(12.5f, Color.WHITE, true).apply {
            clearAllBtn = this
            text = "Clear all"
            visibility = if (items.size > 1) View.VISIBLE else View.GONE
            gravity = Gravity.CENTER
            setPadding(dp(13), dp(6), dp(13), dp(6))
            background = HaloButtons.background(BtnStyle.CLEAR, dpf(15f))
            HaloButtons.react(this, BtnStyle.CLEAR, { hapticsEnabled })
            setOnClickListener { listRef?.let { clearAllCards(it) } }
        })
        col.addView(header)

        // Cards fade out at the sides as you swipe them away, instead of being cut off by the island's edge.
        val list = EdgeFadeLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(12), dp(4), dp(12), dp(14))
        }
        listRef = list
        IslandStore.music?.let {
            list.addView(miniPlayer(it).apply { tag = PanelRowMeta("mini", "", "mini") })
        }
        panelEmptyView = null
        if (items.isEmpty()) {
            val empty = panelEmptyState(compact = false).apply { tag = PanelRowMeta("empty", "", "empty") }
            panelEmptyView = empty
            list.addView(
                empty,
                LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                    topMargin = dp(10)
                },
            )
        }
        // Grouped by app, newest app first. Inflate only the initial viewport groups right away;
        // remaining groups load lazily as the user scrolls so 30+ notifications open without stalling.
        val groups = LinkedHashMap<String, MutableList<PanelItem>>()
        cancelPanelAnims()
        pendingPanelGroups.clear()
        for (item in items) groups.getOrPut(item.packageName) { ArrayList() }.add(item)
        panelGroups = groups
        panelList = list
        val entries = groups.entries.toList()
        val now = entries.take(FIRST_GROUPS)
        val later = entries.drop(FIRST_GROUPS)
        for ((pkg, group) in now) for (v in groupViews(pkg, group, pkg in openGroups)) list.addView(v)
        for ((pkg, group) in later) pendingPanelGroups.addLast(pkg to group)

        val sc = animScale()
        if (!panelQuiet && sc > 0f && !lowPower && screenActive) {
            var idx = 0
            for (i in 0 until list.childCount) {
                val v = list.getChildAt(i)
                val kind = rowMeta(v)?.kind
                if (kind == "g" || kind == "pile" || kind == "gc") {
                    if (idx >= 6) break
                    v.alpha = 0f
                    v.translationY = dpf(16f)
                    v.animate().alpha(1f).translationY(0f)
                        .setStartDelay((65L + idx * 34L).coerceAtMost(240L))
                        .setDuration((340L * sc).toLong().coerceAtLeast(90L))
                        .setInterpolator(DecelerateInterpolator(1.8f)).start()
                    idx++
                }
            }
        }
        list.measure(MeasureSpec.makeMeasureSpec(w, MeasureSpec.EXACTLY), MeasureSpec.makeMeasureSpec(0, MeasureSpec.UNSPECIFIED))
        col.measure(MeasureSpec.makeMeasureSpec(w, MeasureSpec.EXACTLY), MeasureSpec.makeMeasureSpec(0, MeasureSpec.UNSPECIFIED))
        val room = (panelMaxH() - col.measuredHeight).toInt()
        val scroll = ScrollView(context).apply {
            isVerticalScrollBarEnabled = false
            overScrollMode = View.OVER_SCROLL_NEVER
            isFillViewport = true
            isVerticalFadingEdgeEnabled = true
            setFadingEdgeLength(dp(30))
            setOnScrollChangeListener { _, _, scrollY, _, _ ->
                maybeLoadMorePanelGroups(scrollY)
            }
            addView(list)
        }
        panelScrollView = scroll
        if (panelQuiet) {
            val y = savedPanelY
            scroll.post { scroll.scrollTo(0, y) }
        }
        panelChromeH = col.measuredHeight
        panelRoom = max(room, dp(90))
        val initScrollH = if (pendingPanelGroups.isNotEmpty()) panelRoom else min(list.measuredHeight, panelRoom)
        if (pendingPanelGroups.isNotEmpty()) {
            scroll.post { if (panelScrollView === scroll) maybeLoadMorePanelGroups(scroll.scrollY) }
        }
        col.addView(scroll, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, initScrollH))
        // A handle at the bottom: swipe up anywhere (or tap it) to put the center away.
        col.addView(FrameLayout(context).apply {
            setPadding(0, dp(2), 0, dp(10))
            addView(View(context).apply {
                background = HaloButtons.background(BtnStyle.CLEAR, dpf(2.5f))
            }, LayoutParams(dp(38), dp(5), Gravity.CENTER))
            setOnClickListener {
                haptic()
                closePanel()
            }
        }, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(24)))
        return col
    }

    /** Unified neutral transparent glass surface on a 4dp corner grid (zero blur, zero heavy gradients). */
    private fun panelGlassBg(radiusDp: Float = 20f, fillAlpha: Int = 108, strokeAlpha: Int = 44): GradientDrawable =
        GradientDrawable().apply {
            setColor(Color.argb(fillAlpha, 14, 15, 18))
            setStroke(dp(1), Color.argb(strokeAlpha, 255, 255, 255))
            cornerRadius = dpf(radiusDp)
        }

    /** Glass empty state card shown when the notification center opens with zero notifications. */
    private fun panelEmptyState(compact: Boolean): View {
        val cardBox = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            val padV = if (compact) dp(16) else dp(24)
            setPadding(dp(16), padV, dp(16), padV)
            background = panelGlassBg(radiusDp = 20f, fillAlpha = 96, strokeAlpha = 40)
        }
        val medallion = FrameLayout(context).apply {
            background = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(Color.argb(30, 255, 255, 255))
                setStroke(dp(1), Color.argb(40, 255, 255, 255))
            }
        }
        val bell = icon(R.drawable.ic_bell, Color.WHITE)
        medallion.addView(bell, LayoutParams(dp(18), dp(18), Gravity.CENTER))
        val medSize = if (compact) dp(36) else dp(40)
        cardBox.addView(medallion, LinearLayout.LayoutParams(medSize, medSize))
        cardBox.addView(
            text(if (compact) 13.5f else 14.5f, Color.argb(248, 255, 255, 255), true).apply {
                text = "All caught up"
                gravity = Gravity.CENTER_HORIZONTAL
                setPadding(0, dp(12), 0, 0)
            },
            LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT),
        )
        cardBox.addView(
            text(if (compact) 11.5f else 12f, Color.argb(150, 255, 255, 255), false).apply {
                text = "New notifications will appear here"
                gravity = Gravity.CENTER_HORIZONTAL
                maxLines = 2
                setPadding(0, dp(4), 0, 0)
            },
            LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT),
        )
        if (animScale() > 0f && !lowPower) wobble(bell, 12f)
        return cardBox
    }

    /** Clear all: visible cards cascade smoothly off from top to bottom (no tilt, no squash), then close. */
    private fun clearAllCards(list: LinearLayout) {
        if (clearing) return
        clearing = true
        haptic()
        cancelPanelAnims()
        for (g in panelGroups.values) for (item in g) goneKeys += item.key
        panelGroups.clear()
        pendingPanelGroups.clear()
        openGroups.clear()
        updatePanelHeaderInPlace()

        val scroll = panelScrollView
        val viewTop = scroll?.scrollY ?: 0
        val viewBot = viewTop + (scroll?.height?.takeIf { it > 0 } ?: panelRoom)
        val visibleCards = ArrayList<View>()
        val offscreenCards = ArrayList<View>()
        for (i in 0 until list.childCount) {
            val v = list.getChildAt(i)
            val kind = rowMeta(v)?.kind
            if (kind == "g" || kind == "pile" || kind == "gh" || kind == "gc") {
                if (v.bottom >= viewTop && v.top <= viewBot) visibleCards += v else offscreenCards += v
            }
        }
        val sc = animScale()
        val canAnim = sc > 0f && !lowPower && screenActive && visibleCards.isNotEmpty()
        if (!canAnim) {
            for (v in visibleCards) list.removeView(v)
            for (v in offscreenCards) list.removeView(v)
            host.clearAll()
            clearing = false
            closePanel()
            return
        }
        for (v in offscreenCards) v.alpha = 0f
        val dur = (200L * sc).toLong().coerceIn(80L, 260L)
        val stepDelay = (36L * sc).toLong().coerceIn(16L, 48L)
        val interp = android.view.animation.AccelerateInterpolator(1.35f)
        visibleCards.forEachIndexed { i, v ->
            v.animate().cancel()
            v.isEnabled = false
            v.rotation = 0f
            val dist = v.width.coerceAtLeast(dp(220)).toFloat() * 1.15f
            v.animate()
                .translationX(dist)
                .alpha(0f)
                .setStartDelay((i * stepDelay).coerceAtMost(260L))
                .setDuration(dur)
                .setInterpolator(interp)
                .start()
        }
        val totalMs = dur + ((visibleCards.size - 1).coerceAtLeast(0) * stepDelay).coerceAtMost(260L) + 30L
        val done = Runnable {
            clearAllRunnable = null
            host.clearAll()
            clearing = false
            closePanel()
        }
        clearAllRunnable = done
        postDelayed(done, totalMs)
    }

    /**
     * A small rounded chip. Active ones (something you can switch off) are
     * white with black ink and a tiny ×; the battery chip is graphite.
     */
    private fun chip(iconRes: Int, label: String, active: Boolean, onTap: (() -> Unit)? = null): LinearLayout {
        val style = if (active) BtnStyle.MAIN else BtnStyle.CLEAR
        val fg = style.fg
        val c = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(10), dp(6), dp(12), dp(6))
            background = HaloButtons.background(style, dpf(15f))
        }
        c.addView(sized(icon(iconRes, fg), dp(14)))
        c.addView(spaced(text(12.5f, fg, true).apply { text = label }, 5))
        if (active) c.addView(sized(icon(R.drawable.ic_close, Color.argb(150, 0, 0, 0)), dp(12)).apply {
            (layoutParams as LinearLayout.LayoutParams).marginStart = dp(5)
        })
        if (onTap != null) {
            HaloButtons.react(c, style, { hapticsEnabled })
            c.setOnClickListener { onTap() }
        }
        return c
    }

    /** Music inside the notification center: transparent glass matching the notification cards. */
    private fun miniPlayer(m: MusicInfo): View {
        val box = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(12), dp(12), dp(8), dp(12))
            background = panelGlassBg(radiusDp = 20f, fillAlpha = 108, strokeAlpha = 44)
            setOnClickListener {
                haptic()
                panelOpen = false
                if (content is Content.Music) {
                    expanded = true
                    refresh()
                } else {
                    refresh()
                    host.openMusicApp(m)
                }
            }
        }
        val miniArt = roundImage(m.art, dpf(12f), m.accent, R.drawable.ic_note)
        miniMusicArt = miniArt
        miniMusicTrackKey = m.trackKey
        box.addView(miniArt, LinearLayout.LayoutParams(dp(44), dp(44)))
        val texts = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(12), 0, dp(8), 0)
        }
        val mTitle = text(14.5f, Color.argb(248, 255, 255, 255), true).apply { text = m.title }
        val mArtist = text(12.5f, Color.argb(180, 255, 255, 255), false).apply {
            text = m.artist.ifEmpty { m.appName }
            setPadding(0, dp(4), 0, 0)
        }
        miniMusicTitle = mTitle
        miniMusicArtist = mArtist
        miniMusicTextGroup = texts
        texts.addView(mTitle)
        texts.addView(mArtist)
        box.addView(texts, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        fun ctl(res: Int, action: () -> Unit) = ImageView(context).apply {
            setImageResource(res)
            setColorFilter(Color.WHITE)
            val pad = dp(7)
            setPadding(pad, pad, pad, pad)
            HaloButtons.react(this, null, { hapticsEnabled }, depth = 0.86f)
            setOnClickListener {
                action()
            }
        }
        val tc = m.controller?.transportControls
        box.addView(ctl(R.drawable.ic_prev) {
            recordMusicSkip(-1)
            tc?.skipToPrevious()
        }, LinearLayout.LayoutParams(dp(36), dp(36)))
        val play = ctl(if (m.playing) R.drawable.ic_pause else R.drawable.ic_play) {
            val now = IslandStore.music
            if (now?.playing == true) tc?.pause() else tc?.play()
        }
        playButton = play
        box.addView(play, LinearLayout.LayoutParams(dp(38), dp(38)))
        box.addView(ctl(R.drawable.ic_next) {
            recordMusicSkip(1)
            tc?.skipToNext()
        }, LinearLayout.LayoutParams(dp(36), dp(36)))
        box.layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { topMargin = dp(8) }
        return box
    }

    /** Above a fanned-out group: the app's icon, name and count, and a "Show less" pill. */
    private fun groupHeader(pkg: String, group: List<PanelItem>): View {
        val row = hRow().apply { setPadding(dp(4), dp(12), dp(4), dp(4)) }
        row.addView(roundImage(group.first().rich.appIcon, dpf(4f), Colors.GRAPHITE, R.drawable.ic_bell), LinearLayout.LayoutParams(dp(16), dp(16)))
        row.addView(spaced(text(12.5f, Color.argb(220, 255, 255, 255), true).apply { text = group.first().appName }, 8))
        row.addView(spaced(text(11.5f, Color.argb(145, 255, 255, 255), true).apply {
            tag = "gh_count"
            text = group.size.toString()
        }, 6), LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        val pill = hRow().apply {
            setPadding(dp(12), dp(4), dp(8), dp(4))
            background = panelGlassBg(radiusDp = 12f, fillAlpha = 96, strokeAlpha = 42)
            HaloButtons.react(this, null, { hapticsEnabled })
            setOnClickListener {
                toggleGroup(pkg, open = false)
            }
        }
        pill.addView(text(11.5f, Color.argb(235, 255, 255, 255), true).apply { text = "Show less" })
        pill.addView(icon(R.drawable.ic_chevron, Color.argb(210, 255, 255, 255)).apply { rotation = -90f }, LinearLayout.LayoutParams(dp(12), dp(12)).apply { marginStart = dp(4) })
        row.addView(pill)
        return row
    }

    /**
     * Several notifications from one app: same transparent neutral glass card, with
     * one or two clipped peeking glass layers underneath and "+N" — tap to fan out.
     */
    private fun stackedCard(pkg: String, group: List<PanelItem>): View {
        val behind = minOf(group.size - 1, 2)
        val box = PileLayout(context, behind, dp(8), dp(12), dpf(20f))
        val front = panelCard(group.first(), pkg, inPile = true, rowContainer = box) as LinearLayout
        // Replace trailing chevron with a crisp neutral glass "+N" count badge beside the unread dot.
        val meta = front.getChildAt(0) as LinearLayout
        meta.removeViewAt(meta.childCount - 1)
        meta.addView(text(11f, Color.argb(235, 255, 255, 255), true).apply {
            text = "+${group.size - 1}"
            gravity = Gravity.CENTER
            setPadding(dp(8), dp(2), dp(8), dp(2))
            background = GradientDrawable().apply {
                setColor(Color.argb(34, 255, 255, 255))
                setStroke(dp(1), Color.argb(42, 255, 255, 255))
                cornerRadius = dpf(12f)
            }
        }, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { marginStart = dp(8) })
        // Furthest card first, then nearer card, then the front card (back cards clip out front).
        for (i in behind downTo 1) {
            box.addView(View(context).apply {
                background = panelGlassBg(
                    radiusDp = 20f,
                    fillAlpha = if (i == 1) 82 else 56,
                    strokeAlpha = if (i == 1) 34 else 24,
                )
            })
        }
        front.layoutParams = ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
        box.addView(front)
        front.setOnClickListener {
            val active = activeInlineReply
            if (active != null) {
                if (active.cardView === front) return@setOnClickListener
                closeInlineReply(animate = true)
                return@setOnClickListener
            }
            toggleGroup(pkg, open = true)
        }
        swipeToDismiss(front, box) { dir, vx -> dismissGroupAnimated(pkg, box, dir, vx) }
        box.layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { topMargin = dp(8) }
        return box
    }

    /**
     * One notification card in the center: clean transparent neutral glass letting the panel
     * wallpaper or live video show through, thin hairline rim, 4dp grid geometry, clear
     * title/body/metadata hierarchy, and app accent reserved strictly for the icon tile and unread dot.
     */
    private fun panelCard(item: PanelItem, pkg: String, inPile: Boolean = false, rowContainer: View? = null): View {
        val raw = item.accent
        val hasAccent = raw != 0 && raw != Color.BLACK && raw != Color.WHITE
        val accent = if (hasAccent) raw else Colors.INK
        val cardView = SwipeCard(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), dp(12), dp(16), dp(12))
            background = panelGlassBg(radiusDp = 20f, fillAlpha = 108, strokeAlpha = 44)
        }
        cardView.setOnClickListener {
            val active = activeInlineReply
            if (active != null) {
                if (active.cardView === cardView) return@setOnClickListener
                closeInlineReply(animate = true)
                return@setOnClickListener
            }
            haptic()
            panelOpen = false
            refresh()
            host.openDetail(item.key)
        }
        val meta = hRow()
        meta.addView(roundImage(item.rich.appIcon, dpf(4f), Colors.GRAPHITE, R.drawable.ic_bell), LinearLayout.LayoutParams(dp(16), dp(16)))
        meta.addView(spaced(text(11.5f, Color.argb(158, 255, 255, 255), true).apply { text = item.appName }, 8))
        val ago = if (System.currentTimeMillis() - item.postTime < 60_000L) "now" else DateUtils.getRelativeTimeSpanString(item.postTime, System.currentTimeMillis(), DateUtils.MINUTE_IN_MILLIS, DateUtils.FORMAT_ABBREV_RELATIVE)
        meta.addView(spaced(text(11.5f, Color.argb(128, 255, 255, 255), false).apply { text = "· $ago" }, 6), LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        // Clean unread dot using the app accent as a small detail.
        meta.addView(View(context).apply {
            background = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(accent)
            }
        }, LinearLayout.LayoutParams(dp(6), dp(6)))
        meta.addView(icon(R.drawable.ic_chevron, Color.argb(104, 255, 255, 255)), LinearLayout.LayoutParams(dp(14), dp(14)).apply { marginStart = dp(6) })
        cardView.addView(meta)
        cardView.addView(
            messageRow(item.rich, big = false, panelGlass = true, accent = accent),
            LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { topMargin = dp(8) },
        )
        if (item.canReply) {
            cardView.addView(
                replyBar(item, pkg, cardView, rowContainer ?: cardView),
                LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(36)).apply { topMargin = dp(12) },
            )
        }
        cardView.layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { topMargin = dp(8) }
        if (!inPile) swipeToDismiss(cardView) { dir, vx -> dismissItemAnimated(pkg, item, cardView, dir, vx) }
        return cardView
    }

    /** Neutral transparent glass reply bar: expands inline inside the panel on tap (falls back to full reply screen only if unavailable). */
    private fun replyBar(item: PanelItem, pkg: String, cardView: SwipeCard, rowView: View): View {
        val bar = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(12), 0, dp(4), 0)
            background = panelGlassBg(radiusDp = 16f, fillAlpha = 56, strokeAlpha = 40)
            tag = "inline_reply_bar"
        }
        val who = item.title.take(22)
        bar.addView(
            text(12.5f, Color.argb(150, 255, 255, 255), false).apply {
                text = if (who.isNotBlank()) "Reply to $who…" else "Reply…"
            },
            LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f),
        )
        val send = ImageView(context).apply {
            setImageResource(R.drawable.ic_send)
            setColorFilter(Color.argb(235, 255, 255, 255))
            val pad = dp(7)
            setPadding(pad, pad, pad, pad)
            background = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(Color.argb(34, 255, 255, 255))
                setStroke(dp(1), Color.argb(46, 255, 255, 255))
            }
        }
        bar.addView(send, LinearLayout.LayoutParams(dp(28), dp(28)))
        bar.setOnClickListener {
            openInlineReply(item, pkg, cardView, rowView, bar)
        }
        return bar
    }

    /** Drag a card sideways to dismiss it; a plain tap still opens it. */
    @SuppressLint("ClickableViewAccessibility")
    /**
     * Swipe a card away. Quick: a flick of any length clears it, the card
     * follows the finger 1:1, flies off in ~0.1 s and the cards below close
     * the gap smoothly instead of jumping.
     */
    /**
     * Swipe a card sideways to clear it. Works from anywhere on the card,
     * even over its avatar, text or reply bar (the card takes the touch over
     * as soon as it's clearly sideways), while a tap still opens it and an
     * up-and-down drag still scrolls the list.
     */
    private fun swipeToDismiss(view: View, move: View = view, onDismiss: (dir: Float, flingVx: Float) -> Unit) {
        val slop = android.view.ViewConfiguration.get(context).scaledTouchSlop
        var downX = 0f
        var downY = 0f
        var dragging = false
        var tracker: android.view.VelocityTracker? = null
        val handle: (MotionEvent, Boolean) -> Boolean = { e, direct ->
            val v = view
            if (move in dismissingPanelViews || clearing || activeInlineReply?.cardView === v || activeInlineReply?.rowView === move) {
                false
            } else {
                if (e.actionMasked != MotionEvent.ACTION_DOWN) tracker?.addMovement(e)
                when (e.actionMasked) {
                    MotionEvent.ACTION_DOWN -> {
                        downX = e.rawX
                        downY = e.rawY
                        dragging = false
                        if (direct) v.isPressed = true
                        // Never overwrite translationY here: card may be gliding up smoothly from a prior swipe.
                        move.animate().cancel()
                        move.alpha = 1f
                        move.rotation = 0f
                        tracker?.recycle()
                        tracker = android.view.VelocityTracker.obtain().also { it.addMovement(e) }
                    }
                    MotionEvent.ACTION_MOVE -> {
                        val dx = e.rawX - downX
                        val dy = e.rawY - downY
                        if (!dragging && abs(dx) > slop * 0.6f && abs(dx) > abs(dy) * 0.9f) {
                            dragging = true
                            v.isPressed = false
                            v.parent?.requestDisallowInterceptTouchEvent(true)
                        }
                        if (dragging) {
                            move.translationX = dx
                            move.alpha = (1f - abs(dx) / v.width.coerceAtLeast(1) * 0.85f).coerceIn(0.15f, 1f)
                            move.rotation = 0f
                        } else if (abs(dy) > slop) {
                            v.isPressed = false
                        }
                    }
                    MotionEvent.ACTION_UP -> {
                        v.isPressed = false
                        val dx = e.rawX - downX
                        tracker?.computeCurrentVelocity(1000)
                        val vx = tracker?.xVelocity ?: 0f
                        tracker?.recycle()
                        tracker = null
                        val flick = abs(vx) > 600f && Math.signum(vx) == Math.signum(dx)
                        if (dragging && (abs(dx) > v.width * 0.22f || flick)) {
                            haptic()
                            val dir = if ((if (flick) vx else dx) > 0f) 1f else -1f
                            onDismiss(dir, abs(vx))
                        } else if (dragging) {
                            val sc = animScale()
                            if (sc > 0f && !lowPower) {
                                move.animate().translationX(0f).alpha(1f).rotation(0f)
                                    .setDuration((360L * sc).toLong().coerceAtLeast(90L))
                                    .setInterpolator(android.view.animation.OvershootInterpolator(1.6f)).start()
                            } else {
                                move.translationX = 0f
                                move.alpha = 1f
                                move.rotation = 0f
                            }
                        } else {
                            if (direct && abs(e.rawY - downY) < slop && abs(dx) < slop) v.performClick()
                        }
                        dragging = false
                    }
                    MotionEvent.ACTION_CANCEL -> {
                        v.isPressed = false
                        val sc = animScale()
                        if (sc > 0f && !lowPower) {
                            move.animate().translationX(0f).alpha(1f).rotation(0f)
                                .setDuration((320L * sc).toLong().coerceAtLeast(80L))
                                .setInterpolator(android.view.animation.OvershootInterpolator(1.6f)).start()
                        } else {
                            move.translationX = 0f
                            move.alpha = 1f
                            move.rotation = 0f
                        }
                        dragging = false
                        tracker?.recycle()
                        tracker = null
                    }
                }
                dragging
            }
        }
        if (view is SwipeCard) {
            view.swipe = handle
        } else {
            view.setOnTouchListener { _, e ->
                handle(e, true)
                true
            }
        }
    }

    // =====================================================================
    // Live values
    // =====================================================================

    private fun currentMusic(): MusicInfo? = (content as? Content.Music)?.info

    private fun openCurrent() {
        when (val c = content) {
            is Content.Music -> host.openMusicApp(c.info)
            is Content.Note -> {
                IslandStore.dismissNotif()
                host.openDetail(c.note.key)
            }
            is Content.Call -> host.send(c.call.contentIntent)
            is Content.Timer -> host.send(c.timer.contentIntent)
            is Content.Transfer -> host.send(c.transfer.contentIntent)
            is Content.Nav -> host.send(c.nav.contentIntent)
            is Content.Alarm -> host.send(c.alarm.contentIntent)
            is Content.Otp -> host.send(c.otp.contentIntent)
            is Content.Live -> host.send(c.live.contentIntent)
            else -> return
        }
        haptic()
        expanded = false
        refresh()
    }

    private fun updateProgress() {
        val m = currentMusic() ?: return
        val bar = progress ?: return
        val pos = m.currentPosition()
        val dur = m.durationMs
        bar.fraction = if (dur > 0) pos.toFloat() / dur else 0f
        elapsedText?.text = fmt(pos)
        remainText?.text = if (dur > 0) "-" + fmt(max(0L, dur - pos)) else ""
    }

    private fun updateTimer() {
        val tv = timerText ?: return
        when (val c = content) {
            is Content.Call -> tv.text = when {
                c.call.ringing -> "Ringing"
                c.call.connecting -> "Calling…"
                c.call.startedAt > 0 -> fmt(System.currentTimeMillis() - c.call.startedAt)
                else -> "On call"
            }
            is Content.Rec -> {
                val r = c.rec
                if (r.saving) return
                val n = r.countdown()
                if (r.countdownUntil > 0L) {
                    // On the pill the ring's frame loop owns the number; here only for the open card.
                    if (mode != Mode.COMPACT) showCount(tv, n)
                } else {
                    tv.text = fmt(r.elapsedMs())
                }
            }
            is Content.Timer -> {
                val t = c.timer
                val now = System.currentTimeMillis()
                // Rounded the way the clock app shows it: a timer counts whole seconds down
                // (10:00 until it really drops), a stopwatch counts them up.
                val left = max(0L, t.anchor - now)
                tv.text = when {
                    t.anchor == 0L -> t.pausedText
                    t.countDown -> fmt(left + 999L)
                    else -> fmt(now - t.anchor)
                }
                timerHund?.text = if (t.anchor != 0L && !t.countDown) ",%02d".format(((now - t.anchor) % 1000L) / 10L) else ""
                if (t.countDown && t.anchor != 0L) {
                    val total = max(timerTotals[t.key] ?: 0L, left).coerceAtLeast(1L)
                    timerTotals[t.key] = total
                    val f = left.toFloat() / total
                    timerRing?.progress = f
                    timerBar?.fraction = f
                    timerEnds?.text = "Ends at " + DateFormat.format(if (DateFormat.is24HourFormat(context)) "HH:mm" else "h:mm a", Date(t.anchor))
                } else if (t.countDown) {
                    timerEnds?.text = "Paused"
                }
            }
            else -> {}
        }
    }

    private fun updateClock() {
        clockText?.text = DateFormat.format(if (DateFormat.is24HourFormat(context)) "HH:mm" else "h:mm", Date())
        val bt = batteryText ?: return
        val bm = context.getSystemService(BatteryManager::class.java) ?: return
        val pct = bm.getIntProperty(BatteryManager.BATTERY_PROPERTY_CAPACITY)
        val charging = bm.isCharging
        bt.text = "$pct%"
        val color = when {
            charging -> Colors.GREEN
            pct <= 15 -> Colors.SILVER
            else -> Color.WHITE
        }
        bt.setTextColor(color)
        ((bt.parent as? ViewGroup)?.findViewWithTag<ImageView>("batt"))?.let { img ->
            img.setImageResource(if (charging) R.drawable.ic_bolt else if (pct <= 15) R.drawable.ic_battery_low else R.drawable.ic_battery_full)
            img.setColorFilter(color)
        }
    }

    private fun fmt(ms: Long): String {
        val s = max(0L, ms) / 1000
        return if (s >= 3600) "%d:%02d:%02d".format(s / 3600, (s / 60) % 60, s % 60) else "%d:%02d".format(s / 60, s % 60)
    }

    // =====================================================================
    // Touch (forwarded from the touch window)
    // =====================================================================

    private fun haptic() {
        if (hapticsEnabled) performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
    }

    private var shaking: android.animation.Animator? = null

    /**
     * Wrong PIN, pattern, password or fingerprint: the island shakes "no"
     * side to side like an iPhone, the padlock flashes red, and a firm
     * buzz. Moves the drawn island only (one layer), so it's cheap.
     */
    fun shake() {
        if (mode == Mode.HIDDEN) return
        shaking?.cancel()
        val d = dpf(11f)
        shaking = android.animation.ObjectAnimator.ofFloat(this, View.TRANSLATION_X, 0f, -d, d, -d * 0.8f, d * 0.6f, -d * 0.4f, d * 0.2f, 0f).apply {
            duration = 520L
            interpolator = DecelerateInterpolator(0.6f)
            start()
        }
        lockGlyph?.let { g ->
            g.color = Colors.RED
            g.animate().scaleX(1.18f).scaleY(1.18f).setDuration(90L).withEndAction {
                g.animate().scaleX(1f).scaleY(1f).setDuration(380L).setInterpolator(android.view.animation.OvershootInterpolator(3f)).start()
            }.start()
            postDelayed({ lockGlyph?.color = Color.WHITE }, 900L)
        }
        // A little squash as it shakes, so it feels like it's saying no.
        springs[1].kick(-v(1) * 2.2f)
        if (hapticsEnabled) performHapticFeedback(if (android.os.Build.VERSION.SDK_INT >= 30) HapticFeedbackConstants.REJECT else HapticFeedbackConstants.LONG_PRESS)
    }

    /** The screen turned on while locked: the padlock gives a little nod hello. */
    fun wakeNod() {
        val g = lockGlyph ?: return
        g.animate().cancel()
        g.translationY = -dpf(4f)
        g.animate().translationY(0f).setDuration(520L).setInterpolator(android.view.animation.OvershootInterpolator(3.5f)).start()
    }

    private fun onBubble(x: Float, y: Float): Boolean {
        if (bubble == null || v(7) < 0.35f) return false
        val cx = if (bubbleVisible) bubbleLiveX else bubbleCenterX(v(0), v(8))
        val cy = if (bubbleVisible) bubbleLiveY else v(6)
        val rBase = if (bubbleVisible) max(bubbleLiveRx, bubbleLiveRy) else v(8) / 2f
        val dx = x - cx
        val dy = y - cy
        val r = rBase + dpf(6f)
        return dx * dx + dy * dy <= r * r
    }

    private var skipped = false

    private val gestures = GestureDetector(context, object : GestureDetector.SimpleOnGestureListener() {
        override fun onDown(e: MotionEvent): Boolean {
            skipped = false
            return true
        }

        // A clear sideways drag on the music pill skips too (no need to flick fast).
        override fun onScroll(e1: MotionEvent?, e2: MotionEvent, distanceX: Float, distanceY: Float): Boolean {
            if (skipped || e1 == null || mode != Mode.COMPACT || content !is Content.Music) return false
            val dx = e2.x - e1.x
            val dy = e2.y - e1.y
            if (abs(dx) > dpf(30f) && abs(dx) > abs(dy) * 1.3f) {
                val tc = currentMusic()?.controller?.transportControls ?: return false
                skipped = true
                haptic()
                if (dx < 0) {
                    recordMusicSkip(1)
                    tc.skipToNext()
                } else {
                    recordMusicSkip(-1)
                    tc.skipToPrevious()
                }
                return true
            }
            return false
        }

        override fun onSingleTapUp(e: MotionEvent): Boolean {
            if (onBubble(e.x, e.y)) {
                haptic()
                bubble?.onTap?.invoke()
                return true
            }
            when {
                mode == Mode.IDLE -> {
                    haptic()
                    openPanel()
                }
                mode == Mode.PANEL -> {}
                content is Content.Siphon -> {}
                content is Content.Note -> {
                    haptic()
                    if (mode == Mode.COMPACT) openNote() else openCurrent()
                }
                content is Content.Popup && (content as Content.Popup).pop.kind == "charge" && mode == Mode.COMPACT -> {
                    haptic()
                    IslandStore.holdPop(10_000L)
                    expanded = true
                    refresh()
                }
                content is Content.Popup -> {
                    haptic()
                    IslandStore.dismissPop()
                }
                content is Content.Torch -> {
                    haptic()
                    host.torchOff()
                }
                canExpand(content) -> {
                    haptic()
                    if (mode == Mode.COMPACT) {
                        expanded = true
                        refresh()
                    } else {
                        openCurrent()
                    }
                }
            }
            return true
        }

        override fun onLongPress(e: MotionEvent) {
            // Holding the bubble opens its app.
            if (onBubble(e.x, e.y)) {
                bubble?.onHold?.let {
                    haptic()
                    it()
                    return
                }
            }
            val c = content
            if (c is Content.Siphon) return
            if (c is Content.Note) {
                haptic()
                IslandStore.dismissNotif()
                host.send(c.note.contentIntent)
                return
            }
            when {
                mode == Mode.COMPACT && canExpand(content) -> openCurrent()
                mode == Mode.COMPACT || mode == Mode.IDLE -> openPanel()
            }
        }

        override fun onFling(e1: MotionEvent?, e2: MotionEvent, velocityX: Float, velocityY: Float): Boolean {
            if (skipped) return true
            val music = currentMusic()
            // Sideways on an alert or Siphon card never skips music.
            if (abs(velocityX) > abs(velocityY) && (content is Content.Note || content is Content.Siphon)) return true
            if (abs(velocityX) > abs(velocityY) && mode != Mode.PANEL) {
                val tc = music?.controller?.transportControls ?: return false
                haptic()
                if (velocityX < 0) {
                    recordMusicSkip(1)
                    tc.skipToNext()
                } else {
                    recordMusicSkip(-1)
                    tc.skipToPrevious()
                }
                return true
            }
            if (velocityY < 0) {
                if (mode != Mode.PANEL && (content is Content.Note || content is Content.Popup)) {
                    flingVy = (velocityY * 0.22f).coerceIn(-dpf(600f), -dpf(220f))
                }
                when {
                    mode == Mode.PANEL -> closePanel()
                    content is Content.Siphon -> host.siphonClose()
                    content is Content.Note -> IslandStore.dismissNotif()
                    content is Content.Popup -> IslandStore.dismissPop()
                    mode == Mode.EXPANDED -> {
                        expanded = false
                        refresh()
                    }
                }
                return true
            }
            if (velocityY > 0) {
                when {
                    mode == Mode.IDLE -> openPanel()
                    mode == Mode.COMPACT && canExpand(content) -> {
                        expanded = true
                        refresh()
                    }
                    content is Content.Note -> if (mode == Mode.COMPACT) openNote() else openCurrent()
                }
                return true
            }
            return false
        }
    })

    override fun dispatchKeyEvent(event: android.view.KeyEvent): Boolean {
        if (event.keyCode == android.view.KeyEvent.KEYCODE_BACK && event.action == android.view.KeyEvent.ACTION_UP) {
            if (mode == Mode.PANEL && activeInlineReply != null) {
                closeInlineReply(animate = true)
                return true
            }
            if (content is Content.Siphon) {
                host.siphonClose()
                return true
            }
        }
        return super.dispatchKeyEvent(event)
    }

    override fun dispatchTouchEvent(ev: MotionEvent): Boolean {
        val siphonInput = (content as? Content.Siphon)?.info?.stage == SiphonStage.INPUT
        val inlineActive = mode == Mode.PANEL && activeInlineReply != null && activeInlineReply?.closing != true
        if (siphonInput || inlineActive) {
            if (ev.actionMasked == MotionEvent.ACTION_OUTSIDE) {
                if (inlineActive) closeInlineReply(animate = true) else onOutsideTouch()
                return true
            }
            if (ev.actionMasked == MotionEvent.ACTION_DOWN) {
                pillRect(v(0), v(1), v(6), rect)
                if (!rect.contains(ev.x, ev.y)) {
                    if (inlineActive) closeInlineReply(animate = true) else onOutsideTouch()
                    return true
                }
            }
        }
        val blockSqueeze = siphonInput || inlineActive
        // Open cards light up under your finger (the glass glow follows it).
        val lit = mode != Mode.IDLE && mode != Mode.HIDDEN
        if (lit) {
            touchX = ev.x
            touchY = ev.y
        }
        when (ev.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                pillRect(v(0), v(1), v(6), rect)
                pivotX = rect.centerX()
                pivotY = rect.top
                downX = ev.x
                downY = ev.y
                stretchTicked = false
                compactUpTicked = false
                if (!blockSqueeze && onBubble(ev.x, ev.y)) {
                    bubblePressed = true
                    springs[14].to(0.83f, k * 1.45f, 0.72f)
                    startFrames()
                } else {
                    bubblePressed = false
                    if (!blockSqueeze) {
                        // A squeeze, then a springy release (bigger cards give a little less).
                        val sq = if (mode == Mode.COMPACT || mode == Mode.IDLE) 0.93f else 0.98f
                        animate().scaleX(sq).scaleY(sq).setDuration(90L).setInterpolator(DecelerateInterpolator(2f)).start()
                    }
                }
                if (lit) glowTo(1f)
            }
            MotionEvent.ACTION_MOVE -> {
                if (lit && pressGlow > 0f) invalidate()
                if (bubblePressed) {
                    if (!onBubble(ev.x, ev.y)) {
                        bubblePressed = false
                        springs[14].to(1f, k * 1.05f, 0.42f)
                        startFrames()
                    }
                } else if (!blockSqueeze && content !is Content.Siphon && (abs(ev.y - downY) > dpf(6f) || abs(ev.x - downX) > dpf(6f))) {
                    animate().cancel()
                    stretch(ev)
                }
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                val wasBubblePress = bubblePressed
                if (wasBubblePress) {
                    bubblePressed = false
                    springs[14].to(1f, k * 1.05f, 0.38f)
                    startFrames()
                }
                val draggedUpCompact = !wasBubblePress && ev.actionMasked == MotionEvent.ACTION_UP && mode == Mode.COMPACT && compactUpTicked && (ev.y - downY) < -dpf(20f)
                compactUpTicked = false
                if (draggedUpCompact) {
                    flingVy = -dpf(320f)
                    when (content) {
                        is Content.Note -> IslandStore.dismissNotif()
                        is Content.Popup -> IslandStore.dismissPop()
                        is Content.Siphon -> host.siphonClose()
                        else -> {}
                    }
                }
                // Let go: snaps back with a wobble (the morph to the new shape carries on from here).
                if (!blockSqueeze && !wasBubblePress) {
                    animate().scaleX(1f).scaleY(1f).translationX(0f).translationY(0f).setDuration(560L).setInterpolator(android.view.animation.OvershootInterpolator(3.8f)).start()
                }
                if (pressGlow > 0f || lit) glowTo(0f)
            }
        }
        lastTouch = SystemClock.uptimeMillis()
        if (content is Content.Note) IslandStore.holdNotif(4_000L)
        return super.dispatchTouchEvent(ev)
    }

    /** Tap the alert pill: it opens into the whole notification (and stays a little longer). */
    private fun openNote() {
        noteOpen = true
        IslandStore.holdNotif(9_000L)
        haptic()
        refresh()
    }

    // ----- Swiping between alerts -----
    //
    // Like pages: the alert next to this one is laid out beside it, and both
    // move together under your finger, so you see the next one coming. The
    // island's height blends between the two as you drag. The one leaving
    // sinks back a touch and the one arriving rises to meet you.

    private var pendingSlide = 0
    private var noteSwiping = false
    private var upSwiping = false
    private var upTicked = false
    private var swipeX = 0f
    private var swipeY = 0f
    private var swipeVt: android.view.VelocityTracker? = null
    private val swipeSlop = android.view.ViewConfiguration.get(context).scaledTouchSlop
    private var neighbour: View? = null
    private var neighbourDir = 0
    private var neighbourH = 0f
    private var startH = 0f
    private var crossed = false
    private var stripAnim: android.animation.ValueAnimator? = null

    /** True when a scrollable child under (x, y) can still scroll further down (so dragging up should scroll it, not close the sheet). */
    private fun canChildScrollDown(parentView: View?, x: Float, y: Float): Boolean {
        val vg = parentView as? ViewGroup ?: return false
        for (i in vg.childCount - 1 downTo 0) {
            val child = vg.getChildAt(i)
            if (child.visibility != View.VISIBLE) continue
            val cx = x - child.left + vg.scrollX - child.translationX
            val cy = y - child.top + vg.scrollY - child.translationY
            if (cx < 0f || cy < 0f || cx > child.width || cy > child.height) continue
            if (child.canScrollVertically(1)) return true
            if (canChildScrollDown(child, cx, cy)) return true
        }
        return false
    }

    private fun dismissUpward(vy: Float = -dpf(360f)) {
        haptic()
        if (mode != Mode.PANEL && (content is Content.Note || content is Content.Popup)) {
            flingVy = (vy * 0.22f).coerceIn(-dpf(600f), -dpf(220f))
        }
        when {
            mode == Mode.PANEL -> closePanel()
            content is Content.Siphon -> host.siphonClose()
            content is Content.Note -> IslandStore.dismissNotif()
            content is Content.Popup -> IslandStore.dismissPop()
            mode == Mode.EXPANDED -> {
                expanded = false
                refresh()
            }
        }
    }

    private fun handleUpSwipe(e: MotionEvent) {
        swipeVt?.addMovement(e)
        val dy = e.rawY - swipeY
        when (e.actionMasked) {
            MotionEvent.ACTION_MOVE -> {
                val lift = rubber(dy.coerceAtMost(0f), dpf(48f))
                translationY = lift * 0.72f
                val ready = dy < -dpf(28f)
                if (ready && !upTicked) {
                    upTicked = true
                    haptic()
                } else if (!ready) {
                    upTicked = false
                }
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                swipeVt?.computeCurrentVelocity(1000)
                val vy = swipeVt?.yVelocity ?: 0f
                swipeVt?.recycle()
                swipeVt = null
                val shouldClose = e.actionMasked == MotionEvent.ACTION_UP &&
                    (dy < -dpf(28f) || (vy < -420f && dy < -dpf(10f)))
                upSwiping = false
                upTicked = false
                if (shouldClose) {
                    dismissUpward(vy)
                }
                animate().translationY(0f).scaleX(1f).scaleY(1f).setDuration(320L)
                    .setInterpolator(android.view.animation.OvershootInterpolator(2.2f)).start()
            }
        }
    }

    override fun onInterceptTouchEvent(e: MotionEvent): Boolean {
        val siphonInput = (content as? Content.Siphon)?.info?.stage == SiphonStage.INPUT
        val allowUpDismiss = (mode == Mode.PANEL || mode == Mode.EXPANDED) && !siphonInput && progress?.dragging != true
        val allowNotePaging = content is Content.Note && mode == Mode.EXPANDED
        if (!allowUpDismiss && !allowNotePaging) return false
        when (e.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                swipeX = e.rawX
                swipeY = e.rawY
                noteSwiping = false
                upSwiping = false
                upTicked = false
                swipeVt?.recycle()
                swipeVt = android.view.VelocityTracker.obtain()
                swipeVt?.addMovement(e)
            }
            MotionEvent.ACTION_MOVE -> {
                swipeVt?.addMovement(e)
                val dx = e.rawX - swipeX
                val dy = e.rawY - swipeY
                if (allowNotePaging && !noteSwiping && !upSwiping && abs(dx) > swipeSlop * 0.7f && abs(dx) > abs(dy) && IslandStore.notePosition().second > 1) {
                    noteSwiping = true
                    parent?.requestDisallowInterceptTouchEvent(true)
                    swipeX = e.rawX
                    stripAnim?.cancel()
                    startH = v(1)
                    crossed = false
                } else if (allowUpDismiss && !noteSwiping && !upSwiping && dy < -swipeSlop * 1.15f && abs(dy) > abs(dx) * 1.35f) {
                    // Only intercept upward drag when no scrollable list under the finger can scroll further down.
                    val s = slot
                    val canScroll = if (s != null) {
                        canChildScrollDown(s, e.x - s.left - s.translationX, e.y - s.top - s.translationY)
                    } else false
                    if (!canScroll) {
                        upSwiping = true
                        upTicked = false
                        swipeY = e.rawY
                        parent?.requestDisallowInterceptTouchEvent(true)
                    }
                }
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                if (!noteSwiping && !upSwiping) {
                    swipeVt?.recycle()
                    swipeVt = null
                }
            }
        }
        return noteSwiping || upSwiping
    }

    /** The alert on the side we're dragging towards, built and placed beside this one. */
    private fun ensureNeighbour(dir: Int, w: Int): View? {
        if (neighbourDir == dir && neighbour != null) return neighbour
        dropNeighbour()
        val (at, count) = IslandStore.notePosition()
        val j = at + dir
        if (j !in 0 until count) return null
        val note = IslandStore.recentNotes.getOrNull(j) ?: return null
        val s = slot ?: return null
        val view = buildNote(note, w, gapTop() + effectiveOffsetY())
        view.measure(MeasureSpec.makeMeasureSpec(w, MeasureSpec.EXACTLY), MeasureSpec.makeMeasureSpec(0, MeasureSpec.UNSPECIFIED))
        neighbourH = min(view.measuredHeight.toFloat(), panelMaxH())
        // Tall enough for whichever is taller (the island's shape does the clipping).
        val lp = s.layoutParams
        val need = max(lp.height, neighbourH.toInt())
        if (lp.height != need) {
            lp.height = need
            s.layoutParams = lp
        }
        s.addView(view, LayoutParams(w, LayoutParams.WRAP_CONTENT))
        neighbour = view
        neighbourDir = dir
        return view
    }

    private fun dropNeighbour() {
        neighbour?.let { (it.parent as? ViewGroup)?.removeView(it) }
        neighbour = null
        neighbourDir = 0
    }

    /** Lays out the strip for an offset [dx] (how far the current card has moved). */
    private fun placeStrip(card: View, dx: Float, w: Float) {
        val gap = dpf(14f)
        card.translationX = dx
        val f = (abs(dx) / (w + gap)).coerceIn(0f, 1f)
        // Leaving: sinks back a little. Arriving: rises to full size.
        val out = 1f - 0.06f * f
        card.scaleX = out
        card.scaleY = out
        card.alpha = 1f - 0.5f * f
        neighbour?.let { n ->
            n.translationX = dx + (if (neighbourDir > 0) 1f else -1f) * (w + gap)
            val inn = 0.94f + 0.06f * f
            n.scaleX = inn
            n.scaleY = inn
            n.alpha = 0.5f + 0.5f * f
        }
        // The island's height blends between the two alerts.
        if (neighbour != null) {
            val h = startH + (neighbourH - startH) * f
            springs[1].snap(h)
            springs[2].snap(min(dpf(32f), h / 2f))
            springs[6].snap(cyFor(Mode.EXPANDED, h))
            updateClip()
            invalidate()
        }
    }

    private fun noteSwipe(e: MotionEvent) {
        val card = slot?.getChildAt(0) ?: return
        swipeVt?.addMovement(e)
        val dx = e.rawX - swipeX
        val w = card.width.coerceAtLeast(1).toFloat()
        // Swipe left = the next (older) alert; right = back to a newer one.
        val dir = if (dx < 0) 1 else -1
        val n = ensureNeighbour(dir, card.width)
        when (e.actionMasked) {
            MotionEvent.ACTION_MOVE -> {
                // Nothing that way: it only gives a little.
                placeStrip(card, if (n != null) dx else dx * 0.22f, w)
                val past = n != null && abs(dx) > w * 0.3f
                if (past != crossed) {
                    crossed = past
                    if (past) haptic()
                }
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                swipeVt?.computeCurrentVelocity(1000)
                val vx = swipeVt?.xVelocity ?: 0f
                swipeVt?.recycle()
                swipeVt = null
                noteSwiping = false
                val go = n != null && e.actionMasked == MotionEvent.ACTION_UP &&
                    (abs(dx) > w * 0.3f || (abs(vx) > 650f && (vx < 0) == (dx < 0)))
                val gap = dpf(14f)
                val from = card.translationX
                val to = if (go) (if (dx < 0) -(w + gap) else (w + gap)) else 0f
                // Keeps the speed of your flick, then eases in like a page settling.
                val dist = abs(to - from)
                val ms = if (abs(vx) > 400f) (dist / abs(vx) * 1000f * 1.6f).toLong().coerceIn(160L, 340L) else (180L + dist / w * 160L).toLong()
                stripAnim = android.animation.ValueAnimator.ofFloat(from, to).apply {
                    duration = ms
                    interpolator = android.view.animation.PathInterpolator(0.2f, 0.9f, 0.25f, 1f)
                    addUpdateListener { placeStrip(card, it.animatedValue as Float, w) }
                    addListener(object : android.animation.AnimatorListenerAdapter() {
                        override fun onAnimationEnd(a: android.animation.Animator) {
                            if (go) {
                                // The arriving alert is now in place: make it the shown one, with no jump.
                                pendingSlide = 1
                                dropNeighbour()
                                if (!IslandStore.showSibling(dir)) pendingSlide = 0
                            } else {
                                card.scaleX = 1f
                                card.scaleY = 1f
                                card.alpha = 1f
                                dropNeighbour()
                                springs[1].snap(startH)
                                springs[2].snap(min(dpf(32f), startH / 2f))
                                springs[6].snap(cyFor(Mode.EXPANDED, startH))
                                updateClip()
                                invalidate()
                            }
                        }
                    })
                    start()
                }
            }
        }
    }

    @SuppressLint("ClickableViewAccessibility")
    // The glass lights up under your finger while you touch the open island.
    private var pressGlow = 0f
    private var touchX = 0f
    private var touchY = 0f
    private var glowAnim: android.animation.ValueAnimator? = null

    private fun glowTo(target: Float) {
        glowAnim?.cancel()
        glowAnim = android.animation.ValueAnimator.ofFloat(pressGlow, target).apply {
            duration = if (target > 0f) 140L else 380L
            addUpdateListener {
                pressGlow = it.animatedValue as Float
                invalidate()
            }
            start()
        }
    }

    override fun onTouchEvent(event: MotionEvent): Boolean {
        if (upSwiping) {
            handleUpSwipe(event)
            return true
        }
        if (noteSwiping) {
            noteSwipe(event)
            return true
        }
        gestures.onTouchEvent(event)
        return true
    }

    override fun onDetachedFromWindow() {
        super.onDetachedFromWindow()
        cancelPendingSpringStart()
        Choreographer.getInstance().removeFrameCallback(frameCallback)
        animating = false
        removeCallbacks(ticker)
        removeCallbacks(timerTick)
        cancelPanelAnims()
        bubbleVideoLogging = false
        removeCallbacks(bubbleVideoLogTick)
        islandAnim?.stop()
        islandAnim?.callback = null
        panelAnim?.stop()
        panelAnim?.callback = null
        posterFadeAnim?.cancel()
        posterFadeAnim = null
        ownerCrossfadeAnim?.cancel()
        ownerCrossfadeAnim = null
        liveVideoView?.releasePlayer()
    }
}


/** Marks the island's content holders (clipped to its live shape). */
private const val SLOT_TAG = "island_slot"


/**
 * A pile of transparent glass notification cards: the last child is the front card;
 * back cards clip out the rounded shape directly in front of them so translucent glass
 * never double-stacks opacity behind the front card.
 */
@SuppressLint("ViewConstructor")
class PileLayout(
    context: Context,
    private val behind: Int,
    private val step: Int,
    private val inset: Int,
    private val cornerRadius: Float = 20f * context.resources.displayMetrics.density,
) : ViewGroup(context) {
    private val clipPath = android.graphics.Path()
    private val clipRect = RectF()

    init {
        clipChildren = false
    }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val w = MeasureSpec.getSize(widthMeasureSpec)
        val front = getChildAt(childCount - 1)
        if (front == null) {
            setMeasuredDimension(w, 0)
            return
        }
        front.measure(MeasureSpec.makeMeasureSpec(w, MeasureSpec.EXACTLY), MeasureSpec.makeMeasureSpec(0, MeasureSpec.UNSPECIFIED))
        val fh = front.measuredHeight
        for (i in 0 until childCount - 1) {
            val depth = behind - i
            getChildAt(i).measure(
                MeasureSpec.makeMeasureSpec((w - 2 * inset * depth).coerceAtLeast(0), MeasureSpec.EXACTLY),
                MeasureSpec.makeMeasureSpec(fh, MeasureSpec.EXACTLY),
            )
        }
        setMeasuredDimension(w, resolveSize(fh + step * behind, heightMeasureSpec))
    }

    override fun onLayout(changed: Boolean, l: Int, t: Int, r: Int, b: Int) {
        val front = getChildAt(childCount - 1) ?: return
        for (i in 0 until childCount - 1) {
            val depth = behind - i
            val c = getChildAt(i)
            val x = inset * depth
            val y = step * depth
            c.layout(x, y, x + c.measuredWidth, y + c.measuredHeight)
        }
        front.layout(0, 0, front.measuredWidth, front.measuredHeight)
    }

    override fun drawChild(canvas: Canvas, child: View, drawingTime: Long): Boolean {
        val idx = indexOfChild(child)
        if (idx < 0 || idx >= childCount - 1) return super.drawChild(canvas, child, drawingTime)
        val front = getChildAt(childCount - 1) as? SwipeCard
        val frontClip = front?.animatedClipHeight ?: -1f
        val dy = if (front != null && frontClip >= 0f) (frontClip - front.height) else 0f
        val above = getChildAt(idx + 1)
        val aboveH = (above as? SwipeCard)?.animatedClipHeight?.takeIf { it >= 0f } ?: above.height.toFloat()
        val aboveDy = if (above === front) 0f else dy
        clipRect.set(
            above.left + above.translationX,
            above.top + above.translationY + aboveDy,
            above.right + above.translationX,
            above.top + above.translationY + aboveDy + aboveH,
        )
        clipPath.reset()
        clipPath.addRoundRect(clipRect, cornerRadius, cornerRadius, android.graphics.Path.Direction.CW)
        val save = canvas.save()
        canvas.clipOutPath(clipPath)
        if (dy != 0f) canvas.translate(0f, dy)
        val res = super.drawChild(canvas, child, drawingTime)
        canvas.restoreToCount(save)
        return res
    }
}


/**
 * A notification card that can be swiped from anywhere on it: it watches
 * touches that start on its avatar, text or buttons too, and takes over
 * once the finger clearly moves sideways. Also supports zero-layout-per-frame
 * rounded height clipping during inline reply expansion and collapse.
 */
class SwipeCard(context: Context) : LinearLayout(context) {
    /** Gets every touch; returns true while it's a sideways swipe. The flag: the touch is the card's own (not a child's). */
    var swipe: ((MotionEvent, Boolean) -> Boolean)? = null
    /** When >= 0f, clips the glass background and children to this height with zero layout passes. */
    var animatedClipHeight: Float = -1f
        set(value) {
            if (kotlin.math.abs(field - value) < 0.25f) return
            field = value
            invalidate()
        }
    private val clipPath = android.graphics.Path()
    private val clipRect = RectF()
    private val cornerRadius = 20f * resources.displayMetrics.density

    override fun draw(canvas: Canvas) {
        val ch = animatedClipHeight
        if (ch < 0f || width <= 0 || height <= 0) {
            super.draw(canvas)
            return
        }
        val clippedH = ch.coerceIn(cornerRadius * 1.2f, height.toFloat() + 12f * resources.displayMetrics.density)
        val bg = background
        val oldBounds = bg?.bounds?.let { Rect(it) }
        clipRect.set(0f, 0f, width.toFloat(), clippedH)
        clipPath.reset()
        clipPath.addRoundRect(clipRect, cornerRadius, cornerRadius, android.graphics.Path.Direction.CW)
        val save = canvas.save()
        canvas.clipPath(clipPath)
        if (bg != null) {
            bg.setBounds(0, 0, width, clippedH.roundToInt())
            bg.draw(canvas)
            if (oldBounds != null) bg.bounds = oldBounds
        }
        dispatchDraw(canvas)
        canvas.restoreToCount(save)
    }

    override fun onInterceptTouchEvent(e: MotionEvent): Boolean {
        val h = swipe ?: return false
        return h(e, false)
    }

    @SuppressLint("ClickableViewAccessibility")
    override fun onTouchEvent(e: MotionEvent): Boolean {
        val h = swipe ?: return super.onTouchEvent(e)
        h(e, true)
        return true
    }
}

/**
 * The notification list. While a card is being swiped (or is flying off),
 * its left and right edges fade to nothing, so the card dissolves at the
 * sides instead of being sliced off by the island's edge.
 */
class EdgeFadeLayout(context: Context) : LinearLayout(context) {
    init {
        clipChildren = false
    }
    private val fade = Paint(Paint.ANTI_ALIAS_FLAG).apply { xfermode = android.graphics.PorterDuffXfermode(android.graphics.PorterDuff.Mode.DST_OUT) }
    private var shaderW = -1
    private var left: Shader? = null
    private var right: Shader? = null

    /** Only a card that's moving sideways gets the fade; the others are drawn as they are. */
    override fun drawChild(canvas: Canvas, child: View, drawingTime: Long): Boolean {
        if (child.translationX == 0f || width == 0) return super.drawChild(canvas, child, drawingTime)
        val fw = 40f * resources.displayMetrics.density
        if (shaderW != width) {
            shaderW = width
            left = LinearGradient(0f, 0f, fw, 0f, Color.BLACK, Color.TRANSPARENT, Shader.TileMode.CLAMP)
            right = LinearGradient(width - fw, 0f, width.toFloat(), 0f, Color.TRANSPARENT, Color.BLACK, Shader.TileMode.CLAMP)
        }
        val pad = 12f * resources.displayMetrics.density
        val t = child.top - pad
        val b = child.bottom + pad
        val save = canvas.saveLayer(0f, t, width.toFloat(), b, null)
        val r = super.drawChild(canvas, child, drawingTime)
        fade.shader = left
        canvas.drawRect(0f, t, fw, b, fade)
        fade.shader = right
        canvas.drawRect(width - fw, t, width.toFloat(), b, fade)
        canvas.restoreToCount(save)
        return r
    }
}


/** A tiny on/off switch for event capsules: the knob flips across with a springy overshoot. */
class MiniSwitch(context: Context) : View(context) {
    var color = Color.WHITE
    private var pos = 0f
    private var anim: android.animation.ValueAnimator? = null
    private val p = Paint(Paint.ANTI_ALIAS_FLAG)
    private val r = RectF()
    private val density = resources.displayMetrics.density

    fun setOn(on: Boolean, animate: Boolean) {
        anim?.cancel()
        val to = if (on) 1f else 0f
        if (!animate) {
            pos = to
            invalidate()
            return
        }
        anim = android.animation.ValueAnimator.ofFloat(pos, to).apply {
            duration = 460L
            interpolator = android.view.animation.OvershootInterpolator(2.6f)
            addUpdateListener {
                pos = it.animatedValue as Float
                invalidate()
            }
            start()
        }
        performHapticFeedback(android.view.HapticFeedbackConstants.CLOCK_TICK)
    }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        setMeasuredDimension((27 * density).toInt(), (16 * density).toInt())
    }

    override fun onDraw(c: Canvas) {
        val h = height.toFloat()
        val w = width.toFloat()
        val f = pos.coerceIn(0f, 1f)
        // Track: outlined when off, filling with the colour as it turns on.
        r.set(density, density, w - density, h - density)
        p.style = Paint.Style.FILL
        p.color = Color.argb((255 * f).toInt(), Color.red(color), Color.green(color), Color.blue(color))
        c.drawRoundRect(r, h / 2f, h / 2f, p)
        p.style = Paint.Style.STROKE
        p.strokeWidth = density * 1.2f
        p.color = Color.argb((110 * (1f - f)).toInt(), 255, 255, 255)
        c.drawRoundRect(r, h / 2f, h / 2f, p)
        // Knob: stretches a little as it travels, like liquid.
        val kr = h / 2f - density * 3f
        val cx = h / 2f + (w - h) * pos
        val stretch = (1f - kotlin.math.abs(f - 0.5f) * 2f) * density * 3f
        p.style = Paint.Style.FILL
        p.color = Color.WHITE
        r.set(cx - kr - stretch, h / 2f - kr, cx + kr + stretch, h / 2f + kr)
        c.drawRoundRect(r, kr, kr, p)
    }
}

/** Wi-Fi arcs that light up one after another as [level] goes 0 to 1. */
class SignalArcs(context: Context) : View(context) {
    var color = Color.WHITE
    var level = 0f
        set(v) {
            field = v
            invalidate()
        }
    private val p = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
    }
    private val r = RectF()

    override fun onDraw(c: Canvas) {
        val d = resources.displayMetrics.density
        val cx = width / 2f
        val cy = height - d * 2f
        p.strokeWidth = d * 1.8f
        // The dot, then three arcs.
        for (i in 0..3) {
            val on = ((level * 4f) - i).coerceIn(0f, 1f)
            val a = (60 + 195 * on).toInt()
            p.color = Color.argb(a, Color.red(color), Color.green(color), Color.blue(color))
            if (i == 0) {
                p.style = Paint.Style.FILL
                c.drawCircle(cx, cy, d * 1.4f, p)
                p.style = Paint.Style.STROKE
                continue
            }
            val rad = d * (3.5f * i + 1f)
            r.set(cx - rad, cy - rad, cx + rad, cy + rad)
            c.drawArc(r, 225f, 90f, false, p)
        }
    }
}
