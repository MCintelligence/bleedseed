package com.sloplvi.vault

import android.content.Intent
import android.content.res.ColorStateList
import android.graphics.Color
import android.os.Bundle
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.WindowInsets
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import androidx.recyclerview.widget.RecyclerView
import androidx.viewpager2.widget.ViewPager2
import org.json.JSONArray
import org.json.JSONObject

/**
 * BleedSeed's home: the photo editor is the main screen, with Media and Notes as two more tabs.
 * Tap a tab in the bottom bar, or swipe left and right. While the editor has something open
 * (a photo, a tool, Settings) the bar steps aside and swiping is off, so the canvas keeps every gesture.
 * The vault's own settings live at the top of the editor's Settings screen.
 * The screen draws at once; the editor, the key and auto-import load only after the first frame.
 */
class VaultActivity : VaultBase(), EditorHost {
    companion object {
        private const val REQ_TREE = 40
        private const val REQ_OVERLAY = 42
        const val EXTRA_TAB = "tab"
        private val TABS = listOf(
            Triple("Brain", R.drawable.ic_wand, 0),
            Triple("Media", R.drawable.ic_photos, 1),
            Triple("Story", R.drawable.ic_notes, 2),
        )
    }

    private lateinit var root: LinearLayout
    private lateinit var pager: ViewPager2
    private lateinit var nav: LinearLayout
    private val navItems = ArrayList<Pair<ImageView, TextView>>()
    private lateinit var editor: EditorPage
    private lateinit var pages: List<Page>
    private val built = BooleanArray(3)
    private val holders = arrayOfNulls<FrameLayout>(3)
    private var editorOnHome = true
    private var editorColor = 0
    private var firstResume = true

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (isFinishing) return
        editorColor = C.BG
        editor = EditorPage(this, Intent(), this)
        pages = listOf(editor, AlbumsPage(this, Intent(), embedded = true), NotesPage(this, Intent(), embedded = true))

        pager = ViewPager2(this).apply {
            adapter = Tabs()
            offscreenPageLimit = 2
            registerOnPageChangeCallback(object : ViewPager2.OnPageChangeCallback() {
                override fun onPageSelected(position: Int) = onTab(position)
            })
        }
        nav = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
            setPadding(dp(8), dp(6), dp(8), dp(6))
            setBackgroundColor(C.BG)
        }
        TABS.forEach { (label, icon, i) ->
            val ic = ImageView(this).apply {
                setImageResource(icon)
                val p = dp(5); setPadding(dp(18), p, dp(18), p)
            }
            val tx = text(label, 12f, C.TEXT2, W.BOLD, center = true)
            val item = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                gravity = Gravity.CENTER
                setPadding(0, dp(4), 0, dp(4))
                ripple(dp(16).toFloat())
                contentDescription = label
                setOnClickListener { showTab(i) }
                addView(ic, LinearLayout.LayoutParams(-2, dp(32)))
                addView(tx, LinearLayout.LayoutParams(-2, -2).apply { topMargin = dp(3) })
            }
            nav.addView(item, LinearLayout.LayoutParams(0, -2, 1f))
            navItems.add(ic to tx)
        }
        val line = View(this).apply { setBackgroundColor(C.LINE) }

        root = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setBackgroundColor(C.BG) }
        root.addView(pager, LinearLayout.LayoutParams(-1, 0, 1f))
        root.addView(line, LinearLayout.LayoutParams(-1, 1))
        root.addView(nav, LinearLayout.LayoutParams(-1, -2))
        root.setOnApplyWindowInsetsListener { v, insets ->
            val bars = insets.getInsets(WindowInsets.Type.systemBars() or WindowInsets.Type.displayCutout())
            val ime = insets.getInsets(WindowInsets.Type.ime())
            v.setPadding(bars.left, bars.top, bars.right, maxOf(bars.bottom, ime.bottom))
            insets
        }
        setContentView(root)

        val start = intent.getIntExtra(EXTRA_TAB, 0)
        build(start)
        pager.setCurrentItem(start, false)
        onTab(start)
        // the other tabs get built once the first screen is up, so swiping to them is instant
        root.postDelayed({ if (!isFinishing) (0..2).forEach { build(it) } }, 600)
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        if (intent.hasExtra(EXTRA_TAB)) showTab(intent.getIntExtra(EXTRA_TAB, 0))
    }

    fun showTab(i: Int) {
        build(i)
        pager.setCurrentItem(i, true)
    }

    /** Builds a tab's content the first time it's needed. */
    private fun build(i: Int) {
        if (built[i]) return
        built[i] = true
        pages[i].create()
        holders[i]?.let { attach(i, it) }
        if (i != 0 && !firstResume) pages[i].onResume()
    }

    private fun attach(i: Int, holder: FrameLayout) {
        if (!built[i]) return
        val v = pages[i].view
        if (v.parent === holder) return
        (v.parent as? ViewGroup)?.removeView(v)
        holder.addView(v, FrameLayout.LayoutParams(-1, -1))
    }

    private fun onTab(i: Int) {
        build(i)
        navItems.forEachIndexed { k, (ic, tx) ->
            val on = k == i
            ic.imageTintList = ColorStateList.valueOf(if (on) C.ACCENT else C.TEXT2)
            ic.background = if (on) rounded(C.ACCENT_SOFT, dp(16).toFloat()) else null
            tx.setTextColor(if (on) C.ACCENT else C.TEXT2)
        }
        if (i != 0) pages[i].onResume()      // lists refresh when you come to them
        chrome()
    }

    /** The bottom bar and swiping follow the editor: hidden and off while it has something open. */
    private fun chrome() {
        val editing = pager.currentItem == 0 && !editorOnHome
        nav.visibility = if (editing) View.GONE else View.VISIBLE
        (nav.parent as ViewGroup).getChildAt(1).visibility = nav.visibility
        pager.isUserInputEnabled = !editing
        val top = if (pager.currentItem == 0) editorColor else C.BG
        root.setBackgroundColor(top)
        val lum = (Color.red(top) * 299 + Color.green(top) * 587 + Color.blue(top) * 114) / 1000
        styleBars(lightIcons = lum < 140)
    }

    override fun onResume() {
        super.onResume()
        if (isFinishing) return
        pages.forEachIndexed { i, p -> if (built[i] && (i == 0 || i == pager.currentItem)) p.onResume() }
        if (firstResume) {
            firstResume = false
            Warmup.afterFirstFrame(this) { loadInBackground() }
            window.decorView.postDelayed({ if (!isFinishing) removeOldBrowserData() }, 2500)
        } else importSoon(force = false)
    }

    override fun onPause() {
        super.onPause()
        if (built[0]) editor.onPause()
    }

    override fun onDestroy() {
        importer.shutdown()
        pages.forEachIndexed { i, p -> if (built[i]) p.onDestroy() }
        super.onDestroy()
    }

    @Deprecated("Deprecated in Java")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        @Suppress("DEPRECATION") super.onActivityResult(requestCode, resultCode, data)
        onTreePicked(requestCode, resultCode, data)
        if (requestCode == REQ_OVERLAY) {
            toast(if (Overlay.allowed(this)) "Done. Lock BleedSeed and dial *#*#your code#*#* to test it" else "Without it, the dialer code can't open BleedSeed")
            refresh()
        }
        pages.forEachIndexed { i, p -> if (built[i]) p.onActivityResult(requestCode, resultCode, data) }
    }

    @Deprecated("Deprecated in Java")
    override fun onBackPressed() {
        val i = pager.currentItem
        if (pages[i].onBack()) return          // the editor answers asynchronously and calls editorExit()
        if (i != 0) { showTab(0); return }
        @Suppress("DEPRECATION") super.onBackPressed()
    }

    // ---------- EditorHost ----------

    override fun editorExit() { if (pager.currentItem == 0) finish() }

    override fun editorHome(onHome: Boolean) { editorOnHome = onHome; chrome() }

    override fun editorBars(color: Int) { editorColor = color; chrome() }

    override fun vaultRows(): String {
        val rows = JSONArray()
        fun row(id: String, title: String, value: String) = rows.put(JSONObject().put("id", id).put("title", title).put("value", value))
        row("icon", "Launcher icon", if (Store.iconHidden(this)) "Hidden · tap to show"
            else if (Overlay.canHideIcon(this)) "Visible · tap to hide" else "Visible · test the dialer code first")
        row("code", "Code", "•••• · on the lock screen, or dial *#*#code#*#* · tap to change")
        row("dial", "Dialer code", if (Overlay.allowed(this))
            (if (Store.codeVerified(this, Space.REAL)) "Working · dial *#*#your code#*#*" else "Allowed · not tested yet")
            else "Off · tap to allow")
        row("import", "Auto-import folder", AutoImport.folderLabel(this)?.let {
            if (Store.folderPublic(this)) "$it · Public album" else "$it · encrypting new files"
        } ?: "Off · tap to set up")
        // the decoy is managed only from the real vault; inside the decoy this row doesn't exist
        if (Session.cur() == Space.REAL)
            row("decoy", "Decoy vault", if (Store.decoyOn(this)) "On · its own code" else "Off · tap to set up")
        return rows.toString()
    }

    override fun vaultTap(id: String) = when (id) {
        "icon" -> toggleIcon()
        "code" -> changeCode { refresh() }
        "dial" -> configureDialer()
        "import" -> configureImport()
        "decoy" -> if (Session.cur() == Space.REAL) configureDecoy() else Unit
        else -> Unit
    }

    /** Settings changed: the editor's Settings screen redraws the vault rows. */
    private fun refresh() { if (built[0]) editor.settingsChanged() }

    // ---------- background work ----------

    /** 1.9 removed the browser: clear what its profiles left behind (once, only if anything is there). */
    private fun removeOldBrowserData() {
        val dir = java.io.File(applicationInfo.dataDir, "app_webview/Profiles")
        if (!java.io.File(dir, "b1").exists() && !java.io.File(dir, "b2").exists()) return
        runCatching {
            if (androidx.webkit.WebViewFeature.isFeatureSupported(androidx.webkit.WebViewFeature.MULTI_PROFILE)) {
                val store = androidx.webkit.ProfileStore.getInstance()
                listOf("b1", "b2").forEach { runCatching { store.deleteProfile(it) } }
            }
        }
        listOf("b1", "b2").forEach { java.io.File(dir, it).deleteRecursively() }
    }

    /** Auto-import in the background: one scan at a time, and on returning to this screen at most every 20 s. */
    private fun importSoon(force: Boolean) {
        val now = android.os.SystemClock.elapsedRealtime()
        if (!force && now - lastImport < 20_000) return
        lastImport = now
        importer.execute { loadInBackground() }
    }
    private var lastImport = 0L
    private val importer = java.util.concurrent.Executors.newSingleThreadExecutor()

    /** Auto-import, off the main thread. */
    private fun loadInBackground() {
        val s = Session.space ?: return
        if (!AutoImport.isOn(applicationContext, s)) return
        lastImport = android.os.SystemClock.elapsedRealtime()
        val n = runCatching { AutoImport.run(applicationContext, s) }.getOrDefault(0)
        if (n > 0) runOnUiThread {
            if (isFinishing || isDestroyed) return@runOnUiThread
            toast(if (n == 1) "Imported 1 download" else "Imported $n downloads")
            AlbumsActivity.forget()
            if (pager.currentItem != 0 && built[pager.currentItem]) pages[pager.currentItem].onResume()
        }
    }

    // ---------- settings ----------

    private fun toggleIcon() {
        val hidden = Store.iconHidden(this)
        // Hiding the icon is only allowed once another way in has actually opened BleedSeed on this phone,
        // so an Android update can't lock you out unnoticed.
        if (!hidden && !Overlay.canHideIcon(this)) {
            confirm(
                "Test the dialer code first",
                "With the icon hidden, the way in is dialing *#*#your code#*#*. " +
                    "Allow Dialer code in settings, lock BleedSeed, then open your phone app and dial it. " +
                    "Once BleedSeed opens that way, you can hide the icon.",
                "OK",
            ) {}
            return
        }
        Store.setIconHidden(this, !hidden)
        toast(if (hidden) "Icon visible in your app drawer" else "Icon hidden. Use the code to open BleedSeed.")
        refresh()
    }

    // ---------- dialer code ----------

    /** Newer Android only lets BleedSeed open itself when the code is dialed if it may "Display over other apps". */
    private fun configureDialer() {
        if (Overlay.allowed(this)) {
            toast("Lock BleedSeed and dial *#*#your code#*#* to test it")
            return
        }
        confirm(
            "Open from the dialer",
            "Android blocks apps from opening on their own, so dialing your code does nothing until you allow " +
                "\"Display over other apps\" for BleedSeed on the next screen.\n\n" +
                "BleedSeed never draws over other apps; this only lets it open when you dial the code.",
            "Open settings",
        ) { launchExternal(Overlay.settings(this), REQ_OVERLAY) }
    }

    // ---------- decoy ----------

    private fun configureDecoy() {
        if (!Store.decoyOn(this)) {
            confirm(
                "Set up a decoy vault",
                "A second code opens a separate vault with its own photos, videos and notes. " +
                    "Fill it with harmless things. Inside the decoy there's no sign this vault exists. " +
                    "Type the decoy code on BleedSeed's lock screen to open it.",
                "Choose a code",
            ) { askDecoyCode() }
            return
        }
        options("Decoy vault", listOf(
            "Change decoy code" to { askDecoyCode() },
            "Turn off, keep its contents" to {
                Store.clearDecoy(this, erase = false); toast("Decoy turned off"); refresh()
            },
            "Turn off and erase its contents" to {
                confirm("Erase the decoy?", "Everything in the decoy vault will be permanently deleted.", "Erase") {
                    AutoImport.forget(this, Space.DECOY)
                    Store.clearDecoy(this, erase = true); toast("Decoy erased"); refresh()
                }
            },
        ), dangerIndex = 2)
    }

    private fun askDecoyCode() = prompt("Decoy code", hint = "3–12 digits", numeric = true) { raw ->
        val code = raw.trim()
        when {
            !Regex("\\d{3,12}").matches(code) -> toast("Use 3 to 12 digits")
            Store.codeOpens(this, Space.REAL, code) -> toast("Use a different code from this vault's")
            else -> {
                Store.setCode(this, code, Space.DECOY)
                toast("Decoy code saved. Type it on the lock screen to open the decoy and fill it")
                refresh()
            }
        }
    }

    // ---------- auto-import ----------

    private fun configureImport() {
        if (!AutoImport.isOn(this)) { pickImportFolder(); return }
        if (Store.folderPublic(this)) {
            options("Public folder", listOf(
                "Show or hide in other galleries" to { galleryVisibility() },
                "Switch to auto-import (encrypt everything)" to {
                    confirm("Encrypt this folder?",
                        "From now on BleedSeed moves everything in the folder into the vault, encrypted, and deletes the originals. " +
                            "This starts with what's in it now.", "Encrypt") {
                        Store.setFolderPublic(this, false); refresh(); importSoon(force = true)
                    }
                },
                "Change folder" to { pickImportFolder() },
                "Stop using this folder" to { AutoImport.forget(this); Store.setFolderPublic(this, false); toast("Folder removed. Its files are untouched."); refresh() },
            ), dangerIndex = 3)
            return
        }
        options("Auto-import folder", listOf(
            "Import now" to { importSoon(force = true) },
            "Use as a public album instead" to {
                Store.setFolderPublic(this, true); refresh()
                toast("Its photos and videos now stay unencrypted, as the Public album in each gallery")
            },
            "Change folder" to { pickImportFolder() },
            "Turn off" to { AutoImport.forget(this); toast("Auto-import turned off"); refresh() },
        ), dangerIndex = 3)
    }

    private fun galleryVisibility() = busy("Checking…") { done ->
        val hidden = AutoImport.hiddenFromGalleries(applicationContext)
        runOnUiThread {
            done()
            choose(if (hidden) "Hidden from other galleries" else "Visible in other galleries",
                "Files in the public folder stay unencrypted either way, and any file manager can open them. " +
                    "This only controls whether gallery apps show them.",
                if (hidden) "Show in galleries" else "Hide from galleries", "Cancel",
                onYes = {
                    busy(if (hidden) "Showing…" else "Hiding…") { d ->
                        val ok = AutoImport.setHiddenFromGalleries(applicationContext, !hidden)
                        runOnUiThread { d(); toast(if (!ok) "Couldn't change that" else if (hidden) "Shown in other gallery apps" else "Hidden from other gallery apps") }
                    }
                })
        }
    }

    /** After a folder is picked: encrypt everything from it, or keep it as a public album. */
    private fun askFolderMode(label: String) = choose(
        "How should BleedSeed use $label?",
        "Auto-import moves everything into the vault, encrypted, and deletes the originals.\n\n" +
            "Public album keeps its photos and videos unencrypted where they are, so other apps can use them too, " +
            "and shows them as the Public album in each gallery. You can hide them from other gallery apps. " +
            "Moving one into a BleedSeed album encrypts it.",
        "Auto-import", "Public album",
        onYes = { Store.setFolderPublic(this, false); refresh(); toast("Auto-importing from $label"); importSoon(force = true) },
        onNo = { Store.setFolderPublic(this, true); refresh(); toast("$label is now the Public album") },
    )

    private fun pickImportFolder() {
        confirm(
            "Choose a download folder",
            "Pick (or create) a subfolder inside Download, then set your browser to download there. " +
                "Next you choose whether BleedSeed encrypts everything in it, or keeps it as an unencrypted public album. " +
                "This needs no permission.",
            "Choose folder",
        ) { launchExternal(AutoImport.pickIntent(), REQ_TREE) }
    }

    private fun onTreePicked(requestCode: Int, resultCode: Int, data: Intent?) {
        if (requestCode != REQ_TREE || resultCode != RESULT_OK) return
        val uri = data?.data ?: return
        val label = runCatching { android.provider.DocumentsContract.getTreeDocumentId(uri).substringAfter(':') }.getOrDefault("")
        // Guard against granting the Download root itself (nothing good comes of moving every download blindly)
        if (label.trim('/').equals("Download", ignoreCase = true) || label.isBlank()) {
            toast("Pick a subfolder inside Download, not Download itself")
            return
        }
        runCatching {
            contentResolver.takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION)
            Store.setImportTree(this, uri.toString())
        }.onFailure { toast("Couldn't keep access to that folder"); return }
        refresh()
        askFolderMode(label)
    }


    // ---------- tabs ----------

    private inner class Holder(v: FrameLayout) : RecyclerView.ViewHolder(v)

    private inner class Tabs : RecyclerView.Adapter<Holder>() {
        override fun getItemCount() = 3
        override fun getItemViewType(position: Int) = position
        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): Holder {
            val f = FrameLayout(parent.context).apply { layoutParams = ViewGroup.LayoutParams(-1, -1) }
            holders[viewType] = f
            return Holder(f)
        }
        override fun onBindViewHolder(h: Holder, position: Int) = attach(position, h.itemView as FrameLayout)
    }
}
