package com.sloplvi.vault

import java.io.File
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.io.RandomAccessFile
import java.security.SecureRandom
import javax.crypto.Cipher
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/**
 * Authenticated, seekable file encryption for media (format v2).
 *
 * The file is cut into fixed-size chunks, each sealed with AES-256-GCM, so any byte can be read by
 * decrypting just the chunk it sits in (videos still seek instantly) and any change to a chunk, a swap
 * of two chunks, or a cut-off end is detected instead of silently decrypting to garbage.
 *
 * Layout: [ "BSE" ][ 2 ][ 'A' ][ 8-byte random prefix ][ chunk size, 4 bytes ][ chunk 0 ][ chunk 1 ] …
 *   chunk i = AES-GCM(plaintext slice i), 16-byte tag at its end
 *   nonce   = prefix || i (4 bytes)      — unique per file (random prefix) and per chunk
 *   AAD     = i (4 bytes) || last (1)    — fixes each chunk's position and marks the true end
 * There is always at least one chunk (an empty file is one empty, tagged chunk), so cutting a file
 * down to nothing is detected too.
 *
 * Pure Java crypto, no Android classes, so it is unit-tested on the JVM (ChunkedGcmTest).
 */
object ChunkedGcm {
    val MAGIC = "BSE".toByteArray(Charsets.US_ASCII)
    const val VERSION: Byte = 2
    const val MODE: Byte = 'A'.code.toByte()
    const val TAG = 16
    private const val PREFIX = 8
    const val HEADER = 3 + 1 + 1 + PREFIX + 4          // 17
    const val DEFAULT_CHUNK = 64 * 1024
    private const val MAX_CHUNK = 4 * 1024 * 1024

    private fun nonce(prefix: ByteArray, i: Long): ByteArray {
        require(i in 0..0xFFFFFFFFL) { "file too large" }
        return ByteArray(12).also {
            System.arraycopy(prefix, 0, it, 0, PREFIX)
            it[8] = (i ushr 24).toByte(); it[9] = (i ushr 16).toByte(); it[10] = (i ushr 8).toByte(); it[11] = i.toByte()
        }
    }

    private fun aad(i: Long, last: Boolean) = byteArrayOf(
        (i ushr 24).toByte(), (i ushr 16).toByte(), (i ushr 8).toByte(), i.toByte(), if (last) 1 else 0,
    )

    private fun readFully(input: InputStream, buf: ByteArray, off: Int, len: Int): Int {
        var got = 0
        while (got < len) {
            val n = input.read(buf, off + got, len - got)
            if (n < 0) break
            got += n
        }
        return got
    }

    /** Encrypts all of [input] to [out]. */
    fun write(out: OutputStream, input: InputStream, key: SecretKey, rng: SecureRandom, chunk: Int = DEFAULT_CHUNK) {
        require(chunk in 1..MAX_CHUNK)
        val prefix = ByteArray(PREFIX).also { rng.nextBytes(it) }
        out.write(MAGIC); out.write(VERSION.toInt()); out.write(MODE.toInt()); out.write(prefix)
        out.write(byteArrayOf((chunk ushr 24).toByte(), (chunk ushr 16).toByte(), (chunk ushr 8).toByte(), chunk.toByte()))
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        val plain = ByteArray(chunk + 1)                       // one byte of look-ahead tells whether a chunk is the last
        val sealed = ByteArray(chunk + TAG)
        var have = readFully(input, plain, 0, chunk + 1)
        var i = 0L
        while (true) {
            val last = have <= chunk
            val n = if (last) have else chunk
            cipher.init(Cipher.ENCRYPT_MODE, key, GCMParameterSpec(TAG * 8, nonce(prefix, i)))
            cipher.updateAAD(aad(i, last))
            out.write(sealed, 0, cipher.doFinal(plain, 0, n, sealed, 0))
            if (last) break
            plain[0] = plain[chunk]                            // carry the look-ahead byte over
            have = 1 + readFully(input, plain, 1, chunk)
            i++
        }
    }

    private class Meta(val prefix: ByteArray, val chunk: Int, val chunks: Long, val plainSize: Long)

    private fun meta(raf: RandomAccessFile): Meta {
        val len = raf.length()
        if (len < HEADER + TAG) throw IOException("damaged file (too short)")
        val h = ByteArray(HEADER); raf.seek(0); raf.readFully(h)
        if (h[0] != MAGIC[0] || h[1] != MAGIC[1] || h[2] != MAGIC[2] || h[3] != VERSION || h[4] != MODE) throw IOException("not a v2 file")
        val chunk = ((h[13].toInt() and 0xFF) shl 24) or ((h[14].toInt() and 0xFF) shl 16) or ((h[15].toInt() and 0xFF) shl 8) or (h[16].toInt() and 0xFF)
        if (chunk !in 1..MAX_CHUNK) throw IOException("damaged file (chunk size)")
        val body = len - HEADER
        val sealed = chunk.toLong() + TAG
        val chunks = (body + sealed - 1) / sealed
        val lastLen = body - (chunks - 1) * sealed
        if (lastLen < TAG) throw IOException("damaged file (cut off)")
        return Meta(h.copyOfRange(5, 5 + PREFIX), chunk, chunks, body - chunks * TAG)
    }

    /** Size of the decrypted content, from the file length alone. */
    fun plainSize(file: File): Long = RandomAccessFile(file, "r").use { meta(it).plainSize }

    /** Random access to the decrypted content; decrypts (and verifies) one chunk at a time, reusing its buffers. */
    class Reader(file: File, private val key: SecretKey) : AutoCloseable {
        private val raf = RandomAccessFile(file, "r")
        private val m = try { meta(raf) } catch (t: Throwable) { raf.close(); throw t }
        private val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        private val sealed = ByteArray(m.chunk + TAG)
        private val plain = ByteArray(m.chunk + TAG)    // some providers want room for the tag even when decrypting
        private var cached = -1L
        private var cachedLen = 0
        val size: Long get() = m.plainSize

        private fun load(i: Long) {
            if (i == cached) return
            val sealedLen = m.chunk.toLong() + TAG
            val n = minOf(sealedLen, raf.length() - HEADER - i * sealedLen).toInt()
            raf.seek(HEADER + i * sealedLen); raf.readFully(sealed, 0, n)
            cipher.init(Cipher.DECRYPT_MODE, key, GCMParameterSpec(TAG * 8, nonce(m.prefix, i)))
            cipher.updateAAD(aad(i, i == m.chunks - 1))
            cached = -1L                                       // stays invalid if the check below throws
            cachedLen = cipher.doFinal(sealed, 0, n, plain, 0) // throws AEADBadTagException if anything was changed
            cached = i
        }

        /** Like MediaDataSource.readAt: bytes copied, or -1 at the end. */
        @Synchronized
        fun readAt(pos: Long, buf: ByteArray, off: Int, len: Int): Int {
            if (len <= 0) return 0
            if (pos >= m.plainSize) { load(m.chunks - 1); return -1 }   // reaching the end also checks the end is genuine
            val i = pos / m.chunk
            load(i)
            val at = (pos - i * m.chunk).toInt()
            val n = minOf(len, cachedLen - at)
            if (n <= 0) return -1
            System.arraycopy(plain, at, buf, off, n)
            return n
        }

        override fun close() = raf.close()
    }

    /** The decrypted content as a stream. Fails (IOException) rather than return altered data. */
    class Stream(file: File, key: SecretKey) : InputStream() {
        private val r = Reader(file, key)
        private var pos = 0L
        override fun read(): Int { val b = ByteArray(1); return if (read(b, 0, 1) < 0) -1 else b[0].toInt() and 0xFF }
        override fun read(b: ByteArray, off: Int, len: Int): Int {
            val n = try { r.readAt(pos, b, off, len) } catch (e: javax.crypto.AEADBadTagException) { throw IOException("file was altered or damaged", e) }
            if (n > 0) pos += n
            return n
        }
        override fun available(): Int = (r.size - pos).coerceIn(0, Int.MAX_VALUE.toLong()).toInt()
        override fun skip(n: Long): Long { val s = n.coerceIn(0, r.size - pos); pos += s; return s }
        override fun close() = r.close()
    }

}
