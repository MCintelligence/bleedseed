package com.sloplvi.vault

import android.content.Context
import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Typeface
import android.text.Editable
import android.text.SpannableStringBuilder
import android.text.Spanned
import android.text.TextPaint
import android.text.method.LinkMovementMethod
import android.text.style.BackgroundColorSpan
import android.text.style.CharacterStyle
import android.text.style.ClickableSpan
import android.text.style.ForegroundColorSpan
import android.text.style.RelativeSizeSpan
import android.text.style.StrikethroughSpan
import android.text.style.StyleSpan
import android.text.style.TypefaceSpan
import android.view.Gravity
import android.view.View
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import java.util.Locale

interface MdActions {
    fun openNote(title: String)
    fun openTag(tag: String)
    fun openUrl(url: String)
    fun openMedia(item: MediaItem)
    fun toggleTask(line: Int, done: Boolean)
    fun openDoc(doc: DocFile)
}

/** A small, Obsidian-flavoured markdown renderer for reading view, plus live styling for the editor. */
object Markdown {
    private val TAG = Regex("(?<=^|[\\s(])#([\\p{L}\\p{N}_/-]*[\\p{L}_/-][\\p{L}\\p{N}_/-]*)")
    val EMBED_LINE = Regex("^\\s*!\\[\\[(photo|video)/([^\\]|]+)(?:\\|[^\\]]*)?\\]\\]\\s*$")
    private val HEADING = Regex("^(#{1,6})\\s+(.*)$")
    val TASK = Regex("^(\\s*)[-*+]\\s+\\[( |x|X)\\]\\s+(.*)$")
    val BULLET = Regex("^(\\s*)[-*+]\\s+(.*)$")
    val NUMBERED = Regex("^(\\s*)(\\d+)[.)]\\s+(.*)$")
    private val HR = Regex("^\\s*([-*_])(\\s*\\1){2,}\\s*$")
    // compiled once (they were being rebuilt for every line, on every pause in typing)
    private val RX0 = Regex("!\\[\\[(photo|video)/([^\\]|]+)")
    private val RX1 = Regex("^#{1,6} ")
    private val RX2 = Regex("^\\s*([-*+]|\\d+[.)]|>)\\s+")
    private val RX3 = Regex("\\[\\[([^\\]|]+)\\|([^\\]]+)\\]\\]")
    private val RX4 = Regex("\\[\\[([^\\]]+)\\]\\]")
    private val RX5 = Regex("\\[([^\\]]+)\\]\\([^)]*\\)")
    private val RX6 = Regex("(\\*\\*|__|~~|==|`)")
    private val RX7 = Regex("\\s+")
    private val RX8 = Regex("`[^`]*`")
    private val RX9 = Regex("`([^`]+)`")
    private val RX10 = Regex("\\[\\[([^\\]|]+)(?:\\|([^\\]]+))?\\]\\]")
    private val RX11 = Regex("^(photo|video)/(.+)$")
    private val RX12 = Regex("^file/(.+)$")
    private val RX13 = Regex("\\[([^\\]]+)\\]\\(([^)\\s]+)\\)")
    private val RX14 = Regex("\\*\\*([^*]+)\\*\\*|__([^_]+)__")
    private val RX15 = Regex("(?<![*\\w])\\*([^*\\n]+)\\*(?!\\*)|(?<![_\\w])_([^_\\n]+)_(?![_\\w])")
    private val RX16 = Regex("~~([^~]+)~~")
    private val RX17 = Regex("==([^=]+)==")
    private val RX18 = Regex("\\*\\*[^*]+\\*\\*|__[^_]+__")
    private val RX19 = Regex("(?<![*\\w])\\*[^*\\n]+\\*(?!\\*)|(?<![_\\w])_[^_\\n]+_(?![_\\w])")
    private val RX20 = Regex("~~[^~]+~~")
    private val RX21 = Regex("==[^=]+==")
    private val RX22 = Regex("`[^`]+`")
    private val RX23 = Regex("\\[\\[[^\\]]+\\]\\]")
    private val RX24 = Regex("\\[[^\\]]+\\]\\([^)\\s]+\\)")

    fun tags(text: String): List<String> {
        var inCode = false
        val out = mutableListOf<String>()
        for (line in text.lines()) {
            if (line.trimStart().startsWith("```")) { inCode = !inCode; continue }
            if (inCode || HEADING.matches(line)) continue
            TAG.findAll(stripInlineCode(line)).forEach { out.add(it.groupValues[1].lowercase(Locale.ROOT)) }
        }
        return out.distinct()
    }

    fun embeds(ctx: Context, text: String): List<MediaItem> =
        RX0.findAll(text).mapNotNull {
            Store.find(ctx, if (it.groupValues[1] == "video") MediaType.VIDEO else MediaType.PHOTO, it.groupValues[2].trim())
        }.toList()

    fun snippet(text: String, max: Int = 140): String {
        val lines = text.lines().filter { !(it.trimStart().startsWith("```") || EMBED_LINE.matches(it) || HR.matches(it)) }
        val joined = lines.joinToString(" ") { line ->
            TASK.find(line)?.let { (if (it.groupValues[2] == " ") "☐ " else "☑ ") + it.groupValues[3] }
                ?: line.replace(RX1, "").replace(RX2, "")
        }
        var plain = joined
            .replace(RX3, "$2")
            .replace(RX4, "$1")
            .replace(RX5, "$1")
            .replace(RX6, "")
            .replace(RX7, " ").trim()
        if (plain.length > max) plain = plain.take(max).trimEnd() + "…"
        return plain
    }

    private fun stripInlineCode(s: String) = RX8.replace(s, "")

    // ---------- reading view ----------

    fun render(ctx: Context, text: String, into: LinearLayout, actions: MdActions) {
        titles = Store.listNotes(ctx).mapTo(HashSet()) { it.title.lowercase() }   // once per render, not per [[link]]
        try { renderBody(ctx, text, into, actions) } finally { titles = null }
    }

    private fun renderBody(ctx: Context, text: String, into: LinearLayout, actions: MdActions) {
        into.removeAllViews()
        val lines = text.lines()
        val para = mutableListOf<String>()
        fun flush() {
            if (para.isEmpty()) return
            into.addView(block(ctx, inline(ctx, para.joinToString("\n"), actions), 16f, C.TEXT, 4, 8))
            para.clear()
        }
        var i = 0
        while (i < lines.size) {
            val line = lines[i]
            when {
                line.trimStart().startsWith("```") -> {
                    flush()
                    val code = StringBuilder()
                    i++
                    while (i < lines.size && !lines[i].trimStart().startsWith("```")) {
                        if (code.isNotEmpty()) code.append('\n')
                        code.append(lines[i]); i++
                    }
                    i++
                    into.addView(codeBlock(ctx, code.toString()))
                }
                line.isBlank() -> { flush(); i++ }
                EMBED_LINE.matches(line) -> {
                    flush()
                    val group = mutableListOf<Pair<String, String>>()
                    while (i < lines.size && EMBED_LINE.matches(lines[i])) {
                        val m = EMBED_LINE.find(lines[i])!!
                        group.add(m.groupValues[1] to m.groupValues[2].trim()); i++
                    }
                    into.addView(embedBlock(ctx, group, actions))
                }
                HEADING.matches(line) -> {
                    flush()
                    val m = HEADING.find(line)!!
                    val level = m.groupValues[1].length
                    val size = floatArrayOf(26f, 22f, 19f, 17f, 16f, 15f)[level - 1]
                    val tv = block(ctx, inline(ctx, m.groupValues[2], actions), size, C.TEXT, if (level <= 2) 18 else 12, 6)
                    tv.typeface = if (level <= 3) F.display(ctx) else F.bold(ctx)
                    if (level <= 2) tv.letterSpacing = -0.015f
                    into.addView(tv)
                    if (level == 1) into.addView(rule(ctx))
                    i++
                }
                HR.matches(line) -> { flush(); into.addView(rule(ctx)); i++ }
                line.trimStart().startsWith(">") -> {
                    flush()
                    val quote = mutableListOf<String>()
                    while (i < lines.size && lines[i].trimStart().startsWith(">")) {
                        quote.add(lines[i].trimStart().removePrefix(">").removePrefix(" ")); i++
                    }
                    into.addView(quoteBlock(ctx, inline(ctx, quote.joinToString("\n"), actions)))
                }
                TASK.matches(line) -> {
                    flush()
                    val m = TASK.find(line)!!
                    into.addView(taskRow(ctx, i, m.groupValues[1].length, m.groupValues[2] != " ", inline(ctx, m.groupValues[3], actions), actions))
                    i++
                }
                BULLET.matches(line) -> {
                    flush()
                    val m = BULLET.find(line)!!
                    into.addView(listRow(ctx, m.groupValues[1].length, "•", inline(ctx, m.groupValues[2], actions)))
                    i++
                }
                NUMBERED.matches(line) -> {
                    flush()
                    val m = NUMBERED.find(line)!!
                    into.addView(listRow(ctx, m.groupValues[1].length, m.groupValues[2] + ".", inline(ctx, m.groupValues[3], actions)))
                    i++
                }
                else -> { para.add(line); i++ }
            }
        }
        flush()
    }

    private fun block(ctx: Context, s: CharSequence, size: Float, color: Int, top: Int, bottom: Int) = TextView(ctx).apply {
        text = s
        textSize = size
        setTextColor(color)
        typeface = F.body(ctx)
        setLineSpacing(0f, 1.3f)
        setPadding(0, ctx.dp(top), 0, ctx.dp(bottom))
        movementMethod = LinkMovementMethod.getInstance()
        highlightColor = 0
    }

    private fun rule(ctx: Context) = View(ctx).apply {
        setBackgroundColor(C.LINE)
        layoutParams = LinearLayout.LayoutParams(-1, ctx.dp(1)).apply { topMargin = ctx.dp(6); bottomMargin = ctx.dp(10) }
    }

    private fun codeBlock(ctx: Context, code: String) = TextView(ctx).apply {
        text = code
        textSize = 13.5f
        setTextColor(C.TEXT)
        typeface = F.mono(ctx)
        setPadding(ctx.dp(14), ctx.dp(12), ctx.dp(14), ctx.dp(12))
        background = ctx.card(C.SURFACE, 12, line = true)
        setTextIsSelectable(true)
        layoutParams = LinearLayout.LayoutParams(-1, -2).apply { topMargin = ctx.dp(6); bottomMargin = ctx.dp(10) }
    }

    private fun quoteBlock(ctx: Context, s: CharSequence) = LinearLayout(ctx).apply {
        orientation = LinearLayout.HORIZONTAL
        addView(View(ctx).apply { background = rounded(C.ACCENT, ctx.dp(2).toFloat()) }, LinearLayout.LayoutParams(ctx.dp(3), -1))
        addView(block(ctx, s, 16f, C.TEXT2, 2, 2).apply { setPadding(ctx.dp(14), ctx.dp(2), 0, ctx.dp(2)) }, LinearLayout.LayoutParams(0, -2, 1f))
        layoutParams = LinearLayout.LayoutParams(-1, -2).apply { topMargin = ctx.dp(6); bottomMargin = ctx.dp(10) }
    }

    private fun listRow(ctx: Context, indent: Int, marker: String, s: CharSequence) = LinearLayout(ctx).apply {
        orientation = LinearLayout.HORIZONTAL
        setPadding(ctx.dp(indent / 2 * 18 + 4), ctx.dp(2), 0, ctx.dp(2))
        addView(ctx.text(marker, 16f, C.ACCENT, W.BOLD).apply { gravity = Gravity.END }, LinearLayout.LayoutParams(ctx.dp(22), -2).apply { rightMargin = ctx.dp(8) })
        addView(block(ctx, s, 16f, C.TEXT, 0, 0), LinearLayout.LayoutParams(0, -2, 1f))
    }

    private fun taskRow(ctx: Context, line: Int, indent: Int, done: Boolean, s: CharSequence, a: MdActions) = LinearLayout(ctx).apply {
        orientation = LinearLayout.HORIZONTAL
        setPadding(ctx.dp(indent / 2 * 18 + 4), ctx.dp(3), 0, ctx.dp(3))
        val box = ImageView(ctx).apply {
            setImageResource(R.drawable.ic_check)
            val p = ctx.dp(2); setPadding(p, p, p, p)
            imageTintList = ColorStateList.valueOf(if (done) C.ON_ACCENT else Color.TRANSPARENT)
            background = if (done) rounded(C.ACCENT, ctx.dp(6).toFloat()) else rounded(0, ctx.dp(6).toFloat(), ctx.dp(1.6f), C.TEXT2)
            setOnClickListener { a.toggleTask(line, !done) }
        }
        addView(box, LinearLayout.LayoutParams(ctx.dp(20), ctx.dp(20)).apply { rightMargin = ctx.dp(12); topMargin = ctx.dp(3) })
        val tv = block(ctx, s, 16f, if (done) C.TEXT2 else C.TEXT, 0, 0)
        if (done) tv.paintFlags = tv.paintFlags or Paint.STRIKE_THRU_TEXT_FLAG
        addView(tv, LinearLayout.LayoutParams(0, -2, 1f))
    }

    private fun embedBlock(ctx: Context, refs: List<Pair<String, String>>, a: MdActions): View {
        val col = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(-1, -2).apply { topMargin = ctx.dp(6); bottomMargin = ctx.dp(10) }
        }
        val items = refs.map { (kind, name) -> name to Store.find(ctx, if (kind == "video") MediaType.VIDEO else MediaType.PHOTO, name) }
        if (items.size == 1) {
            col.addView(mediaTile(ctx, items[0].second, items[0].first, a, true))
            return col
        }
        items.chunked(2).forEachIndexed { r, pair ->
            val row = LinearLayout(ctx).apply { orientation = LinearLayout.HORIZONTAL }
            pair.forEachIndexed { i, (name, item) ->
                row.addView(mediaTile(ctx, item, name, a, false), LinearLayout.LayoutParams(0, -2, 1f).apply {
                    if (i == 0 && pair.size == 2) rightMargin = ctx.dp(6)
                })
            }
            if (pair.size == 1) row.addView(View(ctx), LinearLayout.LayoutParams(0, 1, 1f).apply { leftMargin = ctx.dp(6) })
            col.addView(row, LinearLayout.LayoutParams(-1, -2).apply { if (r > 0) topMargin = ctx.dp(6) })
        }
        return col
    }

    private fun mediaTile(ctx: Context, item: MediaItem?, name: String, a: MdActions, single: Boolean): View {
        if (item == null) return ctx.text("Missing: $name", 13f, C.TEXT2, center = true).apply {
            setPadding(ctx.dp(12), ctx.dp(14), ctx.dp(12), ctx.dp(14))
            background = ctx.card(C.SURFACE, 12)
        }
        val frame = object : FrameLayout(ctx) {
            override fun onMeasure(w: Int, h: Int) {
                val width = MeasureSpec.getSize(w)
                super.onMeasure(w, MeasureSpec.makeMeasureSpec(if (single) width * 3 / 4 else width, MeasureSpec.EXACTLY))
            }
        }
        frame.background = ctx.card(C.SURFACE, 14)
        frame.clipToOutline = true
        val img = ImageView(ctx).apply { scaleType = ImageView.ScaleType.CENTER_CROP }
        frame.addView(img, FrameLayout.LayoutParams(-1, -1))
        if (item.type == MediaType.VIDEO) {
            frame.addView(ImageView(ctx).apply {
                setImageResource(R.drawable.ic_play)
                imageTintList = ColorStateList.valueOf(Color.WHITE)
                setPadding(ctx.dp(14), ctx.dp(12), ctx.dp(10), ctx.dp(12))
                background = rounded(C.SCRIM, ctx.dp(24).toFloat())
            }, FrameLayout.LayoutParams(ctx.dp(48), ctx.dp(48), Gravity.CENTER))
            val dur = ctx.text("", 11f, Color.WHITE, W.MONO).apply {
                setPadding(ctx.dp(6), ctx.dp(2), ctx.dp(6), ctx.dp(2))
                background = rounded(C.SCRIM, ctx.dp(8).toFloat())
                visibility = View.GONE
            }
            frame.addView(dur, FrameLayout.LayoutParams(-2, -2, Gravity.END or Gravity.BOTTOM).apply { setMargins(0, 0, ctx.dp(8), ctx.dp(8)) })
            Thumbs.load(img, item) { dur.text = Thumbs.formatDuration(it); dur.visibility = View.VISIBLE }
        } else Thumbs.load(img, item)
        frame.setOnClickListener { a.openMedia(item) }
        return frame
    }

    // ---------- inline ----------

    private class Tap(val color: Int, val underline: Boolean = false, val onClick: () -> Unit) : ClickableSpan() {
        override fun onClick(widget: View) = onClick()
        override fun updateDrawState(ds: TextPaint) { ds.color = color; ds.isUnderlineText = underline }
    }

    private class Rule(val regex: Regex, val apply: (MatchResult) -> Pair<String, List<Any>>)

    /** Note titles (lower case) while render() runs, so each [[link]] doesn't list the notes folder again. */
    private var titles: HashSet<String>? = null

    fun inline(ctx: Context, src: String, a: MdActions): CharSequence {
        val rules = listOf(
            Rule(RX9) { m ->
                m.groupValues[1] to listOf(TypefaceSpan(F.mono(ctx)), BackgroundColorSpan(C.SURFACE), ForegroundColorSpan(C.ACCENT))
            },
            Rule(RX10) { m ->
                val target = m.groupValues[1].trim()
                val label = m.groupValues[2].ifEmpty { target }
                val mm = RX11.find(target)
                val media = mm?.let { Store.find(ctx, if (it.groupValues[1] == "video") MediaType.VIDEO else MediaType.PHOTO, it.groupValues[2]) }
                val doc = RX12.find(target)?.let { Store.findDoc(ctx, it.groupValues[1].trim()) }
                if (media != null) label to listOf(Tap(C.ACCENT, true) { a.openMedia(media) })
                else if (doc != null) "📄 " + (if (m.groupValues[2].isEmpty()) doc.name else label) to listOf(Tap(C.ACCENT, true) { a.openDoc(doc) })
                else if (target.startsWith("file/")) "📄 ${target.removePrefix("file/")} (missing)" to listOf(ForegroundColorSpan(C.TEXT2))
                else {
                    val exists = titles?.contains(target.trim().lowercase()) ?: (Store.findNote(ctx, target) != null)
                    label to listOf(Tap(if (exists) C.ACCENT else C.TEXT2, true) { a.openNote(target) })
                }
            },
            Rule(RX13) { m ->
                m.groupValues[1] to listOf(Tap(C.ACCENT, true) { a.openUrl(m.groupValues[2]) })
            },
            Rule(RX14) { m ->
                m.groupValues[1].ifEmpty { m.groupValues[2] } to listOf(TypefaceSpan(F.bold(ctx)))
            },
            Rule(RX15) { m ->
                m.groupValues[1].ifEmpty { m.groupValues[2] } to listOf(StyleSpan(Typeface.ITALIC))
            },
            Rule(RX16) { m -> m.groupValues[1] to listOf(StrikethroughSpan()) },
            Rule(RX17) { m -> m.groupValues[1] to listOf(BackgroundColorSpan(C.ACCENT_SOFT)) },
            Rule(TAG) { m ->
                val tag = m.groupValues[1]
                "#$tag" to listOf(Tap(C.ACCENT) { a.openTag(tag.lowercase(Locale.ROOT)) }, BackgroundColorSpan(C.ACCENT_SOFT), RelativeSizeSpan(0.92f))
            },
        )
        return applyRules(src, rules)
    }

    private fun applyRules(src: String, rules: List<Rule>): CharSequence {
        val out = SpannableStringBuilder()
        var pos = 0
        while (pos < src.length) {
            var best: Pair<Rule, MatchResult>? = null
            for (r in rules) {
                val m = r.regex.find(src, pos) ?: continue
                if (best == null || m.range.first < best.second.range.first) best = r to m
            }
            if (best == null) { out.append(src, pos, src.length); break }
            val (rule, m) = best
            out.append(src, pos, m.range.first)
            val (inner, spans) = rule.apply(m)
            val start = out.length
            val nest = !rule.regex.pattern.startsWith("`") && spans.none { it is ClickableSpan }
            out.append(if (nest) applyRules(inner, rules) else inner)
            spans.forEach { out.setSpan(it, start, out.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE) }
            pos = m.range.last + 1
        }
        return out
    }

    // ---------- live styling while writing ----------

    private class Live : CharacterStyle() {
        var fg = 0; var bold = false; var italic = false; var strike = false; var size = 1f; var mono: Typeface? = null; var bg = 0
        override fun updateDrawState(tp: TextPaint) {
            if (fg != 0) tp.color = fg
            if (bg != 0) tp.bgColor = bg
            if (strike) tp.isStrikeThruText = true
            if (size != 1f) tp.textSize *= size
            if (bold) tp.isFakeBoldText = true
            if (italic) tp.textSkewX = -0.2f
            mono?.let { tp.typeface = it }
        }
    }

    private class Big(val k: Float) : android.text.style.MetricAffectingSpan() {
        override fun updateMeasureState(tp: TextPaint) { tp.textSize *= k; tp.isFakeBoldText = true }
        override fun updateDrawState(tp: TextPaint) { tp.textSize *= k; tp.isFakeBoldText = true }
    }

    /**
     * Styles markdown in place as it's typed: headings get bigger, **bold** looks bold,
     * markers fade, links and tags turn red. The text itself is never changed.
     */
    fun styleLive(ctx: Context, e: Editable) {
        e.getSpans(0, e.length, Live::class.java).forEach { e.removeSpan(it) }
        e.getSpans(0, e.length, Big::class.java).forEach { e.removeSpan(it) }
        val s = e.toString()
        fun span(st: Int, en: Int, cfg: Live.() -> Unit) {
            if (st < en) e.setSpan(Live().apply(cfg), st, en, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
        }
        val faint = C.TEXT2
        var lineStart = 0
        var inCode = false
        for (line in s.split('\n')) {
            val end = lineStart + line.length
            if (line.trimStart().startsWith("```")) {
                inCode = !inCode
                span(lineStart, end) { fg = faint; mono = F.mono(ctx) }
            } else if (inCode) {
                span(lineStart, end) { mono = F.mono(ctx); fg = C.ACCENT }
            } else {
                HEADING.find(line)?.let { m ->
                    val level = m.groupValues[1].length
                    span(lineStart, lineStart + level + 1) { fg = faint }
                    if (end > lineStart + level + 1) e.setSpan(Big(floatArrayOf(1.45f, 1.3f, 1.18f, 1.08f, 1f, 1f)[level - 1]), lineStart, end, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
                }
                TASK.find(line)?.let { m ->
                    val box = line.indexOf('[')
                    span(lineStart + box, lineStart + box + 3) { fg = C.ACCENT }
                    if (m.groupValues[2] != " ") span(lineStart + box + 4, end) { strike = true; fg = faint }
                } ?: BULLET.find(line)?.let { m ->
                    val mk = m.groupValues[1].length
                    span(lineStart + mk, lineStart + mk + 1) { fg = C.ACCENT; bold = true }
                } ?: NUMBERED.find(line)?.let { m ->
                    val st = m.groupValues[1].length
                    span(lineStart + st, lineStart + st + m.groupValues[2].length + 1) { fg = C.ACCENT; bold = true }
                }
                if (line.trimStart().startsWith(">")) span(lineStart, end) { fg = faint; italic = true }
                if (EMBED_LINE.matches(line)) span(lineStart, end) { fg = C.ACCENT; bg = C.ACCENT_SOFT }
                fun marks(re: Regex, outer: Int, cfg: Live.() -> Unit) = re.findAll(line).forEach { m ->
                    val a = lineStart + m.range.first
                    val b = lineStart + m.range.last + 1
                    span(a, b, cfg)
                    span(a, a + outer) { fg = faint }
                    span(b - outer, b) { fg = faint }
                }
                marks(RX18, 2) { bold = true }
                marks(RX19, 1) { italic = true }
                marks(RX20, 2) { strike = true }
                marks(RX21, 2) { bg = C.ACCENT_SOFT }
                marks(RX22, 1) { mono = F.mono(ctx); fg = C.ACCENT }
                if (!EMBED_LINE.matches(line)) marks(RX23, 2) { fg = C.ACCENT }
                RX24.findAll(line).forEach { m -> span(lineStart + m.range.first, lineStart + m.range.last + 1) { fg = C.ACCENT } }
                if (!HEADING.matches(line)) TAG.findAll(line).forEach { m -> span(lineStart + m.range.first, lineStart + m.range.last + 1) { fg = C.ACCENT; bg = C.ACCENT_SOFT } }
            }
            lineStart = end + 1
        }
    }
}
