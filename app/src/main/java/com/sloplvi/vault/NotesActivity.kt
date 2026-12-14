package com.sloplvi.vault

import android.content.Intent
import android.content.res.ColorStateList
import android.net.Uri
import android.text.Editable
import android.text.TextUtils
import android.text.TextWatcher
import android.text.format.DateUtils
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.HorizontalScrollView
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import java.util.Locale

/** Notes and files (PDFs, documents…) with search and a tag filter. */
class NotesPage(act: VaultBase, intent: Intent, private val embedded: Boolean = false) : Page(act, intent) {
    companion object {
        const val EXTRA_TAG = "tag"
        private const val REQ_IMPORT = 50
        private const val REQ_EXPORT = 51
    }

    private sealed class Row {
        abstract val modified: Long
        data class Note(val note: NoteFile, val text: String, val tags: List<String>) : Row() {
            override val modified get() = note.file.lastModified()
        }
        data class Doc(val doc: DocFile) : Row() {
            override val modified get() = doc.file.lastModified()
        }
    }

    private var tag: String? = null
    private var query = ""
    private var all: List<Row> = emptyList()
    private var shown: List<Row> = emptyList()
    private var pendingExport: DocFile? = null
    private lateinit var tagBar: LinearLayout
    private lateinit var tagScroll: HorizontalScrollView
    private lateinit var emptyFirst: View
    private lateinit var emptySearch: View
    private var loaded = false
    private val adapter = Adapter()

    override fun create() {
        tag = intent.getStringExtra(EXTRA_TAG)

        val bar = TopBar(this, "Story", if (embedded) null else ({ finish() }))
        if (embedded) bar.action(R.drawable.ic_lock, "Lock") { VaultBase.lockAll() }
        val search = EditText(this).noLearning().apply {
            hint = "Search notes and files"
            setHintTextColor(C.TEXT2)
            setTextColor(C.TEXT)
            typeface = F.body(context)
            textSize = 15f
            isSingleLine = true
            background = card(C.SURFACE, 14)
            setPadding(dp(16), dp(11), dp(16), dp(11))
            addTextChangedListener(object : TextWatcher {
                override fun beforeTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
                override fun onTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
                override fun afterTextChanged(s: Editable?) { query = s.toString().trim(); filter() }
            })
        }
        tagBar = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; setPadding(dp(16), 0, dp(16), 0) }
        tagScroll = HorizontalScrollView(this).apply { isHorizontalScrollBarEnabled = false; addView(tagBar); visibility = View.GONE }

        val list = RecyclerView(this).apply {
            layoutManager = LinearLayoutManager(context)
            adapter = this@NotesPage.adapter
            setPadding(dp(14), dp(4), dp(14), dp(96))
            clipToPadding = false
        }
        emptyFirst = emptyState(R.drawable.ic_notes, "No notes yet",
            "Tap + to write a note or import files. PDFs, documents and text files live here too. " +
                "Link notes with [[Note name]], tag them with #tags, and attach vault photos, videos or files.")
        emptySearch = emptyState(R.drawable.ic_notes, "Nothing matches", "Try another word or tag.")
        emptyFirst.visibility = View.GONE
        emptySearch.visibility = View.GONE

        val fab = ImageView(this).apply {
            setImageResource(R.drawable.ic_add)
            imageTintList = ColorStateList.valueOf(C.ON_ACCENT)
            val p = dp(16); setPadding(p, p, p, p)
            ripple(dp(30).toFloat(), C.ACCENT)
            elevation = dp(6).toFloat()
            contentDescription = "New note or import"
            setOnClickListener {
                options("Add to Notes", listOf(
                    "New note" to { newNote() },
                    "Import files" to { startImport() },
                ))
            }
        }
        val frame = FrameLayout(this)
        frame.addView(list, FrameLayout.LayoutParams(-1, -1))
        frame.addView(emptyFirst, FrameLayout.LayoutParams(-1, -1))
        frame.addView(emptySearch, FrameLayout.LayoutParams(-1, -1))
        frame.addView(fab, FrameLayout.LayoutParams(dp(60), dp(60), Gravity.END or Gravity.BOTTOM).apply { setMargins(0, 0, dp(20), dp(24)) })

        val col = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        col.addView(bar)
        col.addView(search, LinearLayout.LayoutParams(-1, -2).apply { setMargins(dp(16), 0, dp(16), dp(10)) })
        col.addView(tagScroll, LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = dp(6) })
        col.addView(frame, LinearLayout.LayoutParams(-1, 0, 1f))
        view = col
    }

    override fun onResume() {
        if (isFinishing) return
        reload()
    }

    /** Decrypting every note can take a moment, so the list fills in from a background thread. */
    private fun reload() {
        Thread {
            val notes = Store.listNotes(this).map { val t = it.read(); Row.Note(it, t, Markdown.tags(t)) }
            val docs = Store.listDocs(this).map { Row.Doc(it) }
            val rows = (notes + docs).sortedByDescending { it.modified }
            runOnUiThread {
                if (isFinishing || isDestroyed) return@runOnUiThread
                all = rows
                loaded = true
                buildTags()
                filter()
            }
        }.start()
    }

    private fun buildTags() {
        tagBar.removeAllViews()
        val tags = all.filterIsInstance<Row.Note>().flatMap { it.tags }.distinct().sorted()
        if (tag != null && tag !in tags) tag = null
        tagScroll.visibility = if (tags.isEmpty()) View.GONE else View.VISIBLE
        for (t in tags) {
            val on = t == tag
            val chip = text("#$t", 13f, if (on) C.ON_ACCENT else C.ACCENT, W.BOLD, center = true).apply {
                setPadding(dp(12), dp(7), dp(12), dp(7))
                ripple(dp(16).toFloat(), if (on) C.ACCENT else C.ACCENT_SOFT)
                setOnClickListener { tag = if (on) null else t; buildTags(); filter() }
            }
            tagBar.addView(chip, LinearLayout.LayoutParams(-2, -2).apply { rightMargin = dp(8) })
        }
    }

    private fun filter() {
        val q = query.lowercase(Locale.ROOT)
        shown = all.filter { r ->
            when (r) {
                is Row.Note -> (tag == null || tag in r.tags) &&
                    (q.isEmpty() || r.note.title.lowercase(Locale.ROOT).contains(q) || r.text.lowercase(Locale.ROOT).contains(q))
                is Row.Doc -> tag == null && (q.isEmpty() || r.doc.name.lowercase(Locale.ROOT).contains(q))
            }
        }
        adapter.notifyDataSetChanged()
        emptyFirst.visibility = if (loaded && all.isEmpty()) View.VISIBLE else View.GONE
        emptySearch.visibility = if (loaded && all.isNotEmpty() && shown.isEmpty()) View.VISIBLE else View.GONE
    }

    private fun newNote() {
        val note = Store.createNote(this, "Untitled")
        startActivity(Intent(this, NoteActivity::class.java)
            .putExtra(NoteActivity.EXTRA_TITLE, note.title)
            .putExtra(NoteActivity.EXTRA_EDIT, true)
            .putExtra(NoteActivity.EXTRA_NEW, true))
    }

    // ---------- import ----------

    private fun startImport() {
        val i = Intent(Intent.ACTION_OPEN_DOCUMENT).apply {
            addCategory(Intent.CATEGORY_OPENABLE)
            type = "*/*"
            putExtra(Intent.EXTRA_ALLOW_MULTIPLE, true)
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION)
        }
        launchExternal(i, REQ_IMPORT)
    }

    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        if (resultCode != android.app.Activity.RESULT_OK || data == null) return
        when (requestCode) {
            REQ_IMPORT -> {
                val uris = mutableListOf<Uri>()
                data.clipData?.let { c -> for (i in 0 until c.itemCount) uris.add(c.getItemAt(i).uri) }
                if (uris.isEmpty()) data.data?.let { uris.add(it) }
                if (uris.isNotEmpty()) runImport(uris)
            }
            REQ_EXPORT -> {
                val tree = data.data ?: return
                val doc = pendingExport ?: return
                busy("Exporting…") { done ->
                    val n = Store.exportFiles(applicationContext, listOf(doc.file), tree, prefix = "")
                    runOnUiThread { done(); toast(if (n == 1) "Exported" else "Couldn't export that file") }
                }
            }
        }
    }

    private fun runImport(uris: List<Uri>) {
        val space = Session.cur()
        busy("Moving ${uris.size} into BleedSeed…") { done ->
            val results = uris.map { uri ->
                uri to runCatching {
                    contentResolver.openInputStream(uri)!!.use {
                        Store.saveIncoming(applicationContext, Store.displayName(applicationContext, uri), contentResolver.getType(uri), it, space)
                    }
                }.getOrNull()
            }
            val ok = results.filter { it.second != null }
            val deletable = ok.map { it.first }.filter { Store.canDeleteOriginal(applicationContext, it) }
            runOnUiThread {
                done()
                reload()
                val failed = uris.size - ok.size
                if (failed > 0) toast("$failed couldn't be imported")
                val media = ok.count { it.second is Saved.Media }
                if (media > 0) toast("$media photo or video went to its gallery")
                if (deletable.isNotEmpty()) choose(
                    "Remove from your phone?",
                    "${ok.size} copied into BleedSeed. Delete the originals so they're no longer on your phone?",
                    "Delete originals", "Keep originals",
                    onYes = {
                        busy("Removing originals…") { d ->
                            val n = deletable.count { Store.deleteOriginal(applicationContext, it) }
                            runOnUiThread { d(); if (n < deletable.size) toast("${deletable.size - n} couldn't be removed") }
                        }
                    },
                )
            }
        }
    }

    // ---------- row actions ----------

    private fun noteMenu(row: Row.Note) {
        options(row.note.title, listOf(
            "Rename" to {
                prompt("Rename note", row.note.title) { name ->
                    if (Store.renameNote(this, row.note, name) == null) toast("A note with that name already exists")
                    reload()
                }
            },
            "Delete" to {
                confirm("Delete note?", "\"${row.note.title}\" will be permanently deleted.", "Delete") {
                    row.note.file.delete(); reload()
                }
            },
        ), dangerIndex = 1)
    }

    private fun docMenu(doc: DocFile) {
        options(doc.name, listOf(
            "Open" to { openDoc(act, doc) },
            "Open in another app" to { openDocExternally(act, doc) },
            "Share" to { shareDoc(act, doc) },
            "Export" to { pendingExport = doc; launchExternal(Intent(Intent.ACTION_OPEN_DOCUMENT_TREE), REQ_EXPORT) },
            "Rename" to {
                prompt("Rename file", doc.file.nameWithoutExtension) { raw ->
                    if (Store.renameDoc(this, doc, raw) == null) toast("That name is taken") else reload()
                }
            },
            "Delete" to {
                confirm("Delete file?", "\"${doc.name}\" will be permanently deleted.", "Delete") {
                    doc.file.delete(); reload()
                }
            },
        ), dangerIndex = 5)
    }

    // ---------- list ----------

    private class Holder(val v: LinearLayout, val badge: TextView, val title: TextView, val snip: TextView, val meta: TextView, val thumb: ImageView) :
        RecyclerView.ViewHolder(v)

    private inner class Adapter : RecyclerView.Adapter<Holder>() {
        override fun getItemCount() = shown.size

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): Holder {
            val ctx = parent.context
            val badge = ctx.text("", 11f, C.ACCENT, W.MONO, center = true).apply {
                background = rounded(C.ACCENT_SOFT, dp(12).toFloat())
                maxLines = 1
            }
            val title = ctx.text("", 16f, weight = W.BOLD).apply { maxLines = 1; ellipsize = TextUtils.TruncateAt.END }
            val snip = ctx.text("", 14f, C.TEXT2).apply { maxLines = 2; ellipsize = TextUtils.TruncateAt.END; setPadding(0, dp(4), 0, 0) }
            val meta = ctx.text("", 11f, C.TEXT2, W.MONO).apply { setPadding(0, dp(8), 0, 0); maxLines = 1; ellipsize = TextUtils.TruncateAt.END }
            val thumb = ImageView(ctx).apply {
                scaleType = ImageView.ScaleType.CENTER_CROP
                background = rounded(C.SURFACE2, dp(12).toFloat())
                clipToOutline = true
            }
            val v = LinearLayout(ctx).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding(dp(16), dp(14), dp(14), dp(14))
                ripple(dp(18).toFloat(), C.SURFACE)
                layoutParams = RecyclerView.LayoutParams(-1, -2).apply { bottomMargin = dp(8) }
            }
            v.addView(badge, LinearLayout.LayoutParams(dp(48), dp(48)).apply { rightMargin = dp(14) })
            val texts = LinearLayout(ctx).apply { orientation = LinearLayout.VERTICAL }
            texts.addView(title); texts.addView(snip); texts.addView(meta)
            v.addView(texts, LinearLayout.LayoutParams(0, -2, 1f))
            v.addView(thumb, LinearLayout.LayoutParams(dp(56), dp(56)).apply { leftMargin = dp(12) })
            return Holder(v, badge, title, snip, meta, thumb)
        }

        override fun onBindViewHolder(h: Holder, position: Int) {
            when (val r = shown[position]) {
                is Row.Note -> {
                    h.badge.visibility = View.GONE
                    h.title.text = r.note.title
                    val s = Markdown.snippet(r.text)
                    h.snip.text = s
                    h.snip.visibility = if (s.isEmpty()) View.GONE else View.VISIBLE
                    val whenText = DateUtils.getRelativeTimeSpanString(r.note.file.lastModified())
                    h.meta.text = (listOf(whenText.toString()) + r.tags.map { "#$it" }).joinToString("  ·  ")
                    val first = Markdown.embeds(h.v.context, r.text).firstOrNull()
                    h.thumb.visibility = if (first == null) View.GONE else View.VISIBLE
                    if (first != null) Thumbs.load(h.thumb, first)
                    h.v.setOnClickListener {
                        startActivity(Intent(this@NotesPage, NoteActivity::class.java).putExtra(NoteActivity.EXTRA_TITLE, r.note.title))
                    }
                    h.v.setOnLongClickListener { noteMenu(r); true }
                }
                is Row.Doc -> {
                    h.badge.visibility = View.VISIBLE
                    h.badge.text = r.doc.ext.uppercase(Locale.ROOT).take(4).ifEmpty { "FILE" }
                    h.title.text = r.doc.name
                    h.snip.visibility = View.GONE
                    h.thumb.visibility = View.GONE
                    val whenText = DateUtils.getRelativeTimeSpanString(r.doc.file.lastModified())
                    h.meta.text = "$whenText  ·  ${fileSize(Crypto.plaintextSize(r.doc.file))}"
                    h.v.setOnClickListener { openDoc(act, r.doc) }
                    h.v.setOnLongClickListener { docMenu(r.doc); true }
                }
            }
        }
    }
}

/** Notes on their own screen (e.g. opened on a #tag from a note). */
class NotesActivity : PageActivity() {
    override fun makePage() = NotesPage(this, intent)
    companion object { const val EXTRA_TAG = NotesPage.EXTRA_TAG }
}
