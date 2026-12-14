package com.sloplvi.vault

import android.app.Activity
import android.os.Handler
import android.os.Looper
import android.text.Editable
import android.text.InputType
import android.text.TextWatcher
import android.view.Gravity
import android.view.MotionEvent
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.TextView
import androidx.recyclerview.widget.RecyclerView

// Shared pieces for the albums screen, the album screen and the viewer.

/** A row of pills where exactly one is chosen. */
internal class Segmented(val act: Activity, labels: List<String>, var index: Int, val onChange: (Int) -> Unit = {}) {
    val view = LinearLayout(act).apply { orientation = LinearLayout.HORIZONTAL }
    private val pills: List<TextView> = labels.mapIndexed { i, l ->
        act.text(l, 14f, C.TEXT, W.BOLD, center = true).apply {
            setPadding(act.dp(10), act.dp(10), act.dp(10), act.dp(10))
            setOnClickListener { index = i; paint(); onChange(i) }
        }
    }

    init {
        pills.forEachIndexed { i, p -> view.addView(p, LinearLayout.LayoutParams(0, -2, 1f).apply { if (i > 0) leftMargin = act.dp(6) }) }
        paint()
    }

    private fun paint() = pills.forEachIndexed { i, p ->
        val on = i == index
        p.setTextColor(if (on) C.ON_ACCENT else C.TEXT)
        p.ripple(act.dp(20).toFloat(), if (on) C.ACCENT else C.SURFACE2, line = !on)
    }
}

/** A list where one row is chosen (highlighted), with an optional ascending/descending switch below. */
fun Activity.radioSheet(
    title: String, labels: List<String>, selected: Int,
    order: Boolean? = null, onDone: (index: Int, ascending: Boolean) -> Unit,
) {
    val sheet = Sheet(this, title)
    var chosen = selected
    val rows = ArrayList<TextView>()
    fun paint() = rows.forEachIndexed { i, r ->
        r.setTextColor(if (i == chosen) C.ACCENT else C.TEXT)
        r.ripple(dp(14).toFloat(), if (i == chosen) C.ACCENT_SOFT else C.SURFACE)
    }
    labels.forEachIndexed { i, l ->
        val r = text(l, 16f, C.TEXT, W.SEMI, center = true).apply {
            minHeight = dp(48)
            setPadding(dp(16), dp(12), dp(16), dp(12))
            setOnClickListener { chosen = i; paint() }
        }
        rows.add(r)
        sheet.add(r, if (i == 0) 16 else 6)
    }
    paint()
    var seg: Segmented? = null
    if (order != null) {
        seg = Segmented(this, listOf("Ascending", "Descending"), if (order) 0 else 1)
        sheet.add(seg.view, 16)
    }
    sheet.button("Cancel").button("OK", primary = true) { onDone(chosen, seg?.index == 0) }.show()
}

/** Checkboxes; at least one must stay ticked. */
fun Activity.checkSheet(title: String, labels: List<String>, checked: Set<Int>, onDone: (Set<Int>) -> Unit) {
    val sheet = Sheet(this, title)
    val on = checked.toMutableSet()
    val rows = ArrayList<TextView>()
    fun paint() = rows.forEachIndexed { i, r ->
        val c = i in on
        r.text = (if (c) "✓  " else "") + labels[i]
        r.setTextColor(if (c) C.ACCENT else C.TEXT2)
        r.ripple(dp(14).toFloat(), if (c) C.ACCENT_SOFT else C.SURFACE)
    }
    labels.indices.forEach { i ->
        val r = text("", 16f, C.TEXT, W.SEMI, center = true).apply {
            minHeight = dp(48)
            setPadding(dp(16), dp(12), dp(16), dp(12))
            setOnClickListener { if (i in on) { if (on.size > 1) on.remove(i) } else on.add(i); paint() }
        }
        rows.add(r); sheet.add(r, if (i == 0) 16 else 6)
    }
    paint()
    sheet.button("Cancel").button("OK", primary = true) { onDone(on) }.show()
}

/** Chooses a destination album. Lists Unsorted, the user's albums and Public, plus "New album…". */
fun Activity.pickAlbum(title: String, s: Space, exclude: String?, onPick: (String) -> Unit) {
    val ctx = applicationContext
    busy("Loading albums…") { done ->
        val names = Lib.albumNames(ctx, s).sortedWith { a, b -> Lib.natural(a, b) }
        val pub = AutoImport.publicOn(ctx, s)
        runOnUiThread {
            done()
            val refs = listOf(Lib.UNSORTED) + names + listOfNotNull(Lib.PUBLIC.takeIf { pub })
            val items = refs.filter { it != exclude }.map { r -> Lib.label(r) to { onPick(r) } }.toMutableList()
            items.add("New album…" to {
                prompt("New album", hint = "Album name") { raw ->
                    val n = Lib.createAlbum(ctx, raw, s)
                    if (n == null) toast(if (raw.isBlank()) "Give the album a name" else "That album already exists") else onPick(n)
                }
            })
            options(title, items)
        }
    }
}

/** Batch rename: add text to the start or end of every name, or give them all one name plus a number. */
fun Activity.batchRenameSheet(items: List<MediaItem>, onDone: (Lib.BatchMode, String) -> Unit) {
    val sheet = Sheet(this, "Rename ${items.size} items")
    val modes = Lib.BatchMode.entries
    val input = EditText(this).noLearning().apply {
        setTextColor(C.TEXT); setHintTextColor(C.TEXT2)
        typeface = F.body(context); textSize = 16f
        background = card(C.SURFACE, 12, line = true)
        setPadding(dp(14), dp(12), dp(14), dp(12))
        isSingleLine = true
        inputType = InputType.TYPE_CLASS_TEXT
    }
    val preview = text("", 13f, C.TEXT2, W.MONO, center = true).apply { setLineSpacing(0f, 1.35f) }
    var mode = 0
    fun refresh() {
        val m = modes[mode]
        input.hint = when (m) { Lib.BatchMode.PREPEND -> "Text to add before"; Lib.BatchMode.APPEND -> "Text to add after"; Lib.BatchMode.PATTERN -> "New name, e.g. Trip_%n" }
        val t = input.text.toString()
        preview.text = if (t.isEmpty()) "" else items.take(3).mapIndexed { i, it ->
            val e = if (it.ext.isEmpty()) "" else ".${it.ext}"
            "${it.displayName}  →  ${Lib.batchName(it, m, t, i, items.size)}$e"
        }.joinToString("\n") + if (items.size > 3) "\n…" else ""
    }
    val seg = Segmented(this, listOf("Start", "End", "Pattern"), 0) { mode = it; refresh() }
    input.addTextChangedListener(object : TextWatcher {
        override fun beforeTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
        override fun onTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
        override fun afterTextChanged(s: Editable?) = refresh()
    })
    sheet.add(seg.view, 16).add(input, 12).add(preview, 12)
    sheet.add(text("In a pattern, %n is the number. Names that already exist are skipped.", 12f, C.TEXT2, center = true), 8)
    refresh()
    sheet.button("Cancel").button("Rename", primary = true) {
        val t = input.text.toString()
        if (t.isNotBlank()) onDone(modes[mode], t)
    }.show()
    input.requestFocus()
}

/** Properties of one item (with EXIF) or a summary of many. */
fun Activity.propertiesSheet(items: List<MediaItem>, s: Space) {
    val ctx = applicationContext
    busy("Reading details…") { done ->
        val rows = if (items.size == 1) Lib.details(ctx, items[0], s)
        else listOf(
            "Items" to items.size.toString(),
            "Photos" to items.count { it.type == MediaType.PHOTO }.toString(),
            "Videos" to items.count { it.type == MediaType.VIDEO }.toString(),
            "Total size" to fileSize(items.sumOf { it.size }),
        )
        runOnUiThread {
            done()
            val sheet = Sheet(this, "Properties")
            rows.forEach { (k, v) ->
                val row = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; gravity = Gravity.CENTER_HORIZONTAL }
                row.addView(monoLabel(k), LinearLayout.LayoutParams(-2, -2))
                row.addView(text(v, 15f, C.TEXT, W.SEMI, center = true).apply { setTextIsSelectable(true) }, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(2) })
                sheet.add(row, 12)
            }
            sheet.button("Close").show()
        }
    }
}

/**
 * Fossify-style drag selection: long-press an item, then slide across the grid to select a range.
 * Scrolls by itself near the top and bottom edges.
 */
class DragSelect(
    private val rv: RecyclerView,
    private val selectable: (Int) -> Boolean,
    private val apply: (Set<Int>, Boolean) -> Unit,
) : RecyclerView.OnItemTouchListener {
    private var active = false
    private var anchor = -1
    private var last = -1
    private var selecting = true
    private val touched = HashSet<Int>()
    private val h = Handler(Looper.getMainLooper())
    private var scrollBy = 0
    private var lastX = 0f
    private var lastY = 0f
    private val scroller = object : Runnable {
        override fun run() {
            if (!active || scrollBy == 0) return
            rv.scrollBy(0, scrollBy)
            update(lastX, lastY)
            h.postDelayed(this, 16)
        }
    }

    /** Starts a drag at [pos]; [select] says whether the drag selects or deselects. */
    fun start(pos: Int, select: Boolean) {
        rv.parent?.requestDisallowInterceptTouchEvent(true)      // the home screen's tabs mustn't take the drag
        active = true; anchor = pos; last = pos; selecting = select
        touched.clear(); touched.add(pos)
    }

    override fun onInterceptTouchEvent(rv: RecyclerView, e: MotionEvent): Boolean {
        if (!active) return false
        if (e.actionMasked == MotionEvent.ACTION_UP || e.actionMasked == MotionEvent.ACTION_CANCEL) { stop(); return false }
        return true
    }

    override fun onTouchEvent(rv: RecyclerView, e: MotionEvent) {
        when (e.actionMasked) {
            MotionEvent.ACTION_MOVE -> {
                lastX = e.x; lastY = e.y
                val edge = rv.height / 8
                val was = scrollBy
                scrollBy = when {
                    e.y < edge -> -((edge - e.y) / 3).toInt().coerceAtLeast(4)
                    e.y > rv.height - edge -> ((e.y - (rv.height - edge)) / 3).toInt().coerceAtLeast(4)
                    else -> 0
                }
                if (scrollBy != 0 && was == 0) h.post(scroller)
                update(e.x, e.y)
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> stop()
        }
    }

    private fun update(x: Float, y: Float) {
        val child = rv.findChildViewUnder(x, y) ?: return
        val pos = rv.getChildAdapterPosition(child)
        if (pos == RecyclerView.NO_POSITION || pos == last) return
        last = pos
        val range = (minOf(anchor, pos)..maxOf(anchor, pos)).filter(selectable).toSet()
        val dropped = touched - range
        touched.clear(); touched.addAll(range)
        if (dropped.isNotEmpty()) apply(dropped, !selecting)
        apply(range, selecting)
    }

    private fun stop() { active = false; scrollBy = 0; h.removeCallbacks(scroller) }

    override fun onRequestDisallowInterceptTouchEvent(disallowIntercept: Boolean) {}
}

/** Pinch on a grid to change its column count. */
fun RecyclerView.pinchColumns(get: () -> Int, set: (Int) -> Unit) {
    var scale = 1f
    val d = android.view.ScaleGestureDetector(context, object : android.view.ScaleGestureDetector.SimpleOnScaleGestureListener() {
        override fun onScaleBegin(det: android.view.ScaleGestureDetector): Boolean { scale = 1f; return true }
        override fun onScale(det: android.view.ScaleGestureDetector): Boolean {
            scale *= det.scaleFactor
            if (scale > 1.35f) { set(get() - 1); scale = 1f } else if (scale < 0.74f) { set(get() + 1); scale = 1f }
            return true
        }
    })
    addOnItemTouchListener(object : RecyclerView.SimpleOnItemTouchListener() {
        override fun onInterceptTouchEvent(rv: RecyclerView, e: MotionEvent): Boolean {
            d.onTouchEvent(e)
            if (e.pointerCount > 1) rv.parent?.requestDisallowInterceptTouchEvent(true)
            return e.pointerCount > 1
        }
        override fun onTouchEvent(rv: RecyclerView, e: MotionEvent) { d.onTouchEvent(e) }
    })
}


/** The kinds a screen shows: from EXTRA_KINDS, or the legacy EXTRA_TYPE, or everything. */
fun kindsFrom(i: android.content.Intent): Set<Kind> {
    i.getStringArrayExtra(GalleryActivity.EXTRA_KINDS)?.mapNotNull { n -> Kind.entries.firstOrNull { it.name == n } }?.toSet()?.takeIf { it.isNotEmpty() }?.let { return it }
    return when (i.getStringExtra(GalleryActivity.EXTRA_TYPE)) {
        MediaType.PHOTO.name -> setOf(Kind.IMAGE, Kind.GIF)
        MediaType.VIDEO.name -> setOf(Kind.VIDEO)
        else -> Kind.entries.toSet()
    }
}

fun kindsTitle(k: Set<Kind>) = when (k) {
    setOf(Kind.IMAGE, Kind.GIF), setOf(Kind.IMAGE) -> "Photos"
    setOf(Kind.VIDEO) -> "Videos"
    setOf(Kind.GIF) -> "GIFs"
    else -> "Gallery"
}

/** Opens the system picker for photos and/or videos to import. */
fun VaultBase.startImport(kinds: Set<Kind>, req: Int) {
    val types = buildList { if (Kind.IMAGE in kinds || Kind.GIF in kinds) add("image/*"); if (Kind.VIDEO in kinds) add("video/*") }
    val i = android.content.Intent(android.content.Intent.ACTION_OPEN_DOCUMENT).apply {
        addCategory(android.content.Intent.CATEGORY_OPENABLE)
        type = if (types.size == 1) types[0] else "*/*"
        if (types.size > 1) putExtra(android.content.Intent.EXTRA_MIME_TYPES, types.toTypedArray())
        putExtra(android.content.Intent.EXTRA_ALLOW_MULTIPLE, true)
        addFlags(android.content.Intent.FLAG_GRANT_READ_URI_PERMISSION or android.content.Intent.FLAG_GRANT_WRITE_URI_PERMISSION)
    }
    launchExternal(i, req)
}

fun urisOf(data: android.content.Intent): List<android.net.Uri> {
    val uris = mutableListOf<android.net.Uri>()
    data.clipData?.let { c -> for (i in 0 until c.itemCount) uris.add(c.getItemAt(i).uri) }
    if (uris.isEmpty()) data.data?.let { uris.add(it) }
    return uris
}

/** Imports picked files into album [ref] (encrypted; or copied as-is into Public), then offers to delete the originals. */
fun VaultBase.importInto(uris: List<android.net.Uri>, ref: String, s: Space, after: () -> Unit) {
    if (uris.isEmpty()) return
    val ctx = applicationContext
    busy(if (ref == Lib.PUBLIC) "Copying ${uris.size} into Public…" else "Moving ${uris.size} into BleedSeed…") { done ->
        val imported = uris.filter { uri ->
            if (ref == Lib.PUBLIC) return@filter AutoImport.copyIntoPublic(ctx, uri, MediaType.PHOTO, s)
            val item = Store.importUri(ctx, uri, MediaType.PHOTO, s) ?: return@filter false
            Lib.folderOf(ref)?.takeIf { !Lib.isVirtual(it) }?.let { Store.moveTo(ctx, listOf(item), it, s) }
            true
        }
        val deletable = imported.filter { Store.canDeleteOriginal(ctx, it) }
        runOnUiThread {
            done(); after()
            val failed = uris.size - imported.size
            if (failed > 0) toast("$failed couldn't be imported")
            if (deletable.isNotEmpty()) choose(
                "Remove from your phone?",
                "${imported.size} imported. Delete the originals so they no longer appear in your phone's gallery?",
                "Delete originals", "Keep originals",
                onYes = {
                    busy("Removing originals…") { d ->
                        val n = deletable.count { Store.deleteOriginal(ctx, it) }
                        runOnUiThread { d(); if (n < deletable.size) toast("${deletable.size - n} couldn't be removed") }
                    }
                },
            ) else if (imported.isNotEmpty() && ref != Lib.PUBLIC) toast("Copied into BleedSeed. Delete the originals in your gallery app to hide them.")
        }
    }
}
