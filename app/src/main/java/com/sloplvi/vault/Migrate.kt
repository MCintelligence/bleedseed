package com.sloplvi.vault

import android.content.Context
import android.net.Uri
import android.provider.DocumentsContract
import java.io.File
import java.util.Locale

/**
 * Imports a whole folder, e.g. everything exported from an older BleedSeed:
 *  - photos and videos at the top level go to Unsorted;
 *  - photos and videos inside a subfolder go to an album with that folder's name;
 *  - .md / .txt become notes, anything else goes to Story's files.
 * Names keep their original form (the "BleedSeed_" prefix exports add is dropped),
 * so links inside notes keep pointing at the right photo.
 */
object Migrate {
    class Result { var media = 0; var notes = 0; var files = 0; var failed = 0; val albums = LinkedHashSet<String>() }

    private const val EXPORT_PREFIX = "BleedSeed_"

    fun importFolder(ctx: Context, tree: Uri, s: Space, progress: (Int) -> Unit): Result {
        Crypto.attach(ctx)
        val r = Result()
        val rootId = DocumentsContract.getTreeDocumentId(tree)
        walk(ctx, tree, rootId, album = null, depth = 0, s = s, r = r, progress = progress)
        AlbumsActivity.forget()
        return r
    }

    private fun walk(ctx: Context, tree: Uri, docId: String, album: String?, depth: Int, s: Space, r: Result, progress: (Int) -> Unit) {
        val children = DocumentsContract.buildChildDocumentsUriUsingTree(tree, docId)
        val proj = arrayOf(
            DocumentsContract.Document.COLUMN_DOCUMENT_ID, DocumentsContract.Document.COLUMN_DISPLAY_NAME,
            DocumentsContract.Document.COLUMN_MIME_TYPE, DocumentsContract.Document.COLUMN_LAST_MODIFIED,
        )
        val rows = ArrayList<Array<Any?>>()
        ctx.contentResolver.query(children, proj, null, null, null)?.use { c ->
            while (c.moveToNext()) rows.add(arrayOf(c.getString(0), c.getString(1), c.getString(2), if (c.isNull(3)) 0L else c.getLong(3)))
        }
        for (row in rows) {
            val id = row[0] as? String ?: continue
            val name = row[1] as? String ?: continue
            val mime = row[2] as? String ?: ""
            val modified = row[3] as Long
            if (name.startsWith(".")) continue
            if (mime == DocumentsContract.Document.MIME_TYPE_DIR) {
                // the first level of folders become albums; deeper folders go into that same album
                val a = album ?: Store.safeTitle(name).take(60).ifEmpty { null }
                walk(ctx, tree, id, a, depth + 1, s, r, progress)
                continue
            }
            val uri = DocumentsContract.buildDocumentUriUsingTree(tree, id)
            val ok = runCatching { importOne(ctx, uri, name, mime, modified, album, s, r) }.getOrDefault(false)
            if (!ok) r.failed++
            progress(r.media + r.notes + r.files + r.failed)
        }
    }

    private fun importOne(ctx: Context, uri: Uri, rawName: String, rawMime: String, modified: Long, album: String?, s: Space, r: Result): Boolean {
        val name = rawName.removePrefix(EXPORT_PREFIX).ifBlank { rawName }
        val mime = rawMime.takeIf { it.isNotBlank() && it != "application/octet-stream" } ?: Store.mimeOf(name)
        val type = when { mime.startsWith("image/") -> MediaType.PHOTO; mime.startsWith("video/") -> MediaType.VIDEO; else -> null }
        if (type == null) {
            // notes and files: Story takes care of naming
            val saved = ctx.contentResolver.openInputStream(uri)!!.use { Store.saveIncoming(ctx, name, mime, it, s, modified) }
            when (saved) { is Saved.Note -> r.notes++; else -> r.files++ }
            return true
        }
        val dir = if (album != null) File(Store.dir(ctx, type, s), album).apply { mkdirs() } else Store.dir(ctx, type, s)
        val clean = Store.safeTitle(name)
        val ext = Store.extFor(clean, mime)
        val wanted = if (clean.isNotEmpty() && clean.contains('.') && !clean.startsWith(Store.PUB)) clean
            else Store.newName(ext)
        // keep the original name unless another item already has it
        val target = if (Store.find(ctx, type, wanted) == null && !File(dir, wanted).exists()) File(dir, wanted)
            else File(dir, Store.newName(ext.lowercase(Locale.ROOT)))
        ctx.contentResolver.openInputStream(uri)!!.use { Store.writeEncrypted(target, it, modified) }
        r.media++
        if (album != null) r.albums.add(album)
        return true
    }
}
