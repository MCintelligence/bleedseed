package com.sloplvi.vault

import android.content.ContentProvider
import android.content.ContentValues
import android.content.Context
import android.database.Cursor
import android.database.MatrixCursor
import android.net.Uri
import android.os.Build
import android.os.ParcelFileDescriptor
import android.provider.OpenableColumns
import android.system.Os
import android.system.OsConstants
import java.io.File
import java.io.FileNotFoundException
import java.io.FileOutputStream

/**
 * Hands decrypted copies to other apps (Share, "Open with") and to the editor, without writing
 * plaintext to disk: the copy lives in an anonymous in-memory file (memfd), which other apps can
 * read and seek like a normal file. Very large files fall back to a one-way pipe.
 * Only answers while a vault is open. URI: content://<auth>/<photos|videos|docs>/<name>.
 */
class VaultContentProvider : ContentProvider() {
    override fun onCreate() = true

    private fun resolve(uri: Uri): File? {
        val ctx = context ?: return null
        if (Session.space == null) return null              // locked: nothing is served
        val segs = uri.pathSegments
        if (segs.size != 2) return null
        return when (segs[0]) {
            "docs" -> Store.findDoc(ctx, segs[1])?.file
            else -> MediaType.entries.firstOrNull { it.dir == segs[0] }?.let { Store.find(ctx, it, segs[1])?.takeUnless { m -> m.isPublic }?.file }
        }
    }

    override fun getType(uri: Uri): String? = resolve(uri)?.let { f ->
        Store.mimeOf(f).let { m ->
            if (!m.contains('*')) m else if (m.startsWith("video")) "video/mp4" else if (m.startsWith("image")) "image/jpeg" else m
        }
    }

    override fun query(uri: Uri, projection: Array<out String>?, selection: String?, args: Array<out String>?, sort: String?): Cursor {
        val f = resolve(uri) ?: throw FileNotFoundException(uri.toString())
        val cols = projection ?: arrayOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE)
        val size = Crypto.plaintextSize(f)
        val row = cols.map { c ->
            when (c) {
                OpenableColumns.DISPLAY_NAME -> f.name
                OpenableColumns.SIZE -> size
                else -> null
            }
        }
        return MatrixCursor(cols).apply { addRow(row) }
    }

    override fun openFile(uri: Uri, mode: String): ParcelFileDescriptor {
        if (mode != "r") throw SecurityException("read-only")
        Crypto.attach(context!!)
        val f = resolve(uri) ?: throw FileNotFoundException(uri.toString())
        if (Crypto.plaintextSize(f) <= MemFile.LIMIT) MemFile.decrypted(f)?.let { return it }
        // too big to hold in memory: stream it (fine for most share targets, not seekable)
        val pipe = ParcelFileDescriptor.createReliablePipe()
        streams.execute {
            try {
                FileOutputStream(pipe[1].fileDescriptor).use { out -> Crypto.decryptStream(f).use { it.copyTo(out, 64 * 1024) } }
                runCatching { pipe[1].close() }
            } catch (t: Throwable) {
                runCatching { pipe[1].closeWithError("could not decrypt") }   // the reader sees an error, not a silently short file
            }
        }
        return pipe[0]
    }

    override fun insert(uri: Uri, values: ContentValues?): Uri? = null
    override fun update(uri: Uri, values: ContentValues?, s: String?, a: Array<out String>?) = 0
    override fun delete(uri: Uri, s: String?, a: Array<out String>?) = 0

    companion object {
        private val streams = java.util.concurrent.Executors.newFixedThreadPool(3)

        fun uriFor(ctx: Context, item: MediaItem): Uri =
            Uri.parse("content://${ctx.packageName}.media/${item.type.dir}/${Uri.encode(item.name)}")

        fun uriFor(ctx: Context, doc: DocFile): Uri =
            Uri.parse("content://${ctx.packageName}.media/docs/${Uri.encode(doc.name)}")
    }
}

/** Decrypted, seekable copies that live only in RAM (memfd); nothing touches the disk. */
object MemFile {
    const val LIMIT = 256L * 1024 * 1024     // bigger files are streamed instead, to stay clear of low-memory kills

    fun decrypted(f: File): ParcelFileDescriptor? = runCatching {
        if (Build.VERSION.SDK_INT >= 30) {
            val fd = Os.memfd_create(f.name.take(40), 0)
            try {
                val buf = ByteArray(256 * 1024)
                Crypto.decryptStream(f).use { input ->
                    while (true) {
                        val n = input.read(buf)
                        if (n < 0) break
                        var off = 0
                        while (off < n) off += Os.write(fd, buf, off, n - off)
                    }
                }
                Os.lseek(fd, 0, OsConstants.SEEK_SET)
                ParcelFileDescriptor.dup(fd)
            } finally {
                Os.close(fd)
            }
        } else null   // Android 10 has no memfd: stream through a pipe rather than write plaintext to a temp file
    }.getOrNull()
}
