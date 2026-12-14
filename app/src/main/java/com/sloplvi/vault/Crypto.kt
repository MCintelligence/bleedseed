package com.sloplvi.vault

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.media.MediaDataSource
import java.io.ByteArrayInputStream
import java.io.File
import java.io.FileInputStream
import java.io.InputStream
import java.io.OutputStream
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
 *   - media (photos, videos): AES-CTR, so a video can still be seeked without decrypting the whole file
 *   - notes: AES-GCM, which also authenticates the text
 *
 * File layout: [ "BSE" ][ version=1 ][ mode: C=CTR, G=GCM ][ IV ][ ciphertext ].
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
            SecretKeySpec(c.doFinal(blob.copyOfRange(GCM_IV, blob.size)), "AES")
        } else {
            val raw = ByteArray(32).also { rng.nextBytes(it) }
            // The Keystore must choose the IV itself (it rejects caller-supplied IVs for encryption)
            val c = Cipher.getInstance("AES/GCM/NoPadding")
            c.init(Cipher.ENCRYPT_MODE, m)
            val iv = c.iv
            check(iv.size == GCM_IV) { "unexpected IV length ${iv.size}" }
            val wrapped = c.doFinal(raw)
            val tmp = File(dekFile.parentFile, ".dek.tmp")
            tmp.writeBytes(iv + wrapped)
            tmp.renameTo(dekFile)
            SecretKeySpec(raw, "AES")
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
            if (!(h[0] == MAGIC[0] && h[1] == MAGIC[1] && h[2] == MAGIC[2])) null else h
        }
    }.getOrNull()

    fun isEncrypted(file: File): Boolean = header(file) != null

    /** Length of the decrypted content, without decrypting. */
    fun plaintextSize(file: File): Long {
        val h = header(file) ?: return file.length()
        return when (h[4]) {
            MODE_CTR -> file.length() - CTR_HEADER
            MODE_GCM -> file.length() - HEADER - GCM_IV - GCM_TAG / 8
            else -> file.length()
        }
    }

    // ---------- media: AES-CTR ----------

    /** Encrypts [input] into [out] as a CTR-mode vault file. */
    fun encryptTo(out: File, input: InputStream) {
        val iv = ByteArray(CTR_IV).also { rng.nextBytes(it) }
        val c = Cipher.getInstance("AES/CTR/NoPadding")
        c.init(Cipher.ENCRYPT_MODE, key(), IvParameterSpec(iv))
        out.outputStream().use { fos ->
            fos.write(MAGIC); fos.write(VERSION.toInt()); fos.write(MODE_CTR.toInt()); fos.write(iv)
            CipherOut(fos, c).use { input.copyTo(it) }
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
            else -> { raf.close(); FileInputStream(file) }
        }
    }

    fun decryptBytes(file: File): ByteArray = decryptStream(file).use { it.readBytes() }

    /** Random-access decrypted view of a media file, for MediaPlayer/MediaMetadataRetriever. */
    fun dataSource(file: File): MediaDataSource {
        val h = header(file)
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
        tmp.outputStream().use { it.write(MAGIC); it.write(VERSION.toInt()); it.write(MODE_GCM.toInt()); it.write(iv); it.write(body) }
        if (!tmp.renameTo(file)) { file.delete(); tmp.renameTo(file) }
    }

    fun decryptText(file: File): String = runCatching {
        val h = header(file) ?: return file.readText()
        if (h[4] == MODE_GCM) String(gcmDecrypt(file), Charsets.UTF_8) else decryptBytes(file).toString(Charsets.UTF_8)
    }.getOrDefault("")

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

    /** OutputStream that pushes everything through a Cipher; flush/close finishes nothing (CTR needs no final). */
    private class CipherOut(val sink: OutputStream, val cipher: Cipher) : OutputStream() {
        override fun write(b: Int) = write(byteArrayOf(b.toByte()), 0, 1)
        override fun write(b: ByteArray, off: Int, len: Int) {
            cipher.update(b, off, len)?.let { sink.write(it) }
        }
        override fun close() {
            runCatching { cipher.doFinal() }.getOrNull()?.let { if (it.isNotEmpty()) sink.write(it) }
        }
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
        private var win = ByteArray(0)
        private val raw = ByteArray(WINDOW)

        override fun getSize() = plainLen

        @Synchronized
        override fun readAt(position: Long, buffer: ByteArray, offset: Int, size: Int): Int {
            if (position >= plainLen || size <= 0) return if (size == 0) 0 else -1
            if (winStart < 0 || position < winStart || position >= winStart + win.size) fill(position)
            val inWin = (position - winStart).toInt()
            val n = minOf(size, win.size - inWin)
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
            win = cipher.doFinal(raw, 0, got)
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
