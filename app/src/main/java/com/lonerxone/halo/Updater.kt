package com.lonerxone.halo

import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.PackageInstaller
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.widget.Toast
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL
import java.util.concurrent.ConcurrentHashMap

/**
 * In-app updates from GitHub Releases: check the latest release, download the
 * APK straight into Android's package installer, and let Android show its
 * "Update this app?" confirmation. Works while the repo is public.
 *
 * Uses ETag conditional requests on the GitHub API (304 responses cost zero
 * rate-limit quota) and automatically falls back to GitHub's web release
 * endpoints whenever api.github.com returns 403/429 (shared WiFi or carrier
 * NAT IP rate limits).
 */
object Updater {
    const val REPO = "LONERXONE-ops/halo"
    private const val USER_AGENT = "Halo-Android"

    data class Release(val tag: String, val build: Int, val notes: String, val apkUrl: String?, val size: Long)

    sealed class Check {
        data class Ok(val release: Release) : Check()
        object NotPublic : Check()
        data class Error(val message: String) : Check()
    }

    private val main by lazy { Handler(Looper.getMainLooper()) }
    private val etagByRepo = ConcurrentHashMap<String, String>()
    private val cachedByRepo = ConcurrentHashMap<String, Release>()
    @Volatile private var apiBlockedUntilMs = 0L

    /** "v0.1.12" -> 12 (the build number is the last part). */
    fun buildOf(tag: String): Int = tag.substringAfterLast('.').filter { it.isDigit() }.toIntOrNull() ?: 0

    fun check(repo: String = REPO, done: (Check) -> Unit) {
        Thread {
            val result = fetchLatest(repo)
            main.post { done(result) }
        }.start()
    }

    /** Synchronous latest release check shared by the Updates page and background UpdateWatch. */
    fun fetchLatest(repo: String = REPO): Check {
        val now = System.currentTimeMillis()
        if (now < apiBlockedUntilMs) {
            return fetchLatestViaWeb(repo)
        }
        val apiResult = fetchLatestViaApi(repo)
        if (apiResult != null) return apiResult
        return fetchLatestViaWeb(repo)
    }

    /**
     * Tries the GitHub Releases API with ETag caching. Returns null when the API
     * is rate-limited (403/429) or transiently unavailable so the caller falls back
     * seamlessly to GitHub's web release endpoints.
     */
    private fun fetchLatestViaApi(repo: String): Check? {
        return try {
            val c = URL("https://api.github.com/repos/$repo/releases/latest").openConnection() as HttpURLConnection
            try {
                c.setRequestProperty("Accept", "application/vnd.github+json")
                c.setRequestProperty("User-Agent", USER_AGENT)
                etagByRepo[repo]?.let { c.setRequestProperty("If-None-Match", it) }
                c.connectTimeout = 10_000
                c.readTimeout = 10_000
                when (c.responseCode) {
                    200 -> {
                        val json = JSONObject(c.inputStream.bufferedReader().use { it.readText() })
                        val tag = json.optString("tag_name")
                        val assets = json.optJSONArray("assets")
                        var url: String? = null
                        var size = 0L
                        if (assets != null) {
                            for (i in 0 until assets.length()) {
                                val a = assets.getJSONObject(i)
                                if (a.optString("name").endsWith(".apk")) {
                                    url = a.optString("browser_download_url")
                                    size = a.optLong("size")
                                    break
                                }
                            }
                        }
                        val rel = Release(tag, buildOf(tag), json.optString("body").trim(), url, size)
                        c.getHeaderField("ETag")?.takeIf { it.isNotBlank() }?.let { etagByRepo[repo] = it }
                        cachedByRepo[repo] = rel
                        Check.Ok(rel)
                    }
                    304 -> {
                        cachedByRepo[repo]?.let { Check.Ok(it) }
                    }
                    403, 429 -> {
                        recordApiRateLimit(c.getHeaderField("X-RateLimit-Reset"))
                        null
                    }
                    404 -> Check.NotPublic
                    else -> null
                }
            } finally {
                c.disconnect()
            }
        } catch (_: Exception) {
            null
        }
    }

    private fun recordApiRateLimit(resetHeader: String?) {
        val now = System.currentTimeMillis()
        val resetSec = resetHeader?.trim()?.toLongOrNull()
        val until = if (resetSec != null && resetSec > 0L) {
            val target = resetSec * 1000L + 5_000L
            target.coerceIn(now + 2 * 60_000L, now + 65 * 60_000L)
        } else {
            now + 15 * 60_000L
        }
        if (until > apiBlockedUntilMs) apiBlockedUntilMs = until
    }

    /**
     * Rate-limit-free release lookup using github.com web endpoints:
     * 1) /releases/latest 302 Location header -> exact latest tag
     * 2) /releases/expanded_assets/<tag> -> exact .apk asset download URL
     * 3) HEAD on the .apk URL -> exact file size for progress display
     * 4) /releases.atom -> clean release notes for the tag
     */
    private fun fetchLatestViaWeb(repo: String): Check {
        return try {
            val (tag, notPublic) = fetchLatestTagViaRedirect(repo)
            if (notPublic) return Check.NotPublic
            if (tag.isNullOrBlank()) return Check.Error("Couldn't reach GitHub right now")

            var apkUrl = fetchApkUrlFromExpandedAssets(repo, tag)
            if (apkUrl == null && repo.equals(REPO, ignoreCase = true)) {
                apkUrl = "https://github.com/$repo/releases/download/$tag/Halo-${tag.removePrefix("v")}.apk"
            }
            val size = if (apkUrl != null) headContentLength(apkUrl) else 0L
            val notes = fetchNotesFromAtom(repo, tag)
            val rel = Release(tag, buildOf(tag), notes, apkUrl, size)
            cachedByRepo[repo] = rel
            Check.Ok(rel)
        } catch (e: Exception) {
            cachedByRepo[repo]?.let { return Check.Ok(it) }
            Check.Error(e.message ?: "No connection")
        }
    }

    private fun fetchLatestTagViaRedirect(repo: String): Pair<String?, Boolean> {
        val url = "https://github.com/$repo/releases/latest"
        for (method in arrayOf("HEAD", "GET")) {
            val c = URL(url).openConnection() as HttpURLConnection
            try {
                c.requestMethod = method
                c.instanceFollowRedirects = false
                c.setRequestProperty("User-Agent", USER_AGENT)
                c.connectTimeout = 10_000
                c.readTimeout = 10_000
                when (val code = c.responseCode) {
                    301, 302, 303, 307, 308 -> {
                        val loc = c.getHeaderField("Location")
                        val tag = extractTagFromLocation(loc)
                        if (!tag.isNullOrBlank()) return tag to false
                    }
                    404 -> return null to true
                    405 -> continue
                    200 -> {
                        if (method == "GET") {
                            val finalTag = extractTagFromLocation(c.url?.toString())
                            if (!finalTag.isNullOrBlank()) return finalTag to false
                        }
                    }
                    else -> {
                        if (code >= 500) return null to false
                    }
                }
            } finally {
                c.disconnect()
            }
        }
        return null to false
    }

    private fun fetchApkUrlFromExpandedAssets(repo: String, tag: String): String? = try {
        val c = URL("https://github.com/$repo/releases/expanded_assets/$tag").openConnection() as HttpURLConnection
        try {
            c.setRequestProperty("User-Agent", USER_AGENT)
            c.connectTimeout = 10_000
            c.readTimeout = 10_000
            if (c.responseCode != 200) {
                null
            } else {
                val html = c.inputStream.bufferedReader().use { it.readText() }
                extractApkUrlFromAssetsHtml(html)
            }
        } finally {
            c.disconnect()
        }
    } catch (_: Exception) {
        null
    }

    private fun headContentLength(initialUrl: String): Long = try {
        var current = initialUrl
        var size = 0L
        for (hop in 0 until 4) {
            val c = URL(current).openConnection() as HttpURLConnection
            try {
                c.requestMethod = "HEAD"
                c.instanceFollowRedirects = false
                c.setRequestProperty("User-Agent", USER_AGENT)
                c.connectTimeout = 8_000
                c.readTimeout = 8_000
                when (c.responseCode) {
                    200 -> {
                        size = c.contentLengthLong.coerceAtLeast(0L)
                        break
                    }
                    301, 302, 303, 307, 308 -> {
                        val next = c.getHeaderField("Location") ?: break
                        current = if (next.startsWith("http")) next else URL(URL(current), next).toString()
                    }
                    else -> break
                }
            } finally {
                c.disconnect()
            }
        }
        size
    } catch (_: Exception) {
        0L
    }

    private fun fetchNotesFromAtom(repo: String, tag: String): String = try {
        val c = URL("https://github.com/$repo/releases.atom").openConnection() as HttpURLConnection
        try {
            c.setRequestProperty("User-Agent", USER_AGENT)
            c.connectTimeout = 8_000
            c.readTimeout = 8_000
            if (c.responseCode != 200) {
                ""
            } else {
                val xml = c.inputStream.bufferedReader().use { it.readText() }
                extractNotesFromAtom(xml, tag)
            }
        } finally {
            c.disconnect()
        }
    } catch (_: Exception) {
        ""
    }

    internal fun extractTagFromLocation(location: String?): String? {
        if (location.isNullOrBlank()) return null
        val marker = "/releases/tag/"
        val idx = location.indexOf(marker)
        if (idx < 0) return null
        val tail = location.substring(idx + marker.length)
            .substringBefore('?')
            .substringBefore('#')
            .trim('/')
            .trim()
        return tail.ifEmpty { null }
    }

    private val APK_HREF_REGEX = Regex("""href="((?:https://github\.com)?/[^"\s]+/releases/download/[^"\s]+\.apk)"""", RegexOption.IGNORE_CASE)
    private val ATOM_ENTRY_REGEX = Regex("""<entry>.*?</entry>""", setOf(RegexOption.DOT_MATCHES_ALL, RegexOption.IGNORE_CASE))
    private val ATOM_CONTENT_REGEX = Regex("""<content\b[^>]*>(.*?)</content>""", setOf(RegexOption.DOT_MATCHES_ALL, RegexOption.IGNORE_CASE))
    private val HTML_BREAK_REGEX = Regex("""<\s*(?:br\s*/?|/p|/div|/li|/h[1-6])\s*>""", RegexOption.IGNORE_CASE)
    private val HTML_LI_REGEX = Regex("""<\s*li\b[^>]*>""", RegexOption.IGNORE_CASE)
    private val HTML_TAG_REGEX = Regex("""<[^>]+>""")

    internal fun extractApkUrlFromAssetsHtml(html: String): String? {
        val href = APK_HREF_REGEX.find(html)?.groupValues?.getOrNull(1) ?: return null
        return if (href.startsWith("http")) href else "https://github.com$href"
    }

    internal fun extractNotesFromAtom(xml: String, tag: String): String {
        val entries = ATOM_ENTRY_REGEX.findAll(xml).map { it.value }.toList()
        if (entries.isEmpty()) return ""
        val chosen = entries.firstOrNull { it.contains("/tag/$tag\"") || it.contains("/$tag</id>") }
            ?: entries.first()
        val raw = ATOM_CONTENT_REGEX.find(chosen)?.groupValues?.getOrNull(1) ?: return ""
        val unescaped = unescapeXml(raw)
        val withLines = HTML_LI_REGEX.replace(unescaped, "• ")
            .let { HTML_BREAK_REGEX.replace(it, "\n") }
            .let { HTML_TAG_REGEX.replace(it, "") }
        return unescapeXml(withLines)
            .lines()
            .map { it.trim() }
            .filter { it.isNotEmpty() }
            .joinToString("\n")
    }

    private fun unescapeXml(s: String): String = s
        .replace("&lt;", "<")
        .replace("&gt;", ">")
        .replace("&quot;", "\"")
        .replace("&#39;", "'")
        .replace("&apos;", "'")
        .replace("&nbsp;", " ")
        .replace("&amp;", "&")

    /** Streams the APK into a PackageInstaller session; Android then asks to confirm. */
    fun install(ctx: Context, release: Release, progress: (Float) -> Unit, failed: (String) -> Unit) {
        val url = release.apkUrl ?: return failed("This release has no APK")
        val app = ctx.applicationContext
        Thread {
            try {
                val installer = app.packageManager.packageInstaller
                val params = PackageInstaller.SessionParams(PackageInstaller.SessionParams.MODE_FULL_INSTALL)
                params.setAppPackageName(app.packageName)
                val id = installer.createSession(params)
                var committed = false
                installer.openSession(id).use { session ->
                    val c = URL(url).openConnection() as HttpURLConnection
                    try {
                        c.setRequestProperty("User-Agent", "Halo-Android")
                        c.instanceFollowRedirects = true
                        c.connectTimeout = 15_000
                        c.readTimeout = 30_000
                        val code = c.responseCode
                        if (code !in 200..299) throw IllegalStateException("Download returned HTTP $code")
                        val total = if (c.contentLengthLong > 0) c.contentLengthLong else release.size
                        c.inputStream.use { input ->
                            session.openWrite("halo.apk", 0, if (total > 0) total else -1).use { out ->
                                val buf = ByteArray(64 * 1024)
                                var done = 0L
                                var lastShown = 0L
                                while (true) {
                                    val r = input.read(buf)
                                    if (r < 0) break
                                    out.write(buf, 0, r)
                                    done += r
                                    if (total > 0 && done - lastShown > total / 50) {
                                        lastShown = done
                                        val f = done.toFloat() / total
                                        main.post { progress(f) }
                                    }
                                }
                                session.fsync(out)
                            }
                        }
                        val flags = PendingIntent.FLAG_UPDATE_CURRENT or
                            (if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) PendingIntent.FLAG_MUTABLE else 0)
                        val pi = PendingIntent.getBroadcast(app, id, Intent(app, InstallReceiver::class.java), flags)
                        session.commit(pi.intentSender)
                        committed = true
                    } finally {
                        c.disconnect()
                        if (!committed) session.abandon()
                    }
                }
                main.post { progress(1f) }
            } catch (e: Exception) {
                main.post { failed(e.message ?: "Download failed") }
            }
        }.start()
    }
}

/** Receives the installer's answer: shows Android's confirm screen, or the error. */
class InstallReceiver : BroadcastReceiver() {
    @Suppress("DEPRECATION")
    override fun onReceive(context: Context, intent: Intent) {
        when (intent.getIntExtra(PackageInstaller.EXTRA_STATUS, -999)) {
            PackageInstaller.STATUS_PENDING_USER_ACTION -> {
                val confirm: Intent? = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                    intent.getParcelableExtra(Intent.EXTRA_INTENT, Intent::class.java)
                } else {
                    intent.getParcelableExtra(Intent.EXTRA_INTENT)
                }
                confirm?.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                try {
                    if (confirm != null) context.startActivity(confirm)
                } catch (_: Exception) {
                }
            }
            PackageInstaller.STATUS_SUCCESS -> {}
            else -> {
                val msg = intent.getStringExtra(PackageInstaller.EXTRA_STATUS_MESSAGE) ?: "unknown error"
                Toast.makeText(context, "Update failed: $msg", Toast.LENGTH_LONG).show()
            }
        }
    }
}
