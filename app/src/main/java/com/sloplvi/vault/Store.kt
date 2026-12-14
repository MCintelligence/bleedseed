package com.sloplvi.vault

import android.content.ComponentName
import android.content.Context
import android.content.pm.PackageManager
import android.net.Uri
import android.provider.DocumentsContract
import android.webkit.MimeTypeMap
import java.io.File
import java.io.InputStream
import java.util.Locale
import java.util.UUID

enum class MediaType(val dir: String, val title: String) {
    PHOTO("photos", "Photos"),
    VIDEO("videos", "Videos");

    companion object {
        fun of(name: String?): MediaType = entries.firstOrNull { it.name == name } ?: PHOTO
    }
}

/**
 * A photo or video. Vault items are encrypted files; public items ([pub] set) live unencrypted in
 * the public folder and are named "pub:<file name>", so every screen can treat them the same way.
 */
data class MediaItem(val type: MediaType, val file: File, val pub: AutoImport.PublicItem? = null) {
    val name: String get() = if (pub != null) Store.PUB + pub.name else file.name
    val isPublic: Boolean get() = pub != null
    val modified: Long get() = pub?.modified ?: file.lastModified()
    val displayName: String get() = pub?.name ?: file.name
}

data class NoteFile(val file: File) {
    val title: String get() = file.nameWithoutExtension
    /** Best effort (lists, search): an unreadable note reads as "". */
    fun read(): String = Crypto.decryptText(file)
    /** For editing: throws if the note can't be decrypted, so a failed read is never saved over it. */
    fun readStrict(): String = Crypto.decryptTextOrThrow(file)
    fun write(text: String) = Crypto.encryptText(file, text)
}

/** A non-note file kept in the Notes vault: a PDF, a document, any other download. */
data class DocFile(val file: File) {
    val name: String get() = file.name
    val ext: String get() = file.extension.lowercase(Locale.ROOT)
    val kind: DocKind get() = when {
        ext == "pdf" -> DocKind.PDF
        ext in Store.TEXT_EXT -> DocKind.TEXT
        else -> DocKind.OTHER
    }
}

enum class DocKind { PDF, TEXT, OTHER }

/**
 * Two fully separate vaults live side by side: the real one and an optional decoy, each opened
 * by its own dialer code. Every screen reads and writes the one that's open ([Session.space]).
 */
enum class Space(val root: String, val notes: String, val key: String) {
    REAL("vault", "notes", ""),
    DECOY("vault_b", "notes_b", "_b"),
}

object Session {
    @Volatile var space: Space? = null
    fun cur(): Space = space ?: Space.REAL
}

/** What an incoming file (import, download) became. */
sealed class Saved {
    data class Media(val item: MediaItem) : Saved()
    data class Note(val note: NoteFile) : Saved()
    data class Doc(val doc: DocFile) : Saved()

    val where: String get() = when (this) {
        is Media -> item.type.title
        is Note, is Doc -> "Notes"
    }
}

/** Everything the vault keeps: files in app-private storage, settings in private prefs. */
object Store {
    const val DEFAULT_CODE = "1234"
    private const val PREFS = "vault_settings"
    private val VIDEO_EXT = listOf("mp4", "mkv", "webm", "3gp", "mov", "m4v")
    /** Plain-text formats that become editable notes. */
    val NOTE_EXT = setOf("txt", "md", "markdown")
    /** Plain-text formats kept as files and shown in the text viewer. */
    val TEXT_EXT = setOf(
        "csv", "tsv", "json", "xml", "log", "html", "htm", "yaml", "yml", "ini", "conf", "cfg", "toml",
        "srt", "vtt", "sql", "tex", "properties", "js", "ts", "css", "kt", "java", "py", "c", "h", "cpp",
        "sh", "rb", "go", "rs", "swift", "php", "lua", "bat", "ps1", "gradle",
    )
    private const val NOTE_MAX = 2L * 1024 * 1024   // bigger .txt files stay files (text viewer) instead of notes

    // ---------- locations ----------

    fun root(ctx: Context, s: Space = Session.cur()) = File(ctx.filesDir, s.root).apply { mkdirs() }
    fun dir(ctx: Context, type: MediaType, s: Space = Session.cur()) = File(root(ctx, s), type.dir).apply { mkdirs() }
    fun notesDir(ctx: Context, s: Space = Session.cur()) = File(ctx.filesDir, s.notes).apply { mkdirs() }
    fun docsDir(ctx: Context, s: Space = Session.cur()) = File(notesDir(ctx, s), "files").apply { mkdirs() }

    private fun prefs(ctx: Context) = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    // ---------- settings (per vault) ----------

    // ---------- codes ----------
    // Codes are never stored as typed: only a salted PBKDF2-HMAC-SHA256 hash, so reading the app's settings file
    // doesn't reveal them. Codes saved as plain text by earlier versions are hashed (and the plain copy removed)
    // the first time they're needed. The trade-off: settings can't show the code any more, only change it.
    // Rounds for new hashes. Codes are short digits, so the lockout (Lockout.kt) and the Keystore do the real
    // protecting; this only keeps the code from being stored as typed. Hashes record their round count, so
    // older ones (120 000 rounds, no prefix) still check and are re-hashed with this count on the next unlock.
    private const val PBKDF2_ROUNDS = 40_000
    private const val OLD_ROUNDS = 120_000
    private val rng = java.security.SecureRandom()

    private fun pbkdf2(code: String, salt: ByteArray, rounds: Int = PBKDF2_ROUNDS): ByteArray {
        val spec = javax.crypto.spec.PBEKeySpec(code.toCharArray(), salt, rounds, 256)
        return try { javax.crypto.SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256").generateSecret(spec).encoded } finally { spec.clearPassword() }
    }

    private fun hashOf(code: String): String {
        val salt = ByteArray(16).also { rng.nextBytes(it) }
        return "r$PBKDF2_ROUNDS:" + android.util.Base64.encodeToString(salt + pbkdf2(code, salt), android.util.Base64.NO_WRAP)
    }

    /** Hashes any code an earlier version stored as plain text, then deletes the plain copy. */
    @Synchronized
    fun migrateCodes(ctx: Context) {
        val p = prefs(ctx)
        for (s in Space.entries) {
            val plain = p.getString("code${s.key}", null) ?: continue
            if (!p.contains("code_h${s.key}")) p.edit().putString("code_h${s.key}", hashOf(plain)).commit()
            p.edit().remove("code${s.key}").commit()
        }
    }

    private fun matches(ctx: Context, s: Space, code: String): Boolean {
        val stored = prefs(ctx).getString("code_h${s.key}", null)
            ?: return s == Space.REAL && !hasCode(ctx) && code == DEFAULT_CODE      // fresh install, before a code is chosen
        val rounds = if (stored.startsWith("r")) stored.substringBefore(':').drop(1).toIntOrNull() ?: return false else OLD_ROUNDS
        val raw = runCatching { android.util.Base64.decode(stored.substringAfter(':'), android.util.Base64.NO_WRAP) }.getOrNull() ?: return false
        if (raw.size != 48) return false
        val ok = java.security.MessageDigest.isEqual(raw.copyOfRange(16, 48), pbkdf2(code, raw.copyOfRange(0, 16), rounds))
        if (ok && rounds != PBKDF2_ROUNDS) setCode(ctx, code, s)        // bring an older hash up to date
        return ok
    }

    /** Whether [code] opens vault [s]. */
    fun codeOpens(ctx: Context, s: Space, code: String): Boolean { migrateCodes(ctx); return (s == Space.REAL || decoyOn(ctx)) && matches(ctx, s, code) }

    /** Which vault [code] opens, or null. Checks both, so the time taken doesn't hint whether a decoy exists. */
    fun spaceFor(ctx: Context, code: String): Space? {
        migrateCodes(ctx)
        val real = matches(ctx, Space.REAL, code)
        val decoy = matches(ctx, Space.DECOY, code) && decoyOn(ctx)
        return if (real) Space.REAL else if (decoy) Space.DECOY else null
    }

    fun setCode(ctx: Context, code: String, s: Space = Session.cur()) {
        prefs(ctx).edit().putString("code_h${s.key}", hashOf(code)).remove("code${s.key}").commit()
    }

    /** Whether a code has been chosen yet (a fresh install asks for one on the lock screen). */
    fun hasCode(ctx: Context) = prefs(ctx).let { it.contains("code_h") || it.contains("code") }

    fun decoyOn(ctx: Context) = prefs(ctx).let { it.contains("code_h_b") || it.contains("code_b") }

    /** Turns the decoy off. Its files stay where they are unless [erase] is set. */
    fun clearDecoy(ctx: Context, erase: Boolean) {
        prefs(ctx).edit().remove("code_b").remove("code_h_b").remove("code_verified_b").commit()
        if (erase) {
            File(ctx.filesDir, Space.DECOY.root).deleteRecursively()
            File(ctx.filesDir, Space.DECOY.notes).deleteRecursively()
            File(ctx.cacheDir, "t").deleteRecursively()       // encrypted thumbnails; they regenerate
            // the decoy editor's own storage (sticker shelf, settings) lives under its own web origin
            runCatching { android.webkit.WebStorage.getInstance().deleteOrigin("https://b.appassets.androidplatform.net") }
        }
    }

    fun columns(ctx: Context, type: MediaType) = prefs(ctx).getInt("cols_${type.name}${Session.cur().key}", 3)
    fun setColumns(ctx: Context, type: MediaType, n: Int) =
        prefs(ctx).edit().putInt("cols_${type.name}${Session.cur().key}", n).apply()

    fun codeVerified(ctx: Context, s: Space = Session.cur()) = prefs(ctx).getBoolean("code_verified${s.key}", false)
    fun setCodeVerified(ctx: Context, s: Space) = prefs(ctx).edit().putBoolean("code_verified${s.key}", true).apply()

    /** The Download subfolder this vault auto-imports from (a SAF tree URI), or null if off. */
    fun importTree(ctx: Context, s: Space = Session.cur()): String? = prefs(ctx).getString("import_tree${s.key}", null)
    fun setImportTree(ctx: Context, uri: String?, s: Space = Session.cur()) = prefs(ctx).edit().apply {
        if (uri == null) remove("import_tree${s.key}") else putString("import_tree${s.key}", uri)
    }.apply()

    /** Public mode: the folder isn't imported; its photos and videos stay unencrypted where they are. */
    fun folderPublic(ctx: Context, s: Space = Session.cur()) = prefs(ctx).getBoolean("folder_public${s.key}", false)
    fun setFolderPublic(ctx: Context, on: Boolean, s: Space = Session.cur()) =
        prefs(ctx).edit().putBoolean("folder_public${s.key}", on).apply()

    // The alias is declared under the code's namespace, which differs from the application id.
    private fun alias(ctx: Context) = ComponentName(ctx.packageName, "com.sloplvi.vault.LauncherAlias")

    fun iconHidden(ctx: Context) =
        ctx.packageManager.getComponentEnabledSetting(alias(ctx)) == PackageManager.COMPONENT_ENABLED_STATE_DISABLED

    fun setIconHidden(ctx: Context, hidden: Boolean) = ctx.packageManager.setComponentEnabledSetting(
        alias(ctx),
        if (hidden) PackageManager.COMPONENT_ENABLED_STATE_DISABLED else PackageManager.COMPONENT_ENABLED_STATE_ENABLED,
        PackageManager.DONT_KILL_APP,
    )

    // ---------- media & albums ----------
    // An album is a folder inside the Photos or Videos folder. Items in no album (album = null) form the
    // "Unsorted" album; the public folder is the "Public" album.

    internal fun mediaFiles(d: File) = (d.listFiles() ?: emptyArray()).filter { it.isFile && !it.name.startsWith(".") }
    internal fun albumDirs(ctx: Context, type: MediaType, s: Space = Session.cur()) =
        (dir(ctx, type, s).listFiles() ?: emptyArray()).filter { it.isDirectory && !it.name.startsWith(".") }

    fun albums(ctx: Context, type: MediaType): List<String> =
        albumDirs(ctx, type).map { it.name }.sortedBy { it.lowercase(Locale.ROOT) }

    /** The public folder's album id (not a real folder name, so it can't clash with one). */
    const val PUBLIC_ALBUM = "\u0001public"
    const val PUB = "pub:"

    /** One album's items, newest first: [album] null = Unsorted (in no album). */
    fun list(ctx: Context, type: MediaType, album: String? = null, s: Space = Session.cur()): List<MediaItem> {
        if (album == PUBLIC_ALBUM) return AutoImport.listPublic(ctx, type, s)
        val d = if (album == null) dir(ctx, type, s) else File(dir(ctx, type, s), album)
        return mediaFiles(d).map { MediaItem(type, it) }.sortedByDescending { it.modified }
    }

    /** How many vault items of [type] there are across every album (for the home screen). */
    fun count(ctx: Context, type: MediaType, s: Space = Session.cur()): Int =
        mediaFiles(dir(ctx, type, s)).size + albumDirs(ctx, type, s).sumOf { mediaFiles(it).size }

    fun find(ctx: Context, type: MediaType, name: String): MediaItem? {
        if (name.startsWith(PUB)) return AutoImport.findPublic(ctx, type, name.removePrefix(PUB))
        if (name.contains('/') || name.startsWith(".")) return null
        val root = dir(ctx, type)
        File(root, name).takeIf { it.isFile }?.let { return MediaItem(type, it) }
        for (a in albumDirs(ctx, type)) File(a, name).takeIf { it.isFile }?.let { return MediaItem(type, it) }
        return null
    }

    fun albumOf(ctx: Context, item: MediaItem): String? =
        if (item.isPublic) PUBLIC_ALBUM else item.file.parentFile?.takeIf { it != dir(ctx, item.type) }?.name

    fun createAlbum(ctx: Context, type: MediaType, raw: String): String? {
        val name = safeTitle(raw).take(60).ifEmpty { return null }
        val d = File(dir(ctx, type), name)
        if (d.exists()) return null
        return name.takeIf { d.mkdirs() }
    }

    fun renameAlbum(ctx: Context, type: MediaType, old: String, raw: String): String? {
        val name = safeTitle(raw).take(60).ifEmpty { return null }
        if (name == old) return old
        val target = File(dir(ctx, type), name)
        if (target.exists()) return null
        return name.takeIf { File(dir(ctx, type), old).renameTo(target) }
    }

    /** Deletes the album folder; its photos or videos stay in the vault, in Unsorted. */
    /** Removes an album; its items go back to Unsorted (renamed if the name is taken). Keeps the folder if any can't move. */
    fun deleteAlbum(ctx: Context, type: MediaType, name: String) {
        val root = dir(ctx, type)
        val d = File(root, name)
        var allMoved = true
        for (f in mediaFiles(d)) {
            var target = File(root, f.name)
            if (target.exists()) target = File(root, newName(f.extension.ifEmpty { "bin" }))   // rename would overwrite it
            if (!f.renameTo(target)) allMoved = false
        }
        if (allMoved) d.deleteRecursively()
    }

    /**
     * Moves items into [album], or out of any album when null. Returns how many moved.
     * Into the public folder = decrypt there and remove from the vault; out of it = encrypt into the vault.
     * Run off the main thread when public items are involved.
     */
    fun moveTo(ctx: Context, items: List<MediaItem>, album: String?, s: Space = Session.cur()): Int = items.count { item ->
        when {
            album == PUBLIC_ALBUM -> item.isPublic || AutoImport.decryptToPublic(ctx, item, s)
            item.isPublic -> AutoImport.encryptFromPublic(ctx, item, album, s)
            else -> {
                val target = if (album == null) dir(ctx, item.type, s) else File(dir(ctx, item.type, s), album)
                target.mkdirs()
                val dest = File(target, item.name)
                dest == item.file || (!dest.exists() && item.file.renameTo(dest))
            }
        }
    }

    /** Plaintext bytes of an item (decrypted in memory for vault items). */
    fun bytes(ctx: Context, item: MediaItem): ByteArray =
        item.pub?.let { p -> ctx.contentResolver.openInputStream(p.uri)!!.use { it.readBytes() } } ?: Crypto.decryptBytes(item.file)

    fun open(ctx: Context, item: MediaItem): InputStream =
        item.pub?.let { ctx.contentResolver.openInputStream(it.uri)!! } ?: Crypto.decryptStream(item.file)

    fun mimeOf(item: MediaItem): String = item.pub?.mime ?: mimeOf(item.file)

    fun mimeOf(file: File): String = mimeOf(file.name)

    fun mimeOf(name: String): String {
        val ext = name.substringAfterLast('.', "").lowercase(Locale.ROOT)
        return MimeTypeMap.getSingleton().getMimeTypeFromExtension(ext)
            ?: when {
                ext in VIDEO_EXT -> "video/*"
                ext in NOTE_EXT || ext in TEXT_EXT -> "text/plain"
                ext.isEmpty() -> "application/octet-stream"
                else -> "application/octet-stream"
            }
    }

    internal fun newName(ext: String) = "${System.currentTimeMillis()}_${UUID.randomUUID().toString().take(6)}.$ext"

    internal fun extFor(name: String, mime: String) = name.substringAfterLast('.', "")
        .ifEmpty { MimeTypeMap.getSingleton().getExtensionFromMimeType(mime) ?: "bin" }
        .lowercase(Locale.ROOT)

    /** Imports a photo or video picked in a gallery (encrypted at rest). */
    fun importUri(ctx: Context, uri: Uri, fallbackType: MediaType, s: Space = Session.cur()): MediaItem? = runCatching {
        val cr = ctx.contentResolver
        val mime = cr.getType(uri) ?: ""
        val type = when {
            mime.startsWith("video") -> MediaType.VIDEO
            mime.startsWith("image") -> MediaType.PHOTO
            else -> fallbackType
        }
        val out = File(dir(ctx, type, s), newName(extFor(displayName(ctx, uri), mime)))
        // via a temp file, so an interrupted import never leaves a half-written item in the vault
        cr.openInputStream(uri)!!.use { input -> writeEncrypted(out, input, lastModifiedOf(ctx, uri) ?: 0L) }
        MediaItem(type, out)
    }.getOrNull()

    fun displayName(ctx: Context, uri: Uri): String = runCatching {
        ctx.contentResolver.query(uri, arrayOf("_display_name"), null, null, null)?.use { c ->
            if (c.moveToFirst()) c.getString(0) else null
        }
    }.getOrNull() ?: uri.lastPathSegment?.substringAfterLast('/') ?: "file"

    /**
     * Files anything that arrives (a download, an import into Notes, an auto-import) in the right place:
     * images → Photos, videos → Videos, .txt/.md → a new note, everything else → a file in Notes.
     */
    fun saveIncoming(ctx: Context, rawName: String, rawMime: String?, input: InputStream, s: Space = Session.cur(),
                     modified: Long = 0L): Saved {
        val name = rawName.substringAfterLast('/').ifBlank { "download" }
        val ext = name.substringAfterLast('.', "").lowercase(Locale.ROOT)
        val mime = rawMime?.takeIf { it.isNotBlank() && it != "application/octet-stream" && !it.contains("*") } ?: mimeOf(name)
        return when {
            mime.startsWith("image/") -> {
                val out = File(dir(ctx, MediaType.PHOTO, s), newName(extFor(name, mime)))
                writeEncrypted(out, input, modified)
                Saved.Media(MediaItem(MediaType.PHOTO, out))
            }
            mime.startsWith("video/") -> {
                val out = File(dir(ctx, MediaType.VIDEO, s), newName(extFor(name, mime)))
                writeEncrypted(out, input, modified)
                Saved.Media(MediaItem(MediaType.VIDEO, out))
            }
            ext in NOTE_EXT || (ext.isEmpty() && mime == "text/plain") -> {
                val bytes = readCapped(input, NOTE_MAX + 1)
                if (bytes.size > NOTE_MAX) {
                    // too big to edit comfortably; keep it as a file instead
                    val out = uniqueDoc(ctx, name, s)
                    writeEncrypted(out, (bytes.inputStream() + input), modified)
                    Saved.Doc(DocFile(out))
                } else {
                    val note = createNote(ctx, name.substringBeforeLast('.'), bytes.toString(Charsets.UTF_8), s)
                    if (modified > 0) note.file.setLastModified(modified)
                    Saved.Note(note)
                }
            }
            else -> {
                val out = uniqueDoc(ctx, if (ext.isEmpty()) "$name.${extFor(name, mime)}" else name, s)
                writeEncrypted(out, input, modified)
                Saved.Doc(DocFile(out))
            }
        }
    }

    private operator fun InputStream.plus(rest: InputStream): InputStream = java.io.SequenceInputStream(this, rest)

    private fun readCapped(input: InputStream, cap: Long): ByteArray {
        val out = java.io.ByteArrayOutputStream()
        val buf = ByteArray(64 * 1024)
        while (out.size() < cap) {
            val n = input.read(buf, 0, minOf(buf.size.toLong(), cap - out.size()).toInt())
            if (n < 0) break
            out.write(buf, 0, n)
        }
        return out.toByteArray()
    }

    internal fun writeEncrypted(out: File, input: InputStream, modified: Long) {
        val tmp = File(out.parentFile, ".${out.name}.tmp")
        try {
            Crypto.encryptTo(tmp, input)
            if (!tmp.renameTo(out)) throw java.io.IOException("could not save")
            if (modified > 0) out.setLastModified(modified)
        } finally {
            tmp.delete()
        }
    }

    /** Saves an image made in the photo editor into the vault's Photos (encrypted). */
    fun saveEdited(ctx: Context, bytes: ByteArray, ext: String): MediaItem {
        val out = File(dir(ctx, MediaType.PHOTO), newName(ext))
        writeEncrypted(out, bytes.inputStream(), 0L)
        return MediaItem(MediaType.PHOTO, out)
    }

    private fun lastModifiedOf(ctx: Context, uri: Uri): Long? = runCatching {
        ctx.contentResolver.query(uri, arrayOf("last_modified"), null, null, null)?.use { c ->
            if (c.moveToFirst() && !c.isNull(0)) c.getLong(0).takeIf { it > 0 } else null
        }
    }.getOrNull()

    fun canDeleteOriginal(ctx: Context, uri: Uri): Boolean = runCatching {
        ctx.contentResolver.query(uri, arrayOf("flags"), null, null, null)?.use { c ->
            c.moveToFirst() && (c.getInt(0) and DocumentsContract.Document.FLAG_SUPPORTS_DELETE) != 0
        } ?: false
    }.getOrDefault(false)

    fun deleteOriginal(ctx: Context, uri: Uri): Boolean =
        runCatching { DocumentsContract.deleteDocument(ctx.contentResolver, uri) }.getOrDefault(false)

    fun delete(ctx: Context, item: MediaItem) {
        Thumbs.forget(ctx, item)
        val p = item.pub
        if (p != null) runCatching { DocumentsContract.deleteDocument(ctx.contentResolver, p.uri) } else item.file.delete()
    }

    /** Writes decrypted copies of [files] into a folder the user chose. Returns how many worked. */
    fun exportFiles(ctx: Context, files: List<File>, tree: Uri, prefix: String = "BleedSeed_"): Int {
        val cr = ctx.contentResolver
        val parent = DocumentsContract.buildDocumentUriUsingTree(tree, DocumentsContract.getTreeDocumentId(tree))
        var ok = 0
        for (f in files) runCatching {
            val target = DocumentsContract.createDocument(cr, parent, mimeOf(f), prefix + f.name) ?: return@runCatching
            cr.openOutputStream(target)!!.use { out -> Crypto.decryptStream(f).use { it.copyTo(out) } }
            ok++
        }
        return ok
    }

    fun export(ctx: Context, items: List<MediaItem>, tree: Uri): Int {
        val cr = ctx.contentResolver
        val parent = DocumentsContract.buildDocumentUriUsingTree(tree, DocumentsContract.getTreeDocumentId(tree))
        return items.count { item ->
            runCatching {
                val target = DocumentsContract.createDocument(cr, parent, mimeOf(item), "BleedSeed_" + item.displayName) ?: return@runCatching false
                cr.openOutputStream(target)!!.use { out -> open(ctx, item).use { it.copyTo(out) } }
                true
            }.getOrDefault(false)
        }
    }

    // ---------- notes ----------

    fun listNotes(ctx: Context): List<NoteFile> =
        (notesDir(ctx).listFiles() ?: emptyArray())
            .filter { it.isFile && it.extension == "md" }
            .sortedByDescending { it.lastModified() }
            .map { NoteFile(it) }

    fun findNote(ctx: Context, title: String): NoteFile? =
        listNotes(ctx).firstOrNull { it.title.equals(title.trim(), ignoreCase = true) }

    fun safeTitle(raw: String): String =
        Regex("\\s+").replace(Regex("[\\\\/:*?\"<>|#^\\[\\]]").replace(raw, " "), " ").trim().trimStart('.').take(120)

    fun createNote(ctx: Context, title: String, body: String = "", s: Space = Session.cur()): NoteFile {
        val base = safeTitle(title).ifEmpty { "Untitled" }
        var name = base
        var i = 1
        while (File(notesDir(ctx, s), "$name.md").exists()) name = "$base ${i++}"
        val f = File(notesDir(ctx, s), "$name.md")
        Crypto.encryptText(f, body)
        return NoteFile(f)
    }

    /** Renames a note and rewrites [[links]] to it in every other note. Null if the name is taken. */
    fun renameNote(ctx: Context, note: NoteFile, newTitleRaw: String): NoteFile? {
        val newTitle = safeTitle(newTitleRaw)
        if (newTitle.isEmpty() || newTitle == note.title) return note
        val target = File(notesDir(ctx), "$newTitle.md")
        if (target.exists() && !target.name.equals(note.file.name, ignoreCase = true)) return null
        val old = note.title
        if (!note.file.renameTo(target)) return null
        val pattern = Regex("\\[\\[" + Regex.escape(old) + "(\\|[^\\]]*)?\\]\\]", RegexOption.IGNORE_CASE)
        for (n in listNotes(ctx)) {
            val src = n.read()
            val out = pattern.replace(src) { "[[" + newTitle + it.groupValues[1] + "]]" }
            if (out != src) {
                val when_ = n.file.lastModified()
                Crypto.encryptText(n.file, out)
                n.file.setLastModified(when_)
            }
        }
        return NoteFile(target)
    }

    /** Notes that link to [title], each with the line that mentions it. One decrypt per note; call off the main thread. */
    fun backlinks(ctx: Context, title: String): List<Pair<NoteFile, String>> {
        val pattern = Regex("(?<!!)\\[\\[" + Regex.escape(title) + "(\\|[^\\]]*)?\\]\\]", RegexOption.IGNORE_CASE)
        return listNotes(ctx).mapNotNull { n ->
            if (n.title.equals(title, ignoreCase = true)) return@mapNotNull null
            val text = n.read()
            if (!pattern.containsMatchIn(text)) null
            else n to (text.lines().firstOrNull { it.contains("[[" + title, ignoreCase = true) } ?: "")
        }
    }

    // ---------- files in the Notes vault ----------

    fun listDocs(ctx: Context): List<DocFile> =
        (docsDir(ctx).listFiles() ?: emptyArray())
            .filter { it.isFile && !it.name.startsWith(".") }
            .sortedByDescending { it.lastModified() }
            .map { DocFile(it) }

    fun findDoc(ctx: Context, name: String): DocFile? {
        if (name.contains('/') || name.startsWith(".")) return null
        return File(docsDir(ctx), name).takeIf { it.isFile }?.let { DocFile(it) }
    }

    /** A free file name in the Notes files folder, keeping the original name where possible. */
    private fun uniqueDoc(ctx: Context, raw: String, s: Space): File {
        val clean = safeTitle(raw).ifEmpty { "file" }
        val base = clean.substringBeforeLast('.', clean)
        val ext = clean.substringAfterLast('.', "").let { if (it.isEmpty() || it == clean) "" else ".$it" }
        var f = File(docsDir(ctx, s), base + ext)
        var i = 2
        while (f.exists()) f = File(docsDir(ctx, s), "$base ($i)$ext").also { i++ }
        return f
    }

    fun renameDoc(ctx: Context, doc: DocFile, raw: String): DocFile? {
        val keepExt = if (doc.ext.isNotEmpty() && !raw.lowercase(Locale.ROOT).endsWith(".${doc.ext}")) "$raw.${doc.ext}" else raw
        val name = safeTitle(keepExt).ifEmpty { return null }
        if (name == doc.name) return doc
        val target = File(docsDir(ctx), name)
        if (target.exists()) return null
        return if (doc.file.renameTo(target)) DocFile(target) else null
    }
}
