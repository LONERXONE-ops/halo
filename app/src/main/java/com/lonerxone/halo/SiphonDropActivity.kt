package com.lonerxone.halo

import android.app.Activity
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.text.InputType
import android.text.TextUtils
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.WindowInsets
import android.view.animation.DecelerateInterpolator
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import java.util.concurrent.Executors

/**
 * Top-anchored Halo Dynamic Island drop-down for SIPHON downloads.
 *
 * Flow:
 * 1. User taps the Download button in Halo's notification center.
 * 2. Island drops down showing "Paste your link" (plus 1-tap clipboard paste).
 * 3. Inspecting menu runs live through SIPHON's bridge.
 * 4. Island expands further to show the found video and available sizes/qualities.
 * 5. User taps "Download over WiFi" or "Download over data anyway" and SIPHON starts downloading.
 */
class SiphonDropActivity : Activity() {

    private val bgCard = Color.rgb(12, 12, 14)
    private val bgElevated = Color.rgb(22, 22, 26)
    private val textPrimary = Color.rgb(245, 245, 247)
    private val textSecondary = Color.rgb(154, 154, 163)

    private val io = Executors.newSingleThreadExecutor()
    private val ui = Handler(Looper.getMainLooper())

    private lateinit var card: LinearLayout
    private lateinit var body: LinearLayout
    private var linkInput: EditText? = null
    private var selectedIndex = 0
    private var lastInspect: SiphonLink.InspectResult? = null
    private var closing = false

    private fun dp(v: Int): Int = (v * resources.displayMetrics.density + 0.5f).toInt()
    private fun dpf(v: Float): Float = v * resources.displayMetrics.density

    private fun pillBg(color: Int, radius: Float, strokeColor: Int = Color.argb(36, 255, 255, 255), strokeDp: Int = 1) =
        GradientDrawable().apply {
            setColor(color)
            cornerRadius = radius
            if (strokeDp > 0) setStroke(dp(strokeDp), strokeColor)
        }

    private fun label(text: CharSequence, sp: Float, color: Int, bold: Boolean = false) = TextView(this).apply {
        this.text = text
        setTextSize(TypedValue.COMPLEX_UNIT_SP, sp)
        setTextColor(color)
        if (bold) setTypeface(typeface, Typeface.BOLD)
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (!SiphonLink.isInstalled(this)) {
            Toast.makeText(this, "SIPHON is not installed", Toast.LENGTH_SHORT).show()
            finish()
            return
        }
        window.setDecorFitsSystemWindows(false)
        setContentView(buildShell())
        showPasteStage()
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        closing = false
        showPasteStage()
    }

    override fun onDestroy() {
        io.shutdownNow()
        super.onDestroy()
    }

    @Deprecated("Deprecated in Java")
    override fun onBackPressed() {
        closeSmooth()
    }

    private fun buildShell(): View {
        val root = FrameLayout(this).apply {
            setBackgroundColor(Color.argb(95, 0, 0, 0))
            setOnClickListener { closeSmooth() }
        }

        card = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            isClickable = true
            background = pillBg(bgCard, dpf(30f), Color.argb(46, 255, 255, 255), 1)
            elevation = dpf(14f)
            setPadding(dp(18), dp(16), dp(18), dp(18))
        }

        // Header row
        val header = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val iconWrap = FrameLayout(this).apply {
            background = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(Colors.INK)
            }
            addView(
                ImageView(this@SiphonDropActivity).apply {
                    setImageResource(R.drawable.ic_download)
                    setColorFilter(Color.BLACK)
                },
                FrameLayout.LayoutParams(dp(16), dp(16), Gravity.CENTER)
            )
        }
        header.addView(iconWrap, LinearLayout.LayoutParams(dp(30), dp(30)))

        val titleCol = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(10), 0, dp(8), 0)
        }
        titleCol.addView(label("SIPHON Download", 15f, textPrimary, bold = true))
        titleCol.addView(label("Inspect and send straight to SIPHON", 11.5f, textSecondary))
        header.addView(titleCol, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))

        val closeBtn = ImageView(this).apply {
            setImageResource(R.drawable.ic_close)
            setColorFilter(textSecondary)
            setPadding(dp(8), dp(8), dp(8), dp(8))
            background = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(bgElevated)
            }
            setOnClickListener { closeSmooth() }
        }
        header.addView(closeBtn, LinearLayout.LayoutParams(dp(34), dp(34)))
        card.addView(header)

        body = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(0, dp(14), 0, 0)
        }
        card.addView(body)

        val lp = FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT,
            ViewGroup.LayoutParams.WRAP_CONTENT,
            Gravity.TOP
        ).apply {
            marginStart = dp(12)
            marginEnd = dp(12)
        }
        root.addView(card, lp)

        root.setOnApplyWindowInsetsListener { _, insets ->
            val top = insets.getInsets(WindowInsets.Type.statusBars()).top
            val bottom = maxOf(
                insets.getInsets(WindowInsets.Type.systemBars()).bottom,
                insets.getInsets(WindowInsets.Type.ime()).bottom
            )
            root.setPadding(0, top + dp(10), 0, bottom + dp(12))
            insets
        }

        // Spring drop-down entrance from the camera island
        card.alpha = 0f
        card.translationY = -dpf(44f)
        card.scaleX = 0.92f
        card.scaleY = 0.88f
        card.animate()
            .alpha(1f)
            .translationY(0f)
            .scaleX(1f)
            .scaleY(1f)
            .setDuration(320L)
            .setInterpolator(DecelerateInterpolator(2.2f))
            .start()

        return root
    }

    private fun readClipboardUrl(): String? {
        return try {
            val cm = getSystemService(CLIPBOARD_SERVICE) as ClipboardManager
            val text = cm.primaryClip?.getItemAt(0)?.text?.toString()?.trim().orEmpty()
            val match = Regex("""https?://\S+""").find(text)?.value
            match ?: if (text.startsWith("http://") || text.startsWith("https://")) text else null
        } catch (_: Exception) {
            null
        }
    }

    private fun showPasteStage(prefill: String? = null, errorMessage: String? = null) {
        body.removeAllViews()

        if (!errorMessage.isNullOrBlank()) {
            val errView = label(errorMessage, 12.5f, Colors.RED).apply {
                background = pillBg(Color.argb(35, 255, 69, 58), dpf(14f), Color.argb(90, 255, 69, 58), 1)
                setPadding(dp(12), dp(9), dp(12), dp(9))
            }
            body.addView(
                errView,
                LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                    bottomMargin = dp(10)
                }
            )
        }

        val clipUrl = readClipboardUrl()
        val input = EditText(this).apply {
            hint = "Paste your link"
            setText(prefill ?: "")
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 14.5f)
            setTextColor(textPrimary)
            setHintTextColor(textSecondary)
            isSingleLine = true
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_URI
            imeOptions = EditorInfo.IME_ACTION_GO
            background = pillBg(bgElevated, dpf(16f))
            setPadding(dp(14), dp(12), dp(14), dp(12))
        }
        linkInput = input
        body.addView(
            input,
            LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
        )

        val doInspect = {
            val url = input.text?.toString()?.trim().orEmpty()
            if (url.isNotBlank()) {
                hideKeyboard(input)
                startInspect(url)
            } else {
                Toast.makeText(this, "Paste a link first", Toast.LENGTH_SHORT).show()
            }
        }

        input.setOnEditorActionListener { _, actionId, _ ->
            if (actionId == EditorInfo.IME_ACTION_GO || actionId == EditorInfo.IME_ACTION_DONE) {
                doInspect()
                true
            } else {
                false
            }
        }

        val actionRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }

        val pasteBtn = makeButton("Paste", primary = false) {
            val url = readClipboardUrl()
            if (!url.isNullOrBlank()) {
                input.setText(url)
                input.setSelection(url.length)
                hideKeyboard(input)
                startInspect(url)
            } else {
                Toast.makeText(this, "No link found in clipboard", Toast.LENGTH_SHORT).show()
            }
        }
        actionRow.addView(
            pasteBtn,
            LinearLayout.LayoutParams(0, dp(46), 1f).apply { marginEnd = dp(8) }
        )

        val inspectBtn = makeButton("Inspect link", primary = true) { doInspect() }
        actionRow.addView(
            inspectBtn,
            LinearLayout.LayoutParams(0, dp(46), 1.3f)
        )

        body.addView(
            actionRow,
            LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                topMargin = dp(12)
            }
        )

        if (!clipUrl.isNullOrBlank() && prefill.isNullOrBlank()) {
            val clipChip = label("Clipboard link ready: ${clipUrl.take(48)}", 11.5f, textSecondary).apply {
                maxLines = 1
                ellipsize = TextUtils.TruncateAt.END
                setPadding(dp(4), dp(10), dp(4), 0)
                setOnClickListener {
                    input.setText(clipUrl)
                    hideKeyboard(input)
                    startInspect(clipUrl)
                }
            }
            body.addView(clipChip)
        }
    }

    private fun startInspect(url: String) {
        body.removeAllViews()

        val row = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            setPadding(dp(8), dp(18), dp(8), dp(14))
        }
        val spinner = ProgressBar(this).apply {
            indeterminateTintList = android.content.res.ColorStateList.valueOf(Colors.INK)
        }
        row.addView(spinner, LinearLayout.LayoutParams(dp(36), dp(36)))
        row.addView(
            label("Inspecting link...", 15f, textPrimary, bold = true).apply {
                setPadding(0, dp(12), 0, dp(4))
            }
        )
        row.addView(
            label("Finding video and available sizes with SIPHON", 12f, textSecondary).apply {
                gravity = Gravity.CENTER
            }
        )
        body.addView(row)

        io.execute {
            val res = SiphonLink.inspect(this, url)
            ui.post {
                if (isFinishing || isDestroyed) return@post
                if (res.ok && res.formats.isNotEmpty()) {
                    lastInspect = res
                    selectedIndex = 0
                    showResultsStage(res)
                } else {
                    showPasteStage(prefill = url, errorMessage = res.error ?: "Could not inspect this link")
                }
            }
        }
    }

    private fun showResultsStage(res: SiphonLink.InspectResult) {
        body.removeAllViews()

        // Found video header
        val titleView = label(res.title, 15.5f, textPrimary, bold = true).apply {
            maxLines = 2
            ellipsize = TextUtils.TruncateAt.END
        }
        body.addView(titleView)

        val metaLine = listOf(res.site, res.formattedDuration)
            .filter { it.isNotBlank() }
            .joinToString("  ·  ")
        if (metaLine.isNotBlank()) {
            body.addView(
                label(metaLine, 12f, textSecondary).apply {
                    setPadding(0, dp(3), 0, dp(10))
                }
            )
        }

        body.addView(
            label("Choose quality and size", 12f, textSecondary, bold = true).apply {
                setPadding(0, dp(2), 0, dp(8))
            }
        )

        // Drop-down list of sizes & formats
        val listContainer = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
        }

        fun renderFormats() {
            listContainer.removeAllViews()
            res.formats.forEachIndexed { idx, fmt ->
                val picked = idx == selectedIndex
                val itemRow = LinearLayout(this).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.CENTER_VERTICAL
                    setPadding(dp(12), dp(10), dp(12), dp(10))
                    background = pillBg(
                        color = if (picked) Color.rgb(32, 32, 38) else bgElevated,
                        radius = dpf(14f),
                        strokeColor = if (picked) Colors.INK else Color.argb(30, 255, 255, 255),
                        strokeDp = if (picked) 1 else 1
                    )
                    setOnClickListener {
                        selectedIndex = idx
                        renderFormats()
                    }
                }

                val leftCol = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
                leftCol.addView(label(fmt.label, 13.5f, textPrimary, bold = picked))
                leftCol.addView(label(fmt.ext.uppercase(), 11f, textSecondary))
                itemRow.addView(leftCol, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))

                if (fmt.formattedSize.isNotBlank()) {
                    itemRow.addView(
                        label(fmt.formattedSize, 12.5f, if (picked) textPrimary else textSecondary, bold = picked)
                    )
                }

                listContainer.addView(
                    itemRow,
                    LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                        if (idx > 0) topMargin = dp(7)
                    }
                )
            }
        }
        renderFormats()

        val scroll = ScrollView(this).apply {
            isVerticalScrollBarEnabled = false
            addView(listContainer)
        }
        val maxListH = (resources.displayMetrics.heightPixels * 0.32f).toInt()
        body.addView(
            scroll,
            LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                // Constrain height when many formats exist
                if (res.formats.size > 4) height = maxListH
            }
        )

        // Action buttons: Download over WiFi / Download over data anyway
        val wifiBtn = makeButton("Download over WiFi", primary = true) {
            sendToSiphon(res, wifiOnly = true)
        }
        body.addView(
            wifiBtn,
            LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(48)).apply {
                topMargin = dp(14)
            }
        )

        val dataBtn = makeButton("Download over data anyway", primary = false) {
            sendToSiphon(res, wifiOnly = false)
        }
        body.addView(
            dataBtn,
            LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(46)).apply {
                topMargin = dp(8)
            }
        )

        // Smooth drop-down expansion feel
        body.alpha = 0f
        body.translationY = -dpf(10f)
        body.animate().alpha(1f).translationY(0f).setDuration(240L).setInterpolator(DecelerateInterpolator(2f)).start()
    }

    private fun sendToSiphon(meta: SiphonLink.InspectResult, wifiOnly: Boolean) {
        val chosen = meta.formats.getOrNull(selectedIndex) ?: meta.formats.firstOrNull() ?: return
        body.removeAllViews()
        body.addView(
            label("Sending to SIPHON...", 14f, textPrimary, bold = true).apply {
                gravity = Gravity.CENTER
                setPadding(0, dp(18), 0, dp(18))
            }
        )

        io.execute {
            val res = SiphonLink.enqueue(this, meta, chosen, wifiOnly)
            ui.post {
                if (res.ok) {
                    IslandStore.showPop("SIPHON", res.message, Colors.INK, R.drawable.ic_download, 3_400L)
                    closeSmooth()
                } else {
                    showPasteStage(prefill = meta.url, errorMessage = res.message)
                }
            }
        }
    }

    private fun makeButton(text: String, primary: Boolean, onClick: () -> Unit): TextView =
        label(text, 14f, if (primary) Color.BLACK else textPrimary, bold = true).apply {
            gravity = Gravity.CENTER
            background = pillBg(
                color = if (primary) Colors.INK else bgElevated,
                radius = dpf(24f),
                strokeColor = if (primary) Color.TRANSPARENT else Color.argb(40, 255, 255, 255),
                strokeDp = if (primary) 0 else 1
            )
            setOnClickListener { onClick() }
        }

    private fun hideKeyboard(view: View) {
        try {
            val imm = getSystemService(INPUT_METHOD_SERVICE) as InputMethodManager
            imm.hideSoftInputFromWindow(view.windowToken, 0)
        } catch (_: Exception) {
        }
    }

    private fun closeSmooth() {
        if (closing) return
        closing = true
        card.animate()
            .alpha(0f)
            .translationY(-dpf(36f))
            .scaleX(0.92f)
            .scaleY(0.88f)
            .setDuration(200L)
            .withEndAction {
                finish()
                @Suppress("DEPRECATION")
                overridePendingTransition(0, 0)
            }
            .start()
    }

    companion object {
        fun launch(context: Context) {
            try {
                val i = Intent(context, SiphonDropActivity::class.java)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP)
                context.startActivity(i)
            } catch (_: Exception) {
            }
        }
    }
}
