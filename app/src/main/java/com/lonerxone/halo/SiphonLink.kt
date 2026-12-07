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
