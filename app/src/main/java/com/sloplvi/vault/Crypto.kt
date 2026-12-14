package com.sloplvi.vault

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.media.MediaDataSource
import java.io.ByteArrayInputStream
import java.io.File
import java.io.FileInputStream
import java.io.InputStream
import java.io.RandomAccessFile
import java.security.KeyStore
import java.security.SecureRandom
import javax.crypto.Cipher
import javax.crypto.CipherInputStream
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.IvParameterSpec
import javax.crypto.spec.SecretKeySpec

/**
 * At-rest encryption for everything in the vault.
 *
 * Envelope scheme: a hardware-backed AES key in the Android Keystore (never leaves secure hardware)
 * wraps a random 256-bit data key (the DEK). The DEK does the file work:
 *   - media (photos, videos), from 3.7: chunked AES-GCM (ChunkedGcm.kt): seekable and tamper-evident
 *   - media written before 3.7: AES-CTR (still read; seekable but not tamper-evident)
 *   - notes: AES-GCM, which also authenticates the text
 *
 * File layout v1: [ "BSE" ][ 1 ][ mode: C=CTR, G=GCM ][ IV ][ ciphertext ].  v2: see ChunkedGcm.
 * A file that doesn't start with the magic is treated as plaintext, so anything saved by an
 * earlier build still opens; everything written from now on is encrypted.
 */
object Crypto {
    private const val MASTER_ALIAS = "bleedseed.master.v1"
    private const val KEYSTORE = "AndroidKeyStore"
    private val MAGIC = "BSE".toByteArray(Charsets.US_ASCII)   // 3 bytes
    private const val VERSION = 1.toByte()
    private const val MODE_CTR = 'C'.code.toByte()
    private const val MODE_GCM = 'G'.code.toByte()
    private const val CTR_IV = 16
    private const val GCM_IV = 12
    private const val GCM_TAG = 128
    private const val HEADER = 5                                // magic(3) + version(1) + mode(1)
    private const val CTR_HEADER = HEADER + CTR_IV              // 21
    private val rng = SecureRandom()

    @Volatile private var dek: SecretKey? = null

    // ---------- keys ----------

    private fun master(): SecretKey {
        val ks = KeyStore.getInstance(KEYSTORE).apply { load(null) }
        (ks.getKey(MASTER_ALIAS, null) as? SecretKey)?.let { return it }
        val gen = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, KEYSTORE)
        gen.init(
            KeyGenParameterSpec.Builder(MASTER_ALIAS, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .setKeySize(256)
                .build(),
        )
        return gen.generateKey()
    }

    /** Loads the data key, creating and wrapping a fresh one on first run. Call once at startup. */
    @Synchronized
    fun init(ctx: Context): SecretKey {
        dek?.let { return it }
        val dekFile = File(Store.root(ctx, Space.REAL), ".dek")   // one key for both vaults, fixed location
        val m = master()
        val key = if (dekFile.exists()) {
            val blob = dekFile.readBytes()
            val iv = blob.copyOfRange(0, GCM_IV)
            val c = Cipher.getInstance("AES/GCM/NoPadding")
            c.init(Cipher.DECRYPT_MODE, m, GCMParameterSpec(GCM_TAG, iv))
            val raw = c.doFinal(blob, GCM_IV, blob.size - GCM_IV)
            try { SecretKeySpec(raw, "AES") } finally { java.util.Arrays.fill(raw, 0) }   // the spec keeps its own copy
        } else {
            val raw = ByteArray(32).also { rng.nextBytes(it) }
            // The Keystore must choose the IV itself (it rejects caller-supplied IVs for encryption)
            val c = Cipher.getInstance("AES/GCM/NoPadding")
            c.init(Cipher.ENCRYPT_MODE, m)
            val iv = c.iv
            check(iv.size == GCM_IV) { "unexpected IV length ${iv.size}" }
            val wrapped = c.doFinal(raw)
            val tmp = File(dekFile.parentFile, ".dek.tmp")
            java.io.FileOutputStream(tmp).use { it.write(iv); it.write(wrapped); it.flush(); it.fd.sync() }   // on disk before it's used
            if (!tmp.renameTo(dekFile)) { tmp.delete(); java.util.Arrays.fill(raw, 0); throw java.io.IOException("could not save the vault key") }
            try { SecretKeySpec(raw, "AES") } finally { java.util.Arrays.fill(raw, 0) }
        }
        dek = key
        return key
    }

    @Volatile private var appCtx: Context? = null
    @Volatile var initError: Throwable? = null
        private set

    /** Records the context so the key can be loaded on demand. Cheap; never touches the Keystore. */
    fun attach(ctx: Context) {
        if (appCtx == null) appCtx = ctx.applicationContext
    }

    /** Loads the key now (call off the main thread), keeping any setup error visible. */
    fun start(ctx: Context): Boolean {
        attach(ctx)
        return try { init(ctx.applicationContext); initError = null; true } catch (t: Throwable) { initError = t; false }
    }

    private fun key(): SecretKey = dek ?: appCtx?.let { init(it) } ?: throw IllegalStateException("Crypto not started")

    /** Forgets the unwrapped data key when the vault locks; it is unwrapped again when next needed. */
    @Synchronized fun lock() { dek = null }

    /** Encrypts any plaintext files left by an earlier build, so nothing stays unencrypted at rest. */
    fun migrate(ctx: Context) {
        val prefs = ctx.getSharedPreferences("vault_settings", Context.MODE_PRIVATE)
        if (prefs.getBoolean("migrated_v1", false)) return          // only ever needs one full pass
        var failed = false
        // only builds before 1.2 left plaintext, and they had no decoy vault or albums
        val media = MediaType.entries.flatMap { t -> (Store.dir(ctx, t, Space.REAL).listFiles() ?: emptyArray()).map { t to it } }
        for ((_, f) in media) {
            if (f.isFile && !f.name.startsWith(".") && !isEncrypted(f)) runCatching {
                val tmp = File(f.parentFile, ".${f.name}.mig")
                FileInputStream(f).use { encryptTo(tmp, it) }
                val mod = f.lastModified()
                if (tmp.renameTo(f)) f.setLastModified(mod) else { tmp.delete(); failed = true }
            }.onFailure { failed = true }
        }
        (Store.notesDir(ctx, Space.REAL).listFiles() ?: emptyArray()).forEach { f ->
            if (f.isFile && f.extension == "md" && !isEncrypted(f)) runCatching {
                val mod = f.lastModified()
                encryptText(f, f.readText())
                f.setLastModified(mod)
            }.onFailure { failed = true }
        }
        if (!failed) prefs.edit().putBoolean("migrated_v1", true).apply()
    }

    // ---------- detection ----------

    private fun header(file: File): ByteArray? = runCatching {
        FileInputStream(file).use { input ->
            val h = ByteArray(HEADER)
            if (input.read(h) < HEADER) return null
            if (!(h[0] == MAGIC[0] && h[1] == MAGIC[1] && h[2] == MAGIC[2])) null else h   // h[3] version, h[4] mode
        }
    }.getOrNull()

    fun isEncrypted(file: File): Boolean = header(file) != null

    /** Length of the decrypted content, without decrypting. */
    fun plaintextSize(file: File): Long {
        val h = header(file) ?: return file.length()
        return when (h[4]) {
            MODE_CTR -> file.length() - CTR_HEADER
            MODE_GCM -> file.length() - HEADER - GCM_IV - GCM_TAG / 8
            ChunkedGcm.MODE -> runCatching { ChunkedGcm.plainSize(file) }.getOrDefault(0L)
            else -> file.length()
        }
    }

    // ---------- media: AES-CTR ----------

    /** Encrypts [input] into [out] as a v2 (chunked AES-GCM) vault file, synced to disk. */
    fun encryptTo(out: File, input: InputStream) {
        java.io.FileOutputStream(out).use { fos ->
            val b = java.io.BufferedOutputStream(fos, 256 * 1024)
            ChunkedGcm.write(b, input, key(), rng)
            b.flush(); fos.fd.sync()
        }
    }

    fun encryptBytes(out: File, bytes: ByteArray) = encryptTo(out, ByteArrayInputStream(bytes))

    /** A stream of the decrypted contents of [file]; plaintext files stream straight through. */
    fun decryptStream(file: File): InputStream {
        val h = header(file) ?: return FileInputStream(file)
        val raf = FileInputStream(file)
        return when (h[4]) {
            MODE_CTR -> {
                readFully(raf, ByteArray(HEADER))        // consume the header
                val iv = ByteArray(CTR_IV); readFully(raf, iv)
                val c = Cipher.getInstance("AES/CTR/NoPadding")
                c.init(Cipher.DECRYPT_MODE, key(), IvParameterSpec(iv))
                CipherInputStream(raf, c)
            }
            MODE_GCM -> ByteArrayInputStream(gcmDecrypt(file)).also { raf.close() }
            ChunkedGcm.MODE -> { raf.close(); ChunkedGcm.Stream(file, key()) }
            else -> { raf.close(); FileInputStream(file) }
        }
    }

    fun decryptBytes(file: File): ByteArray = decryptStream(file).use { it.readBytes() }

    /** Random-access decrypted view of a media file, for MediaPlayer/MediaMetadataRetriever. */
    fun dataSource(file: File): MediaDataSource {
        val h = header(file)
        if (h != null && h[4] == ChunkedGcm.MODE) return GcmDataSource(ChunkedGcm.Reader(file, key()))
        if (h == null || h[4] != MODE_CTR) return PlainDataSource(file)
        val iv = ByteArray(CTR_IV)
        RandomAccessFile(file, "r").use { it.seek(HEADER.toLong()); it.readFully(iv) }
        return CtrDataSource(file, key(), iv, CTR_HEADER)
    }

    // ---------- notes: AES-GCM ----------

    fun encryptText(file: File, text: String) {
        val iv = ByteArray(GCM_IV).also { rng.nextBytes(it) }
        val c = Cipher.getInstance("AES/GCM/NoPadding")
        c.init(Cipher.ENCRYPT_MODE, key(), GCMParameterSpec(GCM_TAG, iv))
        val body = c.doFinal(text.toByteArray(Charsets.UTF_8))
        val tmp = File(file.parentFile, ".${file.name}.tmp")
        java.io.FileOutputStream(tmp).use { it.write(MAGIC); it.write(VERSION.toInt()); it.write(MODE_GCM.toInt()); it.write(iv); it.write(body); it.flush(); it.fd.sync() }
        if (!tmp.renameTo(file)) { tmp.delete(); throw java.io.IOException("could not save ${file.name}") }   // rename replaces the old note atomically
    }

    /** Best effort, for lists and search: a note that can't be read shows as empty. Never save based on this. */
    fun decryptText(file: File): String = runCatching { decryptTextOrThrow(file) }.getOrDefault("")

    /** For the note editor: throws instead of returning "", so a read failure can never be saved over the note. */
    fun decryptTextOrThrow(file: File): String {
        if (!file.exists()) return ""
        val h = header(file) ?: return file.readText()
        return if (h[4] == MODE_GCM) String(gcmDecrypt(file), Charsets.UTF_8) else decryptBytes(file).toString(Charsets.UTF_8)
    }

    private fun gcmDecrypt(file: File): ByteArray {
        val all = file.readBytes()
        val iv = all.copyOfRange(HEADER, HEADER + GCM_IV)
        val c = Cipher.getInstance("AES/GCM/NoPadding")
        c.init(Cipher.DECRYPT_MODE, key(), GCMParameterSpec(GCM_TAG, iv))
        return c.doFinal(all, HEADER + GCM_IV, all.size - HEADER - GCM_IV)
    }

    // ---------- helpers ----------

    private fun readFully(input: InputStream, buf: ByteArray) {
        var off = 0
        while (off < buf.size) {
            val n = input.read(buf, off, buf.size - off)
            if (n < 0) break
            off += n
        }
    }

    private class GcmDataSource(private val r: ChunkedGcm.Reader) : MediaDataSource() {
        override fun getSize() = r.size
        override fun readAt(position: Long, buffer: ByteArray, offset: Int, size: Int): Int =
            try { r.readAt(position, buffer, offset, size) } catch (e: java.security.GeneralSecurityException) { throw java.io.IOException("file was altered or damaged", e) }
        override fun close() = r.close()
    }

    private class PlainDataSource(file: File) : MediaDataSource() {
        private val raf = RandomAccessFile(file, "r")
        override fun getSize() = raf.length()
        override fun readAt(position: Long, buffer: ByteArray, offset: Int, size: Int): Int {
            if (position >= raf.length()) return -1
            raf.seek(position)
            return raf.read(buffer, offset, size)
        }
        override fun close() = raf.close()
    }

    /**
     * Seekable decrypting view for MediaPlayer / MediaMetadataRetriever. They issue thousands of small
     * reads, so this keeps one Cipher and decrypts a 256 KB window at a time, serving reads from memory.
     */
    private class CtrDataSource(file: File, val k: SecretKey, val iv: ByteArray, val headerLen: Int) : MediaDataSource() {
        private val raf = RandomAccessFile(file, "r")
        private val plainLen = raf.length() - headerLen
        private val cipher = Cipher.getInstance("AES/CTR/NoPadding")
        private var winStart = -1L
        private val win = ByteArray(WINDOW)          // both buffers reused: no garbage while scrubbing a video
        private var winLen = 0
        private val raw = ByteArray(WINDOW)

        override fun getSize() = plainLen

        @Synchronized
        override fun readAt(position: Long, buffer: ByteArray, offset: Int, size: Int): Int {
            if (position >= plainLen || size <= 0) return if (size == 0) 0 else -1
            if (winStart < 0 || position < winStart || position >= winStart + winLen) fill(position)
            val inWin = (position - winStart).toInt()
            val n = minOf(size, winLen - inWin)
            if (n <= 0) return -1
            System.arraycopy(win, inWin, buffer, offset, n)
            return n
        }

        private fun fill(position: Long) {
            val start = position / 16 * 16                     // CTR window must start on a block
            val len = minOf(WINDOW.toLong(), plainLen - start).toInt()
            raf.seek(headerLen + start)
            var got = 0
            while (got < len) {
                val r = raf.read(raw, got, len - got)
                if (r < 0) break
                got += r
            }
            cipher.init(Cipher.DECRYPT_MODE, k, IvParameterSpec(ctrCounter(iv, start / 16)))
            winLen = cipher.doFinal(raw, 0, got, win, 0)
            winStart = start
        }

        override fun close() = raf.close()

        companion object { const val WINDOW = 256 * 1024 }
    }
}

/** CTR counter block = IV treated as a 128-bit big-endian integer, plus [blocks]. */
private fun ctrCounter(iv: ByteArray, blocks: Long): ByteArray {
    val c = iv.copyOf()
    var carry = blocks
    var i = iv.size - 1
    while (i >= 0 && carry != 0L) {
        val sum = (c[i].toLong() and 0xFF) + (carry and 0xFF)
        c[i] = (sum and 0xFF).toByte()
        carry = (carry ushr 8) + (sum ushr 8)
        i--
    }
    return c
}
