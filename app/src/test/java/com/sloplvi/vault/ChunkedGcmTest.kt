package com.sloplvi.vault

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.io.RandomAccessFile
import java.security.SecureRandom
import javax.crypto.KeyGenerator

/** Plain JVM tests of the v2 media format: every size, random seeks, and tampering of every kind. */
class ChunkedGcmTest {
    private val rng = SecureRandom()
    private val key = KeyGenerator.getInstance("AES").apply { init(256) }.generateKey()

    private fun seal(data: ByteArray, chunk: Int): File {
        val f = File.createTempFile("cgm", ".bin"); f.deleteOnExit()
        f.outputStream().use { ChunkedGcm.write(it, ByteArrayInputStream(data), key, rng, chunk) }
        return f
    }
    private fun open(f: File) = ChunkedGcm.Stream(f, key).use { it.readBytes() }

    @Test fun roundTripEverySizeAroundChunkEdges() {
        for (chunk in intArrayOf(1, 7, 16, 64)) for (n in 0..(chunk * 4 + 3)) {
            val data = ByteArray(n).also { rng.nextBytes(it) }
            val f = seal(data, chunk)
            assertEquals("size n=$n chunk=$chunk", n.toLong(), ChunkedGcm.plainSize(f))
            assertArrayEquals("n=$n chunk=$chunk", data, open(f))
        }
    }

    @Test fun bigFileDefaultChunkAndRandomSeeks() {
        val data = ByteArray(3 * ChunkedGcm.DEFAULT_CHUNK + 12345).also { rng.nextBytes(it) }
        val f = seal(data, ChunkedGcm.DEFAULT_CHUNK)
        assertArrayEquals(data, open(f))
        ChunkedGcm.Reader(f, key).use { r ->
            assertEquals(data.size.toLong(), r.size)
            repeat(500) {
                val pos = rng.nextInt(data.size).toLong(); val len = 1 + rng.nextInt(200_000)
                val buf = ByteArray(len); var got = 0
                while (got < len) { val n = r.readAt(pos + got, buf, got, len - got); if (n < 0) break; got += n }
                val want = minOf(len.toLong(), data.size - pos).toInt()
                assertEquals(want, got)
                assertArrayEquals(data.copyOfRange(pos.toInt(), pos.toInt() + want), buf.copyOf(got))
            }
            assertEquals(-1, r.readAt(data.size.toLong(), ByteArray(4), 0, 4))
        }
    }

    private fun mustFail(f: File, what: String) {
        try { open(f); fail("$what was not detected") } catch (e: IOException) { /* expected */ } catch (e: javax.crypto.AEADBadTagException) { /* expected */ }
    }

    @Test fun detectsFlippedBitsEverywhere() {
        val data = ByteArray(5 * 100 + 37).also { rng.nextBytes(it) }
        val orig = seal(data, 100).readBytes()
        for (at in ChunkedGcm.HEADER - 12 until orig.size) {      // prefix, chunk size and every body byte
            val f = File.createTempFile("cgm", ".bin"); f.deleteOnExit()
            f.writeBytes(orig.copyOf().also { it[at] = (it[at].toInt() xor 0x01).toByte() })
            mustFail(f, "bit flip at $at")
        }
    }

    @Test fun detectsTruncationAndChunkSwaps() {
        val data = ByteArray(4 * 100).also { rng.nextBytes(it) }   // exactly 4 full chunks
        val orig = seal(data, 100).readBytes()
        val sealed = 100 + ChunkedGcm.TAG
        for (cut in 1..3) {                                          // drop whole chunks from the end
            val f = File.createTempFile("cgm", ".bin"); f.deleteOnExit()
            f.writeBytes(orig.copyOf(orig.size - cut * sealed)); mustFail(f, "dropping $cut chunk(s)")
        }
        run {                                                        // cut in the middle of a chunk
            val f = File.createTempFile("cgm", ".bin"); f.deleteOnExit()
            f.writeBytes(orig.copyOf(orig.size - 5)); mustFail(f, "cut mid-chunk")
        }
        run {                                                        // swap chunks 0 and 1
            val b = orig.copyOf(); val h = ChunkedGcm.HEADER
            val c0 = orig.copyOfRange(h, h + sealed); val c1 = orig.copyOfRange(h + sealed, h + 2 * sealed)
            System.arraycopy(c1, 0, b, h, sealed); System.arraycopy(c0, 0, b, h + sealed, sealed)
            val f = File.createTempFile("cgm", ".bin"); f.deleteOnExit(); f.writeBytes(b); mustFail(f, "chunk swap")
        }
        run {                                                        // an empty file cut to its header
            val e = seal(ByteArray(0), 100).readBytes()
            val f = File.createTempFile("cgm", ".bin"); f.deleteOnExit(); f.writeBytes(e.copyOf(ChunkedGcm.HEADER))
            try { ChunkedGcm.plainSize(f); fail("empty cut not detected") } catch (e: IOException) {}
        }
    }

    @Test fun wrongKeyFails() {
        val f = seal(ByteArray(300).also { rng.nextBytes(it) }, 64)
        val other = KeyGenerator.getInstance("AES").apply { init(256) }.generateKey()
        try { ChunkedGcm.Stream(f, other).use { it.readBytes() }; fail("wrong key accepted") } catch (e: IOException) {}
    }

    @Test fun eachFileGetsItsOwnNoncePrefix() {
        val a = seal(ByteArray(10), 64).readBytes(); val b = seal(ByteArray(10), 64).readBytes()
        assertTrue(!a.copyOfRange(5, 13).contentEquals(b.copyOfRange(5, 13)))
    }

    @Suppress("unused") private fun unused() = RandomAccessFile::class to ByteArrayOutputStream::class
}
