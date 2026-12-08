package com.lonerxone.halo

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import org.json.JSONArray

/**
 * Companion bridge to SIPHON (com.lonerxone.siphon).
 * Everything here activates only when both HALO and SIPHON are installed on the device.
 */
object SiphonLink {
    const val PACKAGE = "com.lonerxone.siphon"
    private val BRIDGE_URI: Uri = Uri.parse("content://com.lonerxone.siphon.bridge")

    data class FormatOption(
        val formatId: String,
        val label: String,
        val ext: String,
        val sizeBytes: Long,
        val formattedSize: String,
        val isAudioOnly: Boolean,
        val isGif: Boolean = false,
        val mediaKind: String = "VIDEO",
    )

    data class InspectResult(
        val ok: Boolean,
        val error: String? = null,
        val url: String = "",
        val title: String = "",
        val site: String = "",
        val thumbnailUrl: String? = null,
        val durationSeconds: Long = 0L,
        val formattedDuration: String = "",
        val isDirectFile: Boolean = false,
        val isWifi: Boolean = false,
        val activeCount: Int = 0,
        val formats: List<FormatOption> = emptyList(),
    )

    data class EnqueueResult(
        val ok: Boolean,
        val message: String,
    )

    data class ActiveDownload(
        val id: String,
        val title: String,
        val site: String,
        val progress: Float,
        val speedBps: Long,
        val etaSeconds: Long,
        val status: String,
        val detail: String,
        val done: Boolean,
    )

    @Volatile
    private var cachedIcon: android.graphics.Bitmap? = null

    fun isInstalled(context: Context): Boolean = try {
        context.packageManager.getPackageInfo(PACKAGE, 0)
        true
    } catch (_: Exception) {
        false
    }

    fun inspect(context: Context, url: String): InspectResult {
        if (!isInstalled(context)) {
            return InspectResult(ok = false, error = "SIPHON is not installed on this phone.")
        }
        return try {
            val reply = context.contentResolver.call(BRIDGE_URI, "inspect", url.trim(), null)
                ?: return InspectResult(ok = false, error = "Update SIPHON to the latest build so Halo can connect.")
            if (!reply.getBoolean("ok", false)) {
                return InspectResult(ok = false, error = reply.getString("error") ?: "Could not inspect this link.")
            }
            val formats = parseFormats(reply.getString("formatsJson").orEmpty())
            InspectResult(
                ok = true,
                url = reply.getString("url") ?: url.trim(),
                title = reply.getString("title") ?: "Download",
                site = reply.getString("site") ?: "Web",
                thumbnailUrl = reply.getString("thumbnailUrl"),
                durationSeconds = reply.getLong("durationSeconds", 0L),
                formattedDuration = reply.getString("formattedDuration").orEmpty(),
                isDirectFile = reply.getBoolean("isDirectFile", false),
                isWifi = reply.getBoolean("isWifi", false),
                activeCount = reply.getInt("activeCount", 0),
                formats = formats,
            )
        } catch (e: Exception) {
            InspectResult(ok = false, error = "Could not reach SIPHON. Make sure SIPHON is updated.")
        }
    }

    fun enqueue(
        context: Context,
        meta: InspectResult,
        format: FormatOption,
        wifiOnly: Boolean,
    ): EnqueueResult {
        if (!isInstalled(context)) {
            return EnqueueResult(false, "SIPHON is not installed.")
        }
        return try {
            val extras = Bundle().apply {
                putString("title", meta.title)
                putString("site", meta.site)
                putString("thumbnailUrl", meta.thumbnailUrl)
                putLong("durationSeconds", meta.durationSeconds)
                putString("formatId", format.formatId)
                putString("formatLabel", format.label)
                putString("ext", format.ext)
                putLong("sizeBytes", format.sizeBytes)
                putBoolean("isDirectFile", meta.isDirectFile)
                putBoolean("isAudioOnly", format.isAudioOnly)
                putString("mode", if (wifiOnly) "WIFI_ONLY" else "MOBILE_DATA_NOW")
            }
            val reply = context.contentResolver.call(BRIDGE_URI, "enqueue", meta.url, extras)
                ?: return EnqueueResult(false, "SIPHON did not respond.")
            val ok = reply.getBoolean("ok", false)
            val msg = if (ok) {
                reply.getString("message") ?: "Sent to SIPHON"
            } else {
                reply.getString("error") ?: "Could not send to SIPHON"
            }
            EnqueueResult(ok, msg)
        } catch (_: Exception) {
            EnqueueResult(false, "Could not send download to SIPHON.")
        }
    }

    fun activeCount(context: Context): Int {
        if (!isInstalled(context)) return 0
        return try {
            val reply = context.contentResolver.call(BRIDGE_URI, "ping", null, null)
            reply?.getInt("activeCount", 0) ?: 0
        } catch (_: Exception) {
            0
        }
    }

    /**
     * Reads exact live download progress directly from SIPHON's Room database via ContentProvider,
     * bypassing Android / One UI notification throttling so Halo stays 100% locked in sync.
     */
    fun activeDownloads(context: Context): List<ActiveDownload>? {
        if (!isInstalled(context)) return null
        return try {
            val reply = context.contentResolver.call(BRIDGE_URI, "active_downloads", null, null) ?: return null
            if (!reply.getBoolean("ok", false)) return null
            val raw = reply.getString("activeJson").orEmpty()
            if (raw.isBlank()) return emptyList()
            val arr = JSONArray(raw)
            (0 until arr.length()).mapNotNull { i ->
                val o = arr.optJSONObject(i) ?: return@mapNotNull null
                val id = o.optString("id", "").trim()
                if (id.isEmpty()) return@mapNotNull null
                val done = o.optBoolean("done", false)
                val status = o.optString("status", "DOWNLOADING")
                val pctRaw = o.optDouble("progress", 0.0).toFloat()
                val speed = o.optLong("speedBps", 0L)
                val eta = o.optLong("etaSeconds", 0L)
                val prog = when {
                    done -> 1f
                    pctRaw > 0.05f -> (pctRaw / 100f).coerceIn(0f, 1f)
                    status == "MOVING" -> 0.98f
                    else -> -1f
                }
                val detail = o.optString("detail", "").ifBlank {
                    when {
                        done -> "Saved"
                        status == "MOVING" -> "Saving file"
                        else -> {
                            val spd = formatSpeed(speed)
                            val etaStr = formatEta(eta)
                            listOf(spd, etaStr).filter { it.isNotEmpty() }.joinToString(" · ")
                                .ifBlank { "Starting" }
                        }
                    }
                }
                ActiveDownload(
                    id = id,
                    title = o.optString("title", "Download").ifBlank { "Download" },
                    site = o.optString("site", ""),
                    progress = prog,
                    speedBps = speed,
                    etaSeconds = eta,
                    status = status,
                    detail = detail,
                    done = done,
                )
            }
        } catch (_: Exception) {
            null
        }
    }

    fun controlDownload(context: Context, downloadId: String, action: String): Boolean {
        if (!isInstalled(context) || downloadId.isBlank()) return false
        return try {
            val extras = Bundle().apply { putString("action", action) }
            val reply = context.contentResolver.call(BRIDGE_URI, "control_download", downloadId, extras)
            reply?.getBoolean("ok", false) == true
        } catch (_: Exception) {
            false
        }
    }

    fun appIcon(context: Context): android.graphics.Bitmap? {
        cachedIcon?.let { return it }
        return try {
            val dr = context.packageManager.getApplicationIcon(PACKAGE)
            val sz = (48 * context.resources.displayMetrics.density).toInt().coerceAtLeast(48)
            val bmp = android.graphics.Bitmap.createBitmap(sz, sz, android.graphics.Bitmap.Config.ARGB_8888)
            val canvas = android.graphics.Canvas(bmp)
            dr.setBounds(0, 0, sz, sz)
            dr.draw(canvas)
            cachedIcon = bmp
            bmp
        } catch (_: Exception) {
            null
        }
    }

    fun launchPendingIntent(context: Context): android.app.PendingIntent? = try {
        val launch = context.packageManager.getLaunchIntentForPackage(PACKAGE)
            ?.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        if (launch != null) {
            android.app.PendingIntent.getActivity(
                context,
                9401,
                launch,
                android.app.PendingIntent.FLAG_UPDATE_CURRENT or android.app.PendingIntent.FLAG_IMMUTABLE,
            )
        } else null
    } catch (_: Exception) {
        null
    }

    private fun formatSpeed(bps: Long): String {
        if (bps <= 0L) return ""
        val kb = bps / 1024.0
        val mb = kb / 1024.0
        return if (mb >= 1.0) String.format(java.util.Locale.US, "%.1f MB/s", mb)
        else String.format(java.util.Locale.US, "%.0f KB/s", kb)
    }

    private fun formatEta(seconds: Long): String {
        if (seconds <= 0L) return ""
        val m = seconds / 60L
        val s = seconds % 60L
        return if (m > 0L) String.format(java.util.Locale.US, "%dm %02ds left", m, s)
        else String.format(java.util.Locale.US, "%ds left", s)
    }

    fun openSiphon(context: Context) {
        try {
            val launch = context.packageManager.getLaunchIntentForPackage(PACKAGE) ?: return
            launch.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            context.startActivity(launch)
        } catch (_: Exception) {
        }
    }

    private fun parseFormats(raw: String): List<FormatOption> {
        if (raw.isBlank()) return emptyList()
        return try {
            val arr = JSONArray(raw)
            (0 until arr.length()).mapNotNull { i ->
                val o = arr.optJSONObject(i) ?: return@mapNotNull null
                val formatId = o.optString("formatId", "best")
                val label = o.optString("label", "Best quality")
                val ext = o.optString("ext", "mp4")
                val isAudio = o.optBoolean("isAudioOnly", false)
                val lowerExt = ext.lowercase()
                val isGif = o.optBoolean("isGif", lowerExt == "gif" || formatId.startsWith("gif:") || label.contains("gif", ignoreCase = true))
                val kind = o.optString("mediaKind", "").ifBlank {
                    when {
                        isGif -> "GIF"
                        isAudio || lowerExt in setOf("mp3", "m4a", "aac", "opus", "ogg", "flac", "wav") -> "AUDIO"
                        lowerExt in setOf("jpg", "jpeg", "png", "webp", "avif", "heic") || formatId.startsWith("img:") -> "IMAGE"
                        lowerExt in setOf("mp4", "mkv", "webm", "mov", "m4v", "ts") || formatId.startsWith("vid:") -> "VIDEO"
                        else -> "FILE"
                    }
                }
                FormatOption(
                    formatId = formatId,
                    label = label,
                    ext = ext,
                    sizeBytes = o.optLong("sizeBytes", 0L),
                    formattedSize = o.optString("formattedSize", ""),
                    isAudioOnly = isAudio,
                    isGif = isGif,
                    mediaKind = kind,
                )
            }
        } catch (_: Exception) {
            emptyList()
        }
    }
}
