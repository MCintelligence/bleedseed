package com.sloplvi.vault

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.provider.DocumentsContract
import java.util.Locale

/**
 * Moves files out of a chosen Download subfolder into the encrypted vault: photos and videos to
 * their galleries, .txt/.md as notes, everything else (PDFs, documents…) as files in Notes.
 *
 * Access is a one-time SAF folder grant (the user picks the subfolder once), not a system
 * permission — so it needs no storage permission, and because the grant includes write access it
 * can delete the originals from that folder silently. Android won't let an app be granted the
 * Download root itself, which is why this works on a subfolder only. Each vault has its own folder.
 *
 * It runs when the vault is opened, not in the background: a hidden-icon app can't hold background
 * file access reliably on GrapheneOS, and a foreground service would need a visible notification.
 */
object AutoImport {
    private const val SETTLE_MS = 10_000L   // leave a file alone until it's been still this long (still downloading?)

    fun isOn(ctx: Context, s: Space = Session.cur()): Boolean = Store.importTree(ctx, s) != null

    /** Returns the granted folder as a readable path like "Download/BleedSeed", or null. */
    fun folderLabel(ctx: Context): String? = Store.importTree(ctx)?.let {
        runCatching { DocumentsContract.getTreeDocumentId(Uri.parse(it)).substringAfter(':').ifEmpty { "chosen folder" } }.getOrDefault("chosen folder")
    }

    /** Folder picker opened at Download, where the user can create or pick a subfolder. */
    fun pickIntent(): Intent = Intent(Intent.ACTION_OPEN_DOCUMENT_TREE).apply {
        putExtra(DocumentsContract.EXTRA_INITIAL_URI,
            DocumentsContract.buildDocumentUri("com.android.externalstorage.documents", "primary:Download"))
        addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION or Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION)
    }

    fun forget(ctx: Context, s: Space = Session.cur()) {
        val uri = Store.importTree(ctx, s) ?: return
        // the other vault might use the same folder; only give up the grant if nobody does
        val other = if (s == Space.REAL) Space.DECOY else Space.REAL
        if (Store.importTree(ctx, other) != uri) runCatching {
            ctx.contentResolver.releasePersistableUriPermission(
                Uri.parse(uri), Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION,
            )
        }
        Store.setImportTree(ctx, null, s)
    }

    /** Imports every settled file from the folder into vault [s], deleting each original. Returns the count. */
    @Synchronized   // two scans at once could import a file twice, or delete an original another scan is still reading
    fun run(ctx: Context, s: Space): Int {
        if (Store.folderPublic(ctx, s)) return 0          // public folder: leave everything where it is
        val treeStr = Store.importTree(ctx, s) ?: return 0
        val tree = Uri.parse(treeStr)
        val cr = ctx.contentResolver
        // if the grant was revoked (e.g. in system settings), quietly turn the feature off
        if (cr.persistedUriPermissions.none { it.uri == tree && it.isReadPermission }) {
            Store.setImportTree(ctx, null, s); return 0
        }
        Crypto.attach(ctx)
        val treeDocId = DocumentsContract.getTreeDocumentId(tree)
        val children = DocumentsContract.buildChildDocumentsUriUsingTree(tree, treeDocId)
        val proj = arrayOf(
            DocumentsContract.Document.COLUMN_DOCUMENT_ID,
            DocumentsContract.Document.COLUMN_DISPLAY_NAME,
            DocumentsContract.Document.COLUMN_MIME_TYPE,
            DocumentsContract.Document.COLUMN_LAST_MODIFIED,
            DocumentsContract.Document.COLUMN_SIZE,
        )
        val now = System.currentTimeMillis()
        var count = 0
        runCatching {
            cr.query(children, proj, null, null, null)?.use { c ->
                while (c.moveToNext()) {
                    val id = c.getString(0) ?: continue
                    val name = c.getString(1) ?: continue
                    val mime = c.getString(2) ?: ""
                    val modified = if (c.isNull(3)) 0L else c.getLong(3)
                    val size = if (c.isNull(4)) 0L else c.getLong(4)

                    if (mime == DocumentsContract.Document.MIME_TYPE_DIR) continue
                    if (size <= 0L) continue                                       // empty / not finished
                    if (modified > 0 && now - modified < SETTLE_MS) continue        // maybe still downloading
                    if (isPartial(name)) continue

                    val doc = DocumentsContract.buildDocumentUriUsingTree(tree, id)
                    val saved = runCatching {
                        cr.openInputStream(doc)!!.use { Store.saveIncoming(ctx, name, mime, it, s, modified) }
                    }.getOrNull() ?: continue

                    // the file is safely encrypted in the vault now — remove the original
                    val gone = runCatching { DocumentsContract.deleteDocument(cr, doc) }.getOrDefault(false)
                    if (gone) count++ else undo(ctx, saved)   // can't delete it: don't keep a copy (avoids a re-import loop)
                }
            }
        }
        return count
    }

    private fun undo(ctx: Context, saved: Saved) = when (saved) {
        is Saved.Media -> Store.delete(ctx, saved.item)
        is Saved.Note -> { saved.note.file.delete(); Unit }
        is Saved.Doc -> { saved.doc.file.delete(); Unit }
    }

    private fun isPartial(name: String): Boolean {
        val n = name.lowercase(Locale.ROOT)
        return n.endsWith(".crdownload") || n.endsWith(".part") || n.endsWith(".partial") || n.endsWith(".download") ||
            n.endsWith(".tmp") || n.endsWith(".opdownload") || n.startsWith(".")
    }

    // ---------- public folder ----------

    /** A photo or video that lives unencrypted in the public folder. */
    data class PublicItem(val uri: Uri, val name: String, val mime: String, val modified: Long, val size: Long) {
        val type: MediaType get() = if (mime.startsWith("video/")) MediaType.VIDEO else MediaType.PHOTO
    }

    private fun tree(ctx: Context, s: Space): Uri? {
        val t = Store.importTree(ctx, s)?.let(Uri::parse) ?: return null
        return t.takeIf { u -> ctx.contentResolver.persistedUriPermissions.any { it.uri == u && it.isReadPermission } }
    }

    /** True when the folder is set up as a public album for vault [s]. */
    fun publicOn(ctx: Context, s: Space = Session.cur()) = Store.folderPublic(ctx, s) && Store.importTree(ctx, s) != null

    /** The folder's photos (or videos) as gallery items, newest first. Partial downloads and hidden files are skipped. */
    fun listPublic(ctx: Context, type: MediaType, s: Space = Session.cur()): List<MediaItem> {
        val tree = tree(ctx, s) ?: return emptyList()
        val out = ArrayList<MediaItem>()
        runCatching {
            query(ctx, tree) { id, name, mime, modified, size ->
                item(tree, id, name, mime, modified, size)?.takeIf { it.type == type }?.let(out::add)
            }
        }
        return out.sortedByDescending { it.modified }
    }

    /** Photos and videos together, in one folder query. */
    fun listPublicAll(ctx: Context, s: Space = Session.cur()): List<MediaItem> {
        val tree = tree(ctx, s) ?: return emptyList()
        val out = ArrayList<MediaItem>()
        runCatching { query(ctx, tree) { id, name, mime, modified, size -> item(tree, id, name, mime, modified, size)?.let(out::add) } }
        return out
    }

    fun findPublic(ctx: Context, type: MediaType, name: String, s: Space = Session.cur()): MediaItem? {
        val tree = tree(ctx, s) ?: return null
        var found: MediaItem? = null
        runCatching {
            query(ctx, tree) { id, n, mime, modified, size ->
                if (found == null && n == name) found = item(tree, id, n, mime, modified, size)?.takeIf { it.type == type }
            }
        }
        return found
    }

    private fun item(tree: Uri, id: String, name: String, mime: String, modified: Long, size: Long): MediaItem? {
        if (mime == DocumentsContract.Document.MIME_TYPE_DIR || size <= 0L || isPartial(name)) return null
        val m = mime.takeIf { it.startsWith("image/") || it.startsWith("video/") } ?: Store.mimeOf(name)
        val t = when { m.startsWith("image/") -> MediaType.PHOTO; m.startsWith("video/") -> MediaType.VIDEO; else -> return null }
        val p = PublicItem(DocumentsContract.buildDocumentUriUsingTree(tree, id), name, m, modified, size)
        return MediaItem(t, java.io.File(name), p)
    }

    /** Encrypts a public item into the vault (into [album], or All) and deletes the public original. */
    fun encryptFromPublic(ctx: Context, item: MediaItem, album: String?, s: Space, keep: Boolean = false): Boolean {
        val p = item.pub ?: return false
        Crypto.attach(ctx)
        val saved = runCatching {
            ctx.contentResolver.openInputStream(p.uri)!!.use { Store.saveIncoming(ctx, p.name, p.mime, it, s, p.modified) }
        }.getOrNull() as? Saved.Media ?: return false
        if (album != null) Store.moveTo(ctx, listOf(saved.item), album, s)
        if (keep) return true
        Thumbs.forget(ctx, item)
        if (runCatching { DocumentsContract.deleteDocument(ctx.contentResolver, p.uri) }.getOrDefault(false)) return true
        Store.delete(ctx, saved.item)                     // couldn't remove the original: don't keep two copies
        return false
    }

    /** Decrypts a vault item into the public folder (unencrypted) and removes it from the vault. */
    fun decryptToPublic(ctx: Context, item: MediaItem, s: Space, keep: Boolean = false): Boolean {
        val tree = tree(ctx, s) ?: return false
        val cr = ctx.contentResolver
        val parent = DocumentsContract.buildDocumentUriUsingTree(tree, DocumentsContract.getTreeDocumentId(tree))
        val mime = Store.mimeOf(item.file).let {
            if (!it.contains('*')) it else if (item.type == MediaType.VIDEO) "video/mp4" else "image/jpeg"
        }
        val target = runCatching { DocumentsContract.createDocument(cr, parent, mime, item.file.name) }.getOrNull() ?: return false
        val ok = runCatching {
            cr.openOutputStream(target)!!.use { out -> Crypto.decryptStream(item.file).use { it.copyTo(out, 256 * 1024) } }
            true
        }.getOrDefault(false)
        if (!ok) { runCatching { DocumentsContract.deleteDocument(cr, target) }; return false }
        if (!keep) Store.delete(ctx, item)
        return true
    }

    /** Copies a file the user picked into the public folder as-is (unencrypted). */
    fun copyIntoPublic(ctx: Context, src: Uri, type: MediaType, s: Space): Boolean = runCatching {
        val tree = tree(ctx, s) ?: return false
        val cr = ctx.contentResolver
        val parent = DocumentsContract.buildDocumentUriUsingTree(tree, DocumentsContract.getTreeDocumentId(tree))
        val name = Store.displayName(ctx, src) ?: "import"
        val mime = cr.getType(src) ?: if (type == MediaType.VIDEO) "video/mp4" else "image/jpeg"
        val target = DocumentsContract.createDocument(cr, parent, mime, name) ?: return false
        cr.openOutputStream(target)!!.use { out -> cr.openInputStream(src)!!.use { it.copyTo(out) } }
        true
    }.getOrDefault(false)

    private inline fun query(ctx: Context, tree: Uri, each: (String, String, String, Long, Long) -> Unit) {
        val children = DocumentsContract.buildChildDocumentsUriUsingTree(tree, DocumentsContract.getTreeDocumentId(tree))
        val proj = arrayOf(
            DocumentsContract.Document.COLUMN_DOCUMENT_ID, DocumentsContract.Document.COLUMN_DISPLAY_NAME,
            DocumentsContract.Document.COLUMN_MIME_TYPE, DocumentsContract.Document.COLUMN_LAST_MODIFIED,
            DocumentsContract.Document.COLUMN_SIZE,
        )
        ctx.contentResolver.query(children, proj, null, null, null)?.use { c ->
            while (c.moveToNext()) {
                each(c.getString(0) ?: continue, c.getString(1) ?: continue, c.getString(2) ?: "",
                    if (c.isNull(3)) 0L else c.getLong(3), if (c.isNull(4)) 0L else c.getLong(4))
            }
        }
    }

    // ---------- hide from other gallery apps (.nomedia) ----------

    private fun nomedia(ctx: Context, tree: Uri): Uri? {
        var found: Uri? = null
        runCatching { query(ctx, tree) { id, name, _, _, _ -> if (name == ".nomedia") found = DocumentsContract.buildDocumentUriUsingTree(tree, id) } }
        return found
    }

    /** Whether the folder is hidden from other gallery apps (it has a .nomedia file). */
    fun hiddenFromGalleries(ctx: Context, s: Space = Session.cur()): Boolean = tree(ctx, s)?.let { nomedia(ctx, it) != null } ?: false

    /**
     * Hides or shows the folder in other gallery apps by adding or removing a .nomedia file —
     * the standard Android signal that tells the system's media index to skip a folder.
     * Files are untouched and stay unencrypted either way. Returns false if it couldn't change.
     */
    fun setHiddenFromGalleries(ctx: Context, hide: Boolean, s: Space = Session.cur()): Boolean {
        val tree = tree(ctx, s) ?: return false
        val cr = ctx.contentResolver
        val existing = nomedia(ctx, tree)
        val ok = runCatching {
            if (hide) existing != null || DocumentsContract.createDocument(cr,
                DocumentsContract.buildDocumentUriUsingTree(tree, DocumentsContract.getTreeDocumentId(tree)),
                "application/octet-stream", ".nomedia") != null
            else existing == null || DocumentsContract.deleteDocument(cr, existing)
        }.getOrDefault(false)
        if (ok) rescan(ctx, tree)
        return ok && hiddenFromGalleries(ctx, s) == hide
    }

    /** Nudges the media index to re-read the folder so gallery apps update sooner. */
    private fun rescan(ctx: Context, tree: Uri) = runCatching {
        val id = DocumentsContract.getTreeDocumentId(tree)
        if (!id.startsWith("primary:")) return@runCatching
        val dir = "/storage/emulated/0/" + id.substringAfter(':')
        val files = ArrayList<String>()
        query(ctx, tree) { _, name, _, _, _ -> files.add("$dir/$name") }
        android.media.MediaScannerConnection.scanFile(ctx, (files + dir).toTypedArray(), null, null)
    }
}
