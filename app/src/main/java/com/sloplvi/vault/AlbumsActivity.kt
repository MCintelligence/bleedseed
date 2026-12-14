package com.sloplvi.vault

import android.content.Context
import android.content.Intent
import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.Outline
import android.graphics.drawable.GradientDrawable
import android.text.Editable
import android.text.TextWatcher
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.ViewOutlineProvider
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import androidx.recyclerview.widget.GridLayoutManager
import androidx.recyclerview.widget.RecyclerView
import java.util.concurrent.Executors

/**
 * The gallery's main screen, Fossify-style: albums as cover tiles (or a list), with sort, filter,
 * search, pinning, custom covers and a "show all media" mode. Everything loads off the main thread
 * and the last result is kept in memory, so coming back is instant.
 */
class AlbumsPage(act: VaultBase, intent: Intent, private val embedded: Boolean = false) : Page(act, intent) {
    companion object {
        private const val REQ_OPEN = 30
        private const val REQ_IMPORT = 31
        private const val REQ_FOLDER = 33
        private val worker = Executors.newSingleThreadExecutor()
        /** Last albums shown, per vault + filter, so the screen paints immediately next time. */
        private val memo = HashMap<String, List<Lib.Album>>()
        fun forget() = synchronized(memo) { memo.clear() }
    }

    private lateinit var space: Space
    private lateinit var prefs: Lib.Prefs
    private lateinit var kinds: Set<Kind>
    private var pickMode = false
    private lateinit var bar: TopBar
    private lateinit var grid: RecyclerView
    private lateinit var layout: GridLayoutManager
    private lateinit var empty: View
    private lateinit var fab: View
    private lateinit var search: EditText
    private var all: List<Lib.Album> = emptyList()
    private var shown: List<Lib.Album> = emptyList()
    private val selected = LinkedHashSet<String>()
    private val adapter = Adapter()
    private lateinit var drag: DragSelect
    private var loadToken = 0

    override fun create() {
        space = Session.cur()
        prefs = Lib.prefs(this, space)
        kinds = kindsFrom(intent)
        pickMode = intent.getBooleanExtra(GalleryActivity.EXTRA_PICK, false)

        bar = TopBar(this, title(), if (embedded) null else ({ @Suppress("DEPRECATION") act.onBackPressed() }))
        search = EditText(this).noLearning().apply {
            hint = "Search albums"
            setHintTextColor(C.TEXT2); setTextColor(C.TEXT)
            typeface = F.body(context); textSize = 15f
            isSingleLine = true
            background = card(C.SURFACE, 22)
            setPadding(dp(18), dp(10), dp(18), dp(10))
            visibility = View.GONE
            addTextChangedListener(object : TextWatcher {
                override fun beforeTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
                override fun onTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
                override fun afterTextChanged(s: Editable?) = applySearch()
            })
        }
        layout = GridLayoutManager(this, cols())
        grid = RecyclerView(this).apply {
            layoutManager = layout
            adapter = this@AlbumsPage.adapter
            setPadding(dp(8), dp(4), dp(8), dp(96))
            clipToPadding = false
            itemAnimator = null
            setHasFixedSize(true)
            setItemViewCacheSize(24)
        }
        grid.pinchColumns({ layout.spanCount }) { setCols(it) }
        drag = DragSelect(grid, { !pickMode && it in shown.indices }) { set, on ->
            set.forEach { i -> shown.getOrNull(i)?.let { if (on) selected.add(it.ref) else selected.remove(it.ref) } }
            adapter.notifyDataSetChanged(); updateBar()
        }
        grid.addOnItemTouchListener(drag)

        empty = emptyState(R.drawable.ic_folder, "No albums yet", "Tap + to move photos and videos from your phone into BleedSeed.").apply { visibility = View.GONE }
        fab = ImageView(this).apply {
            setImageResource(R.drawable.ic_add)
            imageTintList = ColorStateList.valueOf(C.ON_ACCENT)
            val p = dp(16); setPadding(p, p, p, p)
            ripple(dp(30).toFloat(), C.ACCENT)
            elevation = dp(6).toFloat()
            contentDescription = "Import"
            setOnClickListener { startImport(kinds, REQ_IMPORT) }
            visibility = if (pickMode) View.GONE else View.VISIBLE
        }

        val frame = FrameLayout(this)
        frame.addView(grid, FrameLayout.LayoutParams(-1, -1))
        frame.addView(empty, FrameLayout.LayoutParams(-1, -1))
        frame.addView(fab, FrameLayout.LayoutParams(dp(60), dp(60), Gravity.END or Gravity.BOTTOM).apply { setMargins(0, 0, dp(20), dp(24)) })
        val col = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        col.addView(bar)
        col.addView(search, LinearLayout.LayoutParams(-1, -2).apply { setMargins(dp(14), 0, dp(14), dp(8)) })
        col.addView(frame, LinearLayout.LayoutParams(-1, 0, 1f))
        view = col

        synchronized(memo) { memo[memoKey()] }?.let { all = it; applySearch() }
        updateBar()
    }

    private fun memoKey() = "${space.name}/${kinds.sorted().joinToString()}"
    private fun cols() = if (prefs.albumList) 1 else prefs.albumCols

    private fun title() = if (embedded) "Media" else kindsTitle(kinds)

    override fun onResume() {
        if (isFinishing) return
        reload()
    }

    private fun reload() {
        val token = ++loadToken
        val ctx = applicationContext
        val k = kinds; val s = space; val sort = prefs.albumSort; val asc = prefs.albumAsc
        worker.execute {
            val list = runCatching { Lib.albums(ctx, k, sort, asc, s) }.getOrDefault(emptyList())
            runOnUiThread {
                if (isFinishing || isDestroyed || token != loadToken) return@runOnUiThread
                val shownList = if (pickMode) list.filter { it.ref != Lib.TRASH } else list
                synchronized(memo) { memo[memoKey()] = shownList }
                all = shownList
                applySearch()
            }
        }
    }

    private fun applySearch() {
        val q = search.text.toString().trim()
        shown = if (q.isEmpty()) all else all.filter { it.name.contains(q, ignoreCase = true) }
        selected.retainAll(shown.map { it.ref }.toSet())
        adapter.notifyDataSetChanged()
        empty.visibility = if (shown.isEmpty() && all.isEmpty() && loadToken > 0) View.VISIBLE else View.GONE
        updateBar()
    }

    private fun setCols(n: Int) {
        if (prefs.albumList) return
        val c = n.coerceIn(1, 6)
        if (c == layout.spanCount) return
        prefs.albumCols = c
        layout.spanCount = c
        adapter.notifyItemRangeChanged(0, shown.size)
    }

    // ---------- bar & menus ----------

    private fun updateBar() {
        bar.actions.removeAllViews()
        if (selected.isEmpty()) {
            bar.titleView.text = if (pickMode) "Choose an album" else title()
            if (embedded) bar.action(R.drawable.ic_lock, "Lock") { VaultBase.lockAll() }
            bar.action(R.drawable.ic_search, "Search") { toggleSearch() }
            if (!pickMode) bar.action(R.drawable.ic_more, "More") { mainMenu() }
            fab.visibility = if (pickMode) View.GONE else View.VISIBLE
            return
        }
        fab.visibility = View.GONE
        bar.titleView.text = "${selected.size} selected"
        val sel = selectedAlbums()
        val allPinned = sel.all { it.pinned }
        if (sel.none { it.ref == Lib.TRASH }) bar.action(R.drawable.ic_pin, if (allPinned) "Unpin" else "Pin") { pin(!allPinned) }
        bar.action(R.drawable.ic_delete, "Delete") { deleteAlbums(sel) }
        bar.action(R.drawable.ic_more, "More") { selectionMenu(sel) }
    }

    private fun toggleSearch() {
        if (search.visibility == View.VISIBLE) {
            search.setText(""); search.visibility = View.GONE
            (getSystemService(INPUT_METHOD_SERVICE) as android.view.inputmethod.InputMethodManager).hideSoftInputFromWindow(search.windowToken, 0)
        } else {
            search.visibility = View.VISIBLE; search.requestFocus()
            (getSystemService(INPUT_METHOD_SERVICE) as android.view.inputmethod.InputMethodManager).showSoftInput(search, 0)
        }
    }

    private fun mainMenu() = options(title(), buildList {
        add("Sort by…" to { sortMenu() })
        add("Filter media…" to { filterMenu() })
        add((if (prefs.albumList) "Show as grid" else "Show as list") to {
            prefs.albumList = !prefs.albumList; layout.spanCount = cols(); adapter.notifyDataSetChanged()
        })
        if (!prefs.albumList) add("Column count…" to {
            radioSheet("Column count", (1..6).map { it.toString() }, layout.spanCount - 1) { i, _ -> setCols(i + 1) }
        })
        add("Show all media" to {
            if (!embedded) prefs.showAll = true
            startActivity(Intent(this@AlbumsPage, GalleryActivity::class.java)
                .putExtra(GalleryActivity.EXTRA_REF, Lib.ALL).putExtra(GalleryActivity.EXTRA_KINDS, kinds.map { it.name }.toTypedArray()))
            if (!embedded) finish()
        })
        add("New album" to {
            prompt("New album", hint = "Album name") { raw ->
                val n = Lib.createAlbum(applicationContext, raw, space)
                if (n == null) toast(if (raw.isBlank()) "Give the album a name" else "That album already exists") else { AlbumsActivity.forget(); reload() }
            }
        })
        add("Import a folder…" to { importFolderInfo() })
        add("Open recycle bin" to { openAlbum(Lib.TRASH) })
        if (Kind.IMAGE in kinds) add("Photo editor" to { openEditorTab() })
    })

    private fun importFolderInfo() = confirm(
        "Import a folder",
        "Brings in everything in a folder, including what you exported from an older BleedSeed. " +
            "Photos and videos at the top go to Unsorted; each subfolder becomes an album with its name. " +
            "Notes (.md, .txt) and other files go to Story. Nothing in the folder is changed or deleted.",
        "Choose folder",
    ) { launchExternal(Intent(Intent.ACTION_OPEN_DOCUMENT_TREE), REQ_FOLDER) }

    private fun importFolder(tree: android.net.Uri) {
        val ctx = applicationContext; val s = space
        busy("Importing…") { done ->
            val r = runCatching { Migrate.importFolder(ctx, tree, s) {} }.getOrNull()
            runOnUiThread {
                done()
                if (r == null) { toast("Couldn't read that folder"); return@runOnUiThread }
                val parts = listOfNotNull(
                    "${r.media} photos and videos".takeIf { r.media > 0 },
                    "${r.albums.size} albums".takeIf { r.albums.isNotEmpty() },
                    "${r.notes} notes".takeIf { r.notes > 0 },
                    "${r.files} files".takeIf { r.files > 0 },
                )
                confirm("Import finished",
                    (if (parts.isEmpty()) "Nothing to import was found." else "Imported " + parts.joinToString(", ") + ".") +
                        (if (r.failed > 0) "\n${r.failed} couldn't be imported." else "") +
                        "\n\nThe folder still holds unencrypted copies. Delete it once you've checked everything is here.",
                    "OK") {}
                forget(); reload()
            }
        }
    }

    private fun sortMenu() {
        val opts = listOf(SortBy.NAME, SortBy.MODIFIED, SortBy.SIZE, SortBy.COUNT)
        radioSheet("Sort albums by", opts.map { if (it == SortBy.MODIFIED) "Last changed" else it.label }, opts.indexOf(prefs.albumSort), prefs.albumAsc) { i, asc ->
            prefs.albumSort = opts[i]; prefs.albumAsc = asc; reload()
        }
    }

    private fun filterMenu() {
        val ks = Kind.entries
        checkSheet("Show", ks.map { it.label }, ks.indices.filter { ks[it] in kinds }.toSet()) { on ->
            kinds = on.map { ks[it] }.toSet()
            intent.putExtra(GalleryActivity.EXTRA_KINDS, kinds.map { it.name }.toTypedArray())
            synchronized(memo) { memo[memoKey()] }?.let { all = it; applySearch() }
            updateBar(); reload()
        }
    }

    private fun selectedAlbums() = shown.filter { it.ref in selected }

    private fun selectionMenu(sel: List<Lib.Album>) {
        val single = sel.singleOrNull()
        options("${sel.size} selected", buildList {
            add("Select all" to { selected.addAll(shown.map { it.ref }); adapter.notifyDataSetChanged(); updateBar() })
            if (single != null && !Lib.isVirtual(single.ref)) add("Rename album" to { renameAlbum(single) })
            if (single != null && single.ref != Lib.TRASH) {
                add("Change cover…" to { chooseCover(single) })
                if (prefs.cover(single.ref) != null) add("Use default cover" to { prefs.setCover(single.ref, null); clearSel(); reload() })
            }
            if (sel.none { it.ref == Lib.TRASH || it.ref == Lib.FAV }) add("Move contents to…" to { moveContents(sel) })
            add("Properties" to { albumProperties(sel) })
        })
    }

    private fun clearSel() { selected.clear(); adapter.notifyDataSetChanged(); updateBar() }

    private fun pin(on: Boolean) {
        val refs = selected.toSet()
        prefs.pinned = if (on) prefs.pinned + refs else prefs.pinned - refs
        clearSel(); reload()
    }

    private fun renameAlbum(a: Lib.Album) = prompt("Rename album", a.ref) { raw ->
        val n = Lib.renameAlbum(applicationContext, a.ref, raw, space)
        if (n == null) toast("That name is taken") else { clearSel(); reload() }
    }

    private fun chooseCover(a: Lib.Album) {
        @Suppress("DEPRECATION")
        startActivityForResult(Intent(this, GalleryActivity::class.java)
            .putExtra(GalleryActivity.EXTRA_REF, a.ref)
            .putExtra(GalleryActivity.EXTRA_KINDS, Kind.entries.map { it.name }.toTypedArray())
            .putExtra(GalleryActivity.EXTRA_PICK, true).putExtra(GalleryActivity.EXTRA_SINGLE, true)
            .putExtra("cover_for", a.ref), REQ_OPEN)
    }

    private fun moveContents(sel: List<Lib.Album>) = pickAlbum("Move contents to", space, sel.singleOrNull()?.ref) { target ->
        val ctx = applicationContext; val s = space
        busy("Moving…") { done ->
            var n = 0
            for (a in sel) if (a.ref != target) n += Lib.moveTo(ctx, Lib.items(ctx, a.ref, Kind.entries.toSet(), s), target, s)
            runOnUiThread { done(); toast("Moved $n to ${Lib.label(target)}"); clearSel(); reload() }
        }
    }

    private fun albumProperties(sel: List<Lib.Album>) {
        val sheet = Sheet(act, if (sel.size == 1) sel[0].name else "${sel.size} albums")
        listOf(
            "Items" to sel.sumOf { it.count }.toString(),
            "Size" to fileSize(sel.sumOf { it.size }),
        ).forEach { (k, v) ->
            sheet.add(monoLabel(k).apply { gravity = Gravity.CENTER }, 12)
            sheet.add(text(v, 15f, C.TEXT, W.SEMI, center = true), 2)
        }
        sheet.button("Close").show()
    }

    private fun deleteAlbums(sel: List<Lib.Album>) {
        val bin = sel.any { it.ref == Lib.TRASH }
        val msg = when {
            bin && sel.size == 1 -> "Everything in the recycle bin will be deleted for good."
            sel.any { it.ref == Lib.PUBLIC } -> "Items go to the recycle bin; items in Public are deleted for good."
            else -> "Their ${sel.sumOf { it.count }} items go to the recycle bin for ${Lib.TRASH_DAYS} days."
        }
        confirm(if (sel.size == 1) "Delete \"${sel[0].name}\"?" else "Delete ${sel.size} albums?", msg, "Delete") {
            val ctx = applicationContext; val s = space
            busy("Deleting…") { done ->
                sel.forEach { if (it.ref != Lib.FAV) Lib.deleteAlbum(ctx, it.ref, s) else Lib.setFav(ctx, Lib.items(ctx, Lib.FAV, Kind.entries.toSet(), s), false, s) }
                runOnUiThread { done(); clearSel(); reload() }
            }
        }
    }

    // ---------- opening ----------

    private fun openAlbum(ref: String) {
        val i = Intent(this, GalleryActivity::class.java)
            .putExtra(GalleryActivity.EXTRA_REF, ref)
            .putExtra(GalleryActivity.EXTRA_KINDS, kinds.map { it.name }.toTypedArray())
        if (pickMode) {
            i.putExtra(GalleryActivity.EXTRA_PICK, true)
                .putExtra(GalleryActivity.EXTRA_SINGLE, intent.getBooleanExtra(GalleryActivity.EXTRA_SINGLE, false))
            @Suppress("DEPRECATION") startActivityForResult(i, REQ_OPEN)
        } else startActivity(i)
    }

    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        if (resultCode != android.app.Activity.RESULT_OK || data == null) return
        when (requestCode) {
            REQ_IMPORT -> importInto(urisOf(data), Lib.UNSORTED, space) { forget(); reload() }
            REQ_FOLDER -> data.data?.let { importFolder(it) }
            REQ_OPEN -> {
                val cover = data.getStringExtra("cover_for")
                if (cover != null) {
                    data.getStringArrayListExtra(GalleryActivity.RESULT_NAMES)?.firstOrNull()?.let { prefs.setCover(cover, it) }
                    clearSel(); reload(); return
                }
                setResult(android.app.Activity.RESULT_OK, data); finish()   // a pick: hand it back to whoever asked
            }
        }
    }

    override fun onBack(): Boolean {
        when {
            selected.isNotEmpty() -> clearSel()
            search.visibility == View.VISIBLE -> toggleSearch()
            else -> return false
        }
        return true
    }

    // ---------- cells ----------

    private inner class Holder(val cell: AlbumCell) : RecyclerView.ViewHolder(cell)

    private inner class Adapter : RecyclerView.Adapter<Holder>() {
        init { setHasStableIds(true) }
        override fun getItemId(position: Int) = shown[position].ref.hashCode().toLong()
        override fun getItemCount() = shown.size
        override fun getItemViewType(position: Int) = if (prefs.albumList) 1 else 0
        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int) = Holder(AlbumCell(parent.context, viewType == 1))
        override fun onBindViewHolder(h: Holder, position: Int) {
            val a = shown[position]
            h.cell.bind(a, a.ref in selected, selected.isNotEmpty())
            h.cell.setOnClickListener {
                val pos = h.bindingAdapterPosition.takeIf { it >= 0 } ?: return@setOnClickListener
                val al = shown[pos]
                if (selected.isNotEmpty()) { if (!selected.add(al.ref)) selected.remove(al.ref); notifyItemChanged(pos); updateBar() }
                else openAlbum(al.ref)
            }
            h.cell.setOnLongClickListener {
                if (pickMode) return@setOnLongClickListener false
                val pos = h.bindingAdapterPosition.takeIf { it >= 0 } ?: return@setOnLongClickListener false
                val al = shown[pos]
                val on = selected.add(al.ref)
                if (!on) selected.remove(al.ref)
                drag.start(pos, on)
                notifyDataSetChanged(); updateBar(); true
            }
        }
    }

    /** An album: square cover with name and count over a soft shade, or a list row. */
    private class AlbumCell(ctx: Context, private val list: Boolean) : FrameLayout(ctx) {
        private val cover = ImageView(ctx).apply {
            scaleType = ImageView.ScaleType.CENTER_CROP
            setBackgroundColor(C.SURFACE)
            clipToOutline = true
            outlineProvider = object : ViewOutlineProvider() {
                override fun getOutline(v: View, o: Outline) = o.setRoundRect(0, 0, v.width, v.height, ctx.dp(if (list) 10 else 14).toFloat())
            }
        }
        private val name = ctx.text("", if (list) 16f else 14f, if (list) C.TEXT else Color.WHITE, W.BOLD).apply { maxLines = 1; ellipsize = android.text.TextUtils.TruncateAt.END }
        private val meta = ctx.text("", 12f, if (list) C.TEXT2 else 0xDDFFFFFF.toInt(), W.MONO).apply { maxLines = 1 }
        private val pinMark = ImageView(ctx).apply {
            setImageResource(R.drawable.ic_pin); imageTintList = ColorStateList.valueOf(Color.WHITE)
            val p = ctx.dp(4); setPadding(p, p, p, p); background = rounded(C.SCRIM, ctx.dp(12).toFloat())
        }
        private val check = ImageView(ctx).apply { setImageResource(R.drawable.ic_check); val p = ctx.dp(3); setPadding(p, p, p, p) }
        private val icon = ImageView(ctx).apply { imageTintList = ColorStateList.valueOf(C.TEXT2); val p = ctx.dp(18); setPadding(p, p, p, p) }

        init {
            val m = ctx.dp(4)
            if (list) {
                val row = LinearLayout(ctx).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL; setPadding(ctx.dp(8), ctx.dp(6), ctx.dp(8), ctx.dp(6)) }
                val box = FrameLayout(ctx)
                box.addView(cover, LayoutParams(-1, -1)); box.addView(icon, LayoutParams(-1, -1))
                row.addView(box, LinearLayout.LayoutParams(ctx.dp(64), ctx.dp(64)))
                val texts = LinearLayout(ctx).apply { orientation = LinearLayout.VERTICAL }
                texts.addView(name); texts.addView(meta, LinearLayout.LayoutParams(-2, -2).apply { topMargin = ctx.dp(3) })
                row.addView(texts, LinearLayout.LayoutParams(0, -2, 1f).apply { leftMargin = ctx.dp(14) })
                addView(row, LayoutParams(-1, -2))
                addView(pinMark, LayoutParams(ctx.dp(22), ctx.dp(22), Gravity.END or Gravity.CENTER_VERTICAL).apply { rightMargin = ctx.dp(44) })
                addView(check, LayoutParams(ctx.dp(22), ctx.dp(22), Gravity.END or Gravity.CENTER_VERTICAL).apply { rightMargin = ctx.dp(14) })
            } else {
                addView(cover, LayoutParams(-1, -1).apply { setMargins(m, m, m, m) })
                addView(icon, LayoutParams(-1, -1).apply { setMargins(m, m, m, m) })
                val shade = View(ctx).apply {
                    background = GradientDrawable(GradientDrawable.Orientation.BOTTOM_TOP, intArrayOf(0xB0000000.toInt(), 0)).apply { cornerRadius = ctx.dp(14).toFloat() }
                }
                addView(shade, LayoutParams(-1, ctx.dp(64), Gravity.BOTTOM).apply { setMargins(m, m, m, m) })
                val texts = LinearLayout(ctx).apply { orientation = LinearLayout.VERTICAL; setPadding(ctx.dp(10), 0, ctx.dp(10), ctx.dp(8)) }
                texts.addView(name); texts.addView(meta)
                addView(texts, LayoutParams(-1, -2, Gravity.BOTTOM).apply { setMargins(m, m, m, m) })
                addView(pinMark, LayoutParams(ctx.dp(22), ctx.dp(22), Gravity.START or Gravity.TOP).apply { setMargins(ctx.dp(10), ctx.dp(10), 0, 0) })
                addView(check, LayoutParams(ctx.dp(22), ctx.dp(22), Gravity.END or Gravity.TOP).apply { setMargins(0, ctx.dp(10), ctx.dp(10), 0) })
            }
        }

        fun bind(a: Lib.Album, isSelected: Boolean, selecting: Boolean) {
            name.text = a.name
            meta.text = if (list) "${a.count} ${if (a.count == 1) "item" else "items"}  ·  ${fileSize(a.size)}" else a.count.toString()
            val c = a.cover
            if (c != null) { icon.visibility = GONE; Thumbs.load(cover, c) }
            else {
                cover.tag = null; cover.setImageDrawable(null)
                icon.visibility = VISIBLE
                icon.setImageResource(if (a.ref == Lib.TRASH) R.drawable.ic_delete else R.drawable.ic_folder)
            }
            pinMark.visibility = if (a.pinned) VISIBLE else GONE
            alpha = if (isSelected) 0.75f else 1f
            check.visibility = if (selecting) VISIBLE else GONE
            check.background = if (isSelected) rounded(C.ACCENT, context.dp(11).toFloat())
            else rounded(0x33000000, context.dp(11).toFloat(), context.dp(1.5f), 0xCCFFFFFF.toInt())
            check.imageTintList = ColorStateList.valueOf(if (isSelected) C.ON_ACCENT else Color.TRANSPARENT)
        }

        override fun onMeasure(w: Int, h: Int) = if (list) super.onMeasure(w, h) else super.onMeasure(w, w)
    }
}

/** Albums on their own screen: pickers for notes and the editor, and "folder view" from All media. */
class AlbumsActivity : PageActivity() {
    override fun makePage() = AlbumsPage(this, intent)

    companion object {
        fun forget() = AlbumsPage.forget()

        /** Opens the gallery (straight into All media if that view is on). */
        fun open(ctx: Context, type: MediaType) {
            val kinds = if (type == MediaType.PHOTO) arrayOf(Kind.IMAGE.name, Kind.GIF.name) else arrayOf(Kind.VIDEO.name)
            val all = Lib.prefs(ctx).showAll
            ctx.startActivity(Intent(ctx, if (all) GalleryActivity::class.java else AlbumsActivity::class.java)
                .putExtra(GalleryActivity.EXTRA_KINDS, kinds)
                .apply { if (all) putExtra(GalleryActivity.EXTRA_REF, Lib.ALL) })
        }
    }
}
