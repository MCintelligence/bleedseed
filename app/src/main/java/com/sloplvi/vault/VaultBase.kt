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
        var externalFlow = false
        private var started = 0
        /** Some BleedSeed screen is on screen right now. */
        val foreground get() = started > 0
        private val open = mutableListOf<Activity>()

        /** Closes every vault screen and forgets which vault was open, plus anything held in memory. */
        fun lockAll() {
            open.toList().forEach { it.finish() }
            Session.space = null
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
        started++
        externalFlow = false
    }

    override fun onStop() {
        super.onStop()
        started--
        if (started > 0 || externalFlow || isChangingConfigurations) return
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
        val dialed = intent.data?.host ?: return
        val space = Space.entries.firstOrNull { Store.codeOf(context, it) == dialed } ?: return
        open(context, space)
    }

    companion object {
        /** Opens vault [space]. [viaDialer]: opened by dialing the code, which proves the dialer route works here. */
        fun open(context: Context, space: Space, viaDialer: Boolean = true) {
            VaultBase.lockAll()                       // never carry one vault's screens into the other
            Session.space = space
            if (viaDialer) Store.setCodeVerified(context, space)
            context.startActivity(
                Intent(context, VaultActivity::class.java)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK),
            )
        }
    }
}
