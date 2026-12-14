package com.sloplvi.vault

import android.app.Activity
import android.app.Dialog
import android.graphics.Color
import android.graphics.drawable.ColorDrawable
import android.text.InputType
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.ProgressBar
import android.widget.ScrollView
import android.widget.Toast

fun Activity.toast(msg: String) = Toast.makeText(this, msg, Toast.LENGTH_SHORT).show()

/**
 * A dialog styled like the editor's cards: rounded sheet, centred title and message,
 * buttons side by side at the bottom.
 */
class Sheet(private val act: Activity, title: String?, message: String? = null) {
    val dialog = Dialog(act)
    val body: LinearLayout = LinearLayout(act).apply {
        orientation = LinearLayout.VERTICAL
        gravity = Gravity.CENTER_HORIZONTAL
        setPadding(act.dp(22), act.dp(22), act.dp(22), act.dp(18))
        background = rounded(C.SURFACE2, act.dp(20).toFloat())
    }
    private val buttons = LinearLayout(act).apply { orientation = LinearLayout.HORIZONTAL }

    init {
        if (title != null) body.addView(act.text(title, 20f, weight = W.DISPLAY, center = true), LinearLayout.LayoutParams(-1, -2))
        if (!message.isNullOrEmpty()) body.addView(
            act.text(message, 15f, C.TEXT2, center = true).apply { setLineSpacing(0f, 1.3f) },
            LinearLayout.LayoutParams(-1, -2).apply { topMargin = act.dp(10) },
        )
    }

    fun add(v: View, top: Int = 14) = apply {
        body.addView(v, LinearLayout.LayoutParams(-1, -2).apply { topMargin = act.dp(top) })
    }

    fun button(label: String, primary: Boolean = false, danger: Boolean = false, onClick: () -> Unit = {}) = apply {
        val b = act.pillButton(label, primary) { dialog.dismiss(); onClick() }
        if (danger && !primary) b.setTextColor(C.ACCENT)
        buttons.addView(b, LinearLayout.LayoutParams(0, -2, 1f).apply {
            if (buttons.childCount > 0) leftMargin = act.dp(8)
        })
    }

    /**
     * Side-by-side buttons only while every label fits on one line; otherwise they stack full-width,
     * main action on top, so no label is ever squeezed or cut off.
     */
    private fun stackIfCramped(avail: Int) {
        val n = buttons.childCount
        if (n < 2) return
        val each = (avail - act.dp(8) * (n - 1)) / n
        val cramped = (0 until n).any { i ->
            val t = buttons.getChildAt(i) as TextView
            t.paint.measureText(t.text.toString()) + t.paddingLeft + t.paddingRight > each
        }
        if (!cramped) return
        val views = (0 until n).map { buttons.getChildAt(it) }.reversed()     // primary (added last) first
        buttons.removeAllViews()
        buttons.orientation = LinearLayout.VERTICAL
        views.forEachIndexed { i, v ->
            buttons.addView(v, LinearLayout.LayoutParams(-1, -2).apply { if (i > 0) topMargin = act.dp(8) })
        }
    }

    fun cancelable(on: Boolean) = apply { dialog.setCancelable(on) }

    fun show(): Dialog {
        val width = (act.resources.displayMetrics.widthPixels - act.dp(40)).coerceAtMost(act.dp(420))
        if (buttons.childCount > 0) {
            stackIfCramped(width - act.dp(44))
            body.addView(buttons, LinearLayout.LayoutParams(-1, -2).apply { topMargin = act.dp(20) })
        }
        val scroll = ScrollView(act).apply { isVerticalScrollBarEnabled = false; addView(body) }
        dialog.setContentView(scroll)
        dialog.window?.apply {
            setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))
            setLayout(width, ViewGroup.LayoutParams.WRAP_CONTENT)
        }
        dialog.show()
        return dialog
    }
}

fun Activity.confirm(title: String, message: String, yes: String, onYes: () -> Unit) {
    Sheet(this, title, message).button("Cancel").button(yes, primary = true, onClick = onYes).show()
}

/** Two-way choice: [yes] runs [onYes], [no] runs [onNo]. */
fun Activity.choose(title: String, message: String, yes: String, no: String, onYes: () -> Unit, onNo: () -> Unit = {}) {
    Sheet(this, title, message).button(no, onClick = onNo).button(yes, primary = true, onClick = onYes).cancelable(false).show()
}

fun Activity.prompt(title: String, initial: String = "", hint: String = "", numeric: Boolean = false, onOk: (String) -> Unit) {
    val input = EditText(this).noLearning().apply {
        setText(initial)
        this.hint = hint
        setSelection(text.length)
        setTextColor(C.TEXT)
        setHintTextColor(C.TEXT2)
        typeface = F.body(context)
        textSize = 16f
        background = card(C.SURFACE, 12, line = true)
        setPadding(dp(14), dp(12), dp(14), dp(12))
        inputType = if (numeric) InputType.TYPE_CLASS_NUMBER else InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_CAP_SENTENCES
        isSingleLine = true
        if (numeric) {
            gravity = Gravity.CENTER
            textAlignment = View.TEXT_ALIGNMENT_CENTER
            typeface = F.mono(context)
            letterSpacing = 0.1f
        }
    }
    val d = Sheet(this, title).add(input, 16)
        .button("Cancel")
        .button("OK", primary = true) { onOk(input.text.toString()) }
        .show()
    d.window?.setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_STATE_VISIBLE)
    input.requestFocus()
}

/** A list of choices under a centred title; each row's label is centred too. */
fun Activity.options(title: String, items: List<Pair<String, () -> Unit>>, dangerIndex: Int = -1) {
    val sheet = Sheet(this, title)
    items.forEachIndexed { i, (label, run) ->
        val row = text(label, 16f, if (i == dangerIndex) C.ACCENT else C.TEXT, W.SEMI, center = true).apply {
            minHeight = dp(50)
            setPadding(dp(16), dp(12), dp(16), dp(12))
            ripple(dp(14).toFloat(), C.SURFACE)
            setOnClickListener { sheet.dialog.dismiss(); run() }
        }
        sheet.add(row, if (i == 0) 16 else 8)
    }
    sheet.button("Cancel").show()
}

/** A blocking progress sheet while [work] runs off the main thread. */
fun Activity.busy(message: String, work: (done: () -> Unit) -> Unit) {
    val row = LinearLayout(this).apply {
        orientation = LinearLayout.HORIZONTAL
        gravity = Gravity.CENTER
        addView(ProgressBar(context).apply { indeterminateTintList = android.content.res.ColorStateList.valueOf(C.ACCENT) },
            LinearLayout.LayoutParams(dp(28), dp(28)))
        addView(text(message, 15f, weight = W.SEMI), LinearLayout.LayoutParams(-2, -2).apply { leftMargin = dp(14) })
    }
    val d = Sheet(this, null).add(row, 4).cancelable(false).show()
    Thread {
        work { runOnUiThread { runCatching { d.dismiss() } } }
    }.start()
}

fun Activity.changeCode(onDone: () -> Unit) {
    prompt("New secret code", hint = "3–12 digits", numeric = true) { raw ->
        val code = raw.trim()
        if (!Regex("\\d{3,12}").matches(code)) {
            toast("Use 3 to 12 digits")
            return@prompt
        }
        // A code the other vault already uses is refused with a neutral message, so the decoy never hints at the real one.
        val other = if (Session.cur() == Space.REAL) Space.DECOY else Space.REAL
        if (Store.codeOpens(this, other, code)) {
            toast("That code can't be used. Pick another.")
            return@prompt
        }
        Store.setCode(this, code)
        toast("New code saved")   // never shown on screen: other apps can read on-screen messages
        onDone()
    }
}


/** Asks the keyboard not to learn or remember what's typed here (note text, titles, searches, codes). */
fun android.widget.EditText.noLearning(): android.widget.EditText = apply {
    imeOptions = imeOptions or android.view.inputmethod.EditorInfo.IME_FLAG_NO_PERSONALIZED_LEARNING
}
