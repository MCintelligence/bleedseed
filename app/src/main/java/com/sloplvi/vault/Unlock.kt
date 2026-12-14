package com.sloplvi.vault

import android.content.res.ColorStateList
import android.os.Bundle
import android.view.Gravity
import android.view.View
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView

/**
 * What the app icon opens: BleedSeed's lock screen. Typing the real code opens the vault, the decoy
 * code opens the decoy. The first time, it asks you to choose a code. This works on every Android
 * version; the dialer code (*#*#code#*#*) is a second way in where the phone still allows it.
 */
class UnlockActivity : VaultBase() {
    override val needsVault = false

    private val entered = StringBuilder()
    private var firstPick: String? = null           // while choosing a code: the first entry
    @Volatile private var busy = false                // a code is being checked (hashing takes a moment)
    private lateinit var title: TextView
    private lateinit var hint: TextView
    private lateinit var dots: LinearLayout

    private val choosing get() = !Store.hasCode(this)

    override fun onCreate(savedInstanceState: Bundle?) {
        VaultBase.lockAll()                          // the icon always starts locked
        super.onCreate(savedInstanceState)

        val col = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            setPadding(dp(24), dp(48), dp(24), dp(24))
        }
        col.addView(brandMark(52), LinearLayout.LayoutParams(dp(52), dp(52)))
        col.addView(wordmark(30f), LinearLayout.LayoutParams(-2, -2).apply { topMargin = dp(12) })
        title = text("", 17f, C.TEXT, W.BOLD, center = true)
        col.addView(title, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(28) })
        hint = text("", 14f, C.TEXT2, center = true)
        col.addView(hint, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(6) })
        dots = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER }
        col.addView(dots, LinearLayout.LayoutParams(-1, dp(28)).apply { topMargin = dp(22) })

        val pad = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        val keys = listOf(listOf("1", "2", "3"), listOf("4", "5", "6"), listOf("7", "8", "9"), listOf("⌫", "0", "OK"))
        for (rowKeys in keys) {
            val row = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER }
            for (k in rowKeys) {
                val key = text(k, if (k.length == 1 && k[0].isDigit()) 28f else 18f,
                    if (k == "OK") C.ON_ACCENT else C.TEXT, W.DISPLAY, center = true).apply {
                    gravity = Gravity.CENTER
                    background = rounded(if (k == "OK") C.ACCENT else C.SURFACE, dp(36).toFloat())
                    contentDescription = when (k) { "⌫" -> "Delete"; "OK" -> "Enter"; else -> k }
                    setOnClickListener { v -> v.performHapticFeedback(android.view.HapticFeedbackConstants.KEYBOARD_TAP); press(k) }
                    if (k == "⌫") setOnLongClickListener { if (!busy) { entered.setLength(0); paint() }; true }
                }
                row.addView(key, LinearLayout.LayoutParams(dp(72), dp(72)).apply { setMargins(dp(12), dp(8), dp(12), dp(8)) })
            }
            pad.addView(row)
        }
        col.addView(pad, LinearLayout.LayoutParams(-2, -2).apply { topMargin = dp(18) })

        setScreen(ScrollView(this).apply { addView(col); isVerticalScrollBarEnabled = false; isFillViewport = true })
        paint()
    }

    override fun onStop() { entered.setLength(0); firstPick = null; super.onStop() }   // never leave digits behind

    private fun press(k: String) {
        if (busy) return
        if (Lockout.remainingMs(this) > 0) { paint(); return }
        when (k) {
            "⌫" -> if (entered.isNotEmpty()) entered.setLength(entered.length - 1)
            "OK" -> { submit(); return }
            else -> if (entered.length < 12) entered.append(k)
        }
        paint()
    }

    private fun submit() {
        val code = entered.toString()
        entered.setLength(0)
        if (choosing) {
            when {
                code.length < 4 -> say("Use at least 4 digits")
                firstPick == null -> { firstPick = code; paint() }
                firstPick == code -> {
                    firstPick = null
                    check({ Store.setCode(it, code, Space.REAL); Crypto.start(it); Space.REAL }) { s -> if (s != null) SecretCodeReceiver.open(this, s, viaDialer = false) }
                }
                else -> { firstPick = null; say("Those didn't match. Start again") }
            }
            return
        }
        if (Lockout.remainingMs(this) > 0) { paint(); return }
        check({ ctx -> Store.spaceFor(ctx, code).also { if (it == null) Lockout.failed(ctx) else { Lockout.succeeded(ctx); Crypto.start(ctx) } } }) { space ->
            // the key is unwrapped here, off the main thread, so the vault opens without that pause
            if (space != null) { SecretCodeReceiver.open(this, space, viaDialer = false); return@check }
            dots.animate().translationX(dp(14).toFloat()).setDuration(50).withEndAction {
                dots.animate().translationX(-dp(14).toFloat()).setDuration(80).withEndAction {
                    dots.animate().translationX(0f).setDuration(50).start()
                }.start()
            }.start()
            val left = Lockout.remainingMs(this)
            say(if (left > 0) Lockout.waitText(left) else "Wrong code")
        }
    }

    /** Runs [work] (code hashing) off the main thread, then [done] back on it, unless the screen went away. */
    private fun check(work: (android.content.Context) -> Space?, done: (Space?) -> Unit) {
        busy = true; paint()
        val app = applicationContext
        Thread {
            val r = runCatching { work(app) }.getOrNull()
            runOnUiThread { busy = false; if (!isFinishing && !isDestroyed) { paint(); done(r) } }
        }.start()
    }

    private fun say(msg: String) { paint(); hint.text = msg; hint.setTextColor(C.ACCENT) }

    private fun paint() {
        hint.setTextColor(C.TEXT2)
        if (choosing) {
            title.text = if (firstPick == null) "Choose a code" else "Type it again"
            hint.text = if (firstPick == null) "4 to 12 digits. You'll type it here to open BleedSeed." else "To make sure it's right."
        } else {
            title.text = "Enter your code"
            val left = Lockout.remainingMs(this)
            hint.text = if (busy) "Checking…" else if (left > 0) Lockout.waitText(left) else " "
        }
        // keep the dot views and just recolour them; add or remove only when the count changes
        val n = entered.length
        val want = maxOf(n, 4)
        while (dots.childCount > want) dots.removeViewAt(dots.childCount - 1)
        while (dots.childCount < want) dots.addView(View(this).apply { background = android.graphics.drawable.GradientDrawable().apply { cornerRadius = dp(6).toFloat() } },
            LinearLayout.LayoutParams(dp(12), dp(12)).apply { setMargins(dp(6), 0, dp(6), 0) })
        for (i in 0 until want) (dots.getChildAt(i).background as android.graphics.drawable.GradientDrawable).setColor(if (i < n) C.ACCENT else C.LINE)
    }
}

/** The BleedSeed mark: a red drop with a sprout cut out of it. */
fun android.content.Context.brandMark(size: Int): View = ImageView(this).apply {
    setImageResource(R.drawable.ic_brand)
    imageTintList = ColorStateList.valueOf(C.ACCENT)
    contentDescription = null
    layoutParams = LinearLayout.LayoutParams(dp(size), dp(size))
}

/** "BleedSeed" set like the editor's wordmark, with the second half in red. */
fun android.content.Context.wordmark(size: Float): TextView = TextView(this).apply {
    val s = android.text.SpannableString("BleedSeed")
    s.setSpan(android.text.style.ForegroundColorSpan(C.ACCENT), 5, 9, 0)
    text = s
    textSize = size
    setTextColor(C.TEXT)
    typeface = F.brand(context)
    letterSpacing = -0.02f
    includeFontPadding = false
    gravity = Gravity.CENTER
}
