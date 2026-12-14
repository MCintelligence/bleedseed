package com.sloplvi.vault

import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.pdf.PdfRenderer
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.ParcelFileDescriptor
import android.text.method.ScrollingMovementMethod
import android.util.LruCache
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.ScrollView
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import java.util.Locale
import java.util.concurrent.Executors

// ---------- opening files from the Notes vault ----------

const val EXTRA_DOC = "doc"

/** Opens a file with BleedSeed's own viewer when it has one, otherwise offers another app. */
fun openDoc(act: VaultBase, doc: DocFile) = when (doc.kind) {
    DocKind.PDF -> act.startActivity(Intent(act, PdfActivity::class.java).putExtra(EXTRA_DOC, doc.name))
    DocKind.TEXT -> act.startActivity(Intent(act, TextViewerActivity::class.java).putExtra(EXTRA_DOC, doc.name))
    DocKind.OTHER -> act.confirm(
        "Open in another app?",
        "BleedSeed has no viewer for .${doc.ext.ifEmpty { "this" }} files. Another app can open it; " +
            "it gets a decrypted copy while it has the file open.",
        "Choose app",
    ) { openDocExternally(act, doc) }
}

fun openDocExternally(act: VaultBase, doc: DocFile) {
    val uri = VaultContentProvider.uriFor(act, doc)
    val view = Intent(Intent.ACTION_VIEW).setDataAndType(uri, Store.mimeOf(doc.file))
        .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
    act.launchExternal(Intent.createChooser(view, null))
}

fun shareDoc(act: VaultBase, doc: DocFile) {
    val uri = VaultContentProvider.uriFor(act, doc)
    val send = Intent(Intent.ACTION_SEND).putExtra(Intent.EXTRA_STREAM, uri).setType(Store.mimeOf(doc.file))
    send.clipData = android.content.ClipData.newRawUri("", uri)
    send.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
    act.launchExternal(Intent.createChooser(send, null))
}

fun fileSize(bytes: Long): String = when {
    bytes < 1024 -> "$bytes B"
    bytes < 1024 * 1024 -> String.format(Locale.ROOT, "%.0f KB", bytes / 1024.0)
    bytes < 1024L * 1024 * 1024 -> String.format(Locale.ROOT, "%.1f MB", bytes / (1024.0 * 1024))
    else -> String.format(Locale.ROOT, "%.2f GB", bytes / (1024.0 * 1024 * 1024))
}

// ---------- PDF viewer ----------

/**
 * PDF viewer on Android's built-in renderer. The decrypted PDF exists only as an in-memory file,
 * never on disk. Pages render as you scroll; tap a page to zoom into it.
 */
class PdfActivity : VaultBase() {
    private val worker = Executors.newSingleThreadExecutor()          // PdfRenderer is single-threaded
    private val main = Handler(Looper.getMainLooper())
    private var pfd: ParcelFileDescriptor? = null
    private var renderer: PdfRenderer? = null
    private var sizes: List<Pair<Int, Int>> = emptyList()           // page width/height in points
    private lateinit var list: RecyclerView
    private lateinit var bar: TopBar
    private lateinit var zoom: ZoomImageView
    private lateinit var zoomFrame: FrameLayout
    private lateinit var spinner: ProgressBar
    private val pages = object : LruCache<Int, Bitmap>((Runtime.getRuntime().maxMemory() / 6).toInt()) {
        override fun sizeOf(key: Int, value: Bitmap) = value.byteCount
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (isFinishing) return
        val doc = Store.findDoc(this, intent.getStringExtra(EXTRA_DOC) ?: "") ?: run { finish(); return }

        bar = TopBar(this, doc.name, { finish() })
        bar.action(R.drawable.ic_share, "Share") { shareDoc(this, doc) }
        list = RecyclerView(this).apply {
            layoutManager = LinearLayoutManager(context)
            setBackgroundColor(C.SURFACE)
            setPadding(dp(10), dp(6), dp(10), dp(24))
            clipToPadding = false
        }
        spinner = ProgressBar(this).apply { indeterminateTintList = android.content.res.ColorStateList.valueOf(C.ACCENT) }
        zoom = ZoomImageView(this).apply { setBackgroundColor(Color.WHITE) }
        zoomFrame = FrameLayout(this).apply {
            setBackgroundColor(C.SURFACE)
            visibility = View.GONE
            addView(zoom, FrameLayout.LayoutParams(-1, -1))
        }
        val frame = FrameLayout(this)
        frame.addView(list, FrameLayout.LayoutParams(-1, -1))
        frame.addView(spinner, FrameLayout.LayoutParams(dp(36), dp(36), Gravity.CENTER))
        frame.addView(zoomFrame, FrameLayout.LayoutParams(-1, -1))
        val col = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        col.addView(bar)
        col.addView(frame, LinearLayout.LayoutParams(-1, 0, 1f))
        setScreen(col)

        worker.execute {
            val fd = MemFile.decrypted(doc.file)
            val r = fd?.let { runCatching { PdfRenderer(it) }.getOrNull() }
            if (r == null) {
                runCatching { fd?.close() }
                main.post {
                    spinner.visibility = View.GONE
                    // locked (password) or damaged PDFs: let another app try
                    confirm("Can't open this PDF here",
                        "It may be password-protected or damaged. Try opening it in another app?", "Choose app") { openDocExternally(this, doc) }
                }
                return@execute
            }
            val s = (0 until r.pageCount).map { i -> r.openPage(i).use { it.width to it.height } }
            pfd = fd; renderer = r; sizes = s
            main.post {
                spinner.visibility = View.GONE
                bar.titleView.text = "${doc.file.nameWithoutExtension}  ·  ${s.size} ${if (s.size == 1) "page" else "pages"}"
                list.adapter = Pages()
            }
        }
    }

    /** Renders page [i] [scale]× the list width, on the worker thread. */
    private fun render(i: Int, targetW: Int, done: (Bitmap?) -> Unit) = worker.execute {
        val r = renderer ?: return@execute
        val (pw, ph) = sizes[i]
        var w = targetW.coerceAtLeast(1)
        var h = (w.toLong() * ph / pw).toInt().coerceAtLeast(1)
        val maxPx = 16_000_000
        if (w.toLong() * h > maxPx) { val k = Math.sqrt(maxPx.toDouble() / (w.toLong() * h)); w = (w * k).toInt(); h = (h * k).toInt() }
        val bmp = runCatching {
            Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888).also { b ->
                b.eraseColor(Color.WHITE)                              // PDFs draw onto transparent by default
                r.openPage(i).use { it.render(b, null, null, PdfRenderer.Page.RENDER_MODE_FOR_DISPLAY) }
            }
        }.getOrNull()
        main.post { done(bmp) }
    }

    private fun openZoom(i: Int) {
        zoomFrame.visibility = View.VISIBLE
        zoom.setImageBitmap(pages.get(i))
        render(i, (resources.displayMetrics.widthPixels * 2.5).toInt()) { b -> if (b != null && zoomFrame.visibility == View.VISIBLE) zoom.setImageBitmap(b) }
        bar.titleView.text = "Page ${i + 1} of ${sizes.size}"
    }

    @Deprecated("Deprecated in Java")
    override fun onBackPressed() {
        if (zoomFrame.visibility == View.VISIBLE) {
            zoomFrame.visibility = View.GONE
            zoom.setImageDrawable(null)
            bar.titleView.text = "${sizes.size} ${if (sizes.size == 1) "page" else "pages"}"
            return
        }
        @Suppress("DEPRECATION") super.onBackPressed()
    }

    override fun onDestroy() {
        worker.execute { runCatching { renderer?.close() }; runCatching { pfd?.close() } }
        worker.shutdown()
        pages.evictAll()
        super.onDestroy()
    }

    private inner class Holder(val img: ImageView) : RecyclerView.ViewHolder(img)

    private inner class Pages : RecyclerView.Adapter<Holder>() {
        override fun getItemCount() = sizes.size
        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int) = Holder(ImageView(parent.context).apply {
            scaleType = ImageView.ScaleType.FIT_XY
            setBackgroundColor(Color.WHITE)
            elevation = dp(1).toFloat()
        })

        override fun onBindViewHolder(h: Holder, position: Int) {
            val w = list.width - list.paddingLeft - list.paddingRight
            val (pw, ph) = sizes[position]
            h.img.layoutParams = RecyclerView.LayoutParams(w, (w.toLong() * ph / pw).toInt()).apply { bottomMargin = dp(10) }
            h.img.tag = position
            h.img.setOnClickListener { openZoom(position) }
            val cached = pages.get(position)
            if (cached != null) { h.img.setImageBitmap(cached); return }
            h.img.setImageDrawable(null)
            render(position, (w * 1.5).toInt()) { b ->
                if (b != null) pages.put(position, b)
                if (h.img.tag == position) h.img.setImageBitmap(b)
            }
        }
    }
}

// ---------- text viewer ----------

/** Read-only viewer for plain-text files kept in Notes (CSV, JSON, logs, code…). */
class TextViewerActivity : VaultBase() {
    private val limit = 1_000_000   // characters shown; bigger files open in another app

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (isFinishing) return
        val doc = Store.findDoc(this, intent.getStringExtra(EXTRA_DOC) ?: "") ?: run { finish(); return }

        val bar = TopBar(this, doc.name, { finish() })
        bar.action(R.drawable.ic_share, "Share") { shareDoc(this, doc) }
        val body = text("", 13.5f, C.TEXT, W.MONO).apply {
            setTextIsSelectable(true)
            setLineSpacing(0f, 1.25f)
            setPadding(dp(18), dp(8), dp(18), dp(40))
            movementMethod = ScrollingMovementMethod.getInstance()
        }
        val col = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        col.addView(bar)
        col.addView(ScrollView(this).apply { addView(body); isVerticalScrollBarEnabled = true }, LinearLayout.LayoutParams(-1, 0, 1f))
        setScreen(col)

        Thread {
            val txt = runCatching { Crypto.decryptBytes(doc.file).toString(Charsets.UTF_8) }.getOrDefault("")
            val cut = txt.length > limit
            val shown = if (cut) txt.substring(0, limit) else txt
            runOnUiThread {
                if (isFinishing) return@runOnUiThread
                body.text = shown.ifEmpty { "(empty file)" }
                if (cut) toast("Showing the first part. Open it in another app to see all of it.")
            }
        }.start()
    }
}
