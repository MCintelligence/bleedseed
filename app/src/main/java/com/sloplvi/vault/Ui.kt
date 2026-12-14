package com.sloplvi.vault

import android.content.Context
import android.content.res.ColorStateList
import android.content.res.Configuration
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.RippleDrawable
import android.text.TextUtils
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView

/**
 * BleedSeed colours. Same structure as the photo editor's design tokens
 * (mat / sheet / ink / muted / line / accent), with a red accent and warm neutrals.
 * Follows the system light or dark theme; [sync] is called by every screen on create.
 */
object C {
    var dark = true
        private set

    fun sync(ctx: Context) {
        dark = (ctx.resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK) == Configuration.UI_MODE_NIGHT_YES
    }

    private fun pick(light: String, darkHex: String) = Color.parseColor(if (dark) darkHex else light)

    /** Screen background (editor: --mat / --hbg). */
    val BG get() = pick("#FFFFFF", "#121010")
    /** Cards and tiles (--hcard). */
    val SURFACE get() = pick("#F4F1F0", "#211C1B")
    /** Raised elements on a card (--sheet). */
    val SURFACE2 get() = pick("#FCFAF9", "#282322")
    /** Hairlines and outlines (--line). */
    val LINE get() = pick("#D8D0CE", "#3C3433")
    val TEXT get() = pick("#231D1D", "#EFEBEA")
    val TEXT2 get() = pick("#6A6060", "#A39A99")
    /** The red accent (--die). */
    val ACCENT get() = pick("#C7362F", "#F06A62")
    val ACCENT_SOFT get() = pick("#F6DEDB", "#3D1F1D")
    val ON_ACCENT get() = pick("#FFFFFF", "#2B0D0B")
    val HERO1 get() = pick("#F7DFDC", "#3A1A19")
    val HERO2 get() = pick("#FCF4F3", "#221B1B")
    val DANGER get() = ACCENT
    val SCRIM = Color.parseColor("#99000000")
    val RIPPLE get() = if (dark) Color.parseColor("#33FFFFFF") else Color.parseColor("#1F000000")
}

/** Fonts shared with the photo editor. */
object F {
    private val cache = HashMap<Int, Typeface>()
    private fun get(ctx: Context, res: Int): Typeface =
        cache.getOrPut(res) { runCatching { ctx.resources.getFont(res) }.getOrDefault(Typeface.DEFAULT) }

    fun body(ctx: Context) = get(ctx, R.font.jakarta_medium)
    fun semi(ctx: Context) = get(ctx, R.font.jakarta_semibold)
    fun bold(ctx: Context) = get(ctx, R.font.jakarta_bold)
    fun display(ctx: Context) = get(ctx, R.font.jakarta_extrabold)
    fun brand(ctx: Context) = get(ctx, R.font.bricolage_extrabold)
    fun mono(ctx: Context) = get(ctx, R.font.jbmono_medium)
}

fun Context.dp(v: Number): Int = (v.toFloat() * resources.displayMetrics.density + 0.5f).toInt()

fun rounded(color: Int, radius: Float, stroke: Int = 0, strokeColor: Int = 0) = GradientDrawable().apply {
    setColor(color)
    cornerRadius = radius
    if (stroke > 0) setStroke(stroke, strokeColor)
}

/** A card like the editor's: filled, rounded, with an optional hairline. */
fun Context.card(color: Int = C.SURFACE, radius: Number = 18, line: Boolean = false) =
    rounded(color, dp(radius).toFloat(), if (line) dp(1) else 0, C.LINE)

fun View.ripple(radius: Float = 0f, base: Int = 0, line: Boolean = false) {
    val shape = rounded(base, radius, if (line) context.dp(1) else 0, C.LINE)
    background = RippleDrawable(ColorStateList.valueOf(C.RIPPLE), shape, rounded(Color.WHITE, radius))
    isClickable = true
    isFocusable = true
}

enum class W { BODY, SEMI, BOLD, DISPLAY, MONO }

fun Context.text(
    s: CharSequence,
    size: Float = 15f,
    color: Int = C.TEXT,
    weight: W = W.BODY,
    center: Boolean = false,
): TextView = TextView(this).apply {
    text = s
    textSize = size
    setTextColor(color)
    typeface = when (weight) {
        W.BODY -> F.body(context)
        W.SEMI -> F.semi(context)
        W.BOLD -> F.bold(context)
        W.DISPLAY -> F.display(context)
        W.MONO -> F.mono(context)
    }
    if (weight == W.DISPLAY) letterSpacing = -0.02f
    setLineSpacing(0f, 1.15f)
    includeFontPadding = false
    if (center) {
        gravity = Gravity.CENTER
        textAlignment = View.TEXT_ALIGNMENT_CENTER
    }
}

/** Small uppercase mono label, like the editor's "On-device" tag. */
fun Context.monoLabel(s: String, color: Int = C.TEXT2, size: Float = 11f) =
    text(s.uppercase(), size, color, W.MONO).apply { letterSpacing = 0.06f }

/** Bold section heading, like the editor's "Quick actions". */
fun Context.sectionHeading(s: String) = text(s, 17f, weight = W.DISPLAY).apply { letterSpacing = -0.01f }

/** A centred empty-state block: icon, title and explanation, all centred. */
fun Context.emptyState(icon: Int, title: String, body: String): LinearLayout = LinearLayout(this).apply {
    orientation = LinearLayout.VERTICAL
    gravity = Gravity.CENTER
    setPadding(dp(36), dp(24), dp(36), dp(72))
    val badge = ImageView(context).apply {
        setImageResource(icon)
        imageTintList = ColorStateList.valueOf(C.ACCENT)
        val p = dp(16); setPadding(p, p, p, p)
        background = rounded(C.ACCENT_SOFT, dp(28).toFloat())
    }
    addView(badge, LinearLayout.LayoutParams(dp(56), dp(56)))
    addView(text(title, 18f, weight = W.DISPLAY, center = true), LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(16) })
    addView(text(body, 14f, C.TEXT2, center = true), LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(6) })
}

fun Context.iconButton(res: Int, desc: String, tint: Int = C.TEXT, onClick: () -> Unit): ImageView =
    ImageView(this).apply {
        setImageResource(res)
        imageTintList = ColorStateList.valueOf(tint)
        contentDescription = desc
        val p = dp(10)
        setPadding(p, p, p, p)
        layoutParams = LinearLayout.LayoutParams(dp(44), dp(44))
        ripple(dp(12).toFloat())
        setOnClickListener { onClick() }
    }

/** The editor's header button: hairline square with an icon. */
fun Context.outlineIconButton(res: Int, desc: String, onClick: () -> Unit): ImageView =
    iconButton(res, desc, C.TEXT, onClick).apply {
        val p = dp(9); setPadding(p, p, p, p)
        ripple(dp(10).toFloat(), C.SURFACE2, line = true)
        layoutParams = LinearLayout.LayoutParams(dp(40), dp(40))
    }

/** A pill button with a centred label. Primary = red fill. */
fun Context.pillButton(label: String, primary: Boolean = false, onClick: () -> Unit): TextView =
    text(label, 15f, if (primary) C.ON_ACCENT else C.TEXT, W.BOLD, center = true).apply {
        minHeight = dp(48)
        setPadding(dp(18), dp(12), dp(18), dp(12))
        if (primary) ripple(dp(24).toFloat(), C.ACCENT) else ripple(dp(24).toFloat(), C.SURFACE2, line = true)
        setOnClickListener { onClick() }
    }

fun ViewGroup.addAll(vararg views: View) = views.forEach { addView(it) }

/**
 * Top bar: back button on the left, actions on the right, title centred on the bar.
 * The title keeps an equal margin on both sides so it stays truly centred
 * however many action icons there are.
 */
class TopBar(ctx: Context, title: String, onBack: (() -> Unit)?, private val overMedia: Boolean = false) : FrameLayout(ctx) {
    val titleView: TextView
    val actions: LinearLayout
    private val left: LinearLayout
    private val tint = if (overMedia) Color.WHITE else C.TEXT

    init {
        val pad = ctx.dp(6)
        setPadding(pad, pad, pad, pad)
        minimumHeight = ctx.dp(56)

        left = LinearLayout(ctx).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL }
        if (onBack != null) left.addView(ctx.iconButton(R.drawable.ic_back, "Back", tint) { onBack() })
        actions = LinearLayout(ctx).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL }
        titleView = ctx.text(title, 18f, tint, W.DISPLAY, center = true).apply {
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
        }

        addView(left, LayoutParams(LayoutParams.WRAP_CONTENT, ctx.dp(44), Gravity.START or Gravity.CENTER_VERTICAL))
        addView(actions, LayoutParams(LayoutParams.WRAP_CONTENT, ctx.dp(44), Gravity.END or Gravity.CENTER_VERTICAL))
        addView(titleView, LayoutParams(LayoutParams.MATCH_PARENT, ctx.dp(44), Gravity.CENTER))

        val recenter = OnLayoutChangeListener { _, _, _, _, _, _, _, _, _ -> balance() }
        left.addOnLayoutChangeListener(recenter)
        actions.addOnLayoutChangeListener(recenter)
    }

    private fun balance() {
        val side = maxOf(left.width, actions.width) + context.dp(4)
        val lp = titleView.layoutParams as LayoutParams
        if (lp.leftMargin != side || lp.rightMargin != side) {
            lp.leftMargin = side; lp.rightMargin = side
            titleView.post { titleView.layoutParams = lp }
        }
    }

    fun action(res: Int, desc: String, onClick: () -> Unit): ImageView =
        context.iconButton(res, desc, tint) { onClick() }.also { actions.addView(it) }
}
