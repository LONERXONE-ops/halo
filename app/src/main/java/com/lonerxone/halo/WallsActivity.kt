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
 *   with instant live preview and original 4K (3840x2160) / 1080p HD download.
 *
 * The island is wide, so it gets landscape 16:9 wallpapers. The notification
 * center is tall, so it gets portrait 9:16 wallpapers (and center-cropped
 * live topics). Everything chosen is saved locally so it keeps working offline.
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
        val label: String,
        val detail: String,
        val url: String,
        val sizeBytes: Long,
        val is4k: Boolean = false,
    )

    private class ResolvedLive(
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

    private val io = Executors.newFixedThreadPool(4)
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
        liveMode && island -> "Original 4K live wallpapers for the island"
        liveMode -> "Original 4K live wallpapers for behind your notifications"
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
            segment(R.drawable.ic_play, "Live 4K", liveMode) { switchMode(live = true) },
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
            // Desktop pictures for the wide island, phone pictures for the tall center.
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
                        // "original" keeps the picture's real shape ("large" is a zoomed-in crop).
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
     * Resolves the instant looping preview MP4 AND the real original 4K / 1080p / Mobile HD
     * download streams from a MotionBGs detail page.
     */
    private fun resolveLiveStreams(detailHtml: String, detailUrl: String, expectedPreviewGen: Int): ResolvedLive {
        val previewUrl = (LIVE_VIDEO_SOURCE_REGEX.find(detailHtml)?.groupValues?.getOrNull(1)
            ?: LIVE_ANY_MP4_REGEX.find(detailHtml)?.groupValues?.getOrNull(1))
            ?.takeIf { it.isNotBlank() }
            ?.let { absLiveUrl(it) }

        val posterUrl = LIVE_VIDEO_POSTER_REGEX.find(detailHtml)?.groupValues?.getOrNull(1)
            ?.takeIf { it.isNotBlank() }
            ?.let { absLiveUrl(it) }

        val dlMap = LinkedHashMap<String, String>()
        var mediaId: String? = null
        for (m in LIVE_DL_REGEX.findAll(detailHtml)) {
            val tier = m.groupValues[1].lowercase(Locale.US)
            val id = m.groupValues[2]
            if (mediaId == null) mediaId = id
            dlMap.putIfAbsent(tier, "$LIVE_BASE/dl/$tier/$id")
        }
        if (mediaId == null) {
            mediaId = LIVE_MEDIA_ID_REGEX.find(detailHtml)?.groupValues?.getOrNull(1)
        }

        val options = ArrayList<LiveQuality>(3)

        // Probe /dl/4k/<id> first so BOTH desktop and mobile pages default to true original 4K quality.
        if (mediaId != null && previewGen == expectedPreviewGen && !isDestroyed) {
            val url4k = dlMap["4k"] ?: "$LIVE_BASE/dl/4k/$mediaId"
            val size4k = probeMp4Size(url4k, detailUrl)
            if (size4k > 0L) {
                options += LiveQuality(
                    label = "4K",
                    detail = "Original 4K",
                    url = url4k,
                    sizeBytes = size4k,
                    is4k = true,
                )
            }
        }

        // Probe /dl/hd/<id> (1080p Full HD) as high-res option and automatic fallback.
        if (mediaId != null && previewGen == expectedPreviewGen && !isDestroyed) {
            val urlHd = dlMap["hd"] ?: "$LIVE_BASE/dl/hd/$mediaId"
            val sizeHd = probeMp4Size(urlHd, detailUrl)
            if (sizeHd > 0L) {
                options += LiveQuality(
                    label = "1080p",
                    detail = "Full HD",
                    url = urlHd,
                    sizeBytes = sizeHd,
                    is4k = false,
                )
            }
        }

        // Include native portrait Mobile HD when present on /mobile/ pages for users wanting a compact portrait clip.
        val urlMhd = dlMap["mhd"]
        if (urlMhd != null && previewGen == expectedPreviewGen && !isDestroyed) {
            val sizeMhd = probeMp4Size(urlMhd, detailUrl)
            if (sizeMhd > 0L) {
                options += LiveQuality(
                    label = "Portrait HD",
                    detail = "Mobile HD",
                    url = urlMhd,
                    sizeBytes = sizeMhd,
                    is4k = false,
                )
            }
        }

        if (options.isEmpty() && previewUrl != null) {
            options += LiveQuality(
                label = "HD",
                detail = "Live video",
                url = previewUrl,
                sizeBytes = 0L,
                is4k = false,
            )
        }

        return ResolvedLive(previewUrl, posterUrl, options)
    }

    /** Sends a fast HEAD check to confirm the endpoint returns video/mp4 and get its exact byte size. */
    private fun probeMp4Size(url: String, referer: String): Long {
        val c = openConn(url, browserUa = true, readTimeoutMs = 10_000, referer = referer)
        return try {
            c.requestMethod = "HEAD"
            val code = c.responseCode
            val ct = c.contentType?.lowercase(Locale.US).orEmpty()
            val len = c.contentLengthLong
            if (code in 200..299 && (ct.contains("video") || ct.contains("octet-stream") || ct.isEmpty()) && len > 0L && len <= MAX_LIVE_WALL_BYTES) {
                len
            } else {
                -1L
            }
        } catch (_: Throwable) {
            -1L
        } finally {
            c.disconnect()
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
            if (code !in 200..299) return false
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
                            if (now - lastUiMs >= 80L || (expectedTotal > 0L && total >= expectedTotal)) {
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

    private fun openConn(
        url: String,
        browserUa: Boolean,
        readTimeoutMs: Int,
        referer: String = "$LIVE_BASE/",
    ): HttpURLConnection {
        val c = URL(url).openConnection() as HttpURLConnection
        c.instanceFollowRedirects = true
        c.setRequestProperty("User-Agent", if (browserUa) BROWSER_UA else "Halo-Android")
        if (browserUa) {
            c.setRequestProperty("Referer", referer)
        }
        c.connectTimeout = 15_000
        c.readTimeout = readTimeoutMs
        return c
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
            addView(label("4K", 9.5f, Color.WHITE, true).apply {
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
            // As the wallpapers really are: desktop 16:9, phone 9:16.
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
     * Shows the wallpaper in place with Set and Cancel.
     * For static photos, loads the crisp full image.
     * For live wallpapers, plays an instant muted looping preview and downloads
     * the original 4K (3840x2160) or 1080p HD MP4 with live progress when Set is tapped.
     */
    private fun preview(w: Wall) {
        if (sheet != null) closePreview()
        val myPreviewGen = ++previewGen
        val root = window.decorView as ViewGroup
        val s = FrameLayout(this).apply {
            setBackgroundColor(Color.argb(235, 0, 0, 0))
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

        var badgeText: TextView? = null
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
                val bt = label("LIVE", 10.5f, Color.WHITE, true).apply {
                    letterSpacing = 0.06f
                    setPadding(dp(5), 0, 0, 0)
                }
                badgeText = bt
                addView(bt)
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
        // The whole wallpaper as it is: 16:9 for the island, 9:16 for notifications.
        box.addView(
            frame,
            if (island) {
                LinearLayout.LayoutParams(sw, (sw * 9f / 16f).toInt())
            } else {
                LinearLayout.LayoutParams((sw * 0.62f).toInt(), (sw * 0.62f * 16f / 9f).toInt())
            },
        )

        val state = label(
            if (w.isLive) "Loading live preview and 4K stream…" else "Getting the full picture…",
            13f,
            Color.rgb(160, 160, 168),
            false,
        ).apply {
            gravity = Gravity.CENTER
            setPadding(0, dp(14), 0, dp(10))
        }
        box.addView(state)

        // Monochrome quality picker (only visible in Live mode when multiple quality tiers exist).
        val qualityRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
            visibility = View.GONE
            setPadding(0, 0, 0, dp(14))
        }
        box.addView(qualityRow, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))

        // Crisp monochrome progress bar shown during original 4K download.
        val progressTrack = FrameLayout(this).apply {
            background = round(Color.rgb(38, 38, 42), dpf(2f))
            visibility = View.GONE
        }
        val progressFill = View(this).apply {
            background = round(Color.WHITE, dpf(2f))
        }
        progressTrack.addView(progressFill, FrameLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT))
        box.addView(
            progressTrack,
            LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(4)).apply {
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
            alpha = 0.5f
            isEnabled = false
        }
        row.addView(cancel, LinearLayout.LayoutParams(0, dp(50), 1f))
        row.addView(set, LinearLayout.LayoutParams(0, dp(50), 1.4f).apply { marginStart = dp(10) })
        box.addView(row, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        s.addView(box, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.CENTER))
        root.addView(s)
        sheet = s
        s.alpha = 0f
        frame.scaleX = 0.9f
        frame.scaleY = 0.9f
        s.animate().alpha(1f).setDuration(180L).start()
        frame.animate().scaleX(1f).scaleY(1f).setDuration(360L).setInterpolator(OvershootInterpolator(1.4f)).start()

        if (w.isLive) {
            var liveOptions: List<LiveQuality> = emptyList()
            var selectedIdx = 0
            var readyPreviewFile: File? = null
            var resolvedPreviewUrl: String? = null
            var bestPoster: Bitmap? = thumbs.get(w.thumb)
            var downloading = false

            fun updateQualityUi() {
                val chosen = liveOptions.getOrNull(selectedIdx) ?: return
                badgeText?.text = if (chosen.is4k) "4K LIVE" else "${chosen.label.uppercase(Locale.US)} LIVE"
                val sizePart = formatMb(chosen.sizeBytes).takeIf { it.isNotEmpty() }?.let { " ($it)" }.orEmpty()
                state.text = "${chosen.detail}$sizePart ready"
                if (liveOptions.size > 1) {
                    qualityRow.visibility = View.VISIBLE
                    qualityRow.removeAllViews()
                    for ((i, opt) in liveOptions.withIndex()) {
                        val active = i == selectedIdx
                        val sizeStr = formatMb(opt.sizeBytes)
                        val chipText = if (sizeStr.isNotEmpty()) "${opt.label} · $sizeStr" else opt.label
                        qualityRow.addView(
                            label(chipText, 12f, if (active) Color.BLACK else Color.rgb(215, 215, 222), true).apply {
                                gravity = Gravity.CENTER
                                setPadding(dp(13), dp(6), dp(13), dp(6))
                                background = round(if (active) Color.WHITE else Color.rgb(34, 34, 38), dpf(15f))
                                setOnClickListener {
                                    if (!downloading && selectedIdx != i) {
                                        selectedIdx = i
                                        updateQualityUi()
                                    }
                                }
                            },
                            LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                                if (i > 0) marginStart = dp(8)
                            },
                        )
                    }
                } else {
                    qualityRow.visibility = View.GONE
                }
            }

            io.execute {
                val resolved = try {
                    val detailHtml = get(w.detailUrl, browserUa = true)
                    resolveLiveStreams(detailHtml, w.detailUrl, myPreviewGen)
                } catch (_: Throwable) {
                    null
                }

                // Upgrade the preview poster bitmap if a sharper poster URL exists on the detail page.
                val sharpPoster = resolved?.posterUrl?.let { pUrl ->
                    try {
                        val data = bytes(pUrl, browserUa = true)
                        BitmapFactory.decodeByteArray(data, 0, data.size)
                    } catch (_: Throwable) {
                        null
                    }
                }
                if (sharpPoster != null) {
                    bestPoster = sharpPoster
                    ui.post {
                        if (sheet === s && previewGen == myPreviewGen && !isDestroyed) {
                            img.setImageBitmap(sharpPoster)
                        }
                    }
                }

                // Download the lightweight preview MP4 for instant playback in the sheet.
                val previewTmp = File(cacheDir, "wall_preview_${myPreviewGen}_${w.id}.mp4")
                val previewOk = resolved?.previewUrl != null &&
                    downloadToFile(resolved.previewUrl, previewTmp, myPreviewGen, referer = w.detailUrl)
                if (!previewOk) {
                    try {
                        previewTmp.delete()
                    } catch (_: Throwable) {
                    }
                }

                ui.post {
                    if (sheet !== s || previewGen != myPreviewGen || isDestroyed) {
                        try {
                            previewTmp.delete()
                        } catch (_: Throwable) {
                        }
                        return@post
                    }
                    if (resolved == null || resolved.options.isEmpty()) {
                        state.text = "Couldn't load this live wallpaper. Try another."
                        return@post
                    }
                    liveOptions = resolved.options
                    resolvedPreviewUrl = resolved.previewUrl
                    selectedIdx = 0
                    if (previewOk) {
                        readyPreviewFile = previewTmp
                        previewFile = previewTmp
                        val lv = LiveVideoView(this).apply {
                            setVideo(previewTmp, System.currentTimeMillis())
                            activePlayback = true
                        }
                        previewVideo = lv
                        videoSlot.removeAllViews()
                        videoSlot.addView(lv, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
                    }
                    updateQualityUi()
                    set.isEnabled = true
                    set.animate().alpha(1f).setDuration(200L).start()
                }
            }

            set.setOnClickListener {
                if (downloading) return@setOnClickListener
                val chosen = liveOptions.getOrNull(selectedIdx) ?: return@setOnClickListener
                downloading = true
                set.isEnabled = false
                set.alpha = 0.5f
                qualityRow.alpha = 0.45f
                progressTrack.visibility = View.VISIBLE
                progressFill.layoutParams = (progressFill.layoutParams as FrameLayout.LayoutParams).apply { width = 0 }
                progressFill.requestLayout()
                val fallbackPoster = bestPoster

                io.execute {
                    // Build download candidates: chosen quality first, then automatic lower-tier fallback if 4K fails to decode.
                    val candidates = ArrayList<LiveQuality>()
                    candidates += chosen
                    liveOptions.forEach { opt ->
                        if (opt !== chosen && opt.url != chosen.url) candidates += opt
                    }

                    var finalResult: LiveMedia.ImportResult? = null
                    var usedLabel = chosen.detail
                    for ((attemptIdx, opt) in candidates.withIndex()) {
                        if (previewGen != myPreviewGen || isDestroyed) break
                        ui.post {
                            if (sheet === s && previewGen == myPreviewGen && !isDestroyed) {
                                state.text = if (attemptIdx == 0) {
                                    "Downloading ${opt.detail}…"
                                } else {
                                    "Switching to ${opt.detail}…"
                                }
                            }
                        }

                        // If the only available option is the already-downloaded preview clip, reuse it directly.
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
                                        val frac = (got.toFloat() / total.toFloat()).coerceIn(0f, 1f)
                                        val pct = (frac * 100f).toInt()
                                        state.text = "Downloading ${opt.detail}… $pct% (${formatMb(got)} / ${formatMb(total)})"
                                        val trackW = progressTrack.width
                                        if (trackW > 0) {
                                            progressFill.layoutParams = (progressFill.layoutParams as FrameLayout.LayoutParams).apply {
                                                width = (trackW * frac).toInt().coerceAtLeast(dp(6))
                                            }
                                            progressFill.requestLayout()
                                        }
                                    } else {
                                        state.text = "Downloading ${opt.detail}… ${formatMb(got)}"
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

                        // Lock out cancel/back synchronously before touching disk install.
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
                                state.text = "Installing ${opt.detail}…"
                                val trackW = progressTrack.width
                                if (trackW > 0) {
                                    progressFill.layoutParams = (progressFill.layoutParams as FrameLayout.LayoutParams).apply { width = trackW }
                                    progressFill.requestLayout()
                                }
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
                            usedLabel = opt.detail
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
                            if (island) IslandStore.showPop(usedLabel, "Set", Colors.INK, R.drawable.ic_play, 2_400L)
                            setResult(RESULT_OK)
                            finish()
                        } else {
                            progressTrack.visibility = View.GONE
                            qualityRow.alpha = 1f
                            cancel.isEnabled = true
                            set.isEnabled = true
                            set.alpha = 1f
                            state.text = finalResult?.error ?: "Couldn't download live wallpaper. Try again."
                        }
                    }
                }
            }
            return
        }

        // Static photo path: shrink to at most 2160 px and keep ready to save.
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
                set.animate().alpha(1f).setDuration(200L).start()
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
                        if (island) IslandStore.showPop("Wallpaper", "Set", Colors.INK, R.drawable.ic_image, 2_200L)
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
        private val LIVE_DL_REGEX = Regex(
            "/dl/(4k|hd|mhd)/(\\d+)",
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
