package com.sloplvi.vault

import android.content.Context
import android.content.Intent
import android.content.res.ColorStateList
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.BitmapRegionDecoder
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.ImageDecoder
import android.graphics.Matrix
import android.graphics.Rect
import android.graphics.RectF
import android.graphics.SurfaceTexture
import android.graphics.drawable.AnimatedImageDrawable
import android.graphics.drawable.GradientDrawable
import android.media.AudioManager
import android.media.ExifInterface
import android.media.MediaPlayer
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.GestureDetector
import android.view.Gravity
import android.view.MotionEvent
import android.view.Surface
import android.view.TextureView
import android.view.View
import android.view.ViewConfiguration
import android.view.ViewGroup
import android.view.WindowInsets
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.SeekBar
import android.widget.TextView
import androidx.recyclerview.widget.RecyclerView
import androidx.viewpager2.widget.ViewPager2
import java.io.InputStream
import java.nio.ByteBuffer
import java.util.concurrent.Executors
import kotlin.math.abs

/**
 * The viewer, Fossify-style: photos and videos of an album in one swipeable pager.
 * Photos: pinch / double-tap zoom with full-resolution detail when zoomed (only the visible part is
 * decoded), animated GIFs, swipe down to close. Videos: own controls, double-tap to skip, swipe up
 * or down on the left for brightness and on the right for volume, playback speed, loop.
 * Plus favourite, edit, rotate, rename, move, copy, slideshow and properties.
 */
class ViewerActivity : VaultBase() {
    companion object {
        const val EXTRA_NAME = "name"
        const val EXTRA_TYPE = "vtype"
        const val EXTRA_SLIDESHOW = "slideshow"
        private val decoder = Executors.newFixedThreadPool(2)
    }

    private lateinit var space: Space
    private lateinit var prefs: Lib.Prefs
    private lateinit var ref: String
    private lateinit var kinds: Set<Kind>
    private var items = mutableListOf<MediaItem>()
    private var favs: Set<String> = emptySet()
    private lateinit var pager: ViewPager2
    private lateinit var root: FrameLayout
    private lateinit var bar: TopBar
    private lateinit var bottom: LinearLayout
    private lateinit var star: ImageView
    private val main = Handler(Looper.getMainLooper())
    private var chrome = true
    private val inTrash get() = ref == Lib.TRASH

    // video
    private var player: MediaPlayer? = null
    private var playerFor: VideoPage? = null
    // slideshow
    private var sliding = false
    private val slideTick = Runnable { slideNext() }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (isFinishing) return
        styleBars(lightIcons = true)
        space = Session.cur()
        prefs = Lib.prefs(this, space)
        ref = intent.getStringExtra(GalleryActivity.EXTRA_REF) ?: Lib.UNSORTED
        kinds = kindsFrom(intent)
        val startName = intent.getStringExtra(EXTRA_NAME)

        pager = ViewPager2(this).apply {
            adapter = Pages()
            offscreenPageLimit = 1
            registerOnPageChangeCallback(object : ViewPager2.OnPageChangeCallback() {
                override fun onPageSelected(position: Int) = onPage(position)
            })
        }
        bar = TopBar(this, "", { finish() }, overMedia = true).apply {
            background = GradientDrawable(GradientDrawable.Orientation.TOP_BOTTOM, intArrayOf(0xB0000000.toInt(), 0))
        }
        star = bar.action(R.drawable.ic_star, "Favourite") { toggleFav() }
        bar.action(R.drawable.ic_more, "More") { moreMenu() }
        bottom = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
            background = GradientDrawable(GradientDrawable.Orientation.BOTTOM_TOP, intArrayOf(0xB0000000.toInt(), 0))
        }
        root = FrameLayout(this).apply { setBackgroundColor(Color.BLACK) }
        root.addView(pager, FrameLayout.LayoutParams(-1, -1))
        root.addView(bar, FrameLayout.LayoutParams(-1, -2, Gravity.TOP))
        root.addView(bottom, FrameLayout.LayoutParams(-1, -2, Gravity.BOTTOM))
        root.setOnApplyWindowInsetsListener { _, insets ->
            val b = insets.getInsetsIgnoringVisibility(WindowInsets.Type.systemBars() or WindowInsets.Type.displayCutout())
            bar.setPadding(dp(6) + b.left, dp(6) + b.top, dp(6) + b.right, dp(10))
            bottom.setPadding(dp(8) + b.left, dp(28), dp(8) + b.right, dp(10) + b.bottom)
            (pager.adapter as Pages).insetBottom = b.bottom
            insets
        }
        setContentView(root)
        buildBottom()

        // show the tapped item at once, then fill in the rest of the album around it
        val type = MediaType.of(intent.getStringExtra(EXTRA_TYPE))
        if (startName != null && !inTrash) Store.find(this, type, startName)?.let { items = mutableListOf(it); pager.adapter?.notifyDataSetChanged(); onPage(0) }
        load(startName, savedInstanceState == null && intent.getBooleanExtra(EXTRA_SLIDESHOW, false))
    }

    private fun load(keep: String?, startSlideshow: Boolean = false) {
        val ctx = applicationContext; val r = ref; val k = kinds; val s = space
        val by = prefs.mediaSort; val asc = prefs.mediaAsc
        val g = prefs.group.takeIf { it != Group.ALBUM || r == Lib.ALL || r == Lib.FAV } ?: Group.NONE
        val gAsc = prefs.groupAsc
        decoder.execute {
            // the same order as the grid, groups included
            val sorted = Lib.sort(Lib.items(ctx, r, k, s), by, asc)
            val list = if (g == Group.NONE) sorted else Lib.rows(ctx, sorted, g, gAsc, s).mapNotNull { (it as? Lib.Row.Cell)?.item }
            val f = Lib.favourites(ctx, s)
            main.post {
                if (isFinishing || isDestroyed) return@post
                if (list.isEmpty()) { finish(); return@post }
                val cur = keep ?: items.getOrNull(pager.currentItem)?.name
                items = list.toMutableList(); favs = f
                pager.adapter?.notifyDataSetChanged()
                val at = items.indexOfFirst { it.name == cur }.coerceAtLeast(0)
                pager.setCurrentItem(at, false)
                onPage(at)
                if (startSlideshow) slideshowSheet()
            }
        }
    }

    private fun current(): MediaItem? = items.getOrNull(pager.currentItem)

    private fun onPage(pos: Int) {
        val item = items.getOrNull(pos) ?: return
        bar.titleView.text = item.displayName
        val fav = Lib.key(item) in favs
        star.setImageResource(if (fav) R.drawable.ic_star_filled else R.drawable.ic_star)
        star.visibility = if (item.isPublic || inTrash) View.GONE else View.VISIBLE
        buildBottom()
        // videos: start the one on screen, stop any other
        stopVideo()
        if (item.type == MediaType.VIDEO) main.post { pageView(pos)?.let { (it as? VideoPage)?.activate() } }
        if (sliding) scheduleSlide(item)
    }

    private fun pageView(pos: Int): View? =
        ((pager.getChildAt(0) as? RecyclerView)?.findViewHolderForAdapterPosition(pos))?.itemView

    // ---------- chrome ----------

    private fun buildBottom() {
        bottom.removeAllViews()
        val item = current()
        fun act(icon: Int, label: String, on: () -> Unit) = bottom.addView(iconButton(icon, label, Color.WHITE) { on() },
            LinearLayout.LayoutParams(0, dp(48), 1f))
        if (inTrash) {
            act(R.drawable.ic_restore, "Restore") { restoreCurrent() }
            act(R.drawable.ic_delete, "Delete for good") { purgeCurrent() }
            act(R.drawable.ic_info, "Properties") { current()?.let { propertiesSheet(listOf(it), space) } }
            return
        }
        if (item?.type == MediaType.PHOTO) act(R.drawable.ic_wand, "Edit") { current()?.let { openEditor(this, it, EditorActivity.MODE_EDIT) } }
        act(R.drawable.ic_share, "Share") { pauseVideo(); current()?.let { shareItems(this, listOf(it)) } }
        if (item != null && Lib.canRotate(item)) act(R.drawable.ic_rotate, "Rotate") { rotateCurrent(90) }
        act(R.drawable.ic_delete, "Delete") { deleteCurrent() }
        act(R.drawable.ic_info, "Properties") { current()?.let { propertiesSheet(listOf(it), space) } }
    }

    private fun toggleChrome(show: Boolean = !chrome) {
        chrome = show
        val a = if (show) 1f else 0f
        bar.animate().alpha(a).setDuration(180).withEndAction { bar.visibility = if (show) View.VISIBLE else View.INVISIBLE }.start()
        bottom.animate().alpha(a).setDuration(180).withEndAction { bottom.visibility = if (show) View.VISIBLE else View.INVISIBLE }.start()
        if (show) { bar.visibility = View.VISIBLE; bottom.visibility = View.VISIBLE }
        window.decorView.windowInsetsController?.let { c ->
            if (show) c.show(WindowInsets.Type.systemBars()) else {
                c.hide(WindowInsets.Type.systemBars())
                c.systemBarsBehavior = android.view.WindowInsetsController.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
            }
        }
        (pageView(pager.currentItem) as? VideoPage)?.showControls(show)
    }

    // ---------- actions ----------

    private fun toggleFav() {
        val item = current() ?: return
        val on = Lib.key(item) !in favs
        favs = if (on) favs + Lib.key(item) else favs - Lib.key(item)
        star.setImageResource(if (on) R.drawable.ic_star_filled else R.drawable.ic_star)
        val ctx = applicationContext; val s = space
        decoder.execute { Lib.setFav(ctx, listOf(item), on, s) }
        AlbumsActivity.forget()
    }

    private fun moreMenu() {
        val item = current() ?: return
        pauseVideo()
        options(item.displayName, buildList {
            if (!inTrash) {
                if (item.type == MediaType.PHOTO) add("Make sticker" to { openEditor(this@ViewerActivity, item, EditorActivity.MODE_STICKER) })
                if (Lib.canRotate(item)) {
                    add("Rotate left" to { rotateCurrent(270) })
                    add("Rotate 180°" to { rotateCurrent(180) })
                }
                add("Rename" to { renameCurrent() })
                add("Move to…" to { moveCurrent() })
                add("Copy to…" to { copyCurrent() })
                add("Slideshow" to { slideshowSheet() })
                add("Open with…" to { openWith(item) })
                if (item.type == MediaType.VIDEO) {
                    add("Playback speed (${speedLabel(prefs.videoSpeed)})" to { speedMenu() })
                    add((if (prefs.videoLoop) "Stop looping" else "Loop video") to { prefs.videoLoop = !prefs.videoLoop; player?.isLooping = prefs.videoLoop })
                }
                if (!Lib.isVirtual(ref) || ref == Lib.UNSORTED || ref == Lib.PUBLIC)
                    add("Set as album cover" to { prefs.setCover(ref, item.name); AlbumsActivity.forget(); toast("Cover changed") })
            }
            add("Properties" to { propertiesSheet(listOf(item), space) })
        })
    }

    private fun openWith(item: MediaItem) {
        val uri = item.pub?.uri ?: VaultContentProvider.uriFor(this, item)
        val i = Intent(Intent.ACTION_VIEW).setDataAndType(uri, Store.mimeOf(item).let { if (it.contains('*')) (if (item.type == MediaType.VIDEO) "video/*" else "image/*") else it })
            .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        launchExternal(Intent.createChooser(i, null))
    }

    /** Runs [work] off the main thread, then reloads the album, keeping [keep] on screen if it's still there. */
    private fun bg(label: String?, keep: () -> String?, work: () -> String?) {
        val done: (String?) -> Unit = { msg -> AlbumsActivity.forget(); msg?.let { toast(it) }; load(keep()) }
        if (label != null) busy(label) { d -> val m = runCatching(work).getOrNull(); runOnUiThread { d(); done(m) } }
        else decoder.execute { val m = runCatching(work).getOrNull(); main.post { if (!isDestroyed) done(m) } }
    }

    /** The item after the current one (or before, at the end), to show once the current one leaves. */
    private fun neighbour(): String? = items.getOrNull(pager.currentItem + 1)?.name ?: items.getOrNull(pager.currentItem - 1)?.name

    private fun deleteCurrent() {
        val item = current() ?: return
        pauseVideo()
        confirm("Delete this ${if (item.type == MediaType.PHOTO) "photo" else "video"}?",
            if (item.isPublic) "Items in Public are deleted for good." else "It goes to the recycle bin for ${Lib.TRASH_DAYS} days.", "Delete") {
            val next = neighbour(); val ctx = applicationContext; val s = space
            bg(null, { next }) { Lib.trash(ctx, listOf(item), s); null }
        }
    }

    private fun restoreCurrent() {
        val item = current() ?: return
        val next = neighbour(); val ctx = applicationContext; val s = space
        bg(null, { next }) { Lib.restore(ctx, listOf(item), s); "Restored" }
    }

    private fun purgeCurrent() {
        val item = current() ?: return
        confirm("Delete for good?", "This can't be undone.", "Delete") {
            val next = neighbour(); val ctx = applicationContext; val s = space
            bg(null, { next }) { Lib.purge(ctx, listOf(item), s); null }
        }
    }

    private fun rotateCurrent(deg: Int) {
        val item = current() ?: return
        val ctx = applicationContext
        bg("Rotating…", { item.name }) { if (Lib.rotate(ctx, item, deg)) null else "Couldn't rotate this photo" }
    }

    private fun renameCurrent() {
        val item = current() ?: return
        prompt("Rename", item.displayName.substringBeforeLast('.', item.displayName)) { raw ->
            val ctx = applicationContext; val s = space
            var newName: String? = null
            bg(null, { newName ?: item.name }) { Lib.rename(ctx, item, raw, s)?.let { newName = it.name; null } ?: "That name can't be used" }
        }
    }

    private fun moveCurrent() {
        val item = current() ?: return
        pickAlbum("Move to", space, ref) { target ->
            val next = neighbour(); val ctx = applicationContext; val s = space
            val heavy = target == Lib.PUBLIC || item.isPublic
            bg(if (heavy) "Moving…" else null, { if (ref == Lib.ALL || ref == Lib.FAV) item.name else next }) {
                val n = Lib.moveTo(ctx, listOf(item), target, s); if (n == 1) "Moved to ${Lib.label(target)}" else "Couldn't move it"
            }
        }
    }

    private fun copyCurrent() {
        val item = current() ?: return
        pickAlbum("Copy to", space, null) { target ->
            val ctx = applicationContext; val s = space
            bg("Copying…", { item.name }) { if (Lib.copyTo(ctx, listOf(item), target, s) == 1) "Copied to ${Lib.label(target)}" else "Couldn't copy it" }
        }
    }

    // ---------- slideshow ----------

    private fun slideshowSheet() {
        val sheet = Sheet(this, "Slideshow")
        val secs = listOf(2, 4, 6, 10)
        val seg = Segmented(this, secs.map { "${it}s" }, secs.indexOf(prefs.slideSeconds).coerceAtLeast(1))
        sheet.add(monoLabel("Seconds per photo").apply { gravity = Gravity.CENTER }, 12)
        sheet.add(seg.view, 8)
        val toggles = listOf(
            "Include videos" to prefs.slideVideos,
            "Random order" to prefs.slideShuffle,
            "Loop" to prefs.slideLoop,
        ).map { it.first to booleanArrayOf(it.second) }
        toggles.forEach { (label, state) ->
            val row = text("", 15f, C.TEXT, W.SEMI, center = true).apply {
                minHeight = dp(46); setPadding(dp(12), dp(10), dp(12), dp(10))
            }
            fun paint() { row.text = (if (state[0]) "✓  " else "") + label; row.setTextColor(if (state[0]) C.ACCENT else C.TEXT2); row.ripple(dp(14).toFloat(), if (state[0]) C.ACCENT_SOFT else C.SURFACE) }
            row.setOnClickListener { state[0] = !state[0]; paint() }
            paint()
            sheet.add(row, 8)
        }
        sheet.button("Cancel").button("Start", primary = true) {
            prefs.slideSeconds = secs[seg.index]
            prefs.slideVideos = toggles[0].second[0]
            prefs.slideShuffle = toggles[1].second[0]
            prefs.slideLoop = toggles[2].second[0]
            startSlideshow()
        }.show()
    }

    private fun startSlideshow() {
        val cur = current() ?: return
        var list = items.toList()
        if (!prefs.slideVideos) list = list.filter { it.type == MediaType.PHOTO }
        if (list.isEmpty()) { toast("No photos to show"); return }
        if (prefs.slideShuffle) list = listOf(cur).filter { it in list } + (list - cur).shuffled()
        items = list.toMutableList()
        pager.adapter?.notifyDataSetChanged()
        val at = items.indexOf(cur).coerceAtLeast(0)
        pager.setCurrentItem(at, false)
        sliding = true
        window.addFlags(android.view.WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        toggleChrome(false)
        onPage(at)
    }

    private fun scheduleSlide(item: MediaItem) {
        main.removeCallbacks(slideTick)
        if (item.type == MediaType.PHOTO) main.postDelayed(slideTick, prefs.slideSeconds * 1000L)
        // videos advance when they finish (see VideoPage)
    }

    private fun slideNext() {
        if (!sliding) return
        val next = pager.currentItem + 1
        when {
            next < items.size -> pager.setCurrentItem(next, true)
            prefs.slideLoop -> pager.setCurrentItem(0, false)
            else -> { stopSlideshow(); toast("The slideshow ended") }
        }
    }

    private fun stopSlideshow() {
        if (!sliding) return
        sliding = false
        main.removeCallbacks(slideTick)
        window.clearFlags(android.view.WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        load(current()?.name)          // back to the album's normal order
        toggleChrome(true)
    }

    private fun onTap() { if (sliding) stopSlideshow() else toggleChrome() }

    // ---------- swipe down to close ----------

    private var downX = 0f
    private var downY = 0f
    private var closing = false
    private val slop by lazy { ViewConfiguration.get(this).scaledTouchSlop }

    override fun dispatchTouchEvent(e: MotionEvent): Boolean {
        when (e.actionMasked) {
            MotionEvent.ACTION_DOWN -> { downX = e.rawX; downY = e.rawY; closing = false }
            MotionEvent.ACTION_MOVE -> {
                val dy = e.rawY - downY; val dx = e.rawX - downX
                if (!closing && e.pointerCount == 1 && dy > slop * 2 && dy > abs(dx) * 2 && canSwipeClose()) {
                    closing = true
                    super.dispatchTouchEvent(MotionEvent.obtain(e).apply { action = MotionEvent.ACTION_CANCEL }.also { /* children let go */ })
                }
                if (closing) {
                    val t = dy.coerceAtLeast(0f)
                    pager.translationY = t
                    val f = (1f - t / (root.height * 0.7f)).coerceIn(0.2f, 1f)
                    pager.scaleX = 0.85f + 0.15f * f; pager.scaleY = pager.scaleX
                    root.background.alpha = (255 * f).toInt()
                    return true
                }
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> if (closing) {
                closing = false
                if (pager.translationY > root.height / 6f) finish()
                else {
                    pager.animate().translationY(0f).scaleX(1f).scaleY(1f).setDuration(180).start()
                    root.background.alpha = 255
                }
                return true
            }
        }
        return super.dispatchTouchEvent(e)
    }

    private fun canSwipeClose(): Boolean {
        val v = pageView(pager.currentItem)
        return v is DeepZoomView && v.currentZoom() <= 1.02f
    }

    override fun finish() {
        super.finish()
        @Suppress("DEPRECATION") overridePendingTransition(0, android.R.anim.fade_out)
    }

    // ---------- video ----------

    private fun stopVideo() {
        playerFor?.detach()
        player?.let { runCatching { it.stop() }; it.release() }
        player = null; playerFor = null
    }

    private fun pauseVideo() = runCatching { player?.pause(); playerFor?.refresh() }

    private fun speedLabel(s: Float) = if (s == s.toInt().toFloat()) "${s.toInt()}×" else "${s}×"

    private fun speedMenu() {
        val speeds = listOf(0.25f, 0.5f, 0.75f, 1f, 1.25f, 1.5f, 2f)
        radioSheet("Playback speed", speeds.map { speedLabel(it) }, speeds.indexOf(prefs.videoSpeed).coerceAtLeast(3)) { i, _ ->
            prefs.videoSpeed = speeds[i]
            player?.let { p -> runCatching { val was = p.isPlaying; p.playbackParams = p.playbackParams.setSpeed(speeds[i]); if (!was) p.pause() } }
        }
    }

    override fun onPause() {
        super.onPause()
        if (!::pager.isInitialized) return
        pauseVideo()
        main.removeCallbacks(slideTick)
    }

    override fun onRestart() {
        super.onRestart()
        if (isFinishing) return
        load(current()?.name)          // the editor may have saved a new photo
    }

    override fun onDestroy() {
        main.removeCallbacksAndMessages(null)
        stopVideo()
        super.onDestroy()
    }

    // ---------- pages ----------

    private inner class Holder(v: View) : RecyclerView.ViewHolder(v)

    private inner class Pages : RecyclerView.Adapter<Holder>() {
        var insetBottom = 0
        override fun getItemCount() = items.size
        override fun getItemViewType(position: Int) = if (items[position].type == MediaType.VIDEO) 1 else 0
        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int) = Holder(
            (if (viewType == 1) VideoPage(parent.context) else DeepZoomView(parent.context).apply { onTap = { this@ViewerActivity.onTap() } })
                .apply { layoutParams = ViewGroup.LayoutParams(-1, -1) },
        )
        override fun onBindViewHolder(h: Holder, position: Int) {
            val item = items[position]
            when (val v = h.itemView) {
                is DeepZoomView -> v.show(item)
                is VideoPage -> { v.bind(item); if (position == pager.currentItem) v.activate() }
            }
        }
        override fun onViewRecycled(h: Holder) {
            (h.itemView as? DeepZoomView)?.clear()
            (h.itemView as? VideoPage)?.let { if (it === playerFor) stopVideo() }
        }
    }

    /** A photo page: shows a screen-sized copy at once, and decodes just the visible part at full detail when zoomed in. */
    private inner class DeepZoomView(ctx: Context) : ZoomImageView(ctx) {
        private var item: MediaItem? = null
        private var region: BitmapRegionDecoder? = null
        private var fullW = 0; private var fullH = 0; private var orient = 0
        private var tile: Bitmap? = null
        private val tileRect = RectF()
        private var tileJob = 0
        private val refresh = Runnable { requestTile() }

        fun clear() {
            item = null; tileJob++
            tile = null
            runCatching { region?.recycle() }; region = null
            (drawable as? AnimatedImageDrawable)?.stop()
            setImageDrawable(null)
        }

        fun show(it: MediaItem) {
            clear()
            item = it
            Thumbs.cached(it)?.let { b -> setImageBitmap(b) }
            val ctx = context.applicationContext
            val job = tileJob
            val maxSide = (maxOf(resources.displayMetrics.widthPixels, resources.displayMetrics.heightPixels) * 1.5f).toInt().coerceAtMost(4096)
            decoder.execute {
                if (item !== it || job != tileJob) return@execute
                if (it.kind == Kind.GIF) {
                    val d = runCatching {
                        val src = it.pub?.let { p -> ImageDecoder.createSource(ctx.contentResolver, p.uri) } ?: ImageDecoder.createSource(ByteBuffer.wrap(Crypto.decryptBytes(it.file)))
                        ImageDecoder.decodeDrawable(src)
                    }.getOrNull()
                    main.post { if (item === it && d != null) { setImageDrawable(d); fit(); (d as? AnimatedImageDrawable)?.start() } }
                    return@execute
                }
                val bytes = if (it.isPublic) null else runCatching { Crypto.decryptBytes(it.file) }.getOrNull()
                fun open(): InputStream? = bytes?.inputStream() ?: it.pub?.let { p -> ctx.contentResolver.openInputStream(p.uri) }
                val bmp = runCatching {
                    val src = it.pub?.let { p -> ImageDecoder.createSource(ctx.contentResolver, p.uri) } ?: ImageDecoder.createSource(ByteBuffer.wrap(bytes!!))
                    ImageDecoder.decodeBitmap(src) { d, info, _ ->
                        val s = maxSide.toFloat() / maxOf(info.size.width, info.size.height)
                        if (s < 1f) d.setTargetSize((info.size.width * s).toInt().coerceAtLeast(1), (info.size.height * s).toInt().coerceAtLeast(1))
                    }
                }.getOrNull()
                // full size and orientation, for deep zoom
                val o = runCatching { open()?.use { s -> ExifInterface(s).getAttributeInt(ExifInterface.TAG_ORIENTATION, ExifInterface.ORIENTATION_NORMAL) } }.getOrNull() ?: 1
                val deg = when (o) { ExifInterface.ORIENTATION_ROTATE_90 -> 90; ExifInterface.ORIENTATION_ROTATE_180 -> 180; ExifInterface.ORIENTATION_ROTATE_270 -> 270; ExifInterface.ORIENTATION_NORMAL, ExifInterface.ORIENTATION_UNDEFINED -> 0; else -> -1 }
                val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
                runCatching { open()?.use { s -> BitmapFactory.decodeStream(s, null, bounds) } }
                val rd = if (deg >= 0 && bmp != null && maxOf(bounds.outWidth, bounds.outHeight) > maxOf(bmp.width, bmp.height) * 1.2f)
                    runCatching { open()?.use { s -> BitmapRegionDecoder.newInstance(s) } }.getOrNull() else null
                main.post {
                    if (item !== it) { rd?.recycle(); return@post }
                    if (bmp != null) setImageBitmap(bmp)
                    region = rd; orient = deg
                    if (deg == 90 || deg == 270) { fullW = bounds.outHeight; fullH = bounds.outWidth } else { fullW = bounds.outWidth; fullH = bounds.outHeight }
                }
            }
        }

        override fun setImageMatrix(matrix: Matrix?) {
            super.setImageMatrix(matrix)
            removeCallbacks(refresh)
            if (region != null) postDelayed(refresh, 120)
        }

        /** Decodes the visible part of the photo at the detail the zoom needs. */
        private fun requestTile() {
            val rd = region ?: return
            val d = drawable ?: return
            val bw = d.intrinsicWidth; val bh = d.intrinsicHeight
            if (bw <= 0 || fullW <= 0) return
            val v = FloatArray(9); imageMatrix.getValues(v)
            val sx = v[Matrix.MSCALE_X]
            val ratio = fullW.toFloat() / bw
            if (sx <= 1.05f) { if (tile != null) { tile = null; invalidate() }; return }
            val inv = Matrix(); if (!imageMatrix.invert(inv)) return
            val vis = RectF(0f, 0f, width.toFloat(), height.toFloat()); inv.mapRect(vis)
            if (!vis.intersect(0f, 0f, bw.toFloat(), bh.toFloat())) return
            val o = RectF(vis.left * ratio, vis.top * ratio, vis.right * ratio, vis.bottom * ratio)    // in full, upright pixels
            var sample = 1
            while (sample * 2 <= ratio / sx) sample *= 2
            val rawW = if (orient == 90 || orient == 270) fullH else fullW
            val rawH = if (orient == 90 || orient == 270) fullW else fullH
            val raw = when (orient) {
                90 -> Rect(o.top.toInt(), (rawH - o.right).toInt(), o.bottom.toInt(), (rawH - o.left).toInt())
                180 -> Rect((rawW - o.right).toInt(), (rawH - o.bottom).toInt(), (rawW - o.left).toInt(), (rawH - o.top).toInt())
                270 -> Rect((rawW - o.bottom).toInt(), o.left.toInt(), (rawW - o.top).toInt(), o.right.toInt())
                else -> Rect(o.left.toInt(), o.top.toInt(), o.right.toInt(), o.bottom.toInt())
            }
            if (!raw.intersect(0, 0, rawW, rawH) || raw.isEmpty) return
            val job = ++tileJob
            val deg = orient
            decoder.execute {
                if (job != tileJob) return@execute
                val b = runCatching {
                    synchronized(rd) { rd.decodeRegion(raw, BitmapFactory.Options().apply { inSampleSize = sample }) }
                }.getOrNull() ?: return@execute
                val up = if (deg == 0) b else Bitmap.createBitmap(b, 0, 0, b.width, b.height, Matrix().apply { postRotate(deg.toFloat()) }, true)
                main.post {
                    if (job != tileJob) return@post
                    tile = up
                    tileRect.set(o.left, o.top, o.left + (o.width()), o.top + (o.height()))
                    invalidate()
                }
            }
        }

        override fun onDraw(canvas: Canvas) {
            super.onDraw(canvas)
            val t = tile ?: return
            val d = drawable ?: return
            val ratio = fullW.toFloat() / d.intrinsicWidth
            canvas.save()
            canvas.concat(imageMatrix)
            canvas.scale(1f / ratio, 1f / ratio)
            canvas.drawBitmap(t, null, tileRect, null)
            canvas.restore()
        }
    }

    /** A video page: thumbnail until it's on screen, then the player with its own controls and gestures. */
    private inner class VideoPage(ctx: Context) : FrameLayout(ctx), TextureView.SurfaceTextureListener {
        private var item: MediaItem? = null
        private val poster = ImageView(ctx).apply { scaleType = ImageView.ScaleType.FIT_CENTER }
        private val texture = TextureView(ctx).apply { surfaceTextureListener = this@VideoPage; alpha = 0f }
        private var surface: Surface? = null
        private var wantPlay = false
        private var prepared = false
        private val bigPlay = ImageView(ctx).apply {
            setImageResource(R.drawable.ic_play); imageTintList = ColorStateList.valueOf(Color.WHITE)
            val p = ctx.dp(18); setPadding(p, p, p, p)
            background = rounded(C.SCRIM, ctx.dp(32).toFloat())
            setOnClickListener { playPause() }
        }
        private val controls = LinearLayout(ctx).apply {
            orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL
            setPadding(ctx.dp(12), 0, ctx.dp(12), 0)
        }
        private val playBtn = ctx.iconButton(R.drawable.ic_pause, "Play or pause", Color.WHITE) { playPause() }
        private val pos = ctx.text("0:00", 12f, Color.WHITE, W.MONO)
        private val dur = ctx.text("0:00", 12f, Color.WHITE, W.MONO)
        private val seek = SeekBar(ctx).apply {
            progressTintList = ColorStateList.valueOf(C.ACCENT); thumbTintList = ColorStateList.valueOf(C.ACCENT)
            progressBackgroundTintList = ColorStateList.valueOf(0x66FFFFFF)
            setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(sb: SeekBar, p: Int, fromUser: Boolean) { if (fromUser && prepared) { player?.seekTo(p.toLong(), MediaPlayer.SEEK_CLOSEST); pos.text = Thumbs.formatDuration(p.toLong()) } }
                override fun onStartTrackingTouch(sb: SeekBar) {}
                override fun onStopTrackingTouch(sb: SeekBar) {}
            })
        }
        private val hint = ctx.text("", 15f, Color.WHITE, W.BOLD, center = true).apply {
            setPadding(ctx.dp(16), ctx.dp(10), ctx.dp(16), ctx.dp(10)); background = rounded(C.SCRIM, ctx.dp(18).toFloat()); visibility = GONE
        }
        private val ticker = object : Runnable {
            override fun run() {
                val p = player ?: return
                if (playerFor !== this@VideoPage || !prepared) return
                seek.progress = p.currentPosition; pos.text = Thumbs.formatDuration(p.currentPosition.toLong())
                postDelayed(this, 250)
            }
        }
        private var gestureMode = 0      // 1 = brightness, 2 = volume
        private var startVal = 0f
        private var gStartY = 0f
        private var gStartX = 0f
        private val audio = ctx.getSystemService(Context.AUDIO_SERVICE) as AudioManager

        init {
            addView(poster, LayoutParams(-1, -1))
            addView(texture, LayoutParams(-1, -1, Gravity.CENTER))
            addView(bigPlay, LayoutParams(ctx.dp(64), ctx.dp(64), Gravity.CENTER))
            addView(hint, LayoutParams(-2, -2, Gravity.CENTER))
            controls.addView(playBtn)
            controls.addView(pos, LinearLayout.LayoutParams(-2, -2).apply { leftMargin = ctx.dp(4) })
            controls.addView(seek, LinearLayout.LayoutParams(0, -2, 1f))
            controls.addView(dur)
            addView(controls, LayoutParams(-1, ctx.dp(48), Gravity.BOTTOM))
            val g = GestureDetector(ctx, object : GestureDetector.SimpleOnGestureListener() {
                override fun onSingleTapConfirmed(e: MotionEvent): Boolean { onTap(); return true }
                override fun onDoubleTap(e: MotionEvent): Boolean {
                    val p = player ?: return false
                    if (!prepared) return false
                    val fwd = e.x > width / 2f
                    p.seekTo(((p.currentPosition + if (fwd) 10_000 else -10_000).coerceIn(0, p.duration)).toLong(), MediaPlayer.SEEK_CLOSEST)
                    flash(if (fwd) "+10 s" else "−10 s")
                    return true
                }
            })
            setOnTouchListener { _, e ->
                g.onTouchEvent(e)
                verticalGesture(e)
                true
            }
        }

        private fun verticalGesture(e: MotionEvent) {
            when (e.actionMasked) {
                MotionEvent.ACTION_DOWN -> { gestureMode = 0; gStartY = e.y; gStartX = e.x }
                MotionEvent.ACTION_MOVE -> {
                    val dy = gStartY - e.y
                    if (gestureMode == 0 && abs(dy) > slop * 2 && abs(dy) > abs(e.x - gStartX) * 1.5f) {
                        gestureMode = if (e.x < width / 2f) 1 else 2
                        parent?.requestDisallowInterceptTouchEvent(true)
                        startVal = if (gestureMode == 1) window.attributes.screenBrightness.let { if (it < 0) 0.5f else it }
                        else audio.getStreamVolume(AudioManager.STREAM_MUSIC).toFloat() / audio.getStreamMaxVolume(AudioManager.STREAM_MUSIC)
                    }
                    if (gestureMode != 0) {
                        val v = (startVal + dy / (height * 0.7f)).coerceIn(0f, 1f)
                        if (gestureMode == 1) {
                            window.attributes = window.attributes.apply { screenBrightness = v.coerceAtLeast(0.01f) }
                            flash("Brightness ${(v * 100).toInt()}%")
                        } else {
                            val max = audio.getStreamMaxVolume(AudioManager.STREAM_MUSIC)
                            audio.setStreamVolume(AudioManager.STREAM_MUSIC, (v * max).toInt(), 0)
                            flash("Volume ${(v * 100).toInt()}%")
                        }
                    }
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> { gestureMode = 0 }
            }
        }

        private val hideHint = Runnable { hint.visibility = GONE }
        private fun flash(s: String) { hint.text = s; hint.visibility = VISIBLE; removeCallbacks(hideHint); postDelayed(hideHint, 700) }

        fun bind(it: MediaItem) {
            item = it; prepared = false; wantPlay = false
            texture.alpha = 0f; poster.visibility = VISIBLE
            poster.setImageBitmap(Thumbs.cached(it))
            if (Thumbs.cached(it) == null) Thumbs.load(poster, it)
            seek.progress = 0; pos.text = "0:00"; dur.text = ""
            refresh()
            showControls(chrome)
        }

        fun showControls(on: Boolean) {
            val v = if (on) VISIBLE else INVISIBLE
            controls.visibility = v
            (controls.layoutParams as LayoutParams).bottomMargin = dp(64) + (pager.adapter as Pages).insetBottom
            controls.requestLayout()
        }

        fun refresh() {
            val playing = playerFor === this && player?.isPlaying == true
            bigPlay.visibility = if (playing) GONE else VISIBLE
            playBtn.setImageResource(if (playing) R.drawable.ic_pause else R.drawable.ic_play)
        }

        /** Called when this page becomes the one on screen. */
        fun activate() {
            wantPlay = true
            if (surface != null) startPlayer()
        }

        fun detach() { prepared = false; removeCallbacks(ticker); texture.alpha = 0f; poster.visibility = VISIBLE; refresh() }

        private fun startPlayer() {
            val it = item ?: return
            if (playerFor === this) return
            stopVideo()
            val mp = MediaPlayer()
            player = mp; playerFor = this
            runCatching {
                val p = it.pub
                if (p != null) mp.setDataSource(context, p.uri) else mp.setDataSource(Crypto.dataSource(it.file))
                mp.setSurface(surface)
                mp.isLooping = prefs.videoLoop && !sliding
                mp.setOnPreparedListener { m ->
                    if (playerFor !== this) return@setOnPreparedListener
                    prepared = true
                    fitVideo(m.videoWidth, m.videoHeight)
                    seek.max = m.duration; dur.text = Thumbs.formatDuration(m.duration.toLong())
                    runCatching { if (prefs.videoSpeed != 1f) m.playbackParams = m.playbackParams.setSpeed(prefs.videoSpeed) }
                    m.start()
                    texture.animate().alpha(1f).setDuration(120).withEndAction { poster.visibility = INVISIBLE }.start()
                    refresh(); post(ticker)
                }
                mp.setOnCompletionListener { refresh(); if (sliding) slideNext() }
                mp.setOnErrorListener { _, _, _ -> toast("Can't play this video"); true }
                mp.prepareAsync()
            }.onFailure { toast("Can't play this video") }
        }

        private fun fitVideo(w: Int, h: Int) {
            if (w <= 0 || h <= 0 || width == 0) return
            val s = minOf(width.toFloat() / w, height.toFloat() / h)
            texture.layoutParams = LayoutParams((w * s).toInt(), (h * s).toInt(), Gravity.CENTER)
        }

        private fun playPause() {
            val p = player
            if (p == null || playerFor !== this) { activate(); return }
            if (!prepared) return
            if (p.isPlaying) p.pause() else { p.start(); post(ticker) }
            refresh()
        }

        override fun onSurfaceTextureAvailable(st: SurfaceTexture, w: Int, h: Int) {
            surface = Surface(st)
            if (wantPlay) startPlayer()
        }
        override fun onSurfaceTextureSizeChanged(st: SurfaceTexture, w: Int, h: Int) {}
        override fun onSurfaceTextureUpdated(st: SurfaceTexture) {}
        override fun onSurfaceTextureDestroyed(st: SurfaceTexture): Boolean {
            if (playerFor === this) stopVideo()
            surface?.release(); surface = null
            return true
        }
    }
}
