package com.sloplvi.vault

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayInputStream
import java.io.File

/**
 * The editor's shelf (stickers and saved creations), kept in the vault and encrypted like photos.
 * Each vault (real, decoy) has its own: <vault>/shelf/<id>.png, <id>.thumb, and an encrypted index
 * with the small details (kind, time, outline width, size). Before 3.9 the shelf lived unencrypted in the
 * editor's browser storage; the editor moves those items here on its first start (bleedseed.js).
 */
object Shelf {
    private val ID = Regex("[A-Za-z0-9-]{1,64}")
    private const val MAX_BYTES = 40 * 1024 * 1024

    private fun dir(ctx: Context, s: Space) = File(Store.root(ctx, s), "shelf").apply { mkdirs() }
    private fun index(ctx: Context, s: Space) = File(dir(ctx, s), "index")
    fun validId(id: String) = ID.matches(id)

    /** The index; if it can't be read, rebuilt from the files themselves (details fall back to defaults). */
    private fun read(ctx: Context, s: Space): JSONArray {
        val f = index(ctx, s)
        val parsed = runCatching { if (f.exists()) JSONArray(Crypto.decryptTextOrThrow(f)) else null }.getOrNull()
        val files = (dir(ctx, s).listFiles() ?: emptyArray()).filter { it.isFile && it.name.endsWith(".png") }.associateBy { it.name.removeSuffix(".png") }
        val out = JSONArray()
        val seen = HashSet<String>()
        if (parsed != null) for (i in 0 until parsed.length()) {
            val o = parsed.optJSONObject(i) ?: continue
            val id = o.optString("id"); if (id in files && seen.add(id)) out.put(o)
        }
        for ((id, f) in files) if (seen.add(id) && validId(id))      // on disk but missing from the index
            out.put(JSONObject().put("id", id).put("kind", "sticker").put("t", f.lastModified()).put("border", 16).put("size", 0))
        return out
    }

    private fun write(ctx: Context, s: Space, a: JSONArray) = Crypto.encryptText(index(ctx, s), a.toString())

    @Synchronized
    fun list(ctx: Context, s: Space): String = read(ctx, s).toString()

    /** Stores one item: [png] the image, [thumb] its small preview (PNG or JPEG bytes), [meta] kind/t/border. */
    @Synchronized
    fun put(ctx: Context, s: Space, id: String, meta: JSONObject, png: ByteArray, thumb: ByteArray?): Boolean {
        if (!validId(id) || png.size > MAX_BYTES) return false
        val d = dir(ctx, s)
        Store.writeEncrypted(File(d, "$id.png"), ByteArrayInputStream(png), 0L)
        if (thumb != null && thumb.size < 2 * 1024 * 1024) Store.writeEncrypted(File(d, "$id.thumb"), ByteArrayInputStream(thumb), 0L)
        val a = read(ctx, s)
        val keep = JSONArray()
        for (i in 0 until a.length()) a.optJSONObject(i)?.takeIf { it.optString("id") != id }?.let { keep.put(it) }
        keep.put(JSONObject()
            .put("id", id)
            .put("kind", if (meta.optString("kind") == "photo") "photo" else "sticker")
            .put("t", meta.optLong("t", System.currentTimeMillis()))
            .put("border", meta.optDouble("border", 16.0))
            .put("size", png.size))
        write(ctx, s, keep)
        return true
    }

    @Synchronized
    fun delete(ctx: Context, s: Space, id: String) {
        if (!validId(id)) return
        val d = dir(ctx, s)
        File(d, "$id.png").delete(); File(d, "$id.thumb").delete()
        val a = read(ctx, s)
        val keep = JSONArray()
        for (i in 0 until a.length()) a.optJSONObject(i)?.takeIf { it.optString("id") != id }?.let { keep.put(it) }
        write(ctx, s, keep)
    }

    /** Decrypted image (or its preview) for the editor page; null if there's no such item. */
    fun bytes(ctx: Context, s: Space, id: String, thumb: Boolean): ByteArray? {
        if (!validId(id)) return null
        val d = dir(ctx, s)
        val f = File(d, if (thumb) "$id.thumb" else "$id.png").takeIf { it.isFile } ?: File(d, "$id.png").takeIf { it.isFile } ?: return null
        return runCatching { Crypto.decryptBytes(f) }.getOrNull()
    }
}
