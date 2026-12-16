package com.lonerxone.halo

import android.content.Context
import android.content.SharedPreferences
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.ImageDecoder
import android.graphics.Matrix
import android.graphics.SurfaceTexture
import android.graphics.drawable.AnimatedImageDrawable
import android.media.AudioAttributes
import android.media.MediaCodec
import android.media.MediaCodecList
import android.media.MediaExtractor
import android.media.MediaFormat
import android.media.MediaMetadataRetriever
import android.media.MediaMuxer
import android.media.MediaPlayer
import android.media.ThumbnailUtils
import android.net.Uri
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.util.Size
import android.view.Surface
import android.view.TextureView
import java.io.File
import java.nio.ByteBuffer
import java.util.Collections
import java.util.concurrent.Executors
import kotlin.math.max

/** Media type supported for Halo's Island and Notification Center backdrops. */
enum class MediaKind(val prefValue: String, val badge: String) {
    PHOTO("photo", "PHOTO"),
    GIF("gif", "GIF"),
    VIDEO("video", "LIVE VIDEO");

    companion object {
        fun fromPref(raw: String?): MediaKind = when (raw?.lowercase()) {
            "gif" -> GIF
            "video" -> VIDEO
            else -> PHOTO
        }
    }
}

/** Single shared playback lifecycle state used by every live wallpaper surface in Halo. */
enum class LivePlaybackState {
    LOADING,
    PLAYING,
    PAUSED,
    OFF,
}

/** Loaded backdrop asset ready for IslandView and preview cards. */
data class LoadedBackdrop(
    val stamp: Long,
    val kind: MediaKind,
    val poster: Bitmap?,
    val animatedDrawable: AnimatedImageDrawable?,
    val videoFile: File?,
)

/**
 * Handles importing, detecting, storing, and decoding photos, animated GIFs/WebPs,
 * and live looping videos for Halo's island and notification center.
 */
object LiveMedia {
    private const val MAX_GIF_BYTES = 25L * 1024L * 1024L
    private const val MAX_VIDEO_BYTES = 150L * 1024L * 1024L
    private val remuxExecutor = Executors.newSingleThreadExecutor()
    private val remuxInFlight = Collections.synchronizedSet(HashSet<String>())
    private val mainHandler = Handler(Looper.getMainLooper())

    data class ImportResult(
        val ok: Boolean,
        val kind: MediaKind = MediaKind.PHOTO,
        val error: String? = null,
    )

    fun importUri(context: Context, uri: Uri, key: String): ImportResult {
        return try {
            val cr = context.contentResolver
            val mime = cr.getType(uri)?.lowercase().orEmpty()
            val header = readHeaderBytes(context, uri)
            val uriLower = uri.toString().lowercase()
            val isVideo = mime.startsWith("video/") || looksLikeVideo(header) ||
                uriLower.endsWith(".mp4") || uriLower.endsWith(".webm") || uriLower.endsWith(".mov") || uriLower.endsWith(".mkv")
            val isGifOrAnimWebp = !isVideo && (
                mime == "image/gif" ||
                    looksLikeGif(header) ||
                    uriLower.endsWith(".gif") ||
                    (mime == "image/webp" && looksLikeAnimatedWebp(header))
                )

            when {
                isVideo -> importVideo(context, uri, key)
                isGifOrAnimWebp -> importAnimatedImage(context, uri, key, mime, header)
                else -> importPhoto(context, uri, key)
            }
        } catch (_: Throwable) {
            ImportResult(ok = false, error = "Couldn't open that file")
        }
    }

    private fun savePosterAtomic(context: Context, key: String, stamp: Long, poster: Bitmap) {
        val posterDst = Prefs.picFile(context, key)
        val posterTmp = File(context.filesDir, "staging_poster_${key}_${stamp}.jpg")
        try {
            posterTmp.outputStream().use { poster.compress(Bitmap.CompressFormat.JPEG, 95, it) }
            if (posterDst.exists()) posterDst.delete()
            if (!posterTmp.renameTo(posterDst)) {
                posterTmp.copyTo(posterDst, overwrite = true)
                posterTmp.delete()
            }
        } finally {
            if (posterTmp.exists()) posterTmp.delete()
        }
    }

    private fun importVideo(context: Context, uri: Uri, key: String): ImportResult {
        val stamp = System.currentTimeMillis()
        val dst = Prefs.mediaFile(context, key, "mp4", stamp)
        // Use a "staging_" prefix so it can never match clearLiveMedia's "${key}_" cleanup scan.
        val tmp = File(context.filesDir, "staging_${key}_${stamp}.mp4")
        try {
            var total = 0L
            context.contentResolver.openInputStream(uri)?.use { input ->
                tmp.outputStream().use { out ->
                    val buf = ByteArray(32 * 1024)
                    while (true) {
                        val n = input.read(buf)
                        if (n <= 0) break
                        total += n
                        if (total > MAX_VIDEO_BYTES) {
                            tmp.delete()
                            return ImportResult(ok = false, error = "Video is too large (max 150 MB)")
                        }
                        out.write(buf, 0, n)
                    }
                }
            } ?: return ImportResult(ok = false, error = "Couldn't read that video")
            if (total <= 0L) {
                tmp.delete()
                return ImportResult(ok = false, error = "Empty video file")
            }

            // Extract a sharp poster frame for instant display, thumbnails, and low-power mode.
            val poster = extractVideoPoster(tmp)
                ?: return ImportResult(ok = false, error = "Unsupported video format").also { tmp.delete() }

            // Strip any audio track losslessly so live wallpapers are strictly video-only and
            // can never leak into screen recordings.
            stripAudioInPlace(tmp)

            if (dst.exists()) dst.delete()
            if (!tmp.renameTo(dst)) {
                tmp.copyTo(dst, overwrite = true)
                tmp.delete()
            }
            if (!dst.exists() || dst.length() <= 0L) {
                return ImportResult(ok = false, error = "Couldn't save video file")
            }
            savePosterAtomic(context, key, stamp, poster)
            Prefs.get(context).edit()
                .putLong(key, stamp)
                .putString(Prefs.picKindKey(key), MediaKind.VIDEO.prefValue)
                .putString(Prefs.picPathKey(key), dst.name)
                .commit()
            Prefs.clearLiveMedia(context, key, keepName = dst.name)
            return ImportResult(ok = true, kind = MediaKind.VIDEO)
        } catch (_: Throwable) {
            tmp.delete()
            return ImportResult(ok = false, error = "Couldn't import that video")
        }
    }

    /**
     * Installs an already-downloaded local MP4 file (e.g. from the built-in live wallpaper gallery)
     * using the exact same atomic, timestamp-versioned storage pipeline as gallery imports.
     */
    fun installVideoFile(
        context: Context,
        sourceFile: File,
        key: String,
        fallbackPoster: Bitmap? = null,
    ): ImportResult {
        if (!sourceFile.exists() || sourceFile.length() <= 0L) {
            return ImportResult(ok = false, error = "Live wallpaper file missing")
        }
        if (sourceFile.length() > MAX_VIDEO_BYTES) {
            return ImportResult(ok = false, error = "Video is too large (max 150 MB)")
        }
        val stamp = System.currentTimeMillis()
        val dst = Prefs.mediaFile(context, key, "mp4", stamp)
        // Use a "staging_" prefix so it can never match clearLiveMedia's "${key}_" cleanup scan.
        val tmp = File(context.filesDir, "staging_${key}_${stamp}.mp4")
        return try {
            sourceFile.copyTo(tmp, overwrite = true)
            if (!canDevicePlayVideo(tmp)) {
                tmp.delete()
                return ImportResult(ok = false, error = "This resolution is not supported on this device")
            }
            val poster = extractVideoPoster(tmp) ?: fallbackPoster
                ?: return ImportResult(ok = false, error = "Unsupported video format").also { tmp.delete() }
            // Strip any audio track losslessly so downloaded live wallpapers are strictly video-only.
            stripAudioInPlace(tmp)
            if (dst.exists()) dst.delete()
            if (!tmp.renameTo(dst)) {
                tmp.copyTo(dst, overwrite = true)
                tmp.delete()
            }
            if (!dst.exists() || dst.length() <= 0L) {
                return ImportResult(ok = false, error = "Couldn't save video file")
            }
            savePosterAtomic(context, key, stamp, poster)
            Prefs.get(context).edit()
                .putLong(key, stamp)
                .putString(Prefs.picKindKey(key), MediaKind.VIDEO.prefValue)
                .putString(Prefs.picPathKey(key), dst.name)
                .commit()
            Prefs.clearLiveMedia(context, key, keepName = dst.name)
            ImportResult(ok = true, kind = MediaKind.VIDEO)
        } catch (_: Throwable) {
            tmp.delete()
            ImportResult(ok = false, error = "Couldn't save live wallpaper")
        }
    }

    /**
     * Installs a decoded static photo bitmap atomically and clears any previous live media.
     */
    fun installPhotoBitmap(context: Context, bitmap: Bitmap, key: String): ImportResult {
        return try {
            val stamp = System.currentTimeMillis()
            Prefs.clearLiveMedia(context, key)
            savePosterAtomic(context, key, stamp, bitmap)
            Prefs.get(context).edit()
                .putLong(key, stamp)
                .putString(Prefs.picKindKey(key), MediaKind.PHOTO.prefValue)
                .remove(Prefs.picPathKey(key))
                .commit()
            ImportResult(ok = true, kind = MediaKind.PHOTO)
        } catch (_: Throwable) {
            ImportResult(ok = false, error = "Couldn't save wallpaper")
        }
    }

    private fun importAnimatedImage(
        context: Context,
        uri: Uri,
        key: String,
        mime: String,
        header: ByteArray,
    ): ImportResult {
        val stamp = System.currentTimeMillis()
        val ext = if (mime == "image/webp" || (!looksLikeGif(header) && looksLikeAnimatedWebp(header))) "webp" else "gif"
        val dst = Prefs.mediaFile(context, key, ext, stamp)
        // Use a "staging_" prefix so it can never match clearLiveMedia's "${key}_" cleanup scan.
        val tmp = File(context.filesDir, "staging_${key}_${stamp}.$ext")
        try {
            var total = 0L
            context.contentResolver.openInputStream(uri)?.use { input ->
                tmp.outputStream().use { out ->
                    val buf = ByteArray(16 * 1024)
                    while (true) {
                        val n = input.read(buf)
                        if (n <= 0) break
                        total += n
                        if (total > MAX_GIF_BYTES) {
                            tmp.delete()
                            return ImportResult(ok = false, error = "GIF is too large (max 25 MB)")
                        }
                        out.write(buf, 0, n)
                    }
                }
            } ?: return ImportResult(ok = false, error = "Couldn't read that GIF")
            if (total <= 0L) {
                tmp.delete()
                return ImportResult(ok = false, error = "Empty GIF file")
            }

            // Decode poster frame AND check animation flag in a single pass.
            var isActuallyAnimated = false
            val poster = decodePosterFromFile(tmp) { animated -> isActuallyAnimated = animated }
                ?: return ImportResult(ok = false, error = "Unsupported GIF format").also { tmp.delete() }

            if (!isActuallyAnimated) {
                tmp.delete()
                Prefs.clearLiveMedia(context, key)
                savePosterAtomic(context, key, stamp, poster)
                Prefs.get(context).edit()
                    .putLong(key, stamp)
                    .putString(Prefs.picKindKey(key), MediaKind.PHOTO.prefValue)
                    .remove(Prefs.picPathKey(key))
                    .commit()
                return ImportResult(ok = true, kind = MediaKind.PHOTO)
            }

            if (dst.exists()) dst.delete()
            if (!tmp.renameTo(dst)) {
                tmp.copyTo(dst, overwrite = true)
                tmp.delete()
            }
            if (!dst.exists() || dst.length() <= 0L) {
                return ImportResult(ok = false, error = "Couldn't save GIF file")
            }
            savePosterAtomic(context, key, stamp, poster)
            Prefs.get(context).edit()
                .putLong(key, stamp)
                .putString(Prefs.picKindKey(key), MediaKind.GIF.prefValue)
                .putString(Prefs.picPathKey(key), dst.name)
                .commit()
            Prefs.clearLiveMedia(context, key, keepName = dst.name)
            return ImportResult(ok = true, kind = MediaKind.GIF)
        } catch (_: Throwable) {
            tmp.delete()
            return ImportResult(ok = false, error = "Couldn't import that GIF")
        }
    }

    private fun importPhoto(context: Context, uri: Uri, key: String): ImportResult {
        val stamp = System.currentTimeMillis()
        val src = ImageDecoder.createSource(context.contentResolver, uri)
        val bmp = ImageDecoder.decodeBitmap(src) { dec, info, _ ->
            dec.allocator = ImageDecoder.ALLOCATOR_SOFTWARE
            val longest = maxOf(info.size.width, info.size.height)
            if (longest > 1600) {
                val f = 1600f / longest
                dec.setTargetSize((info.size.width * f).toInt().coerceAtLeast(1), (info.size.height * f).toInt().coerceAtLeast(1))
            }
        }
        Prefs.clearLiveMedia(context, key)
        savePosterAtomic(context, key, stamp, bmp)
        Prefs.get(context).edit()
            .putLong(key, stamp)
            .putString(Prefs.picKindKey(key), MediaKind.PHOTO.prefValue)
            .remove(Prefs.picPathKey(key))
            .commit()
        return ImportResult(ok = true, kind = MediaKind.PHOTO)
    }

    fun loadBackdrop(context: Context, prefs: SharedPreferences, key: String): LoadedBackdrop? {
        val stamp = prefs.getLong(key, 0L)
        if (stamp == 0L) return null
        val posterFile = Prefs.picFile(context, key)
        val poster = if (posterFile.exists()) {
            try {
                BitmapFactory.decodeFile(posterFile.absolutePath)
            } catch (_: Throwable) {
                null
            }
        } else null

        val kind = MediaKind.fromPref(prefs.getString(Prefs.picKindKey(key), null))
        val mediaName = prefs.getString(Prefs.picPathKey(key), null)
        val mediaFile = mediaName?.let { File(context.filesDir, it) }?.takeIf { it.exists() }

        return when (kind) {
            MediaKind.GIF -> {
                val anim = mediaFile?.let { decodeAnimatedDrawable(it) }
                if (anim != null) {
                    LoadedBackdrop(stamp, MediaKind.GIF, poster, anim, null)
                } else if (poster != null) {
                    LoadedBackdrop(stamp, MediaKind.PHOTO, poster, null, null)
                } else null
            }
            MediaKind.VIDEO -> {
                if (mediaFile != null) {
                    LoadedBackdrop(stamp, MediaKind.VIDEO, poster, null, mediaFile)
                } else if (poster != null) {
                    LoadedBackdrop(stamp, MediaKind.PHOTO, poster, null, null)
                } else null
            }
            MediaKind.PHOTO -> {
                if (poster != null) LoadedBackdrop(stamp, MediaKind.PHOTO, poster, null, null) else null
            }
        }
    }

    fun decodeAnimatedDrawable(file: File, maxDim: Int = 960): AnimatedImageDrawable? = try {
        val src = ImageDecoder.createSource(file)
        val dr = ImageDecoder.decodeDrawable(src) { dec, info, _ ->
            val longest = maxOf(info.size.width, info.size.height)
            if (longest > maxDim) {
                val f = maxDim.toFloat() / longest
                dec.setTargetSize((info.size.width * f).toInt().coerceAtLeast(1), (info.size.height * f).toInt().coerceAtLeast(1))
            }
        }
        (dr as? AnimatedImageDrawable)?.apply {
            repeatCount = AnimatedImageDrawable.REPEAT_INFINITE
        }
    } catch (_: Throwable) {
        null
    }

    private fun decodePosterFromFile(file: File, onAnimated: ((Boolean) -> Unit)? = null): Bitmap? = try {
        val src = ImageDecoder.createSource(file)
        ImageDecoder.decodeBitmap(src) { dec, info, _ ->
            onAnimated?.invoke(info.isAnimated)
            dec.allocator = ImageDecoder.ALLOCATOR_SOFTWARE
            val longest = maxOf(info.size.width, info.size.height)
            if (longest > 1400) {
                val f = 1400f / longest
                dec.setTargetSize((info.size.width * f).toInt().coerceAtLeast(1), (info.size.height * f).toInt().coerceAtLeast(1))
            }
        }
    } catch (_: Throwable) {
        null
    }

    /** Returns true if the media container contains at least one audio track. */
    fun hasAudioTrack(file: File): Boolean {
        if (!file.exists() || file.length() <= 0L) return false
        val extractor = MediaExtractor()
        return try {
            extractor.setDataSource(file.absolutePath)
            for (i in 0 until extractor.trackCount) {
                val mime = extractor.getTrackFormat(i).getString(MediaFormat.KEY_MIME) ?: continue
                if (mime.startsWith("audio/")) return true
            }
            false
        } catch (_: Throwable) {
            false
        } finally {
            try {
                extractor.release()
            } catch (_: Throwable) {
            }
        }
    }

    private fun readVideoRotation(file: File, videoFormat: MediaFormat): Int {
        try {
            if (videoFormat.containsKey(MediaFormat.KEY_ROTATION)) {
                return videoFormat.getInteger(MediaFormat.KEY_ROTATION)
            }
        } catch (_: Throwable) {
        }
        val retriever = MediaMetadataRetriever()
        return try {
            retriever.setDataSource(file.absolutePath)
            retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_ROTATION)?.toIntOrNull() ?: 0
        } catch (_: Throwable) {
            0
        } finally {
            try {
                retriever.release()
            } catch (_: Throwable) {
            }
        }
    }

    /**
     * Losslessly remuxes [src] into [dst] keeping ONLY the video track and its original
     * rotation metadata, stripping every audio track without re-encoding.
     */
    fun remuxVideoOnly(src: File, dst: File): Boolean {
        if (!src.exists() || src.length() <= 0L) return false
        val extractor = MediaExtractor()
        var muxer: MediaMuxer? = null
        var muxerStarted = false
        return try {
            extractor.setDataSource(src.absolutePath)
            var videoTrackIndex = -1
            var videoFormat: MediaFormat? = null
            for (i in 0 until extractor.trackCount) {
                val fmt = extractor.getTrackFormat(i)
                val mime = fmt.getString(MediaFormat.KEY_MIME) ?: continue
                if (mime.startsWith("video/")) {
                    videoTrackIndex = i
                    videoFormat = fmt
                    break
                }
            }
            if (videoTrackIndex < 0 || videoFormat == null) return false

            val rotation = readVideoRotation(src, videoFormat)
            val maxInput = try {
                if (videoFormat.containsKey(MediaFormat.KEY_MAX_INPUT_SIZE)) {
                    videoFormat.getInteger(MediaFormat.KEY_MAX_INPUT_SIZE)
                } else {
                    1024 * 1024
                }
            } catch (_: Throwable) {
                1024 * 1024
            }
            val bufSize = maxInput.coerceIn(512 * 1024, 4 * 1024 * 1024)
            val buffer = ByteBuffer.allocateDirect(bufSize)
            val info = MediaCodec.BufferInfo()

            if (dst.exists()) dst.delete()
            muxer = MediaMuxer(dst.absolutePath, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
            if (rotation == 90 || rotation == 180 || rotation == 270) {
                muxer.setOrientationHint(rotation)
            }
            val outTrack = muxer.addTrack(videoFormat)
            muxer.start()
            muxerStarted = true

            extractor.selectTrack(videoTrackIndex)
            var sampleCount = 0
            while (true) {
                buffer.clear()
                val size = extractor.readSampleData(buffer, 0)
                if (size < 0) break
                val pts = extractor.sampleTime
                if (pts >= 0L) {
                    val sampleFlags = extractor.sampleFlags
                    var codecFlags = 0
                    if ((sampleFlags and MediaExtractor.SAMPLE_FLAG_SYNC) != 0) {
                        codecFlags = codecFlags or MediaCodec.BUFFER_FLAG_KEY_FRAME
                    }
                    if ((sampleFlags and MediaExtractor.SAMPLE_FLAG_PARTIAL_FRAME) != 0) {
                        codecFlags = codecFlags or MediaCodec.BUFFER_FLAG_PARTIAL_FRAME
                    }
                    info.offset = 0
                    info.size = size
                    info.presentationTimeUs = pts
                    info.flags = codecFlags
                    muxer.writeSampleData(outTrack, buffer, info)
                    sampleCount++
                }
                if (!extractor.advance()) break
            }
            muxer.stop()
            muxerStarted = false
            muxer.release()
            muxer = null
            sampleCount > 0 && dst.exists() && dst.length() > 0L && !hasAudioTrack(dst)
        } catch (_: Throwable) {
            try {
                if (dst.exists()) dst.delete()
            } catch (_: Throwable) {
            }
            false
        } finally {
            try {
                if (muxerStarted) muxer?.stop()
            } catch (_: Throwable) {
            }
            try {
                muxer?.release()
            } catch (_: Throwable) {
            }
            try {
                extractor.release()
            } catch (_: Throwable) {
            }
        }
    }

    /**
     * Ensures [file] contains no audio tracks by losslessly remuxing it in place if needed.
     * Safe to call on temporary staging files or preview clips on a background thread.
     */
    fun stripAudioInPlace(file: File): Boolean {
        if (!file.exists() || file.length() <= 0L) return false
        if (!hasAudioTrack(file)) return true
        val parent = file.parentFile ?: return false
        val tmp = File(parent, "staging_mute_${System.nanoTime()}_${file.name}")
        return try {
            if (!remuxVideoOnly(file, tmp)) {
                tmp.delete()
                return false
            }
            if (file.delete() && tmp.renameTo(file)) {
                true
            } else {
                tmp.copyTo(file, overwrite = true)
                tmp.delete()
                !hasAudioTrack(file)
            }
        } catch (_: Throwable) {
            tmp.delete()
            false
        }
    }

    /**
     * Automatically migrates an already-saved live wallpaper file to a video-only MP4 in the
     * background, writing to a new timestamped file atomically so active MediaPlayers are never
     * disrupted mid-read, then invokes [onMigrated] on the main thread.
     */
    fun migrateSavedWallpaperToVideoOnlyAsync(context: Context, key: String, onMigrated: () -> Unit) {
        val appCtx = context.applicationContext
        val prefs = Prefs.get(appCtx)
        val kind = MediaKind.fromPref(prefs.getString(Prefs.picKindKey(key), null))
        if (kind != MediaKind.VIDEO) return
        val mediaName = prefs.getString(Prefs.picPathKey(key), null) ?: return
        val src = File(appCtx.filesDir, mediaName)
        if (!src.exists() || src.length() <= 0L) return
        val lockKey = "$key:$mediaName"
        if (!remuxInFlight.add(lockKey)) return
        remuxExecutor.execute {
            try {
                if (!hasAudioTrack(src)) return@execute
                val newStamp = System.currentTimeMillis()
                val dst = Prefs.mediaFile(appCtx, key, "mp4", newStamp)
                val tmp = File(appCtx.filesDir, "staging_migrate_${key}_${newStamp}.mp4")
                val ok = remuxVideoOnly(src, tmp)
                if (!ok) {
                    tmp.delete()
                    return@execute
                }
                // Confirm the user did not replace this wallpaper while remuxing was running.
                if (prefs.getString(Prefs.picPathKey(key), null) != mediaName) {
                    tmp.delete()
                    return@execute
                }
                if (dst.exists()) dst.delete()
                if (!tmp.renameTo(dst)) {
                    tmp.copyTo(dst, overwrite = true)
                    tmp.delete()
                }
                if (!dst.exists() || dst.length() <= 0L) return@execute
                prefs.edit()
                    .putLong(key, newStamp)
                    .putString(Prefs.picKindKey(key), MediaKind.VIDEO.prefValue)
                    .putString(Prefs.picPathKey(key), dst.name)
                    .commit()
                Prefs.clearLiveMedia(appCtx, key, keepName = dst.name)
                mainHandler.post { onMigrated() }
            } catch (_: Throwable) {
            } finally {
                remuxInFlight.remove(lockKey)
            }
        }
    }

    /** Returns true if the device has a hardware H.264 decoder capable of 3840x2160 playback. */
    fun supportsHardware4k(): Boolean = try {
        val codecs = MediaCodecList(MediaCodecList.REGULAR_CODECS).codecInfos
        codecs.any { info ->
            if (info.isEncoder || !info.isHardwareAccelerated) return@any false
            val caps = try {
                info.getCapabilitiesForType(MediaFormat.MIMETYPE_VIDEO_AVC)
            } catch (_: Throwable) {
                null
            } ?: return@any false
            val vc = caps.videoCapabilities ?: return@any false
            vc.isSizeSupported(3840, 2160)
        }
    } catch (_: Throwable) {
        true
    }

    /**
     * Checks that a downloaded video file has a valid video track whose codec and dimensions
     * are supported by a hardware decoder (or regular decoder for <=1080p) on this device.
     */
    fun canDevicePlayVideo(file: File): Boolean {
        if (!file.exists() || file.length() <= 0L) return false
        val extractor = MediaExtractor()
        return try {
            extractor.setDataSource(file.absolutePath)
            var fmt: MediaFormat? = null
            for (i in 0 until extractor.trackCount) {
                val track = extractor.getTrackFormat(i)
                val mime = track.getString(MediaFormat.KEY_MIME) ?: continue
                if (mime.startsWith("video/")) {
                    fmt = track
                    break
                }
            }
            val videoFmt = fmt ?: return false
            val mime = videoFmt.getString(MediaFormat.KEY_MIME) ?: return false
            val w = if (videoFmt.containsKey(MediaFormat.KEY_WIDTH)) videoFmt.getInteger(MediaFormat.KEY_WIDTH) else 0
            val h = if (videoFmt.containsKey(MediaFormat.KEY_HEIGHT)) videoFmt.getInteger(MediaFormat.KEY_HEIGHT) else 0
            val fps = try {
                when {
                    !videoFmt.containsKey(MediaFormat.KEY_FRAME_RATE) -> 0.0
                    else -> try {
                        videoFmt.getInteger(MediaFormat.KEY_FRAME_RATE).toDouble()
                    } catch (_: Throwable) {
                        videoFmt.getFloat(MediaFormat.KEY_FRAME_RATE).toDouble()
                    }
                }
            } catch (_: Throwable) {
                0.0
            }
            val needsHw = maxOf(w, h) > 1920
            val codecs = MediaCodecList(MediaCodecList.REGULAR_CODECS).codecInfos
            for (info in codecs) {
                if (info.isEncoder) continue
                if (needsHw && !info.isHardwareAccelerated) continue
                val caps = try {
                    info.getCapabilitiesForType(mime)
                } catch (_: Throwable) {
                    continue
                }
                val vc = caps.videoCapabilities ?: continue
                val ok = when {
                    w <= 0 || h <= 0 -> true
                    fps > 0.0 -> vc.areSizeAndRateSupported(w, h, fps)
                    else -> vc.isSizeSupported(w, h)
                }
                if (ok) return true
            }
            false
        } catch (_: Throwable) {
            true
        } finally {
            try {
                extractor.release()
            } catch (_: Throwable) {
            }
        }
    }

    private fun extractVideoPoster(file: File): Bitmap? {
        val retriever = MediaMetadataRetriever()
        val raw = try {
            retriever.setDataSource(file.absolutePath)
            retriever.getFrameAtTime(0L, MediaMetadataRetriever.OPTION_CLOSEST_SYNC)
                ?: retriever.getFrameAtTime(500_000L, MediaMetadataRetriever.OPTION_CLOSEST_SYNC)
                ?: retriever.getFrameAtTime(-1L)
                ?: retriever.frameAtTime
        } catch (_: Throwable) {
            null
        } finally {
            try {
                retriever.release()
            } catch (_: Throwable) {
            }
        } ?: try {
            ThumbnailUtils.createVideoThumbnail(file, Size(960, 960), null)
        } catch (_: Throwable) {
            null
        } ?: return null

        val longest = maxOf(raw.width, raw.height)
        return if (longest > 2160) {
            val f = 2160f / longest
            val scaled = Bitmap.createScaledBitmap(raw, (raw.width * f).toInt().coerceAtLeast(1), (raw.height * f).toInt().coerceAtLeast(1), true)
            if (scaled !== raw) raw.recycle()
            scaled
        } else {
            raw
        }
    }

    private fun readHeaderBytes(context: Context, uri: Uri): ByteArray = try {
        context.contentResolver.openInputStream(uri)?.use { input ->
            val buf = ByteArray(64)
            val n = input.read(buf)
            if (n > 0) buf.copyOf(n) else ByteArray(0)
        } ?: ByteArray(0)
    } catch (_: Throwable) {
        ByteArray(0)
    }

    private fun looksLikeGif(h: ByteArray): Boolean =
        h.size >= 6 && h[0] == 'G'.code.toByte() && h[1] == 'I'.code.toByte() && h[2] == 'F'.code.toByte() && h[3] == '8'.code.toByte()

    private fun looksLikeAnimatedWebp(h: ByteArray): Boolean {
        if (h.size < 16) return false
        val riff = h[0] == 'R'.code.toByte() && h[1] == 'I'.code.toByte() && h[2] == 'F'.code.toByte() && h[3] == 'F'.code.toByte()
        val webp = h[8] == 'W'.code.toByte() && h[9] == 'E'.code.toByte() && h[10] == 'B'.code.toByte() && h[11] == 'P'.code.toByte()
        if (!riff || !webp) return false
        val ascii = String(h, Charsets.ISO_8859_1)
        return ascii.contains("ANIM") || ascii.contains("VP8X")
    }

    /**
     * Single shared center-crop scale calculation used identically by both the still poster
     * placeholder and LiveVideoView so crossfading never shifts or jumps.
     */
    fun computeBackdropCropScale(
        frameW: Float,
        frameH: Float,
        mediaW: Int,
        mediaH: Int,
        zoom: Float = 1f,
    ): Float {
        if (frameW <= 0f || frameH <= 0f || mediaW <= 0 || mediaH <= 0) return 1f
        return max(frameW / mediaW.toFloat(), frameH / mediaH.toFloat()) * zoom
    }

    private fun looksLikeVideo(h: ByteArray): Boolean {
        if (h.size < 12) return false
        // MP4 / MOV / 3GP: "ftyp" at offset 4
        if (h[4] == 'f'.code.toByte() && h[5] == 't'.code.toByte() && h[6] == 'y'.code.toByte() && h[7] == 'p'.code.toByte()) return true
        // WebM / MKV: EBML header 0x1A 0x45 0xDF 0xA3
        if (h[0] == 0x1A.toByte() && h[1] == 0x45.toByte() && h[2] == 0xDF.toByte() && h[3] == 0xA3.toByte()) return true
        return false
    }
}

/**
 * Hardware-accelerated, muted, looping TextureView video player designed for both
 * Halo's live island overlay and the Pictures settings preview cards.
 * Plays completely silently (never requests audio focus or interrupts user music),
 * applies crisp center-crop transforms with optional breathing zoom, and pauses
 * automatically whenever hidden or off-screen.
 */
class LiveVideoView(context: Context) : TextureView(context), TextureView.SurfaceTextureListener {
    private var player: MediaPlayer? = null
    private var surface: Surface? = null
    private var prepared = false
    private var videoW = 0
    private var videoH = 0
    private val cropMatrix = Matrix()
    private var currentPath: String? = null
    private var currentStamp: Long = -1L
    private var viewportW = 0f
    private var viewportH = 0f
    private var viewportCx = -1f
    private var viewportCy = -1f
    private var errorRetries = 0
    private val retryPrepare = Runnable {
        if (activePlayback && isAttachedToWindow && isAvailable && player == null && videoFile != null) {
            startPrepare(surfaceTexture)
        }
    }

    var state: LivePlaybackState = LivePlaybackState.OFF
        private set

    /** True once the decoder has actually rendered its first frame onto the SurfaceTexture. */
    var firstFrameRendered: Boolean = false
        private set

    /** True once the hardware codec or SurfaceTexture has confirmed at least one rendered frame. */
    private var decoderRenderedFrame: Boolean = false

    /** True once a valid crop transform for the current layout and viewport has been applied. */
    var transformReady: Boolean = false
        private set

    /** When true (island overlay), never compute a full-view uncropped transform before setViewport(). */
    var requireExplicitViewport: Boolean = false

    var onStateChanged: ((LivePlaybackState) -> Unit)? = null

    private fun transitionState(next: LivePlaybackState) {
        if (state == next) return
        state = next
        onStateChanged?.invoke(next)
    }

    /** Subtle scale multiplier (e.g. 1.06 -> 1.0) during liquid open transitions. */
    var zoomScale: Float = 1f
        set(v) {
            if (field == v) return
            field = v
            applyTransform()
        }

    var activePlayback: Boolean = false
        set(v) {
            if (field == v) return
            field = v
            syncPlayback()
        }

    var videoFile: File? = null
        private set

    fun currentVideoStamp(): Long = currentStamp

    fun setVideo(file: File?, stamp: Long = file?.lastModified() ?: 0L) {
        val nextPath = file?.absolutePath
        val effectiveStamp = if (stamp > 0L) stamp else (file?.lastModified() ?: 0L)
        if (nextPath == currentPath && effectiveStamp == currentStamp && player != null) {
            videoFile = file
            syncPlayback()
            return
        }
        removeCallbacks(retryPrepare)
        errorRetries = 0
        videoFile = file
        currentPath = nextPath
        currentStamp = effectiveStamp
        videoW = 0
        videoH = 0
        firstFrameRendered = false
        decoderRenderedFrame = false
        transformReady = false
        animate().cancel()
        alpha = 0f
        releasePlayer()
        if (file == null) {
            transitionState(LivePlaybackState.OFF)
            return
        }
        transitionState(LivePlaybackState.LOADING)
        if (isAvailable) {
            startPrepare(surfaceTexture)
        }
    }

    init {
        isOpaque = false
        surfaceTextureListener = this
    }

    /**
     * Prepares the player for hiding without resetting the viewport transform to full size,
     * preventing a stale or full-frame flash on repeat triggers. Keeps [firstFrameRendered]
     * intact when the same MediaPlayer stays prepared on the same SurfaceTexture so reopening
     * while the parent host is at alpha 0 cannot deadlock TextureView.onSurfaceTextureUpdated.
     */
    fun prepareForHide() {
        removeCallbacks(retryPrepare)
        activePlayback = false
        animate().cancel()
        if (!prepared || player == null) {
            alpha = 0f
            firstFrameRendered = false
            decoderRenderedFrame = false
        }
    }

    fun currentViewportSummary(): String =
        "cx=${viewportCx.toInt()},cy=${viewportCy.toInt()},w=${viewportW.toInt()},h=${viewportH.toInt()},z=${"%.3f".format(zoomScale)},rdy=$transformReady,f1=$firstFrameRendered"

    fun setViewport(cx: Float, cy: Float, vw: Float, vh: Float, zoom: Float = zoomScale) {
        if (kotlin.math.abs(viewportCx - cx) < 0.25f &&
            kotlin.math.abs(viewportCy - cy) < 0.25f &&
            kotlin.math.abs(viewportW - vw) < 0.25f &&
            kotlin.math.abs(viewportH - vh) < 0.25f &&
            kotlin.math.abs(zoomScale - zoom) < 0.0005f
        ) {
            if (!transformReady) applyTransform()
            return
        }
        viewportCx = cx
        viewportCy = cy
        viewportW = vw
        viewportH = vh
        if (zoomScale != zoom) {
            zoomScale = zoom
        } else {
            applyTransform()
        }
    }

    fun clearViewport() {
        if (requireExplicitViewport || isShown || alpha > 0.001f) return
        if (viewportW == 0f && viewportH == 0f && viewportCx < 0f && viewportCy < 0f) return
        viewportW = 0f
        viewportH = 0f
        viewportCx = -1f
        viewportCy = -1f
        applyTransform()
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        applyTransform()
    }

    override fun onSurfaceTextureAvailable(st: SurfaceTexture, width: Int, height: Int) {
        if (videoFile != null) startPrepare(st)
    }

    override fun onSurfaceTextureSizeChanged(st: SurfaceTexture, width: Int, height: Int) {
        applyTransform()
        if (activePlayback && videoFile != null) {
            if (player == null) {
                startPrepare(st)
            } else {
                syncPlayback()
            }
        }
    }

    override fun onVisibilityChanged(changedView: android.view.View, visibility: Int) {
        super.onVisibilityChanged(changedView, visibility)
        if (visibility == VISIBLE && activePlayback && videoFile != null) {
            syncPlayback()
        }
    }

    override fun onSurfaceTextureDestroyed(st: SurfaceTexture): Boolean {
        removeCallbacks(retryPrepare)
        firstFrameRendered = false
        decoderRenderedFrame = false
        transformReady = false
        releasePlayer()
        transitionState(if (videoFile != null) LivePlaybackState.PAUSED else LivePlaybackState.OFF)
        return true
    }

    private fun markFirstFrameRendered() {
        if (!prepared || firstFrameRendered || videoW <= 0 || videoH <= 0) return
        if (!transformReady) {
            applyTransform()
            if (!transformReady) return
        }
        firstFrameRendered = true
        animate().cancel()
        alpha = 1f
        transitionState(if (activePlayback) LivePlaybackState.PLAYING else LivePlaybackState.PAUSED)
    }

    override fun onSurfaceTextureUpdated(st: SurfaceTexture) {
        if (!prepared || videoW <= 0 || videoH <= 0) return
        decoderRenderedFrame = true
        if (!firstFrameRendered) {
            markFirstFrameRendered()
        }
    }

    override fun onDetachedFromWindow() {
        removeCallbacks(retryPrepare)
        firstFrameRendered = false
        decoderRenderedFrame = false
        transformReady = false
        releasePlayer()
        transitionState(LivePlaybackState.OFF)
        super.onDetachedFromWindow()
    }

    private fun startPrepare(st: SurfaceTexture?) {
        val file = videoFile ?: return
        if (st == null || !file.exists()) return
        releasePlayer()
        try {
            val s = Surface(st)
            surface = s
            alpha = 0f
            val mp = MediaPlayer().apply {
                // Never allow playback capture (screen recorders) to pick up wallpaper audio and
                // never request audio focus so music apps like Spotify play and record untouched.
                val attrs = AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_MEDIA)
                    .setContentType(AudioAttributes.CONTENT_TYPE_MOVIE)
                    .apply {
                        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                            setAllowedCapturePolicy(AudioAttributes.ALLOW_CAPTURE_BY_NONE)
                        }
                    }
                    .build()
                setAudioAttributes(attrs)
                setSurface(s)
                setDataSource(file.absolutePath)
                isLooping = true
                setVolume(0f, 0f)
                setOnVideoSizeChangedListener { _, w, h ->
                    videoW = w
                    videoH = h
                    applyTransform()
                }
                setOnInfoListener { _, what, _ ->
                    if (what == MediaPlayer.MEDIA_INFO_VIDEO_RENDERING_START) {
                        decoderRenderedFrame = true
                        markFirstFrameRendered()
                    }
                    false
                }
                setOnPreparedListener { p ->
                    prepared = true
                    errorRetries = 0
                    videoW = p.videoWidth
                    videoH = p.videoHeight
                    applyTransform()
                    p.setVolume(0f, 0f)
                    // Belt-and-suspenders: deselect any audio track if a legacy container still has one.
                    try {
                        val tracks = p.trackInfo
                        for (i in tracks.indices) {
                            if (tracks[i].trackType == MediaPlayer.TrackInfo.MEDIA_TRACK_TYPE_AUDIO) {
                                p.deselectTrack(i)
                            }
                        }
                    } catch (_: Throwable) {
                    }
                    if (activePlayback) {
                        try {
                            p.start()
                        } catch (_: Throwable) {
                        }
                    } else {
                        try {
                            p.seekTo(1)
                        } catch (_: Throwable) {
                        }
                    }
                    // Keep alpha at 0 until onSurfaceTextureUpdated confirms the first real
                    // decoded frame is rendered at the right crop, then crossfade cleanly once.
                }
                setOnErrorListener { _, _, _ ->
                    // Recover automatically from transient hardware codec/encoder contention
                    // (e.g. starting screen recording) or SurfaceTexture resize resets.
                    firstFrameRendered = false
                    decoderRenderedFrame = false
                    releasePlayer()
                    if (activePlayback && isAttachedToWindow && errorRetries < 4 && videoFile != null) {
                        transitionState(LivePlaybackState.LOADING)
                        errorRetries++
                        removeCallbacks(retryPrepare)
                        postDelayed(retryPrepare, 280L * errorRetries)
                    } else {
                        transitionState(if (videoFile == null) LivePlaybackState.OFF else LivePlaybackState.PAUSED)
                    }
                    true
                }
                prepareAsync()
            }
            player = mp
        } catch (_: Throwable) {
            releasePlayer()
        }
    }

    private fun syncPlayback() {
        if (videoFile == null) {
            transitionState(LivePlaybackState.OFF)
            return
        }
        val p = player ?: run {
            if (isAvailable && activePlayback) {
                transitionState(LivePlaybackState.LOADING)
                startPrepare(surfaceTexture)
            } else {
                transitionState(LivePlaybackState.PAUSED)
            }
            return
        }
        if (!prepared) {
            if (activePlayback) transitionState(LivePlaybackState.LOADING)
            return
        }
        try {
            if (activePlayback) {
                if (p.isPlaying && firstFrameRendered && state == LivePlaybackState.PLAYING) {
                    if (alpha < 0.99f) {
                        animate().cancel()
                        alpha = 1f
                    }
                    return
                }
                if (!p.isPlaying) {
                    p.setVolume(0f, 0f)
                    p.start()
                }
                if (firstFrameRendered) {
                    if (alpha < 0.99f) {
                        animate().cancel()
                        alpha = 1f
                    }
                    transitionState(LivePlaybackState.PLAYING)
                } else {
                    transitionState(LivePlaybackState.LOADING)
                }
            } else {
                if (p.isPlaying) p.pause()
                transitionState(LivePlaybackState.PAUSED)
            }
        } catch (_: Throwable) {
            firstFrameRendered = false
            decoderRenderedFrame = false
            releasePlayer()
            if (activePlayback && isAvailable && videoFile != null) {
                transitionState(LivePlaybackState.LOADING)
                startPrepare(surfaceTexture)
            } else {
                transitionState(LivePlaybackState.PAUSED)
            }
        }
    }

    fun applyTransform() {
        val tw = width.toFloat()
        val th = height.toFloat()
        if (tw <= 1f || th <= 1f || videoW <= 0 || videoH <= 0) {
            transformReady = false
            return
        }
        if (requireExplicitViewport && (viewportW <= 1f || viewportH <= 1f || viewportCx < 0f || viewportCy < 0f)) {
            transformReady = false
            return
        }
        val targetW = if (viewportW > 1f) viewportW else tw
        val targetH = if (viewportH > 1f) viewportH else th
        val cx = if (viewportCx >= 0f) viewportCx else tw / 2f
        val cy = if (viewportCy >= 0f) viewportCy else th / 2f
        val fill = LiveMedia.computeBackdropCropScale(targetW, targetH, videoW, videoH, zoomScale)
        val scaleX = (videoW * fill) / tw
        val scaleY = (videoH * fill) / th
        cropMatrix.reset()
        cropMatrix.setScale(scaleX, scaleY, tw / 2f, th / 2f)
        cropMatrix.postTranslate(cx - tw / 2f, cy - th / 2f)
        setTransform(cropMatrix)
        transformReady = true
        if (decoderRenderedFrame && !firstFrameRendered && prepared) {
            markFirstFrameRendered()
        }
        // Critical on HWUI (Android 10+): TextureView.setTransform() only invalidates its parent,
        // NOT the TextureView itself, so TextureView.draw() -> applyTransformMatrix() wouldn't run
        // until the next decoded video frame arrives (leaving a pill-sized box inside an expanded
        // card until a frame arrives and snaps it). Explicitly invalidate this TextureView so the
        // new cropMatrix applies to TextureLayer on this exact VSync frame.
        invalidate()
    }

    fun releasePlayer() {
        prepared = false
        videoW = 0
        videoH = 0
        transformReady = false
        try {
            player?.setSurface(null)
            player?.stop()
        } catch (_: Throwable) {
        }
        try {
            player?.release()
        } catch (_: Throwable) {
        }
        player = null
        try {
            surface?.release()
        } catch (_: Throwable) {
        }
        surface = null
    }
}
