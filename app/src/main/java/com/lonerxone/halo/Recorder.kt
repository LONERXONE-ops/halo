package com.lonerxone.halo

import android.Manifest
import android.app.Activity
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioPlaybackCaptureConfiguration
import android.media.AudioRecord
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaExtractor
import android.media.MediaFormat
import android.media.MediaMuxer
import android.media.MediaRecorder
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.net.Uri
import android.os.Bundle
import android.os.Environment
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.Process
import android.os.StatFs
import android.os.SystemClock
import android.provider.MediaStore
import android.view.WindowManager
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.nio.ByteBuffer

/**
 * Invisible: asks for the microphone if the chosen sound needs it, then shows
 * Android's "Start recording?" dialog and hands the answer to [ScreenRecorder].
 */
class RecordActivity : Activity() {
    /** Ask for the capture once this screen is properly in front (onResume). */
    private var needCapture = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (savedInstanceState != null) return
        val audio = Prefs.get(this).getString(Prefs.REC_AUDIO, "device")
        if (audio != "none" && checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            requestPermissions(arrayOf(Manifest.permission.RECORD_AUDIO), REQ_MIC)
        } else {
            needCapture = true
        }
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        // Without the microphone permission the recording has no sound (the island says so).
        needCapture = true
    }

    override fun onResume() {
        super.onResume()
        if (!needCapture) return
        needCapture = false
        // Android only hands sound (microphone or phone sound) to a recorder
        // that started while Halo was on screen. So the recorder takes its
        // place in the foreground now, before Android's dialog, not later.
        val audio = Prefs.get(this).getString(Prefs.REC_AUDIO, "device")
        if (audio != "none" && checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED) {
            ScreenRecorder.prime(this)
        }
        askCapture()
    }

    private fun askCapture() {
        val mpm = getSystemService(MediaProjectionManager::class.java)
        try {
            @Suppress("DEPRECATION")
            startActivityForResult(mpm.createScreenCaptureIntent(), REQ_CAPTURE)
        } catch (_: Exception) {
            finish()
        }
    }

    @Deprecated("Deprecated in Java")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        @Suppress("DEPRECATION")
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode == REQ_CAPTURE && resultCode == RESULT_OK && data != null) {
            ScreenRecorder.start(this, resultCode, data)
            // Stay (invisibly) a moment so the recorder takes over while Halo is still in front.
            window.decorView.postDelayed({ close() }, 600L)
        } else {
            ScreenRecorder.cancel(this)
            close()
        }
    }

    private fun close() {
        if (isFinishing) return
        finish()
        @Suppress("DEPRECATION")
        overridePendingTransition(0, 0)
    }

    companion object {
        private const val REQ_MIC = 1
        private const val REQ_CAPTURE = 2

        fun launch(c: Context) {
            c.startActivity(Intent(c, RecordActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_NO_ANIMATION))
        }
    }
}

/**
 * Halo's screen recorder.
 *
 * The picture is recorded by Android's MediaRecorder straight from a mirror
 * of the screen (hardware encoder, so it's light on the phone). Sound:
 *  - "Microphone": recorded by the same MediaRecorder, one file.
 *  - "Phone sound": what apps play (games, videos, music — apps can opt
 *    out), captured on its own thread, encoded to AAC, and joined to the
 *    picture when you stop.
 * Pause leaves a seamless cut (no frozen stretch). The video goes to
 * Movies/Halo in your gallery. A 3-2-1 countdown runs on the island first so
 * Android's dialog is gone before recording starts.
 */
class ScreenRecorder : Service() {
    private val main = Handler(Looper.getMainLooper())
    private var projection: MediaProjection? = null
    private var display: VirtualDisplay? = null
    private var recorder: MediaRecorder? = null
    private var audio: DeviceAudio? = null
    private var videoTmp: File? = null
    private var audioTmp: File? = null
    private var outUri: Uri? = null
    private var outFd: android.os.ParcelFileDescriptor? = null
    private var recording = false
    private var stopping = false
    private var lowStorageStop = false
    private val storageWatch = object : Runnable {
        override fun run() {
            if (!recording || stopping) return
            if (isStorageCriticallyLow(needsTempJoin = videoTmp != null)) {
                lowStorageStop = true
                Debug.note("Recorder: storage low, stopping gracefully")
                finishRecording()
                return
            }
            main.postDelayed(this, STORAGE_CHECK_MS)
        }
    }

    private fun freeBytes(path: File): Long = try {
        StatFs(path.absolutePath).availableBytes
    } catch (_: Throwable) {
        Long.MAX_VALUE
    }

    private fun hasStorageToStart(needsTempJoin: Boolean): Boolean {
        val extAvail = freeBytes(Environment.getExternalStorageDirectory())
        val cacheAvail = freeBytes(cacheDir)
        val minNeeded = if (needsTempJoin) MIN_START_JOIN_BYTES else MIN_START_BYTES
        return extAvail >= minNeeded && (!needsTempJoin || cacheAvail >= minNeeded)
    }

    private fun isStorageCriticallyLow(needsTempJoin: Boolean): Boolean {
        val extAvail = freeBytes(Environment.getExternalStorageDirectory())
        if (!needsTempJoin) return extAvail < MIN_RUNNING_BYTES
        val cacheAvail = freeBytes(cacheDir)
        val tempUsed = (videoTmp?.length() ?: 0L) + (audioTmp?.length() ?: 0L)
        // Reserve enough space in Movies/Halo to hold the joined output plus safety headroom.
        return cacheAvail < MIN_CACHE_HEADROOM_BYTES || extAvail < tempUsed + MIN_CACHE_HEADROOM_BYTES
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_PRIME -> prime()
            ACTION_CANCEL -> if (projection == null && !recording) {
                main.removeCallbacksAndMessages(null)
                stopForeground(STOP_FOREGROUND_REMOVE)
                stopSelf()
            }
            ACTION_START -> begin(intent)
            ACTION_PAUSE -> togglePause()
            ACTION_STOP -> finishRecording()
        }
        return START_NOT_STICKY
    }

    /**
     * Before Android's "Start recording?" dialog: take the foreground with the
     * microphone while Halo is on screen, so Android lets the recording hear
     * (the microphone, and phone sound, which counts as recording audio too).
     */
    private fun prime() {
        if (projection != null) return
        try {
            startForeground(NOTE_ID, notification(paused = false), ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE)
            primed = true
        } catch (e: Exception) {
            Debug.note("Recorder: couldn't get the microphone (${e.javaClass.simpleName})")
            primed = false
            // Started as a foreground service but couldn't be one: bow out now (Android would crash it otherwise).
            stopSelf()
            return
        }
        // Dialog left hanging: let go after a minute.
        main.postDelayed({
            if (projection == null && !recording) {
                stopForeground(STOP_FOREGROUND_REMOVE)
                stopSelf()
            }
        }, 60_000L)
    }

    private var primed = false

    private fun begin(intent: Intent) {
        if (projection != null) return
        main.removeCallbacksAndMessages(null)
        val code = intent.getIntExtra(EXTRA_CODE, 0)
        @Suppress("DEPRECATION")
        val data = intent.getParcelableExtra<Intent>(EXTRA_DATA) ?: return stopSelf()
        val mode = Prefs.get(this).getString(Prefs.REC_AUDIO, "device") ?: "device"
        val micOk = checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED
        var wantsSound = mode != "none" && micOk
        // Android needs the service in the foreground (as a screen-capture
        // service) before it hands over the capture. Any sound, phone sound
        // included, also needs the microphone type, or Android records silence.
        try {
            val type = ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION or
                if (wantsSound) ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE else 0
            startForeground(NOTE_ID, notification(paused = false), type)
        } catch (e: Exception) {
            // The microphone was refused: record the picture anyway, without sound.
            Debug.note("Recorder: sound refused (${e.javaClass.simpleName})")
            wantsSound = false
            try {
                startForeground(NOTE_ID, notification(paused = false), ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION)
            } catch (e2: Exception) {
                Debug.note("Recorder: couldn't start (${e2.javaClass.simpleName})")
                stopSelf()
                return
            }
        }
        soundNote = when {
            mode == "none" -> null
            !micOk -> "Allow the microphone for sound"
            !wantsSound -> "Sound blocked by Android"
            else -> null
        }
        val useMic = mode == "mic" && wantsSound
        val deviceSound = (mode == "device" || mode == "both") && wantsSound
        val mixMic = mode == "both" && wantsSound
        if (!hasStorageToStart(needsTempJoin = deviceSound)) {
            Debug.note("Recorder: not enough free storage to start")
            IslandStore.showPop("Storage low", "Free up space", Colors.ORANGE, R.drawable.ic_info, 2_800L, kind = "failed", eventType = HaloEventType.FAILED)
            stopForeground(STOP_FOREGROUND_REMOVE)
            stopSelf()
            return
        }
        val mpm = getSystemService(MediaProjectionManager::class.java)
        val p = try {
            mpm.getMediaProjection(code, data)
        } catch (e: Exception) {
            null
        }
        if (p == null) {
            stopForeground(STOP_FOREGROUND_REMOVE)
            stopSelf()
            return
        }
        projection = p
        // Stopped from Android's own "stop sharing" chip, or the screen capture was taken away.
        p.registerCallback(object : MediaProjection.Callback() {
            override fun onStop() {
                main.post { finishRecording() }
            }
        }, main)
        // 3-2-1 on the island, then go.
        val until = SystemClock.elapsedRealtime() + COUNTDOWN_MS
        IslandStore.setRec(RecInfo(KEY, own = true, runningSince = 0L, bankedMs = 0L, paused = false, countdownUntil = until))
        main.postDelayed({ startCapture(useMic, deviceSound, mixMic) }, COUNTDOWN_MS)
    }

    /** Why this recording has no sound, said on the island once it starts. */
    private var soundNote: String? = null

    private fun startCapture(useMic: Boolean, deviceSound: Boolean, mixMic: Boolean) {
        val p = projection ?: return
        if (stopping) return
        if (!hasStorageToStart(needsTempJoin = deviceSound)) {
            return fail("not enough free storage")
        }
        // Size from the quality you picked, in your screen's shape.
        val prefs = Prefs.get(this)
        val wm = getSystemService(WindowManager::class.java)
        val bounds = wm.maximumWindowMetrics.bounds
        val q = Quality.of(prefs.getString(Prefs.REC_QUALITY, Quality.HD.id))
        val wantHevc = prefs.getBoolean(Prefs.REC_HEVC, true) && Quality.hevcAvailable()
        val (w, h, used) = Quality.sizeFor(q, bounds.width(), bounds.height(), preferHevc = wantHevc)
        val useHevc = wantHevc && Quality.hevcSupportedFor(w, h)
        if (used != q) {
            IslandStore.showPop("${q.label} not supported", "Using ${used.label}", Colors.ORANGE, R.drawable.ic_info, 2_400L)
        }
        val dpi = (resources.displayMetrics.densityDpi * (minOf(w, h).toFloat() / minOf(bounds.width(), bounds.height()))).toInt().coerceAtLeast(120)

        val name = "Halo_" + android.text.format.DateFormat.format("yyyyMMdd_HHmmss", System.currentTimeMillis()) + ".mp4"
        val values = ContentValues().apply {
            put(MediaStore.Video.Media.DISPLAY_NAME, name)
            put(MediaStore.Video.Media.MIME_TYPE, "video/mp4")
            put(MediaStore.Video.Media.RELATIVE_PATH, "Movies/Halo")
            put(MediaStore.Video.Media.IS_PENDING, 1)
        }
        val uri = try {
            contentResolver.insert(MediaStore.Video.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY), values)
        } catch (_: Exception) {
            null
        }
        if (uri == null) return fail("couldn't create the video file")
        outUri = uri
        val fd = try {
            contentResolver.openFileDescriptor(uri, "rw")
        } catch (_: Exception) {
            null
        } ?: return fail("couldn't open the video file")
        outFd = fd

        // With phone sound, the picture goes to a temporary file first and the
        // sound is joined to it at the end.
        val vtmp = if (deviceSound) File(cacheDir, "rec_video.mp4").also { it.delete() } else null
        videoTmp = vtmp

        fun prepareRecorder(hevc: Boolean): MediaRecorder {
            val m = if (android.os.Build.VERSION.SDK_INT >= 31) MediaRecorder(this) else @Suppress("DEPRECATION") MediaRecorder()
            try {
                if (useMic) m.setAudioSource(MediaRecorder.AudioSource.MIC)
                m.setVideoSource(MediaRecorder.VideoSource.SURFACE)
                m.setOutputFormat(MediaRecorder.OutputFormat.MPEG_4)
                m.setVideoEncoder(if (hevc) MediaRecorder.VideoEncoder.HEVC else MediaRecorder.VideoEncoder.H264)
                if (useMic) {
                    m.setAudioEncoder(MediaRecorder.AudioEncoder.AAC)
                    m.setAudioChannels(1)
                    m.setAudioEncodingBitRate(MIC_AUDIO_BITRATE)
                    m.setAudioSamplingRate(DeviceAudio.RATE)
                }
                m.setVideoSize(w, h)
                m.setVideoFrameRate(FPS)
                m.setVideoEncodingBitRate(if (hevc) used.hevcBitrate else used.bitrate)
                if (vtmp != null) m.setOutputFile(vtmp) else m.setOutputFile(fd.fileDescriptor)
                m.setOnInfoListener { _, what, _ ->
                    if (what == MediaRecorder.MEDIA_RECORDER_INFO_MAX_FILESIZE_REACHED) {
                        lowStorageStop = true
                        main.post { finishRecording() }
                    }
                }
                m.prepare()
                return m
            } catch (e: Exception) {
                try {
                    m.release()
                } catch (_: Exception) {
                }
                throw e
            }
        }

        val mr = try {
            prepareRecorder(useHevc)
        } catch (e: Exception) {
            if (useHevc) {
                Debug.note("Recorder: HEVC prepare failed (${e.javaClass.simpleName}), falling back to H.264")
                vtmp?.delete()
                try {
                    prepareRecorder(false)
                } catch (e2: Exception) {
                    return fail("recorder setup failed (${e2.javaClass.simpleName})")
                }
            } else {
                return fail("recorder setup failed (${e.javaClass.simpleName})")
            }
        }
        recorder = mr
        try {
            display = p.createVirtualDisplay("Halo recording", w, h, dpi, DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR, mr.surface, null, null)
            mr.start()
        } catch (e: Exception) {
            return fail("couldn't start (${e.javaClass.simpleName})")
        }
        if (deviceSound) {
            val atmp = File(cacheDir, "rec_audio.m4a").also { it.delete() }
            audioTmp = atmp
            audio = DeviceAudio(p, atmp, mixMic).also { if (!it.start()) audio = null }
            if (audio == null && soundNote == null) soundNote = "Sound unavailable"
        }
        recording = true
        lowStorageStop = false
        IslandStore.setRec(RecInfo(KEY, own = true, runningSince = SystemClock.elapsedRealtime(), bankedMs = 0L, paused = false))
        main.postDelayed(storageWatch, STORAGE_CHECK_MS)
        soundNote?.let { IslandStore.showPop("No sound", it, Colors.ORANGE, R.drawable.ic_mic_off, 2_600L) }
    }

    private fun togglePause() {
        val r = IslandStore.rec ?: return
        val mr = recorder ?: return
        if (!r.own || !recording) return
        val now = SystemClock.elapsedRealtime()
        try {
            if (r.paused) {
                mr.resume()
                audio?.paused = false
                IslandStore.setRec(r.copy(paused = false, runningSince = now))
            } else {
                mr.pause()
                audio?.paused = true
                IslandStore.setRec(r.copy(paused = true, bankedMs = r.elapsedMs(), runningSince = 0L))
            }
        } catch (_: Exception) {
        }
        nm().notify(NOTE_ID, notification(IslandStore.rec?.paused == true))
    }

    private fun finishRecording() {
        if (stopping) return
        stopping = true
        main.removeCallbacksAndMessages(null)
        val wasRecording = recording
        val stoppedForSpace = lowStorageStop
        recording = false
        val needsJoin = wasRecording && videoTmp != null
        val prevRec = IslandStore.rec
        if (needsJoin && prevRec != null) {
            // Smooth "Saving" state on the island and notification while stream-copying into Movies/Halo.
            IslandStore.setRec(prevRec.copy(saving = true, paused = false, runningSince = 0L, bankedMs = prevRec.elapsedMs(), countdownUntil = 0L))
            try {
                nm().notify(NOTE_ID, notification(paused = false, saving = true))
            } catch (_: Exception) {
            }
        } else {
            IslandStore.setRec(null)
        }
        val mr = recorder
        recorder = null
        var ok = wasRecording
        try {
            mr?.stop()
        } catch (_: Exception) {
            ok = false // stopped before a single frame was written
        }
        mr?.release()
        display?.release()
        display = null
        val a = audio
        audio = null
        val p = projection
        projection = null
        // The stream-copy join and tidying run off the main thread.
        Thread({
            try {
                Process.setThreadPriority(Process.THREAD_PRIORITY_MORE_FAVORABLE)
            } catch (_: Exception) {
            }
            a?.stop()
            try {
                p?.stop()
            } catch (_: Exception) {
            }
            val uri = outUri
            val fd = outFd
            var saved = false
            try {
                if (ok && uri != null && fd != null) {
                    saved = try {
                        val v = videoTmp
                        if (v != null) {
                            val af = audioTmp?.takeIf { it.length() > 0L && a?.wroteAnything == true }
                            if (af != null) {
                                join(v, af, fd.fileDescriptor)
                            } else {
                                copyRawFile(v, fd.fileDescriptor)
                            }
                        }
                        true
                    } catch (e: Exception) {
                        Debug.note("Recorder: joining failed (${e.javaClass.simpleName})")
                        false
                    }
                }
            } finally {
                try {
                    fd?.close()
                } catch (_: Exception) {
                }
                videoTmp?.delete()
                audioTmp?.delete()
                videoTmp = null
                audioTmp = null
            }
            if (uri != null) {
                try {
                    if (saved) {
                        contentResolver.update(uri, ContentValues().apply { put(MediaStore.Video.Media.IS_PENDING, 0) }, null, null)
                    } else {
                        contentResolver.delete(uri, null, null)
                    }
                } catch (_: Exception) {
                }
            }
            main.post {
                IslandStore.setRec(null)
                if (saved && uri != null) {
                    val msg = if (stoppedForSpace) "Storage low. Saved" else "Saved to gallery"
                    IslandStore.showPop(msg, "", Colors.GREEN, R.drawable.ic_record, 2_800L, kind = "saved", eventType = HaloEventType.SAVED)
                    savedNotice(uri)
                }
                stopForeground(STOP_FOREGROUND_REMOVE)
                stopSelf()
            }
        }, "halo-rec-join").start()
    }

    private fun fail(why: String) {
        Debug.note("Recorder: $why")
        IslandStore.showPop("Recording", "Failed", Colors.RED, R.drawable.ic_record, 2_500L, kind = "failed", eventType = HaloEventType.FAILED)
        recording = false
        finishRecording()
    }

    override fun onDestroy() {
        if (!stopping) finishRecording()
        super.onDestroy()
    }

    // ----- Joining picture and sound -----

    /** Fast direct byte stream copy used when no phone sound was captured (skips sample parsing). */
    private fun copyRawFile(src: File, out: java.io.FileDescriptor) {
        FileInputStream(src).use { input ->
            FileOutputStream(out).use { output ->
                val inCh = input.channel
                val outCh = output.channel
                val size = inCh.size()
                var pos = 0L
                while (pos < size) {
                    val n = inCh.transferTo(pos, minOf(4L * 1024L * 1024L, size - pos), outCh)
                    if (n <= 0L) break
                    pos += n
                }
            }
        }
    }

    /** Fast zero-reencode stream copy of [video] and [audio] tracks into one MP4 using a direct native buffer. */
    private fun join(video: File, audio: File?, out: java.io.FileDescriptor) {
        val muxer = MediaMuxer(out, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
        val ve = MediaExtractor().apply { setDataSource(video.path) }
        val ae = audio?.let { f -> MediaExtractor().apply { setDataSource(f.path) } }
        try {
            val vTrack = trackOf(ve, "video/") ?: throw IllegalStateException("no video")
            val vFmt = ve.getTrackFormat(vTrack)
            ve.selectTrack(vTrack)
            if (vFmt.containsKey(MediaFormat.KEY_ROTATION)) {
                try {
                    muxer.setOrientationHint(vFmt.getInteger(MediaFormat.KEY_ROTATION))
                } catch (_: Exception) {
                }
            }
            val vOut = muxer.addTrack(vFmt)
            val aTrack = ae?.let { trackOf(it, "audio/") }
            val aFmt = if (ae != null && aTrack != null) ae.getTrackFormat(aTrack) else null
            val aOut = if (ae != null && aTrack != null && aFmt != null) {
                ae.selectTrack(aTrack)
                muxer.addTrack(aFmt)
            } else {
                -1
            }
            muxer.start()
            val vMax = if (vFmt.containsKey(MediaFormat.KEY_MAX_INPUT_SIZE)) vFmt.getInteger(MediaFormat.KEY_MAX_INPUT_SIZE) else 0
            val aMax = if (aFmt != null && aFmt.containsKey(MediaFormat.KEY_MAX_INPUT_SIZE)) aFmt.getInteger(MediaFormat.KEY_MAX_INPUT_SIZE) else 0
            val bufSize = maxOf(2 * 1024 * 1024, vMax, aMax)
            // Direct native ByteBuffer avoids heap-to-native JNI array copying on every packet.
            val buf = ByteBuffer.allocateDirect(bufSize)
            val info = MediaCodec.BufferInfo()
            val videoEnd = copy(ve, muxer, vOut, buf, info, Long.MAX_VALUE)
            // Sound never runs past the end of the picture.
            if (aOut >= 0 && ae != null) copy(ae, muxer, aOut, buf, info, videoEnd)
            muxer.stop()
        } finally {
            muxer.release()
            ve.release()
            ae?.release()
        }
    }

    private fun trackOf(ex: MediaExtractor, prefix: String): Int? {
        for (i in 0 until ex.trackCount) {
            if (ex.getTrackFormat(i).getString(MediaFormat.KEY_MIME)?.startsWith(prefix) == true) return i
        }
        return null
    }

    /** Returns the last sample time copied. */
    private fun copy(ex: MediaExtractor, muxer: MediaMuxer, track: Int, buf: ByteBuffer, info: MediaCodec.BufferInfo, until: Long): Long {
        var last = 0L
        while (true) {
            buf.clear()
            val n = ex.readSampleData(buf, 0)
            if (n < 0) break
            val t = ex.sampleTime
            if (t > until) break
            val sFlags = ex.sampleFlags
            var bFlags = 0
            if (sFlags and MediaExtractor.SAMPLE_FLAG_SYNC != 0) bFlags = bFlags or MediaCodec.BUFFER_FLAG_KEY_FRAME
            if (sFlags and MediaExtractor.SAMPLE_FLAG_PARTIAL_FRAME != 0) bFlags = bFlags or MediaCodec.BUFFER_FLAG_PARTIAL_FRAME
            info.set(0, n, t, bFlags)
            muxer.writeSampleData(track, buf, info)
            last = t
            ex.advance()
        }
        return last
    }

    // ----- Notifications -----

    private fun nm() = getSystemService(NotificationManager::class.java)

    private fun channel() {
        if (nm().getNotificationChannel(CHANNEL) == null) {
            nm().createNotificationChannel(NotificationChannel(CHANNEL, "Screen recording", NotificationManager.IMPORTANCE_LOW).apply {
                setShowBadge(false)
            })
        }
    }

    private fun notification(paused: Boolean, saving: Boolean = false): Notification {
        channel()
        fun action(act: String, label: String, req: Int) = Notification.Action.Builder(
            null, label,
            PendingIntent.getService(this, req, Intent(this, ScreenRecorder::class.java).setAction(act), PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT),
        ).build()
        val b = Notification.Builder(this, CHANNEL)
            .setSmallIcon(R.drawable.ic_record)
            .setContentTitle(when {
                saving -> "Saving recording"
                paused -> "Recording paused"
                else -> "Recording your screen"
            })
            .setContentText("Halo")
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setCategory(Notification.CATEGORY_SERVICE)
        if (!saving) {
            b.addAction(action(ACTION_PAUSE, if (paused) "Resume" else "Pause", 1))
            b.addAction(action(ACTION_STOP, "Stop", 2))
        }
        return b.build()
    }

    private fun savedNotice(uri: Uri) {
        channel()
        val view = Intent(Intent.ACTION_VIEW).setDataAndType(uri, "video/mp4")
            .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
        val pi = PendingIntent.getActivity(this, 3, view, PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
        try {
            nm().notify(
                SAVED_ID,
                Notification.Builder(this, CHANNEL)
                    .setSmallIcon(R.drawable.ic_record)
                    .setContentTitle("Screen recording saved")
                    .setContentText("Tap to watch · Movies/Halo")
                    .setContentIntent(pi)
                    .setAutoCancel(true)
                    .build(),
            )
        } catch (_: Exception) {
        }
    }

    companion object {
        const val KEY = "halo:rec"
        private const val ACTION_START = "com.lonerxone.halo.rec.START"
        private const val ACTION_PRIME = "com.lonerxone.halo.rec.PRIME"
        private const val ACTION_CANCEL = "com.lonerxone.halo.rec.CANCEL"
        private const val ACTION_PAUSE = "com.lonerxone.halo.rec.PAUSE"
        private const val ACTION_STOP = "com.lonerxone.halo.rec.STOP"
        private const val EXTRA_CODE = "code"
        private const val EXTRA_DATA = "data"
        private const val CHANNEL = "recording"
        private const val NOTE_ID = 7301
        private const val SAVED_ID = 7302
        private const val COUNTDOWN_MS = 3_000L
        private const val FPS = 30
        private const val MIC_AUDIO_BITRATE = 96_000
        private const val STORAGE_CHECK_MS = 5_000L
        private const val MIN_START_BYTES = 150L * 1024L * 1024L
        private const val MIN_START_JOIN_BYTES = 200L * 1024L * 1024L
        private const val MIN_RUNNING_BYTES = 80L * 1024L * 1024L
        private const val MIN_CACHE_HEADROOM_BYTES = 64L * 1024L * 1024L

        fun start(c: Context, code: Int, data: Intent) {
            c.startForegroundService(Intent(c, ScreenRecorder::class.java).setAction(ACTION_START).putExtra(EXTRA_CODE, code).putExtra(EXTRA_DATA, data))
        }

        fun prime(c: Context) {
            try {
                c.startForegroundService(Intent(c, ScreenRecorder::class.java).setAction(ACTION_PRIME))
            } catch (_: Exception) {
            }
        }

        fun cancel(c: Context) {
            try {
                c.startService(Intent(c, ScreenRecorder::class.java).setAction(ACTION_CANCEL))
            } catch (_: Exception) {
            }
        }

        fun pauseOrResume(c: Context) {
            c.startService(Intent(c, ScreenRecorder::class.java).setAction(ACTION_PAUSE))
        }

        fun stop(c: Context) {
            c.startService(Intent(c, ScreenRecorder::class.java).setAction(ACTION_STOP))
        }
    }
}

/**
 * Recording quality. The size follows your screen's shape: 720p and 1080p
 * set the short side; 4K sets the long side to 3840. Each has its own
 * bit rate, which is what decides how big the files are.
 */
enum class Quality(
    val id: String,
    val label: String,
    val bitrate: Int,
    val mbPerMin: Int,
    val hevcBitrate: Int,
    val hevcMbPerMin: Int,
) {
    // Screens are mostly still between changes, so these rates stay sharp
    // while keeping files small. HEVC achieves matching clarity at ~65% bitrate.
    SD("720", "720p", 2_500_000, 20, 1_650_000, 13),
    HD("1080", "1080p", 5_000_000, 38, 3_250_000, 25),
    UHD("2160", "4K", 14_000_000, 105, 9_200_000, 68);

    companion object {
        @Volatile private var hevcChecked = false
        @Volatile private var hevcPresent = false

        fun of(id: String?) = values().firstOrNull { it.id == id } ?: HD

        /** True when this device exposes a hardware-accelerated HEVC (H.265) encoder. */
        fun hevcAvailable(): Boolean {
            if (!hevcChecked) {
                hevcPresent = try {
                    android.media.MediaCodecList(android.media.MediaCodecList.REGULAR_CODECS).codecInfos.any { info ->
                        info.isEncoder && info.isHardwareAccelerated && !info.isSoftwareOnly &&
                            info.supportedTypes.any { it.equals(MediaFormat.MIMETYPE_VIDEO_HEVC, true) }
                    }
                } catch (_: Exception) {
                    false
                }
                hevcChecked = true
            }
            return hevcPresent
        }

        /** True when a hardware HEVC encoder supports encoding at [w]x[h]. */
        fun hevcSupportedFor(w: Int, h: Int): Boolean = try {
            android.media.MediaCodecList(android.media.MediaCodecList.REGULAR_CODECS).codecInfos.any { info ->
                info.isEncoder && info.isHardwareAccelerated && !info.isSoftwareOnly &&
                    info.supportedTypes.any { it.equals(MediaFormat.MIMETYPE_VIDEO_HEVC, true) } &&
                    info.getCapabilitiesForType(MediaFormat.MIMETYPE_VIDEO_HEVC).videoCapabilities.let { v ->
                        v.isSizeSupported(w, h) || v.isSizeSupported(h, w)
                    }
            }
        } catch (_: Exception) {
            false
        }

        /** Width, height, and the quality actually used (lower if this phone's encoder can't do it). */
        fun sizeFor(q: Quality, screenW: Int, screenH: Int, preferHevc: Boolean = false): Triple<Int, Int, Quality> {
            var cur = q
            while (true) {
                val short = minOf(screenW, screenH).toFloat()
                val long = maxOf(screenW, screenH).toFloat()
                val f = when (cur) {
                    SD -> 720f / short
                    HD -> 1080f / short
                    UHD -> 3840f / long
                }
                var w = (screenW * f).toInt()
                var h = (screenH * f).toInt()
                w = (w - w % 16).coerceAtLeast(16)
                h = (h - h % 16).coerceAtLeast(16)
                val ok = supported(w, h) || (preferHevc && hevcSupportedFor(w, h))
                if (ok || cur == SD) return Triple(w, h, cur)
                cur = if (cur == UHD) HD else SD
            }
        }

        private fun supported(w: Int, h: Int): Boolean = try {
            android.media.MediaCodecList(android.media.MediaCodecList.REGULAR_CODECS).codecInfos.any { info ->
                info.isEncoder && info.supportedTypes.any { it.equals(MediaFormat.MIMETYPE_VIDEO_AVC, true) } &&
                    info.getCapabilitiesForType(MediaFormat.MIMETYPE_VIDEO_AVC).videoCapabilities.let { v ->
                        v.isSizeSupported(w, h) || v.isSizeSupported(h, w)
                    }
            }
        } catch (_: Exception) {
            true
        }
    }
}

/**
 * What the phone is playing (games, videos, music), captured through the
 * screen capture and encoded to AAC in its own file. While paused the sound
 * is read and thrown away, and timestamps come from the amount of sound kept,
 * so it lines up with the picture's seamless pause.
 */
private class DeviceAudio(private val projection: MediaProjection, private val out: File, private val withMic: Boolean = false) {
    @Volatile var paused = false
    @Volatile private var running = false
    @Volatile var wroteAnything = false
        private set
    private var thread: Thread? = null
    private var record: AudioRecord? = null
    private var mic: AudioRecord? = null
    private var codec: MediaCodec? = null
    private var muxer: MediaMuxer? = null
    private var track = -1
    private var muxing = false

    @Suppress("MissingPermission")
    fun start(): Boolean = try {
        val fmt = AudioFormat.Builder()
            .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
            .setSampleRate(RATE)
            .setChannelMask(AudioFormat.CHANNEL_IN_STEREO)
            .build()
        val cfg = AudioPlaybackCaptureConfiguration.Builder(projection)
            .addMatchingUsage(AudioAttributes.USAGE_MEDIA)
            .addMatchingUsage(AudioAttributes.USAGE_GAME)
            .addMatchingUsage(AudioAttributes.USAGE_UNKNOWN)
            .build()
        val min = AudioRecord.getMinBufferSize(RATE, AudioFormat.CHANNEL_IN_STEREO, AudioFormat.ENCODING_PCM_16BIT)
        val recBuf = maxOf(min * 2, CHUNK * 4)
        val rec = try {
            AudioRecord.Builder()
                .setAudioFormat(fmt)
                .setBufferSizeInBytes(recBuf)
                .setAudioPlaybackCaptureConfig(cfg)
                .build()
                .takeIf { it.state == AudioRecord.STATE_INITIALIZED }
        } catch (e: Exception) {
            Debug.note("Recorder: phone sound unavailable (${e.javaClass.simpleName})")
            null
        }
        // Phone sound and microphone: your voice is mixed in over what the phone plays.
        val m = if (withMic) try {
            val mmin = AudioRecord.getMinBufferSize(RATE, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT)
            AudioRecord(MediaRecorder.AudioSource.MIC, RATE, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT, maxOf(mmin * 2, CHUNK * 2))
                .takeIf { it.state == AudioRecord.STATE_INITIALIZED }
        } catch (e: Exception) {
            Debug.note("Recorder: microphone unavailable (${e.javaClass.simpleName})")
            null
        } else null
        if (rec == null && m == null) throw IllegalStateException("no sound source")
        val format = MediaFormat.createAudioFormat(MediaFormat.MIMETYPE_AUDIO_AAC, RATE, 2).apply {
            setInteger(MediaFormat.KEY_AAC_PROFILE, MediaCodecInfo.CodecProfileLevel.AACObjectLC)
            setInteger(MediaFormat.KEY_BIT_RATE, AUDIO_BITRATE)
            setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, CHUNK * 2)
        }
        val enc = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_AUDIO_AAC)
        enc.configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
        enc.start()
        record = rec
        mic = m
        codec = enc
        muxer = MediaMuxer(out.path, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
        rec?.startRecording()
        m?.startRecording()
        running = true
        thread = Thread({ loop() }, "halo-rec-audio").apply { start() }
        true
    } catch (e: Exception) {
        Debug.note("Recorder: phone sound unavailable (${e.javaClass.simpleName})")
        release()
        false
    }

    private fun loop() {
        try {
            Process.setThreadPriority(Process.THREAD_PRIORITY_AUDIO)
        } catch (_: Exception) {
        }
        val rec = record
        val m = mic
        val enc = codec ?: return
        // Stereo 16-bit samples (left, right, left, right…).
        val pcm = ShortArray(CHUNK / 2)
        val mono = ShortArray(CHUNK / 4)
        val info = MediaCodec.BufferInfo()
        var keptBytes = 0L
        try {
            while (running) {
                var samples: Int
                if (rec != null) {
                    samples = rec.read(pcm, 0, pcm.size)
                    if (samples <= 0) continue
                    if (m != null) {
                        // Same amount of time from the microphone, added on top.
                        val got = m.read(mono, 0, samples / 2)
                        val count = minOf(maxOf(0, got), samples / 2)
                        for (i in 0 until count) {
                            val v = mono[i].toInt()
                            pcm[2 * i] = (pcm[2 * i] + v).coerceIn(-32768, 32767).toShort()
                            pcm[2 * i + 1] = (pcm[2 * i + 1] + v).coerceIn(-32768, 32767).toShort()
                        }
                    }
                } else {
                    // Microphone only: the same voice in both ears.
                    val got = m?.read(mono, 0, mono.size) ?: 0
                    if (got <= 0) continue
                    for (i in 0 until got) {
                        pcm[2 * i] = mono[i]
                        pcm[2 * i + 1] = mono[i]
                    }
                    samples = got * 2
                }
                val n = samples * 2
                if (paused) continue
                val idx = enc.dequeueInputBuffer(10_000L)
                if (idx >= 0) {
                    val buf = enc.getInputBuffer(idx) ?: continue
                    buf.clear()
                    buf.order(java.nio.ByteOrder.LITTLE_ENDIAN)
                    val len = minOf(n, buf.remaining()) / 4 * 4
                    buf.asShortBuffer().put(pcm, 0, len / 2)
                    val pts = keptBytes * 1_000_000L / (RATE * 4L)
                    enc.queueInputBuffer(idx, 0, len, pts, 0)
                    keptBytes += len
                }
                drain(enc, info, false)
            }
            // End of stream.
            val idx = enc.dequeueInputBuffer(20_000L)
            if (idx >= 0) enc.queueInputBuffer(idx, 0, 0, keptBytes * 1_000_000L / (RATE * 4L), MediaCodec.BUFFER_FLAG_END_OF_STREAM)
            drain(enc, info, true)
        } catch (_: Exception) {
        }
    }

    private fun drain(enc: MediaCodec, info: MediaCodec.BufferInfo, toEnd: Boolean) {
        val deadline = SystemClock.uptimeMillis() + 1_500L
        while (true) {
            val idx = enc.dequeueOutputBuffer(info, if (toEnd) 10_000L else 0L)
            when {
                idx == MediaCodec.INFO_TRY_AGAIN_LATER -> if (!toEnd || SystemClock.uptimeMillis() > deadline) return
                idx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                    val m = muxer ?: return
                    track = m.addTrack(enc.outputFormat)
                    m.start()
                    muxing = true
                }
                idx >= 0 -> {
                    val buf = enc.getOutputBuffer(idx)
                    val config = info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG != 0
                    if (buf != null && muxing && !config && info.size > 0) {
                        muxer?.writeSampleData(track, buf, info)
                        wroteAnything = true
                    }
                    enc.releaseOutputBuffer(idx, false)
                    if (info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0) return
                }
            }
        }
    }

    /** Stops and finishes the file. Blocks briefly; call off the main thread. */
    fun stop() {
        running = false
        try {
            thread?.join(3_000L)
        } catch (_: Exception) {
        }
        release()
    }

    private fun release() {
        try {
            record?.stop()
        } catch (_: Exception) {
        }
        record?.release()
        record = null
        try {
            mic?.stop()
        } catch (_: Exception) {
        }
        mic?.release()
        mic = null
        try {
            codec?.stop()
        } catch (_: Exception) {
        }
        codec?.release()
        codec = null
        try {
            if (muxing) muxer?.stop()
        } catch (_: Exception) {
        }
        try {
            muxer?.release()
        } catch (_: Exception) {
        }
        muxer = null
        muxing = false
    }

    companion object {
        const val RATE = 44_100
        // 2048 stereo 16-bit frames (exact 2x AAC LC frames): halves AudioRecord + MediaCodec wakeups.
        const val CHUNK = 8192
        const val AUDIO_BITRATE = 128_000
    }
}
