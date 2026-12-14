package com.sloplvi.vault

import android.content.Intent
import android.content.res.ColorStateList
import android.net.Uri
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.text.Editable
import android.text.InputType
import android.text.TextWatcher
import android.view.Gravity
import android.view.View
import android.view.inputmethod.InputMethodManager
import android.widget.EditText
import android.widget.HorizontalScrollView
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView

/**
 * One note: reading view, or a plain markdown editor.
 * The editor has a single Attach button; everything else is typed as markdown,
 * styled live, with lists that continue on Enter and [[link]] suggestions.
 */
class NoteActivity : VaultBase(), MdActions {
    companion object {
        const val EXTRA_TITLE = "title"
        const val EXTRA_EDIT = "edit"
        const val EXTRA_NEW = "new"
        private const val REQ_PICK = 21
    }

    private lateinit var note: NoteFile
    private var isNew = false
    private var editing = false
    private lateinit var bar: TopBar
    private lateinit var toggle: ImageView
    private lateinit var readScroll: ScrollView
    private lateinit var readCol: LinearLayout
    private lateinit var editPane: LinearLayout
    private lateinit var titleEdit: EditText
    private lateinit var bodyEdit: EditText
    private lateinit var suggest: LinearLayout
    private lateinit var suggestScroll: HorizontalScrollView
    private val main = Handler(Looper.getMainLooper())
    private val autosave = Runnable { saveBody() }
    /** Saves run here, one at a time and in order, so encrypting and syncing to storage never stalls typing. */
    private val io = java.util.concurrent.Executors.newSingleThreadExecutor()
    /** Waits for queued saves to reach storage. Before anything that reads the file back, renames or leaves. */
    private fun flush() { runCatching { io.submit {}.get() } }
    private val restyle = Runnable { Markdown.styleLive(this, bodyEdit.text) }
    private var selfEdit = false
    private var titles: List<String> = emptyList()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (isFinishing) return
        val wanted = intent.getStringExtra(EXTRA_TITLE) ?: run { finish(); return }
        note = Store.findNote(this, wanted) ?: Store.createNote(this, wanted)
        isNew = intent.getBooleanExtra(EXTRA_NEW, false)

        bar = TopBar(this, "", { @Suppress("DEPRECATION") onBackPressed() })
        toggle = bar.action(R.drawable.ic_edit, "Edit") { setEditing(!editing) }
        bar.action(R.drawable.ic_delete, "Delete") {
            confirm("Delete note?", "\"${note.title}\" will be permanently deleted.", "Delete") {
                main.removeCallbacks(autosave)
                note.file.delete()
                isNew = false
                finish()
            }
        }
        bar.titleView.setOnClickListener { if (!editing) renameDialog() }

        readCol = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), dp(4), dp(20), dp(48))
        }
        readScroll = ScrollView(this).apply { addView(readCol); isVerticalScrollBarEnabled = false }

        titleEdit = EditText(this).noLearning().apply {
            textSize = 26f
            setTextColor(C.TEXT)
            setHintTextColor(C.TEXT2)
            typeface = F.display(context)
            letterSpacing = -0.02f
            hint = "Title"
            background = null
            isSingleLine = true
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_CAP_SENTENCES
            setPadding(dp(20), dp(4), dp(20), dp(8))
        }
        bodyEdit = EditText(this).noLearning().apply {
            textSize = 16f
            setTextColor(C.TEXT)
            setHintTextColor(C.TEXT2)
            typeface = F.body(context)
            hint = "Start writing…\n\n# Heading   **bold**   *italic*\n- [ ] task   [[Another note]]   #tag"
            background = null
            gravity = Gravity.TOP or Gravity.START
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_MULTI_LINE or InputType.TYPE_TEXT_FLAG_CAP_SENTENCES
            isSingleLine = false
            setHorizontallyScrolling(false)
            setLineSpacing(0f, 1.3f)
            setPadding(dp(20), dp(4), dp(20), dp(40))
            addTextChangedListener(Smart())
        }

        val editScroll = ScrollView(this).apply {
            isFillViewport = true
            isVerticalScrollBarEnabled = false
            addView(LinearLayout(context).apply {
                orientation = LinearLayout.VERTICAL
                addView(titleEdit)
                addView(bodyEdit, LinearLayout.LayoutParams(-1, -1))
            })
        }
        editPane = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            addView(editScroll, LinearLayout.LayoutParams(-1, 0, 1f))
            addView(toolbar())
        }

        val col = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        col.addView(bar)
        col.addView(readScroll, LinearLayout.LayoutParams(-1, 0, 1f))
        col.addView(editPane, LinearLayout.LayoutParams(-1, 0, 1f))
        setScreen(col)

        val start = body()
        if (unreadable) toast("This note couldn't be decrypted, so it's read-only to keep it safe")
        setEditing(!unreadable && (intent.getBooleanExtra(EXTRA_EDIT, false) || start.isBlank()))
        if (isNew) {
            titleEdit.requestFocus()
            titleEdit.selectAll()
            showKeyboard(titleEdit)
        }
    }

    /** The only button in the editor: Attach. Shows [[link]] suggestions beside it while typing a link. */
    private fun toolbar(): View {
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(12), dp(8), dp(12), dp(8))
            background = rounded(C.SURFACE, 0f)
        }
        val attach = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
            setPadding(dp(14), 0, dp(16), 0)
            minimumHeight = dp(40)
            ripple(dp(20).toFloat(), C.SURFACE2, line = true)
            setOnClickListener { attachMenu() }
            addView(ImageView(context).apply {
                setImageResource(R.drawable.ic_attach)
                imageTintList = ColorStateList.valueOf(C.ACCENT)
            }, LinearLayout.LayoutParams(dp(18), dp(18)))
            addView(text("Attach", 14f, weight = W.BOLD), LinearLayout.LayoutParams(-2, -2).apply { leftMargin = dp(8) })
        }
        row.addView(attach)
        suggest = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL }
        suggestScroll = HorizontalScrollView(this).apply {
            isHorizontalScrollBarEnabled = false
            visibility = View.GONE
            addView(suggest)
        }
        row.addView(suggestScroll, LinearLayout.LayoutParams(0, -2, 1f).apply { leftMargin = dp(10) })
        return row
    }

    private fun attachMenu() = options("Attach", listOf(
        "Photo from BleedSeed" to { pickMedia(MediaType.PHOTO) },
        "Video from BleedSeed" to { pickMedia(MediaType.VIDEO) },
        "File from Notes" to { pickDoc() },
    ))

    /** Inserts a [[file/…]] link to one of the files kept in Notes. */
    private fun pickDoc() {
        val docs = Store.listDocs(this)
        if (docs.isEmpty()) { toast("No files in Notes yet. Import some from the Notes list."); return }
        options("Attach a file", docs.take(40).map { d -> d.name to { insertAtCursor("[[file/${d.name}]]") } })
    }

    private fun insertAtCursor(s: String) {
        if (!editing) setEditing(true)
        val pos = bodyEdit.selectionStart.coerceAtLeast(0)
        bodyEdit.text.insert(pos, s)
        saveBody()
    }

    override fun onResume() {
        super.onResume()
        if (!note.file.exists()) {
            note = Store.findNote(this, note.title) ?: run { finish(); return }
        }
        if (!editing) renderRead()
    }

    override fun onPause() {
        super.onPause()
        main.removeCallbacks(restyle)
        if (editing) { main.removeCallbacks(autosave); saveBody(); applyTitle() }
        flush()
    }

    override fun onDestroy() { main.removeCallbacks(restyle); main.removeCallbacks(autosave); flush(); io.shutdown(); super.onDestroy() }

    @Deprecated("Deprecated in Java")
    override fun onBackPressed() {
        if (editing) { saveBody(); applyTitle() }
        flush()
        if (isNew && !unreadable && note.file.exists() && body().isBlank() && !unreadable && note.title.startsWith("Untitled")) note.file.delete()
        @Suppress("DEPRECATION") super.onBackPressed()
    }

    /** The note's text; marks the note unreadable (and returns "") if it can't be decrypted. */
    private var unreadable = false
    private var lastSaved: String? = null          // what's on disk, so autosave needn't decrypt the note every time
    private fun body(): String = try { note.readStrict().also { lastSaved = it } } catch (t: Throwable) { unreadable = true; "" }

    private fun setEditing(on: Boolean) {
        if (on && unreadable) { toast("This note couldn't be decrypted, so it can't be edited"); return }
        if (editing && !on) { saveBody(); applyTitle(); flush() }
        editing = on
        readScroll.visibility = if (on) View.GONE else View.VISIBLE
        editPane.visibility = if (on) View.VISIBLE else View.GONE
        toggle.setImageResource(if (on) R.drawable.ic_eye else R.drawable.ic_edit)
        toggle.contentDescription = if (on) "Reading view" else "Edit"
        if (on) {
            titles = Store.listNotes(this).map { it.title }
            titleEdit.setText(note.title)
            selfEdit = true
            bodyEdit.setText(body())
            selfEdit = false
            Markdown.styleLive(this, bodyEdit.text)
            bar.titleView.text = ""
            if (!isNew) {
                bodyEdit.requestFocus()
                bodyEdit.setSelection(bodyEdit.text.length)
            }
        } else {
            hideKeyboard()
            renderRead()
        }
    }

    private fun saveBody() {
        if (!editing) return
        val t = bodyEdit.text.toString()
        val saved = lastSaved ?: body()
        if (unreadable) return                           // never overwrite a note we couldn't read
        if (t == saved) return
        lastSaved = t
        val target = note
        io.execute {
            runCatching { target.write(t) }.onFailure {
                runOnUiThread { lastSaved = null; toast("Couldn't save the note. Keep this screen open and try again.") }
            }
        }
    }

    private fun applyTitle() {
        val wanted = titleEdit.text.toString()
        val safe = Store.safeTitle(wanted)
        if (safe.isEmpty() || safe == note.title) return
        flush()                                    // a queued save must land before the file is renamed
        val renamed = Store.renameNote(this, note, wanted)
        if (renamed != null) { note = renamed; isNew = false }
        else toast("A note called \"$safe\" already exists")
    }

    private fun renameDialog() = prompt("Rename note", note.title) { name ->
        flush()
        val renamed = Store.renameNote(this, note, name)
        if (renamed == null) toast("A note with that name already exists") else { note = renamed; renderRead() }
    }

    private fun renderRead() {
        bar.titleView.text = ""
        readCol.removeAllViews()
        readCol.addView(text(note.title, 28f, weight = W.DISPLAY).apply {
            setPadding(0, dp(4), 0, dp(12))
            setOnClickListener { renameDialog() }
        })
        val body = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        val src = this.body()
        if (unreadable) {
            body.addView(text("This note couldn't be decrypted, so it's read-only to keep it safe.", 15f, C.ACCENT, center = true).apply { setPadding(0, dp(48), 0, 0) },
                LinearLayout.LayoutParams(-1, -2))
            readCol.addView(body)
            return
        }
        if (src.isBlank()) {
            body.addView(text("Empty note. Tap ✎ to write.", 15f, C.TEXT2, center = true).apply { setPadding(0, dp(48), 0, 0) },
                LinearLayout.LayoutParams(-1, -2))
        } else Markdown.render(this, src, body, this)
        readCol.addView(body)

        // Other notes that link here: found in the background (it decrypts every note), added when ready.
        val title = note.title
        val gen = ++renderGen
        Thread {
            val links = runCatching { Store.backlinks(this, title) }.getOrDefault(emptyList())
            runOnUiThread { if (gen == renderGen && !isFinishing && !isDestroyed && !editing) showBacklinks(title, links) }
        }.start()
    }

    private var renderGen = 0

    private fun showBacklinks(title: String, links: List<Pair<NoteFile, String>>) {
        if (links.isEmpty()) return
        readCol.addView(View(this).apply { setBackgroundColor(C.LINE) },
            LinearLayout.LayoutParams(-1, dp(1)).apply { topMargin = dp(28); bottomMargin = dp(14) })
        readCol.addView(monoLabel("${links.size} linked mention${if (links.size == 1) "" else "s"}").apply { setPadding(0, 0, 0, dp(10)) })
        for ((n, line) in links) {
            val card = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(dp(14), dp(12), dp(14), dp(12))
                ripple(dp(14).toFloat(), C.SURFACE)
                setOnClickListener { openNote(n.title) }
                addView(text(n.title, 15f, C.ACCENT, W.BOLD))
                if (line.isNotBlank()) addView(text(Markdown.snippet(line, 160), 13.5f, C.TEXT2).apply { setPadding(0, dp(4), 0, 0) })
            }
            readCol.addView(card, LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = dp(8) })
        }
    }

    // ---------- MdActions ----------

    override fun openNote(title: String) {
        if (editing) saveBody()
        flush()
        val existing = Store.findNote(this, title)
        val target = existing ?: Store.createNote(this, title)
        startActivity(Intent(this, NoteActivity::class.java).putExtra(EXTRA_TITLE, target.title).putExtra(EXTRA_EDIT, existing == null))
    }

    override fun openTag(tag: String) = startActivity(Intent(this, NotesActivity::class.java).putExtra(NotesActivity.EXTRA_TAG, tag))

    override fun openUrl(url: String) {
        val u = url.trim()
        val uri = Uri.parse(if (u.contains("://") || u.startsWith("mailto:", true) || u.startsWith("tel:", true)) u else "https://$u")
        // only ordinary links: no intent://, file://, content:// or app-specific schemes from a note
        if (uri.scheme?.lowercase() !in setOf("http", "https", "mailto", "tel")) { toast("That kind of link can't be opened from a note"); return }
        confirm("Open link?", "This leaves BleedSeed and opens:\n$uri", "Open") {
            launchExternal(Intent(Intent.ACTION_VIEW, uri))
        }
    }

    override fun openMedia(item: MediaItem) = openViewer(this, item)

    override fun openDoc(doc: DocFile) = com.sloplvi.vault.openDoc(this, doc)

    override fun toggleTask(line: Int, done: Boolean) {
        flush()
        val cur = body()
        if (unreadable) return
        val lines = cur.lines().toMutableList()
        if (line !in lines.indices) return
        lines[line] = Regex("\\[( |x|X)\\]").replaceFirst(lines[line], if (done) "[x]" else "[ ]")
        note.write(lines.joinToString("\n"))
        renderRead()
    }

    // ---------- attachments ----------

    @Suppress("DEPRECATION")
    private fun pickMedia(type: MediaType) {
        saveBody()
        startActivityForResult(
            Intent(this, AlbumsActivity::class.java).putExtra(GalleryActivity.EXTRA_TYPE, type.name).putExtra(GalleryActivity.EXTRA_PICK, true),
            REQ_PICK,
        )
    }

    @Deprecated("Deprecated in Java")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        @Suppress("DEPRECATION") super.onActivityResult(requestCode, resultCode, data)
        if (requestCode != REQ_PICK || resultCode != RESULT_OK || data == null) return
        val names = data.getStringArrayListExtra(GalleryActivity.RESULT_NAMES) ?: return
        val kind = if (MediaType.of(data.getStringExtra(GalleryActivity.EXTRA_TYPE)) == MediaType.VIDEO) "video" else "photo"
        if (!editing) setEditing(true)
        val pos = bodyEdit.selectionStart.coerceAtLeast(0)
        val before = bodyEdit.text.subSequence(0, pos).toString()
        val lead = if (before.isEmpty() || before.endsWith("\n")) "" else "\n"
        bodyEdit.text.insert(pos, lead + names.joinToString("\n") { "![[$kind/$it]]" } + "\n")
        saveBody()
    }

    // ---------- markdown magic while typing ----------

    private inner class Smart : TextWatcher {
        private var enterAt = -1
        private var bracketAt = -1

        override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}

        override fun onTextChanged(s: CharSequence, start: Int, before: Int, count: Int) {
            if (selfEdit) return
            enterAt = if (count == 1 && before == 0 && s[start] == '\n') start else -1
            bracketAt = if (count == 1 && before == 0 && s[start] == '[' && start > 0 && s[start - 1] == '[') start else -1
        }

        override fun afterTextChanged(e: Editable) {
            if (selfEdit) return
            selfEdit = true
            try {
                if (enterAt >= 0) continueList(e, enterAt)
                if (bracketAt >= 0) {
                    // [[ → [[|]]
                    val after = bracketAt + 1
                    if (!e.subSequence(after, minOf(e.length, after + 2)).startsWith("]]")) {
                        e.insert(after, "]]")
                        bodyEdit.setSelection(after)
                    }
                }
            } finally {
                selfEdit = false
                enterAt = -1; bracketAt = -1
            }
            main.removeCallbacks(restyle); main.postDelayed(restyle, 120)
            main.removeCallbacks(autosave); main.postDelayed(autosave, 1200)
            updateSuggestions()
        }

        /** Enter on a list item starts the next one; Enter on an empty item ends the list. */
        private fun continueList(e: Editable, nl: Int) {
            val lineStart = e.lastIndexOf('\n', nl - 1) + 1
            val prev = e.subSequence(lineStart, nl).toString()
            val task = Markdown.TASK.find(prev)
            val bullet = Markdown.BULLET.find(prev)
            val num = Markdown.NUMBERED.find(prev)
            val quote = prev.trimStart().startsWith(">")
            // null = an empty item (end the list), "" = not a list line, else the next marker
            val next: String? = when {
                task != null -> if (task.groupValues[3].isBlank()) null else task.groupValues[1] + "- [ ] "
                bullet != null -> if (bullet.groupValues[2].isBlank()) null else bullet.groupValues[1] + prev.trimStart()[0] + " "
                num != null -> if (num.groupValues[3].isBlank()) null else num.groupValues[1] + (num.groupValues[2].toInt() + 1) + ". "
                quote -> if (prev.trimStart().removePrefix(">").isBlank()) null else "> "
                else -> ""
            }
            if (next == null) {
                // remove the empty marker and the new line: the list ends here
                e.replace(lineStart, nl + 1, "")
                bodyEdit.setSelection(lineStart)
            } else if (next.isNotEmpty()) {
                e.insert(nl + 1, next)
                bodyEdit.setSelection(nl + 1 + next.length)
            }
        }
    }

    private fun prevChar(e: CharSequence, i: Int) = if (i > 0) e[i - 1] else ' '

    /** While the cursor is inside [[...]], offer matching note titles next to Attach. */
    private fun updateSuggestions() {
        val e = bodyEdit.text
        val cur = bodyEdit.selectionStart
        val open = e.lastIndexOf("[[", (cur - 1).coerceAtLeast(0))
        val lineStart = e.lastIndexOf('\n', (cur - 1).coerceAtLeast(0))
        val inside = open in (lineStart + 1)..cur && prevChar(e, open) != '!' &&
            !e.subSequence(open + 2, cur).contains("]]")
        suggest.removeAllViews()
        if (!inside) { suggestScroll.visibility = View.GONE; return }
        val q = e.subSequence(open + 2, cur).toString().substringBefore('|').trim()
        val matches = titles.filter { it != note.title && it.contains(q, ignoreCase = true) }.take(8)
        val chips = if (matches.isEmpty() && q.isNotEmpty()) listOf("+ $q") else matches
        for (t in chips) {
            val chip = text(t, 13f, C.ACCENT, W.BOLD, center = true).apply {
                setPadding(dp(12), dp(8), dp(12), dp(8))
                ripple(dp(16).toFloat(), C.ACCENT_SOFT)
                setOnClickListener { completeLink(open, cur, t.removePrefix("+ ")) }
            }
            suggest.addView(chip, LinearLayout.LayoutParams(-2, -2).apply { rightMargin = dp(6) })
        }
        suggestScroll.visibility = if (chips.isEmpty()) View.GONE else View.VISIBLE
    }

    private fun completeLink(open: Int, cur: Int, title: String) {
        val e = bodyEdit.text
        val close = e.indexOf("]]", cur).takeIf { it >= 0 && !e.subSequence(cur, it).contains('\n') }
        val end = close ?: cur
        selfEdit = true
        e.replace(open + 2, end, title)
        selfEdit = false
        val after = open + 2 + title.length
        if (close == null) e.insert(after, "]]")
        bodyEdit.setSelection(after + 2)
        Markdown.styleLive(this, e)
        suggestScroll.visibility = View.GONE
    }

    private fun showKeyboard(v: View) = v.post {
        (getSystemService(INPUT_METHOD_SERVICE) as InputMethodManager).showSoftInput(v, InputMethodManager.SHOW_IMPLICIT)
    }

    private fun hideKeyboard() =
        (getSystemService(INPUT_METHOD_SERVICE) as InputMethodManager).hideSoftInputFromWindow(window.decorView.windowToken, 0)

}
