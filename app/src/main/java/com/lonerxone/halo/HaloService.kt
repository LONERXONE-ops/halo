package com.lonerxone.halo

import android.accessibilityservice.AccessibilityService
import android.annotation.SuppressLint
import android.app.ActivityOptions
import android.app.KeyguardManager
import android.app.NotificationManager
import android.bluetooth.BluetoothClass
import android.bluetooth.BluetoothDevice
import android.hardware.camera2.CameraManager
import android.media.AudioManager
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.res.Configuration
import android.graphics.PixelFormat
import android.graphics.Rect
import android.hardware.display.DisplayManager
import android.os.BatteryManager
import android.os.Build
import android.view.Display
import android.view.Gravity
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.View
import android.view.WindowInsets
import android.view.WindowManager
import android.view.accessibility.AccessibilityEvent
import kotlin.math.max

/**
 * Hosts the island as trusted accessibility overlays, so it can sit on top of
 * the status bar right over the camera. It never reads screen content.
 *
 * Two windows:
 * - the DRAW window: fixed size, never resized, never touchable. Resizing an
 *   overlay makes Android stretch the old frame for a moment, which was the
 *   flicker in earlier builds.
 * - the TOUCH window: invisible, follows the island's shape, and forwards
 *   every touch to the draw window. Moving it costs nothing visually.
 */
class HaloService : AccessibilityService(), IslandView.Host {

    private var wm: WindowManager? = null
    private var island: IslandView? = null
    private var drawLp: WindowManager.LayoutParams? = null
    private var touch: TouchProxy? = null
    private var touchLp: WindowManager.LayoutParams? = null
    private var touchAttached = false
    private var inputFocused = false
    private val siphonIo = java.util.concurrent.Executors.newSingleThreadExecutor()
    private val siphonSyncIo = java.util.concurrent.Executors.newSingleThreadExecutor()
    @Volatile
    private var siphonSyncRunning = false
    private val siphonSyncTick = Runnable { runSiphonSyncOnce() }

    /** Pulls live active downloads directly from SIPHON's bridge so Halo's meter never lags behind. */
    fun nudgeSiphonSync() {
        main.removeCallbacks(siphonSyncTick)
        runSiphonSyncOnce()
    }

    private fun runSiphonSyncOnce() {
        if (!Prefs.get(this).getBoolean(Prefs.TRANSFERS, true)) return
        if (!SiphonLink.isInstalled(this)) return
        if (siphonSyncRunning) return
        siphonSyncRunning = true
        siphonSyncIo.execute {
            try {
                val items = SiphonLink.activeDownloads(this)
                if (items != null) {
                    val icon = if (items.isNotEmpty()) SiphonLink.appIcon(this) else null
                    val openPi = if (items.isNotEmpty()) SiphonLink.launchPendingIntent(this) else null
                    val hasRunning = items.any { !it.done }
                    main.post {
                        IslandStore.syncSiphonTransfers(items, icon, openPi)
                        main.removeCallbacks(siphonSyncTick)
                        if (hasRunning || IslandStore.transfers.any { it.packageName == SiphonLink.PACKAGE && !it.done }) {
                            main.postDelayed(siphonSyncTick, 350L)
                        }
                    }
                }
            } finally {
                siphonSyncRunning = false
            }
        }
    }

    private var locked = false
    private var landscape = false
    private var fullscreen = false
    private var lastRotation = -1

    private val displayListener = object : DisplayManager.DisplayListener {
        override fun onDisplayAdded(displayId: Int) = Unit
        override fun onDisplayRemoved(displayId: Int) = Unit
        override fun onDisplayChanged(displayId: Int) {
            if (displayId != Display.DEFAULT_DISPLAY) return
            val rot = currentRotation()
            if (rot == lastRotation) return
            lastRotation = rot
            main.post { updateOrientationLayout() }
        }
    }

    private fun currentRotation(): Int = try {
        getSystemService(DisplayManager::class.java)?.getDisplay(Display.DEFAULT_DISPLAY)?.rotation ?: -1
    } catch (_: Throwable) {
        -1
    }

    private fun updateOrientationLayout() {
        val v = island ?: return
        val g = geometry()
        landscape = g.isLandscape
        if (v.geometry == g) return
        v.geometry = g
        drawLp?.let { p ->
            p.width = g.screenW
            p.height = drawHeight(g)
            try {
                wm?.updateViewLayout(v, p)
            } catch (_: Exception) {
            }
        }
        v.rebuild()
        push()
    }

    private val storeListener: () -> Unit = { push() }

    private val receiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            when (intent.action) {
                Intent.ACTION_POWER_CONNECTED -> onCharging()
                Intent.ACTION_SCREEN_OFF -> {
                    island?.setScreenActive(false)
                    setLocked(true)
                }
                Intent.ACTION_SCREEN_ON -> {
                    island?.setScreenActive(true)
                    UpdateWatch.maybeCheck(this@HaloService)
                    ensureListener()
                    watchCalls()
                    nudgeSiphonSync()
                    // Screen wakes on the lock screen: the padlock drops in and clicks shut.
                    if (locked) island?.replayLock()
                }
                ACTION_SIPHON_SYNC -> {
                    nudgeSiphonSync()
                    return
                }
                Intent.ACTION_BATTERY_CHANGED -> {
                    onBattery(intent)
                    return
                }
                AudioManager.RINGER_MODE_CHANGED_ACTION -> {
                    if (!isInitialStickyBroadcast) onRinger(intent)
                    return
                }
                BluetoothDevice.ACTION_ACL_CONNECTED, BluetoothDevice.ACTION_ACL_DISCONNECTED -> {
                    onBluetooth(intent, intent.action == BluetoothDevice.ACTION_ACL_CONNECTED)
                    return
                }
                android.bluetooth.BluetoothAdapter.ACTION_STATE_CHANGED -> {
                    val st = intent.getIntExtra(android.bluetooth.BluetoothAdapter.EXTRA_STATE, -1)
                    if (st == android.bluetooth.BluetoothAdapter.STATE_ON || st == android.bluetooth.BluetoothAdapter.STATE_OFF) {
                        val on = st == android.bluetooth.BluetoothAdapter.STATE_ON
                        if (ev(Prefs.EV_BT)) Moments.toggle("Bluetooth", on, Colors.BLUE, R.drawable.ic_bluetooth, if (on) HaloEventType.BLUETOOTH_ON else HaloEventType.BLUETOOTH_OFF)
                    }
                    return
                }
                ACTION_HOTSPOT -> {
                    // 13 = on, 11 = off (the in-between states are ignored).
                    val st = intent.getIntExtra("wifi_state", -1)
                    if ((st == 13 || st == 11) && st != lastHotspot) {
                        val first = lastHotspot == -1
                        lastHotspot = st
                        val on = st == 13
                        if (!first && ev(Prefs.EV_HOTSPOT)) Moments.toggle("Hotspot", on, Colors.GREEN, R.drawable.ic_hotspot, if (on) HaloEventType.HOTSPOT_ON else HaloEventType.HOTSPOT_OFF)
                    }
                    return
                }
                NotificationManager.ACTION_INTERRUPTION_FILTER_CHANGED -> {
                    onDnd()
                    return
                }
                Intent.ACTION_AIRPLANE_MODE_CHANGED -> {
                    if (connectivityOn() && ev(Prefs.EV_AIRPLANE)) {
                        val on = intent.getBooleanExtra("state", false)
                        Moments.toggle("Airplane mode", on, Colors.ORANGE, R.drawable.ic_airplane, if (on) HaloEventType.AIRPLANE_ON else HaloEventType.AIRPLANE_OFF)
                    }
                    return
                }
                PowerManager.ACTION_POWER_SAVE_MODE_CHANGED -> {
                    // Battery saver: slower clock updates (the look stays the same).
                    island?.let {
                        applyPrefs(it)
                        it.rebuild()
                    }
                    if (connectivityOn() && ev(Prefs.EV_SAVER)) {
                        val on = getSystemService(PowerManager::class.java)?.isPowerSaveMode == true
                        Moments.toggle("Power saving", on, Colors.YELLOW, R.drawable.ic_leaf, if (on) HaloEventType.POWER_SAVER_ON else HaloEventType.POWER_SAVER_OFF)
                    }
                    return
                }
                ACTION_BT_BATTERY -> {
                    onBudsBattery(intent)
                    return
                }
                else -> setLocked(keyguard().isKeyguardLocked)
            }
            push()
        }
    }

    /** Listens to the phone line so the island knows the moment a call is answered or ends. */
    private var callWatch: Any? = null

    private fun watchCalls() {
        if (callWatch != null) return
        if (checkSelfPermission(android.Manifest.permission.READ_PHONE_STATE) != android.content.pm.PackageManager.PERMISSION_GRANTED) return
        val tm = getSystemService(android.telephony.TelephonyManager::class.java) ?: return
        try {
            if (android.os.Build.VERSION.SDK_INT >= 31) {
                val cb = object : android.telephony.TelephonyCallback(), android.telephony.TelephonyCallback.CallStateListener {
                    override fun onCallStateChanged(state: Int) {
                        main.post { IslandStore.setPhoneState(state) }
                    }
                }
                tm.registerTelephonyCallback(mainExecutor, cb)
                callWatch = cb
            } else {
                @Suppress("DEPRECATION")
                val l = object : android.telephony.PhoneStateListener() {
                    @Deprecated("Deprecated in Java")
                    override fun onCallStateChanged(state: Int, phoneNumber: String?) {
                        IslandStore.setPhoneState(state)
                    }
                }
                @Suppress("DEPRECATION")
                tm.listen(l, android.telephony.PhoneStateListener.LISTEN_CALL_STATE)
                callWatch = l
            }
        } catch (_: Exception) {
        }
    }

    private fun unwatchCalls() {
        val tm = getSystemService(android.telephony.TelephonyManager::class.java) ?: return
        try {
            val w = callWatch
            if (android.os.Build.VERSION.SDK_INT >= 31 && w is android.telephony.TelephonyCallback) tm.unregisterTelephonyCallback(w)
            @Suppress("DEPRECATION")
            if (w is android.telephony.PhoneStateListener) tm.listen(w, android.telephony.PhoneStateListener.LISTEN_NONE)
        } catch (_: Exception) {
        }
        callWatch = null
    }

    override fun onServiceConnected() {
        super.onServiceConnected()
        instance = this
        watchCalls()
        wm = getSystemService(WINDOW_SERVICE) as WindowManager
        landscape = resources.configuration.orientation == Configuration.ORIENTATION_LANDSCAPE
        locked = keyguard().isKeyguardLocked
        listenToLockScreen(locked)
        applyShots()
        attach()
        IslandStore.addListener(storeListener)
        HaloNotificationListener.onPanelPosted = { sbn ->
            main.post { island?.onNotificationUpdated(sbn.key) }
        }
        val filter = IntentFilter().apply {
            addAction(Intent.ACTION_POWER_CONNECTED)
            addAction(Intent.ACTION_SCREEN_OFF)
            addAction(Intent.ACTION_SCREEN_ON)
            addAction(Intent.ACTION_USER_PRESENT)
            addAction(Intent.ACTION_BATTERY_CHANGED)
            addAction(AudioManager.RINGER_MODE_CHANGED_ACTION)
            addAction(BluetoothDevice.ACTION_ACL_CONNECTED)
            addAction(BluetoothDevice.ACTION_ACL_DISCONNECTED)
            addAction(android.bluetooth.BluetoothAdapter.ACTION_STATE_CHANGED)
            addAction(ACTION_HOTSPOT)
            addAction(NotificationManager.ACTION_INTERRUPTION_FILTER_CHANGED)
            addAction(Intent.ACTION_AIRPLANE_MODE_CHANGED)
            addAction(PowerManager.ACTION_POWER_SAVE_MODE_CHANGED)
            addAction(ACTION_BT_BATTERY)
            addAction(ACTION_SIPHON_SYNC)
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            registerReceiver(receiver, filter, Context.RECEIVER_EXPORTED)
        } else {
            registerReceiver(receiver, filter)
        }
        watchTorch()
        watchWifi()
        lastRotation = currentRotation()
        try {
            getSystemService(DisplayManager::class.java)?.registerDisplayListener(displayListener, main)
        } catch (_: Exception) {
        }
        PopupControl.sync(this)
        main.postDelayed(listenerWatch, 60_000L)
        // Commands from Halo Launcher (signature-protected).
        val link = IntentFilter(LauncherLink.ACTION_COMMAND)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            registerReceiver(linkReceiver, link, LauncherLink.PERMISSION, null, Context.RECEIVER_EXPORTED)
        } else {
            registerReceiver(linkReceiver, link, LauncherLink.PERMISSION, null)
        }
        LauncherLink.schedule(this)
        nudgeSiphonSync()
    }

    private val linkReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            LauncherLink.handle(this@HaloService, intent.getStringExtra("cmd"), intent.getStringExtra("arg"))
        }
    }

    /** What Halo Launcher asked for: media keys, the notification center, lock, switches. */
    fun launcherCommand(cmd: String, arg: String?) {
        val m = IslandStore.music
        val tc = m?.controller?.transportControls
        when (cmd) {
            "play_pause" -> if (tc != null) {
                if (m?.playing == true) tc.pause() else tc.play()
            } else {
                mediaKey(android.view.KeyEvent.KEYCODE_MEDIA_PLAY)
            }
            "next" -> if (tc != null) tc.skipToNext() else mediaKey(android.view.KeyEvent.KEYCODE_MEDIA_NEXT)
            "prev" -> if (tc != null) tc.skipToPrevious() else mediaKey(android.view.KeyEvent.KEYCODE_MEDIA_PREVIOUS)
            "open_music" -> if (m != null) openMusicApp(m) else mediaKey(android.view.KeyEvent.KEYCODE_MEDIA_PLAY)
            "open_panel" -> island?.openPanel()
            "open_notif" -> if (arg != null) openDetail(arg)
            "lock" -> performGlobalAction(GLOBAL_ACTION_LOCK_SCREEN)
            "quick" -> if (arg != null) quickAction(arg)
            "seek" -> arg?.toLongOrNull()?.let { ms -> seekMusic(ms) }
            "music_home" -> {
                val on = arg == "1"
                if (on != launcherShowsMusic) {
                    launcherShowsMusic = on
                    push()
                }
            }
            "queue_play" -> arg?.toLongOrNull()?.let { tc?.skipToQueueItem(it) }
            // Halo Launcher's lock screen switched on or off in its settings.
            "dismiss_notif" -> if (arg != null) dismissNotification(arg)
            // The lock screen asks to unlock and then open a notification.
            "torch" -> try {
                val cm = getSystemService(android.hardware.camera2.CameraManager::class.java)
                val id = cm?.cameraIdList?.firstOrNull { cm.getCameraCharacteristics(it).get(android.hardware.camera2.CameraCharacteristics.FLASH_INFO_AVAILABLE) == true }
                if (id != null) cm.setTorchMode(id, arg == "1")
            } catch (_: Exception) {
            }
        }
        main.postDelayed({ LauncherLink.sendNow(this) }, 400L)
    }

    // ----- Lock screen -----

    /** Until when the "unlocked" moment shows (the padlock springing open). */
    private var unlockUntil = 0L

    private fun setLocked(now: Boolean) {
        val was = locked
        locked = now
        if (was != now) {
            listenToLockScreen(now)
            lastLockText = ""
        }
        if (was && !now) {
            // Just unlocked: show the padlock opening, then settle back.
            unlockUntil = android.os.SystemClock.uptimeMillis() + 1500L
            main.postDelayed({ push() }, 1550L)
        }
    }

    // ----- Calls -----

    override fun toggleMute(): Boolean {
        val am = getSystemService(AUDIO_SERVICE) as AudioManager
        return try {
            am.isMicrophoneMute = !am.isMicrophoneMute
            am.isMicrophoneMute
        } catch (_: Exception) {
            false
        }
    }

    override fun isMuted(): Boolean = try {
        (getSystemService(AUDIO_SERVICE) as AudioManager).isMicrophoneMute
    } catch (_: Exception) {
        false
    }

    /** The dialer's own Answer button; if it has none, Android's call service answers. */
    @Suppress("DEPRECATION", "MissingPermission")
    @android.annotation.SuppressLint("MissingPermission") // wrapped in try/catch: SecurityException is handled
    override fun answerCall(intent: PendingIntent?) {
        if (intent != null && Launch.send(this, intent)) return
        try {
            getSystemService(android.telecom.TelecomManager::class.java)?.acceptRingingCall()
        } catch (_: Exception) {
        }
    }

    @Suppress("DEPRECATION", "MissingPermission")
    // ----- Screen recording -----

    override fun recPause() {
        val r = IslandStore.rec ?: return
        if (r.saving) return
        if (r.own) {
            ScreenRecorder.pauseOrResume(this)
        } else {
            send(if (r.paused) r.resumeIntent else r.pauseIntent)
        }
    }

    override fun recStop() {
        val r = IslandStore.rec ?: return
        if (r.saving) return
        if (r.own) {
            ScreenRecorder.stop(this)
        } else if (r.stopIntent != null) {
            send(r.stopIntent)
        } else {
            send(r.contentIntent)
        }
    }

    /** Record button: starts Halo's recorder, or stops the one running. */
    private fun recordTap() {
        val r = IslandStore.rec
        if (r != null) {
            recStop()
            return
        }
        // The panel has just closed; let it get out of the way first.
        main.postDelayed({ RecordActivity.launch(this) }, 250L)
    }

    @android.annotation.SuppressLint("MissingPermission") // wrapped in try/catch: SecurityException is handled
    override fun endCall(intent: PendingIntent?) {
        if (intent != null && Launch.send(this, intent)) return
        try {
            getSystemService(android.telecom.TelecomManager::class.java)?.endCall()
        } catch (_: Exception) {
        }
    }

    /** The launcher's music card is on screen (so the island hides its music). */
    private var launcherShowsMusic = false

    /** Seek, with whichever controller can: Halo's own, else the active session of that app. */
    private fun seekMusic(ms: Long) {
        val m = IslandStore.music ?: return
        try {
            m.controller?.transportControls?.seekTo(ms)
            return
        } catch (_: Exception) {
        }
        try {
            val msm = getSystemService(android.media.session.MediaSessionManager::class.java)
            val comp = android.content.ComponentName(this, HaloNotificationListener::class.java)
            msm.getActiveSessions(comp).firstOrNull { it.packageName == m.packageName }?.transportControls?.seekTo(ms)
        } catch (_: Exception) {
        }
    }

    /** No player in focus: wake the last one with a media key, like a headset button. */
    private fun mediaKey(code: Int) {
        try {
            val am = getSystemService(AUDIO_SERVICE) as AudioManager
            am.dispatchMediaKeyEvent(android.view.KeyEvent(android.view.KeyEvent.ACTION_DOWN, code))
            am.dispatchMediaKeyEvent(android.view.KeyEvent(android.view.KeyEvent.ACTION_UP, code))
        } catch (_: Exception) {
        }
    }

    /** Words the lock screen shows when the PIN, pattern, password or fingerprint was wrong. */
    private val wrongWords = Regex(
        "wrong|incorrect|not recogni[sz]ed|no match|doesn.t match|didn.t match|not match|try again|invalid|couldn.t recogni|unrecogni|attempts? (left|remaining)",
        RegexOption.IGNORE_CASE,
    )
    private var lastShake = 0L
    private var lastLockText = ""

    /**
     * While locked only: also listen to what the lock screen says (its
     * message line), so a wrong PIN or fingerprint can shake the island.
     * Switched off the moment you unlock, so apps are never read.
     */
    private fun listenToLockScreen(on: Boolean) {
        val info = serviceInfo ?: return
        val extra = AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED or AccessibilityEvent.TYPE_ANNOUNCEMENT
        val want = if (on && Prefs.get(this).getBoolean(Prefs.LOCK_SHAKE, true)) info.eventTypes or extra else info.eventTypes and extra.inv()
        if (want == info.eventTypes) return
        info.eventTypes = want
        try {
            serviceInfo = info
        } catch (_: Exception) {
        }
    }

    /**
     * "Show in screenshots" off: listen to the volume keys (Android sends
     * them on unchanged; Halo only looks). Volume down is half of the
     * screenshot buttons, so while it's held the island fades out of the
     * picture, and comes back a moment after.
     */
    private fun applyShots() {
        val info = serviceInfo ?: return
        val f = android.accessibilityservice.AccessibilityServiceInfo.FLAG_REQUEST_FILTER_KEY_EVENTS
        val want = if (!Prefs.get(this).getBoolean(Prefs.IN_SHOTS, true)) info.flags or f else info.flags and f.inv()
        if (want == info.flags) return
        info.flags = want
        try {
            serviceInfo = info
        } catch (_: Exception) {
        }
    }

    private val showAgain = Runnable { island?.animate()?.alpha(1f)?.setDuration(220L)?.start() }

    override fun onKeyEvent(event: KeyEvent?): Boolean {
        if (event?.keyCode == KeyEvent.KEYCODE_VOLUME_DOWN && !Prefs.get(this).getBoolean(Prefs.IN_SHOTS, true)) {
            val v = island
            if (v != null) {
                if (event.action == KeyEvent.ACTION_DOWN) {
                    main.removeCallbacks(showAgain)
                    v.animate().cancel()
                    v.alpha = 0f
                } else if (event.action == KeyEvent.ACTION_UP) {
                    // The screenshot is taken a beat after the buttons: stay out of it a little longer.
                    main.postDelayed(showAgain, 900L)
                }
            }
        }
        return false
    }

    private fun lockScreenSaid(event: AccessibilityEvent) {
        if (!locked) return
        val pkg = event.packageName?.toString() ?: return
        if (pkg != "com.android.systemui" && !pkg.contains("keyguard", true)) return
        val said = buildString {
            event.text?.forEach { append(it).append(' ') }
            if (isEmpty() && event.eventType == AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED &&
                (event.contentChangeTypes and AccessibilityEvent.CONTENT_CHANGE_TYPE_TEXT) != 0
            ) {
                try {
                    event.source?.let { n ->
                        append(n.text ?: "")
                        @Suppress("DEPRECATION") n.recycle()
                    }
                } catch (_: Exception) {
                }
            }
        }.trim()
        if (said.isEmpty()) return
        val now = android.os.SystemClock.uptimeMillis()
        // The same message staying up isn't a new failure; a new attempt changes it or comes a moment later.
        if (said == lastLockText && now - lastShake < 1_500L) return
        lastLockText = said
        if (!wrongWords.containsMatchIn(said) || now - lastShake < 600L) return
        lastShake = now
        island?.shake()
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        if (event != null && (event.eventType == AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED || event.eventType == AccessibilityEvent.TYPE_ANNOUNCEMENT)) {
            lockScreenSaid(event)
            if (event.eventType == AccessibilityEvent.TYPE_ANNOUNCEMENT || !locked) return
        }
        // Window changes are a cheap moment to re-check the lock screen state.
        val now = try {
            keyguard().isKeyguardLocked
        } catch (_: Exception) {
            locked
        }
        var changed = false
        if (now != locked) {
            setLocked(now)
            changed = true
        }
        if (changed) push()
    }


    override fun onInterrupt() {}

    override fun onUnbind(intent: Intent?): Boolean {
        teardown()
        return super.onUnbind(intent)
    }

    override fun onDestroy() {
        unwatchCalls()
        teardown()
        super.onDestroy()
    }

    private fun teardown() {
        // Never leave the phone without pop-ups when the island isn't there to show them.
        PopupControl.release(this)
        main.removeCallbacks(settle)
        main.removeCallbacks(siphonSyncTick)
        try {
            getSystemService(DisplayManager::class.java)?.unregisterDisplayListener(displayListener)
        } catch (_: Exception) {
        }
        IslandStore.removeListener(storeListener)
        HaloNotificationListener.onPanelPosted = null
        try {
            unregisterReceiver(receiver)
        } catch (_: Exception) {
        }
        try {
            getSystemService(CameraManager::class.java)?.unregisterTorchCallback(torchCallback)
        } catch (_: Exception) {
        }
        try {
            getSystemService(ConnectivityManager::class.java)?.unregisterNetworkCallback(wifiCallback)
        } catch (_: Exception) {
        }
        removeTouch()
        island?.let { v ->
            try {
                wm?.removeView(v)
            } catch (_: Exception) {
            }
        }
        island = null
        drawLp = null
        touch = null
        touchLp = null
        try {
            unregisterReceiver(linkReceiver)
        } catch (_: Exception) {
        }
        Beat.stop()
        try {
            siphonIo.shutdownNow()
        } catch (_: Exception) {
        }
        if (instance === this) instance = null
        Debug.island = "not running"
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        landscape = newConfig.orientation == Configuration.ORIENTATION_LANDSCAPE
        lastRotation = currentRotation()
        val v = island ?: return
        val g = geometry()
        v.geometry = g
        drawLp?.let { p ->
            p.width = g.screenW
            p.height = drawHeight(g)
            try {
                wm?.updateViewLayout(v, p)
            } catch (_: Exception) {
            }
        }
        v.rebuild()
        push()
        // Re-check once after Android finishes updating display cutouts & insets on rotation.
        main.postDelayed({ updateOrientationLayout() }, 180L)
    }

    // ---------------------------------------------------------------------
    // Windows
    // ---------------------------------------------------------------------

    private fun keyguard() = getSystemService(KEYGUARD_SERVICE) as KeyguardManager

    private fun baseParams(w: Int, h: Int, flags: Int) = WindowManager.LayoutParams(
        w, h,
        WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
        flags,
        PixelFormat.TRANSLUCENT,
    ).apply {
        gravity = Gravity.TOP or Gravity.START
        layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS
        fitInsetsTypes = 0
        x = 0
        y = 0
    }

    private fun drawHeight(g: IslandView.Geometry): Int = if (g.isLandscape) {
        (g.screenH * 0.94f).toInt().coerceAtLeast(g.screenH - (16 * resources.displayMetrics.density).toInt())
    } else {
        (g.screenH * 0.6f + g.statusBarH + 64 * resources.displayMetrics.density).toInt()
    }

    private fun attach() {
        val w = wm ?: return
        val v = IslandView(this, this)
        v.geometry = geometry()
        applyPrefs(v)

        val params = baseParams(
            v.geometry.screenW,
            drawHeight(v.geometry),
            DRAW_FLAGS,
        ).apply { title = "Halo" }

        v.setOnApplyWindowInsetsListener { _, insets ->
            // Only call it fullscreen when the status bar exists for this window
            // but is currently collapsed.
            val max = insets.getInsetsIgnoringVisibility(WindowInsets.Type.statusBars()).top
            val now = insets.getInsets(WindowInsets.Type.statusBars()).top
            val fs = max > 0 && now == 0
            if (fs != fullscreen) {
                fullscreen = fs
                v.post { push() }
            }
            // Keep landscape safe insets (cutouts & nav bars) in sync as insets settle on rotation.
            val cutIn = insets.displayCutout
            val navIn = insets.getInsetsIgnoringVisibility(WindowInsets.Type.navigationBars())
            val sL = maxOf(cutIn?.safeInsetLeft ?: 0, navIn.left)
            val sT = cutIn?.safeInsetTop ?: 0
            val sR = maxOf(cutIn?.safeInsetRight ?: 0, navIn.right)
            val sB = maxOf(cutIn?.safeInsetBottom ?: 0, navIn.bottom)
            if (v.geometry.isLandscape && (v.geometry.safeLeft != sL || v.geometry.safeTop != sT || v.geometry.safeRight != sR || v.geometry.safeBottom != sB)) {
                v.post { updateOrientationLayout() }
            }
            val imeBottom = insets.getInsets(WindowInsets.Type.ime()).bottom
            v.onImeInsetChanged(imeBottom)
            insets
        }
        try {
            w.addView(v, params)
        } catch (_: Exception) {
            return
        }
        island = v
        drawLp = params

        touch = TouchProxy(this)
        touchLp = baseParams(1, 1, TOUCH_FLAGS).apply { title = "Halo touch" }
        v.post {
            // Now the window has insets: if the display didn't report a camera, try again.
            if (v.geometry.notch == null) {
                v.geometry = geometry()
                v.rebuild()
            }
            push()
        }
    }

    private fun removeTouch() {
        val t = touch ?: return
        if (touchAttached) {
            try {
                wm?.removeView(t)
            } catch (_: Exception) {
            }
        }
        touchAttached = false
    }

    /** Forwards touches from the small touch window into the big draw window. */
    @SuppressLint("ViewConstructor", "ClickableViewAccessibility")
    private inner class TouchProxy(ctx: Context) : View(ctx) {
        override fun onTouchEvent(event: MotionEvent): Boolean {
            val target = island ?: return false
            if (event.actionMasked == MotionEvent.ACTION_OUTSIDE) {
                // A touch somewhere else on the screen (it still reaches that app): retract.
                target.onOutsideTouch()
                return false
            }
            val p = touchLp ?: return false
            val ev = MotionEvent.obtain(event)
            ev.offsetLocation(p.x.toFloat(), p.y.toFloat())
            target.dispatchTouchEvent(ev)
            ev.recycle()
            return true
        }
    }

    // ---------------------------------------------------------------------
    // State
    // ---------------------------------------------------------------------

    private fun applyPrefs(v: IslandView) {
        val p = Prefs.get(this)
        v.idleEnabled = p.getBoolean(Prefs.IDLE, true)
        v.hapticsEnabled = p.getBoolean(Prefs.HAPTICS, true)
        // The old overall "Size" setting is folded into the pill's own height and width (once).
        if (p.contains(Prefs.SCALE)) {
            val old = p.getInt(Prefs.SCALE, 100)
            val e = p.edit().remove(Prefs.SCALE)
            if (old != 100 && !p.contains(Prefs.CAP_H)) e.putInt(Prefs.CAP_H, old.coerceIn(80, 125))
            if (old != 100 && !p.contains(Prefs.CAP_W)) e.putInt(Prefs.CAP_W, old.coerceIn(55, 125))
            e.apply()
        }
        v.sizeScale = 1f
        v.capH = p.getInt(Prefs.CAP_H, 100).coerceIn(80, 125) / 100f
        v.motionSpeed = HaloTheme.speed(p.getInt(Prefs.MOTION_SPEED, 1))
        v.motionBounce = HaloTheme.bounce(p.getInt(Prefs.MOTION_BOUNCE, 1))
        v.capW = p.getInt(Prefs.CAP_W, 100).coerceIn(55, 125) / 100f
        v.cardW = p.getInt(Prefs.CARD_W, 100).coerceIn(80, 100) / 100f
        val d = resources.displayMetrics.density
        v.offsetX = p.getInt(Prefs.OFFSET_X, 0) * d
        v.offsetY = p.getInt(Prefs.OFFSET_Y, 0) * d
        v.glassStrength = p.getInt(Prefs.GLASS, 0) / 100f
        v.artBackdrop = p.getBoolean(Prefs.ART_BACKDROP, true)
        v.picDim = p.getInt(Prefs.PIC_DIM, 45).coerceIn(0, 90) / 100f
        val ib = loadBackdrop(p, Prefs.ISLAND_PIC)
        val pb = loadBackdrop(p, Prefs.PANEL_PIC)
        v.setBackdrops(ib, pb)
        // Only Halo's own switch turns the effects off. Battery saver just slows
        // the clock updates; the bars and the cover backdrop stay.
        v.lowPower = p.getBoolean(Prefs.LOW_POWER, false)
        v.pauseLiveWallpaperOnRecord = p.getBoolean(Prefs.REC_PAUSE_LIVE_WP, false)
        v.saver = getSystemService(PowerManager::class.java)?.isPowerSaveMode == true
    }

    private val backdropCache = HashMap<String, LoadedBackdrop>()

    /** Decodes a saved photo, animated GIF, or live video once per change (the pref holds a timestamp). */
    private fun loadBackdrop(p: android.content.SharedPreferences, key: String): LoadedBackdrop? {
        val stamp = p.getLong(key, 0L)
        if (stamp == 0L) {
            backdropCache.remove(key)?.animatedDrawable?.stop()
            return null
        }
        backdropCache[key]?.let { if (it.stamp == stamp) return it }
        backdropCache.remove(key)?.animatedDrawable?.stop()
        return LiveMedia.loadBackdrop(this, p, key)?.also { loaded ->
            backdropCache[key] = loaded
            if (loaded.kind == MediaKind.VIDEO && loaded.videoFile != null) {
                LiveMedia.migrateSavedWallpaperToVideoOnlyAsync(this, key) {
                    reloadPrefs()
                }
            }
        }
    }

    /** Called by the settings screen after a full preference change. */
    fun reloadPrefs() {
        applyShots()
        listenToLockScreen(locked)
        val v = island ?: return
        applyPrefs(v)
        v.geometry = geometry()
        v.rebuild()
        push()
    }

    /** Ultra-fast live path for sliders and visual toggles (zero Accessibility IPC or redundant push). */
    fun reloadVisualPrefs(rebuildContent: Boolean) {
        val v = island ?: return
        applyPrefs(v)
        v.applyVisualTuning(rebuildContent)
    }

    /** One line for the test button, so problems are visible without a PC. */
    fun diagnostics(): String {
        val v = island
        val attached = v?.isAttachedToWindow == true
        val n = v?.geometry?.notch
        val notch = if (n == null) "none ($cameraHow)" else "${n.width()}x${n.height()} at ${n.centerX()},${n.centerY()}"
        return "overlay: ${if (attached) "on" else "OFF"}, notch: $notch, fullscreen: $fullscreen, locked: $locked"
    }

    private fun push() {
        val v = island ?: return
        val p = Prefs.get(this)
        val note = IslandStore.notif
        val pop = IslandStore.pop

        // Live activities, most important first. The first takes the pill; the
        // second sits in the round bubble beside it (like the iPhone split).
        val live0 = buildList<IslandView.Content> {
            IslandStore.call?.takeIf { p.getBoolean(Prefs.CALLS, true) }?.let { add(IslandView.Content.Call(it)) }
            IslandStore.alarm?.takeIf { p.getBoolean(Prefs.ALARMS, true) }?.let { add(IslandView.Content.Alarm(it)) }
            // A code you're waiting for comes first after calls and alarms.
            IslandStore.otp?.takeIf { p.getBoolean(Prefs.OTP, true) }?.let { add(IslandView.Content.Otp(it)) }
            // Halo's own recording always shows (it's how you stop it); another app's follows the setting.
            IslandStore.rec?.takeIf { it.own || p.getBoolean(Prefs.RECORDING, true) }?.let { add(IslandView.Content.Rec(it)) }
            IslandStore.timer?.takeIf { p.getBoolean(Prefs.TIMERS, true) }?.let { add(IslandView.Content.Timer(it)) }
            IslandStore.live?.takeIf { p.getBoolean(Prefs.LIVE, true) }?.let { add(IslandView.Content.Live(it)) }
            // Halo Launcher's own player is on screen: the island steps back so only one shows.
            IslandStore.music?.takeIf { p.getBoolean(Prefs.MUSIC, true) && !launcherShowsMusic }?.let { add(IslandView.Content.Music(it)) }
            IslandStore.nav?.takeIf { p.getBoolean(Prefs.NAV, true) }?.let { add(IslandView.Content.Nav(it)) }
            IslandStore.transfers.takeIf { it.isNotEmpty() && p.getBoolean(Prefs.TRANSFERS, true) }?.let { add(IslandView.Content.Transfer(it)) }
            // The flashlight shows for a moment, then the island settles back into the
            // camera; it stays one tap away as a chip in the notification center.
            val torchAge = android.os.SystemClock.uptimeMillis() - IslandStore.torchSince
            IslandStore.torch?.takeIf { p.getBoolean(Prefs.TORCH, true) && torchAge < SETTLE_MS }?.let { add(IslandView.Content.Torch(it)) }
        }
        // The one you tapped in the bubble goes first (until it ends).
        val focusKey = focus
        val live = if (focusKey != null && live0.any { keyFor(it) == focusKey }) {
            live0.sortedBy { if (keyFor(it) == focusKey) 0 else 1 }
        } else {
            focus = null
            live0
        }
        this.main.removeCallbacks(settle)
        if (IslandStore.torch != null && torchAge() < SETTLE_MS) this.main.postDelayed(settle, SETTLE_MS - torchAge() + 50L)
        val main: IslandView.Content
        val second: IslandView.Content?
        val siphonState = IslandStore.siphon
        when {
            siphonState != null -> {
                main = IslandView.Content.Siphon(siphonState)
                second = live.firstOrNull()
            }
            note != null -> {
                main = IslandView.Content.Note(note)
                second = null
            }
            pop != null -> {
                main = IslandView.Content.Popup(pop)
                second = live.firstOrNull()
            }
            else -> {
                main = live.firstOrNull() ?: when {
                    locked && p.getBoolean(Prefs.LOCK_MODE, true) -> IslandView.Content.Lock(false)
                    android.os.SystemClock.uptimeMillis() < unlockUntil -> IslandView.Content.Lock(true)
                    else -> IslandView.Content.None
                }
                second = live.getOrNull(1)
            }
        }

        val alert = main is IslandView.Content.Call || main is IslandView.Content.Note || main is IslandView.Content.Popup
        val hideFs = fullscreen && p.getBoolean(Prefs.HIDE_FULLSCREEN, true) && !alert
        // Landscape is fine: the camera is on the side then, so the island sits at
        // the top centre (CameraFinder ignores cutouts that aren't on the top edge).
        // Lock screen mode: the island stays on the lock screen (a padlock when
        // nothing else is going on) and opens it when you unlock.
        val lockMode = p.getBoolean(Prefs.LOCK_MODE, true)
        val hide = (locked && !lockMode) || hideFs
        v.onLockScreen = locked
        // Nothing else running beside the pill? Show a small bell there so the
        // notification panel stays one tap away while music (or a timer) plays.
        val bubble = second?.let { bubbleFor(it) } ?: if (
            main !is IslandView.Content.None && main !is IslandView.Content.Note && main !is IslandView.Content.Popup &&
            IslandStore.notifCount > 0 && p.getBoolean(Prefs.NOTIFS, true)
        ) {
            IslandView.Bubble(
                key = "bell",
                image = null,
                icon = R.drawable.ic_bell,
                accent = android.graphics.Color.WHITE,
                progress = -1f,
                small = true,
                kind = IslandView.BubbleKind.BELL,
                count = IslandStore.notifCount,
                active = true,
            ) { island?.openPanel() }
        } else {
            null
        }
        v.setState(main, bubble, hide)
        LauncherLink.schedule(this)
        val reasons = buildList {
            if (locked) add("locked")
            if (hideFs) add("fullscreen")
        }
        Debug.island = "on · ${v.mode.name.lowercase()}" + if (reasons.isEmpty()) "" else " · hidden: ${reasons.joinToString()}"
    }

    /** Which live activity you brought forward by tapping its bubble ("m", "r"…), or null. */
    private var focus: String? = null

    private fun keyFor(c: IslandView.Content): String? = when (c) {
        is IslandView.Content.Music -> "m"
        is IslandView.Content.Call -> "c"
        is IslandView.Content.Timer -> "t"
        is IslandView.Content.Transfer -> "d"
        is IslandView.Content.Nav -> "g"
        is IslandView.Content.Torch -> "f"
        is IslandView.Content.Rec -> "r"
        is IslandView.Content.Alarm -> "a"
        is IslandView.Content.Otp -> "o"
        is IslandView.Content.Live -> "v"
        else -> null
    }

    /**
     * Tapping the bubble: like the iPhone, its activity swaps into the pill
     * (growing out of the bubble while the other shrinks into it) and opens.
     * Holding the bubble opens its app instead.
     */
    private fun bringForward(key: String) {
        focus = key
        island?.expandNext = true
        push()
    }

    private fun bubbleFor(c: IslandView.Content): IslandView.Bubble? = when (c) {
        is IslandView.Content.Music -> IslandView.Bubble(
            key = "m",
            image = c.info.art ?: c.info.appIcon,
            icon = R.drawable.ic_note,
            accent = c.info.accent,
            progress = -1f,
            kind = IslandView.BubbleKind.MUSIC,
            active = c.info.playing,
            onHold = { openMusicApp(c.info) },
        ) { bringForward("m") }
        is IslandView.Content.Call -> IslandView.Bubble(
            key = "c",
            image = null,
            icon = R.drawable.ic_call,
            accent = Colors.GREEN,
            progress = -1f,
            kind = IslandView.BubbleKind.CALL,
            active = true,
            onHold = { send(c.call.contentIntent) },
        ) { bringForward("c") }
        is IslandView.Content.Timer -> IslandView.Bubble(
            key = "t",
            image = null,
            icon = R.drawable.ic_timer,
            accent = Colors.ORANGE,
            progress = -1f,
            kind = IslandView.BubbleKind.TIMER,
            active = c.timer.anchor != 0L,
            onHold = { send(c.timer.contentIntent) },
        ) { bringForward("t") }
        is IslandView.Content.Transfer -> {
            val deleting = c.transfer.eventType == HaloEventType.GALLERY_DELETE
            IslandView.Bubble(
                key = "d",
                image = if (deleting) null else c.transfer.icon,
                icon = if (deleting) R.drawable.ic_delete else R.drawable.ic_download,
                accent = if (deleting) Colors.RED else Colors.INK,
                progress = IslandStore.transferAggregateProgress(c.transfers),
                kind = IslandView.BubbleKind.DOWNLOAD,
                count = if (c.transfers.size > 1) c.transfers.size else 0,
                active = c.transfers.any { !it.done && !it.paused },
                onHold = { send(c.transfer.contentIntent) },
            ) { bringForward("d") }
        }
        is IslandView.Content.Nav -> IslandView.Bubble(
            key = "g",
            image = c.nav.arrow,
            icon = R.drawable.ic_nav,
            accent = Colors.GREEN,
            progress = -1f,
            kind = IslandView.BubbleKind.NAV,
            active = true,
            onHold = { send(c.nav.contentIntent) },
        ) { bringForward("g") }
        is IslandView.Content.Torch -> IslandView.Bubble(
            key = "f",
            image = null,
            icon = R.drawable.ic_flashlight,
            accent = Colors.INK,
            progress = -1f,
            kind = IslandView.BubbleKind.TORCH,
            active = true,
            onHold = { torchOff() },
        ) { torchOff() }
        is IslandView.Content.Rec -> IslandView.Bubble(
            key = "r",
            image = null,
            icon = R.drawable.ic_record,
            accent = Colors.RED,
            progress = -1f,
            kind = IslandView.BubbleKind.RECORDING,
            active = !c.rec.paused && !c.rec.saving && c.rec.countdownUntil == 0L,
            onHold = { recStop() },
        ) { bringForward("r") }
        is IslandView.Content.Alarm -> IslandView.Bubble(
            key = "a",
            image = null,
            icon = R.drawable.ic_alarm,
            accent = Colors.ORANGE,
            progress = -1f,
            kind = IslandView.BubbleKind.ALARM,
            active = true,
            onHold = { send(c.alarm.stop) },
        ) { bringForward("a") }
        is IslandView.Content.Otp -> IslandView.Bubble(
            key = "o",
            image = null,
            icon = R.drawable.ic_key,
            accent = Colors.INK,
            progress = -1f,
            kind = IslandView.BubbleKind.OTP,
            active = true,
        ) { bringForward("o") }
        is IslandView.Content.Live -> IslandView.Bubble(
            key = "v",
            image = c.live.icon,
            icon = if (c.live.ride) R.drawable.ic_car else R.drawable.ic_scooter,
            accent = Colors.INK,
            progress = if (c.live.stage > 0) (c.live.stage / 4f).coerceIn(0f, 1f) else -1f,
            kind = IslandView.BubbleKind.LIVE,
            active = c.live.stage < 4,
        ) { bringForward("v") }
        else -> null
    }

    // ---------------------------------------------------------------------
    // System pops: low battery, full, ringer, Bluetooth, Do Not Disturb
    // ---------------------------------------------------------------------

    private var lastBattery = -1
    private var lastBt = 0L

    private fun popsOn() = Prefs.get(this).getBoolean(Prefs.SYSTEM_POPS, true)

    /** This one moment is on (the master switch for system moments, then its own). */
    private fun ev(key: String) = popsOn() && Prefs.get(this).getBoolean(key, true)

    private var lastHotspot = -1

    /**
     * Battery: a warning at 20%, 10% and 5% (each once on the way down, like
     * iOS), and "Charged" when it reaches 100% on the charger.
     */
    private fun onBattery(i: Intent) {
        val level = i.getIntExtra(BatteryManager.EXTRA_LEVEL, -1)
        val scale = i.getIntExtra(BatteryManager.EXTRA_SCALE, 100).coerceAtLeast(1)
        if (level < 0) return
        val pct = level * 100 / scale
        val plugged = i.getIntExtra(BatteryManager.EXTRA_PLUGGED, 0) != 0
        val prev = lastBattery
        lastBattery = pct
        if (prev < 0 || !ev(Prefs.EV_BATTERY)) return
        when {
            !plugged && prev > 5 && pct <= 5 -> Moments.battery(pct, critical = true)
            !plugged && prev > 10 && pct <= 10 -> Moments.battery(pct, critical = true)
            !plugged && prev > 20 && pct <= 20 -> Moments.battery(pct, critical = false)
            plugged && prev < 100 && pct >= 100 -> Moments.charged()
        }
    }

    private fun onRinger(i: Intent) {
        if (!ev(Prefs.EV_RINGER)) return
        Moments.ringer(i.getIntExtra(AudioManager.EXTRA_RINGER_MODE, -1))
    }

    /**
     * Only real listening devices count: bonded (paired) audio gear such as
     * earbuds, headphones, speakers and car kits. Plain Bluetooth links
     * (watches, tags, background scans) never show.
     */
    @Suppress("DEPRECATION")
    private fun onBluetooth(i: Intent, connected: Boolean) {
        if (!ev(Prefs.EV_BT)) return
        val device: BluetoothDevice = (if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            i.getParcelableExtra(BluetoothDevice.EXTRA_DEVICE, BluetoothDevice::class.java)
        } else {
            i.getParcelableExtra(BluetoothDevice.EXTRA_DEVICE)
        }) ?: return
        val info = try {
            val bonded = device.bondState == BluetoothDevice.BOND_BONDED
            val major = device.bluetoothClass?.majorDeviceClass
            val audio = major == BluetoothClass.Device.Major.AUDIO_VIDEO || major == BluetoothClass.Device.Major.WEARABLE
            if (bonded && audio) (device.alias ?: device.name) else null
        } catch (_: SecurityException) {
            null
        } ?: return
        val now = System.currentTimeMillis()
        // The same device dropping in and out within a few seconds is one moment, not five.
        val k = (if (connected) "+" else "-") + info
        if (k == lastBtKey && now - lastBt < 8_000L) return
        lastBt = now
        lastBtKey = k
        if (connected) lastBudsName = info
        if (dndOn()) return
        Moments.device(info, connected)
    }

    private var lastBtKey = ""

    /** Do Not Disturb is on: background news (Wi-Fi, earbuds) waits; things you just did still show. */
    private fun dndOn(): Boolean = try {
        (getSystemService(NOTIFICATION_SERVICE) as NotificationManager).currentInterruptionFilter > NotificationManager.INTERRUPTION_FILTER_ALL
    } catch (_: Exception) {
        false
    }

    private fun connectivityOn() = popsOn()

    // ----- Flashlight -----
    private val main = Handler(Looper.getMainLooper())

    /**
     * Every minute (and when the screen turns on): if notification access is
     * on but Android has disconnected the listener, ask it to reconnect.
     */
    private val listenerWatch = object : Runnable {
        override fun run() {
            ensureListener()
            main.postDelayed(this, 60_000L)
        }
    }

    private fun ensureListener() {
        if (HaloNotificationListener.instance != null) return
        val on = android.provider.Settings.Secure.getString(contentResolver, "enabled_notification_listeners")?.contains("$packageName/") == true
        if (!on) return
        try {
            android.service.notification.NotificationListenerService.requestRebind(android.content.ComponentName(this, HaloNotificationListener::class.java))
            Debug.note("Reconnecting notification access")
        } catch (_: Exception) {
        }
    }
    private val torchCallback = object : CameraManager.TorchCallback() {
        override fun onTorchModeChanged(cameraId: String, enabled: Boolean) {
            if (enabled) IslandStore.setTorch(cameraId) else if (IslandStore.torch == cameraId) IslandStore.setTorch(null)
        }
    }

    private fun watchTorch() {
        try {
            getSystemService(CameraManager::class.java)?.registerTorchCallback(torchCallback, main)
        } catch (_: Exception) {
        }
    }

    private val settle = Runnable { push() }

    private fun torchAge() = android.os.SystemClock.uptimeMillis() - IslandStore.torchSince

    // ----- Quick toggles in the notification center -----

    override fun quickStates(): List<Quick> = buildList {
        if (IslandStore.rec != null) add(Quick("rec", R.drawable.ic_record, "Recording"))
        if (IslandStore.torch != null) add(Quick("torch", R.drawable.ic_flashlight, "Flashlight"))
        if (dndOn()) add(Quick("dnd", R.drawable.ic_moon, "Do Not Disturb"))
        when (ringerMode()) {
            AudioManager.RINGER_MODE_SILENT -> add(Quick("ring", R.drawable.ic_bell_off, "Silent"))
            AudioManager.RINGER_MODE_VIBRATE -> add(Quick("ring", R.drawable.ic_vibrate, "Vibrate"))
        }
        if (getSystemService(PowerManager::class.java)?.isPowerSaveMode == true) add(Quick("saver", R.drawable.ic_leaf, "Power saving"))
        if (airplaneOn()) add(Quick("airplane", R.drawable.ic_airplane, "Airplane"))
    }

    override fun quickAction(id: String) {
        val nm = getSystemService(NOTIFICATION_SERVICE) as NotificationManager
        when (id) {
            "rec" -> recStop()
            "torch" -> torchOff()
            "dnd" -> if (nm.isNotificationPolicyAccessGranted) {
                nm.setInterruptionFilter(NotificationManager.INTERRUPTION_FILTER_ALL)
            } else {
                openSettings(android.provider.Settings.ACTION_NOTIFICATION_POLICY_ACCESS_SETTINGS)
            }
            "ring" -> try {
                (getSystemService(AUDIO_SERVICE) as AudioManager).ringerMode = AudioManager.RINGER_MODE_NORMAL
            } catch (_: SecurityException) {
                openSettings(android.provider.Settings.ACTION_SOUND_SETTINGS)
            }
            // Android doesn't let apps flip these two; open the right page instead.
            "saver" -> openSettings(android.provider.Settings.ACTION_BATTERY_SAVER_SETTINGS)
            "airplane" -> openSettings(android.provider.Settings.ACTION_AIRPLANE_MODE_SETTINGS)
        }
        main.postDelayed({ push() }, 350L)
    }

    // ---------------------------------------------------------------------
    // Notification center controls (Controls.kt)
    // ---------------------------------------------------------------------

    override fun controlStates(): List<Controls.State> = Controls.chosen(this).map { d ->
        Controls.State(d, when (d.id) {
            "data" -> globalOn("mobile_data")
            "wifi" -> try {
                (applicationContext.getSystemService(WIFI_SERVICE) as android.net.wifi.WifiManager).isWifiEnabled
            } catch (_: Exception) {
                globalOn(android.provider.Settings.Global.WIFI_ON)
            }
            "bluetooth" -> globalOn(android.provider.Settings.Global.BLUETOOTH_ON)
            "airplane" -> airplaneOn()
            "torch" -> IslandStore.torch != null
            "record" -> IslandStore.rec != null
            "dnd" -> dndOn()
            "rotate" -> try {
                android.provider.Settings.System.getInt(contentResolver, android.provider.Settings.System.ACCELEROMETER_ROTATION, 0) == 1
            } catch (_: Exception) {
                false
            }
            "location" -> try {
                getSystemService(android.location.LocationManager::class.java)?.isLocationEnabled == true
            } catch (_: Exception) {
                false
            }
            "hotspot" -> null
            else -> null
        })
    }

    private fun globalOn(key: String): Boolean = try {
        android.provider.Settings.Global.getInt(contentResolver, key, 0) != 0
    } catch (_: Exception) {
        false
    }

    override fun controlTap(id: String) {
        val nm = getSystemService(NOTIFICATION_SERVICE) as NotificationManager
        when (id) {
            // The panel has just closed; give it a moment so it's not in the picture.
            "screenshot" -> main.postDelayed({ performGlobalAction(GLOBAL_ACTION_TAKE_SCREENSHOT) }, 450L)
            "torch" -> if (IslandStore.torch != null) torchOff() else torchOn()
            "record" -> recordTap()
            "siphon" -> {
                if (SiphonLink.isInstalled(this)) {
                    island?.transformPanelToSiphon()
                    siphonOpenInput()
                }
            }
            "dnd" -> if (nm.isNotificationPolicyAccessGranted) {
                nm.setInterruptionFilter(if (dndOn()) NotificationManager.INTERRUPTION_FILTER_ALL else NotificationManager.INTERRUPTION_FILTER_PRIORITY)
            } else {
                openSettings(android.provider.Settings.ACTION_NOTIFICATION_POLICY_ACCESS_SETTINGS)
            }
            "rotate" -> if (android.provider.Settings.System.canWrite(this)) {
                val on = android.provider.Settings.System.getInt(contentResolver, android.provider.Settings.System.ACCELEROMETER_ROTATION, 0) == 1
                android.provider.Settings.System.putInt(contentResolver, android.provider.Settings.System.ACCELEROMETER_ROTATION, if (on) 0 else 1)
            } else {
                try {
                    startActivity(Intent(android.provider.Settings.ACTION_MANAGE_WRITE_SETTINGS, android.net.Uri.parse("package:$packageName")).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
                } catch (_: Exception) {
                }
            }
            else -> Controls.ALL.firstOrNull { it.id == id }?.let { tapTile(it) }
        }
        main.postDelayed({ push() }, 400L)
        main.postDelayed({ push() }, 1800L)
    }

    private fun torchOn() {
        try {
            val cm = getSystemService(CameraManager::class.java) ?: return
            val id = cm.cameraIdList.firstOrNull { cid ->
                val ch = cm.getCameraCharacteristics(cid)
                ch.get(android.hardware.camera2.CameraCharacteristics.FLASH_INFO_AVAILABLE) == true &&
                    ch.get(android.hardware.camera2.CameraCharacteristics.LENS_FACING) == android.hardware.camera2.CameraCharacteristics.LENS_FACING_BACK
            } ?: cm.cameraIdList.firstOrNull { cm.getCameraCharacteristics(it).get(android.hardware.camera2.CameraCharacteristics.FLASH_INFO_AVAILABLE) == true } ?: return
            cm.setTorchMode(id, true)
        } catch (_: Exception) {
        }
    }

    /**
     * Opens Quick Settings, finds the tile (by the name Android reads out for
     * it), taps it and closes Quick Settings. A few tries, because the panel
     * takes a moment to open; if it never shows up, the settings page opens.
     */
    /** Whether Android has given this (running) service the right to read Quick Settings. */
    private fun canReadScreen(): Boolean = try {
        (serviceInfo?.capabilities ?: 0) and android.accessibilityservice.AccessibilityServiceInfo.CAPABILITY_CAN_RETRIEVE_WINDOW_CONTENT != 0
    } catch (_: Exception) {
        false
    }

    private fun toast(t: String) {
        main.post { android.widget.Toast.makeText(this, t, android.widget.Toast.LENGTH_LONG).show() }
    }

    /**
     * Opens Quick Settings, finds the tile (by the name Android reads out for
     * it), taps it and closes Quick Settings straight away: about half a
     * second in all. It checks every 120 ms rather than waiting a fixed time.
     */
    private fun tapTile(d: Controls.Def, attempt: Int = 0) {
        if (attempt == 0) {
            if (!canReadScreen()) {
                // The new permission only applies once the service restarts (Android's rule).
                toast("One time step: turn Halo off and on in Accessibility so its buttons can switch ${d.label}")
                openSettings(android.provider.Settings.ACTION_ACCESSIBILITY_SETTINGS)
                return
            }
            performGlobalAction(GLOBAL_ACTION_QUICK_SETTINGS)
            main.postDelayed({ tapTile(d, 1) }, 220L)
            return
        }
        val node = try {
            findTile(d)
        } catch (_: Exception) {
            null
        }
        if (node != null) {
            var n: android.view.accessibility.AccessibilityNodeInfo? = node
            while (n != null && !n.isClickable) n = n.parent
            (n ?: node).performAction(android.view.accessibility.AccessibilityNodeInfo.ACTION_CLICK)
            main.postDelayed({ closeShade() }, 180L)
            return
        }
        if (attempt < 16) {
            main.postDelayed({ tapTile(d, attempt + 1) }, 120L)
            return
        }
        closeShade()
        toast("Couldn't find ${d.label} in your Quick Settings. Add its tile there, or switch it here.")
        openSettings(when (d.id) {
            "data" -> android.provider.Settings.ACTION_DATA_ROAMING_SETTINGS
            "wifi" -> android.provider.Settings.ACTION_WIFI_SETTINGS
            "bluetooth" -> android.provider.Settings.ACTION_BLUETOOTH_SETTINGS
            "airplane" -> android.provider.Settings.ACTION_AIRPLANE_MODE_SETTINGS
            "location" -> android.provider.Settings.ACTION_LOCATION_SOURCE_SETTINGS
            else -> android.provider.Settings.ACTION_WIRELESS_SETTINGS
        })
    }

    private fun closeShade() {
        if (Build.VERSION.SDK_INT >= 31) performGlobalAction(GLOBAL_ACTION_DISMISS_NOTIFICATION_SHADE) else performGlobalAction(GLOBAL_ACTION_BACK)
    }

    /**
     * The Quick Settings tile for a control. Tiles announce themselves like
     * "Mobile data, On" or "Bluetooth, Galaxy Buds connected" (Samsung shows
     * the network name under Wi-Fi, so the spoken name is what counts).
     */
    private fun findTile(d: Controls.Def): android.view.accessibility.AccessibilityNodeInfo? {
        val roots = try {
            windows.mapNotNull { it.root }.ifEmpty { listOfNotNull(rootInActiveWindow) }
        } catch (_: Exception) {
            listOfNotNull(rootInActiveWindow)
        }
        val ui = roots.filter { it.packageName?.toString()?.contains("systemui") == true }.ifEmpty { roots }
        val all = ArrayList<Pair<String, android.view.accessibility.AccessibilityNodeInfo>>()
        for (r in ui) {
            val q = ArrayDeque<android.view.accessibility.AccessibilityNodeInfo>()
            q.add(r)
            while (q.isNotEmpty() && all.size < 2500) {
                val n = q.removeFirst()
                val label = listOfNotNull(n.contentDescription, n.text).joinToString(" ").lowercase().trim()
                if (label.isNotEmpty()) all += label to n
                for (i in 0 until n.childCount) n.getChild(i)?.let { q.add(it) }
            }
        }
        fun ok(l: String) = !l.contains("saver") && !l.contains("settings") && !l.contains("roaming")
        // Best: the label starts with the name ("mobile data, on"); then: contains it.
        for (word in d.tile) all.firstOrNull { (l, _) -> l.startsWith(word) && ok(l) }?.let { return it.second }
        for (word in d.tile) all.firstOrNull { (l, _) -> l.contains(word) && ok(l) && l.length < 80 }?.let { return it.second }
        return null
    }

    private fun ringerMode(): Int = try {
        (getSystemService(AUDIO_SERVICE) as AudioManager).ringerMode
    } catch (_: Exception) {
        AudioManager.RINGER_MODE_NORMAL
    }

    private fun airplaneOn(): Boolean = try {
        android.provider.Settings.Global.getInt(contentResolver, android.provider.Settings.Global.AIRPLANE_MODE_ON, 0) != 0
    } catch (_: Exception) {
        false
    }

    private fun openSettings(action: String) {
        try {
            startActivity(Intent(action).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        } catch (_: Exception) {
        }
    }

    override fun torchOff() {
        val id = IslandStore.torch ?: return
        try {
            getSystemService(CameraManager::class.java)?.setTorchMode(id, false)
        } catch (_: Exception) {
        }
    }

    // ----- Wi-Fi -----
    private var wifiWatchStarted = 0L
    private var lastWifi = 0L
    private var wifiUp = false
    private val wifiCallback = object : ConnectivityManager.NetworkCallback() {
        override fun onAvailable(network: Network) {
            val now = System.currentTimeMillis()
            val was = wifiUp
            wifiUp = true
            // The callback fires straight away for the current network; that is not news.
            if (was || now - wifiWatchStarted < 4_000L || now - lastWifi < 15_000L || !connectivityOn() || !ev(Prefs.EV_WIFI) || dndOn()) return
            lastWifi = now
            main.post { Moments.wifi(true) }
        }

        override fun onLost(network: Network) {
            val now = System.currentTimeMillis()
            if (!wifiUp) return
            wifiUp = false
            // Only a real drop (not a hand-over between access points): check again in a moment.
            main.postDelayed({
                if (wifiUp || !connectivityOn() || !ev(Prefs.EV_WIFI) || dndOn() || System.currentTimeMillis() - lastWifi < 15_000L) return@postDelayed
                lastWifi = now
                Moments.wifi(false)
            }, 2_500L)
        }
    }

    private fun watchWifi() {
        try {
            wifiWatchStarted = System.currentTimeMillis()
            val req = NetworkRequest.Builder().addTransportType(NetworkCapabilities.TRANSPORT_WIFI).build()
            getSystemService(ConnectivityManager::class.java)?.registerNetworkCallback(req, wifiCallback, main)
        } catch (_: Exception) {
        }
    }

    // ----- Earbuds battery (reported by most buds shortly after they connect) -----
    private var lastBudsName: String? = null

    @Suppress("DEPRECATION")
    private fun onBudsBattery(i: Intent) {
        if (!ev(Prefs.EV_BUDS)) return
        val level = i.getIntExtra(EXTRA_BT_BATTERY, -1)
        if (level !in 0..100) return
        if (System.currentTimeMillis() - lastBt > 20_000L || dndOn()) return
        val name = lastBudsName ?: return
        Moments.buds(name, level)
        lastBudsName = null
    }

    private var lastDnd: Boolean? = null

    private fun onDnd() {
        if (!ev(Prefs.EV_DND)) return
        val nm = getSystemService(NotificationManager::class.java) ?: return
        val on = nm.currentInterruptionFilter != NotificationManager.INTERRUPTION_FILTER_ALL
        if (on == lastDnd) return
        lastDnd = on
        Moments.toggle("Do Not Disturb", on, 0xFF7D7AFF.toInt(), R.drawable.ic_moon, if (on) HaloEventType.DND_ON else HaloEventType.DND_OFF)
    }

    private fun onCharging() {
        if (!Prefs.get(this).getBoolean(Prefs.CHARGING, true)) return
        val bm = getSystemService(BATTERY_SERVICE) as BatteryManager
        val pct = bm.getIntProperty(BatteryManager.BATTERY_PROPERTY_CAPACITY)
        Moments.charging(pct)
    }

    private fun geometry(): IslandView.Geometry {
        val dm = resources.displayMetrics
        var screenW = dm.widthPixels
        var screenH = dm.heightPixels
        try {
            wm?.let {
                val b = it.maximumWindowMetrics.bounds
                screenW = b.width()
                screenH = b.height()
            }
        } catch (_: Throwable) {
        }
        val land = screenW > screenH
        val id = resources.getIdentifier(if (land) "status_bar_height_landscape" else "status_bar_height", "dimen", "android")
            .takeIf { it > 0 } ?: resources.getIdentifier("status_bar_height", "dimen", "android")
        val sb = if (id > 0) resources.getDimensionPixelSize(id) else (24 * dm.density).toInt()
        // The display's cutout first; if a phone reports nothing there, ask the
        // overlay window's insets (some skins only fill one of the two).
        val fromDisplay = try {
            getSystemService(DisplayManager::class.java)?.getDisplay(Display.DEFAULT_DISPLAY)?.cutout
        } catch (_: Throwable) {
            null
        }
        val cut = fromDisplay ?: try {
            island?.rootWindowInsets?.displayCutout
        } catch (_: Throwable) {
            null
        }
        val found = CameraFinder.find(cut, screenW, screenH, sb, dm.density)
        cameraHow = found.how
        // The user's fine-tuning from Settings → Camera fit (portrait / top-cutout only).
        val p = Prefs.get(this)
        val nx = if (land) 0 else (p.getInt(Prefs.CAM_X, 0) * dm.density).toInt()
        val ny = if (land) 0 else (p.getInt(Prefs.CAM_Y, 0) * dm.density).toInt()
        val grow = if (land) 0 else (p.getInt(Prefs.CAM_SIZE, 0) * dm.density / 2f).toInt()
        val notch = found.rect?.let { r ->
            Rect(r.left + nx - grow, r.top + ny - grow, r.right + nx + grow, r.bottom + ny + grow).takeIf { it.width() > 0 && it.height() > 0 }
        }
        val winInsets = try {
            island?.rootWindowInsets
        } catch (_: Throwable) {
            null
        }
        val navIn = try {
            winInsets?.getInsetsIgnoringVisibility(WindowInsets.Type.navigationBars())
        } catch (_: Throwable) {
            null
        }
        val safeLeft = maxOf(cut?.safeInsetLeft ?: 0, navIn?.left ?: 0)
        val safeTop = cut?.safeInsetTop ?: 0
        val safeRight = maxOf(cut?.safeInsetRight ?: 0, navIn?.right ?: 0)
        val safeBottom = maxOf(cut?.safeInsetBottom ?: 0, navIn?.bottom ?: 0)
        return IslandView.Geometry(notch, screenW, screenH, sb, safeLeft, safeTop, safeRight, safeBottom)
    }

    /** How the camera was found, for the Camera fit card. */
    var cameraHow: String = "not checked yet"
        private set

    /** Re-reads the cutout and replays a visible outline on the camera circle. */
    fun redetectCamera(preview: Boolean = true) {
        val v = island ?: return
        v.geometry = geometry()
        v.rebuild()
        push()
        if (preview) v.previewCamera()
    }

    // ---------------------------------------------------------------------
    // IslandView.Host
    // ---------------------------------------------------------------------

    override fun setTouchArea(area: Rect?) {
        if (inputFocused) return
        val w = wm ?: return
        val t = touch ?: return
        val p = touchLp ?: return
        if (area == null || area.isEmpty) {
            removeTouch()
            return
        }
        if (touchAttached && p.x == area.left && p.y == area.top && p.width == area.width() && p.height == area.height()) {
            return
        }
        p.x = area.left
        p.y = area.top
        p.width = area.width()
        p.height = area.height()
        try {
            if (touchAttached) {
                w.updateViewLayout(t, p)
            } else {
                w.addView(t, p)
                touchAttached = true
            }
        } catch (_: Exception) {
        }
    }

    override fun setInputFocus(want: Boolean) {
        if (want == inputFocused) return
        inputFocused = want
        val w = wm ?: return
        val v = island ?: return
        val p = drawLp ?: return
        try {
            if (want) {
                removeTouch()
                p.flags = INPUT_DRAW_FLAGS
                p.softInputMode = WindowManager.LayoutParams.SOFT_INPUT_ADJUST_NOTHING
                w.updateViewLayout(v, p)
            } else {
                try {
                    val imm = getSystemService(INPUT_METHOD_SERVICE) as android.view.inputmethod.InputMethodManager
                    imm.hideSoftInputFromWindow(v.windowToken, 0)
                } catch (_: Exception) {
                }
                p.flags = DRAW_FLAGS
                w.updateViewLayout(v, p)
                v.post { v.reattachTouch() }
            }
        } catch (_: Exception) {
        }
    }

    override fun siphonInspect(url: String) {
        val clean = url.trim()
        if (clean.isBlank()) return
        setInputFocus(false)
        val id = IslandStore.siphon?.id ?: IslandStore.nextId()
        IslandStore.setSiphon(SiphonInfo(id = id, stage = SiphonStage.INSPECTING, url = clean))

        siphonIo.execute {
            val res = SiphonLink.inspect(this, clean)
            if (!res.ok || res.formats.isEmpty()) {
                main.post {
                    val cur = IslandStore.siphon
                    if (cur == null || cur.id != id) return@post
                    IslandStore.setSiphon(
                        cur.copy(
                            stage = SiphonStage.INPUT,
                            url = clean,
                            error = res.error ?: "Could not inspect this link",
                        )
                    )
                }
                return@execute
            }

            // Fetch the video thumbnail while still in the compact inspecting pill so it appears on frame 1.
            val thumbUrl = res.thumbnailUrl?.takeIf { it.isNotBlank() } ?: fallbackThumbUrl(res.url.ifBlank { clean })
            val fastThumb = if (!thumbUrl.isNullOrBlank()) fetchThumb(thumbUrl, timeoutMs = 2400) else null

            main.post {
                val cur = IslandStore.siphon
                if (cur == null || cur.id != id) return@post
                IslandStore.setSiphon(
                    cur.copy(
                        stage = SiphonStage.RESULTS,
                        url = res.url,
                        result = res,
                        selectedIndex = 0,
                        error = null,
                        thumb = fastThumb,
                        activeCount = maxOf(res.activeCount, IslandStore.transfers.count { !it.done }),
                    )
                )
                if (fastThumb == null && !thumbUrl.isNullOrBlank()) {
                    siphonIo.execute {
                        val slowThumb = fetchThumb(thumbUrl, timeoutMs = 6000)
                        if (slowThumb != null) {
                            main.post {
                                val latest = IslandStore.siphon
                                if (latest != null && latest.id == id && latest.stage == SiphonStage.RESULTS) {
                                    IslandStore.setSiphon(latest.copy(thumb = slowThumb))
                                }
                            }
                        }
                    }
                }
            }
        }
    }

    override fun siphonSelectFormat(index: Int) {
        val cur = IslandStore.siphon ?: return
        if (cur.selectedIndex == index) return
        IslandStore.setSiphon(cur.copy(selectedIndex = index))
    }

    override fun siphonDownload(wifiOnly: Boolean) {
        val cur = IslandStore.siphon ?: return
        val meta = cur.result ?: return
        val chosen = meta.formats.getOrNull(cur.selectedIndex) ?: meta.formats.firstOrNull() ?: return
        val id = cur.id
        setInputFocus(false)
        IslandStore.setSiphon(cur.copy(stage = SiphonStage.SENDING))

        siphonIo.execute {
            val res = SiphonLink.enqueue(this, meta, chosen, wifiOnly)
            main.post {
                val latest = IslandStore.siphon
                if (latest == null || latest.id != id) return@post
                if (res.ok) {
                    val waitlisted = res.message.contains("waitlist", ignoreCase = true)
                    val alreadyDownloading = IslandStore.transfers.any { !it.done }
                    main.postDelayed({
                        val current = IslandStore.siphon
                        if (current == null || current.id != id) return@postDelayed
                        IslandStore.setSiphon(null)
                        if (waitlisted) {
                            IslandStore.showPop("SIPHON", "Waitlisted", Colors.INK, R.drawable.ic_download, 2_400L, "preparing", HaloEventType.PREPARING)
                        } else if (alreadyDownloading) {
                            // Hand off directly from green SENDING pill into the live Multi-Download island!
                            focus = "d"
                            nudgeSiphonSync()
                            push()
                        } else {
                            focus = "d"
                            nudgeSiphonSync()
                            IslandStore.showPop("SIPHON", "Starting", Colors.GREEN, R.drawable.ic_download, 1_100L, "preparing", HaloEventType.PREPARING)
                        }
                    }, 340L)
                } else {
                    IslandStore.setSiphon(latest.copy(stage = SiphonStage.RESULTS, error = res.message))
                }
            }
        }
    }

    override fun siphonOpenInput() {
        if (!SiphonLink.isInstalled(this)) return
        val localActive = IslandStore.transfers.count { !it.done }
        val id = IslandStore.nextId()
        IslandStore.setSiphon(SiphonInfo(id = id, stage = SiphonStage.INPUT, activeCount = localActive))
        if (localActive == 0) {
            siphonIo.execute {
                val remoteActive = SiphonLink.activeCount(this)
                if (remoteActive > 0) {
                    main.post {
                        val cur = IslandStore.siphon
                        if (cur != null && cur.id == id && cur.stage == SiphonStage.INPUT) {
                            IslandStore.setSiphon(cur.copy(activeCount = remoteActive))
                        }
                    }
                }
            }
        }
    }

    override fun siphonShowDownloads() {
        setInputFocus(false)
        IslandStore.setSiphon(null)
        if (IslandStore.transfers.isNotEmpty()) {
            focus = "d"
            island?.expandNext = true
            push()
        } else {
            SiphonLink.openSiphon(this)
        }
    }

    override fun openSiphonApp() {
        SiphonLink.openSiphon(this)
    }

    override fun siphonControlDownload(downloadId: String, action: String) {
        if (downloadId.isBlank()) return
        siphonSyncIo.execute {
            SiphonLink.controlDownload(this, downloadId, action)
            main.postDelayed({ nudgeSiphonSync() }, 200L)
        }
    }

    override fun siphonBackToInput() {
        val cur = IslandStore.siphon ?: return
        IslandStore.setSiphon(
            SiphonInfo(
                id = cur.id,
                stage = SiphonStage.INPUT,
                url = cur.url,
                activeCount = maxOf(cur.activeCount, IslandStore.transfers.count { !it.done }),
            )
        )
    }

    override fun siphonClose() {
        setInputFocus(false)
        IslandStore.setSiphon(null)
    }

    private fun fallbackThumbUrl(url: String): String? {
        val yt = Regex("(?:youtube\\.com/(?:watch\\?v=|shorts/|embed/)|youtu\\.be/)([A-Za-z0-9_-]{11})", RegexOption.IGNORE_CASE)
            .find(url)?.groupValues?.getOrNull(1)
        return if (!yt.isNullOrBlank()) "https://i.ytimg.com/vi/$yt/hqdefault.jpg" else null
    }

    private fun fetchThumb(startUrl: String, timeoutMs: Int = 5000): android.graphics.Bitmap? = try {
        var current = startUrl.trim()
        var bytes: ByteArray? = null
        for (hop in 0 until 5) {
            val conn = (java.net.URL(current).openConnection() as java.net.HttpURLConnection).apply {
                connectTimeout = timeoutMs
                readTimeout = timeoutMs
                instanceFollowRedirects = false
                setRequestProperty("User-Agent", "Mozilla/5.0 (Linux; Android 14) AppleWebKit/537.36 Chrome/126.0 Mobile Safari/537.36")
                setRequestProperty("Accept", "image/webp,image/apng,image/*,*/*;q=0.8")
            }
            try {
                val code = conn.responseCode
                if (code in 300..399) {
                    val loc = conn.getHeaderField("Location") ?: break
                    current = java.net.URL(java.net.URL(current), loc).toString()
                    continue
                }
                if (code in 200..299) {
                    bytes = conn.inputStream.use { input ->
                        val out = java.io.ByteArrayOutputStream()
                        val buf = ByteArray(16 * 1024)
                        var total = 0
                        while (true) {
                            val n = input.read(buf)
                            if (n <= 0) break
                            total += n
                            if (total > 4 * 1024 * 1024) break
                            out.write(buf, 0, n)
                        }
                        out.toByteArray()
                    }
                }
                break
            } finally {
                conn.disconnect()
            }
        }
        val raw = bytes?.takeIf { it.isNotEmpty() } ?: return null
        try {
            val src = android.graphics.ImageDecoder.createSource(java.nio.ByteBuffer.wrap(raw))
            android.graphics.ImageDecoder.decodeBitmap(src) { decoder, info, _ ->
                decoder.allocator = android.graphics.ImageDecoder.ALLOCATOR_SOFTWARE
                val w = info.size.width
                val h = info.size.height
                val maxSide = maxOf(w, h)
                if (maxSide > 720) {
                    val scale = 720f / maxSide
                    decoder.setTargetSize((w * scale).toInt().coerceAtLeast(1), (h * scale).toInt().coerceAtLeast(1))
                }
            }
        } catch (_: Throwable) {
            android.graphics.BitmapFactory.decodeByteArray(raw, 0, raw.size)
        }
    } catch (_: Throwable) {
        null
    }

    override fun clearAll() {
        HaloNotificationListener.instance?.clearAll()
    }

    override fun panelItems(): List<PanelItem> =
        HaloNotificationListener.instance?.panelItems() ?: emptyList()

    override fun inlineReplyContext(key: String): HaloNotificationListener.InlineReplyContext? =
        HaloNotificationListener.instance?.inlineReplyContext(key)

    override fun sendInlineReply(key: String, text: String): Boolean =
        HaloNotificationListener.instance?.sendInlineReply(key, text) == true

    override fun openDetail(key: String) {
        val i = Intent(this, NotificationActivity::class.java)
            .putExtra(NotificationActivity.EXTRA_KEY, key)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP)
        try {
            startActivity(i)
        } catch (_: Exception) {
        }
    }

    override fun send(intent: PendingIntent?) {
        Launch.send(this, intent)
    }

    override fun dismissNotification(key: String) {
        HaloNotificationListener.instance?.dismiss(key)
    }

    override fun openMusicApp(info: MusicInfo) {
        val pi = info.controller?.sessionActivity
        if (pi != null) {
            send(pi)
            return
        }
        val launch = packageManager.getLaunchIntentForPackage(info.packageName) ?: return
        launch.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        try {
            startActivity(launch)
        } catch (_: Exception) {
        }
    }

    companion object {
        var instance: HaloService? = null
            private set

        /** How long a flashlight pill stays before settling back into the camera. */
        private const val SETTLE_MS = 12_000L

        private const val ACTION_BT_BATTERY = "android.bluetooth.device.action.BATTERY_LEVEL_CHANGED"
        /** Sent by the Wi-Fi service when the hotspot turns on or off (hidden in the SDK, stable for years). */
        private const val ACTION_HOTSPOT = "android.net.wifi.WIFI_AP_STATE_CHANGED"
        private const val ACTION_SIPHON_SYNC = "com.lonerxone.halo.SIPHON_SYNC"
        private const val EXTRA_BT_BATTERY = "android.bluetooth.device.extra.BATTERY_LEVEL"

        private const val COMMON =
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
                WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS or
                WindowManager.LayoutParams.FLAG_HARDWARE_ACCELERATED

        private const val DRAW_FLAGS = COMMON or WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE
        private const val INPUT_DRAW_FLAGS =
            WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
                WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS or
                WindowManager.LayoutParams.FLAG_HARDWARE_ACCELERATED or
                WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL or
                WindowManager.LayoutParams.FLAG_WATCH_OUTSIDE_TOUCH
        private const val TOUCH_FLAGS = COMMON or
            WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL or
            WindowManager.LayoutParams.FLAG_WATCH_OUTSIDE_TOUCH
    }
}
