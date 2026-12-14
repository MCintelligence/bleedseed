package com.sloplvi.vault

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.io.File

/** The gallery's file operations: albums, recycle bin, rename, batch rename, favourites, moves. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class LibTest {
    private val ctx get() = RuntimeEnvironment.getApplication()
    private val s = Space.REAL
    private val all = Kind.entries.toSet()

    @Before
    fun seed() {
        Session.space = s
        Crypto::class.java.getDeclaredField("dek").apply { isAccessible = true }
            .set(null, javax.crypto.spec.SecretKeySpec(ByteArray(32) { it.toByte() }, "AES"))
        Lib.clearMemory()
        val p = Store.dir(ctx, MediaType.PHOTO, s)
        listOf("a.jpg", "b.jpg", "c.gif").forEach { File(p, it).writeBytes(ByteArray(100)) }
        File(Store.dir(ctx, MediaType.VIDEO, s), "v.mp4").writeBytes(ByteArray(300))
        File(File(Store.dir(ctx, MediaType.VIDEO, s), "Trip").apply { mkdirs() }, "tv.mp4").writeBytes(ByteArray(10))
        File(File(p, "Trip").apply { mkdirs() }, "t.jpg").writeBytes(ByteArray(10))
    }

    private fun names(ref: String, k: Set<Kind> = all) = Lib.items(ctx, ref, k, s).map { it.displayName }.sorted()

    @Test fun albumsMixPhotosAndVideos() {
        assertEquals(listOf("t.jpg", "tv.mp4"), names("Trip"))
        assertEquals(listOf("a.jpg", "b.jpg", "c.gif", "v.mp4"), names(Lib.UNSORTED))
        assertEquals(listOf("c.gif"), names(Lib.UNSORTED, setOf(Kind.GIF)))
        assertEquals(listOf("v.mp4"), names(Lib.UNSORTED, setOf(Kind.VIDEO)))
        assertEquals(6, names(Lib.ALL).size)
        val albums = Lib.albums(ctx, all, SortBy.NAME, true, s).map { it.ref }
        assertEquals(listOf("Trip", Lib.UNSORTED), albums)
        assertEquals(84L, Lib.items(ctx, Lib.UNSORTED, all, s).first { it.displayName == "a.jpg" }.size + 5)   // 100 - 21 header
    }

    @Test fun recycleBinRoundTrip() {
        val t = Lib.items(ctx, "Trip", all, s)
        assertEquals(2, Lib.trash(ctx, t, s))
        assertEquals(emptyList<String>(), names("Trip"))
        assertEquals(listOf("t.jpg", "tv.mp4"), names(Lib.TRASH))
        assertTrue(Lib.daysLeftAll(ctx, s).values.all { it == Lib.TRASH_DAYS })
        assertEquals(Lib.TRASH, Lib.refOf(ctx, Lib.items(ctx, Lib.TRASH, all, s).first()))
        assertEquals(2, Lib.restore(ctx, Lib.items(ctx, Lib.TRASH, all, s), s))
        assertEquals(listOf("t.jpg", "tv.mp4"), names("Trip"))       // back in the album they came from
        Lib.trash(ctx, Lib.items(ctx, "Trip", all, s), s)
        assertEquals(2, Lib.purge(ctx, Lib.items(ctx, Lib.TRASH, all, s), s))
        assertEquals(emptyList<String>(), names(Lib.TRASH))
    }

    @Test fun renameKeepsExtensionAndRefusesClashes() {
        val a = Lib.items(ctx, Lib.UNSORTED, all, s).first { it.displayName == "a.jpg" }
        val r = Lib.rename(ctx, a, "Holiday", s)
        assertNotNull(r); assertEquals("Holiday.jpg", r!!.displayName)
        val b = Lib.items(ctx, Lib.UNSORTED, all, s).first { it.displayName == "b.jpg" }
        assertNull(Lib.rename(ctx, b, "Holiday", s))                      // taken
        assertNull(Lib.rename(ctx, b, "t", s))                            // taken in another album
    }

    @Test fun batchRename() {
        val photos = Lib.sort(Lib.items(ctx, Lib.UNSORTED, setOf(Kind.IMAGE, Kind.GIF), s), SortBy.NAME, true)
        assertEquals(3, Lib.batchRename(ctx, photos, Lib.BatchMode.PREPEND, "x_", s))
        assertEquals(listOf("x_a.jpg", "x_b.jpg", "x_c.gif"), names(Lib.UNSORTED, setOf(Kind.IMAGE, Kind.GIF)))
        val p2 = Lib.sort(Lib.items(ctx, Lib.UNSORTED, setOf(Kind.IMAGE, Kind.GIF), s), SortBy.NAME, true)
        Lib.batchRename(ctx, p2, Lib.BatchMode.APPEND, "_2026", s)
        assertEquals(listOf("x_a_2026.jpg", "x_b_2026.jpg", "x_c_2026.gif"), names(Lib.UNSORTED, setOf(Kind.IMAGE, Kind.GIF)))
        val p3 = Lib.sort(Lib.items(ctx, Lib.UNSORTED, setOf(Kind.IMAGE, Kind.GIF), s), SortBy.NAME, true)
        Lib.batchRename(ctx, p3, Lib.BatchMode.PATTERN, "Bali %n", s)
        assertEquals(listOf("Bali 1.jpg", "Bali 2.jpg", "Bali 3.gif"), names(Lib.UNSORTED, setOf(Kind.IMAGE, Kind.GIF)))
    }

    @Test fun favouritesFollowRenames() {
        val a = Lib.items(ctx, Lib.UNSORTED, all, s).first { it.displayName == "a.jpg" }
        Lib.setFav(ctx, listOf(a), true, s)
        assertEquals(listOf("a.jpg"), names(Lib.FAV))
        Lib.rename(ctx, a, "best", s)
        Lib.clearMemory()                                                  // read back from the encrypted file
        assertEquals(listOf("best.jpg"), names(Lib.FAV))
    }

    @Test fun moveCopyAndAlbums() {
        val a = Lib.items(ctx, Lib.UNSORTED, all, s).filter { it.displayName == "a.jpg" || it.displayName == "v.mp4" }
        assertEquals(2, Lib.moveTo(ctx, a, "Trip", s))
        assertEquals(listOf("a.jpg", "t.jpg", "tv.mp4", "v.mp4"), names("Trip"))
        val b = Lib.items(ctx, Lib.UNSORTED, all, s).first { it.displayName == "b.jpg" }
        assertEquals(1, Lib.copyTo(ctx, listOf(b), "Trip", s))
        assertEquals(5, names("Trip").size)
        assertTrue("b.jpg" in names(Lib.UNSORTED))
        assertEquals("Holidays", Lib.renameAlbum(ctx, "Trip", "Holidays", s))
        assertEquals(5, names("Holidays").size)
        assertEquals(5, Lib.deleteAlbum(ctx, "Holidays", s))
        assertTrue("Holidays" !in Lib.albumNames(ctx, s))
        assertEquals(5, names(Lib.TRASH).size)
    }

    @Test fun naturalOrderAndGroups() {
        assertTrue(Lib.natural("img2", "img10") < 0)
        assertTrue(Lib.natural("IMG_9", "img_10") < 0)
        val rows = Lib.rows(ctx, Lib.items(ctx, Lib.UNSORTED, all, s), Group.TYPE, true, s)
        assertEquals(listOf("GIFs", "Images", "Videos"), rows.filterIsInstance<Lib.Row.Header>().map { it.title })
    }
}
