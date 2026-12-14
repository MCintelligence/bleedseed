package com.sloplvi.vault

import android.app.Activity
import android.app.Application

class App : Application() {
    override fun onCreate() {
        super.onCreate()
        // Nothing loads at start-up. The key, the one-time encryption pass and any auto-import run
        // only once the vault screen is on screen (see Warmup), so dialing the code opens it instantly.
        Crypto.attach(this)
    }
}

/** Work that waits until the first screen has actually been drawn. */
object Warmup {
    @Volatile private var keyStarted = false

    /** Runs [then] on a background thread right after [act]'s first frame is drawn. */
    fun afterFirstFrame(act: Activity, then: () -> Unit) {
        val decor = act.window.decorView
        decor.post {                                          // posted behind the first layout + draw
            decor.postOnAnimation {                            // ...and one more frame, so the screen is visible
                Thread {
                    startKeyOnce(act)
                    runCatching(then)
                }.apply { priority = Thread.NORM_PRIORITY - 1 }.start()
            }
        }
    }

    private fun startKeyOnce(act: Activity) {
        if (keyStarted) return
        keyStarted = true
        if (Crypto.start(act.applicationContext)) runCatching { Crypto.migrate(act.applicationContext) }
    }
}
