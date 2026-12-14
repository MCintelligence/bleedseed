package com.sloplvi.vault

import android.app.Activity
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Canvas
import android.view.View
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import org.robolectric.shadows.ShadowLooper
import java.io.File

/**
 * Renders each screen to a PNG in build/screens (light and dark) so the layout can be checked
 * without a phone. Run: ./gradlew testDebugUnitTest
 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [34], qualifiers = "w393dp-h852dp-xxhdpi")
class ScreensTest {
    private val out = File(System.getProperty("user.dir"), "build/screens").apply { mkdirs() }
    private val ctx get() = RuntimeEnvironment.getApplication()

    @Before
    fun seed() {
        Session.space = Space.REAL
        // no Android Keystore under Robolectric: give Crypto a plain test key
        Crypto::class.java.getDeclaredField("dek").apply { isAccessible = true }
            .set(null, javax.crypto.spec.SecretKeySpec(ByteArray(32) { it.toByte() }, "AES"))
        File(Store.dir(ctx, MediaType.PHOTO), "Trip").mkdirs()
        File(Store.dir(ctx, MediaType.PHOTO), "Family").mkdirs()
        val photos = Store.dir(ctx, MediaType.PHOTO)
        val jpg = javaClass.classLoader!!.getResourceAsStream("sample.jpg")!!.readBytes()
        val png = javaClass.classLoader!!.getResourceAsStream("sticker.png")!!.readBytes()
        repeat(7) { File(photos, "p$it.jpg").apply { writeBytes(jpg); setLastModified(System.currentTimeMillis() - it * 86_400_000L * 3) } }
        repeat(3) { File(File(photos, "Trip"), "t$it.jpg").writeBytes(jpg) }
        File(File(photos, "Family"), "f0.jpg").writeBytes(jpg)
        File(photos, "sticker.png").writeBytes(png)
        Store.createNote(ctx, "Trip ideas", "# Trip ideas\nPlaces for **next year**, see [[Packing]].\n\n- [ ] Book flights\n- [x] Renew passport\n- Bali #travel\n\n![[photo/p1.jpg]]\n\n> Go somewhere new #travel")
        Store.createNote(ctx, "Packing", "- Charger\n- Camera\n\nLinked from [[Trip ideas]] #travel")
        Store.createNote(ctx, "Recipes", "Mum's soto ayam, ==extra lime== #food")
    }

    private fun <T : Activity> shot(cls: Class<T>, name: String, intent: Intent = Intent(ctx, cls), prep: (T) -> Unit = {}) {
        for (night in listOf(false, true)) {
            RuntimeEnvironment.setQualifiers(if (night) "+night" else "+notnight")
            Session.space = Space.REAL          // the previous pass locked the vault when it stopped
            val ctl = Robolectric.buildActivity(cls, intent).create().start().resume().visible()
            val act = ctl.get()
            repeat(6) { Thread.sleep(150); ShadowLooper.idleMainLooper() }   // let background loads land
            prep(act)
            ShadowLooper.idleMainLooper()
            val root: View = act.window.decorView
            val w = 1080; val h = 2340
            root.measure(View.MeasureSpec.makeMeasureSpec(w, View.MeasureSpec.EXACTLY), View.MeasureSpec.makeMeasureSpec(h, View.MeasureSpec.EXACTLY))
            root.layout(0, 0, w, h)
            ShadowLooper.idleMainLooper()
            root.measure(View.MeasureSpec.makeMeasureSpec(w, View.MeasureSpec.EXACTLY), View.MeasureSpec.makeMeasureSpec(h, View.MeasureSpec.EXACTLY))
            root.layout(0, 0, w, h)
            val bmp = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
            val canvas = Canvas(bmp)
            root.draw(canvas)
            org.robolectric.shadows.ShadowDialog.getLatestDialog()?.takeIf { it.isShowing }?.window?.decorView?.let { d ->
                canvas.drawColor(0x88000000.toInt())
                val dw = w - 2 * 55
                d.measure(View.MeasureSpec.makeMeasureSpec(dw, View.MeasureSpec.EXACTLY), View.MeasureSpec.makeMeasureSpec(h, View.MeasureSpec.AT_MOST))
                d.layout(0, 0, dw, d.measuredHeight)
                canvas.save(); canvas.translate(55f, (h - d.measuredHeight) / 2f); d.draw(canvas); canvas.restore()
            }
            File(out, "$name-${if (night) "dark" else "light"}.png").outputStream().use { bmp.compress(Bitmap.CompressFormat.PNG, 100, it) }
            ctl.pause().stop().destroy()
        }
    }

    @Test fun setup() = shot(UnlockActivity::class.java, "1-unlock")
    @Test fun home() = shot(VaultActivity::class.java, "2-home")
    @Test fun homeMedia() = shot(VaultActivity::class.java, "2b-home-media", Intent(ctx, VaultActivity::class.java).putExtra(VaultActivity.EXTRA_TAB, 1))
    @Test fun homeStory() = shot(VaultActivity::class.java, "2c-home-story", Intent(ctx, VaultActivity::class.java).putExtra(VaultActivity.EXTRA_TAB, 2))
    private fun gal(ref: String) = Intent(ctx, GalleryActivity::class.java).putExtra(GalleryActivity.EXTRA_REF, ref)
    @Test fun albums() = shot(AlbumsActivity::class.java, "3-albums",
        Intent(ctx, AlbumsActivity::class.java).putExtra(GalleryActivity.EXTRA_TYPE, "PHOTO"))
    @Test fun albumsList() { Lib.prefs(ctx).albumList = true; shot(AlbumsActivity::class.java, "3b-albums-list",
        Intent(ctx, AlbumsActivity::class.java).putExtra(GalleryActivity.EXTRA_TYPE, "PHOTO")); Lib.prefs(ctx).albumList = false }
    @Test fun unsorted() = shot(GalleryActivity::class.java, "4-unsorted", gal(Lib.UNSORTED))
    @Test fun grouped() { Lib.prefs(ctx).group = Group.DAY; shot(GalleryActivity::class.java, "4b-grouped", gal(Lib.UNSORTED)); Lib.prefs(ctx).group = Group.NONE }
    @Test fun listView() { Lib.prefs(ctx).mediaList = true; shot(GalleryActivity::class.java, "4c-list", gal(Lib.UNSORTED)); Lib.prefs(ctx).mediaList = false }
    @Test fun sortSheet() = shot(GalleryActivity::class.java, "4d-sort", gal(Lib.UNSORTED)) { a ->
        a.radioSheet("Sort by", listOf("Name", "Date modified", "Size"), 1, false) { _, _ -> }
    }
    @Test fun batch() = shot(GalleryActivity::class.java, "4e-batch", gal(Lib.UNSORTED)) { a ->
        a.batchRenameSheet(Lib.items(ctx, Lib.UNSORTED, Kind.entries.toSet(), Space.REAL)) { _, _ -> }
    }
    @Test fun emptyBin() = shot(GalleryActivity::class.java, "4f-bin", gal(Lib.TRASH))
    @Test fun viewer() = shot(ViewerActivity::class.java, "5-viewer",
        Intent(ctx, ViewerActivity::class.java).putExtra(ViewerActivity.EXTRA_NAME, "p1.jpg").putExtra(GalleryActivity.EXTRA_REF, Lib.UNSORTED))
    @Test fun hideDialog() = shot(VaultActivity::class.java, "9b-hide-dialog") { a ->
        a.choose("Hidden from other galleries", "Files in Public stay unencrypted either way, and any file manager can open them.", "Show in galleries", "Cancel", onYes = {})
    }
    @Test fun notes() = shot(NotesActivity::class.java, "6-notes")
    @Test fun noteRead() = shot(NoteActivity::class.java, "7-note-read",
        Intent(ctx, NoteActivity::class.java).putExtra(NoteActivity.EXTRA_TITLE, "Trip ideas"))
    @Test fun noteEdit() = shot(NoteActivity::class.java, "8-note-edit",
        Intent(ctx, NoteActivity::class.java).putExtra(NoteActivity.EXTRA_TITLE, "Trip ideas").putExtra(NoteActivity.EXTRA_EDIT, true))
    @Test fun dialog() = shot(VaultActivity::class.java, "9-dialog") { a ->
        a.confirm("Delete this photo?", "It'll be permanently removed from BleedSeed.", "Delete") {}
    }
}
