package com.lonerxone.halo

/**
 * Unified set of compact pill status icons drawn on a single 24x24 vector grid
 * with identical stroke weight (2.0u), rounded caps and joins, consistent 2.5u
 * padding, and Halo's colour tokens. Zero emojis, zero mixed styles.
 */
enum class StatusIconKind {
    CHARGING,
    BATTERY_FULL,
    BATTERY_LOW,
    CONNECTED,
    DISCONNECTED,
    HOTSPOT,
    WIFI_ON,
    WIFI_OFF,
    BLUETOOTH,
    HEADPHONES,
    DND,
    AIRPLANE,
    POWER_SAVER,
    DOWNLOADING,
    UPLOADING,
    INSTALLING,
    PREPARING,
    DELETING,
    MOVING,
    COPIED,
    SAVED,
    DONE,
    FAILED,
    SCAN,
    RECORDING,
    PAUSED,
    RINGING,
    CALL_ACTIVE,
    SILENT,
    VIBRATE,
    TIMER,
    FLASHLIGHT,
    DELIVERY,
    RIDE,
    NAVIGATION,
    NEUTRAL,
}

/** Signature motion style owned by each registered icon in [EventRegistry]. */
enum class StatusAnimation {
    FILL_UP,
    POP,
    BLINK,
    SNAP_IN,
    SNAP_OUT,
    RADIATE,
    ARC_BUILD,
    SLASH_DRAW,
    PULSE,
    ROCK,
    GLIDE,
    SWAY,
    DROP_IN,
    RISE_OUT,
    RING_FILL,
    DOTS_PULSE,
    LID_DROP,
    SHEET_SLIDE,
    ARROW_TO_TICK,
    TICK_DRAW,
    CROSS_SHAKE,
    SCAN_SWEEP,
    BREATHE,
    STILL,
    SWING,
    BUZZ,
    HAND_SWEEP,
    BOB,
}

/**
 * Every distinct event type that Halo renders on the compact pill.
 * Unknown or unrecognized events ALWAYS map to [UNKNOWN] (never guessed).
 */
enum class HaloEventType {
    // System broadcasts and toggles
    CHARGING,
    BATTERY_FULL,
    BATTERY_LOW,
    DEVICE_CONNECTED,
    DEVICE_DISCONNECTED,
    WIFI_CONNECTED,
    WIFI_DISCONNECTED,
    HOTSPOT_ON,
    HOTSPOT_OFF,
    BLUETOOTH_ON,
    BLUETOOTH_OFF,
    DND_ON,
    DND_OFF,
    AIRPLANE_ON,
    AIRPLANE_OFF,
    POWER_SAVER_ON,
    POWER_SAVER_OFF,
    BUDS_BATTERY,
    RINGER_NORMAL,
    RINGER_SILENT,
    RINGER_VIBRATE,
    FLASHLIGHT_ON,

    // Live activities
    CALL_RINGING,
    CALL_ACTIVE,
    TIMER,
    RECORDING,
    RECORDING_PAUSED,
    SIPHON_SCAN,
    SIPHON_SEND,
    FOOD_ORDER,
    RIDE,
    NAVIGATION,

    // Progress-flagged transfers
    DOWNLOAD,
    UPLOAD,
    APK_INSTALL,
    GALLERY_DELETE,
    FILE_MOVE,
    PREPARING,
    PAUSED,

    // Outcomes and neutral fallback
    COPIED,
    SAVED,
    DONE,
    FAILED,
    UNKNOWN,
}

/** Single registry entry binding one [HaloEventType] to one icon, animation, colour, and label. */
data class EventSpec(
    val type: HaloEventType,
    val icon: StatusIconKind,
    val animation: StatusAnimation,
    val color: Int,
    val label: String,
)

/**
 * Pure-Kotlin snapshot of an Android notification's real metadata signals
 * (package name, category, ongoing flag, progress bar flag, actions, text).
 */
data class NotificationSample(
    val packageName: String,
    val category: String? = null,
    val isOngoing: Boolean = false,
    val isGroupSummary: Boolean = false,
    val hasProgressBar: Boolean = false,
    val isIndeterminate: Boolean = false,
    val progress: Float = -1f,
    val isPaused: Boolean = false,
    val isDone: Boolean = false,
    val hasChronometer: Boolean = false,
    val hasFullScreenIntent: Boolean = false,
    val title: String = "",
    val text: String = "",
    val actionTitles: List<String> = emptyList(),
)

/**
 * Single authoritative registry mapping every Halo event to exactly one icon
 * and animation, and classifying notifications strictly from real OS signals
 * (broadcasts, notification category, progress flags, and known packages).
 *
 * Unknown events ALWAYS resolve to [HaloEventType.UNKNOWN] ([StatusIconKind.NEUTRAL]):
 * Halo never guesses delivery, ride, call, timer, or download from loose words.
 */
object EventRegistry {

    const val CATEGORY_CALL = "call"
    const val CATEGORY_ALARM = "alarm"

    val CLOCK_PACKAGES = setOf(
        "com.sec.android.app.clockpackage",
        "com.google.android.deskclock",
        "com.android.deskclock",
        "com.oneplus.deskclock",
        "com.miui.clock",
        "com.coloros.alarmclock",
        "com.oplus.alarmclock",
        "com.huawei.deskclock",
        "com.motorola.timeweatherwidget",
        "com.asus.deskclock",
        "com.sonyericsson.organizer",
    )

    val SCREEN_RECORDER_PACKAGES = setOf(
        "com.samsung.android.app.smartcapture",
        "com.google.android.apps.screenrecorder",
        "com.miui.screenrecorder",
        "com.oplus.screenrecorder",
        "com.coloros.screenrecorder",
        "com.oneplus.screenrecorder",
        "com.hecorat.screenrecorder.free",
        "com.kimcy929.screenrecorder",
    )

    val NAV_PACKAGES = setOf(
        "com.google.android.apps.maps",
        "com.waze",
    )

    val INSTALLER_PACKAGES = setOf(
        "com.android.packageinstaller",
        "com.google.android.packageinstaller",
        "com.samsung.android.packageinstaller",
        "com.miui.packageinstaller",
        "com.oplus.packageinstaller",
        "com.coloros.packageinstaller",
        "com.huawei.appmarket",
        "com.android.shell",
    )

    val APP_STORE_PACKAGES = setOf(
        "com.android.vending",
        "com.sec.android.app.samsungapps",
        "org.fdroid.fdroid",
        "com.aurora.store",
        "com.looker.droidify",
        "com.apkpure.aegon",
    )

    val GALLERY_PACKAGES = setOf(
        "com.sec.android.gallery3d",
        "com.google.android.apps.photos",
        "com.miui.gallery",
        "com.oneplus.gallery",
        "com.coloros.gallery3d",
        "com.oplus.gallery",
        "com.android.gallery3d",
        "com.vivo.gallery",
        "com.huawei.photos",
        "com.simplemobiletools.gallery.pro",
        "org.fossify.gallery",
    )

    val FILE_MANAGER_PACKAGES = setOf(
        "com.sec.android.app.myfiles",
        "com.google.android.apps.nbu.files",
        "com.android.documentsui",
        "com.google.android.documentsui",
        "com.mi.android.globalFileexplorer",
        "com.oneplus.filemanager",
        "com.coloros.filemanager",
        "com.oplus.filemanager",
        "com.huawei.filemanager",
        "pl.solidexplorer2",
        "com.mixplorer",
        "com.mixplorer.silver",
        "com.alphainventor.filemanager",
        "com.cxinventor.file.explorer",
        "com.lonelycatgames.Xplore",
        "com.estrongs.android.pop",
        "org.fossify.filemanager",
    )

    val DOWNLOADER_PACKAGES = setOf(
        "com.android.providers.downloads",
        "com.lonerxone.siphon",
        "com.android.chrome",
        "com.chrome.beta",
        "com.chrome.dev",
        "com.sec.android.app.sbrowser",
        "org.mozilla.firefox",
        "org.mozilla.fenix",
        "com.brave.browser",
        "com.opera.browser",
        "com.opera.mini.native",
        "com.microsoft.emmx",
        "com.vivaldi.browser",
        "com.duckduckgo.mobile.android",
        "com.kiwibrowser.browser",
        "com.dv.adm",
        "com.junkfood.seal",
        "com.deniscerri.ytdl",
        "org.telegram.messenger",
        "org.telegram.messenger.web",
        "com.whatsapp",
        "com.whatsapp.w4b",
        "com.discord",
        "com.google.android.apps.docs",
        "com.dropbox.android",
        "com.microsoft.skydrive",
        "mega.privacy.android.app",
        "com.spotify.music",
        "com.google.android.youtube",
    )

    val RIDE_PACKAGES = setOf(
        "ee.mtakso.client",
        "com.ubercab",
        "sinet.startup.inDriver",
        "me.lyft.android",
        "com.careem.acma",
        "com.grabtaxi.passenger",
        "com.gojek.app",
    )

    val FOOD_DELIVERY_PACKAGES = setOf(
        "com.bolt.deliveryclient",
        "com.ubercab.eats",
        "com.glovo",
        "com.chowdeck.app",
        "com.chowdeck.customer",
        "com.jumia.android",
        "com.jumia.food",
        "com.deliveroo.orderapp",
        "com.dd.doordash",
        "com.grubhub.android",
        "in.swiggy.android",
        "com.application.zomato",
        "com.amazon.mShop.android.shopping",
        "com.global.foodpanda.android",
        "com.talabat",
        "com.instacart.client",
        "com.wolt.android",
    )

    private val DELETE_ACTION = Regex(
        "\\b(delet(e|ing|ed)|remov(e|ing|ed)|trash(ing)?|emptying trash|moving to (the )?(trash|recycle bin|bin)|recycle bin)\\b",
        RegexOption.IGNORE_CASE,
    )
    private val MOVE_ACTION = Regex(
        "\\b(mov(e|ing)|copy(ing)?|transferring|extract(ing)?|compress(ing)?|zipping)\\b",
        RegexOption.IGNORE_CASE,
    )
    private val UPLOAD_ACTION = Regex(
        "\\b(upload(ing)?|sending|backing up|syncing to cloud)\\b",
        RegexOption.IGNORE_CASE,
    )
    private val INSTALL_ACTION = Regex(
        "\\b(install(ing)?|updating|verifying app)\\b",
        RegexOption.IGNORE_CASE,
    )
    private val PREPARING_ACTION = Regex(
        "\\b(prepar(e|ing)|waiting|pending|queued|starting|checking)\\b",
        RegexOption.IGNORE_CASE,
    )

    fun isClockPackage(pkg: String): Boolean = pkg in CLOCK_PACKAGES

    fun isScreenRecorder(pkg: String, title: String, text: String): Boolean {
        val words = "$title $text".lowercase()
        if (words.contains("saved") || words.contains("finished")) return false
        if (pkg in SCREEN_RECORDER_PACKAGES) return true
        return pkg == "com.android.systemui" &&
            (words.contains("screen record") || words.contains("recording screen") || words.contains("recording your screen"))
    }

    /** Single source of truth: every [HaloEventType] maps to exactly one [EventSpec]. */
    fun specFor(type: HaloEventType): EventSpec = when (type) {
        HaloEventType.CHARGING -> EventSpec(type, StatusIconKind.CHARGING, StatusAnimation.FILL_UP, Colors.GREEN, "Charging")
        HaloEventType.BATTERY_FULL -> EventSpec(type, StatusIconKind.BATTERY_FULL, StatusAnimation.POP, Colors.GREEN, "Battery full")
        HaloEventType.BATTERY_LOW -> EventSpec(type, StatusIconKind.BATTERY_LOW, StatusAnimation.BLINK, Colors.RED, "Low battery")
        HaloEventType.DEVICE_CONNECTED -> EventSpec(type, StatusIconKind.CONNECTED, StatusAnimation.SNAP_IN, Colors.GREEN, "Connected")
        HaloEventType.DEVICE_DISCONNECTED -> EventSpec(type, StatusIconKind.DISCONNECTED, StatusAnimation.SNAP_OUT, Colors.SILVER, "Disconnected")
        HaloEventType.WIFI_CONNECTED -> EventSpec(type, StatusIconKind.WIFI_ON, StatusAnimation.ARC_BUILD, Colors.BLUE, "WiFi connected")
        HaloEventType.WIFI_DISCONNECTED -> EventSpec(type, StatusIconKind.WIFI_OFF, StatusAnimation.SLASH_DRAW, Colors.SILVER, "WiFi disconnected")
        HaloEventType.HOTSPOT_ON -> EventSpec(type, StatusIconKind.HOTSPOT, StatusAnimation.RADIATE, Colors.GREEN, "Hotspot on")
        HaloEventType.HOTSPOT_OFF -> EventSpec(type, StatusIconKind.HOTSPOT, StatusAnimation.STILL, Colors.SILVER, "Hotspot off")
        HaloEventType.BLUETOOTH_ON -> EventSpec(type, StatusIconKind.BLUETOOTH, StatusAnimation.PULSE, Colors.BLUE, "Bluetooth on")
        HaloEventType.BLUETOOTH_OFF -> EventSpec(type, StatusIconKind.BLUETOOTH, StatusAnimation.STILL, Colors.SILVER, "Bluetooth off")
        HaloEventType.DND_ON -> EventSpec(type, StatusIconKind.DND, StatusAnimation.ROCK, Colors.PURPLE, "Do Not Disturb on")
        HaloEventType.DND_OFF -> EventSpec(type, StatusIconKind.DND, StatusAnimation.STILL, Colors.SILVER, "Do Not Disturb off")
        HaloEventType.AIRPLANE_ON -> EventSpec(type, StatusIconKind.AIRPLANE, StatusAnimation.GLIDE, Colors.ORANGE, "Airplane mode on")
        HaloEventType.AIRPLANE_OFF -> EventSpec(type, StatusIconKind.AIRPLANE, StatusAnimation.STILL, Colors.SILVER, "Airplane mode off")
        HaloEventType.POWER_SAVER_ON -> EventSpec(type, StatusIconKind.POWER_SAVER, StatusAnimation.SWAY, Colors.YELLOW, "Power saving on")
        HaloEventType.POWER_SAVER_OFF -> EventSpec(type, StatusIconKind.POWER_SAVER, StatusAnimation.STILL, Colors.SILVER, "Power saving off")
        HaloEventType.BUDS_BATTERY -> EventSpec(type, StatusIconKind.HEADPHONES, StatusAnimation.POP, Colors.INK, "Earbuds battery")
        HaloEventType.RINGER_NORMAL -> EventSpec(type, StatusIconKind.RINGING, StatusAnimation.SWING, Colors.INK, "Ring")
        HaloEventType.RINGER_SILENT -> EventSpec(type, StatusIconKind.SILENT, StatusAnimation.SLASH_DRAW, Colors.RED, "Silent")
        HaloEventType.RINGER_VIBRATE -> EventSpec(type, StatusIconKind.VIBRATE, StatusAnimation.BUZZ, Colors.PURPLE, "Vibrate")
        HaloEventType.FLASHLIGHT_ON -> EventSpec(type, StatusIconKind.FLASHLIGHT, StatusAnimation.PULSE, Colors.INK, "Flashlight on")

        HaloEventType.CALL_RINGING -> EventSpec(type, StatusIconKind.RINGING, StatusAnimation.SWING, Colors.GREEN, "Incoming call")
        HaloEventType.CALL_ACTIVE -> EventSpec(type, StatusIconKind.CALL_ACTIVE, StatusAnimation.PULSE, Colors.GREEN, "On call")
        HaloEventType.TIMER -> EventSpec(type, StatusIconKind.TIMER, StatusAnimation.HAND_SWEEP, Colors.ORANGE, "Timer")
        HaloEventType.RECORDING -> EventSpec(type, StatusIconKind.RECORDING, StatusAnimation.BREATHE, Colors.RED, "Recording")
        HaloEventType.RECORDING_PAUSED -> EventSpec(type, StatusIconKind.PAUSED, StatusAnimation.STILL, Colors.SILVER, "Recording paused")
        HaloEventType.SIPHON_SCAN -> EventSpec(type, StatusIconKind.SCAN, StatusAnimation.SCAN_SWEEP, Colors.INK, "Scanning link")
        HaloEventType.SIPHON_SEND -> EventSpec(type, StatusIconKind.UPLOADING, StatusAnimation.RISE_OUT, Colors.GREEN, "Starting download")
        HaloEventType.FOOD_ORDER -> EventSpec(type, StatusIconKind.DELIVERY, StatusAnimation.BOB, Colors.INK, "Food order")
        HaloEventType.RIDE -> EventSpec(type, StatusIconKind.RIDE, StatusAnimation.BOB, Colors.INK, "Ride")
        HaloEventType.NAVIGATION -> EventSpec(type, StatusIconKind.NAVIGATION, StatusAnimation.GLIDE, Colors.INK, "Navigation")

        HaloEventType.DOWNLOAD -> EventSpec(type, StatusIconKind.DOWNLOADING, StatusAnimation.DROP_IN, Colors.INK, "Downloading")
        HaloEventType.UPLOAD -> EventSpec(type, StatusIconKind.UPLOADING, StatusAnimation.RISE_OUT, Colors.GREEN, "Uploading")
        HaloEventType.APK_INSTALL -> EventSpec(type, StatusIconKind.INSTALLING, StatusAnimation.RING_FILL, Colors.INK, "Installing")
        HaloEventType.GALLERY_DELETE -> EventSpec(type, StatusIconKind.DELETING, StatusAnimation.LID_DROP, Colors.RED, "Deleting")
        HaloEventType.FILE_MOVE -> EventSpec(type, StatusIconKind.MOVING, StatusAnimation.GLIDE, Colors.INK, "Moving")
        HaloEventType.PREPARING -> EventSpec(type, StatusIconKind.PREPARING, StatusAnimation.DOTS_PULSE, Colors.INK, "Preparing")
        HaloEventType.PAUSED -> EventSpec(type, StatusIconKind.PAUSED, StatusAnimation.STILL, Colors.SILVER, "Paused")

        HaloEventType.COPIED -> EventSpec(type, StatusIconKind.COPIED, StatusAnimation.SHEET_SLIDE, Colors.INK, "Copied")
        HaloEventType.SAVED -> EventSpec(type, StatusIconKind.SAVED, StatusAnimation.ARROW_TO_TICK, Colors.GREEN, "Saved")
        HaloEventType.DONE -> EventSpec(type, StatusIconKind.DONE, StatusAnimation.TICK_DRAW, Colors.GREEN, "Done")
        HaloEventType.FAILED -> EventSpec(type, StatusIconKind.FAILED, StatusAnimation.CROSS_SHAKE, Colors.RED, "Failed")
        HaloEventType.UNKNOWN -> EventSpec(type, StatusIconKind.NEUTRAL, StatusAnimation.PULSE, Colors.INK, "Activity")
    }

    /** Resolves active, paused, or done display type for an existing transfer. */
    fun transferDisplayType(baseType: HaloEventType, paused: Boolean, done: Boolean): HaloEventType = when {
        done -> HaloEventType.DONE
        paused -> HaloEventType.PAUSED
        else -> baseType
    }

    /**
     * Classifies a notification strictly from real OS signals (category, ongoing
     * flag, progress flag, actions, and known package registries).
     * Never guesses delivery, ride, call, timer, or download for unknown apps.
     */
    fun classifyNotification(sample: NotificationSample): HaloEventType {
        if (sample.isGroupSummary) return HaloEventType.UNKNOWN
        val pkg = sample.packageName
        val actionsLower = sample.actionTitles.map { it.lowercase() }

        // 1. Calls: strictly Notification.CATEGORY_CALL while ongoing.
        if (sample.category == CATEGORY_CALL && sample.isOngoing) {
            val hasAnswer = actionsLower.any { it.contains("answer") || it.contains("accept") }
            val inCall = actionsLower.any {
                it.contains("hang") || it.contains("end call") || it.contains("speaker") || it.contains("mute") || it.contains("hold")
            }
            val ringing = !sample.hasChronometer && !(inCall && !hasAnswer) &&
                (hasAnswer || sample.hasFullScreenIntent || sample.text.contains("incoming", ignoreCase = true))
            return if (ringing) HaloEventType.CALL_RINGING else HaloEventType.CALL_ACTIVE
        }

        // 2. Screen recording: strictly known screen-recorder packages (or System UI screen recorder).
        if (sample.isOngoing && isScreenRecorder(pkg, sample.title, sample.text)) {
            val hasResume = actionsLower.any { it.contains("resume") || it.contains("continue") }
            val hasPause = actionsLower.any { it.contains("pause") }
            return if (hasResume && !hasPause) HaloEventType.RECORDING_PAUSED else HaloEventType.RECORDING
        }

        // 3. Navigation: strictly known navigation apps while ongoing.
        if (sample.isOngoing && pkg in NAV_PACKAGES) {
            return HaloEventType.NAVIGATION
        }

        // 4. Timers and stopwatches: strictly known clock apps, ongoing, non-alarm category.
        if (sample.isOngoing && pkg in CLOCK_PACKAGES && sample.category != CATEGORY_ALARM) {
            return HaloEventType.TIMER
        }

        // 5. Known ride and food delivery apps (only without a progress bar).
        if (!sample.hasProgressBar && pkg in LiveStatus.KNOWN) {
            val live = LiveStatus.read(pkg, sample.title, sample.text, sample.isOngoing, hasProgress = false)
            if (live != null) {
                return if (live.ride) HaloEventType.RIDE else HaloEventType.FOOD_ORDER
            }
        }

        // 6. Progress-flagged transfers: strictly require a real progress bar flag.
        if (sample.hasProgressBar && (sample.isOngoing || sample.isPaused || sample.isDone)) {
            return classifyProgressTransfer(sample)
        }

        // 7. Unknown event: always neutral, never guessed.
        return HaloEventType.UNKNOWN
    }

    /** Classifies a real progress-flagged notification strictly by known package family and state. */
    fun classifyProgressTransfer(sample: NotificationSample): HaloEventType {
        if (sample.isDone) return HaloEventType.DONE
        if (sample.isPaused) return HaloEventType.PAUSED
        val pkg = sample.packageName
        val combined = "${sample.title} ${sample.text}".trim()

        if (pkg in INSTALLER_PACKAGES) {
            return HaloEventType.APK_INSTALL
        }

        if (pkg in APP_STORE_PACKAGES) {
            return when {
                INSTALL_ACTION.containsMatchIn(combined) -> HaloEventType.APK_INSTALL
                sample.isIndeterminate && PREPARING_ACTION.containsMatchIn(combined) -> HaloEventType.PREPARING
                else -> HaloEventType.DOWNLOAD
            }
        }

        if (pkg in GALLERY_PACKAGES || pkg in FILE_MANAGER_PACKAGES) {
            return when {
                DELETE_ACTION.containsMatchIn(combined) -> HaloEventType.GALLERY_DELETE
                MOVE_ACTION.containsMatchIn(combined) -> HaloEventType.FILE_MOVE
                sample.isIndeterminate || PREPARING_ACTION.containsMatchIn(combined) -> HaloEventType.PREPARING
                pkg in FILE_MANAGER_PACKAGES -> HaloEventType.FILE_MOVE
                else -> HaloEventType.UNKNOWN
            }
        }

        if (pkg in DOWNLOADER_PACKAGES) {
            return when {
                UPLOAD_ACTION.containsMatchIn(combined) -> HaloEventType.UPLOAD
                sample.isIndeterminate && PREPARING_ACTION.containsMatchIn(combined) -> HaloEventType.PREPARING
                else -> HaloEventType.DOWNLOAD
            }
        }

        // Unknown package with progress bar: keep neutral rather than guessing download/install/delivery.
        return HaloEventType.UNKNOWN
    }
}
