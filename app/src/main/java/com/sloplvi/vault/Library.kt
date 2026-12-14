package com.sloplvi.vault

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.ImageDecoder
import android.graphics.Matrix
import android.media.ExifInterface
import android.media.MediaMetadataRetriever
import android.provider.DocumentsContract
import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.ByteBuffer
import java.text.DateFormat
import java.util.Calendar
import java.util.Date
import java.util.Locale

/** What a file is, for filtering (Fossify-style: images, videos, GIFs). */
enum class Kind(val label: String) { IMAGE("Images"), VIDEO("Videos"), GIF("GIFs") }

val MediaItem.kind: Kind
    get() = when {
        type == MediaType.VIDEO -> Kind.VIDEO
        displayName.endsWith(".gif", ignoreCase = true) -> Kind.GIF
        else -> Kind.IMAGE
    }

/** Bytes of the original file, without touching its contents (CTR adds a fixed 21-byte header). */
val MediaItem.size: Long get() = pub?.size ?: (file.length() - 21).coerceAtLeast(0)

val MediaItem.ext: String get() = displayName.substringAfterLast('.', "").lowercase(Locale.ROOT)

enum class SortBy(val label: String) { NAME("Name"), SIZE("Size"), MODIFIED("Date"), COUNT("Number of items") }
enum class Group(val label: String) { NONE("Don't group"), DAY("Day"), MONTH("Month"), TYPE("File type"), EXTENSION("Extension"), ALBUM("Album") }

/**
 * The gallery's library: albums that hold photos and videos together, plus the virtual albums
 * (Unsorted, Public, Favourites, Recycle bin, All). Listing only reads file names and sizes —
 * nothing is decrypted to build a list, so it stays fast however big the vault gets.
 */
object Lib {
    const val UNSORTED = "\u0001unsorted"
    const val PUBLIC = Store.PUBLIC_ALBUM
    const val FAV = "\u0001fav"
    const val TRASH = "\u0001trash"
    const val ALL = "\u0001all"
    const val TRASH_DAYS = 30

    fun isVirtual(ref: String) = ref.startsWith('\u0001')
    /** The real album folder for [ref], or null for Unsorted. */
    fun folderOf(ref: String): String? = if (ref == UNSORTED) null else ref
    fun refOf(album: String?): String = album ?: UNSORTED
    fun label(ref: String) = when (ref) {
        UNSORTED -> "Unsorted"; PUBLIC -> "Public"; FAV -> "Favourites"; TRASH -> "Recycle bin"; ALL -> "All media"; else -> ref
    }

    // ---------- settings (per vault) ----------

    private fun prefs(ctx: Context) = ctx.getSharedPreferences("gallery", Context.MODE_PRIVATE)
    private fun k(name: String, s: Space) = name + s.key

    class Prefs(ctx: Context, private val s: Space) {
        private val p = prefs(ctx)
        var albumSort: SortBy
            get() = runCatching { SortBy.valueOf(p.getString(k("a_sort", s), null)!!) }.getOrDefault(SortBy.MODIFIED)
            set(v) = p.edit().putString(k("a_sort", s), v.name).apply()
        var albumAsc: Boolean
            get() = p.getBoolean(k("a_asc", s), false)
            set(v) = p.edit().putBoolean(k("a_asc", s), v).apply()
        var mediaSort: SortBy
            get() = runCatching { SortBy.valueOf(p.getString(k("m_sort", s), null)!!) }.getOrDefault(SortBy.MODIFIED)
            set(v) = p.edit().putString(k("m_sort", s), v.name).apply()
        var mediaAsc: Boolean
            get() = p.getBoolean(k("m_asc", s), false)
            set(v) = p.edit().putBoolean(k("m_asc", s), v).apply()
        var group: Group
            get() = runCatching { Group.valueOf(p.getString(k("group", s), null)!!) }.getOrDefault(Group.NONE)
            set(v) = p.edit().putString(k("group", s), v.name).apply()
        var groupAsc: Boolean
            get() = p.getBoolean(k("g_asc", s), false)
            set(v) = p.edit().putBoolean(k("g_asc", s), v).apply()
        var albumList: Boolean
            get() = p.getBoolean(k("a_list", s), false)
            set(v) = p.edit().putBoolean(k("a_list", s), v).apply()
        var mediaList: Boolean
            get() = p.getBoolean(k("m_list", s), false)
            set(v) = p.edit().putBoolean(k("m_list", s), v).apply()
        var albumCols: Int
            get() = p.getInt(k("a_cols", s), 3)
            set(v) = p.edit().putInt(k("a_cols", s), v).apply()
        var mediaCols: Int
            get() = p.getInt(k("m_cols", s), 4)
            set(v) = p.edit().putInt(k("m_cols", s), v).apply()
        var showAll: Boolean
            get() = p.getBoolean(k("show_all", s), false)
            set(v) = p.edit().putBoolean(k("show_all", s), v).apply()
        var showNames: Boolean
            get() = p.getBoolean(k("names", s), false)
            set(v) = p.edit().putBoolean(k("names", s), v).apply()
        var pinned: Set<String>
            get() = p.getStringSet(k("pins", s), emptySet())!!
            set(v) = p.edit().putStringSet(k("pins", s), v).apply()
        fun cover(ref: String): String? = p.getString(k("cover_$ref", s), null)
        fun setCover(ref: String, name: String?) = p.edit().apply {
            if (name == null) remove(k("cover_$ref", s)) else putString(k("cover_$ref", s), name)
        }.apply()
        var slideSeconds: Int
            get() = p.getInt(k("slide_s", s), 4)
            set(v) = p.edit().putInt(k("slide_s", s), v).apply()
        var slideVideos: Boolean
            get() = p.getBoolean(k("slide_v", s), false)
            set(v) = p.edit().putBoolean(k("slide_v", s), v).apply()
        var slideShuffle: Boolean
            get() = p.getBoolean(k("slide_r", s), false)
            set(v) = p.edit().putBoolean(k("slide_r", s), v).apply()
        var slideLoop: Boolean
            get() = p.getBoolean(k("slide_l", s), true)
            set(v) = p.edit().putBoolean(k("slide_l", s), v).apply()
        var videoSpeed: Float
            get() = p.getFloat(k("v_speed", s), 1f)
            set(v) = p.edit().putFloat(k("v_speed", s), v).apply()
        var videoLoop: Boolean
            get() = p.getBoolean(k("v_loop", s), false)
            set(v) = p.edit().putBoolean(k("v_loop", s), v).apply()
    }

    fun prefs(ctx: Context, s: Space = Session.cur()) = Prefs(ctx, s)

    // ---------- albums ----------

    /** User album names, from both the Photos and Videos folders. */
    fun albumNames(ctx: Context, s: Space): List<String> =
        MediaType.entries.flatMap { t -> Store.albumDirs(ctx, t, s).map { it.name } }.distinct()

    data class Album(val ref: String, val count: Int, val size: Long, val newest: Long, val cover: MediaItem?, val pinned: Boolean) {
        val name get() = label(ref)
    }

    /** Every album with its cover, count and size, for the albums screen. */
    fun albums(ctx: Context, kinds: Set<Kind>, sort: SortBy, asc: Boolean, s: Space): List<Album> {
        purgeOldTrash(ctx, s)
        val pr = prefs(ctx, s)
        val pins = pr.pinned
        val refs = albumNames(ctx, s) + UNSORTED + listOfNotNull(PUBLIC.takeIf { AutoImport.publicOn(ctx, s) }) + FAV
        val built = refs.mapNotNull { ref ->
            val items = items(ctx, ref, kinds, s)
            // a brand-new (truly empty) user album still shows; otherwise albums with nothing to show are hidden
            if (items.isEmpty() && (isVirtual(ref) || !isEmptyAlbum(ctx, ref, s))) return@mapNotNull null
            val newest = items.maxOfOrNull { it.modified } ?: File(Store.dir(ctx, MediaType.PHOTO, s), ref).lastModified()
            val custom = pr.cover(ref)?.let { c -> items.firstOrNull { it.name == c } }
            Album(ref, items.size, items.sumOf { it.size }, newest, custom ?: items.maxByOrNull { it.modified }, ref in pins)
        }
        val cmp: Comparator<Album> = when (sort) {
            SortBy.NAME -> Comparator { a, b -> natural(a.name, b.name) }
            SortBy.SIZE -> compareBy { it.size }
            SortBy.COUNT -> compareBy { it.count }
            SortBy.MODIFIED -> compareBy { it.newest }
        }
        val sorted = built.sortedWith(if (asc) cmp else cmp.reversed())
        // pinned albums first; the recycle bin always last
        val bin = trashItems(ctx, s).filter { it.kind in kinds }
        val trash = if (bin.isEmpty()) emptyList() else listOf(Album(TRASH, bin.size, bin.sumOf { it.size }, 0, bin.maxByOrNull { it.modified }, false))
        return sorted.filter { it.pinned } + sorted.filterNot { it.pinned } + trash
    }

    private fun isEmptyAlbum(ctx: Context, ref: String, s: Space) =
        MediaType.entries.all { t -> Store.mediaFiles(File(Store.dir(ctx, t, s), ref)).isEmpty() }

    /** The items in [ref], unsorted. */
    fun items(ctx: Context, ref: String, kinds: Set<Kind>, s: Space): List<MediaItem> {
        val all = when (ref) {
            PUBLIC -> AutoImport.listPublicAll(ctx, s)
            FAV -> favourites(ctx, s).let { fav -> vaultAll(ctx, s).filter { key(it) in fav } }
            TRASH -> trashItems(ctx, s)
            ALL -> vaultAll(ctx, s) + (if (AutoImport.publicOn(ctx, s)) AutoImport.listPublicAll(ctx, s) else emptyList())
            else -> MediaType.entries.flatMap { t ->
                val d = folderOf(ref)?.let { File(Store.dir(ctx, t, s), it) } ?: Store.dir(ctx, t, s)
                Store.mediaFiles(d).map { MediaItem(t, it) }
            }
        }
        return if (kinds.size == Kind.entries.size) all else all.filter { it.kind in kinds }
    }

    private fun vaultAll(ctx: Context, s: Space): List<MediaItem> = MediaType.entries.flatMap { t ->
        (Store.mediaFiles(Store.dir(ctx, t, s)) + Store.albumDirs(ctx, t, s).flatMap { Store.mediaFiles(it) }).map { MediaItem(t, it) }
    }

    fun sort(items: List<MediaItem>, by: SortBy, asc: Boolean): List<MediaItem> {
        val cmp: Comparator<MediaItem> = when (by) {
            SortBy.NAME -> Comparator { a, b -> natural(a.displayName, b.displayName) }
            SortBy.SIZE -> compareBy { it.size }
            else -> compareBy { it.modified }
        }
        return items.sortedWith(if (asc) cmp else cmp.reversed())
    }

    /** Which album an item lives in, as a ref. */
    fun refOf(ctx: Context, item: MediaItem): String =
        if (item.file.parentFile?.name == ".trash_${item.type.dir}") TRASH else refOf(Store.albumOf(ctx, item))

    /** Natural order: "img2" before "img10". */
    fun natural(a: String, b: String): Int {
        var i = 0; var j = 0
        while (i < a.length && j < b.length) {
            val ca = a[i]; val cb = b[j]
            if (ca.isDigit() && cb.isDigit()) {
                var ei = i; while (ei < a.length && a[ei].isDigit()) ei++
                var ej = j; while (ej < b.length && b[ej].isDigit()) ej++
                val na = a.substring(i, ei).trimStart('0'); val nb = b.substring(j, ej).trimStart('0')
                if (na.length != nb.length) return na.length - nb.length
                val c = na.compareTo(nb); if (c != 0) return c
                i = ei; j = ej
            } else {
                val c = ca.lowercaseChar().compareTo(cb.lowercaseChar()); if (c != 0) return c
                i++; j++
            }
        }
        return (a.length - i) - (b.length - j)
    }

    // ---------- grouping ----------

    sealed class Row {
        data class Header(val title: String, val count: Int) : Row()
        data class Cell(val item: MediaItem) : Row()
    }

    fun rows(ctx: Context, items: List<MediaItem>, by: Group, asc: Boolean, s: Space): List<Row> {
        if (by == Group.NONE) return items.map { Row.Cell(it) }
        val cal = Calendar.getInstance()
        fun dayKey(t: Long): Long { cal.timeInMillis = t; cal.set(Calendar.HOUR_OF_DAY, 0); cal.set(Calendar.MINUTE, 0); cal.set(Calendar.SECOND, 0); cal.set(Calendar.MILLISECOND, 0); return cal.timeInMillis }
        fun monthKey(t: Long): Long { cal.timeInMillis = dayKey(t); cal.set(Calendar.DAY_OF_MONTH, 1); return cal.timeInMillis }
        val keyed: Map<String, List<MediaItem>> = when (by) {
            Group.DAY -> items.groupBy { "%015d".format(dayKey(it.modified)) }
            Group.MONTH -> items.groupBy { "%015d".format(monthKey(it.modified)) }
            Group.TYPE -> items.groupBy { it.kind.label }
            Group.EXTENSION -> items.groupBy { it.ext.uppercase(Locale.ROOT).ifEmpty { "Other" } }
            Group.ALBUM -> items.groupBy { label(refOf(ctx, it)) }
            Group.NONE -> emptyMap()
        }
        val today = dayKey(System.currentTimeMillis())
        val order = keyed.keys.sortedWith { a, b -> if (by == Group.DAY || by == Group.MONTH) a.compareTo(b) else natural(a, b) }
        val keys = if (asc) order else order.reversed()
        val out = ArrayList<Row>(items.size + keys.size)
        for (key in keys) {
            val list = keyed.getValue(key)
            val title = when (by) {
                Group.DAY -> key.toLong().let { d ->
                    when (d) {
                        today -> "Today"
                        dayKey(today - 1) -> "Yesterday"
                        else -> DateFormat.getDateInstance(DateFormat.FULL).format(Date(d))
                    }
                }
                Group.MONTH -> java.text.SimpleDateFormat("LLLL yyyy", Locale.getDefault()).format(Date(key.toLong()))
                else -> key
            }
            out.add(Row.Header(title, list.size))
            list.forEach { out.add(Row.Cell(it)) }
        }
        return out
    }

    // ---------- favourites (stored encrypted) ----------

    private val favCache = HashMap<Space, MutableSet<String>>()
    private fun metaDir(ctx: Context, s: Space) = File(Store.root(ctx, s), ".meta").apply { mkdirs() }
    fun key(item: MediaItem) = "${item.type.name}/${item.name}"

    fun favourites(ctx: Context, s: Space): Set<String> = synchronized(favCache) {
        favCache.getOrPut(s) {
            val f = File(metaDir(ctx, s), "fav")
            if (!f.exists()) HashSet() else runCatching { Crypto.decryptText(f).lines().filter { it.isNotBlank() }.toHashSet() }.getOrDefault(HashSet())
        }.toSet()
    }

    fun isFav(ctx: Context, item: MediaItem, s: Space) = key(item) in favourites(ctx, s)

    fun setFav(ctx: Context, items: List<MediaItem>, on: Boolean, s: Space) = synchronized(favCache) {
        favourites(ctx, s)
        val set = favCache.getValue(s)
        items.filterNot { it.isPublic }.forEach { if (on) set.add(key(it)) else set.remove(key(it)) }
        Crypto.encryptText(File(metaDir(ctx, s), "fav"), set.joinToString("\n"))
    }

    private fun renameFav(ctx: Context, old: String, new: String, s: Space) = synchronized(favCache) {
        val set = favourites(ctx, s).let { favCache.getValue(s) }
        if (set.remove(old)) { set.add(new); Crypto.encryptText(File(metaDir(ctx, s), "fav"), set.joinToString("\n")) }
    }

    fun clearMemory() = synchronized(favCache) { favCache.clear() }

    // ---------- recycle bin ----------
    // Deleted items move to .trash_photos / .trash_videos (still encrypted). A small encrypted index
    // remembers where each came from and when, so it can be restored or cleared after 30 days.

    private fun trashDir(ctx: Context, t: MediaType, s: Space) = File(Store.root(ctx, s), ".trash_${t.dir}").apply { mkdirs() }
    private fun trashIndex(ctx: Context, s: Space) = File(metaDir(ctx, s), "trash")

    private fun readIndex(ctx: Context, s: Space): MutableMap<String, Pair<String, Long>> {
        val f = trashIndex(ctx, s)
        if (!f.exists()) return HashMap()
        return runCatching {
            Crypto.decryptText(f).lines().mapNotNull { l ->
                val p = l.split('\t'); if (p.size < 3) null else p[0] to (p[1] to (p[2].toLongOrNull() ?: 0L))
            }.toMap(HashMap())
        }.getOrDefault(HashMap())
    }

    private fun writeIndex(ctx: Context, s: Space, m: Map<String, Pair<String, Long>>) =
        Crypto.encryptText(trashIndex(ctx, s), m.entries.joinToString("\n") { "${it.key}\t${it.value.first}\t${it.value.second}" })

    fun trashItems(ctx: Context, s: Space): List<MediaItem> = MediaType.entries.flatMap { t ->
        Store.mediaFiles(trashDir(ctx, t, s)).map { MediaItem(t, it) }
    }

    /** Days left for every binned item, read in one go (for the recycle bin's grid). */
    fun daysLeftAll(ctx: Context, s: Space): Map<String, Int> {
        val idx = readIndex(ctx, s)
        val now = System.currentTimeMillis()
        return trashItems(ctx, s).associate { item ->
            val at = idx[key(item)]?.second ?: item.file.lastModified()
            key(item) to (TRASH_DAYS - ((now - at) / 86_400_000L)).toInt().coerceAtLeast(0)
        }
    }

    /** Days left before a binned item is cleared for good. */
    fun daysLeft(ctx: Context, item: MediaItem, s: Space): Int {
        val at = readIndex(ctx, s)[key(item)]?.second ?: item.file.lastModified()
        return (TRASH_DAYS - ((System.currentTimeMillis() - at) / 86_400_000L)).toInt().coerceAtLeast(0)
    }

    /** Moves vault items to the recycle bin. Public items are deleted outright (they aren't in the vault). */
    fun trash(ctx: Context, items: List<MediaItem>, s: Space): Int = synchronized(this) {
        val idx = readIndex(ctx, s)
        var n = 0
        for (item in items) {
            if (item.isPublic) { Store.delete(ctx, item); n++; continue }
            if (refOf(ctx, item) == TRASH) continue
            val dest = File(trashDir(ctx, item.type, s), item.file.name)
            val from = refOf(ctx, item)
            if (!dest.exists() && item.file.renameTo(dest)) {
                idx[key(item)] = from to System.currentTimeMillis()
                n++
            }
        }
        writeIndex(ctx, s, idx)
        n
    }

    fun restore(ctx: Context, items: List<MediaItem>, s: Space): Int = synchronized(this) {
        val idx = readIndex(ctx, s)
        var n = 0
        for (item in items) {
            val from = idx[key(item)]?.first ?: UNSORTED
            val folder = folderOf(from)?.takeIf { !isVirtual(it) }
            val dir = folder?.let { File(Store.dir(ctx, item.type, s), it).apply { mkdirs() } } ?: Store.dir(ctx, item.type, s)
            var dest = File(dir, item.file.name)
            if (dest.exists()) dest = File(dir, Store.newName(item.ext.ifEmpty { "bin" }))
            if (item.file.renameTo(dest)) { idx.remove(key(item)); n++ }
        }
        writeIndex(ctx, s, idx)
        n
    }

    /** Deletes for good. */
    fun purge(ctx: Context, items: List<MediaItem>, s: Space): Int = synchronized(this) {
        val idx = readIndex(ctx, s)
        val n = items.count { item ->
            Thumbs.forget(ctx, item)
            idx.remove(key(item))
            item.file.delete()
        }
        writeIndex(ctx, s, idx)
        setFav(ctx, items, false, s)
        n
    }

    private var lastPurge = 0L
    private fun purgeOldTrash(ctx: Context, s: Space) {
        if (System.currentTimeMillis() - lastPurge < 3_600_000L) return
        lastPurge = System.currentTimeMillis()
        val old = trashItems(ctx, s).filter { daysLeft(ctx, it, s) <= 0 }
        if (old.isNotEmpty()) purge(ctx, old, s)
    }

    // ---------- album management ----------

    fun createAlbum(ctx: Context, raw: String, s: Space): String? {
        val name = Store.safeTitle(raw).take(60).ifEmpty { return null }
        if (name in albumNames(ctx, s)) return null
        return name.takeIf { File(Store.dir(ctx, MediaType.PHOTO, s), name).mkdirs() }
    }

    fun renameAlbum(ctx: Context, old: String, raw: String, s: Space): String? {
        val name = Store.safeTitle(raw).take(60).ifEmpty { return null }
        if (name == old) return old
        if (name in albumNames(ctx, s)) return null
        var ok = true
        for (t in MediaType.entries) {
            val d = File(Store.dir(ctx, t, s), old)
            if (d.exists()) ok = d.renameTo(File(Store.dir(ctx, t, s), name)) && ok
        }
        val pr = prefs(ctx, s)
        if (old in pr.pinned) pr.pinned = pr.pinned - old + name
        pr.cover(old)?.let { pr.setCover(name, it); pr.setCover(old, null) }
        return name.takeIf { ok }
    }

    /** Deleting an album puts its items in the recycle bin (Fossify behaviour), then removes the folder. */
    fun deleteAlbum(ctx: Context, ref: String, s: Space): Int {
        if (ref == TRASH) { val all = trashItems(ctx, s); return purge(ctx, all, s) }
        val list = items(ctx, ref, Kind.entries.toSet(), s)
        val n = trash(ctx, list, s)
        if (!isVirtual(ref)) for (t in MediaType.entries) File(Store.dir(ctx, t, s), ref).delete()   // only if now empty
        val pr = prefs(ctx, s); pr.pinned = pr.pinned - ref; pr.setCover(ref, null)
        return n
    }

    // ---------- moving, copying, renaming, rotating ----------

    /** Moves items into album [ref] (Unsorted, a user album, or Public). Recycle-bin items are restored there. */
    fun moveTo(ctx: Context, items: List<MediaItem>, ref: String, s: Space): Int {
        val binned = items.filter { refOf(ctx, it) == TRASH }
        if (binned.isNotEmpty()) restore(ctx, binned, s)
        val fresh = items.map { if (it in binned) Store.find(ctx, it.type, it.file.name) ?: it else it }
        return Store.moveTo(ctx, fresh, folderOf(ref), s)
    }

    /** Copies items into [ref]; the originals stay where they are. */
    fun copyTo(ctx: Context, items: List<MediaItem>, ref: String, s: Space): Int = items.count { item ->
        runCatching {
            when {
                ref == PUBLIC -> !item.isPublic && AutoImport.decryptToPublic(ctx, item, s, keep = true)
                item.isPublic -> AutoImport.encryptFromPublic(ctx, item, folderOf(ref), s, keep = true)
                else -> {
                    val dir = folderOf(ref)?.let { File(Store.dir(ctx, item.type, s), it).apply { mkdirs() } } ?: Store.dir(ctx, item.type, s)
                    val dest = File(dir, Store.newName(item.ext.ifEmpty { "bin" }))
                    item.file.copyTo(dest)                       // still encrypted; nothing to decrypt
                    dest.setLastModified(item.file.lastModified())
                    true
                }
            }
        }.getOrDefault(false)
    }

    /** Renames an item, keeping its extension. Returns the renamed item, or null. */
    fun rename(ctx: Context, item: MediaItem, raw: String, s: Space): MediaItem? {
        val base = Store.safeTitle(raw.substringBeforeLast('.').ifEmpty { raw }).take(100).ifEmpty { return null }
        val name = if (item.ext.isEmpty()) base else "$base.${item.ext}"
        if (name == item.displayName) return item
        val p = item.pub
        if (p != null) {
            val uri = runCatching { DocumentsContract.renameDocument(ctx.contentResolver, p.uri, name) }.getOrNull() ?: return null
            Thumbs.forget(ctx, item)
            return MediaItem(item.type, File(name), p.copy(uri = uri, name = name))
        }
        if (name.startsWith(Store.PUB)) return null
        val dest = File(item.file.parentFile, name)
        if (dest.exists() || Store.find(ctx, item.type, name) != null) return null      // names must stay unique
        if (!item.file.renameTo(dest)) return null
        Thumbs.forget(ctx, item)
        renameFav(ctx, key(item), "${item.type.name}/$name", s)
        return MediaItem(item.type, dest)
    }

    enum class BatchMode(val label: String) { PREPEND("Add to start"), APPEND("Add to end"), PATTERN("New name + number") }

    /** The new name (without extension) batch rename would give item number [i] (0-based). */
    fun batchName(item: MediaItem, mode: BatchMode, text: String, i: Int, total: Int): String {
        val base = item.displayName.substringBeforeLast('.', item.displayName)
        return when (mode) {
            BatchMode.PREPEND -> text + base
            BatchMode.APPEND -> base + text
            BatchMode.PATTERN -> {
                val num = (i + 1).toString().padStart(total.toString().length, '0')
                if (text.contains("%n")) text.replace("%n", num) else "${text}_$num"
            }
        }
    }

    /** Renames many items at once. Returns how many were renamed (clashing names are skipped). */
    fun batchRename(ctx: Context, items: List<MediaItem>, mode: BatchMode, text: String, s: Space): Int =
        items.withIndex().count { (i, item) -> rename(ctx, item, batchName(item, mode, text, i, items.size), s) != null }

    fun canRotate(item: MediaItem) = item.type == MediaType.PHOTO && item.kind != Kind.GIF && !item.isPublic

    /** Rotates a photo by [deg] (90, 180, 270) and saves it back, encrypted. */
    fun rotate(ctx: Context, item: MediaItem, deg: Int): Boolean = runCatching {
        if (!canRotate(item)) return false
        val bytes = Crypto.decryptBytes(item.file)
        val bmp = ImageDecoder.decodeBitmap(ImageDecoder.createSource(ByteBuffer.wrap(bytes))) { d, _, _ ->
            d.allocator = ImageDecoder.ALLOCATOR_SOFTWARE
        }
        val rot = Bitmap.createBitmap(bmp, 0, 0, bmp.width, bmp.height, Matrix().apply { postRotate(deg.toFloat()) }, true)
        val fmt = when (item.ext) {
            "png" -> Bitmap.CompressFormat.PNG
            "webp" -> Bitmap.CompressFormat.WEBP_LOSSLESS
            else -> Bitmap.CompressFormat.JPEG
        }
        val out = ByteArrayOutputStream()
        rot.compress(fmt, 95, out)
        val modified = item.file.lastModified()
        Store.writeEncrypted(item.file, out.toByteArray().inputStream(), modified)
        Thumbs.forget(ctx, item)
        true
    }.getOrDefault(false)

    // ---------- details ----------

    fun details(ctx: Context, item: MediaItem, s: Space): List<Pair<String, String>> {
        val out = ArrayList<Pair<String, String>>()
        val df = DateFormat.getDateTimeInstance(DateFormat.MEDIUM, DateFormat.SHORT)
        out.add("Name" to item.displayName)
        out.add("Album" to label(refOf(ctx, item)))
        out.add("Size" to fileSize(item.size))
        out.add("Modified" to df.format(Date(item.modified)))
        out.add("Stored" to if (item.isPublic) "Unencrypted, in the public folder" else "Encrypted in the vault")
        if (item.type == MediaType.VIDEO) {
            runCatching {
                val r = MediaMetadataRetriever()
                try {
                    val p = item.pub
                    if (p != null) r.setDataSource(ctx, p.uri) else r.setDataSource(Crypto.dataSource(item.file))
                    val w = r.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_WIDTH)
                    val h = r.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_HEIGHT)
                    if (w != null && h != null) out.add("Resolution" to "$w × $h")
                    r.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)?.toLongOrNull()?.let { out.add("Duration" to Thumbs.formatDuration(it)) }
                    r.extractMetadata(MediaMetadataRetriever.METADATA_KEY_CAPTURE_FRAMERATE)?.toFloatOrNull()?.let { out.add("Frame rate" to "%.0f fps".format(it)) }
                    r.extractMetadata(MediaMetadataRetriever.METADATA_KEY_BITRATE)?.toLongOrNull()?.let { out.add("Bitrate" to "${it / 1000} kbps") }
                } finally { r.release() }
            }
            return out
        }
        runCatching {
            val o = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            Store.open(ctx, item).use { BitmapFactory.decodeStream(it, null, o) }
            if (o.outWidth > 0) out.add("Resolution" to "${o.outWidth} × ${o.outHeight} (${"%.1f".format(o.outWidth * o.outHeight / 1_000_000f)} MP)")
        }
        runCatching {
            val ex = Store.open(ctx, item).use { ExifInterface(it) }
            ex.getAttribute(ExifInterface.TAG_DATETIME_ORIGINAL)?.let { out.add("Taken" to it) }
            val cam = listOfNotNull(ex.getAttribute(ExifInterface.TAG_MAKE), ex.getAttribute(ExifInterface.TAG_MODEL)).joinToString(" ").trim()
            if (cam.isNotEmpty()) out.add("Camera" to cam)
            val shot = listOfNotNull(
                ex.getAttribute(ExifInterface.TAG_F_NUMBER)?.let { "f/$it" },
                ex.getAttributeDouble(ExifInterface.TAG_EXPOSURE_TIME, 0.0).takeIf { it > 0 }?.let { if (it < 1) "1/${(1 / it).toInt()} s" else "$it s" },
                ex.getAttribute(ExifInterface.TAG_ISO_SPEED_RATINGS)?.let { "ISO $it" },
                ex.getAttributeDouble(ExifInterface.TAG_FOCAL_LENGTH, 0.0).takeIf { it > 0 }?.let { "%.1f mm".format(it) },
            ).joinToString("  ·  ")
            if (shot.isNotEmpty()) out.add("Exposure" to shot)
            val ll = FloatArray(2)
            @Suppress("DEPRECATION")
            if (ex.getLatLong(ll)) out.add("Location" to "%.5f, %.5f".format(ll[0], ll[1]))
        }
        return out
    }
}
