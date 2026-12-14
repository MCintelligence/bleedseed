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
    private var fails = 0
    private var lockedUntil = 0L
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
                    if (k == "⌫") setOnLongClickListener { entered.setLength(0); paint(); true }
                }
                row.addView(key, LinearLayout.LayoutParams(dp(72), dp(72)).apply { setMargins(dp(12), dp(8), dp(12), dp(8)) })
            }
            pad.addView(row)
        }
        col.addView(pad, LinearLayout.LayoutParams(-2, -2).apply { topMargin = dp(18) })

        setScreen(ScrollView(this).apply { addView(col); isVerticalScrollBarEnabled = false; isFillViewport = true })
        paint()
    }

    private fun press(k: String) {
        if (System.currentTimeMillis() < lockedUntil) { paint(); return }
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
                    Store.setCode(this, code, Space.REAL)
                    firstPick = null
                    SecretCodeReceiver.open(this, Space.REAL, viaDialer = false)
                    finish()
                }
                else -> { firstPick = null; say("Those didn't match. Start again") }
            }
            return
        }
        val space = Space.entries.firstOrNull { Store.codeOf(this, it) == code }
        if (space == null) {
            fails++
            if (fails >= 5) { lockedUntil = System.currentTimeMillis() + 30_000; fails = 0 }
            dots.animate().translationX(dp(14).toFloat()).setDuration(50).withEndAction {
                dots.animate().translationX(-dp(14).toFloat()).setDuration(80).withEndAction {
                    dots.animate().translationX(0f).setDuration(50).start()
                }.start()
            }.start()
            say(if (lockedUntil > System.currentTimeMillis()) "Too many tries. Wait 30 seconds" else "Wrong code")
            return
        }
        SecretCodeReceiver.open(this, space, viaDialer = false)
        finish()
    }

    private fun say(msg: String) { paint(); hint.text = msg; hint.setTextColor(C.ACCENT) }

    private fun paint() {
        hint.setTextColor(C.TEXT2)
        if (choosing) {
            title.text = if (firstPick == null) "Choose a code" else "Type it again"
            hint.text = if (firstPick == null) "4 to 12 digits. You'll type it here to open BleedSeed." else "To make sure it's right."
        } else {
            title.text = "Enter your code"
            hint.text = if (System.currentTimeMillis() < lockedUntil) "Too many tries. Wait 30 seconds" else " "
        }
        dots.removeAllViews()
        val n = entered.length
        for (i in 0 until maxOf(n, 4)) {
            dots.addView(View(this).apply {
                background = rounded(if (i < n) C.ACCENT else C.LINE, dp(6).toFloat())
            }, LinearLayout.LayoutParams(dp(12), dp(12)).apply { setMargins(dp(6), 0, dp(6), 0) })
        }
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
