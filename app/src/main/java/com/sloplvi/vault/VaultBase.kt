package com.sloplvi.vault

import android.app.Activity
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.view.View
import android.view.WindowInsets
import android.view.WindowInsetsController
import android.view.WindowManager
import android.widget.FrameLayout
import android.widget.Toast

/**
 * Every vault screen. Blocks screenshots and the Recents preview, follows the system theme,
 * and locks the whole vault (closes every screen) as soon as the app leaves the foreground,
 * except while the user is in a picker or share sheet we opened on purpose.
 */
open class VaultBase : Activity() {
    companion object {
        /** How long the vault stays open while the user is in a picker or share sheet we opened. */
        private const val EXTERNAL_GRACE_MS = 5 * 60_000L
        private val main = android.os.Handler(android.os.Looper.getMainLooper())
        private val externalTimeout = Runnable { if (!foreground) lockAll() }
        private var screenOffWatched = false
        /** Turning the screen off always locks, even mid-picker. */
        private fun watchScreenOff(ctx: Context) {
            if (screenOffWatched) return
            screenOffWatched = true
            val r = object : BroadcastReceiver() { override fun onReceive(c: Context, i: Intent) { lockAll() } }
            ctx.applicationContext.registerReceiver(r, android.content.IntentFilter(Intent.ACTION_SCREEN_OFF), Context.RECEIVER_NOT_EXPORTED)
        }

        var externalFlow = false
        private var started = 0
        /** Some BleedSeed screen is on screen right now. */
        val foreground get() = started > 0
        private val open = mutableListOf<Activity>()

        /** Closes every vault screen and forgets which vault was open, plus anything held in memory. */
        /** [except]: a screen that closes itself afterwards (the keypad, once the vault is on top of it). */
        fun lockAll(keepKey: Boolean = false, except: Activity? = null) {
            main.removeCallbacks(externalTimeout)
            externalFlow = false
            open.toList().forEach { if (it !== except) it.finish() }
            Session.space = null
            if (!keepKey) Crypto.lock()
            Thumbs.clearMemory()
            Lib.clearMemory()
            AlbumsActivity.forget()
            GalleryActivity.forget()
        }
    }

    /** Screens that may open with no vault chosen (the launcher setup screen). */
    protected open val needsVault = true

    override fun onCreate(savedInstanceState: Bundle?) {
        C.sync(this)
        Crypto.attach(this)
        watchScreenOff(this)
        super.onCreate(savedInstanceState)
        // If Android rebuilt this screen after killing the app, no vault is open any more: stay locked.
        if (needsVault && Session.space == null) { finish(); return }
        Crypto.initError?.let { Toast.makeText(this, "Encryption setup failed: ${it.message}", Toast.LENGTH_LONG).show() }
        window.setFlags(WindowManager.LayoutParams.FLAG_SECURE, WindowManager.LayoutParams.FLAG_SECURE)
        open.add(this)
        styleBars(lightIcons = C.dark)
    }

    fun styleBars(lightIcons: Boolean) {
        val mask = WindowInsetsController.APPEARANCE_LIGHT_STATUS_BARS or WindowInsetsController.APPEARANCE_LIGHT_NAVIGATION_BARS
        // the controller lives on the decor view; touching decorView creates it if the screen isn't set yet
        window.decorView.windowInsetsController?.setSystemBarsAppearance(if (lightIcons) 0 else mask, mask)
        window.isNavigationBarContrastEnforced = false
    }

    override fun onStart() {
        super.onStart()
        main.removeCallbacks(externalTimeout)
        started++
        externalFlow = false
    }

    override fun onStop() {
        super.onStop()
        started = (started - 1).coerceAtLeast(0)
        if (started > 0 || isChangingConfigurations) return
        // In a picker or share sheet we opened: stay open, but only for a while. If the user wanders off
        // to other apps instead of coming back, the vault still locks.
        if (externalFlow) { main.removeCallbacks(externalTimeout); main.postDelayed(externalTimeout, EXTERNAL_GRACE_MS); return }
        lockAll()
    }

    override fun onDestroy() {
        open.remove(this)
        super.onDestroy()
    }

    /** Opens another app (picker, share sheet) without locking the vault behind it. */
    @Suppress("DEPRECATION")
    fun launchExternal(intent: Intent, requestCode: Int? = null) {
        externalFlow = true
        try {
            if (requestCode == null) startActivity(intent) else startActivityForResult(intent, requestCode)
        } catch (e: Exception) {
            externalFlow = false
            Toast.makeText(this, "No app can handle this", Toast.LENGTH_SHORT).show()
        }
    }

    fun setScreen(content: View, padTop: Boolean = true, padBottom: Boolean = true, bg: Int = C.BG) {
        val root = FrameLayout(this)
        root.setBackgroundColor(bg)
        root.addView(content, FrameLayout.LayoutParams(-1, -1))
        root.setOnApplyWindowInsetsListener { v, insets ->
            val bars = insets.getInsets(WindowInsets.Type.systemBars() or WindowInsets.Type.displayCutout())
            val ime = insets.getInsets(WindowInsets.Type.ime())
            v.setPadding(bars.left, if (padTop) bars.top else 0, bars.right, if (padBottom) maxOf(bars.bottom, ime.bottom) else 0)
            insets
        }
        setContentView(root)
    }
}

/** Dialing *#*#code#*#* opens the vault that code belongs to: the real one, or the decoy. */
class SecretCodeReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.data?.scheme != "android_secret_code") return
        val dialed = intent.data?.host ?: return
        // The phone app announces one dialed code twice (current and older message name, both listened for).
        // Handle it once: otherwise the vault opened, then opened again from the other side.
        val now = android.os.SystemClock.elapsedRealtime()
        if (dialed.hashCode() == lastCode && now - lastAt < 3_000) return
        lastCode = dialed.hashCode(); lastAt = now          // only a hash is kept, never the code
        // Any app can send this message, so it obeys the same wrong-code lockout as the keypad.
        if (!Regex("\\d{3,12}").matches(dialed) || Lockout.remainingMs(context) > 0) return
        val done = goAsync()
        val app = context.applicationContext
        Thread {
            try {
                val space = Store.spaceFor(app, dialed)
                if (space == null) Lockout.failed(app) else Lockout.succeeded(app)
                if (space != null) android.os.Handler(android.os.Looper.getMainLooper()).post { open(app, space) }   // screens: main thread only
            } finally { done.finish() }
        }.start()
    }

    companion object {
        private var lastCode = 0
        private var lastAt = 0L

        /** Opens vault [space]. [viaDialer]: opened by dialing the code, which proves the dialer route works here. */
        fun open(context: Context, space: Space, viaDialer: Boolean = true) {
            val from = context as? Activity
            // never carry one vault's screens into the other; from the keypad the key was just loaded, keep it
            VaultBase.lockAll(keepKey = from != null, except = from)
            Session.space = space
            if (viaDialer) Store.setCodeVerified(context, space)
            val i = Intent(context, VaultActivity::class.java)
            // From the keypad: the vault opens on top in the same task, and only then does the keypad close,
            // underneath and without its own animation. (Closing it first played a closing animation and then
            // the vault's opening one: it looked like the app opened twice.) From the dialer: a fresh task.
            if (from == null) i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK)
            context.startActivity(i)
            if (from != null) {
                if (android.os.Build.VERSION.SDK_INT >= 34) from.overrideActivityTransition(Activity.OVERRIDE_TRANSITION_CLOSE, 0, 0)
                from.finish()
                @Suppress("DEPRECATION") if (android.os.Build.VERSION.SDK_INT < 34) from.overridePendingTransition(0, 0)
            }
        }
    }
}
