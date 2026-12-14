package com.sloplvi.vault

import android.content.Context
import android.content.Intent
import android.content.res.ColorStateList
import android.graphics.Color
import android.os.Bundle
import android.text.Editable
import android.text.TextUtils
import android.text.TextWatcher
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import androidx.recyclerview.widget.GridLayoutManager
import androidx.recyclerview.widget.RecyclerView
import java.text.DateFormat
import java.util.Date
import java.util.concurrent.Executors

/**
 * One album's photos and videos, Fossify-style: grid or list, grouping with headers, sorting,
 * filtering, search, drag-to-select, and the full set of actions (move, copy, rename, batch rename,
 * favourite, rotate, edit, share, export, properties, recycle bin). Also the picker for notes and
 * the editor. Lists build off the main thread; nothing is decrypted except visible thumbnails.
 */
class GalleryActivity : VaultBase() {
    companion object {
        const val EXTRA_TYPE = "type"
        const val EXTRA_PICK = "pick"
        const val EXTRA_SINGLE = "single"
        const val RESULT_NAMES = "names"
        const val EXTRA_ALBUM = "album"
        const val EXTRA_REF = "ref"
        const val EXTRA_KINDS = "kinds"
        private const val REQ_IMPORT = 10
        private const val REQ_EXPORT = 11
        private val worker = Executors.newSingleThreadExecutor()
        private val memo = HashMap<String, List<MediaItem>>()
        fun forget() = synchronized(memo) { memo.clear() }
    }

    private lateinit var space: Space
    private lateinit var prefs: Lib.Prefs
    private lateinit var ref: String
    private lateinit var kinds: Set<Kind>
    private var pickMode = false
    private var single = false
    private lateinit var bar: TopBar
    private lateinit var grid: RecyclerView
    private lateinit var layout: GridLayoutManager
    private lateinit var empty: View
    private lateinit var emptyTitle: TextView
    private lateinit var emptyBody: TextView
    private lateinit var fab: View
    private lateinit var search: EditText
    private var items: List<MediaItem> = emptyList()       // sorted, filtered by kind
    private var rows: List<Lib.Row> = emptyList()           // what's on screen (grouped, searched)
    private var favs: Set<String> = emptySet()
    private var daysLeft: Map<String, Int> = emptyMap()
    private val selected = LinkedHashSet<String>()
    private var pendingExport: List<MediaItem> = emptyList()
    private val searchWait = android.os.Handler(android.os.Looper.getMainLooper())
    private val runSearch = Runnable { if (!isFinishing) buildRows() }
    private val SEL = Any()   // "only the selection changed" for the grid
    private val adapter = Adapter()
    private lateinit var drag: DragSelect
    private var loadToken = 0
    private var loaded = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (isFinishing) return
        space = Session.cur()
        prefs = Lib.prefs(this, space)
        ref = intent.getStringExtra(EXTRA_REF) ?: Lib.refOf(intent.getStringExtra(EXTRA_ALBUM))
        kinds = kindsFrom(intent)
        pickMode = intent.getBooleanExtra(EXTRA_PICK, false)
        single = intent.getBooleanExtra(EXTRA_SINGLE, false)

        bar = TopBar(this, Lib.label(ref), { @Suppress("DEPRECATION") onBackPressed() })
        search = EditText(this).noLearning().apply {
            hint = "Search by name"
            setHintTextColor(C.TEXT2); setTextColor(C.TEXT)
            typeface = F.body(context); textSize = 15f
            isSingleLine = true
            background = card(C.SURFACE, 22)
            setPadding(dp(18), dp(10), dp(18), dp(10))
            visibility = View.GONE
            addTextChangedListener(object : TextWatcher {
                override fun beforeTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
                override fun onTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
                override fun afterTextChanged(s: Editable?) { searchWait.removeCallbacks(runSearch); searchWait.postDelayed(runSearch, 120) }   // after a short pause in typing
            })
        }
        layout = GridLayoutManager(this, cols()).apply {
            spanSizeLookup = object : GridLayoutManager.SpanSizeLookup() {
                override fun getSpanSize(position: Int) = if (rows.getOrNull(position) is Lib.Row.Header) spanCount else 1
            }
        }
        grid = RecyclerView(this).apply {
            layoutManager = layout
            adapter = this@GalleryActivity.adapter
            setPadding(dp(2), 0, dp(2), dp(96))
            clipToPadding = false
            itemAnimator = null
            setHasFixedSize(true)
            setItemViewCacheSize(40)
        }
        grid.pinchColumns({ layout.spanCount }) { setCols(it) }
        drag = DragSelect(grid, { !single && rows.getOrNull(it) is Lib.Row.Cell }) { set, on ->
            val wasEmpty = selected.isEmpty()
            set.forEach { i -> (rows.getOrNull(i) as? Lib.Row.Cell)?.item?.let { if (on) selected.add(it.name) else selected.remove(it.name) } }
            selectionChanged(set, wasEmpty); updateBar()
        }
        grid.addOnItemTouchListener(drag)

        empty = emptyState(if (Kind.VIDEO in kinds && kinds.size == 1) R.drawable.ic_videos else R.drawable.ic_photos, "", "")
        emptyTitle = (empty as LinearLayout).getChildAt(1) as TextView
        emptyBody = (empty as LinearLayout).getChildAt(2) as TextView
        empty.visibility = View.GONE

        fab = ImageView(this).apply {
            setImageResource(R.drawable.ic_add)
            imageTintList = ColorStateList.valueOf(C.ON_ACCENT)
            val p = dp(16); setPadding(p, p, p, p)
            ripple(dp(30).toFloat(), C.ACCENT)
            elevation = dp(6).toFloat()
            contentDescription = "Import"
            setOnClickListener { startImport(kinds, REQ_IMPORT) }
        }

        val frame = FrameLayout(this)
        frame.addView(grid, FrameLayout.LayoutParams(-1, -1))
        frame.addView(empty, FrameLayout.LayoutParams(-1, -1))
        frame.addView(fab, FrameLayout.LayoutParams(dp(60), dp(60), Gravity.END or Gravity.BOTTOM).apply { setMargins(0, 0, dp(20), dp(24)) })
        val col = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        col.addView(bar)
        col.addView(search, LinearLayout.LayoutParams(-1, -2).apply { setMargins(dp(14), 0, dp(14), dp(8)) })
        col.addView(frame, LinearLayout.LayoutParams(-1, 0, 1f))
        setScreen(col)

        synchronized(memo) { memo[memoKey()] }?.let { items = it; buildRows() }
        updateBar()
    }

    private fun memoKey() = "${space.name}/$ref/${kinds.sorted().joinToString()}"
    private fun cols() = if (prefs.mediaList) 1 else prefs.mediaCols
    private val canImport get() = !pickMode && ref != Lib.FAV && ref != Lib.TRASH
    private val importRef get() = if (ref == Lib.ALL) Lib.UNSORTED else ref

    override fun onResume() {
        super.onResume()
        if (isFinishing) return
        reload()
    }

    private fun reload() {
        val token = ++loadToken
        val ctx = applicationContext
        val r = ref; val k = kinds; val s = space; val by = prefs.mediaSort; val asc = prefs.mediaAsc
        worker.execute {
            val list = runCatching { Lib.sort(Lib.items(ctx, r, k, s), by, asc) }.getOrDefault(emptyList())
            val f = runCatching { Lib.favourites(ctx, s) }.getOrDefault(emptySet())
            val d = if (r == Lib.TRASH) runCatching { Lib.daysLeftAll(ctx, s) }.getOrDefault(emptyMap()) else emptyMap()
            runOnUiThread {
                if (isFinishing || isDestroyed || token != loadToken) return@runOnUiThread
                synchronized(memo) { memo[memoKey()] = list }
                items = list; favs = f; daysLeft = d; loaded = true
                buildRows()
            }
        }
    }

    private fun buildRows() {
        val q = search.text.toString().trim()
        val base = if (q.isEmpty()) items else items.filter { it.displayName.contains(q, ignoreCase = true) }
        val g = prefs.group.takeIf { it != Group.ALBUM || ref == Lib.ALL || ref == Lib.FAV } ?: Group.NONE
        rows = Lib.rows(applicationContext, base, g, prefs.groupAsc, space)
        selected.retainAll(items.map { it.name }.toSet())
        adapter.notifyDataSetChanged()
        emptyTitle.text = when (ref) { Lib.TRASH -> "Recycle bin is empty"; Lib.FAV -> "No favourites yet"; else -> if (q.isEmpty()) "Nothing here yet" else "No matches" }
        emptyBody.text = when (ref) {
            Lib.TRASH -> "Deleted items stay here for ${Lib.TRASH_DAYS} days before they're gone for good."
            Lib.FAV -> "Tap the star on a photo or video to add it here."
            Lib.PUBLIC -> "Anything here stays unencrypted in ${AutoImport.folderLabel(this) ?: "the public folder"}, where other apps can use it."
            else -> if (canImport) "Tap + to move photos and videos from your phone into BleedSeed." else ""
        }
        empty.visibility = if (loaded && rows.isEmpty()) View.VISIBLE else View.GONE
        updateBar()
    }

    private fun setCols(n: Int) {
        if (prefs.mediaList) return
        val c = n.coerceIn(1, 8)
        if (c == layout.spanCount) return
        prefs.mediaCols = c
        layout.spanCount = c
        adapter.notifyItemRangeChanged(0, rows.size)
    }

    // ---------- bar ----------

    private fun updateBar() {
        bar.actions.removeAllViews()
        if (pickMode) {
            bar.titleView.text = if (selected.isEmpty()) Lib.label(ref) else "${selected.size} selected"
            if (!single && selected.isNotEmpty()) bar.action(R.drawable.ic_check, "Done") { finishPick() }
            else bar.action(R.drawable.ic_search, "Search") { toggleSearch() }
            fab.visibility = View.GONE
            return
        }
        if (selected.isEmpty()) {
            bar.titleView.text = Lib.label(ref)
            bar.action(R.drawable.ic_search, "Search") { toggleSearch() }
            bar.action(R.drawable.ic_more, "More") { mainMenu() }
            fab.visibility = if (canImport) View.VISIBLE else View.GONE
            return
        }
        fab.visibility = View.GONE
        bar.titleView.text = "${selected.size} selected"
        if (ref == Lib.TRASH) {
            bar.action(R.drawable.ic_restore, "Restore") { restore(selectedItems()) }
            bar.action(R.drawable.ic_delete, "Delete for good") { purge(selectedItems()) }
            bar.action(R.drawable.ic_select_all, "Select all") { selectAll() }
            return
        }
        bar.action(R.drawable.ic_share, "Share") { shareItems(this, selectedItems()) }
        bar.action(R.drawable.ic_move, "Move to") { moveTo(selectedItems()) }
        bar.action(R.drawable.ic_delete, "Delete") { delete(selectedItems()) }
        bar.action(R.drawable.ic_more, "More") { selectionMenu(selectedItems()) }
    }

    private fun toggleSearch() {
        val imm = getSystemService(INPUT_METHOD_SERVICE) as android.view.inputmethod.InputMethodManager
        if (search.visibility == View.VISIBLE) { search.setText(""); search.visibility = View.GONE; imm.hideSoftInputFromWindow(search.windowToken, 0) }
        else { search.visibility = View.VISIBLE; search.requestFocus(); imm.showSoftInput(search, 0) }
    }

    private fun mainMenu() = options(Lib.label(ref), buildList {
        add("Sort by…" to { sortMenu() })
        add("Group by…" to { groupMenu() })
        add("Filter media…" to { filterMenu() })
        add((if (prefs.mediaList) "Show as grid" else "Show as list") to {
            prefs.mediaList = !prefs.mediaList; layout.spanCount = cols(); adapter.notifyDataSetChanged()
        })
        if (!prefs.mediaList) {
            add("Column count…" to { radioSheet("Column count", (1..8).map { it.toString() }, layout.spanCount - 1) { i, _ -> setCols(i + 1) } })
            add((if (prefs.showNames) "Hide file names" else "Show file names") to { prefs.showNames = !prefs.showNames; adapter.notifyDataSetChanged() })
        }
        if (items.isNotEmpty() && ref != Lib.TRASH) add("Slideshow" to { slideshow() })
        if (ref == Lib.ALL) add("Folder view" to {
            prefs.showAll = false
            startActivity(Intent(this@GalleryActivity, AlbumsActivity::class.java).putExtra(EXTRA_KINDS, kinds.map { it.name }.toTypedArray()))
            finish()
        })
        if (ref == Lib.TRASH && items.isNotEmpty()) {
            add("Restore all" to { restore(items) })
            add("Empty recycle bin" to { purge(items) })
        }
        if (Kind.IMAGE in kinds && ref != Lib.TRASH) add("Photo editor" to {
            startActivity(Intent(this@GalleryActivity, VaultActivity::class.java).putExtra(VaultActivity.EXTRA_TAB, 0)
                .addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP))
        })
        if (ref == Lib.PUBLIC) add("Show or hide in other galleries" to { publicVisibility() })
    })

    private fun sortMenu() {
        val opts = listOf(SortBy.NAME, SortBy.MODIFIED, SortBy.SIZE)
        radioSheet("Sort by", opts.map { if (it == SortBy.MODIFIED) "Date modified" else it.label }, opts.indexOf(prefs.mediaSort).coerceAtLeast(0), prefs.mediaAsc) { i, asc ->
            prefs.mediaSort = opts[i]; prefs.mediaAsc = asc
            items = Lib.sort(items, opts[i], asc); buildRows()
        }
    }

    private fun groupMenu() {
        val opts = Group.entries.filter { it != Group.ALBUM || ref == Lib.ALL || ref == Lib.FAV }
        radioSheet("Group by", opts.map { it.label }, opts.indexOf(prefs.group).coerceAtLeast(0), prefs.groupAsc) { i, asc ->
            prefs.group = opts[i]; prefs.groupAsc = asc; buildRows()
        }
    }

    private fun filterMenu() {
        val ks = Kind.entries
        checkSheet("Show", ks.map { it.label }, ks.indices.filter { ks[it] in kinds }.toSet()) { on ->
            kinds = on.map { ks[it] }.toSet()
            intent.putExtra(EXTRA_KINDS, kinds.map { it.name }.toTypedArray())
            reload()
        }
    }

    private fun publicVisibility() = busy("Checking…") { done ->
        val hidden = AutoImport.hiddenFromGalleries(applicationContext, space)
        runOnUiThread {
            done()
            choose(if (hidden) "Hidden from other galleries" else "Shown in other galleries",
                "Files in Public stay unencrypted either way, and any file manager can open them.",
                if (hidden) "Show in galleries" else "Hide from galleries", "Cancel",
                onYes = {
                    val s = space
                    bg { if (AutoImport.setHiddenFromGalleries(applicationContext, !hidden, s)) (if (hidden) "Shown in other gallery apps" else "Hidden from other gallery apps") else "Couldn't change that" }
                })
        }
    }

    // ---------- selection ----------

    private fun selectedItems() = items.filter { it.name in selected }
    private fun selectAll() { selected.addAll(items.map { it.name }); adapter.notifyDataSetChanged(); updateBar() }
    private fun clearSel() { selected.clear(); adapter.notifyDataSetChanged(); updateBar() }

    private fun selectionMenu(list: List<MediaItem>) {
        val one = list.singleOrNull()
        val allFav = list.all { Lib.key(it) in favs }
        options("${list.size} selected", buildList {
            add("Select all" to { selectAll() })
            add("Copy to…" to { copyTo(list) })
            if (one != null) add("Rename" to { renameOne(one) }) else add("Batch rename" to { batchRename(list) })
            if (list.any { !it.isPublic }) add((if (allFav) "Remove from favourites" else "Add to favourites") to { setFav(list, !allFav) })
            if (list.all { Lib.canRotate(it) }) {
                add("Rotate right" to { rotate(list, 90) })
                add("Rotate left" to { rotate(list, 270) })
                add("Rotate 180°" to { rotate(list, 180) })
            }
            if (one != null && one.type == MediaType.PHOTO) add("Edit" to { openEditor(this@GalleryActivity, one, EditorActivity.MODE_EDIT) })
            if (one != null && (!Lib.isVirtual(ref) || ref == Lib.UNSORTED || ref == Lib.PUBLIC)) add("Set as album cover" to { prefs.setCover(ref, one.name); toast("Cover changed"); AlbumsActivity.forget(); clearSel() })
            add("Export…" to { export(list) })
            add("Properties" to { propertiesSheet(list, space) })
        })
    }

    /** Runs [work] off the main thread, then shows its message and refreshes. */
    private fun bg(busyLabel: String? = null, work: () -> String?) {
        val after: (String?) -> Unit = { msg -> AlbumsActivity.forget(); msg?.let { toast(it) }; clearSel(); reload() }
        if (busyLabel != null) busy(busyLabel) { done -> val m = runCatching(work).getOrNull(); runOnUiThread { done(); after(m) } }
        else worker.execute { val m = runCatching(work).getOrNull(); runOnUiThread { if (!isDestroyed) after(m) } }
    }

    private fun moveTo(list: List<MediaItem>) = pickAlbum("Move to", space, ref) { target ->
        val ctx = applicationContext; val s = space
        val heavy = target == Lib.PUBLIC || list.any { it.isPublic }
        bg(if (heavy) "Moving ${list.size}…" else null) { val n = Lib.moveTo(ctx, list, target, s); "Moved $n to ${Lib.label(target)}" }
    }

    private fun copyTo(list: List<MediaItem>) = pickAlbum("Copy to", space, null) { target ->
        val ctx = applicationContext; val s = space
        bg("Copying ${list.size}…") { val n = Lib.copyTo(ctx, list, target, s); "Copied $n to ${Lib.label(target)}" }
    }

    private fun renameOne(item: MediaItem) = prompt("Rename", item.displayName.substringBeforeLast('.', item.displayName)) { raw ->
        val ctx = applicationContext; val s = space
        bg { if (Lib.rename(ctx, item, raw, s) == null) "That name can't be used" else null }
    }

    private fun batchRename(list: List<MediaItem>) = batchRenameSheet(list) { mode, text ->
        val ctx = applicationContext; val s = space
        val wanted = list.toHashSet()
        val ordered = items.filter { it in wanted }   // number them in the order they're shown
        bg("Renaming ${list.size}…") {
            val n = Lib.batchRename(ctx, ordered, mode, text, s)
            if (n == list.size) "Renamed $n" else "Renamed $n of ${list.size} (some names were taken)"
        }
    }

    private fun setFav(list: List<MediaItem>, on: Boolean) {
        val ctx = applicationContext; val s = space
        bg { Lib.setFav(ctx, list, on, s); if (on) "Added to favourites" else "Removed from favourites" }
    }

    private fun rotate(list: List<MediaItem>, deg: Int) {
        val ctx = applicationContext
        bg("Rotating ${list.size}…") { val n = list.count { Lib.rotate(ctx, it, deg) }; if (n < list.size) "Rotated $n of ${list.size}" else null }
    }

    private fun delete(list: List<MediaItem>) {
        val pub = list.count { it.isPublic }
        val what = if (list.size == 1) "this ${if (list[0].type == MediaType.PHOTO) "photo" else "video"}" else "${list.size} items"
        val msg = when {
            pub == list.size -> "Items in Public are deleted for good."
            pub > 0 -> "They go to the recycle bin for ${Lib.TRASH_DAYS} days. Items in Public are deleted for good."
            else -> "They go to the recycle bin for ${Lib.TRASH_DAYS} days."
        }
        confirm("Delete $what?", msg, "Delete") {
            val ctx = applicationContext; val s = space
            bg { Lib.trash(ctx, list, s); null }
        }
    }

    private fun restore(list: List<MediaItem>) {
        val ctx = applicationContext; val s = space
        bg { val n = Lib.restore(ctx, list, s); "Restored $n" }
    }

    private fun purge(list: List<MediaItem>) = confirm(
        if (list.size == items.size) "Empty the recycle bin?" else "Delete ${list.size} for good?",
        "This can't be undone.", "Delete",
    ) {
        val ctx = applicationContext; val s = space
        bg { Lib.purge(ctx, list, s); null }
    }

    private fun export(list: List<MediaItem>) {
        pendingExport = list
        launchExternal(Intent(Intent.ACTION_OPEN_DOCUMENT_TREE), REQ_EXPORT)
    }

    private fun slideshow() {
        val first = rows.firstNotNullOfOrNull { (it as? Lib.Row.Cell)?.item } ?: return
        startActivity(viewerIntent(this, first, ref, kinds).putExtra(ViewerActivity.EXTRA_SLIDESHOW, true))
    }

    // ---------- picking ----------

    private fun toggle(item: MediaItem, pos: Int) {
        val wasEmpty = selected.isEmpty()
        if (!selected.add(item.name)) selected.remove(item.name)
        selectionChanged(listOf(pos), wasEmpty)
        updateBar()
    }

    /** Only the tick marks change: redraw just those cells, or every cell's tick when selecting starts or ends. */
    private fun selectionChanged(positions: Collection<Int>, wasEmpty: Boolean) {
        if (wasEmpty != selected.isEmpty()) adapter.notifyItemRangeChanged(0, rows.size, SEL)
        else positions.forEach { adapter.notifyItemChanged(it, SEL) }
    }

    private fun finishPick(names: List<String> = items.filter { it.name in selected }.map { it.name }) {
        val type = items.firstOrNull { it.name == names.firstOrNull() }?.type ?: MediaType.PHOTO
        setResult(RESULT_OK, Intent().putExtra(RESULT_NAMES, ArrayList(names)).putExtra(EXTRA_TYPE, type.name)
            .apply { intent.getStringExtra("cover_for")?.let { putExtra("cover_for", it) } })
        finish()
    }

    @Deprecated("Deprecated in Java")
    override fun onBackPressed() {
        when {
            !pickMode && selected.isNotEmpty() -> clearSel()
            search.visibility == View.VISIBLE -> toggleSearch()
            else -> @Suppress("DEPRECATION") super.onBackPressed()
        }
    }

    override fun onDestroy() { searchWait.removeCallbacks(runSearch); super.onDestroy() }

    @Deprecated("Deprecated in Java")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        @Suppress("DEPRECATION") super.onActivityResult(requestCode, resultCode, data)
        val exportList = pendingExport.also { if (requestCode == REQ_EXPORT) pendingExport = emptyList() }   // never kept after the picker
        if (resultCode != RESULT_OK || data == null) return
        when (requestCode) {
            REQ_IMPORT -> importInto(urisOf(data), importRef, space) { AlbumsActivity.forget(); reload() }
            REQ_EXPORT -> {
                val tree = data.data ?: return
                val list = exportList
                busy("Exporting…") { done ->
                    val n = Store.export(applicationContext, list, tree)
                    runOnUiThread { done(); toast("Exported $n of ${list.size}"); clearSel() }
                }
            }
        }
    }

    // ---------- cells ----------

    private inner class Holder(v: View) : RecyclerView.ViewHolder(v)

    private inner class Adapter : RecyclerView.Adapter<Holder>() {
        override fun getItemCount() = rows.size
        override fun getItemViewType(position: Int) = when {
            rows[position] is Lib.Row.Header -> 2
            prefs.mediaList -> 1
            else -> 0
        }

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int) = Holder(when (viewType) {
            2 -> parent.context.text("", 14f, C.TEXT, W.BOLD).apply {
                setPadding(dp(14), dp(18), dp(14), dp(8))
                layoutParams = RecyclerView.LayoutParams(-1, -2)
            }
            else -> Cell(parent.context, viewType == 1)
        })

        override fun onBindViewHolder(h: Holder, position: Int, payloads: MutableList<Any>) {
            val r = rows.getOrNull(position)
            if (payloads.isNotEmpty() && payloads.all { it === SEL } && r is Lib.Row.Cell) {
                (h.itemView as Cell).bindSelection(r.item.name in selected, !single && (selected.isNotEmpty() || pickMode))
                return
            }
            onBindViewHolder(h, position)
        }

        override fun onBindViewHolder(h: Holder, position: Int) {
            when (val r = rows[position]) {
                is Lib.Row.Header -> (h.itemView as TextView).text = "${r.title}   ·   ${r.count}"
                is Lib.Row.Cell -> {
                    val cell = h.itemView as Cell
                    val item = r.item
                    val note = if (ref == Lib.TRASH) "${daysLeft[Lib.key(item)] ?: Lib.TRASH_DAYS}d left" else null
                    cell.bind(item, item.name in selected, !single && (selected.isNotEmpty() || pickMode), Lib.key(item) in favs, prefs.showNames, note)
                    cell.setOnClickListener {
                        val pos = h.bindingAdapterPosition.takeIf { it >= 0 } ?: return@setOnClickListener
                        val it2 = (rows[pos] as? Lib.Row.Cell)?.item ?: return@setOnClickListener
                        when {
                            single -> finishPick(listOf(it2.name))
                            pickMode || selected.isNotEmpty() -> toggle(it2, pos)
                            else -> startActivity(viewerIntent(this@GalleryActivity, it2, ref, kinds))
                        }
                    }
                    cell.setOnLongClickListener {
                        if (single) return@setOnLongClickListener false
                        val pos = h.bindingAdapterPosition.takeIf { it >= 0 } ?: return@setOnLongClickListener false
                        val it2 = (rows[pos] as? Lib.Row.Cell)?.item ?: return@setOnLongClickListener false
                        val wasEmpty = selected.isEmpty()
                        val on = selected.add(it2.name)
                        if (!on) selected.remove(it2.name)
                        drag.start(pos, on)
                        selectionChanged(listOf(pos), wasEmpty); updateBar(); true
                    }
                }
            }
        }
    }

    class Cell(ctx: Context, private val list: Boolean) : FrameLayout(ctx) {
        private val image = ImageView(ctx).apply { scaleType = ImageView.ScaleType.CENTER_CROP; setBackgroundColor(C.SURFACE) }
        private val shade = View(ctx).apply { setBackgroundColor(0x66000000) }
        private val check = ImageView(ctx).apply { setImageResource(R.drawable.ic_check); val p = ctx.dp(3); setPadding(p, p, p, p) }
        private val star = ImageView(ctx).apply { setImageResource(R.drawable.ic_star_filled); imageTintList = ColorStateList.valueOf(Color.WHITE); elevation = ctx.dp(2).toFloat() }
        private val badge = LinearLayout(ctx).apply {
            orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL
            setPadding(ctx.dp(5), ctx.dp(2), ctx.dp(7), ctx.dp(2))
            background = rounded(C.SCRIM, ctx.dp(8).toFloat())
        }
        private val play = ImageView(ctx).apply { setImageResource(R.drawable.ic_play); imageTintList = ColorStateList.valueOf(Color.WHITE) }
        private val badgeText = ctx.text("", 11f, Color.WHITE, W.MONO)
        private val name = ctx.text("", if (list) 15f else 11f, if (list) C.TEXT else Color.WHITE, if (list) W.BOLD else W.SEMI).apply {
            maxLines = 1; ellipsize = TextUtils.TruncateAt.MIDDLE
        }
        private val meta = ctx.text("", 12f, C.TEXT2, W.MONO).apply { maxLines = 1 }
        private val nameBar = FrameLayout(ctx).apply { setBackgroundColor(0x99000000.toInt()) }

        init {
            badge.addView(play, LinearLayout.LayoutParams(ctx.dp(12), ctx.dp(12)))
            badge.addView(badgeText.apply { setPadding(ctx.dp(3), 0, 0, 0) })
            if (list) {
                val row = LinearLayout(ctx).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL; setPadding(ctx.dp(10), ctx.dp(5), ctx.dp(10), ctx.dp(5)) }
                val box = FrameLayout(ctx)
                box.addView(image, LayoutParams(-1, -1)); box.addView(shade, LayoutParams(-1, -1))
                row.addView(box, LinearLayout.LayoutParams(ctx.dp(58), ctx.dp(58)))
                val texts = LinearLayout(ctx).apply { orientation = LinearLayout.VERTICAL }
                texts.addView(name); texts.addView(meta, LinearLayout.LayoutParams(-2, -2).apply { topMargin = ctx.dp(3) })
                row.addView(texts, LinearLayout.LayoutParams(0, -2, 1f).apply { leftMargin = ctx.dp(14) })
                row.addView(badge, LinearLayout.LayoutParams(-2, -2).apply { leftMargin = ctx.dp(8) })
                row.addView(star, LinearLayout.LayoutParams(ctx.dp(18), ctx.dp(18)).apply { leftMargin = ctx.dp(8) })
                row.addView(check, LinearLayout.LayoutParams(ctx.dp(22), ctx.dp(22)).apply { leftMargin = ctx.dp(10) })
                star.imageTintList = ColorStateList.valueOf(C.ACCENT)
                addView(row, LayoutParams(-1, -2))
            } else {
                val m = ctx.dp(1.5f)
                addView(image, LayoutParams(-1, -1).apply { setMargins(m, m, m, m) })
                addView(shade, LayoutParams(-1, -1).apply { setMargins(m, m, m, m) })
                nameBar.addView(name.apply { setPadding(ctx.dp(6), ctx.dp(3), ctx.dp(6), ctx.dp(3)) }, LayoutParams(-1, -2))
                addView(nameBar, LayoutParams(-1, -2, Gravity.BOTTOM).apply { setMargins(m, m, m, m) })
                addView(check, LayoutParams(ctx.dp(22), ctx.dp(22), Gravity.END or Gravity.TOP).apply { setMargins(0, ctx.dp(7), ctx.dp(7), 0) })
                addView(star, LayoutParams(ctx.dp(16), ctx.dp(16), Gravity.START or Gravity.TOP).apply { setMargins(ctx.dp(7), ctx.dp(7), 0, 0) })
                addView(badge, LayoutParams(-2, -2, Gravity.END or Gravity.BOTTOM).apply { setMargins(0, 0, ctx.dp(6), ctx.dp(6)) })
            }
        }

        fun bind(item: MediaItem, isSelected: Boolean, selecting: Boolean, fav: Boolean, showName: Boolean, note: String?) {
            val video = item.type == MediaType.VIDEO
            val gif = item.kind == Kind.GIF
            badge.visibility = if (video || gif || note != null) VISIBLE else GONE
            play.visibility = if (video) VISIBLE else GONE
            badgeText.text = note ?: if (gif) "GIF" else ""
            Thumbs.load(image, item) { if (note == null) badgeText.text = Thumbs.formatDuration(it) }
            star.visibility = if (fav) VISIBLE else GONE
            name.text = item.displayName
            if (list) meta.text = "${fileSize(item.size)}  ·  ${dateFmt.format(Date(item.modified))}"
            else nameBar.visibility = if (showName) VISIBLE else GONE
            bindSelection(isSelected, selecting)
        }

        // made once per cell, not on every scroll
        private val checkOn = rounded(C.ACCENT, ctx.dp(11).toFloat())
        private val checkOff = rounded(if (list) C.SURFACE else 0x33000000, ctx.dp(11).toFloat(), ctx.dp(1.5f), if (list) C.LINE else 0xCCFFFFFF.toInt())
        private val tickOn = ColorStateList.valueOf(C.ON_ACCENT)
        private val tickOff = ColorStateList.valueOf(Color.TRANSPARENT)

        fun bindSelection(isSelected: Boolean, selecting: Boolean) {
            shade.visibility = if (isSelected) VISIBLE else GONE
            if (!list) { image.scaleX = if (isSelected) 0.9f else 1f; image.scaleY = image.scaleX }
            check.visibility = if (selecting) VISIBLE else GONE
            check.background = if (isSelected) checkOn else checkOff
            check.imageTintList = if (isSelected) tickOn else tickOff
        }

        private companion object { val dateFmt: DateFormat = DateFormat.getDateInstance(DateFormat.MEDIUM) }

        override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) =
            if (list) super.onMeasure(widthMeasureSpec, heightMeasureSpec) else super.onMeasure(widthMeasureSpec, widthMeasureSpec)
    }
}

/** The viewer, opened on [item] and paging through album [ref] with the same sort and filter. */
fun viewerIntent(ctx: Context, item: MediaItem, ref: String, kinds: Set<Kind> = Kind.entries.toSet()): Intent =
    Intent(ctx, ViewerActivity::class.java)
        .putExtra(ViewerActivity.EXTRA_NAME, item.name)
        .putExtra(ViewerActivity.EXTRA_TYPE, item.type.name)
        .putExtra(GalleryActivity.EXTRA_REF, ref)
        .putExtra(GalleryActivity.EXTRA_KINDS, kinds.map { it.name }.toTypedArray())

/** Opens the viewer on an item from anywhere (e.g. a note), in the item's own album. */
fun openViewer(ctx: Context, item: MediaItem, album: String? = null) =
    ctx.startActivity(viewerIntent(ctx, item, if (album != null) Lib.refOf(album) else Lib.refOf(ctx, item)))

fun openEditor(act: VaultBase, item: MediaItem, mode: String) =
    act.startActivity(Intent(act, EditorActivity::class.java).putExtra(EditorActivity.EXTRA_MODE, mode).putExtra(EditorActivity.EXTRA_NAME, item.name))

fun shareItems(act: VaultBase, list: List<MediaItem>) {
    if (list.isEmpty()) return
    // vault items are decrypted on read (nothing on disk); public items are shared as they are
    val uris = ArrayList(list.map { it.pub?.uri ?: VaultContentProvider.uriFor(act, it) })
    val mime = when {
        list.all { it.type == MediaType.PHOTO } -> "image/*"
        list.all { it.type == MediaType.VIDEO } -> "video/*"
        else -> "*/*"
    }
    val send = if (uris.size == 1) Intent(Intent.ACTION_SEND).putExtra(Intent.EXTRA_STREAM, uris[0])
    else Intent(Intent.ACTION_SEND_MULTIPLE).putParcelableArrayListExtra(Intent.EXTRA_STREAM, uris)
    send.type = mime
    send.clipData = android.content.ClipData.newRawUri("", uris[0]).apply { uris.drop(1).forEach { addItem(android.content.ClipData.Item(it)) } }
    send.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
    act.launchExternal(Intent.createChooser(send, null))
}
