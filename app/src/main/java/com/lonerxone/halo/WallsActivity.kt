package com.lonerxone.halo

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.content.res.ColorStateList
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Color
import android.graphics.Outline
import android.graphics.Typeface
import android.graphics.drawable.ColorDrawable
import android.graphics.drawable.GradientDrawable
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.text.TextUtils
import android.util.LruCache
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.ViewOutlineProvider
import android.view.WindowInsets
import android.view.animation.OvershootInterpolator
import android.widget.AbsListView
import android.widget.BaseAdapter
import android.widget.FrameLayout
import android.widget.GridView
import android.widget.HorizontalScrollView
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import org.json.JSONObject
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import java.util.Locale
import java.util.concurrent.Executors

/**
 * Built-in wallpaper gallery for the island and the notification center.
 *
 * Supports two modes in one monochrome gallery:
 * - Photos: static Wallhaven wallpapers (SFW only, free, no account).
 * - Live: looping MP4 live wallpapers (MotionBGs, SFW only, free, no account)
 *   with instant live preview and original 4K / 1080p / Mobile HD download options.
 */
class WallsActivity : Activity() {
    private class Wall(
        val id: String,
        val thumb: String,
        val full: String,
        val isLive: Boolean = false,
        val detailUrl: String = "",
        val title: String = "",
        val rawThumb: String = thumb,
    )

    private class Topic(val name: String, val q: String, val cats: String = "111", val sort: String = "random")
    private class LiveTopic(val name: String, val path: String, val trailingSlashPages: Boolean = false)

    private class LiveQuality(
        val tier: String,
        val label: String,
        val resolution: String,
        val url: String,
        val sizeBytes: Long,
        val sizeText: String,
    )

    private class ParsedDetail(
        val mediaId: String?,
        val previewUrl: String?,
        val posterUrl: String?,
        val options: List<LiveQuality>,
    )

    private val photoTopics = listOf(
        Topic("Top", "", "111", "toplist"),
        Topic("Anime", "", "010", "toplist"),
        Topic("Fresh", "", "111", "date_added"),
        Topic("Nature", "nature"),
        Topic("Minimal", "minimalism"),
        Topic("Dark", "dark"),
        Topic("Space", "space"),
        Topic("Abstract", "abstract"),
        Topic("City", "city"),
        Topic("Cars", "cars"),
        Topic("Gaming", "video games"),
        Topic("Art", "digital art"),
    )

    private lateinit var liveTopics: List<LiveTopic>

    private val io = Executors.newFixedThreadPool(6)
    private val ui = Handler(Looper.getMainLooper())
    private val thumbs = object : LruCache<String, Bitmap>(28 * 1024 * 1024) {
        override fun sizeOf(key: String, value: Bitmap) = value.byteCount
    }
    private val items = ArrayList<Wall>()
    private val seenIds = HashSet<String>()
    private var liveMode = false
    private var topic = 0
    private var page = 1
    private var lastPage = 1
    private var loading = false
    private var gen = 0
    @Volatile
    private var previewGen = 0
    private val seed = (100000..999999).random().toString()
    private var hw4kSupported = true

    private lateinit var key: String
    private var island = true
    private lateinit var subtitleView: TextView
    private lateinit var modeBar: LinearLayout
    private lateinit var chipScroll: HorizontalScrollView
    private lateinit var grid: GridView
    private lateinit var status: TextView
    private lateinit var chips: LinearLayout
    private val adapter = Adapter()
    private var sheet: View? = null
    private var previewVideo: LiveVideoView? = null
    private var previewFile: File? = null
    private var activeDownloadFile: File? = null
    @Volatile
    private var installing = false

    private fun dp(v: Int) = (v * resources.displayMetrics.density + 0.5f).toInt()
    private fun dpf(v: Float) = v * resources.displayMetrics.density

    private fun label(t: String, sp: Float, color: Int, bold: Boolean) = TextView(this).apply {
        text = t
        setTextSize(TypedValue.COMPLEX_UNIT_SP, sp)
        setTextColor(color)
        if (bold) typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
    }

    private fun round(color: Int, r: Float) = GradientDrawable().apply {
        setColor(color)
        cornerRadius = r
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        key = intent.getStringExtra(EXTRA_KEY) ?: Prefs.ISLAND_PIC
        island = key == Prefs.ISLAND_PIC
        liveMode = intent.getBooleanExtra(EXTRA_LIVE, false)
        hw4kSupported = LiveMedia.supportsHardware4k()

        // Verified SFW live wallpaper feeds (desktop 16:9 for island; native portrait /mobile/ first for notifications).
        liveTopics = listOf(
            if (island) LiveTopic("Top", "/4k") else LiveTopic("Top", "/mobile", trailingSlashPages = true),
            LiveTopic("Anime", "/tag:anime"),
            LiveTopic("Nature", "/tag:nature"),
            LiveTopic("Dark", "/tag:dark"),
            LiveTopic("Space", "/tag:space"),
            LiveTopic("Abstract", "/tag:abstract"),
            LiveTopic("Cyberpunk", "/tag:cyberpunk"),
            LiveTopic("City", "/tag:city"),
            LiveTopic("Cars", "/tag:car"),
            LiveTopic("Gaming", "/tag:games"),
            LiveTopic("Superhero", "/tag:superhero"),
        )

        window.setDecorFitsSystemWindows(false)
        window.decorView.setBackgroundColor(Color.BLACK)
        val root = FrameLayout(this)
        val col = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }

        // Header: back, title, subtitle, and Photos / Live switcher.
        val head = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), dp(14), dp(20), dp(6))
        }
        head.addView(ImageView(this).apply {
            setImageResource(R.drawable.ic_back)
            setColorFilter(Color.WHITE)
            setPadding(dp(10), dp(10), dp(10), dp(10))
            background = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(Color.rgb(17, 17, 19))
            }
            setOnClickListener { finish() }
        }, LinearLayout.LayoutParams(dp(42), dp(42)).apply { bottomMargin = dp(18) })
        head.addView(label(if (island) "Island wallpapers" else "Notification wallpapers", 28f, Color.WHITE, true))
        subtitleView = label(subtitleText(), 14f, Color.rgb(142, 142, 150), false).apply {
            setPadding(0, dp(4), 0, 0)
        }
        head.addView(subtitleView)

        // Monochrome segmented mode switcher (Photos / Live).
        modeBar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(dp(4), dp(4), dp(4), dp(4))
            background = GradientDrawable().apply {
                setColor(Color.rgb(18, 18, 21))
                setStroke(dp(1), Color.argb(26, 255, 255, 255))
                cornerRadius = dpf(24f)
            }
        }
        head.addView(
            modeBar,
            LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(44)).apply {
                topMargin = dp(14)
            },
        )
        col.addView(head)

        chips = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(dp(16), dp(10), dp(16), dp(10))
        }
        chipScroll = HorizontalScrollView(this).apply {
            isHorizontalScrollBarEnabled = false
            isHorizontalFadingEdgeEnabled = true
            setFadingEdgeLength(dp(24))
            addView(chips)
        }
        col.addView(chipScroll)

        val frame = FrameLayout(this)
        grid = GridView(this).apply {
            numColumns = if (island) 2 else 3
            verticalSpacing = dp(10)
            horizontalSpacing = dp(10)
            stretchMode = GridView.STRETCH_COLUMN_WIDTH
            selector = ColorDrawable(Color.TRANSPARENT)
            isVerticalScrollBarEnabled = false
            clipToPadding = false
            setPadding(dp(16), dp(6), dp(16), dp(40))
            isVerticalFadingEdgeEnabled = true
            setFadingEdgeLength(dp(28))
            adapter = this@WallsActivity.adapter
            setOnItemClickListener { _, _, pos, _ -> items.getOrNull(pos)?.let { preview(it) } }
            setOnScrollListener(object : AbsListView.OnScrollListener {
                override fun onScrollStateChanged(view: AbsListView?, state: Int) {}
                override fun onScroll(view: AbsListView?, first: Int, visible: Int, total: Int) {
                    if (!loading && total > 0 && first + visible >= total - 4 && page < lastPage) {
                        page++
                        load(reset = false)
                    }
                }
            })
        }
        frame.addView(grid)
        status = label("", 14f, Color.rgb(142, 142, 150), false).apply {
            gravity = Gravity.CENTER
            setPadding(dp(30), dp(60), dp(30), 0)
        }
        frame.addView(status, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        col.addView(frame, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f))
        root.addView(col)
        root.setOnApplyWindowInsetsListener { v, insets ->
            val b = insets.getInsets(WindowInsets.Type.systemBars())
            v.setPadding(0, b.top, 0, b.bottom)
            insets
        }
        setContentView(root)
        drawModeBar()
        drawChips()
        load(reset = true)
    }

    override fun onPause() {
        previewVideo?.activePlayback = false
        super.onPause()
    }

    override fun onResume() {
        super.onResume()
        if (sheet != null) {
            previewVideo?.activePlayback = true
        }
    }

    override fun onDestroy() {
        previewGen++
        releasePreviewResources()
        cleanupPreviewCache()
        io.shutdownNow()
        super.onDestroy()
    }

    @Deprecated("Deprecated in Java")
    override fun onBackPressed() {
        if (installing) return
        if (sheet != null) closePreview() else {
            @Suppress("DEPRECATION")
            super.onBackPressed()
        }
    }

    private fun subtitleText(): String = when {
        liveMode && island -> "Looping live wallpapers for the island"
        liveMode -> "Looping live wallpapers for behind your notifications"
        island -> "Desktop wallpapers for the island"
        else -> "Phone wallpapers for behind your notifications"
    }

    private fun drawModeBar() {
        modeBar.removeAllViews()
        fun segment(iconRes: Int, title: String, active: Boolean, onTap: () -> Unit): View {
            val fg = if (active) Color.BLACK else Color.rgb(170, 170, 178)
            return LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER
                background = if (active) round(Color.WHITE, dpf(20f)) else null
                addView(ImageView(this@WallsActivity).apply {
                    setImageResource(iconRes)
                    imageTintList = ColorStateList.valueOf(fg)
                }, LinearLayout.LayoutParams(dp(15), dp(15)))
                addView(label(title, 13.5f, fg, true).apply {
                    setPadding(dp(7), 0, 0, 0)
                })
                isClickable = true
                setOnClickListener { onTap() }
            }
        }
        modeBar.addView(
            segment(R.drawable.ic_image, "Photos", !liveMode) { switchMode(live = false) },
            LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, 1f),
        )
        modeBar.addView(
            segment(R.drawable.ic_play, "Live", liveMode) { switchMode(live = true) },
            LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, 1f),
        )
    }

    private fun switchMode(live: Boolean) {
        if (liveMode == live) return
        liveMode = live
        topic = 0
        subtitleView.text = subtitleText()
        drawModeBar()
        drawChips()
        chipScroll.scrollTo(0, 0)
        load(reset = true)
    }

    private fun drawChips() {
        chips.removeAllViews()
        val names = if (liveMode) liveTopics.map { it.name } else photoTopics.map { it.name }
        for ((i, name) in names.withIndex()) {
            val on = i == topic
            chips.addView(label(name, 13.5f, if (on) Color.BLACK else Color.WHITE, true).apply {
                gravity = Gravity.CENTER
                setPadding(dp(16), dp(8), dp(16), dp(8))
                background = round(if (on) Color.WHITE else Color.rgb(34, 34, 38), dpf(18f))
                setOnClickListener {
                    if (topic != i) {
                        topic = i
                        drawChips()
                        load(reset = true)
                    }
                }
            }, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { marginEnd = dp(8) })
        }
    }

    private fun load(reset: Boolean) {
        if (reset) {
            page = 1
            lastPage = 1
            items.clear()
            seenIds.clear()
            adapter.notifyDataSetChanged()
            grid.setSelection(0)
        }
        loading = true
        val my = ++gen
        val isLive = liveMode
        if (items.isEmpty()) status.text = if (isLive) "Loading live wallpapers…" else "Loading…"
        val p = page
        val topicIndex = topic
        if (isLive) {
            val lt = liveTopics.getOrNull(topicIndex) ?: liveTopics.first()
            io.execute {
                val result = try {
                    val url = buildLiveFeedUrl(lt, p)
                    val html = get(url, browserUa = true)
                    val parsed = parseLiveCards(html)
                    val nextLast = if (parsed.size >= 12) p + 1 else p
                    parsed to nextLast
                } catch (_: Exception) {
                    null
                }
                deliverPage(my, result, isLive = true)
            }
        } else {
            val t = photoTopics.getOrNull(topicIndex) ?: photoTopics.first()
            val shape = if (island) "&ratios=16x9,16x10,21x9&atleast=1920x1080" else "&ratios=portrait&atleast=1080x1920"
            io.execute {
                val result = try {
                    val url = "https://wallhaven.cc/api/v1/search?purity=100$shape&categories=${t.cats}&sorting=${t.sort}" +
                        (if (t.sort == "toplist") "&topRange=1y" else "") + (if (t.sort == "random") "&seed=$seed" else "") +
                        "&page=$p" + (if (t.q.isNotEmpty()) "&q=" + URLEncoder.encode(t.q, "UTF-8") else "")
                    val j = JSONObject(get(url, browserUa = false))
                    val data = j.getJSONArray("data")
                    val list = (0 until data.length()).map { i ->
                        val o = data.getJSONObject(i)
                        val th = o.getJSONObject("thumbs")
                        Wall(o.getString("id"), th.optString("original", th.optString("large")), o.getString("path"))
                    }
                    list to (j.optJSONObject("meta")?.optInt("last_page", 1) ?: 1)
                } catch (_: Exception) {
                    null
                }
                deliverPage(my, result, isLive = false)
            }
        }
    }

    private fun deliverPage(my: Int, result: Pair<List<Wall>, Int>?, isLive: Boolean) {
        ui.post {
            if (my != gen || isDestroyed) return@post
            loading = false
            if (result == null) {
                if (items.isEmpty()) {
                    status.text = if (isLive) {
                        "Couldn't load live wallpapers. Check your connection and try again."
                    } else {
                        "Couldn't load wallpapers. Check your connection and try again."
                    }
                } else {
                    lastPage = page
                }
                return@post
            }
            var added = 0
            for (w in result.first) {
                if (seenIds.add(w.id)) {
                    items += w
                    added++
                }
            }
            lastPage = if (isLive && added == 0) page else result.second
            adapter.notifyDataSetChanged()
            status.text = if (items.isEmpty()) "Nothing here right now. Try another topic." else ""
        }
    }

    private fun buildLiveFeedUrl(topic: LiveTopic, page: Int): String {
        val base = LIVE_BASE + topic.path
        return when {
            page <= 1 && topic.trailingSlashPages -> "$base/"
            page <= 1 && topic.path == "/4k" -> "$base/"
            page <= 1 -> base
            topic.trailingSlashPages -> "$base/$page/"
            else -> "$base/$page"
        }
    }

    private fun parseLiveCards(html: String): List<Wall> {
        val out = ArrayList<Wall>(36)
        val localSeen = HashSet<String>()
        for (m in LIVE_CARD_REGEX.findAll(html)) {
            val rawTitle = m.groupValues[1].trim()
            val rawHref = m.groupValues[2].trim()
            val rawThumbPath = m.groupValues[3].trim()
            if (rawHref.isEmpty() || rawThumbPath.isEmpty()) continue
            val detailUrl = absLiveUrl(rawHref)
            val rawThumbUrl = absLiveUrl(rawThumbPath)
            val sharpThumbUrl = upgradeThumbUrl(rawThumbUrl)
            val id = "live_" + rawHref.trim('/').replace('/', '_').replace(Regex("[^a-zA-Z0-9_-]"), "")
            if (id == "live_" || !localSeen.add(id)) continue
            val cleanTitle = rawTitle
                .replace("&amp;", "&")
                .replace("&#039;", "'")
                .replace("&quot;", "\"")
                .replace(Regex("\\s+live wallpaper$", RegexOption.IGNORE_CASE), "")
                .trim()
            out += Wall(
                id = id,
                thumb = sharpThumbUrl,
                full = "",
                isLive = true,
                detailUrl = detailUrl,
                title = cleanTitle,
                rawThumb = rawThumbUrl,
            )
        }
        return out
    }

    /** Upgrades tiny 364x205 / 235x418 grid thumbnails to crisp 640x360 / 480x854 versions. */
    private fun upgradeThumbUrl(url: String): String = when {
        url.contains("/i/c/364x205/") -> url.replace("/i/c/364x205/", "/i/c/640x360/")
        url.contains("/i/c/235x418/") -> url.replace("/i/c/235x418/", "/i/c/480x854/")
        else -> url
    }

    /**
     * Parses preview stream, poster, and download quality tiers directly from detail HTML
     * (zero extra round-trips on desktop pages; canonical trailing slashes avoid 301 redirects).
     */
    private fun parseDetailHtml(detailHtml: String): ParsedDetail {
        val previewUrl = (LIVE_VIDEO_SOURCE_REGEX.find(detailHtml)?.groupValues?.getOrNull(1)
            ?: LIVE_ANY_MP4_REGEX.find(detailHtml)?.groupValues?.getOrNull(1))
            ?.takeIf { it.isNotBlank() }
            ?.let { absLiveUrl(it) }

        val posterUrl = LIVE_VIDEO_POSTER_REGEX.find(detailHtml)?.groupValues?.getOrNull(1)
            ?.takeIf { it.isNotBlank() }
            ?.let { absLiveUrl(it) }

        val options = ArrayList<LiveQuality>(3)
        val seenTiers = HashSet<String>()
        var mediaId: String? = null

        for (m in LIVE_DL_ANCHOR_REGEX.findAll(detailHtml)) {
            val tier = m.groupValues[2].lowercase(Locale.US)
            val id = m.groupValues[3]
            val body = m.groupValues[4]
            if (mediaId == null) mediaId = id
            if (!seenTiers.add(tier)) continue

            val mbVal = LIVE_SIZE_MB_REGEX.find(body)?.groupValues?.getOrNull(1)?.toDoubleOrNull()
            val bytesApprox = if (mbVal != null && mbVal > 0.0) (mbVal * 1024.0 * 1024.0).toLong() else 0L
            val sizeLabel = if (mbVal != null && mbVal > 0.0) String.format(Locale.US, "%.1f MB", mbVal) else ""
            val res = LIVE_RES_REGEX.find(body)?.groupValues?.getOrNull(1).orEmpty()

            options += makeQuality(tier, id, bytesApprox, sizeLabel, res)
        }

        if (mediaId == null) {
            mediaId = LIVE_MEDIA_ID_REGEX.find(detailHtml)?.groupValues?.getOrNull(1)
        }

        if (options.isEmpty() && previewUrl != null) {
            options += LiveQuality(
                tier = "preview",
                label = "Standard",
                resolution = "",
                url = previewUrl,
                sizeBytes = 0L,
                sizeText = "",
            )
        }

        return ParsedDetail(mediaId, previewUrl, posterUrl, sortQualities(options))
    }

    private fun makeQuality(
        tier: String,
        mediaId: String,
        sizeBytes: Long,
        sizeText: String,
        parsedRes: String,
    ): LiveQuality {
        val url = "$LIVE_BASE/dl/$tier/$mediaId/"
        val resolvedSizeText = sizeText.ifEmpty { formatMb(sizeBytes) }
        return when (tier) {
            "4k" -> LiveQuality("4k", "4K", parsedRes.ifEmpty { "3840x2160" }, url, sizeBytes, resolvedSizeText)
            "hd" -> LiveQuality("hd", "1080p", parsedRes.ifEmpty { "1920x1080" }, url, sizeBytes, resolvedSizeText)
            "mhd" -> LiveQuality("mhd", "Mobile HD", parsedRes.ifEmpty { "720x1280" }, url, sizeBytes, resolvedSizeText)
            else -> LiveQuality(tier, tier.uppercase(Locale.US), parsedRes, url, sizeBytes, resolvedSizeText)
        }
    }

    private fun sortQualities(list: List<LiveQuality>): List<LiveQuality> {
        fun rank(tier: String) = when (tier) {
            "4k" -> 0
            "hd" -> 1
            "mhd" -> 2
            else -> 3
        }
        return list.sortedBy { rank(it.tier) }
    }

    /** Probes a canonical trailing-slash /dl/<tier>/<id>/ URL to verify video/mp4 and read exact size. */
    private fun probeMp4Size(url: String, referer: String): Long {
        val c = openConn(url, browserUa = true, readTimeoutMs = 10_000, referer = referer, method = "HEAD")
        try {
            val code = c.responseCode
            val ct = c.contentType?.lowercase(Locale.US).orEmpty()
            val len = c.contentLengthLong
            if (code in 200..299 && (ct.contains("video") || ct.contains("octet-stream") || ct.isEmpty()) && len > 0L && len <= MAX_LIVE_WALL_BYTES) {
                return len
            }
        } catch (_: Throwable) {
        } finally {
            c.disconnect()
        }
        // Fallback: 1-byte Range GET in case a proxy strips HEAD Content-Length.
        val g = openConn(url, browserUa = true, readTimeoutMs = 10_000, referer = referer, method = "GET", range = "bytes=0-0")
        return try {
            val code = g.responseCode
            val ct = g.contentType?.lowercase(Locale.US).orEmpty()
            val cr = g.getHeaderField("Content-Range").orEmpty()
            val total = cr.substringAfter('/', "").toLongOrNull() ?: g.contentLengthLong
            if (code in 200..299 && (ct.contains("video") || ct.contains("octet-stream")) && total > 0L && total <= MAX_LIVE_WALL_BYTES) {
                total
            } else {
                -1L
            }
        } catch (_: Throwable) {
            -1L
        } finally {
            g.disconnect()
        }
    }

    private fun absLiveUrl(path: String): String = when {
        path.startsWith("http://") || path.startsWith("https://") -> path
        path.startsWith("//") -> "https:$path"
        path.startsWith("/") -> LIVE_BASE + path
        else -> "$LIVE_BASE/$path"
    }

    private fun formatMb(bytes: Long): String {
        if (bytes <= 0L) return ""
        return String.format(Locale.US, "%.1f MB", bytes / (1024.0 * 1024.0))
    }

    private fun get(url: String, browserUa: Boolean = false): String {
        val c = openConn(url, browserUa, readTimeoutMs = 20_000)
        return try {
            c.inputStream.bufferedReader().use { it.readText() }
        } finally {
            c.disconnect()
        }
    }

    private fun bytes(url: String, browserUa: Boolean = false): ByteArray {
        val c = openConn(url, browserUa, readTimeoutMs = 30_000)
        return try {
            c.inputStream.use { it.readBytes() }
        } finally {
            c.disconnect()
        }
    }

    private fun downloadToFile(
        url: String,
        dst: File,
        expectedPreviewGen: Int,
        referer: String = "$LIVE_BASE/",
        onProgress: ((downloaded: Long, total: Long) -> Unit)? = null,
    ): Boolean {
        val c = openConn(url, browserUa = true, readTimeoutMs = 60_000, referer = referer)
        return try {
            val code = c.responseCode
            val ct = c.contentType?.lowercase(Locale.US).orEmpty()
            if (code !in 200..299 || ct.contains("text/html")) return false
            val expectedTotal = c.contentLengthLong
            var total = 0L
            var lastUiMs = 0L
            c.inputStream.use { input ->
                dst.outputStream().use { out ->
                    val buf = ByteArray(64 * 1024)
                    while (true) {
                        if (previewGen != expectedPreviewGen || isDestroyed) {
                            return false
                        }
                        val n = input.read(buf)
                        if (n <= 0) break
                        total += n
                        if (total > MAX_LIVE_WALL_BYTES) {
                            return false
                        }
                        out.write(buf, 0, n)
                        if (onProgress != null) {
                            val now = System.currentTimeMillis()
                            if (now - lastUiMs >= 65L || (expectedTotal > 0L && total >= expectedTotal)) {
                                lastUiMs = now
                                onProgress(total, expectedTotal)
                            }
                        }
                    }
                }
            }
            total > 0L && dst.exists() && dst.length() > 0L
        } catch (_: Throwable) {
            false
        } finally {
            c.disconnect()
        }
    }

    /**
     * Opens an HTTP connection and manually follows up to 5 redirects (including relative
     * Location headers and 301/307/308) while preserving User-Agent, Referer, and HTTP method.
     */
    private fun openConn(
        url: String,
        browserUa: Boolean,
        readTimeoutMs: Int,
        referer: String = "$LIVE_BASE/",
        method: String = "GET",
        range: String? = null,
    ): HttpURLConnection {
        var current = url
        for (hop in 0 until 5) {
            val conn = (URL(current).openConnection() as HttpURLConnection).apply {
                instanceFollowRedirects = false
                requestMethod = method
                setRequestProperty("User-Agent", if (browserUa) BROWSER_UA else "Halo-Android")
                if (browserUa) {
                    setRequestProperty("Referer", referer)
                    setRequestProperty("Accept", "*/*")
                }
                if (range != null) {
                    setRequestProperty("Range", range)
                }
                connectTimeout = 15_000
                readTimeout = readTimeoutMs
            }
            val code = conn.responseCode
            if (code == 301 || code == 302 || code == 303 || code == 307 || code == 308) {
                val loc = conn.getHeaderField("Location")
                conn.disconnect()
                if (loc.isNullOrBlank()) throw Exception("Empty redirect")
                current = URL(URL(current), loc).toString()
                continue
            }
            return conn
        }
        throw Exception("Too many redirects")
    }

    /** A thumbnail card in the shape it'll have: 16:9 for the island, 9:16 for notifications. */
    private inner class Thumb(c: Context) : FrameLayout(c) {
        var url = ""
        val img = ImageView(c).apply {
            scaleType = ImageView.ScaleType.CENTER_CROP
        }
        private val liveBadge = LinearLayout(c).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(7), dp(3), dp(8), dp(3))
            background = GradientDrawable().apply {
                setColor(Color.argb(185, 0, 0, 0))
                setStroke(dp(1), Color.argb(56, 255, 255, 255))
                cornerRadius = dpf(10f)
            }
            addView(ImageView(c).apply {
                setImageResource(R.drawable.ic_play)
                imageTintList = ColorStateList.valueOf(Color.WHITE)
            }, LinearLayout.LayoutParams(dp(9), dp(9)))
            addView(label("LIVE", 9.5f, Color.WHITE, true).apply {
                letterSpacing = 0.05f
                setPadding(dp(4), 0, 0, 0)
            })
            visibility = GONE
        }

        init {
            background = round(Color.rgb(24, 24, 27), dpf(14f))
            clipToOutline = true
            outlineProvider = object : ViewOutlineProvider() {
                override fun getOutline(v: View, o: Outline) {
                    o.setRoundRect(0, 0, v.width, v.height, dpf(14f))
                }
            }
            addView(img, LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
            addView(
                liveBadge,
                LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.BOTTOM or Gravity.END).apply {
                    marginEnd = dp(8)
                    bottomMargin = dp(8)
                },
            )
        }

        fun setLiveBadge(live: Boolean) {
            liveBadge.visibility = if (live) VISIBLE else GONE
        }

        override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
            val w = MeasureSpec.getSize(widthMeasureSpec)
            val h = if (island) (w * 9f / 16f).toInt() else (w * 16f / 9f).toInt()
            super.onMeasure(
                MeasureSpec.makeMeasureSpec(w, MeasureSpec.EXACTLY),
                MeasureSpec.makeMeasureSpec(h, MeasureSpec.EXACTLY),
            )
        }
    }

    private inner class Adapter : BaseAdapter() {
        override fun getCount() = items.size
        override fun getItem(position: Int) = items[position]
        override fun getItemId(position: Int) = position.toLong()
        override fun getView(position: Int, convertView: View?, parent: ViewGroup?): View {
            val w = items[position]
            val v = (convertView as? Thumb) ?: Thumb(this@WallsActivity)
            v.setLiveBadge(w.isLive)
            if (v.url == w.thumb) return v
            v.url = w.thumb
            val cached = thumbs.get(w.thumb)
            if (cached != null) {
                v.img.animate().cancel()
                v.img.alpha = 1f
                v.img.setImageBitmap(cached)
                return v
            }
            v.img.animate().cancel()
            v.img.alpha = 1f
            v.img.setImageDrawable(null)
            val isLiveThumb = w.isLive
            io.execute {
                val b = try {
                    val d = try {
                        bytes(w.thumb, browserUa = isLiveThumb)
                    } catch (_: Throwable) {
                        if (w.rawThumb != w.thumb) bytes(w.rawThumb, browserUa = isLiveThumb) else throw Exception("thumb")
                    }
                    BitmapFactory.decodeByteArray(d, 0, d.size)
                } catch (_: Throwable) {
                    null
                }
                ui.post {
                    if (isDestroyed) return@post
                    if (b != null) thumbs.put(w.thumb, b)
                    if (v.url == w.thumb && b != null) {
                        v.img.setImageBitmap(b)
                        v.img.alpha = 0f
                        v.img.animate().alpha(1f).setDuration(200L).start()
                    }
                }
            }
            return v
        }
    }

    /**
     * Shows the wallpaper preview sheet with Set and Cancel.
     * In Live mode, plays an instant looping preview, displays a clean contained monochrome
     * quality & download status card, and downloads the chosen original quality cleanly.
     */
    private fun preview(w: Wall) {
        if (sheet != null) closePreview()
        val myPreviewGen = ++previewGen
        val root = window.decorView as ViewGroup
        val s = FrameLayout(this).apply {
            setBackgroundColor(Color.argb(238, 0, 0, 0))
            isClickable = true
        }
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            setPadding(dp(20), 0, dp(20), 0)
        }
        val dim = Prefs.get(this).getInt(Prefs.PIC_DIM, 45) / 100f
        val frame = FrameLayout(this).apply {
            background = round(Color.rgb(24, 24, 27), dpf(22f))
            clipToOutline = true
            outlineProvider = object : ViewOutlineProvider() {
                override fun getOutline(v: View, o: Outline) {
                    o.setRoundRect(0, 0, v.width, v.height, dpf(22f))
                }
            }
        }
        val img = ImageView(this).apply {
            scaleType = ImageView.ScaleType.CENTER_CROP
            thumbs.get(w.thumb)?.let { setImageBitmap(it) }
        }
        frame.addView(img, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))

        val videoSlot = FrameLayout(this)
        frame.addView(videoSlot, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))

        val dimOverlay = View(this).apply {
            setBackgroundColor(Color.BLACK)
            alpha = dim
        }
        frame.addView(dimOverlay, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))

        if (w.isLive) {
            val badge = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding(dp(10), dp(5), dp(11), dp(5))
                background = GradientDrawable().apply {
                    setColor(Color.argb(195, 0, 0, 0))
                    setStroke(dp(1), Color.argb(64, 255, 255, 255))
                    cornerRadius = dpf(14f)
                }
                addView(ImageView(this@WallsActivity).apply {
                    setImageResource(R.drawable.ic_play)
                    imageTintList = ColorStateList.valueOf(Color.WHITE)
                }, LinearLayout.LayoutParams(dp(10), dp(10)))
                addView(label("LIVE", 10.5f, Color.WHITE, true).apply {
                    letterSpacing = 0.06f
                    setPadding(dp(5), 0, 0, 0)
                })
            }
            frame.addView(
                badge,
                FrameLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.TOP or Gravity.END).apply {
                    topMargin = dp(12)
                    marginEnd = dp(12)
                },
            )
        }

        val sw = resources.displayMetrics.widthPixels - dp(40)
        box.addView(
            frame,
            if (island) {
                LinearLayout.LayoutParams(sw, (sw * 9f / 16f).toInt())
            } else {
                LinearLayout.LayoutParams((sw * 0.56f).toInt(), (sw * 0.56f * 16f / 9f).toInt())
            },
        )

        if (w.isLive) {
            // Contained monochrome download quality + progress card.
            val panel = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(dp(14), dp(12), dp(14), dp(12))
                background = GradientDrawable().apply {
                    setColor(Color.rgb(18, 18, 21))
                    setStroke(dp(1), Color.argb(26, 255, 255, 255))
                    cornerRadius = dpf(18f)
                }
            }

            val headerRow = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
            }
            val statusLeft = label("Loading live preview…", 12.5f, Color.rgb(168, 168, 176), true).apply {
                maxLines = 1
                ellipsize = TextUtils.TruncateAt.END
            }
            val statusRight = label("", 12f, Color.WHITE, true).apply {
                maxLines = 1
                gravity = Gravity.END
            }
            headerRow.addView(statusLeft, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
            headerRow.addView(statusRight, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                marginStart = dp(10)
            })
            panel.addView(headerRow, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))

            // Full-width recessed segmented selector for quality/size options.
            val qualityTrack = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                setPadding(dp(3), dp(3), dp(3), dp(3))
                background = GradientDrawable().apply {
                    setColor(Color.rgb(10, 10, 12))
                    setStroke(dp(1), Color.argb(20, 255, 255, 255))
                    cornerRadius = dpf(14f)
                }
                visibility = View.GONE
            }
            panel.addView(
                qualityTrack,
                LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                    topMargin = dp(10)
                },
            )

            // Smooth GPU-scaled monochrome download progress bar (no layout thrashing).
            val progressTrack = FrameLayout(this).apply {
                background = round(Color.rgb(36, 36, 42), dpf(3f))
                clipToOutline = true
                outlineProvider = object : ViewOutlineProvider() {
                    override fun getOutline(v: View, o: Outline) {
                        o.setRoundRect(0, 0, v.width, v.height, dpf(3f))
                    }
                }
                visibility = View.GONE
            }
            val progressFill = View(this).apply {
                background = round(Color.WHITE, dpf(3f))
                pivotX = 0f
                scaleX = 0f
            }
            progressTrack.addView(progressFill, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
            panel.addView(
                progressTrack,
                LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(6)).apply {
                    topMargin = dp(10)
                },
            )

            box.addView(
                panel,
                LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                    topMargin = dp(14)
                    bottomMargin = dp(14)
                },
            )

            val row = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
            val cancel = label("Cancel", 15f, Color.WHITE, true).apply {
                gravity = Gravity.CENTER
                background = round(Color.rgb(44, 44, 48), dpf(25f))
                setOnClickListener { closePreview() }
            }
            val set = label(if (island) "Set for island" else "Set for notifications", 15f, Color.BLACK, true).apply {
                gravity = Gravity.CENTER
                background = round(Color.WHITE, dpf(25f))
                alpha = 0.45f
                isEnabled = false
            }
            row.addView(cancel, LinearLayout.LayoutParams(0, dp(50), 1f))
            row.addView(set, LinearLayout.LayoutParams(0, dp(50), 1.4f).apply { marginStart = dp(10) })
            box.addView(row, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
            s.addView(box, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.CENTER))
            root.addView(s)
            sheet = s
            s.alpha = 0f
            frame.scaleX = 0.92f
            frame.scaleY = 0.92f
            s.animate().alpha(1f).setDuration(180L).start()
            frame.animate().scaleX(1f).scaleY(1f).setDuration(340L).setInterpolator(OvershootInterpolator(1.3f)).start()

            var liveOptions = ArrayList<LiveQuality>()
            var selectedTier = ""
            var userPicked = false
            var readyPreviewFile: File? = null
            var resolvedPreviewUrl: String? = null
            var bestPoster: Bitmap? = thumbs.get(w.thumb)
            var downloading = false

            fun selectedQuality(): LiveQuality? =
                liveOptions.firstOrNull { it.tier == selectedTier } ?: liveOptions.firstOrNull()

            fun pickDefaultTier(opts: List<LiveQuality>): String {
                val has4k = opts.any { it.tier == "4k" }
                val hasHd = opts.any { it.tier == "hd" }
                return when {
                    has4k && hw4kSupported -> "4k"
                    hasHd -> "hd"
                    else -> opts.firstOrNull()?.tier.orEmpty()
                }
            }

            fun renderQualityPanel() {
                val active = selectedQuality() ?: return
                if (!downloading) {
                    statusLeft.text = "Quality"
                    statusRight.text = listOf(active.resolution, active.sizeText).filter { it.isNotEmpty() }.joinToString(" · ")
                }
                if (liveOptions.size > 1) {
                    qualityTrack.visibility = View.VISIBLE
                    qualityTrack.removeAllViews()
                    for ((idx, opt) in liveOptions.withIndex()) {
                        val isOn = opt.tier == active.tier
                        val cell = LinearLayout(this).apply {
                            orientation = LinearLayout.VERTICAL
                            gravity = Gravity.CENTER
                            setPadding(dp(6), dp(8), dp(6), dp(8))
                            background = if (isOn) round(Color.WHITE, dpf(11f)) else null
                            addView(label(opt.label, 12.5f, if (isOn) Color.BLACK else Color.rgb(228, 228, 234), true).apply {
                                maxLines = 1
                            })
                            val sub = opt.sizeText.ifEmpty { opt.resolution }
                            if (sub.isNotEmpty()) {
                                addView(label(sub, 10.5f, if (isOn) Color.rgb(65, 65, 72) else Color.rgb(138, 138, 146), false).apply {
                                    maxLines = 1
                                    setPadding(0, dp(1), 0, 0)
                                })
                            }
                            isClickable = true
                            setOnClickListener {
                                if (!downloading && selectedTier != opt.tier) {
                                    userPicked = true
                                    selectedTier = opt.tier
                                    renderQualityPanel()
                                }
                            }
                        }
                        qualityTrack.addView(
                            cell,
                            LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                                if (idx > 0) marginStart = dp(3)
                            },
                        )
                    }
                } else {
                    qualityTrack.visibility = View.GONE
                }
            }

            io.execute {
                val parsed = try {
                    val detailHtml = get(w.detailUrl, browserUa = true)
                    parseDetailHtml(detailHtml)
                } catch (_: Throwable) {
                    null
                }

                if (parsed == null || parsed.options.isEmpty()) {
                    ui.post {
                        if (sheet === s && previewGen == myPreviewGen && !isDestroyed) {
                            statusLeft.text = "Couldn't load this wallpaper. Try another."
                            statusRight.text = ""
                        }
                    }
                    return@execute
                }

                // Publish parsed options IMMEDIATELY so the user sees sizes right away without waiting on probes!
                ui.post {
                    if (sheet !== s || previewGen != myPreviewGen || isDestroyed) return@post
                    resolvedPreviewUrl = parsed.previewUrl
                    liveOptions = ArrayList(parsed.options)
                    selectedTier = pickDefaultTier(liveOptions)
                    renderQualityPanel()
                    set.isEnabled = true
                    set.animate().alpha(1f).setDuration(180L).start()
                }

                // On /mobile/ pages where only Mobile HD is in HTML, probe 4K and 1080p in parallel (non-blocking).
                val mediaId = parsed.mediaId
                if (mediaId != null && parsed.options.none { it.tier == "4k" }) {
                    io.execute {
                        val extras = ArrayList<LiveQuality>(2)
                        val url4k = "$LIVE_BASE/dl/4k/$mediaId/"
                        val size4k = probeMp4Size(url4k, w.detailUrl)
                        if (size4k > 0L) {
                            extras += makeQuality("4k", mediaId, size4k, formatMb(size4k), "3840x2160")
                        }
                        if (previewGen == myPreviewGen && !isDestroyed && parsed.options.none { it.tier == "hd" }) {
                            val urlHd = "$LIVE_BASE/dl/hd/$mediaId/"
                            val sizeHd = probeMp4Size(urlHd, w.detailUrl)
                            if (sizeHd > 0L) {
                                extras += makeQuality("hd", mediaId, sizeHd, formatMb(sizeHd), "1920x1080")
                            }
                        }
                        if (extras.isNotEmpty()) {
                            ui.post {
                                if (sheet !== s || previewGen != myPreviewGen || isDestroyed || downloading) return@post
                                val merged = ArrayList<LiveQuality>(liveOptions)
                                for (ex in extras) {
                                    if (merged.none { it.tier == ex.tier }) merged += ex
                                }
                                liveOptions = ArrayList(sortQualities(merged))
                                if (!userPicked) {
                                    selectedTier = pickDefaultTier(liveOptions)
                                }
                                renderQualityPanel()
                            }
                        }
                    }
                }

                // Load sharper detail poster in parallel.
                parsed.posterUrl?.let { pUrl ->
                    io.execute {
                        val bmp = try {
                            val d = bytes(pUrl, browserUa = true)
                            BitmapFactory.decodeByteArray(d, 0, d.size)
                        } catch (_: Throwable) {
                            null
                        }
                        if (bmp != null) {
                            bestPoster = bmp
                            ui.post {
                                if (sheet === s && previewGen == myPreviewGen && !isDestroyed) {
                                    img.setImageBitmap(bmp)
                                }
                            }
                        }
                    }
                }

                // Download lightweight looping preview clip immediately for live playback.
                val previewUrl = parsed.previewUrl ?: return@execute
                val previewTmp = File(cacheDir, "wall_preview_${myPreviewGen}_${w.id}.mp4")
                val previewOk = downloadToFile(previewUrl, previewTmp, myPreviewGen, referer = w.detailUrl)
                if (!previewOk) {
                    try {
                        previewTmp.delete()
                    } catch (_: Throwable) {
                    }
                    return@execute
                }
                // Strip any audio track from preview clips so gallery previews stay silent in recordings.
                LiveMedia.stripAudioInPlace(previewTmp)
                ui.post {
                    if (sheet !== s || previewGen != myPreviewGen || isDestroyed) {
                        try {
                            previewTmp.delete()
                        } catch (_: Throwable) {
                        }
                        return@post
                    }
                    readyPreviewFile = previewTmp
                    previewFile = previewTmp
                    if (downloading) return@post
                    val lv = LiveVideoView(this).apply {
                        onStateChanged = { st ->
                            when (st) {
                                LivePlaybackState.PLAYING -> {
                                    img.animate().cancel()
                                    img.animate().alpha(0f).setDuration(160L).withEndAction {
                                        img.visibility = View.INVISIBLE
                                    }.start()
                                }
                                LivePlaybackState.LOADING, LivePlaybackState.OFF -> {
                                    img.animate().cancel()
                                    img.visibility = View.VISIBLE
                                    img.alpha = 1f
                                }
                                LivePlaybackState.PAUSED -> Unit
                            }
                        }
                        setVideo(previewTmp, System.currentTimeMillis())
                        activePlayback = true
                    }
                    previewVideo = lv
                    videoSlot.removeAllViews()
                    videoSlot.addView(lv, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
                }
            }

            set.setOnClickListener {
                if (downloading) return@setOnClickListener
                val chosen = selectedQuality() ?: return@setOnClickListener
                downloading = true
                previewVideo?.activePlayback = false
                set.isEnabled = false
                set.alpha = 0.45f
                qualityTrack.alpha = 0.45f
                progressTrack.visibility = View.VISIBLE
                progressFill.scaleX = 0.02f
                statusLeft.text = "Downloading ${chosen.label}…"
                statusRight.text = "0%"
                val fallbackPoster = bestPoster

                io.execute {
                    val candidates = ArrayList<LiveQuality>()
                    candidates += chosen
                    liveOptions.forEach { opt ->
                        if (opt.tier != chosen.tier && opt.url != chosen.url) candidates += opt
                    }

                    var finalResult: LiveMedia.ImportResult? = null
                    var usedLabel = chosen.label
                    for ((attemptIdx, opt) in candidates.withIndex()) {
                        if (previewGen != myPreviewGen || isDestroyed) break
                        ui.post {
                            if (sheet === s && previewGen == myPreviewGen && !isDestroyed) {
                                statusLeft.text = if (attemptIdx == 0) {
                                    "Downloading ${opt.label}…"
                                } else {
                                    "Trying ${opt.label}…"
                                }
                                statusRight.text = "0%"
                                progressFill.scaleX = 0.02f
                            }
                        }

                        val reusePreview = readyPreviewFile != null &&
                            readyPreviewFile!!.exists() &&
                            opt.url == resolvedPreviewUrl
                        val dlFile: File
                        val dlOk: Boolean
                        if (reusePreview) {
                            dlFile = readyPreviewFile!!
                            dlOk = true
                        } else {
                            dlFile = File(cacheDir, "wall_dl_${myPreviewGen}_${attemptIdx}_${w.id}.mp4")
                            activeDownloadFile = dlFile
                            dlOk = downloadToFile(opt.url, dlFile, myPreviewGen, referer = w.detailUrl) { got, expected ->
                                val total = if (expected > 0L) expected else opt.sizeBytes
                                ui.post {
                                    if (sheet !== s || previewGen != myPreviewGen || isDestroyed) return@post
                                    if (total > 0L) {
                                        val frac = (got.toFloat() / total.toFloat()).coerceIn(0.02f, 1f)
                                        val pct = (frac * 100f).toInt().coerceIn(0, 100)
                                        statusRight.text = "$pct% · ${formatMb(got)} / ${formatMb(total)}"
                                        progressFill.scaleX = frac
                                    } else {
                                        statusRight.text = formatMb(got)
                                        progressFill.scaleX = 0.35f
                                    }
                                }
                            }
                        }

                        if (!dlOk || previewGen != myPreviewGen || isDestroyed) {
                            if (!reusePreview) {
                                try {
                                    dlFile.delete()
                                } catch (_: Throwable) {
                                }
                            }
                            continue
                        }

                        // Lock cancel/back synchronously before touching disk install.
                        installing = true
                        if (previewGen != myPreviewGen || isDestroyed) {
                            installing = false
                            if (!reusePreview) {
                                try {
                                    dlFile.delete()
                                } catch (_: Throwable) {
                                }
                            }
                            break
                        }
                        ui.post {
                            if (sheet === s && previewGen == myPreviewGen && !isDestroyed) {
                                cancel.isEnabled = false
                                statusLeft.text = "Applying ${opt.label}…"
                                statusRight.text = "100%"
                                progressFill.scaleX = 1f
                            }
                        }

                        val res = LiveMedia.installVideoFile(this, dlFile, key, fallbackPoster)
                        if (!reusePreview) {
                            try {
                                dlFile.delete()
                            } catch (_: Throwable) {
                            }
                        }
                        if (res.ok) {
                            finalResult = res
                            usedLabel = opt.label
                            break
                        } else {
                            installing = false
                            ui.post {
                                if (sheet === s && previewGen == myPreviewGen && !isDestroyed) {
                                    cancel.isEnabled = true
                                }
                            }
                        }
                    }

                    ui.post {
                        downloading = false
                        installing = false
                        if (sheet !== s || previewGen != myPreviewGen || isDestroyed) return@post
                        if (finalResult?.ok == true) {
                            releasePreviewResources()
                            HaloService.instance?.reloadPrefs()
                            if (island) IslandStore.showPop("Live wallpaper", "$usedLabel set", Colors.GREEN, R.drawable.ic_play, 2_400L, kind = "saved", eventType = HaloEventType.SAVED)
                            setResult(RESULT_OK)
                            finish()
                        } else {
                            previewVideo?.activePlayback = true
                            progressTrack.visibility = View.GONE
                            qualityTrack.alpha = 1f
                            cancel.isEnabled = true
                            set.isEnabled = true
                            set.alpha = 1f
                            statusLeft.text = finalResult?.error ?: "Couldn't download wallpaper. Try another."
                            statusRight.text = ""
                        }
                    }
                }
            }
            return
        }

        // Static photo path: shrink to at most 2160 px and keep ready to save.
        val state = label("Getting the full picture…", 13f, Color.rgb(160, 160, 168), false).apply {
            gravity = Gravity.CENTER
            setPadding(0, dp(16), 0, dp(16))
        }
        box.addView(state)
        val row = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        val cancel = label("Cancel", 15f, Color.WHITE, true).apply {
            gravity = Gravity.CENTER
            background = round(Color.rgb(44, 44, 48), dpf(25f))
            setOnClickListener { closePreview() }
        }
        val set = label(if (island) "Set for island" else "Set for notifications", 15f, Color.BLACK, true).apply {
            gravity = Gravity.CENTER
            background = round(Color.WHITE, dpf(25f))
            alpha = 0.45f
            isEnabled = false
        }
        row.addView(cancel, LinearLayout.LayoutParams(0, dp(50), 1f))
        row.addView(set, LinearLayout.LayoutParams(0, dp(50), 1.4f).apply { marginStart = dp(10) })
        box.addView(row, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        s.addView(box, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.CENTER))
        root.addView(s)
        sheet = s
        s.alpha = 0f
        frame.scaleX = 0.92f
        frame.scaleY = 0.92f
        s.animate().alpha(1f).setDuration(180L).start()
        frame.animate().scaleX(1f).scaleY(1f).setDuration(340L).setInterpolator(OvershootInterpolator(1.3f)).start()

        var full: Bitmap? = null
        io.execute {
            val b = try {
                val data = bytes(w.full, browserUa = false)
                val o = BitmapFactory.Options().apply { inJustDecodeBounds = true }
                BitmapFactory.decodeByteArray(data, 0, data.size, o)
                var sample = 1
                while (maxOf(o.outWidth, o.outHeight) / (sample * 2) >= 2160) sample *= 2
                BitmapFactory.decodeByteArray(data, 0, data.size, BitmapFactory.Options().apply { inSampleSize = sample })
            } catch (_: Throwable) {
                null
            }
            ui.post {
                if (sheet !== s || previewGen != myPreviewGen || isDestroyed) return@post
                if (b == null) {
                    state.text = "Couldn't get this one. Try another."
                    return@post
                }
                full = b
                img.setImageBitmap(b)
                state.text = if (island) "The island shows the middle of it" else "Fills the space behind your notifications"
                set.isEnabled = true
                set.animate().alpha(1f).setDuration(180L).start()
            }
        }
        set.setOnClickListener {
            val b = full ?: return@setOnClickListener
            installing = true
            set.isEnabled = false
            cancel.isEnabled = false
            state.text = "Setting…"
            io.execute {
                val res = LiveMedia.installPhotoBitmap(this, b, key)
                ui.post {
                    installing = false
                    if (isDestroyed) return@post
                    if (res.ok) {
                        HaloService.instance?.reloadPrefs()
                        if (island) IslandStore.showPop("Wallpaper", "Set", Colors.GREEN, R.drawable.ic_image, 2_200L, kind = "saved", eventType = HaloEventType.SAVED)
                        setResult(RESULT_OK)
                        finish()
                    } else {
                        state.text = res.error ?: "Couldn't save it. Try again."
                        set.isEnabled = true
                        cancel.isEnabled = true
                    }
                }
            }
        }
    }

    private fun releasePreviewResources() {
        previewVideo?.activePlayback = false
        previewVideo?.releasePlayer()
        previewVideo = null
        previewFile?.let { f ->
            try {
                f.delete()
            } catch (_: Throwable) {
            }
        }
        previewFile = null
        activeDownloadFile?.let { f ->
            try {
                f.delete()
            } catch (_: Throwable) {
            }
        }
        activeDownloadFile = null
    }

    private fun cleanupPreviewCache() {
        try {
            cacheDir.listFiles()?.forEach { f ->
                if ((f.name.startsWith("wall_preview_") || f.name.startsWith("wall_dl_")) && f.name.endsWith(".mp4")) {
                    f.delete()
                }
            }
        } catch (_: Throwable) {
        }
    }

    private fun closePreview() {
        if (installing) return
        val s = sheet ?: return
        sheet = null
        previewGen++
        releasePreviewResources()
        s.animate().alpha(0f).setDuration(160L).withEndAction { (s.parent as? ViewGroup)?.removeView(s) }.start()
    }

    companion object {
        const val EXTRA_KEY = "key"
        const val EXTRA_LIVE = "live"

        private const val LIVE_BASE = "https://motionbgs.com"
        private const val MAX_LIVE_WALL_BYTES = 150L * 1024L * 1024L
        private const val BROWSER_UA =
            "Mozilla/5.0 (Linux; Android 14; Pixel 8) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/126.0.0.0 Mobile Safari/537.36"

        private val LIVE_CARD_REGEX = Regex(
            "<a\\s+title=\"([^\"]+)\"\\s+href=[\"']?([^>\"'\\s]+)[\"']?[^>]*>[\\s\\S]{0,900}?<img[^>]*\\bsrc=[\"']?([^>\"'\\s]+)[\"']?",
            RegexOption.IGNORE_CASE,
        )
        private val LIVE_VIDEO_SOURCE_REGEX = Regex(
            "<source[^>]*\\bsrc=[\"']?((?:https://motionbgs\\.com)?/media/\\d+/[^\"'\\s>]+\\.mp4)",
            RegexOption.IGNORE_CASE,
        )
        private val LIVE_VIDEO_POSTER_REGEX = Regex(
            "<video[^>]*\\bposter=[\"']?([^\"'\\s>]+)",
            RegexOption.IGNORE_CASE,
        )
        private val LIVE_ANY_MP4_REGEX = Regex(
            "(?:https://motionbgs\\.com)?(/media/\\d+/[^\"'\\s>]+\\.mp4)",
            RegexOption.IGNORE_CASE,
        )
        private val LIVE_DL_ANCHOR_REGEX = Regex(
            "<a[^>]*href=[\"']?(/dl/(4k|hd|mhd)/(\\d+)/?)[\"']?[^>]*>([\\s\\S]{0,600}?)</a>",
            RegexOption.IGNORE_CASE,
        )
        private val LIVE_SIZE_MB_REGEX = Regex(
            "\\((\\d+(?:\\.\\d+)?)\\s*Mb\\)",
            RegexOption.IGNORE_CASE,
        )
        private val LIVE_RES_REGEX = Regex(
            "(\\d{3,4}x\\d{3,4})",
            RegexOption.IGNORE_CASE,
        )
        private val LIVE_MEDIA_ID_REGEX = Regex(
            "/media/(\\d+)/",
            RegexOption.IGNORE_CASE,
        )

        fun open(a: Activity, key: String, live: Boolean = false) {
            a.startActivity(
                Intent(a, WallsActivity::class.java)
                    .putExtra(EXTRA_KEY, key)
                    .putExtra(EXTRA_LIVE, live),
            )
        }
    }
}
