package com.lonerxone.halo

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Real-sample verification for [EventRegistry] and [LiveStatus].
 *
 * Ensures every compact status event maps deterministically through one registry
 * to one icon and animation, real Android samples (gallery delete, file move,
 * APK install, download, food order, ride, call, timer) classify accurately,
 * and unknown events always resolve to the neutral icon (never guessing delivery,
 * ride, call, timer, or download).
 */
class EventRegistryTest {

    // -------------------------------------------------------------------------
    // 1. Gallery delete (Samsung Gallery, Google Photos, My Files trash)
    // -------------------------------------------------------------------------

    @Test
    fun samsungGalleryDeletePreparing_neverShowsDeliveryTracker() {
        val sample = NotificationSample(
            packageName = "com.sec.android.gallery3d",
            isOngoing = true,
            hasProgressBar = true,
            isIndeterminate = true,
            progress = -1f,
            title = "Preparing...",
            text = "",
            actionTitles = listOf("Cancel"),
        )
        val type = EventRegistry.classifyNotification(sample)
        assertEquals(HaloEventType.PREPARING, type)
        assertEquals(StatusIconKind.PREPARING, EventRegistry.specFor(type).icon)
        assertNull(LiveStatus.read(sample.packageName, sample.title, sample.text, sample.isOngoing, hasProgress = true))
    }

    @Test
    fun samsungGalleryDeleteProgress_showsDeletingIcon() {
        val sample = NotificationSample(
            packageName = "com.sec.android.gallery3d",
            isOngoing = true,
            hasProgressBar = true,
            isIndeterminate = false,
            progress = 0.24f,
            title = "Deleting 12/50 items",
            text = "24%",
            actionTitles = listOf("Cancel"),
        )
        val type = EventRegistry.classifyNotification(sample)
        assertEquals(HaloEventType.GALLERY_DELETE, type)
        val spec = EventRegistry.specFor(type)
        assertEquals(StatusIconKind.DELETING, spec.icon)
        assertEquals(StatusAnimation.LID_DROP, spec.animation)
        assertEquals(Colors.RED, spec.color)
    }

    @Test
    fun googlePhotosMovingToTrash_showsDeletingIcon() {
        val sample = NotificationSample(
            packageName = "com.google.android.apps.photos",
            isOngoing = true,
            hasProgressBar = true,
            progress = 0.5f,
            title = "Moving to trash",
            text = "25 of 50 items",
        )
        assertEquals(HaloEventType.GALLERY_DELETE, EventRegistry.classifyNotification(sample))
    }

    @Test
    fun myFilesMovingToTrash_showsDeletingNotMoving() {
        val sample = NotificationSample(
            packageName = "com.sec.android.app.myfiles",
            isOngoing = true,
            hasProgressBar = true,
            progress = 0.35f,
            title = "Moving to Trash",
            text = "18/50",
            actionTitles = listOf("Cancel"),
        )
        assertEquals(HaloEventType.GALLERY_DELETE, EventRegistry.classifyNotification(sample))
    }

    // -------------------------------------------------------------------------
    // 2. File move / copy (Samsung My Files, Files by Google, DocumentsUI)
    // -------------------------------------------------------------------------

    @Test
    fun myFilesMove_showsFileMoveIcon() {
        val sample = NotificationSample(
            packageName = "com.sec.android.app.myfiles",
            isOngoing = true,
            hasProgressBar = true,
            progress = 0.62f,
            title = "Moving 24 files",
            text = "Internal storage to SD card",
            actionTitles = listOf("Cancel"),
        )
        val type = EventRegistry.classifyNotification(sample)
        assertEquals(HaloEventType.FILE_MOVE, type)
        assertEquals(StatusIconKind.MOVING, EventRegistry.specFor(type).icon)
    }

    @Test
    fun filesByGoogleCopy_showsFileMoveIcon() {
        val sample = NotificationSample(
            packageName = "com.google.android.apps.nbu.files",
            isOngoing = true,
            hasProgressBar = true,
            progress = 0.4f,
            title = "Copying 10 files",
            text = "40%",
        )
        assertEquals(HaloEventType.FILE_MOVE, EventRegistry.classifyNotification(sample))
    }

    // -------------------------------------------------------------------------
    // 3. APK install (Package Installers & Play Store)
    // -------------------------------------------------------------------------

    @Test
    fun samsungPackageInstaller_showsApkInstallIcon() {
        val sample = NotificationSample(
            packageName = "com.samsung.android.packageinstaller",
            isOngoing = true,
            hasProgressBar = true,
            isIndeterminate = true,
            title = "Halo",
            text = "Installing...",
        )
        val type = EventRegistry.classifyNotification(sample)
        assertEquals(HaloEventType.APK_INSTALL, type)
        val spec = EventRegistry.specFor(type)
        assertEquals(StatusIconKind.INSTALLING, spec.icon)
        assertEquals(StatusAnimation.RING_FILL, spec.animation)
    }

    @Test
    fun googlePackageInstaller_showsApkInstallEvenWithoutEnglishWords() {
        val sample = NotificationSample(
            packageName = "com.google.android.packageinstaller",
            isOngoing = true,
            hasProgressBar = true,
            progress = 0.55f,
            title = "app-release.apk",
            text = "55%",
        )
        assertEquals(HaloEventType.APK_INSTALL, EventRegistry.classifyNotification(sample))
    }

    @Test
    fun playStoreInstallingApp_showsApkInstall() {
        val sample = NotificationSample(
            packageName = "com.android.vending",
            isOngoing = true,
            hasProgressBar = true,
            isIndeterminate = true,
            title = "Spotify",
            text = "Installing...",
        )
        assertEquals(HaloEventType.APK_INSTALL, EventRegistry.classifyNotification(sample))
    }

    // -------------------------------------------------------------------------
    // 4. Downloads (Chrome, Android DownloadManager, Siphon, paused, done)
    // -------------------------------------------------------------------------

    @Test
    fun chromeDownload_showsDownloadingIcon() {
        val sample = NotificationSample(
            packageName = "com.android.chrome",
            isOngoing = true,
            hasProgressBar = true,
            progress = 0.45f,
            title = "clip_1080p.mp4",
            text = "12 MB / 26 MB",
            actionTitles = listOf("Pause", "Cancel"),
        )
        val type = EventRegistry.classifyNotification(sample)
        assertEquals(HaloEventType.DOWNLOAD, type)
        val spec = EventRegistry.specFor(type)
        assertEquals(StatusIconKind.DOWNLOADING, spec.icon)
        assertEquals(StatusAnimation.DROP_IN, spec.animation)
    }

    @Test
    fun siphonDownloadPausedAndDone_mapsToPausedAndDone() {
        val paused = NotificationSample(
            packageName = "com.lonerxone.siphon",
            isOngoing = false,
            hasProgressBar = true,
            isPaused = true,
            progress = 0.39f,
            title = "Raya edit",
            text = "Paused",
            actionTitles = listOf("Resume", "Cancel"),
        )
        assertEquals(HaloEventType.PAUSED, EventRegistry.classifyNotification(paused))
        assertEquals(StatusIconKind.PAUSED, EventRegistry.specFor(HaloEventType.PAUSED).icon)

        val done = paused.copy(isPaused = false, isDone = true, progress = 1f)
        assertEquals(HaloEventType.DONE, EventRegistry.classifyNotification(done))
        assertEquals(StatusIconKind.DONE, EventRegistry.specFor(HaloEventType.DONE).icon)
    }

    @Test
    fun downloadManagerFile_showsDownloadingIcon() {
        val sample = NotificationSample(
            packageName = "com.android.providers.downloads",
            isOngoing = true,
            hasProgressBar = true,
            progress = 0.7f,
            title = "halo-release.apk",
            text = "70%",
        )
        assertEquals(HaloEventType.DOWNLOAD, EventRegistry.classifyNotification(sample))
    }

    // -------------------------------------------------------------------------
    // 5. Food orders (Chowdeck, Uber Eats, Glovo)
    // -------------------------------------------------------------------------

    @Test
    fun chowdeckOrderPreparing_showsFoodOrderDelivery() {
        val sample = NotificationSample(
            packageName = "com.chowdeck.customer",
            isOngoing = true,
            hasProgressBar = false,
            title = "Order preparing",
            text = "Kitchen is preparing your order · 18 mins",
        )
        val type = EventRegistry.classifyNotification(sample)
        assertEquals(HaloEventType.FOOD_ORDER, type)
        assertEquals(StatusIconKind.DELIVERY, EventRegistry.specFor(type).icon)
        val live = LiveStatus.read(sample.packageName, sample.title, sample.text, sample.isOngoing, hasProgress = false)
        assertNotNull(live)
        assertEquals(1, live!!.stage)
        assertEquals(18, live.etaMin)
        assertEquals(false, live.ride)
    }

    @Test
    fun uberEatsOnTheWay_showsFoodOrderDelivery() {
        val sample = NotificationSample(
            packageName = "com.ubercab.eats",
            isOngoing = true,
            hasProgressBar = false,
            title = "Courier is on the way",
            text = "Arriving in 7 mins",
        )
        assertEquals(HaloEventType.FOOD_ORDER, EventRegistry.classifyNotification(sample))
    }

    @Test
    fun foodPromoNotification_isNotLiveOrder() {
        val sample = NotificationSample(
            packageName = "com.glovo",
            isOngoing = false,
            hasProgressBar = false,
            title = "50% off tonight!",
            text = "Free delivery in 20 mins on your next order",
        )
        assertEquals(HaloEventType.UNKNOWN, EventRegistry.classifyNotification(sample))
    }

    // -------------------------------------------------------------------------
    // 6. Rides (Bolt, Uber, inDrive)
    // -------------------------------------------------------------------------

    @Test
    fun boltRideArriving_showsRideIcon() {
        val sample = NotificationSample(
            packageName = "ee.mtakso.client",
            isOngoing = true,
            hasProgressBar = false,
            title = "Driver is on the way",
            text = "Toyota Corolla · 3 mins away",
        )
        val type = EventRegistry.classifyNotification(sample)
        assertEquals(HaloEventType.RIDE, type)
        assertEquals(StatusIconKind.RIDE, EventRegistry.specFor(type).icon)
        val live = LiveStatus.read(sample.packageName, sample.title, sample.text, sample.isOngoing, hasProgress = false)
        assertNotNull(live)
        assertEquals(true, live!!.ride)
        assertEquals(3, live.etaMin)
    }

    @Test
    fun uberRideDriverAssigned_showsRideIcon() {
        val sample = NotificationSample(
            packageName = "com.ubercab",
            isOngoing = true,
            hasProgressBar = false,
            title = "Driver found",
            text = "Arriving in 4 minutes",
        )
        assertEquals(HaloEventType.RIDE, EventRegistry.classifyNotification(sample))
    }

    // -------------------------------------------------------------------------
    // 7. Calls (Incoming ringing & active call via CATEGORY_CALL only)
    // -------------------------------------------------------------------------

    @Test
    fun incomingDialerCall_showsCallRinging() {
        val sample = NotificationSample(
            packageName = "com.samsung.android.incallui",
            category = EventRegistry.CATEGORY_CALL,
            isOngoing = true,
            hasFullScreenIntent = true,
            title = "Mom",
            text = "Incoming call",
            actionTitles = listOf("Decline", "Answer"),
        )
        val type = EventRegistry.classifyNotification(sample)
        assertEquals(HaloEventType.CALL_RINGING, type)
        assertEquals(StatusIconKind.RINGING, EventRegistry.specFor(type).icon)
    }

    @Test
    fun activeWhatsAppCall_showsCallActive() {
        val sample = NotificationSample(
            packageName = "com.whatsapp",
            category = EventRegistry.CATEGORY_CALL,
            isOngoing = true,
            hasChronometer = true,
            title = "Alex",
            text = "Ongoing voice call",
            actionTitles = listOf("Mute", "Hang up"),
        )
        val type = EventRegistry.classifyNotification(sample)
        assertEquals(HaloEventType.CALL_ACTIVE, type)
        assertEquals(StatusIconKind.CALL_ACTIVE, EventRegistry.specFor(type).icon)
    }

    // -------------------------------------------------------------------------
    // 8. Timers (Samsung Clock, Google Clock)
    // -------------------------------------------------------------------------

    @Test
    fun samsungClockTimer_showsTimerIcon() {
        val sample = NotificationSample(
            packageName = "com.sec.android.app.clockpackage",
            category = "status",
            isOngoing = true,
            hasChronometer = true,
            title = "Timer",
            text = "04:59",
            actionTitles = listOf("Pause", "Cancel"),
        )
        val type = EventRegistry.classifyNotification(sample)
        assertEquals(HaloEventType.TIMER, type)
        assertEquals(StatusIconKind.TIMER, EventRegistry.specFor(type).icon)
    }

    @Test
    fun googleClockStopwatch_showsTimerIcon() {
        val sample = NotificationSample(
            packageName = "com.google.android.deskclock",
            isOngoing = true,
            hasChronometer = true,
            title = "Stopwatch",
            text = "00:42",
            actionTitles = listOf("Pause", "Lap"),
        )
        assertEquals(HaloEventType.TIMER, EventRegistry.classifyNotification(sample))
    }

    // -------------------------------------------------------------------------
    // 9. Unknown / misleading events MUST stay NEUTRAL (never guessed!)
    // -------------------------------------------------------------------------

    @Test
    fun unknownAppWithDeliveryWords_neverGuessesDelivery() {
        val sample = NotificationSample(
            packageName = "com.random.notesapp",
            isOngoing = true,
            hasProgressBar = false,
            title = "Order preparing",
            text = "Courier driver is 5 mins away",
        )
        val type = EventRegistry.classifyNotification(sample)
        assertEquals(HaloEventType.UNKNOWN, type)
        assertEquals(StatusIconKind.NEUTRAL, EventRegistry.specFor(type).icon)
        assertNull(LiveStatus.read(sample.packageName, sample.title, sample.text, sample.isOngoing, hasProgress = false))
    }

    @Test
    fun unknownAppWithCallWordsWithoutCallCategory_neverGuessesCall() {
        val sample = NotificationSample(
            packageName = "com.random.chatapp",
            category = "msg",
            isOngoing = true,
            title = "Incoming call",
            text = "Call me back when free",
            actionTitles = listOf("Answer", "Decline"),
        )
        assertEquals(HaloEventType.UNKNOWN, EventRegistry.classifyNotification(sample))
    }

    @Test
    fun unknownAppWithDownloadWordsWithoutProgressFlag_neverGuessesDownload() {
        val sample = NotificationSample(
            packageName = "com.random.news",
            isOngoing = true,
            hasProgressBar = false,
            title = "Downloading latest issue",
            text = "Tap to read",
        )
        assertEquals(HaloEventType.UNKNOWN, EventRegistry.classifyNotification(sample))
    }

    @Test
    fun unknownAppWithProgressBar_getsNeutralNotDownloadOrDelivery() {
        val sample = NotificationSample(
            packageName = "com.unknown.mysterytool",
            isOngoing = true,
            hasProgressBar = true,
            progress = 0.4f,
            title = "Preparing workspace",
            text = "40%",
        )
        val type = EventRegistry.classifyNotification(sample)
        assertEquals(HaloEventType.UNKNOWN, type)
        assertEquals(StatusIconKind.NEUTRAL, EventRegistry.specFor(type).icon)
        assertNotEquals(HaloEventType.DOWNLOAD, type)
        assertNotEquals(HaloEventType.FOOD_ORDER, type)
    }

    @Test
    fun nonClockAppWithClockInPackageName_neverMatchesTimer() {
        val sample = NotificationSample(
            packageName = "com.vendor.overclocktool",
            isOngoing = true,
            title = "CPU monitor",
            text = "Running",
        )
        assertEquals(HaloEventType.UNKNOWN, EventRegistry.classifyNotification(sample))
    }

    // -------------------------------------------------------------------------
    // 10. Registry completeness & consistency
    // -------------------------------------------------------------------------

    @Test
    fun everyEventTypeHasValidSpecInRegistry() {
        for (type in HaloEventType.values()) {
            val spec = EventRegistry.specFor(type)
            assertEquals(type, spec.type)
            assertTrue("Label must not be blank for $type", spec.label.isNotBlank())
        }
        assertEquals(StatusIconKind.NEUTRAL, EventRegistry.specFor(HaloEventType.UNKNOWN).icon)
    }
}
