package com.sloplvi.vault

import android.annotation.SuppressLint
import android.content.Intent
import android.graphics.Color
import android.net.Uri
import android.util.Base64
import android.view.HapticFeedbackConstants
import android.webkit.JavascriptInterface
import android.webkit.ValueCallback
import android.webkit.WebChromeClient
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.FrameLayout
import androidx.webkit.WebViewAssetLoader
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayInputStream
import java.util.Locale

/** What the home screen does for the editor tab: vault settings, lock, and following the editor's screen. */
interface EditorHost {
    fun vaultRows(): String
    fun vaultTap(id: String)
    fun editorHome(onHome: Boolean)
    fun editorBars(color: Int)
    fun editorExit()
}

/**
 * The photo editor, built into BleedSeed. It runs entirely inside the app:
 * pages and AI model come from the APK, photos come from the vault, results go back to the vault.
 * The app has no internet permission, so nothing can leave the phone from here either.
 * Used as the home screen's Editor tab (with [host]) and, on its own, to edit a photo from the viewer.
 */
class EditorPage(act: VaultBase, intent: Intent, private val host: EditorHost? = null) : Page(act, intent) {
    // Each vault gets its own origin, so the editor's sticker shelf and settings never cross between them.
    // The real vault keeps the original host so existing stickers stay where they are.
    /** The vault this editor belongs to (its shelf lives there). */
    private val space = Session.cur()
    private val HOST = if (Session.cur() == Space.DECOY) "b.appassets.androidplatform.net" else "appassets.androidplatform.net"
    companion object {
        private const val REQ_PICK = 32
        private val MIME = mapOf(
            "html" to "text/html", "js" to "text/javascript", "css" to "text/css", "json" to "application/json",
            "wasm" to "application/wasm", "woff2" to "font/woff2", "png" to "image/png", "jpg" to "image/jpeg",
            "jpeg" to "image/jpeg", "webp" to "image/webp", "svg" to "image/svg+xml",
        )
    }

    private var web: WebView? = null
    private lateinit var frame: FrameLayout
    private var fileCallback: ValueCallback<Array<Uri>>? = null

    override fun create() {
        frame = FrameLayout(this).apply { setBackgroundColor(C.BG) }
        view = frame
        // The WebView is the slow part: create it once the screen has drawn, so the app opens at once.
        frame.post { frame.postOnAnimation { if (!isFinishing) load() } }
    }

    @SuppressLint("SetJavaScriptEnabled")
    private fun load() {
        val loader = WebViewAssetLoader.Builder()
            .setDomain(HOST)
            .addPathHandler("/editor/") { path -> asset("editor/$path") }
            .addPathHandler("/vault/") { path -> vaultFile(path) }
            .build()

        val w = WebView(act).apply {
            setBackgroundColor(C.BG)
            settings.javaScriptEnabled = true
            settings.domStorageEnabled = true          // the editor's settings and sticker shelf
            settings.allowFileAccess = false
            settings.allowContentAccess = false        // vault photos arrive over the in-app URL, never content://
            settings.cacheMode = android.webkit.WebSettings.LOAD_NO_CACHE   // nothing from the editor kept in the web cache
            settings.mediaPlaybackRequiresUserGesture = true
            settings.setSupportZoom(false)
            settings.textZoom = 100
            isVerticalScrollBarEnabled = false
            overScrollMode = WebView.OVER_SCROLL_NEVER
            addJavascriptInterface(Bridge(), "BleedSeed")
            webViewClient = object : WebViewClient() {
                override fun shouldInterceptRequest(view: WebView, request: WebResourceRequest): WebResourceResponse? =
                    if (request.url.host == HOST) loader.shouldInterceptRequest(request.url) ?: notFound()
                    else notFound()                    // nothing from outside, ever

                override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest) = request.url.host != HOST
            }
            webChromeClient = object : WebChromeClient() {
                override fun onShowFileChooser(view: WebView, callback: ValueCallback<Array<Uri>>, params: FileChooserParams): Boolean {
                    fileCallback?.onReceiveValue(null)
                    fileCallback = callback
                    startActivityForResult(
                        Intent(act, AlbumsActivity::class.java)
                            .putExtra(GalleryActivity.EXTRA_TYPE, MediaType.PHOTO.name)
                            .putExtra(GalleryActivity.EXTRA_PICK, true)
                            .putExtra(GalleryActivity.EXTRA_SINGLE, true),
                        REQ_PICK,
                    )
                    return true
                }
            }
        }
        web = w
        frame.addView(w, FrameLayout.LayoutParams(-1, -1))
        val mode = intent.getStringExtra(EditorActivity.EXTRA_MODE)
        val name = intent.getStringExtra(EditorActivity.EXTRA_NAME)
        val q = if (mode != null && name != null) "?mode=$mode&src=${Uri.encode("/vault/photos/$name")}" else ""
        w.loadUrl("https://$HOST/editor/index.html$q")
    }

    /** Tells the page the vault settings changed, so its Settings screen redraws them. */
    fun settingsChanged() = web?.evaluateJavascript("window.bleedseedSettingsChanged && bleedseedSettingsChanged()", null)

    private fun notFound() = WebResourceResponse("text/plain", "utf-8", 404, "Not found", emptyMap(), ByteArrayInputStream(ByteArray(0)))

    private fun mimeOf(path: String) = MIME[path.substringAfterLast('.', "").lowercase(Locale.ROOT)] ?: "application/octet-stream"

    private fun asset(path: String): WebResourceResponse? = runCatching {
        if (path.contains("..")) return null
        val clean = path.substringBefore('?')
        WebResourceResponse(mimeOf(clean), if (mimeOf(clean).startsWith("text") || clean.endsWith(".json")) "utf-8" else null, assets.open(clean))
    }.getOrNull()

    /** /vault/photos/<name>: a photo from the vault; /vault/shelf/<id> and /vault/shelf/t/<id>: a shelf item and
     *  its preview. All decrypted only into this page, never to disk. */
    private fun vaultFile(path: String): WebResourceResponse? {
        val parts = path.split('/')
        if (parts.firstOrNull() == "shelf") {
            val thumb = parts.size == 3 && parts[1] == "t"
            val id = if (thumb) parts[2] else parts.getOrNull(1) ?: return null
            if ((!thumb && parts.size != 2) || !Shelf.validId(id)) return null
            val b = Shelf.bytes(this, space, id, thumb) ?: return null
            val png = b.size > 3 && b[0] == 0x89.toByte() && b[1] == 'P'.code.toByte()
            return WebResourceResponse(if (png) "image/png" else "image/jpeg", null, 200, "OK",
                mapOf("Content-Length" to b.size.toString(), "Cache-Control" to "no-store"), ByteArrayInputStream(b))
        }
        if (parts.size != 2 || parts[0] != MediaType.PHOTO.dir) return null
        val item = Store.find(this, MediaType.PHOTO, Uri.decode(parts[1])) ?: return null
        // decrypt fully in memory so the page gets a complete, known-length image
        val bytes = runCatching { Store.bytes(this, item) }.getOrNull() ?: return null
        val mime = Store.mimeOf(item).let { if (it.contains('*')) "image/jpeg" else it }
        return WebResourceResponse(mime, null, 200, "OK",
            mapOf("Content-Length" to bytes.size.toString(), "Cache-Control" to "no-store"), ByteArrayInputStream(bytes))
    }

    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        if (requestCode != REQ_PICK) return
        val cb = fileCallback ?: return
        fileCallback = null
        val name = data?.getStringArrayListExtra(GalleryActivity.RESULT_NAMES)?.firstOrNull()
        val item = name?.let { Store.find(this, MediaType.PHOTO, it) }
        // Close the native chooser either way; a picked photo is delivered over the in-app URL instead,
        // which the page can read like a normal file (a decrypting pipe can't be seeked by the WebView).
        cb.onReceiveValue(null)
        if (resultCode != android.app.Activity.RESULT_OK || item == null) return
        val url = JSONObject.quote("/vault/photos/" + Uri.encode(item.name))
        web?.evaluateJavascript("window.bleedseedPick && window.bleedseedPick($url, ${JSONObject.quote(item.name)})", null)
    }

    /** Back steps through the editor's own screens first; at its home it leaves. */
    override fun onBack(): Boolean {
        val w = web ?: return false
        w.evaluateJavascript("(window.bleedseedBack ? window.bleedseedBack() : 'exit')") { r ->
            if (r?.contains("exit") != false) { if (host != null) host.editorExit() else finish() }
        }
        return true
    }

    override fun onPause() { web?.onPause() }
    override fun onResume() {
        web?.onResume()
        // stickers made on another editor screen (Photo → Make sticker) land in storage, not in this page's list
        web?.evaluateJavascript("window.bleedseedResume && bleedseedResume()", null)
    }

    override fun onDestroy() {
        fileCallback?.onReceiveValue(null)
        web?.let { it.handler?.removeCallbacksAndMessages(null); it.stopLoading(); it.clearCache(true); it.destroy() }   // pending haptics too
        web = null
    }

    /** Called from the editor page (bleedseed.js). */
    inner class Bridge {
        /** Saves an edited photo into the vault's Photos (encrypted). Stickers stay in the editor, not the vault. */
        @JavascriptInterface
        fun saveImage(base64: String, mime: String, @Suppress("UNUSED_PARAMETER") kind: String): Boolean = runCatching {
            val bytes = Base64.decode(base64, Base64.DEFAULT)
            Store.saveEdited(applicationContext, bytes, if (mime.contains("jpeg")) "jpg" else "png")
            AlbumsActivity.forget()
            runOnUiThread { toast("Saved to Unsorted") }
            true
        }.getOrDefault(false)

        /** The shelf (stickers, saved creations), encrypted in the vault. JSON list of {id, kind, t, border, size}. */
        @JavascriptInterface
        fun shelfList(): String = runCatching { Shelf.list(applicationContext, space) }.getOrDefault("[]")

        @JavascriptInterface
        fun shelfPut(id: String, meta: String, png: String, thumb: String): Boolean = runCatching {
            Shelf.put(applicationContext, space, id, JSONObject(meta), Base64.decode(png, Base64.DEFAULT),
                thumb.takeIf { it.isNotEmpty() }?.let { Base64.decode(it, Base64.DEFAULT) })
        }.getOrDefault(false)

        @JavascriptInterface
        fun shelfDelete(id: String) { runCatching { Shelf.delete(applicationContext, space, id) } }

        @JavascriptInterface
        fun close() = runOnUiThread { if (host != null) host.editorExit() else finish() }

        /** True on the home screen's Editor tab (shows Lock and the vault settings). */
        @JavascriptInterface
        fun embedded(): Boolean = host != null

        @JavascriptInterface
        fun lock() = runOnUiThread { VaultBase.lockAll() }

        /** The vault's own settings, shown at the top of the editor's Settings screen. JSON list of rows. */
        @JavascriptInterface
        fun vaultRows(): String = host?.vaultRows() ?: "[]"

        @JavascriptInterface
        fun vaultTap(id: String) = runOnUiThread { host?.vaultTap(id) }

        /** The editor reports whether its home screen is showing (tabs can swipe) or something else is open. */
        @JavascriptInterface
        fun homeState(onHome: Boolean) = runOnUiThread { host?.editorHome(onHome) }

        /** Haptic ticks for the editor, without needing the vibration permission. */
        @JavascriptInterface
        fun vibrate(patternJson: String) {
            val w = web ?: return
            val arr = runCatching { JSONArray(patternJson) }.getOrNull() ?: return
            var t = 0L
            for (i in 0 until minOf(arr.length(), 16)) {      // a pattern is a few ticks; cap what the page can queue
                val ms = arr.optLong(i).coerceIn(0, 400)
                if (i % 2 == 0) {
                    val strong = ms > 20
                    w.postDelayed({
                        if (web === w) w.performHapticFeedback(if (strong) HapticFeedbackConstants.CONFIRM else HapticFeedbackConstants.CLOCK_TICK)
                    }, t)
                }
                t += ms
            }
        }

        /** Matches the system bars to the screen the editor is showing. */
        @JavascriptInterface
        fun bars(top: String, @Suppress("UNUSED_PARAMETER") bottom: String) = runOnUiThread {
            val c = runCatching { Color.parseColor(top) }.getOrNull() ?: return@runOnUiThread
            frame.setBackgroundColor(c)
            if (host != null) host.editorBars(c)
            else {
                (frame.parent as? android.view.View)?.setBackgroundColor(c)
                val lum = (Color.red(c) * 299 + Color.green(c) * 587 + Color.blue(c) * 114) / 1000
                act.styleBars(lightIcons = lum < 140)
            }
        }
    }
}

/** The editor on its own, opened on a photo from the viewer (Edit, or Make sticker). */
class EditorActivity : PageActivity() {
    companion object {
        const val EXTRA_MODE = "mode"
        const val EXTRA_NAME = "name"
        const val MODE_EDIT = "edit"
        const val MODE_STICKER = "sticker"
    }
    override fun makePage() = EditorPage(this, intent)
}
