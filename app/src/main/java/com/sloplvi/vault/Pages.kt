package com.sloplvi.vault

import android.content.ContextWrapper
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.view.View

/**
 * A screen's content that can live either as a tab on the home screen or inside its own activity.
 * It is a Context (wrapping its activity), so the usual helpers work unchanged inside it.
 */
abstract class Page(val act: VaultBase, val intent: Intent) : ContextWrapper(act) {
    lateinit var view: View
    abstract fun create()
    open fun onResume() {}
    open fun onPause() {}
    open fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {}
    /** True if the page handled Back itself. */
    open fun onBack(): Boolean = false
    open fun onDestroy() {}

    val isFinishing get() = act.isFinishing
    val isDestroyed get() = act.isDestroyed
    fun runOnUiThread(r: Runnable) = act.runOnUiThread(r)
    override fun startActivity(intent: Intent) = act.startActivity(intent)
    @Suppress("DEPRECATION") fun startActivityForResult(intent: Intent, req: Int) = act.startActivityForResult(intent, req)
    fun launchExternal(intent: Intent, requestCode: Int? = null) = act.launchExternal(intent, requestCode)
    fun setResult(code: Int, data: Intent?) = act.setResult(code, data)
    fun finish() = act.finish()

    // dialogs and helpers that need the activity
    fun toast(m: String) = act.toast(m)
    fun options(title: String, items: List<Pair<String, () -> Unit>>, dangerIndex: Int = -1) = act.options(title, items, dangerIndex)
    fun confirm(title: String, message: String, yes: String, onYes: () -> Unit) = act.confirm(title, message, yes, onYes)
    fun choose(title: String, message: String, yes: String, no: String, onYes: () -> Unit, onNo: () -> Unit = {}) = act.choose(title, message, yes, no, onYes, onNo)
    fun prompt(title: String, initial: String = "", hint: String = "", numeric: Boolean = false, onOk: (String) -> Unit) = act.prompt(title, initial, hint, numeric, onOk)
    fun busy(message: String, work: (done: () -> Unit) -> Unit) = act.busy(message, work)
    fun radioSheet(title: String, labels: List<String>, selected: Int, order: Boolean? = null, onDone: (Int, Boolean) -> Unit) = act.radioSheet(title, labels, selected, order, onDone)
    fun checkSheet(title: String, labels: List<String>, checked: Set<Int>, onDone: (Set<Int>) -> Unit) = act.checkSheet(title, labels, checked, onDone)
    fun pickAlbum(title: String, s: Space, exclude: String?, onPick: (String) -> Unit) = act.pickAlbum(title, s, exclude, onPick)
    fun startImport(kinds: Set<Kind>, req: Int) = act.startImport(kinds, req)
    fun importInto(uris: List<Uri>, ref: String, s: Space, after: () -> Unit) = act.importInto(uris, ref, s, after)

    /** Opens the home screen on the editor tab (from anywhere). */
    fun openEditorTab() = (act as? VaultActivity)?.showTab(0)
        ?: act.startActivity(Intent(act, VaultActivity::class.java).putExtra(VaultActivity.EXTRA_TAB, 0)
            .addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP))
}

/** An activity that just shows one [Page] (used when a page is opened on its own, e.g. as a picker). */
abstract class PageActivity : VaultBase() {
    protected lateinit var page: Page
    abstract fun makePage(): Page

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (isFinishing) return
        page = makePage()
        page.create()
        setScreen(page.view)
    }

    override fun onResume() { super.onResume(); if (!isFinishing && ::page.isInitialized) page.onResume() }
    override fun onPause() { super.onPause(); if (::page.isInitialized) page.onPause() }

    @Deprecated("Deprecated in Java")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        @Suppress("DEPRECATION") super.onActivityResult(requestCode, resultCode, data)
        if (::page.isInitialized) page.onActivityResult(requestCode, resultCode, data)
    }

    @Deprecated("Deprecated in Java")
    override fun onBackPressed() {
        if (::page.isInitialized && page.onBack()) return
        @Suppress("DEPRECATION") super.onBackPressed()
    }

    override fun onDestroy() { if (::page.isInitialized) page.onDestroy(); super.onDestroy() }

}
