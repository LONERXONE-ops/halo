package com.lonerxone.halo

import android.app.PendingIntent
import android.content.Context
import android.content.SharedPreferences
import android.graphics.Bitmap
import android.media.session.MediaController
import android.os.Handler
import android.os.Looper
import android.os.SystemClock

/** What is playing right now, as read from the system media session. */
data class MusicInfo(
    val title: String,
    val artist: String,
    val art: Bitmap?,
    val accent: Int,
    val playing: Boolean,
    val packageName: String,
    val controller: MediaController?,
    val durationMs: Long,
    val positionMs: Long,
    val positionUpdatedAt: Long,
    val speed: Float,
    val appName: String = "",
    val appIcon: Bitmap? = null,
) {
    /**
     * Same song means the island updates in place instead of rebuilding.
     * Art is deliberately left out: players hand over a fresh bitmap object on
     * every update, which used to make the island redraw constantly.
     */
    val trackKey: String
        get() = "$packageName|$title|$artist"

    fun currentPosition(): Long {
        if (!playing || positionUpdatedAt <= 0L) return positionMs
        val elapsed = SystemClock.elapsedRealtime() - positionUpdatedAt
        val pos = positionMs + (elapsed * speed).toLong()
        return if (durationMs > 0) pos.coerceIn(0L, durationMs) else pos.coerceAtLeast(0L)
    }
}

/**
 * A screen recording in progress: Halo's own recorder, or another app's
 * (Samsung's, a Pixel's…) picked up from its ongoing notification.
 */
data class RecInfo(
    val key: String,
    val own: Boolean,
    /** elapsedRealtime when the current stretch of recording began; 0 while paused or counting down. */
    val runningSince: Long,
    /** Time already recorded before [runningSince]. */
    val bankedMs: Long,
    val paused: Boolean,
    /** elapsedRealtime when the 3-2-1 countdown ends; 0 when not counting down. */
    val countdownUntil: Long = 0L,
    /** True while joining video and phone sound after Stop is tapped. */
    val saving: Boolean = false,
    val appName: String = "Halo",
    /** For another app's recorder: its buttons. */
    val pauseIntent: PendingIntent? = null,
    val resumeIntent: PendingIntent? = null,
    val stopIntent: PendingIntent? = null,
    val contentIntent: PendingIntent? = null,
) {
    fun elapsedMs(): Long =
        if (paused || runningSince == 0L) bankedMs else bankedMs + (SystemClock.elapsedRealtime() - runningSince)

    /** 3, 2, 1 during the countdown, else 0. */
    fun countdown(): Int {
        if (countdownUntil == 0L) return 0
        val left = countdownUntil - SystemClock.elapsedRealtime()
        return if (left <= 0L) 0 else ((left + 999L) / 1000L).toInt()
    }
}

/** A short system alert (charging, test) that grows out of the island. */
data class Pop(
    val id: Int,
    val title: String,
    val value: String,
    val accent: Int,
    val icon: Int,
    val durationMs: Long,
    /** Tapping grows it into a card (used by charging). */
    val kind: String = "",
    /** Authoritative event type mapped in [EventRegistry]. Defaults to [HaloEventType.UNKNOWN]. */
    val eventType: HaloEventType = HaloEventType.UNKNOWN,
)

/**
 * A notification split into the parts a message needs, so it can be drawn like
 * a chat (photo, group, who said it, image) instead of a generic box.
 */
/** Something switched on that the notification center can switch off (flashlight, DND, silent…). */
data class Quick(val id: String, val icon: Int, val label: String)

data class Rich(
    /** Conversation or sender name, without "(12 messages)" noise. */
    val title: String,
    /** Who wrote the newest line, for group chats only. */
    val sender: String?,
    val text: String,
    /** Contact or group photo when the app provides one. */
    val avatar: Bitmap?,
    val appIcon: Bitmap?,
    /** An image preview (photo message, screenshot, thumbnail). */
    val picture: Bitmap?,
    /** How many messages are waiting (shown when more than 1). */
    val count: Int,
    val replyable: Boolean,
    val markRead: PendingIntent?,
)

/** A message or app notification, shown as a banner for a few seconds. */
data class NotifInfo(
    val id: Int,
    val key: String,
    val packageName: String,
    val appName: String,
    val title: String,
    val text: String,
    val icon: Bitmap?,
    val accent: Int,
    val contentIntent: PendingIntent?,
    val rich: Rich,
    /** Shown during Do Not Disturb (DND peek): no haptic tap when it arrives. */
    val silent: Boolean = false,
)

/** A call in progress or ringing, taken from the dialer's call notification. */
data class CallInfo(
    val key: String,
    val name: String,
    val detail: String,
    val ringing: Boolean,
    /** Wall-clock start for the timer, or 0 when unknown/ringing. */
    val startedAt: Long,
    val avatar: Bitmap?,
    val contentIntent: PendingIntent?,
    val answer: PendingIntent?,
    val hangUp: PendingIntent?,
    /** Calling out and not answered yet (no timer until it connects). */
    val connecting: Boolean = false,
    /** The calling app (Phone, WhatsApp…) and its name. */
    val app: String = "",
    val appName: String = "Phone",
    /** The app's other call buttons (Speaker, Mute, Hold…), label → action. */
    val extras: List<Pair<String, PendingIntent>> = emptyList(),
)

/** A running or paused timer / stopwatch from the clock app. */
data class TimerInfo(
    val key: String,
    val label: String,
    /** Wall-clock end (countdown) or start (stopwatch); 0 when paused. */
    val anchor: Long,
    val countDown: Boolean,
    /** Shown when paused (the clock app's own text). */
    val pausedText: String,
    val contentIntent: PendingIntent?,
    val actions: List<Pair<String, PendingIntent>>,
)

/** An alarm (or a finished timer) ringing in the clock app, with its Snooze and Stop buttons. */
data class AlarmInfo(
    val key: String,
    val label: String,
    val time: String,
    val snooze: PendingIntent?,
    val stop: PendingIntent?,
    val contentIntent: PendingIntent?,
    /** A finished timer rather than an alarm (no Snooze, "Time's up"). */
    val timerDone: Boolean = false,
)

/** A download, upload or install with a progress bar. */
data class TransferInfo(
    val key: String,
    val title: String,
    val appName: String,
    val icon: Bitmap?,
    /** 0..1, or -1 when the app does not say how far along it is. */
    val progress: Float,
    val contentIntent: PendingIntent?,
    /** The app's line under the title ("12 MB of 40 MB · 2 min left"). */
    val detail: String = "",
    val paused: Boolean = false,
    /** The app's own buttons (Pause, Resume, Cancel…), kept as they are. */
    val actions: List<Pair<String, PendingIntent>> = emptyList(),
    /** Finished: the ring turns into a tick, then it goes. */
    val done: Boolean = false,
    /** Source package name (e.g. com.lonerxone.siphon) for companion handoffs. */
    val packageName: String = "",
    /** True when progress & metadata are driven directly by SIPHON's live bridge. */
    val bridgeSynced: Boolean = false,
    /** Stable SIPHON download id when linked via bridge. */
    val siphonId: String = "",
    /** Authoritative transfer event type classified by [EventRegistry]. */
    val eventType: HaloEventType = HaloEventType.UNKNOWN,
)

/** A one-time code (OTP) found in a message, ready to copy from the island. */
data class OtpInfo(
    val key: String,
    val packageName: String,
    val appName: String,
    val icon: Bitmap?,
    val code: String,
    val contentIntent: PendingIntent?,
)

/**
 * A ride or a delivery on its way (Bolt, Uber, Chowdeck, Glovo…), read from
 * the app's notifications and shown as live progress.
 */
data class LiveInfo(
    val key: String,
    val packageName: String,
    val appName: String,
    val icon: Bitmap?,
    val title: String,
    val status: String,
    /** Minutes away, or -1 when the app doesn't say. */
    val etaMin: Int,
    /** 0 placed or booked, 1 preparing or driver assigned, 2 on the way, 3 arriving or arrived, 4 done. */
    val stage: Int,
    val ride: Boolean,
    val contentIntent: PendingIntent?,
    val actions: List<Pair<String, PendingIntent>> = emptyList(),
)

/** Turn-by-turn navigation from Google Maps. */
data class NavInfo(
    val key: String,
    val primary: String,
    val secondary: String,
    val arrow: Bitmap?,
    val contentIntent: PendingIntent?,
)

enum class SiphonStage { INPUT, INSPECTING, RESULTS, SENDING }

/** Live in-island SIPHON download flow (paste -> shrink inspecting -> drop-down results). */
data class SiphonInfo(
    val id: Int,
    val stage: SiphonStage,
    val url: String = "",
    val error: String? = null,
    val result: SiphonLink.InspectResult? = null,
    val selectedIndex: Int = 0,
    val thumb: Bitmap? = null,
    val activeCount: Int = 0,
)

/** One row in the notification panel that opens from the camera circle. */
data class PanelItem(
    val key: String,
    val packageName: String,
    val appName: String,
    val title: String,
    val text: String,
    val icon: Bitmap?,
    val accent: Int,
    val postTime: Long,
    val canReply: Boolean,
    val rich: Rich,
)

/** Live readings shown in the app's status card, so problems are visible on the phone. */
object Debug {
    var listenerConnected = false
    var sessions = "not checked"
    var nowPlaying = "nothing"
    var lastNotification = "none yet"
    var island = "not running"

    /** The last few things Halo did with notifications, newest first (shown in Halo → Permissions). */
    val log = ArrayDeque<String>()

    fun note(line: String) {
        val t = android.text.format.DateFormat.format("HH:mm:ss", System.currentTimeMillis())
        synchronized(log) {
            log.addFirst("$t  $line")
            while (log.size > 25) log.removeLast()
        }
    }
}

/** One place every source writes to; the overlay reads from here. Main thread only. */
object IslandStore {
    var music: MusicInfo? = null
        private set
    var pop: Pop? = null
        private set
    var notif: NotifInfo? = null
        private set
    var call: CallInfo? = null
        private set
    var timer: TimerInfo? = null
        private set
    var alarm: AlarmInfo? = null
        private set
    var otp: OtpInfo? = null
        private set
    var live: LiveInfo? = null
        private set
    private val expiry = android.os.Handler(android.os.Looper.getMainLooper())

    /** A code shows for 3 minutes (codes expire), or until its message is cleared. */
    fun setOtp(o: OtpInfo?) {
        if (o == otp) return
        otp = o
        expiry.removeCallbacksAndMessages("otp")
        if (o != null) expiry.postAtTime({ if (otp?.key == o.key && otp?.code == o.code) setOtp(null) }, "otp", android.os.SystemClock.uptimeMillis() + 180_000L)
        dispatch()
    }

    /** A ride or delivery; once it's done it shows "Delivered" for a few seconds, then goes. */
    fun setLive(l: LiveInfo?) {
        if (l == live) return
        live = l
        expiry.removeCallbacksAndMessages("live")
        if (l != null) {
            val wait = if (l.stage >= 4) 8_000L else 2 * 60 * 60_000L
            expiry.postAtTime({ if (live?.key == l.key) setLive(null) }, "live", android.os.SystemClock.uptimeMillis() + wait)
        }
        dispatch()
    }
    var transfer: TransferInfo? = null
        private set
    var nav: NavInfo? = null
        private set
    var rec: RecInfo? = null
        private set
    var siphon: SiphonInfo? = null
        private set

    fun setSiphon(s: SiphonInfo?) {
        siphon = s
        dispatch()
    }

    fun setRec(r: RecInfo?) {
        rec = r
        dispatch()
    }

    /** Camera id of the flashlight while it is on, else null. */
    var torch: String? = null
        private set

    /** When the flashlight came on; after a short while the island settles back to the camera. */
    var torchSince = 0L
        private set

    fun setTorch(id: String?) {
        if (id == torch) return
        torch = id
        torchSince = if (id != null) android.os.SystemClock.uptimeMillis() else 0L
        dispatch()
    }

    /** Notifications waiting in the panel (drives the bell next to the pill). */
    var notifCount = 0
        private set

    private val listeners = LinkedHashSet<() -> Unit>()
    private val handler = Handler(Looper.getMainLooper())
    private var seq = 0
    private val clearPop = Runnable {
        pop = null
        dispatch()
    }
    private val clearNotif = Runnable {
        notif = null
        dispatch()
    }

    fun nextId(): Int {
        seq += 1
        return seq
    }

    fun addListener(l: () -> Unit) {
        listeners.add(l)
    }

    fun removeListener(l: () -> Unit) {
        listeners.remove(l)
    }

    fun setMusic(m: MusicInfo?) {
        music = m
        dispatch()
    }

    /** The phone line's state from Android (TelephonyManager.CALL_STATE_*); -1 = unknown (no permission). */
    var phoneState = -1
        private set

    /**
     * Calls are told apart by two sources that don't always agree: the
     * calling app's notification, and the phone line itself. Samsung's
     * dialer keeps its "incoming call" notification look for a moment after
     * you answer, so the line wins: once the line is off the hook, the call
     * is answered, full stop. The timer starts when it was answered and
     * doesn't restart when the notification updates.
     */
    fun setCall(c: CallInfo?) {
        call = reconcile(c, call)
        dispatch()
    }

    fun setPhoneState(state: Int) {
        if (state == phoneState) return
        phoneState = state
        val c = call
        when {
            c == null -> {}
            // Answered (here or on the phone's own screen).
            state == android.telephony.TelephonyManager.CALL_STATE_OFFHOOK && c.ringing ->
                call = c.copy(ringing = false, answer = null, startedAt = System.currentTimeMillis())
            // Hung up or missed: a phone call's notification can linger a second, so drop it now.
            state == android.telephony.TelephonyManager.CALL_STATE_IDLE && isDialer(c.app) -> call = null
        }
        dispatch()
    }

    /**
     * The timer only runs once the call is really connected. While you're
     * calling out ("Calling…", "Ringing…", "Dialling…") there's no clock;
     * the moment it connects it starts from zero, then never restarts while
     * the notification updates. (It used to start when you began dialling,
     * so it ran ahead of the call by however long it rang.)
     */
    private fun reconcile(new: CallInfo?, old: CallInfo?): CallInfo? {
        new ?: return null
        var c = new
        if (c.ringing && phoneState == android.telephony.TelephonyManager.CALL_STATE_OFFHOOK && isDialer(c.app)) {
            c = c.copy(ringing = false, answer = null)
        }
        if (c.connecting) return c.copy(startedAt = 0L)
        if (!c.ringing) {
            val same = old?.takeIf { it.key == c.key }
            val keep = same?.takeIf { !it.ringing && !it.connecting && it.startedAt > 0L }?.startedAt
            val now = System.currentTimeMillis()
            c = when {
                keep != null -> c.copy(startedAt = keep)
                // Just connected (it was ringing or calling out a moment ago): from zero.
                same != null -> c.copy(startedAt = now)
                // Halo started mid-call: the app's own start time if it gives one.
                c.startedAt in 1..now -> c
                else -> c.copy(startedAt = now)
            }
        }
        return c
    }

    fun isDialer(pkg: String): Boolean =
        pkg.contains("incallui", true) || pkg.contains("dialer", true) || pkg == "com.android.phone" || pkg == "com.samsung.android.app.telephonyui"

    fun setAlarm(a: AlarmInfo?) {
        if (a == alarm) return
        alarm = a
        dispatch()
    }

    fun setTimer(t: TimerInfo?) {
        timer = t
        dispatch()
    }

    private val transferMap = LinkedHashMap<String, TransferInfo>()
    private val transferExpiry = HashMap<String, Runnable>()

    /** All active and recently completed transfers, active first and completed last. */
    var transfers: List<TransferInfo> = emptyList()
        private set

    private fun syncTransfers() {
        val sorted = transferMap.values.sortedWith(
            compareBy<TransferInfo>({ it.done }, { it.paused })
        )
        transfers = sorted
        transfer = sorted.firstOrNull()
    }

    fun hasTransfer(key: String): Boolean = transferMap.containsKey(key)

    fun transferByKey(key: String): TransferInfo? = transferMap[key]

    private val siphonDoneIds = HashSet<String>()

    fun upsertTransfer(t: TransferInfo) {
        if (!t.done) {
            transferExpiry.remove(t.key)?.let { handler.removeCallbacks(it) }
        }
        // If this is a SIPHON notification and we already have a live bridge-synced record for it,
        // keep the fresher bridge progress/detail while adopting the notification's actions & intent.
        if (t.packageName == SiphonLink.PACKAGE && !t.bridgeSynced) {
            val matchKey = transferMap.entries.firstOrNull { (k, cur) ->
                cur.bridgeSynced && (k == t.key || (t.siphonId.isNotEmpty() && cur.siphonId == t.siphonId) || cur.title == t.title)
            }?.key
            if (matchKey != null) {
                val cur = transferMap[matchKey]!!
                if (cur.done) return
                val mergedProgress = if (t.progress > cur.progress && cur.progress >= 0f) t.progress else cur.progress
                transferMap[matchKey] = cur.copy(
                    icon = t.icon ?: cur.icon,
                    contentIntent = t.contentIntent ?: cur.contentIntent,
                    actions = t.actions.ifEmpty { cur.actions },
                    progress = mergedProgress,
                    paused = t.paused,
                )
                syncTransfers()
                dispatch()
                return
            }
        }
        transferMap[t.key] = t
        syncTransfers()
        dispatch()
    }

    /**
     * Reconciles live active & recently completed SIPHON downloads straight from SIPHON's Room DB,
     * eliminating Android/One UI notification progress lag while preserving notification actions.
     */
    fun syncSiphonTransfers(
        items: List<SiphonLink.ActiveDownload>,
        appIcon: Bitmap?,
        fallbackIntent: PendingIntent?,
    ) {
        val seenKeys = HashSet<String>()
        var changed = false

        for (d in items) {
            val key = "siphon:${d.id}"
            seenKeys += key

            // Adopt any existing SIPHON notification entry (same key or matching title) so we never duplicate.
            val existingNotifKey = if (transferMap.containsKey(key)) {
                null
            } else {
                transferMap.entries.firstOrNull { (_, cur) ->
                    cur.packageName == SiphonLink.PACKAGE && !cur.bridgeSynced &&
                        (cur.siphonId == d.id || cur.title == d.title)
                }?.key
            }
            val adopted = existingNotifKey?.let { oldKey ->
                transferExpiry.remove(oldKey)?.let { handler.removeCallbacks(it) }
                transferMap.remove(oldKey)
            }
            val prev = transferMap[key] ?: adopted

            if (d.done) {
                // Only celebrate completion for items we actually tracked (or haven't celebrated yet).
                if (prev != null && !prev.done) {
                    siphonDoneIds += d.id
                    transferMap[key] = prev.copy(
                        key = key,
                        title = d.title,
                        progress = 1f,
                        detail = "Saved",
                        paused = false,
                        packageName = SiphonLink.PACKAGE,
                        bridgeSynced = true,
                        siphonId = d.id,
                        eventType = HaloEventType.DONE,
                    )
                    finishTransfer(key)
                    changed = true
                }
                continue
            }

            siphonDoneIds.remove(d.id)
            transferExpiry.remove(key)?.let { handler.removeCallbacks(it) }
            val next = TransferInfo(
                key = key,
                title = d.title,
                appName = "SIPHON",
                icon = prev?.icon ?: appIcon,
                progress = d.progress,
                contentIntent = prev?.contentIntent ?: fallbackIntent,
                detail = d.detail,
                paused = d.status.startsWith("PAUSED"),
                actions = prev?.actions.orEmpty(),
                done = false,
                packageName = SiphonLink.PACKAGE,
                bridgeSynced = true,
                siphonId = d.id,
                eventType = if (d.status.startsWith("PAUSED")) HaloEventType.PAUSED else HaloEventType.DOWNLOAD,
            )
            if (prev != next) {
                transferMap[key] = next
                changed = true
            }
        }

        // Any previously bridge-synced SIPHON item no longer reported by SIPHON either finished or was paused/cancelled.
        val staleKeys = transferMap.entries
            .filter { (k, v) -> v.packageName == SiphonLink.PACKAGE && v.bridgeSynced && !v.done && k !in seenKeys }
            .map { it.key }
        for (k in staleKeys) {
            val cur = transferMap[k] ?: continue
            if (cur.progress >= 0.90f) {
                finishTransfer(k)
            } else {
                transferExpiry.remove(k)?.let { handler.removeCallbacks(it) }
                transferMap.remove(k)
            }
            changed = true
        }

        // Also drop stale non-bridge SIPHON entries when SIPHON reports zero active downloads.
        if (items.none { !it.done }) {
            val staleNotifKeys = transferMap.entries
                .filter { (_, v) -> v.packageName == SiphonLink.PACKAGE && !v.done && !v.paused }
                .map { it.key }
            for (k in staleNotifKeys) {
                val cur = transferMap[k] ?: continue
                if (cur.progress >= 0.90f) finishTransfer(k) else transferMap.remove(k)
                changed = true
            }
        }

        if (changed) {
            syncTransfers()
            dispatch()
        }
    }

    fun setTransfer(t: TransferInfo?) {
        if (t == null) {
            transferExpiry.values.forEach { handler.removeCallbacks(it) }
            transferExpiry.clear()
            transferMap.clear()
            syncTransfers()
            dispatch()
        } else {
            upsertTransfer(t)
        }
    }

    fun removeTransfer(key: String) {
        transferExpiry.remove(key)?.let { handler.removeCallbacks(it) }
        if (transferMap.remove(key) != null) {
            syncTransfers()
            dispatch()
        }
    }

    /** A download (upload, install…) finished: show the tick for a moment, then clear that item. */
    fun finishTransfer(key: String? = null, open: PendingIntent? = null) {
        val targetKey = key ?: transfer?.key ?: return
        val cur = transferMap[targetKey] ?: return
        if (cur.done) return
        transferMap[targetKey] = cur.copy(
            done = true,
            progress = 1f,
            paused = false,
            contentIntent = open ?: cur.contentIntent,
        )
        transferExpiry.remove(targetKey)?.let { handler.removeCallbacks(it) }
        val allDoneNow = transferMap.values.all { it.done }
        val delayMs = if (allDoneNow && transferMap.size > 1) 3_000L else 2_500L
        val r = Runnable {
            transferExpiry.remove(targetKey)
            if (transferMap[targetKey]?.done == true) {
                transferMap.remove(targetKey)
                syncTransfers()
                dispatch()
            }
        }
        transferExpiry[targetKey] = r
        handler.postDelayed(r, delayMs)
        syncTransfers()
        dispatch()
    }

    /** Aggregate progress across all active/done transfers (-1 when all are indeterminate). */
    fun transferAggregateProgress(list: List<TransferInfo> = transfers): Float {
        if (list.isEmpty()) return 0f
        if (list.size == 1) return if (list[0].done) 1f else list[0].progress
        if (list.all { it.done }) return 1f
        val anyKnown = list.any { it.done || it.progress >= 0f }
        if (!anyKnown) return -1f
        var sum = 0f
        for (item in list) {
            sum += when {
                item.done -> 1f
                item.progress >= 0f -> item.progress.coerceIn(0f, 1f)
                else -> 0.12f
            }
        }
        return (sum / list.size).coerceIn(0f, 1f)
    }

    fun setNotifCount(n: Int) {
        if (n == notifCount) return
        notifCount = n
        dispatch()
    }

    fun setNav(n: NavInfo?) {
        nav = n
        dispatch()
    }

    /**
     * Settings preview: a pill (or a card) that stays on the island while you
     * adjust, so every step shows as you make it. [replay] plays the arrival
     * again (for motion speed and bounce).
     */
    fun previewPop(card: Boolean, replay: Boolean) {
        val kind = if (card) "preview_card" else "preview"
        val cur = pop
        val title = if (card) "Card preview" else "Preview"
        if (cur != null && cur.kind == kind && !replay) {
            handler.removeCallbacks(clearPop)
            handler.postDelayed(clearPop, 3_500L)
            dispatch()
            return
        }
        if (replay && cur != null && cur.kind.startsWith("preview")) {
            pop = null
            handler.removeCallbacks(clearPop)
            dispatch()
            handler.postDelayed({ showPop(title, "Halo", Colors.INK, R.drawable.ic_check, 3_500L, kind, HaloEventType.DONE) }, 520L)
            return
        }
        showPop(title, "Halo", Colors.INK, R.drawable.ic_check, 3_500L, kind, HaloEventType.DONE)
    }

    fun showPop(
        title: String,
        value: String,
        accent: Int,
        icon: Int,
        durationMs: Long,
        kind: String = "",
        eventType: HaloEventType = HaloEventType.UNKNOWN,
    ) {
        pop = Pop(nextId(), title, value, accent, icon, durationMs, kind, eventType)
        handler.removeCallbacks(clearPop)
        handler.postDelayed(clearPop, durationMs)
        dispatch()
    }

    /** Keeps a pop open (for example while its card is expanded). */
    fun holdPop(durationMs: Long) {
        if (pop == null) return
        handler.removeCallbacks(clearPop)
        handler.postDelayed(clearPop, durationMs)
    }

    fun dismissPop() {
        handler.removeCallbacks(clearPop)
        if (pop != null) {
            pop = null
            dispatch()
        }
    }

    /**
     * The alerts from the last few minutes, newest first, so you can swipe
     * between them on the island (one per notification; a newer alert from
     * the same chat replaces the older one).
     */
    val recentNotes = ArrayList<NotifInfo>()
    private val recentAt = HashMap<String, Long>()
    private const val RECENT_MS = 4 * 60_000L

    private fun pruneRecent() {
        val now = System.currentTimeMillis()
        recentNotes.removeAll { now - (recentAt[it.key] ?: 0L) > RECENT_MS }
        while (recentNotes.size > 10) recentNotes.removeAt(recentNotes.size - 1)
    }

    /** All your current notifications (from the listener), for swiping through. */
    var noteSource: (() -> List<NotifInfo>)? = null

    /** Goes up by one each time a new alert arrives (so the island knows to start it as a pill). */
    var notifArrival = 0
        private set

    fun showNotif(n: NotifInfo, durationMs: Long) {
        // The new alert first, then every other notification you have (any app),
        // newest first: swipe sideways to go through them all.
        val now = System.currentTimeMillis()
        val others = try {
            noteSource?.invoke().orEmpty().filter { it.key != n.key }
        } catch (_: Exception) {
            emptyList()
        }
        notifArrival++
        recentNotes.clear()
        recentNotes.add(n)
        recentNotes.addAll(others)
        while (recentNotes.size > 10) recentNotes.removeAt(recentNotes.size - 1)
        for (r in recentNotes) recentAt[r.key] = now
        notif = n
        handler.removeCallbacks(clearNotif)
        handler.postDelayed(clearNotif, durationMs)
        dispatch()
    }

    /** Where the showing alert sits among the recent ones (0 = newest), and how many there are. */
    fun notePosition(): Pair<Int, Int> {
        pruneRecent()
        val cur = notif ?: return 0 to 0
        return recentNotes.indexOfFirst { it.key == cur.key }.coerceAtLeast(0) to recentNotes.size
    }

    /** Swipe: show the next older (+1) or newer (-1) alert. False at either end. */
    fun showSibling(dir: Int): Boolean {
        pruneRecent()
        val cur = notif ?: return false
        val i = recentNotes.indexOfFirst { it.key == cur.key }
        val j = i + dir
        if (i < 0 || j !in recentNotes.indices) return false
        notif = recentNotes[j]
        handler.removeCallbacks(clearNotif)
        handler.postDelayed(clearNotif, 6_000L)
        dispatch()
        return true
    }

    /** A notification was removed or dismissed: drop it from the swipe list too. */
    fun forgetNote(key: String) {
        recentNotes.removeAll { it.key == key }
        recentAt.remove(key)
    }

    fun dismissNotif() {
        handler.removeCallbacks(clearNotif)
        if (notif != null) {
            notif = null
            dispatch()
        }
    }

    /** Keeps a banner open while the user is touching it. */
    fun holdNotif(durationMs: Long) {
        if (notif == null) return
        handler.removeCallbacks(clearNotif)
        handler.postDelayed(clearNotif, durationMs)
    }

    private fun dispatch() {
        if (Looper.myLooper() == Looper.getMainLooper()) {
            for (l in listeners.toList()) l()
        } else {
            handler.post { for (l in listeners.toList()) l() }
        }
    }
}

object Prefs {
    /** Show the island on the lock screen (a padlock that opens when you unlock). */
    const val LOCK_MODE = "lock_mode"

    /** Show screen recordings (Halo's and other apps') on the island. */
    const val RECORDING = "recording"
    /** Sound in Halo's screen recordings: "device" (what the phone plays), "mic", "both" (the two mixed), or "none". */
    const val REC_AUDIO = "rec_audio"
    /** Recording quality: "720", "1080" or "2160" (4K). */
    const val REC_QUALITY = "rec_quality"
    /** Use hardware HEVC (H.265) when supported for smaller screen recordings at the same quality. */
    const val REC_HEVC = "rec_hevc"
    /** Pause live wallpaper video while Halo's own screen recorder is active (default OFF). */
    const val REC_PAUSE_LIVE_WP = "rec_pause_live_wp"
    const val MUSIC = "music"
    const val CHARGING = "charging"
    const val NOTIFS = "notifs"
    const val CALLS = "calls"
    const val HIDE_TEXT = "hide_text"
    const val IDLE = "idle"
    const val HIDE_FULLSCREEN = "hide_fullscreen"
    const val HAPTICS = "haptics"
    const val SCALE = "scale"
    const val BLOCKED = "blocked_apps"
    const val TIMERS = "timers"
    const val TRANSFERS = "transfers"
    const val NAV = "nav"
    const val SYSTEM_POPS = "system_pops"
    const val OFFSET_X = "offset_x"
    const val OFFSET_Y = "offset_y"
    const val GLASS = "glass"
    const val ART_BACKDROP = "art_backdrop"
    const val LOW_POWER = "low_power"
    const val TORCH = "torch"
    const val CONNECTIVITY = "connectivity"
    const val CAM_X = "cam_x"
    const val CAM_Y = "cam_y"
    const val CAM_SIZE = "cam_size"
    /** A picture inside the island (landscape) and behind the notification center (portrait). */
    const val ISLAND_PIC = "island_pic"
    const val PANEL_PIC = "panel_pic"
    /** How dark the pictures are made so text stays readable, 0..90 %. */
    const val PIC_DIM = "pic_dim"
    /** Music bars follow the real sound (needs the microphone permission for Android's visualizer). */
    const val BEAT = "beat"
    /** Halo shows new notifications instead of Android's own pop-up banners. */
    const val TAKEOVER = "takeover"
    /**
     * "See messages in Do Not Disturb": the island still shows new messages
     * (silently) while DND is on. Sounds, vibration and Android's pop-ups
     * keep obeying DND. Off by default.
     */
    const val DND_PEEK = "dnd_peek"
    /** Off: the island steps out of the way when you take a screenshot with the buttons. */
    const val IN_SHOTS = "in_shots"

    // Fine sizing (percent of the standard size; 100 = how it always was).
    const val CAP_H = "cap_h"
    const val CAP_W = "cap_w"
    const val CARD_W = "card_w"

    // Each system moment on its own (all on by default; SYSTEM_POPS is the master switch).
    const val EV_RINGER = "ev_ringer"
    const val EV_DND = "ev_dnd"
    const val EV_BT = "ev_bt"
    const val EV_WIFI = "ev_wifi"
    const val EV_HOTSPOT = "ev_hotspot"
    const val EV_AIRPLANE = "ev_airplane"
    const val EV_SAVER = "ev_saver"
    const val EV_BATTERY = "ev_battery"
    const val EV_BUDS = "ev_buds"
    const val ALARMS = "alarms"
    /** One-time codes on the island, with a Copy button. */
    const val OTP = "otp"
    /** Rides and deliveries as live progress. */
    const val LIVE = "live_rides"
    /** How the island moves: 0 relaxed, 1 normal, 2 quick. */
    const val MOTION_SPEED = "motion_speed"
    /** How much it bounces: 0 subtle, 1 normal, 2 bouncy. */
    const val MOTION_BOUNCE = "motion_bounce"

    // The music player (Settings, Music player).
    /** The card takes the album's colour. */
    const val MP_TINT = "mp_tint"
    /** Waves in the album's colour roll along the bottom. */
    const val MP_AMBIENT = "mp_ambient"
    /** Samsung's wave scrubber (hills over the played part). */
    const val MP_WAVY = "mp_wavy"
    /** The app's own extra buttons (like, shuffle, repeat…). */
    const val MP_EXTRAS = "mp_extras"
    /** Which headphones or speaker it's playing on. */
    const val MP_DEVICE = "mp_device"

    /** Wrong PIN, pattern or fingerprint: the island shakes no, like an iPhone. */
    const val LOCK_SHAKE = "lock_shake"

    fun picFile(c: Context, key: String): java.io.File = java.io.File(c.filesDir, "$key.jpg")

    fun picKindKey(key: String): String = "${key}_kind"

    fun picPathKey(key: String): String = "${key}_path"

    fun mediaFile(c: Context, key: String, ext: String, stamp: Long = 0L): java.io.File =
        if (stamp > 0L) java.io.File(c.filesDir, "${key}_${stamp}.$ext") else java.io.File(c.filesDir, "$key.$ext")

    fun picKind(c: Context, key: String): MediaKind =
        MediaKind.fromPref(get(c).getString(picKindKey(key), null))

    fun clearLiveMedia(c: Context, key: String, keepName: String? = null) {
        val p = get(c)
        p.getString(picPathKey(key), null)?.let { name ->
            if (name != keepName) {
                try {
                    java.io.File(c.filesDir, name).delete()
                } catch (_: Throwable) {
                }
            }
        }
        try {
            c.filesDir.listFiles()?.forEach { f ->
                val n = f.name
                if (n != keepName && n.startsWith("${key}_") && (n.endsWith(".mp4") || n.endsWith(".gif") || n.endsWith(".webp"))) {
                    f.delete()
                }
            }
        } catch (_: Throwable) {
        }
        for (ext in listOf("mp4", "gif", "webp")) {
            val legacy = mediaFile(c, key, ext)
            if (legacy.name != keepName) {
                try {
                    legacy.delete()
                } catch (_: Throwable) {
                }
            }
        }
        if (keepName == null) {
            p.edit().remove(picKindKey(key)).remove(picPathKey(key)).apply()
        }
    }

    /** Banking and OTP apps stay off the island unless the user turns them on. */
    val DEFAULT_BLOCKED = setOf(
        "com.gtbank.gtworldv1",
        "com.kudabank.app",
        "team.opay.pay",
        "com.transsnet.palmpay",
        "android",
        "com.android.systemui",
        "com.samsung.android.app.smartcapture",
    )

    fun get(c: Context): SharedPreferences = c.getSharedPreferences("halo", Context.MODE_PRIVATE)

    fun blocked(c: Context): Set<String> = get(c).getStringSet(BLOCKED, null) ?: DEFAULT_BLOCKED
}

/**
 * Halo's palette: white and greys everywhere. Green is kept for charging and
 * answering a call, red for hanging up; the old colours below remain only for
 * the few places that need them.
 */
object Colors {
    /** Main tone: icons, values, bars, rings. */
    const val INK = 0xFFFFFFFF.toInt()
    /** Secondary tone: values beside an icon, captions. */
    const val SILVER = 0xFFC9C9CE.toInt()
    const val GREY = 0xFF8E8E93.toInt()
    /** Chips and placeholders on black. */
    const val GRAPHITE = 0xFF2A2A2D.toInt()
    const val CARD = 0xFF161618.toInt()
    const val ACCENT_DEFAULT = 0xFFFF6B9A.toInt()
    const val GREEN = 0xFF34C759.toInt()
    const val RED = 0xFFFF453A.toInt()
    const val BLUE = 0xFF3E91FF.toInt()
    const val PINK = 0xFFFF6B9A.toInt()
    const val ORANGE = 0xFFFF9F0A.toInt()
    const val PURPLE = 0xFFAF8CFF.toInt()
    const val LAVENDER = 0xFFB9C3FF.toInt()
    const val YELLOW = 0xFFFFD60A.toInt()
}
