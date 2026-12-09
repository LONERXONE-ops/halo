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
import java.util.concurrent.Executors

/**
 * Built-in wallpaper gallery for the island and the notification center.
 *
 * Supports two modes in one monochrome gallery:
 * - Photos: static Wallhaven wallpapers (SFW only, free, no account).
 * - Live: looping MP4 live wallpapers (MotionBGs, SFW only, free, no account)
 *   with live looping preview right inside the preview sheet.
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
    )

    private class Topic(val name: String, val q: String, val cats: String = "111", val sort: String = "random")
    private class LiveTopic(val name: String, val path: String, val trailingSlashPages: Boolean = false)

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
    private val thumbs = object : LruCache<String, Bitmap>(24 * 1024 * 1024) {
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
    private var saving = false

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
        if (saving) return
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
                    // Pagination reached the end cleanly.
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
            val rawThumb = m.groupValues[3].trim()
            if (rawHref.isEmpty() || rawThumb.isEmpty()) continue
            val detailUrl = absLiveUrl(rawHref)
            val thumbUrl = absLiveUrl(rawThumb)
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
                thumb = thumbUrl,
                full = "",
                isLive = true,
                detailUrl = detailUrl,
                title = cleanTitle,
            )
        }
        return out
    }

    private fun extractLiveMp4Url(html: String): String? {
        // Prefer the canonical <video><source src=...> stream so /mobile/ pages return their native portrait MP4.
        val sourceMatch = LIVE_VIDEO_SOURCE_REGEX.find(html)?.groupValues?.getOrNull(1)
        if (!sourceMatch.isNullOrBlank()) return absLiveUrl(sourceMatch)
        val anyMatch = LIVE_ANY_MP4_REGEX.find(html)?.groupValues?.getOrNull(1)
        return anyMatch?.takeIf { it.isNotBlank() }?.let { absLiveUrl(it) }
    }

    private fun absLiveUrl(path: String): String = when {
        path.startsWith("http://") || path.startsWith("https://") -> path
        path.startsWith("//") -> "https:$path"
        path.startsWith("/") -> LIVE_BASE + path
        else -> "$LIVE_BASE/$path"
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

    private fun downloadToFile(url: String, dst: File, expectedPreviewGen: Int): Boolean {
        val c = openConn(url, browserUa = true, readTimeoutMs = 35_000)
        return try {
            var total = 0L
            c.inputStream.use { input ->
                dst.outputStream().use { out ->
                    val buf = ByteArray(32 * 1024)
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

    private fun openConn(url: String, browserUa: Boolean, readTimeoutMs: Int): HttpURLConnection {
        val c = URL(url).openConnection() as HttpURLConnection
        c.instanceFollowRedirects = true
        c.setRequestProperty("User-Agent", if (browserUa) BROWSER_UA else "Halo-Android")
        if (browserUa) {
            c.setRequestProperty("Referer", "$LIVE_BASE/")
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
                    val d = bytes(w.thumb, browserUa = isLiveThumb)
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
     * For live wallpapers, downloads and plays the muted looping MP4 live inside the sheet.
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

        if (w.isLive) {
            val badge = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding(dp(10), dp(5), dp(11), dp(5))
                background = GradientDrawable().apply {
                    setColor(Color.argb(190, 0, 0, 0))
                    setStroke(dp(1), Color.argb(60, 255, 255, 255))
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
            if (w.isLive) "Loading live preview…" else "Getting the full picture…",
            13f,
            Color.rgb(160, 160, 168),
            false,
        ).apply {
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
            var readyFile: File? = null
            io.execute {
                val tmp = File(cacheDir, "wall_preview_${myPreviewGen}_${w.id}.mp4")
                val ok = try {
                    val detailHtml = get(w.detailUrl, browserUa = true)
                    val mp4Url = extractLiveMp4Url(detailHtml)
                    mp4Url != null && downloadToFile(mp4Url, tmp, myPreviewGen)
                } catch (_: Throwable) {
                    false
                }
                if (!ok) {
                    try {
                        tmp.delete()
                    } catch (_: Throwable) {
                    }
                }
                ui.post {
                    if (sheet !== s || previewGen != myPreviewGen || isDestroyed) {
                        try {
                            tmp.delete()
                        } catch (_: Throwable) {
                        }
                        return@post
                    }
                    if (!ok) {
                        state.text = "Couldn't load this live wallpaper. Try another."
                        return@post
                    }
                    readyFile = tmp
                    previewFile = tmp
                    val lv = LiveVideoView(this).apply {
                        setVideo(tmp, System.currentTimeMillis())
                        activePlayback = true
                    }
                    previewVideo = lv
                    videoSlot.removeAllViews()
                    videoSlot.addView(lv, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
                    state.text = if (island) "Looping live preview ready for the island" else "Looping live preview ready for notifications"
                    set.isEnabled = true
                    set.animate().alpha(1f).setDuration(200L).start()
                }
            }
            set.setOnClickListener {
                val src = readyFile ?: return@setOnClickListener
                saving = true
                set.isEnabled = false
                cancel.isEnabled = false
                state.text = "Setting live wallpaper…"
                val fallbackPoster = thumbs.get(w.thumb)
                io.execute {
                    val res = LiveMedia.installVideoFile(this, src, key, fallbackPoster)
                    ui.post {
                        saving = false
                        if (isDestroyed) return@post
                        if (res.ok) {
                            releasePreviewResources()
                            HaloService.instance?.reloadPrefs()
                            if (island) IslandStore.showPop("Live wallpaper", "Set", Colors.INK, R.drawable.ic_play, 2_400L)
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
            return
        }

        // Static photo path: shrink to at most 1600 px and keep ready to save.
        var full: Bitmap? = null
        io.execute {
            val b = try {
                val data = bytes(w.full, browserUa = false)
                val o = BitmapFactory.Options().apply { inJustDecodeBounds = true }
                BitmapFactory.decodeByteArray(data, 0, data.size, o)
                var sample = 1
                while (maxOf(o.outWidth, o.outHeight) / (sample * 2) >= 1600) sample *= 2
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
            saving = true
            set.isEnabled = false
            cancel.isEnabled = false
            state.text = "Setting…"
            io.execute {
                val res = LiveMedia.installPhotoBitmap(this, b, key)
                ui.post {
                    saving = false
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
    }

    private fun cleanupPreviewCache() {
        try {
            cacheDir.listFiles()?.forEach { f ->
                if (f.name.startsWith("wall_preview_") && f.name.endsWith(".mp4")) {
                    f.delete()
                }
            }
        } catch (_: Throwable) {
        }
    }

    private fun closePreview() {
        if (saving) return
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
        private const val MAX_LIVE_WALL_BYTES = 50L * 1024L * 1024L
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
        private val LIVE_ANY_MP4_REGEX = Regex(
            "(?:https://motionbgs\\.com)?(/media/\\d+/[^\"'\\s>]+\\.mp4)",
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
